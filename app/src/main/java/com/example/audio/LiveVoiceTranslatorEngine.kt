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
import com.example.AppCheckDiagnostics
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AudioTranscriptionConfig
import com.google.firebase.ai.type.InlineData
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.LiveServerContent
import com.google.firebase.ai.type.LiveServerGoAway
import com.google.firebase.ai.type.LiveSession
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.RealtimeInputConfig
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.ServiceConnectionHandshakeFailedException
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
private const val INPUT_SAMPLE_RATE_HZ = 16000
private const val INPUT_CHUNK_SAMPLES = 1600 // 100 ms @ 16 kHz mono PCM16
private const val INPUT_MIME_TYPE = "audio/pcm;rate=16000"
private const val DEFAULT_OUTPUT_SAMPLE_RATE_HZ = 24000
private const val CONNECT_TIMEOUT_MS = 10_000L
private const val MAX_TRANSIENT_RECONNECTS = 3

/**
 * Simultaneous speech-to-speech live translation engine for Mic (broadcast) mode.
 *
 * Strategy:
 * 1. Connects to the Gemini Live API via progressive handshake profiles (starting with
 *    `gemini-4-live` + `NO_INTERRUPT` + transcriptions, falling back to minimal `gemini-4-live`,
 *    then `gemini-3.8-live`) so unsupported optional setup fields never break the connection.
 * 2. When a Live session connects, keeps the mic open continuously with [AudioRecord] and streams
 *    16 kHz PCM16 audio while receiving 24 kHz translated speech into [LiveAudioOutputQueue]
 *    (playing locally and fanning out strictly paced 16 kHz frames to connected Android speakers).
 * 3. If the server closes every Live WebSocket handshake with
 *    [ServiceConnectionHandshakeFailedException] ("Channel was closed by the server."), seamlessly
 *    switches to [PipelinedVoiceTranslator] (continuous VAD + `gemini-3.5-flash-lite` audio
 *    translation + timed TTS WAV → [LiveAudioOutputQueue]) with an honest amber status note.
 *    Non-transient errors (App Check, HTTP 400/401/403, missing Firebase config) are always
 *    surfaced transparently in red.
 */
@OptIn(PublicPreviewAPI::class)
class LiveVoiceTranslatorEngine(
    private val context: Context,
    private val router: BluetoothAudioRouter
) {
    private data class LiveConnectProfile(
        val modelName: String,
        val enableTranscriptions: Boolean,
        val enableNoInterrupt: Boolean,
        val label: String
    )

    private val connectProfiles = listOf(
        LiveConnectProfile("gemini-4-live", enableTranscriptions = true, enableNoInterrupt = true, label = "gemini-4-live/no-interrupt"),
        LiveConnectProfile("gemini-4-live", enableTranscriptions = true, enableNoInterrupt = false, label = "gemini-4-live/transcriptions"),
        LiveConnectProfile("gemini-4-live", enableTranscriptions = false, enableNoInterrupt = false, label = "gemini-4-live/minimal"),
        LiveConnectProfile("gemini-3.8-live", enableTranscriptions = true, enableNoInterrupt = false, label = "gemini-3.8-live/transcriptions")
    )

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

    private val pipelinedTranslator by lazy {
        PipelinedVoiceTranslator(
            context = context,
            router = router,
            outputQueue = outputQueue,
            isRunning = { running.get() },
            isMuted = { isMuted },
            onFatalError = { msg -> surfaceFatalError(msg) }
        )
    }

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
        var activeProfileIndex = 0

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

                val connectResult = connectWithProgressiveFallback(
                    sourceLang = sourceLang,
                    targetLang = targetLang,
                    startIndex = activeProfileIndex
                )

                val session = connectResult?.first
                if (session == null) {
                    // Every Live WebSocket handshake was closed by the server -> switch cleanly to
                    // continuous pipelined audio translation so mic audio is captured & broadcast.
                    Log.w(TAG, "All Gemini Live WebSocket profiles rejected handshake; switching to continuous pipelined mode.")
                    pipelinedTranslator.run(sourceLang, targetLang)
                    return
                }

                activeProfileIndex = connectResult.second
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
                    Log.w(TAG, "Gemini Live timed out repeatedly; switching to continuous pipelined mode.")
                    pipelinedTranslator.run(sourceLang, targetLang)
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
                    Log.w(TAG, "Gemini Live exhausted reconnects; switching to continuous pipelined mode.")
                    pipelinedTranslator.run(sourceLang, targetLang)
                    return
                }
                delay(backoffDelayMs(attempt))
            }
        }
    }

    /**
     * Tries Live API profiles from richest to minimal. Returns null ONLY when the server
     * rejects the WebSocket handshake across all profiles with [ServiceConnectionHandshakeFailedException]
     * (so the caller can engage continuous pipelined mode). Non-handshake fatal errors
     * (App Check, 401/403, missing FirebaseApp) are rethrown immediately.
     */
    private suspend fun connectWithProgressiveFallback(
        sourceLang: VoiceLanguage,
        targetLang: VoiceLanguage,
        startIndex: Int
    ): Pair<LiveSession, Int>? {
        val safeStart = startIndex.coerceIn(0, connectProfiles.lastIndex)
        for (idx in safeStart until connectProfiles.size) {
            currentCoroutineContext().ensureActive()
            val profile = connectProfiles[idx]
            try {
                Log.i(TAG, "Connecting Gemini Live profile=${profile.label}")
                val model = buildLiveModel(sourceLang, targetLang, profile)
                val session = withTimeout(CONNECT_TIMEOUT_MS) { model.connect() }
                Log.i(TAG, "Gemini Live connected using profile=${profile.label}")
                return session to idx
            } catch (e: CancellationException) {
                throw e
            } catch (e: ServiceConnectionHandshakeFailedException) {
                val msg = e.message.orEmpty()
                if (msg.contains("app check", ignoreCase = true) ||
                    msg.contains("403") ||
                    msg.contains("401") ||
                    msg.contains("permission", ignoreCase = true)
                ) {
                    throw e
                }
                Log.w(TAG, "Live handshake failed for ${profile.label}: $msg")
            }
        }
        return null
    }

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
                        else -> Unit
                    }
                }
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

        router.findBuiltInMic()?.let { record.setPreferredDevice(it) }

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

                if (isMuted) continue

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
        targetLang: VoiceLanguage,
        profile: LiveConnectProfile
    ) = Firebase.ai.liveModel(
        modelName = profile.modelName,
        generationConfig = liveGenerationConfig {
            responseModality = ResponseModality.AUDIO
            if (profile.enableTranscriptions) {
                inputAudioTranscription = AudioTranscriptionConfig()
                outputAudioTranscription = AudioTranscriptionConfig()
            }
            if (profile.enableNoInterrupt) {
                realtimeInputConfig = RealtimeInputConfig.builder()
                    .setActivityHandling(RealtimeInputConfig.ActivityHandling.NO_INTERRUPT)
                    .build()
            }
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

    private suspend fun formatActionableError(e: Exception): String {
        val raw = e.localizedMessage?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.translation_error_generic)
        return if (raw.contains("app check", ignoreCase = true)) {
            AppCheckDiagnostics.buildActionableError(context, raw)
        } else {
            raw
        }
    }

    private fun surfaceFatalError(message: String) {
        val snackbarSummary = message
            .substringBefore(" [")
            .substringBefore(". ")
            .trim()
            .let { if (it.length > 96) it.take(95).trimEnd() + "…" else it }
            .ifBlank { context.getString(R.string.translation_error_generic) }

        MegaphoneStateHolder.update {
            it.copy(
                errorMessage = snackbarSummary,
                vuLevel = 0f,
                peakDbfs = -54f,
                translationState = it.translationState.copy(
                    phase = TranslationPhase.ERROR,
                    errorMessage = message,
                    statusNote = null
                )
            )
        }
    }

    private fun backoffDelayMs(attempt: Int): Long = when (attempt) {
        1 -> 500L
        2 -> 1000L
        else -> 2000L
    }

    private class ReconnectSignalException : RuntimeException()
}
