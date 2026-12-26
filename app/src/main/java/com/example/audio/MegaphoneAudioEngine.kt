package com.example.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MegaphoneAudioEngine(
    private val context: Context,
    private val router: BluetoothAudioRouter
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    @Volatile
    private var outputVolume: Float = 0.85f

    @Volatile
    private var inputGainDb: Float = 6.0f

    @Volatile
    private var isMuted: Boolean = false

    @Volatile
    private var bluetoothRouteEnabled: Boolean = true

    @Volatile
    private var lowLatencyScoMode: Boolean = false

    @Volatile
    private var echoFilterEnabled: Boolean = false

    @Volatile
    private var playOnLocalOutput: Boolean = false

    fun isRunning(): Boolean = running.get()

    fun updateMixControls(volume: Float, gainDb: Float, muted: Boolean) {
        val muteChanged = isMuted != muted
        outputVolume = volume.coerceIn(0f, 1f)
        inputGainDb = gainDb.coerceIn(0f, 18f)
        isMuted = muted
        MegaphoneStateHolder.update {
            it.copy(
                outputVolume = outputVolume,
                inputGainDb = inputGainDb,
                isMuted = isMuted
            )
        }
        if (muteChanged && running.get()) {
            BluetoothPeerManager.broadcastMuteState(muted)
        }
    }

    fun updatePlayOnLocalOutput(enabled: Boolean) {
        playOnLocalOutput = enabled
        MegaphoneStateHolder.update { it.copy(playOnLocalOutput = enabled) }
    }

    fun updateRoutingOptions(
        bluetoothEnabled: Boolean,
        lowLatencySco: Boolean,
        echoFilter: Boolean
    ) {
        val needsRestart = running.get() && (
            bluetoothRouteEnabled != bluetoothEnabled ||
                lowLatencyScoMode != lowLatencySco ||
                echoFilterEnabled != echoFilter
            )
        bluetoothRouteEnabled = bluetoothEnabled
        lowLatencyScoMode = lowLatencySco
        echoFilterEnabled = echoFilter

        MegaphoneStateHolder.update {
            it.copy(
                lowLatencyScoMode = lowLatencySco,
                echoFilterEnabled = echoFilter,
                routeState = it.routeState.copy(bluetoothRouteEnabled = bluetoothEnabled)
            )
        }

        if (needsRestart) {
            restart()
        } else {
            router.configureRoute(bluetoothEnabled, lowLatencySco, running.get())
        }
    }

    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            MegaphoneStateHolder.update {
                it.copy(
                    isBroadcasting = false,
                    errorMessage = "Microphone permission is required to start Lingote."
                )
            }
            return false
        }

        if (running.getAndSet(true)) {
            return true
        }

        MegaphoneStateHolder.clearError()

        workerThread = Thread(::runAudioLoop, "MegaphoneAudioThread").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        return true
    }

    fun stop() {
        running.set(false)
        workerThread?.let { thread ->
            runCatching { thread.join(600) }
        }
        workerThread = null
        router.configureRoute(bluetoothRouteEnabled, lowLatencyScoMode, broadcasting = false)
        MegaphoneStateHolder.update {
            it.copy(
                isBroadcasting = false,
                isConnectingRoute = false,
                vuLevel = 0f,
                peakDbfs = -54f,
                isClipping = false
            )
        }
    }

    private fun restart() {
        stop()
        start()
    }

    @SuppressLint("MissingPermission")
    private fun runAudioLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        val usingCommBt = router.configureRoute(
            bluetoothEnabled = bluetoothRouteEnabled,
            lowLatencySco = lowLatencyScoMode,
            broadcasting = true
        )

        val nativeSampleRate = audioManager
            .getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?.takeIf { it in 16000..96000 }
            ?: 48000

        // Classic SCO HFP runs cleanly at 16 kHz wideband speech; A2DP, BLE Audio, and wired run at native 48 kHz
        val usingClassicSco = usingCommBt && lowLatencyScoMode && !router.hasBleAudioOutput()
        val sampleRate = if (usingClassicSco) 16000 else nativeSampleRate

        val nativeFramesPerBurst = audioManager
            .getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()
            ?.takeIf { it in 64..2048 }
            ?: 192

        // Scale burst frame count proportionally to sampleRate so 16kHz SCO stays at ~4ms per chunk
        val chunkFrames = max(64, (nativeFramesPerBurst * sampleRate) / nativeSampleRate)

        var audioRecord: AudioRecord? = null
        var audioTrack: AudioTrack? = null
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null

        try {
            audioRecord = createAudioRecord(sampleRate, chunkFrames)
            audioTrack = createAudioTrack(
                sampleRate = sampleRate,
                chunkFrames = chunkFrames,
                useCommUsage = usingCommBt
            )

            if (audioRecord == null || audioTrack == null) {
                MegaphoneStateHolder.update {
                    it.copy(
                        isBroadcasting = false,
                        errorMessage = "Unable to initialize low-latency audio hardware."
                    )
                }
                running.set(false)
                return
            }

            // Always capture from the phone's built-in mic rather than a Bluetooth headset mic
            router.findBuiltInMic()?.let { builtInMic ->
                audioRecord.setPreferredDevice(builtInMic)
            }

            // Route output directly to the preferred Bluetooth speaker when BT routing is enabled
            router.findPreferredOutputDevice(
                bluetoothEnabled = bluetoothRouteEnabled,
                preferSco = usingCommBt
            )?.let { targetOutput ->
                audioTrack.setPreferredDevice(targetOutput)
            }

            // Tune AudioTrack playout buffer down to minimal glitch-free burst count:
            // 2 bursts on wired/BLE (~8ms), 3 bursts on A2DP (~12ms), 4 bursts on SCO (~16ms).
            val capacityFrames = audioTrack.bufferCapacityInFrames
            val burstMultiplier = when {
                usingClassicSco -> 4
                bluetoothRouteEnabled && !router.hasBleAudioOutput() -> 3
                else -> 2
            }
            val targetFrames = min(chunkFrames * burstMultiplier, capacityFrames)
            val tunedFrames = audioTrack.setBufferSizeInFrames(targetFrames)
                .takeIf { it > 0 }
                ?: capacityFrames

            val aecSupported = AcousticEchoCanceler.isAvailable()
            val nsSupported = NoiseSuppressor.isAvailable()
            // Hardware AEC/NS adds 25-50ms HAL lookahead; only attach when user enables Feedback Guard
            if (echoFilterEnabled) {
                if (nsSupported) {
                    ns = runCatching {
                        NoiseSuppressor.create(audioRecord.audioSessionId)?.apply {
                            enabled = true
                        }
                    }.getOrNull()
                }
                if (aecSupported) {
                    aec = runCatching {
                        AcousticEchoCanceler.create(audioRecord.audioSessionId)?.apply {
                            enabled = true
                        }
                    }.getOrNull()
                }
            }

            val estimatedLatencyMs = ((tunedFrames.toFloat() / sampleRate) * 1000f)
                .roundToInt()
                .coerceAtLeast(4)

            MegaphoneStateHolder.update {
                it.copy(
                    isBroadcasting = true,
                    isConnectingRoute = false,
                    sampleRateHz = sampleRate,
                    bufferFrames = chunkFrames,
                    activeBufferFrames = tunedFrames,
                    estimatedLatencyMs = estimatedLatencyMs,
                    aecSupported = aecSupported,
                    nsSupported = nsSupported
                )
            }

            audioRecord.startRecording()
            audioTrack.play()

            streamPcm16CleanLoop(
                audioRecord = audioRecord,
                audioTrack = audioTrack,
                chunkFrames = chunkFrames,
                sampleRate = sampleRate,
                initialBufferFrames = tunedFrames
            )
        } catch (t: Throwable) {
            MegaphoneStateHolder.update {
                it.copy(
                    isBroadcasting = false,
                    errorMessage = t.localizedMessage ?: "Audio stream interrupted."
                )
            }
        } finally {
            running.set(false)
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching {
                audioRecord?.stop()
                audioRecord?.release()
            }
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.stop()
                audioTrack?.release()
            }
            MegaphoneStateHolder.update {
                it.copy(
                    isBroadcasting = false,
                    vuLevel = 0f,
                    peakDbfs = -54f,
                    isClipping = false
                )
            }
        }
    }

    private fun streamPcm16CleanLoop(
        audioRecord: AudioRecord,
        audioTrack: AudioTrack,
        chunkFrames: Int,
        sampleRate: Int,
        initialBufferFrames: Int
    ) {
        val localBuffer = ShortArray(chunkFrames)
        val peerSourceBuffer = ShortArray(chunkFrames)
        val downsampledScratch = ShortArray(chunkFrames)
        val peerPacketFrames = 320 // 20 ms @ 16 kHz mono PCM16 (640 bytes payload)
        val peerAccumBuffer = ShortArray(peerPacketFrames)
        var peerAccumCount = 0

        val drainBuffer = ShortArray(chunkFrames)
        val dspChain = MicrophoneDspChain(sampleRate)
        val downsampler = PcmDownsampler(sampleRate, MegaphonePeerProtocol.STREAM_SAMPLE_RATE_HZ)

        // Flush startup warmup frames once BEFORE streaming begins
        var startupFlushLoops = 0
        while (running.get() && startupFlushLoops < 4) {
            val drained = audioRecord.read(drainBuffer, 0, drainBuffer.size, AudioRecord.READ_NON_BLOCKING)
            if (drained <= 0) break
            startupFlushLoops++
        }

        var activeBufferFrames = initialBufferFrames
        val maxBufferFrames = audioTrack.bufferCapacityInFrames
        var prevUnderruns = audioTrack.underrunCount
        var lastMeterUpdateNs = 0L

        while (running.get()) {
            val readCount = audioRecord.read(localBuffer, 0, localBuffer.size, AudioRecord.READ_BLOCKING)
            if (readCount <= 0) continue

            val gainLinear = AudioDsp.dbToLinearGain(inputGainDb)
            val vol = outputVolume
            val muted = isMuted
            val hasPeers = BluetoothPeerManager.hasConnectedPeers()
            val playLocal = playOnLocalOutput || !hasPeers

            var sumSquares = 0.0
            var peak = 0f

            // Apply 0ms DC-blocking filter, smooth soft noise gate, gain, and soft-clipping
            for (i in 0 until readCount) {
                val rawFloat = localBuffer[i] / 32768f

                // Pre-volume conditioned signal for remote Android receivers (each receiver controls its own speaker volume)
                val peerSample = dspChain.processSample(
                    rawSample = rawFloat,
                    gainLinear = gainLinear,
                    volumeLinear = 1.0f,
                    isMuted = muted,
                    enableNoiseGate = true
                )
                if (hasPeers) {
                    peerSourceBuffer[i] = (peerSample * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                }

                // Local phone / Bluetooth speaker output honors the broadcaster's volume slider and local output toggle
                val localSample = if (playLocal) peerSample * vol else 0f
                localBuffer[i] = (localSample * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()

                val metered = if (muted) 0f else rawFloat * gainLinear
                val absSample = abs(metered)
                if (absSample > peak) peak = absSample
                sumSquares += metered * metered.toDouble()
            }

            // Fan out 20ms chunks of 16 kHz mono PCM16 to any connected Megaphone Android receivers
            if (hasPeers) {
                val dsCount = downsampler.process(peerSourceBuffer, readCount, downsampledScratch)
                var dsOffset = 0
                while (dsOffset < dsCount) {
                    val space = peerPacketFrames - peerAccumCount
                    val toCopy = min(space, dsCount - dsOffset)
                    System.arraycopy(downsampledScratch, dsOffset, peerAccumBuffer, peerAccumCount, toCopy)
                    peerAccumCount += toCopy
                    dsOffset += toCopy
                    if (peerAccumCount >= peerPacketFrames) {
                        BluetoothPeerManager.broadcastAudioFrame(
                            samples16k = peerAccumBuffer,
                            sampleCount = peerAccumCount,
                            isMuted = muted
                        )
                        peerAccumCount = 0
                    }
                }
            } else {
                peerAccumCount = 0
                downsampler.reset()
            }

            audioTrack.write(localBuffer, 0, readCount, AudioTrack.WRITE_BLOCKING)

            val underruns = audioTrack.underrunCount
            if (underruns > prevUnderruns) {
                prevUnderruns = underruns
                if (activeBufferFrames < maxBufferFrames) {
                    val nextFrames = min(activeBufferFrames + chunkFrames, maxBufferFrames)
                    val applied = audioTrack.setBufferSizeInFrames(nextFrames)
                    if (applied > 0) {
                        activeBufferFrames = applied
                    }
                }
            }

            val now = System.nanoTime()
            if (now - lastMeterUpdateNs >= 40_000_000L) {
                lastMeterUpdateNs = now
                val rms = sqrt(sumSquares / readCount).toFloat()
                val dbfs = AudioDsp.rmsToDbfs(rms)
                val meter = AudioDsp.dbfsToNormalizedMeter(dbfs)
                val latencyMs = ((activeBufferFrames.toFloat() / sampleRate) * 1000f)
                    .roundToInt()
                    .coerceAtLeast(4)
                val clipping = !muted && peak >= 0.96f
                val currentActive = activeBufferFrames
                MegaphoneStateHolder.update {
                    it.copy(
                        vuLevel = meter,
                        peakDbfs = dbfs,
                        isClipping = clipping,
                        activeBufferFrames = currentActive,
                        estimatedLatencyMs = latencyMs
                    )
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(
        sampleRate: Int,
        chunkFrames: Int
    ): AudioRecord? {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            encoding
        )
        if (minBuf <= 0) return null

        val targetBuf = max(minBuf, chunkFrames * 4 * 2)
        // VOICE_RECOGNITION bypasses 30-50ms hardware VoIP AEC lookahead unless Feedback Guard is enabled
        val audioSource = if (echoFilterEnabled) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }

        val record = runCatching {
            AudioRecord.Builder()
                .setAudioSource(audioSource)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(targetBuf)
                .build()
        }.getOrNull() ?: return null

        return if (record.state == AudioRecord.STATE_INITIALIZED) {
            record
        } else {
            record.release()
            null
        }
    }

    private fun createAudioTrack(
        sampleRate: Int,
        chunkFrames: Int,
        useCommUsage: Boolean
    ): AudioTrack? {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            encoding
        )
        if (minBuf <= 0) return null

        val targetBuf = max(minBuf, chunkFrames * 6 * 2)

        val attributes = AudioAttributes.Builder()
            .setUsage(
                if (useCommUsage) {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_GAME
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
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(targetBuf)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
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
}
