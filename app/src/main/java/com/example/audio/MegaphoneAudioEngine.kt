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
import kotlin.math.max
import kotlin.math.roundToInt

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
    private var echoFilterEnabled: Boolean = true

    fun isRunning(): Boolean = running.get()

    fun updateMixControls(volume: Float, gainDb: Float, muted: Boolean) {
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
                    errorMessage = "Microphone permission is required to start Megaphone."
                )
            }
            return false
        }

        if (running.getAndSet(true)) {
            return true
        }

        MegaphoneStateHolder.clearError()
        router.configureRoute(bluetoothRouteEnabled, lowLatencyScoMode, broadcasting = true)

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

        val nativeSampleRate = audioManager
            .getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?.takeIf { it in 16000..96000 }
            ?: 48000

        val framesPerBurst = audioManager
            .getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()
            ?.takeIf { it in 64..2048 }
            ?: 256

        // In low-latency SCO mode, 16 kHz / 48 kHz mono works reliably; keep native rate and let AudioTrack resample if needed
        val sampleRate = if (lowLatencyScoMode && bluetoothRouteEnabled) {
            16000
        } else {
            nativeSampleRate
        }

        val useFloatEncoding = true
        var audioRecord: AudioRecord? = null
        var audioTrack: AudioTrack? = null
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        var activeFloatMode = useFloatEncoding

        try {
            val floatRecord = createAudioRecord(sampleRate, framesPerBurst, AudioFormat.ENCODING_PCM_FLOAT)
            val floatTrack = createAudioTrack(sampleRate, framesPerBurst, AudioFormat.ENCODING_PCM_FLOAT)

            if (floatRecord != null && floatTrack != null) {
                audioRecord = floatRecord
                audioTrack = floatTrack
                activeFloatMode = true
            } else {
                floatRecord?.release()
                floatTrack?.release()
                audioRecord = createAudioRecord(sampleRate, framesPerBurst, AudioFormat.ENCODING_PCM_16BIT)
                audioTrack = createAudioTrack(sampleRate, framesPerBurst, AudioFormat.ENCODING_PCM_16BIT)
                activeFloatMode = false
            }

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

            // Route output to the preferred Bluetooth speaker when BT routing is enabled
            router.findPreferredOutputDevice(
                bluetoothEnabled = bluetoothRouteEnabled,
                preferSco = lowLatencyScoMode
            )?.let { targetOutput ->
                audioTrack.setPreferredDevice(targetOutput)
            }

            // Attach hardware Echo Canceler and Noise Suppressor if available
            val aecSupported = AcousticEchoCanceler.isAvailable()
            val nsSupported = NoiseSuppressor.isAvailable()
            if (echoFilterEnabled) {
                if (aecSupported) {
                    aec = runCatching {
                        AcousticEchoCanceler.create(audioRecord.audioSessionId)?.apply {
                            enabled = true
                        }
                    }.getOrNull()
                }
                if (nsSupported) {
                    ns = runCatching {
                        NoiseSuppressor.create(audioRecord.audioSessionId)?.apply {
                            enabled = true
                        }
                    }.getOrNull()
                }
            }

            val estimatedLatencyMs = ((framesPerBurst * 2f) / sampleRate * 1000f)
                .roundToInt()
                .coerceAtLeast(4)

            MegaphoneStateHolder.update {
                it.copy(
                    isBroadcasting = true,
                    isConnectingRoute = false,
                    sampleRateHz = sampleRate,
                    bufferFrames = framesPerBurst,
                    estimatedLatencyMs = estimatedLatencyMs,
                    aecSupported = aecSupported,
                    nsSupported = nsSupported
                )
            }

            audioRecord.startRecording()
            audioTrack.play()

            if (activeFloatMode) {
                streamFloatLoop(audioRecord, audioTrack, framesPerBurst)
            } else {
                streamPcm16Loop(audioRecord, audioTrack, framesPerBurst)
            }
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

    private fun streamFloatLoop(
        audioRecord: AudioRecord,
        audioTrack: AudioTrack,
        chunkFrames: Int
    ) {
        val buffer = FloatArray(chunkFrames)
        var lastMeterUpdateNs = 0L

        while (running.get()) {
            val readCount = audioRecord.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
            if (readCount <= 0) continue

            val gainLinear = AudioDsp.dbToLinearGain(inputGainDb)
            val vol = outputVolume
            val muted = isMuted

            var sumSquares = 0.0
            var peak = 0f

            for (i in 0 until readCount) {
                val raw = buffer[i]
                val processed = AudioDsp.processSample(
                    sample = raw,
                    gainLinear = gainLinear,
                    volumeLinear = vol,
                    isMuted = muted
                )
                buffer[i] = processed

                val metered = if (muted) 0f else raw * gainLinear
                val absSample = kotlin.math.abs(metered)
                if (absSample > peak) peak = absSample
                sumSquares += metered * metered.toDouble()
            }

            audioTrack.write(buffer, 0, readCount, AudioTrack.WRITE_BLOCKING)

            val now = System.nanoTime()
            if (now - lastMeterUpdateNs >= 33_000_000L) {
                lastMeterUpdateNs = now
                val rms = kotlin.math.sqrt(sumSquares / readCount).toFloat()
                val dbfs = AudioDsp.rmsToDbfs(rms)
                val meter = AudioDsp.dbfsToNormalizedMeter(dbfs)
                MegaphoneStateHolder.update {
                    it.copy(
                        vuLevel = meter,
                        peakDbfs = dbfs,
                        isClipping = !muted && peak >= 0.96f
                    )
                }
            }
        }
    }

    private fun streamPcm16Loop(
        audioRecord: AudioRecord,
        audioTrack: AudioTrack,
        chunkFrames: Int
    ) {
        val shortBuffer = ShortArray(chunkFrames)
        var lastMeterUpdateNs = 0L

        while (running.get()) {
            val readCount = audioRecord.read(shortBuffer, 0, shortBuffer.size, AudioRecord.READ_BLOCKING)
            if (readCount <= 0) continue

            val gainLinear = AudioDsp.dbToLinearGain(inputGainDb)
            val vol = outputVolume
            val muted = isMuted

            var sumSquares = 0.0
            var peak = 0f

            for (i in 0 until readCount) {
                val rawFloat = shortBuffer[i] / 32768f
                val processed = AudioDsp.processSample(
                    sample = rawFloat,
                    gainLinear = gainLinear,
                    volumeLinear = vol,
                    isMuted = muted
                )
                shortBuffer[i] = (processed * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()

                val metered = if (muted) 0f else rawFloat * gainLinear
                val absSample = kotlin.math.abs(metered)
                if (absSample > peak) peak = absSample
                sumSquares += metered * metered.toDouble()
            }

            audioTrack.write(shortBuffer, 0, readCount, AudioTrack.WRITE_BLOCKING)

            val now = System.nanoTime()
            if (now - lastMeterUpdateNs >= 33_000_000L) {
                lastMeterUpdateNs = now
                val rms = kotlin.math.sqrt(sumSquares / readCount).toFloat()
                val dbfs = AudioDsp.rmsToDbfs(rms)
                val meter = AudioDsp.dbfsToNormalizedMeter(dbfs)
                MegaphoneStateHolder.update {
                    it.copy(
                        vuLevel = meter,
                        peakDbfs = dbfs,
                        isClipping = !muted && peak >= 0.96f
                    )
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(
        sampleRate: Int,
        framesPerBurst: Int,
        encoding: Int
    ): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            encoding
        )
        if (minBuf <= 0) return null

        val bytesPerSample = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val targetBuf = max(minBuf, framesPerBurst * 2 * bytesPerSample)

        val audioSource = if (echoFilterEnabled) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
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
        framesPerBurst: Int,
        encoding: Int
    ): AudioTrack? {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            encoding
        )
        if (minBuf <= 0) return null

        val bytesPerSample = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val targetBuf = max(minBuf, framesPerBurst * 2 * bytesPerSample)

        val useCommUsage = bluetoothRouteEnabled && lowLatencyScoMode
        val attributes = AudioAttributes.Builder()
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
