package com.example.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val TAG = "LiveAudioOutputQueue"

/**
 * Pure Kotlin helpers for converting little-endian PCM16 audio payloads used by
 * the Gemini Live API (16 kHz input, 24 kHz output).
 */
object PcmBytesConverter {

    fun littleEndianBytesToShorts(bytes: ByteArray, byteLength: Int = bytes.size): ShortArray {
        val sampleCount = byteLength / 2
        if (sampleCount <= 0) return ShortArray(0)
        val out = ShortArray(sampleCount)
        var offset = 0
        for (i in 0 until sampleCount) {
            val lo = bytes[offset].toInt() and 0xFF
            val hi = bytes[offset + 1].toInt()
            out[i] = ((hi shl 8) or lo).toShort()
            offset += 2
        }
        return out
    }

    fun shortsToLittleEndianBytes(
        samples: ShortArray,
        sampleCount: Int = samples.size,
        dest: ByteArray = ByteArray(sampleCount * 2)
    ): ByteArray {
        val count = sampleCount.coerceIn(0, samples.size).coerceAtMost(dest.size / 2)
        var offset = 0
        for (i in 0 until count) {
            val s = samples[i].toInt()
            dest[offset++] = (s and 0xFF).toByte()
            dest[offset++] = ((s ushr 8) and 0xFF).toByte()
        }
        return dest
    }
}

object PcmSampleRateParser {
    private val RATE_REGEX = Regex("rate\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE)

    fun parseSampleRate(mimeType: String?, defaultRateHz: Int = 24000): Int {
        if (mimeType.isNullOrBlank()) return defaultRateHz
        val parsed = RATE_REGEX.find(mimeType)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return if (parsed != null && parsed in 8000..96000) parsed else defaultRateHz
    }
}

/**
 * Real-time paced output queue for simultaneous Gemini Live speech-to-speech translation.
 *
 * Accepts variable-size PCM16 chunks (typically 24 kHz from Gemini Live) without blocking
 * the WebSocket collector, then emits strictly paced 20 ms chunks to:
 *  1. The local / Bluetooth speaker [AudioTrack] (when enabled), and
 *  2. Connected Android Lingote receivers as 16 kHz mono PCM16 frames via [BluetoothPeerManager].
 *
 * Keeping emission strictly paced prevents burst overflows on Bluetooth RFCOMM queues
 * and allows multiple translated sentences to flow continuously back-to-back.
 */
class LiveAudioOutputQueue(
    private val router: BluetoothAudioRouter,
    private val onSpeakingChanged: (Boolean) -> Unit,
    private val onLevelChanged: (meter: Float, dbfs: Float) -> Unit
) {
    private data class AudioChunk(val sampleRateHz: Int, val samples: ShortArray)

    private val running = AtomicBoolean(false)
    private val speaking = AtomicBoolean(false)
    private val lastAudioEnqueueNs = AtomicLong(0L)
    private val queue = LinkedBlockingQueue<AudioChunk>(MAX_QUEUED_CHUNKS)
    private var workerThread: Thread? = null

    @Volatile
    private var outputVolume: Float = 0.85f

    @Volatile
    private var isMuted: Boolean = false

    @Volatile
    private var playOnLocalOutput: Boolean = false

    @Volatile
    private var bluetoothRouteEnabled: Boolean = true

    @Volatile
    private var lowLatencyScoMode: Boolean = false

    fun isRunning(): Boolean = running.get() && workerThread?.isAlive == true

    fun isSpeaking(): Boolean = speaking.get()

    fun updateMixControls(volume: Float, muted: Boolean) {
        outputVolume = volume.coerceIn(0f, 1f)
        isMuted = muted
        if (muted) {
            queue.clear()
            updateSpeaking(false)
        }
    }

    fun updatePlayOnLocalOutput(enabled: Boolean) {
        playOnLocalOutput = enabled
    }

    fun updateRoutingOptions(bluetoothEnabled: Boolean, lowLatencySco: Boolean) {
        bluetoothRouteEnabled = bluetoothEnabled
        lowLatencyScoMode = lowLatencySco
    }

    fun start() {
        if (running.get() && workerThread?.isAlive == true) return
        running.set(true)
        queue.clear()
        workerThread = Thread(::runOutputLoop, "LingoteLiveAudioOut").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun enqueue(samples: ShortArray, sampleRateHz: Int) {
        if (samples.isEmpty()) return
        if (isMuted) {
            Log.d(TAG, "Dropping translated chunk (${samples.size} samples): muted")
            return
        }
        if (!running.get() || workerThread?.isAlive != true) {
            Log.w(TAG, "Output queue worker not alive; restarting before enqueue (${samples.size} samples @ ${sampleRateHz}Hz)")
            start()
        }
        lastAudioEnqueueNs.set(System.nanoTime())
        val chunk = AudioChunk(sampleRateHz, samples)
        while (!queue.offer(chunk)) {
            // Keep audio bounded if the session somehow produces audio much faster than real time
            queue.poll()
        }
    }

    fun clear() {
        queue.clear()
        updateSpeaking(false)
    }

    fun stop() {
        running.set(false)
        queue.clear()
        workerThread?.let { t ->
            t.interrupt()
            runCatching { t.join(500) }
        }
        workerThread = null
        updateSpeaking(false)
    }

    private fun updateSpeaking(nowSpeaking: Boolean) {
        if (speaking.getAndSet(nowSpeaking) != nowSpeaking) {
            onSpeakingChanged(nowSpeaking)
        }
    }

    private fun runOutputLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        var currentSampleRate = 24000
        var activeTrack: AudioTrack? = null
        var activeTrackCommMode = false
        var downsampler = PcmDownsampler(currentSampleRate, MegaphonePeerProtocol.STREAM_SAMPLE_RATE_HZ)

        val peerPacketFrames = 320 // 20 ms @ 16 kHz mono PCM16
        val peerAccum = ShortArray(peerPacketFrames)
        var peerAccumCount = 0
        var peerScratch = ShortArray(1024)
        var localScratch = ShortArray(1024)
        var sliceScratch = ShortArray(1024)
        var lastMeterUpdateNs = 0L
        var nextFrameDeadlineNs = 0L
        var totalPeerFramesSent = 0L

        try {
            while (running.get()) {
                val chunk = try {
                    queue.poll(40L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    if (!running.get()) break
                    continue
                }
                if (chunk == null) {
                    // Flush trailing peer samples once speech pauses briefly
                    if (peerAccumCount > 0 && BluetoothPeerManager.hasConnectedPeers() && !isMuted) {
                        for (i in peerAccumCount until peerPacketFrames) peerAccum[i] = 0
                        runCatching {
                            BluetoothPeerManager.broadcastAudioFrame(
                                samples16k = peerAccum,
                                sampleCount = peerPacketFrames,
                                isMuted = false
                            )
                            totalPeerFramesSent++
                        }.onFailure { err ->
                            Log.w(TAG, "Failed flushing trailing peer frame", err)
                        }
                        peerAccumCount = 0
                    }
                    if (speaking.get() && (System.nanoTime() - lastAudioEnqueueNs.get()) > 250_000_000L) {
                        updateSpeaking(false)
                    }
                    nextFrameDeadlineNs = 0L
                    continue
                }

                if (isMuted || chunk.samples.isEmpty()) continue

                try {
                    if (chunk.sampleRateHz != currentSampleRate) {
                        currentSampleRate = chunk.sampleRateHz.coerceIn(8000, 96000)
                        downsampler = PcmDownsampler(currentSampleRate, MegaphonePeerProtocol.STREAM_SAMPLE_RATE_HZ)
                        peerAccumCount = 0
                        releaseTrack(activeTrack)
                        activeTrack = null
                    }

                    val chunkFrames = (currentSampleRate / 50).coerceAtLeast(160) // 20 ms slice
                    val requiredPeerScratch = maxOf(
                        chunkFrames,
                        ((chunkFrames.toLong() * MegaphonePeerProtocol.STREAM_SAMPLE_RATE_HZ) / currentSampleRate).toInt() + 16
                    )
                    if (localScratch.size < chunkFrames) localScratch = ShortArray(chunkFrames)
                    if (sliceScratch.size < chunkFrames) sliceScratch = ShortArray(chunkFrames)
                    if (peerScratch.size < requiredPeerScratch) peerScratch = ShortArray(requiredPeerScratch)

                    val hasPeersNow = BluetoothPeerManager.hasConnectedPeers()
                    val shouldPlayLocal = playOnLocalOutput || !hasPeersNow
                    val useCommBt = bluetoothRouteEnabled && (router.hasBleAudioOutput() || lowLatencyScoMode)
                    if (shouldPlayLocal) {
                        if (activeTrack == null || activeTrackCommMode != useCommBt) {
                            releaseTrack(activeTrack)
                            activeTrack = openLocalTrackSafely(currentSampleRate, useCommBt)
                            activeTrackCommMode = useCommBt
                        }
                    } else if (activeTrack != null) {
                        releaseTrack(activeTrack)
                        activeTrack = null
                    }

                    updateSpeaking(true)

                    var offset = 0
                    val samples = chunk.samples
                    while (offset < samples.size && running.get() && !isMuted) {
                        val count = min(chunkFrames, samples.size - offset)
                        val vol = outputVolume
                        var sumSquares = 0.0

                        for (i in 0 until count) {
                            val s = samples[offset + i]
                            sliceScratch[i] = s
                            val scaled = (s * vol).roundToInt().coerceIn(-32768, 32767).toShort()
                            localScratch[i] = scaled
                            val norm = s / 32768.0
                            sumSquares += norm * norm
                        }

                        // Smooth real-time pacing prevents overflowing AudioTrack or Bluetooth RFCOMM queues
                        val nowNs = System.nanoTime()
                        val sliceDurationNs = (count * 1_000_000_000L) / currentSampleRate
                        if (nextFrameDeadlineNs == 0L || nowNs - nextFrameDeadlineNs > 200_000_000L) {
                            nextFrameDeadlineNs = nowNs
                        }

                        // Always broadcast to connected Android Speaker peers FIRST so local AudioTrack issues never block them
                        if (BluetoothPeerManager.hasConnectedPeers()) {
                            runCatching {
                                val dsCount = downsampler.process(sliceScratch, count, peerScratch)
                                var dsOffset = 0
                                while (dsOffset < dsCount) {
                                    val space = peerPacketFrames - peerAccumCount
                                    val toCopy = min(space, dsCount - dsOffset)
                                    System.arraycopy(peerScratch, dsOffset, peerAccum, peerAccumCount, toCopy)
                                    peerAccumCount += toCopy
                                    dsOffset += toCopy
                                    if (peerAccumCount >= peerPacketFrames) {
                                        BluetoothPeerManager.broadcastAudioFrame(
                                            samples16k = peerAccum,
                                            sampleCount = peerPacketFrames,
                                            isMuted = false
                                        )
                                        totalPeerFramesSent++
                                        if (totalPeerFramesSent == 1L || totalPeerFramesSent % 50L == 0L) {
                                            Log.i(TAG, "Streamed peer audio frame #$totalPeerFramesSent (srcRate=$currentSampleRate)")
                                        }
                                        peerAccumCount = 0
                                    }
                                }
                            }.onFailure { err ->
                                Log.w(TAG, "Error broadcasting peer audio frame", err)
                            }
                        } else {
                            peerAccumCount = 0
                        }

                        val track = activeTrack
                        val localNow = playOnLocalOutput || !BluetoothPeerManager.hasConnectedPeers()
                        if (track != null && localNow) {
                            val written = runCatching {
                                track.write(localScratch, 0, count, AudioTrack.WRITE_BLOCKING)
                            }.getOrElse { err ->
                                Log.w(TAG, "Local AudioTrack write threw; continuing peer stream", err)
                                -1
                            }
                            if (written < 0) {
                                Log.w(TAG, "AudioTrack write error=$written; recreating output track")
                                releaseTrack(track)
                                activeTrack = openLocalTrackSafely(currentSampleRate, useCommBt)
                                activeTrack?.let { rebuilt ->
                                    runCatching {
                                        rebuilt.write(localScratch, 0, count, AudioTrack.WRITE_BLOCKING)
                                    }.onFailure {
                                        releaseTrack(rebuilt)
                                        activeTrack = null
                                    }
                                }
                            }
                        }

                        // Sleep until next 20ms frame boundary so peer audio stays evenly spaced
                        nextFrameDeadlineNs += sliceDurationNs
                        val remainingNs = nextFrameDeadlineNs - System.nanoTime()
                        if (remainingNs > 1_000_000L) {
                            val sleepMs = remainingNs / 1_000_000L
                            val sleepNanos = (remainingNs % 1_000_000L).toInt()
                            try {
                                Thread.sleep(sleepMs, sleepNanos)
                            } catch (_: InterruptedException) {
                                if (!running.get()) break
                            }
                        }

                        val meterNow = System.nanoTime()
                        if (meterNow - lastMeterUpdateNs >= 40_000_000L) {
                            lastMeterUpdateNs = meterNow
                            val rms = sqrt(sumSquares / count).toFloat()
                            val dbfs = AudioDsp.rmsToDbfs(rms)
                            val meter = AudioDsp.dbfsToNormalizedMeter(dbfs)
                            onLevelChanged(meter, dbfs)
                        }

                        offset += count
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Unexpected error in LiveAudioOutputQueue chunk loop; continuing", t)
                    releaseTrack(activeTrack)
                    activeTrack = null
                }
            }
        } catch (_: InterruptedException) {
            // Normal stop
        } catch (t: Throwable) {
            Log.e(TAG, "Fatal error in LiveAudioOutputQueue worker", t)
        } finally {
            releaseTrack(activeTrack)
            updateSpeaking(false)
        }
    }

    private fun openLocalTrackSafely(sampleRate: Int, useCommBt: Boolean): AudioTrack? {
        return runCatching {
            val track = createPlaybackTrack(sampleRate, useCommBt, lowLatency = true)
                ?: createPlaybackTrack(sampleRate, useCommBt, lowLatency = false)
                ?: return@runCatching null
            runCatching {
                router.findPreferredOutputDevice(
                    bluetoothEnabled = bluetoothRouteEnabled,
                    preferSco = useCommBt
                )?.let { target ->
                    track.setPreferredDevice(target)
                }
            }
            track.play()
            track
        }.onFailure { err ->
            Log.w(TAG, "Failed to open local AudioTrack ($sampleRate Hz); peer streaming unaffected", err)
        }.getOrNull()
    }

    private fun releaseTrack(track: AudioTrack?) {
        if (track == null) return
        runCatching {
            track.pause()
            track.flush()
            track.stop()
            track.release()
        }
    }

    private fun createPlaybackTrack(
        sampleRate: Int,
        useCommUsage: Boolean,
        lowLatency: Boolean
    ): AudioTrack? {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, encoding)
        if (minBuf <= 0) return null
        val targetBuf = (minBuf * 2).coerceAtLeast((sampleRate / 10) * 2) // >= 100ms

        val attrs = AudioAttributes.Builder()
            .setUsage(
                if (useCommUsage) {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_MEDIA
                }
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val builder = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(targetBuf)

        if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }

        val track = runCatching { builder.build() }.getOrNull() ?: return null
        return if (track.state == AudioTrack.STATE_INITIALIZED) {
            track
        } else {
            track.release()
            null
        }
    }

    companion object {
        // Up to ~120 chunks buffered (several seconds of continuous translated speech)
        private const val MAX_QUEUED_CHUNKS = 120
    }
}
