package com.example.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.ActivityDetectionConfig
import com.google.firebase.ai.type.AudioTranscriptionConfig
import com.google.firebase.ai.type.ContextWindowCompressionConfig
import com.google.firebase.ai.type.InlineData
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.LiveServerContent
import com.google.firebase.ai.type.LiveServerGoAway
import com.google.firebase.ai.type.LiveSession
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.RealtimeInputConfig
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.SlidingWindow
import com.google.firebase.ai.type.SpeechConfig
import com.google.firebase.ai.type.Voice
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.liveGenerationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.sqrt

private const val TAG = "LiveVoiceTranslator"
private const val LIVE_MODEL_NAME = "gemini-4-live"
private const val LIVE_VOICE_NAME = "Fola"
private const val INPUT_SAMPLE_RATE_HZ = 16000
private const val INPUT_CHUNK_SAMPLES = 1600 // 100 ms @ 16 kHz mono PCM16
private const val INPUT_MIME_TYPE = "audio/pcm;rate=16000"
private const val DEFAULT_OUTPUT_SAMPLE_RATE_HZ = 24000
private const val CONNECT_TIMEOUT_MS = 15_000L
private const val MAX_TRANSIENT_RECONNECTS = 5

/**
 * True simultaneous speech-to-speech live translation engine powered by the Gemini Live API
 * (`gemini-4-live` via Firebase AI Logic):
 *
 * 1. Keeps the phone microphone open continuously with [AudioRecord] (16 kHz mono PCM16) and
 *    hardware [AcousticEchoCanceler] + [NoiseSuppressor] when available, streaming chunks
 *    directly over a persistent bidirectional WebSocket session — the speaker never has to stop
 *    between sentences and Android `SpeechRecognizer` is never torn down or recreated.
 * 2. Configures [RealtimeInputConfig.ActivityHandling.NO_INTERRUPT] so speaking the next phrase
 *    never cuts off the ongoing translation of the previous phrase.
 * 3. Streams incoming 24 kHz translated PCM16 audio into [LiveAudioOutputQueue], which plays
 *    smoothly on the selected local/Bluetooth speaker AND fans out strictly paced 20 ms 16 kHz
 *    frames to all connected Android Lingote peer devices (never falling back to local-only TTS).
 * 4. Automatically reconnects on `LiveServerGoAway` or transient network disconnects, and
 *    surfaces non-transient configuration/App Check errors transparently.
 */
@OptIn(PublicPreviewAPI::class)
class LiveVoiceTranslatorEngine(
    private val context: Context,
    private val router: BluetoothAudioRouter
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private val activeSession = AtomicReference<LiveSession?>(null)
    private var sessionJob: Job? = null

    private val outputQueue = LiveAudioOutputQueue(
        router = router,
        onSpeakingChanged = { nowSpeaking ->
            if (!running.get() || isMuted) return@LiveAudioOutputQueue
            MegaphoneStateHolder.update { state ->
                val nextPhase = when {
                    nowSpeaking -> TranslationPhase.SPEAKING
                    state.translationState.phase == TranslationPhase.SPEAKING -> TranslationPhase.LISTENING
                    else -> state.translationState.phase
                }
                state.copy(
                    translationState = state.translationState.copy(phase = nextPhase)
                )
            }
        },
        onLevelChanged = { meter, dbfs ->
            if (!running.get() || isMuted) return@LiveAudioOutputQueue
            MegaphoneStateHolder.update {
                it.copy(vuLevel = meter, peakDbfs = dbfs)
            }
        }
    )

    @Volatile
    private var outputVolume: Float = 0.85f

    @Volatile
    private var isMuted: Boolean = false

    @Volatile
    private var playOnLocalOutput: Boolean = true

    @Volatile
    private var bluetoothRouteEnabled: Boolean = true

    @Volatile
    private var lowLatencyScoMode: Boolean = false

    @Volatile
    private var inputLanguageCode: String = TranslationLanguages.DEFAULT_CODE

    @Volatile
    private var outputLanguageCode: String = TranslationLanguages.DEFAULT_CODE

    fun isRunning(): Boolean = running.get()

    fun updateMixControls(volume: Float, muted: Boolean) {
        val muteChanged = isMuted != muted
        outputVolume = volume.coerceIn(0f, 1f)
        isMuted = muted
        outputQueue.updateMixControls(outputVolume, isMuted)
        MegaphoneStateHolder.update {
            it.copy(
                outputVolume = outputVolume,
                isMuted = isMuted
            )
        }
        if (muteChanged && running.get()) {
            BluetoothPeerManager.broadcastMuteState(muted)
            MegaphoneStateHolder.update {
                it.copy(
                    vuLevel = 0f,
                    peakDbfs = -54f,
                    translationState = it.translationState.copy(
                        phase = if (muted) TranslationPhase.IDLE else TranslationPhase.LISTENING,
                        partialHeardText = ""
                    )
                )
            }
        }
    }

    fun updatePlayOnLocalOutput(enabled: Boolean) {
        playOnLocalOutput = enabled
        outputQueue.updatePlayOnLocalOutput(enabled)
        MegaphoneStateHolder.update { it.copy(playOnLocalOutput = enabled) }
    }

    fun updateRoutingOptions(bluetoothEnabled: Boolean, lowLatencySco: Boolean) {
        bluetoothRouteEnabled = bluetoothEnabled
        lowLatencyScoMode = lowLatencySco
        outputQueue.updateRoutingOptions(bluetoothEnabled, lowLatencySco)
        MegaphoneStateHolder.update {
            it.copy(
                lowLatencyScoMode = lowLatencySco,
                routeState = it.routeState.copy(bluetoothRouteEnabled = bluetoothEnabled)
            )
        }
        if (running.get()) {
            router.configureRoute(bluetoothEnabled, lowLatencySco, broadcasting = true)
        }
    }

    fun updateLanguages(inputCode: String, outputCode: String) {
        val changed = !inputLanguageCode.equals(inputCode, ignoreCase = true) ||
            !outputLanguageCode.equals(outputCode, ignoreCase = true)
        inputLanguageCode = inputCode
        outputLanguageCode = outputCode
        if (changed && running.get() && TranslationLanguages.isTranslationActive(inputCode, outputCode)) {
            restartSessionLoop()
        }
    }

    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            val msg = context.getString(R.string.permission_mic_body)
            MegaphoneStateHolder.update {
                it.copy(
                    isBroadcasting = false,
                    errorMessage = msg,
                    translationState = it.translationState.copy(
                        phase = TranslationPhase.ERROR,
                        errorMessage = msg
                    )
                )
            }
            return false
        }

        if (running.getAndSet(true)) return true

        MegaphoneStateHolder.clearError()
        router.configureRoute(bluetoothRouteEnabled, lowLatencyScoMode, broadcasting = true)

        outputQueue.updateMixControls(outputVolume, isMuted)
        outputQueue.updatePlayOnLocalOutput(playOnLocalOutput)
        outputQueue.updateRoutingOptions(bluetoothRouteEnabled, lowLatencyScoMode)
        outputQueue.start()

        MegaphoneStateHolder.update {
            it.copy(
                isBroadcasting = true,
                isConnectingRoute = false,
                translationState = it.translationState.copy(
                    phase = TranslationPhase.CONNECTING,
                    speechRecognitionAvailable = true,
                    partialHeardText = "",
                    errorMessage = null,
                    statusNote = null
                )
            )
        }

        restartSessionLoop()
        return true
    }

    fun stop() {
        running.set(false)
        sessionJob?.cancel()
        sessionJob = null
        val existing = activeSession.getAndSet(null)
        if (existing != null) {
            engineScope.launch {
                runCatching { existing.close() }
            }
        }
        outputQueue.stop()
        router.configureRoute(bluetoothRouteEnabled, lowLatencyScoMode, broadcasting = false)
        MegaphoneStateHolder.update {
            it.copy(
                isBroadcasting = false,
                isConnectingRoute = false,
                vuLevel = 0f,
                peakDbfs = -54f,
                isClipping = false,
                translationState = it.translationState.copy(
                    phase = TranslationPhase.IDLE,
                    partialHeardText = "",
                    statusNote = null
                )
            )
        }
    }

    fun release() {
        stop()
        engineScope.cancel()
    }

    private fun restartSessionLoop() {
        sessionJob?.cancel()
        val prev = activeSession.getAndSet(null)
        if (prev != null) {
            engineScope.launch { runCatching { prev.close() } }
        }
        outputQueue.clear()

        val sourceLang = TranslationLanguages.findByCode(inputLanguageCode)
        val targetLang = TranslationLanguages.findByCode(outputLanguageCode)
        sessionJob = engineScope.launch {
            runLiveTranslationLoop(sourceLang, targetLang)
        }
    }

    private suspend fun runLiveTranslationLoop(
        sourceLang: VoiceLanguage,
        targetLang: VoiceLanguage
    ) {
        var attempt = 0
        while (running.get() && currentCoroutineContext().isActive) {
            try {
                ensureFirebaseInitialized()

                MegaphoneStateHolder.update {
                    it.copy(
                        translationState = it.translationState.copy(
                            phase = TranslationPhase.CONNECTING,
                            errorMessage = null,
                            statusNote = if (attempt > 0) {
                                context.getString(
                                    R.string.translation_reconnecting_fmt,
                                    attempt,
                                    MAX_TRANSIENT_RECONNECTS
                                )
                            } else {
                                null
                            }
                        )
                    )
                }

                val liveModel = buildLiveModel(sourceLang, targetLang)
                val session = withTimeout(CONNECT_TIMEOUT_MS) {
                    liveModel.connect()
                }
                activeSession.set(session)
                attempt = 0

                MegaphoneStateHolder.update {
                    it.copy(
                        errorMessage = null,
                        translationState = it.translationState.copy(
                            phase = if (isMuted) TranslationPhase.IDLE else TranslationPhase.LISTENING,
                            statusNote = null,
                            errorMessage = null
                        )
                    )
                }

                val shouldReconnect = try {
                    runFullDuplexSession(session)
                } finally {
                    activeSession.compareAndSet(session, null)
                    withContext(NonCancellable) {
                        runCatching { session.close() }
                    }
                }

                if (!shouldReconnect || !running.get()) break
                delay(250L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                attempt++
                Log.w(TAG, "Gemini Live connect timed out (attempt $attempt)", e)
                if (attempt > MAX_TRANSIENT_RECONNECTS) {
                    surfaceFatalError(context.getString(R.string.translation_error_timeout))
                    return
                }
                delay(backoffDelayMs(attempt))
            } catch (e: Exception) {
                Log.e(TAG, "Gemini Live translation session error", e)
                if (!isTransientLiveError(e)) {
                    surfaceFatalError(formatActionableError(e))
                    return
                }
                attempt++
                if (attempt > MAX_TRANSIENT_RECONNECTS) {
                    surfaceFatalError(formatActionableError(e))
                    return
                }
                delay(backoffDelayMs(attempt))
            }
        }
    }

    /**
     * Runs continuous mic capture (16 kHz PCM16 upload) and live translated audio reception
     * (24 kHz PCM16 playback + 16 kHz peer fan-out) concurrently over the same WebSocket.
     *
     * Returns `true` if the session should transparently reconnect (e.g. `LiveServerGoAway`
     * or normal remote idle close while the user is still broadcasting).
     */
    private suspend fun runFullDuplexSession(session: LiveSession): Boolean {
        val reconnectRequested = AtomicBoolean(false)
        val inputTranscript = StringBuilder()
        val outputTranscript = StringBuilder()
        var turnResetPending = false

        coroutineScope {
            val receiveJob = launch(Dispatchers.IO) {
                session.receive().collect { message ->
                    when (message) {
                        is LiveServerGoAway -> {
                            Log.i(TAG, "Gemini Live GoAway received (timeLeft=${message.timeLeft}); reconnecting")
                            reconnectRequested.set(true)
                            throw ReconnectSignalException()
                        }
                        is LiveServerContent -> {
                            val inText = message.inputTranscription?.text
                            if (!inText.isNullOrEmpty()) {
                                if (turnResetPending) {
                                    inputTranscript.setLength(0)
                                    outputTranscript.setLength(0)
                                    turnResetPending = false
                                }
                                inputTranscript.append(inText)
                                val snapshot = inputTranscript.toString().trim()
                                MegaphoneStateHolder.update {
                                    it.copy(
                                        translationState = it.translationState.copy(
                                            lastHeardText = snapshot,
                                            partialHeardText = ""
                                        )
                                    )
                                }
                            }

                            val outText = message.outputTranscription?.text
                            if (!outText.isNullOrEmpty()) {
                                outputTranscript.append(outText)
                                val snapshot = outputTranscript.toString().trim()
                                MegaphoneStateHolder.update {
                                    it.copy(
                                        translationState = it.translationState.copy(
                                            lastTranslatedText = snapshot
                                        )
                                    )
                                }
                            }

                            val parts = message.content?.parts.orEmpty()
                            for (part in parts) {
                                if (part is InlineDataPart &&
                                    !part.isThought &&
                                    part.mimeType.startsWith("audio/pcm", ignoreCase = true)
                                ) {
                                    val rate = PcmSampleRateParser.parseSampleRate(
                                        part.mimeType,
                                        DEFAULT_OUTPUT_SAMPLE_RATE_HZ
                                    )
                                    val samples = PcmBytesConverter.littleEndianBytesToShorts(part.inlineData)
                                    if (samples.isNotEmpty() && !isMuted) {
                                        outputQueue.enqueue(samples, rate)
                                    }
                                }
                            }

                            if (message.turnComplete) {
                                turnResetPending = true
                            }
                        }
                        else -> {
                            // SetupComplete / Tool / Unknown messages require no action for interpreter mode
                        }
                    }
                }
                // Flow finished cleanly (server closed socket while still live)
                if (running.get()) {
                    reconnectRequested.set(true)
                }
            }

            val sendJob = launch(Dispatchers.IO) {
                streamMicrophoneToSession(session)
            }

            try {
                receiveJob.join()
            } catch (_: ReconnectSignalException) {
                // Trigger clean reconnect below
            } finally {
                sendJob.cancel()
                receiveJob.cancel()
            }
        }

        return reconnectRequested.get() && running.get()
    }

    @SuppressLint("MissingPermission")
    private suspend fun streamMicrophoneToSession(session: LiveSession) {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            encoding
        )
        if (minBuf <= 0) {
            throw IllegalStateException(context.getString(R.string.translation_mic_init_error))
        }

        val targetBufBytes = max(minBuf * 2, INPUT_CHUNK_SAMPLES * 4 * 2)
        val record = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(INPUT_SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(targetBufBytes)
                .build()
        }.getOrNull()

        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record?.release() }
            throw IllegalStateException(context.getString(R.string.translation_mic_init_error))
        }

        // Always capture from the phone's built-in microphone
        router.findBuiltInMic()?.let { builtInMic ->
            record.setPreferredDevice(builtInMic)
        }

        // Hardware AEC/NS keeps simultaneous speaker output from echoing back into the translator
        val aec = if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        } else {
            null
        }
        val ns = if (NoiseSuppressor.isAvailable()) {
            runCatching {
                NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        } else {
            null
        }

        val readSamples = ShortArray(INPUT_CHUNK_SAMPLES)
        val pcmBytes = ByteArray(INPUT_CHUNK_SAMPLES * 2)
        var lastMeterUpdateNs = 0L

        try {
            record.startRecording()
            while (running.get() && currentCoroutineContext().isActive) {
                val readCount = record.read(readSamples, 0, readSamples.size, AudioRecord.READ_BLOCKING)
                if (readCount <= 0) {
                    if (readCount == AudioRecord.ERROR_INVALID_OPERATION || readCount == AudioRecord.ERROR_DEAD_OBJECT) {
                        throw IllegalStateException(context.getString(R.string.translation_mic_init_error))
                    }
                    continue
                }

                if (isMuted) {
                    continue
                }

                // Update VU meter from live mic while translated audio isn't driving the meter
                val nowNs = System.nanoTime()
                if (!outputQueue.isSpeaking() && nowNs - lastMeterUpdateNs >= 50_000_000L) {
                    lastMeterUpdateNs = nowNs
                    var sumSquares = 0.0
                    for (i in 0 until readCount) {
                        val norm = readSamples[i] / 32768.0
                        sumSquares += norm * norm
                    }
                    val rms = sqrt(sumSquares / readCount).toFloat()
                    val dbfs = AudioDsp.rmsToDbfs(rms)
                    val meter = AudioDsp.dbfsToNormalizedMeter(dbfs)
                    MegaphoneStateHolder.update {
                        it.copy(vuLevel = meter, peakDbfs = dbfs)
                    }
                }

                val payload = if (readCount == INPUT_CHUNK_SAMPLES) {
                    PcmBytesConverter.shortsToLittleEndianBytes(readSamples, readCount, pcmBytes)
                } else {
                    PcmBytesConverter.shortsToLittleEndianBytes(readSamples, readCount)
                }
                session.sendAudioRealtime(InlineData(payload, INPUT_MIME_TYPE))
            }
        } finally {
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching {
                record.stop()
                record.release()
            }
        }
    }

    private fun buildLiveModel(
        sourceLang: VoiceLanguage,
        targetLang: VoiceLanguage
    ) = Firebase.ai.liveModel(
        modelName = LIVE_MODEL_NAME,
        generationConfig = liveGenerationConfig {
            responseModality = ResponseModality.AUDIO
            temperature = 0.2f
            speechConfig = SpeechConfig(voice = Voice(LIVE_VOICE_NAME))
            inputAudioTranscription = AudioTranscriptionConfig()
            outputAudioTranscription = AudioTranscriptionConfig()
            contextWindowCompression = ContextWindowCompressionConfig(
                triggerTokens = 8192,
                slidingWindow = SlidingWindow(targetTokens = 4096)
            )
            realtimeInputConfig = RealtimeInputConfig.builder()
                // NO_INTERRUPT allows the speaker to keep talking continuously while
                // the previous translated phrase finishes playing on the destination speaker.
                .setActivityHandling(RealtimeInputConfig.ActivityHandling.NO_INTERRUPT)
                .setTurnCoverage(RealtimeInputConfig.TurnCoverage.ONLY_ACTIVITY)
                .setAutomaticActivityDetection(
                    ActivityDetectionConfig.builder()
                        .setStartSensitivity(ActivityDetectionConfig.Sensitivity.HIGH)
                        .setEndSensitivity(ActivityDetectionConfig.Sensitivity.HIGH)
                        .setPrefixPaddingMs(120)
                        .setSilenceDurationMs(300)
                        .build()
                )
                .build()
        },
        systemInstruction = content {
            text(TranslationTextHelper.buildSimultaneousSystemPrompt(sourceLang, targetLang))
        }
    )

    private fun ensureFirebaseInitialized() {
        val appContext = context.applicationContext
        if (FirebaseApp.getApps(appContext).firstOrNull() != null) return
        val initialized = FirebaseApp.initializeApp(appContext)
        if (initialized == null) {
            throw IllegalStateException(
                "Firebase is missing in this APK build. Include app/google-services.json " +
                    "(or set the GOOGLE_SERVICES_JSON secret in GitHub Actions) and rebuild."
            )
        }
    }

    private fun isTransientLiveError(e: Exception): Boolean {
        val msg = e.message.orEmpty().lowercase()
        if ("app check" in msg ||
            "400" in msg ||
            "401" in msg ||
            "403" in msg ||
            "invalid argument" in msg ||
            "permission" in msg ||
            "google-services.json" in msg ||
            "not found" in msg
        ) {
            return false
        }
        return e is java.io.IOException ||
            "unavailable" in msg ||
            "timeout" in msg ||
            "deadline" in msg ||
            "overloaded" in msg ||
            "connection" in msg ||
            "closed" in msg ||
            "reset" in msg ||
            "429" in msg ||
            "503" in msg ||
            "504" in msg
    }

    private fun formatActionableError(e: Exception): String {
        val raw = e.localizedMessage?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.translation_error_generic)
        return if (raw.contains("app check", ignoreCase = true)) {
            "$raw Ensure firebase_applet_config.xml (RECAPTCHA_SITE_KEY) is included in this build or register this device's debug token in Firebase App Check."
        } else {
            raw
        }
    }

    private fun surfaceFatalError(message: String) {
        MegaphoneStateHolder.update {
            it.copy(
                errorMessage = message,
                translationState = it.translationState.copy(
                    phase = TranslationPhase.ERROR,
                    errorMessage = message,
                    statusNote = null
                )
            )
        }
    }

    private fun backoffDelayMs(attempt: Int): Long {
        return when (attempt) {
            1 -> 500L
            2 -> 1000L
            3 -> 2000L
            else -> 4000L
        }
    }

    private class ReconnectSignalException : RuntimeException()
}
