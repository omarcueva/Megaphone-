package com.example.audio

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.max

private const val TAG = "OnDeviceLiveTranslator"
private const val GOOGLE_TTS_ENGINE = "com.google.android.tts"
private const val TTS_INIT_TIMEOUT_MS = 10_000L
private const val TTS_SYNTH_TIMEOUT_MS = 10_000L
private const val TTS_FILE_FLUSH_RETRY_MS = 50L
private const val MAX_RAW_TTS_BYTES = 16 * 1024 * 1024
private const val LOCAL_ECHO_COOLDOWN_MS = 350L
private const val SILENCE_REARM_DELAY_MS = 160L
private const val BUSY_RECREATE_DELAY_MS = 500L

/**
 * Reliable, zero-App-Check simultaneous voice translation engine for Mic (broadcast) mode.
 *
 * Pipeline:
 * 1. Android [SpeechRecognizer] streams live partial hypotheses continuously on the Main thread.
 * 2. [IncrementalClauseSegmenter] emits natural clauses *while* the speaker is still talking.
 * 3. [OnDeviceVoiceTranslator] (Google ML Kit Translate) translates each clause locally in ~20–50 ms
 *    after a one-time ~30 MB language model download — no Firebase, no App Check, no API keys,
 *    and no rate limits or server handshake failures.
 * 4. [TextToSpeech.synthesizeToFile] renders each translated phrase to a PCM16 WAV file parsed by
 *    [WavPcmParser] and fed into [LiveAudioOutputQueue], delivering strictly paced 20 ms audio
 *    frames to BOTH the local/Bluetooth speaker and connected Android Speaker devices.
 */
class OnDeviceLiveTranslatorEngine(
    private val context: Context,
    private val router: BluetoothAudioRouter
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val segmenter = IncrementalClauseSegmenter()

    private val outputQueue = LiveAudioOutputQueue(
        router = router,
        onSpeakingChanged = { nowSpeaking ->
            if (!nowSpeaking) {
                lastLocalSpeechEndedMs = System.currentTimeMillis()
            }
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

    private val translator = OnDeviceVoiceTranslator(
        onDownloadStatusChanged = { isDownloading, pairLabel ->
            if (!running.get()) return@OnDeviceVoiceTranslator
            MegaphoneStateHolder.update { state ->
                state.copy(
                    translationState = state.translationState.copy(
                        phase = when {
                            isDownloading -> TranslationPhase.CONNECTING
                            isMuted -> TranslationPhase.IDLE
                            outputQueue.isSpeaking() -> TranslationPhase.SPEAKING
                            else -> TranslationPhase.LISTENING
                        },
                        statusNote = if (isDownloading) {
                            context.getString(R.string.translation_downloading_model_fmt, pairLabel)
                        } else {
                            null
                        },
                        errorMessage = null
                    )
                )
            }
        }
    )

    private var phraseChannel: Channel<String>? = null
    private var pipelineJob: Job? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var rearmRunnable: Runnable? = null

    private val ttsInitMutex = Mutex()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady: Boolean = false

    @Volatile
    private var configuredTtsCode: String? = null

    @Volatile
    private var activeTtsEngineName: String? = null

    @Volatile
    private var lastTtsInitError: String? = null

    @Volatile
    private var preferOfflineRecognition: Boolean = false

    @Volatile
    private var consecutiveNetworkErrors: Int = 0

    @Volatile
    private var lastLocalSpeechEndedMs: Long = 0L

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
            if (muted) {
                segmenter.reset()
                drainPhraseQueue()
                cancelListeningOnMain()
                mainHandler.post { runCatching { tts?.stop() } }
            } else {
                scheduleListening(delayMs = 100L, recreate = false, gen = sessionGeneration.get())
            }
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
            restartSession()
        }
    }

    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            surfaceFatalError(context.getString(R.string.permission_mic_body))
            return false
        }

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            surfaceFatalError(context.getString(R.string.translation_stt_unavailable))
            return false
        }

        if (running.getAndSet(true)) return true

        consecutiveNetworkErrors = 0
        preferOfflineRecognition = false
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

        restartSession()
        return true
    }

    fun stop() {
        running.set(false)
        sessionGeneration.incrementAndGet()
        pipelineJob?.cancel()
        pipelineJob = null
        phraseChannel?.close()
        phraseChannel = null
        segmenter.reset()
        destroyRecognizerOnMain()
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
        translator.close()
        mainHandler.post {
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
            ttsReady = false
            configuredTtsCode = null
            activeTtsEngineName = null
        }
        engineScope.cancel()
    }

    private fun restartSession() {
        val gen = sessionGeneration.incrementAndGet()
        pipelineJob?.cancel()
        phraseChannel?.close()
        outputQueue.clear()
        segmenter.reset()
        destroyRecognizerOnMain()

        val sourceLang = TranslationLanguages.findByCode(inputLanguageCode)
        val targetLang = TranslationLanguages.findByCode(outputLanguageCode)
        val channel = Channel<String>(
            capacity = 12,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        phraseChannel = channel

        pipelineJob = engineScope.launch {
            try {
                // Prepare ML Kit offline model pair and warm up local TTS in parallel
                val modelJob = launch {
                    translator.prepare(sourceLang, targetLang)
                }
                val ttsJob = launch {
                    ensureTtsReady(targetLang, gen)
                }
                modelJob.join()
                ttsJob.join()

                if (!isSessionActive(gen)) return@launch

                MegaphoneStateHolder.update { state ->
                    state.copy(
                        errorMessage = null,
                        translationState = state.translationState.copy(
                            phase = if (isMuted) TranslationPhase.IDLE else TranslationPhase.LISTENING,
                            statusNote = if (ttsReady || isMuted) null else state.translationState.statusNote,
                            errorMessage = null
                        )
                    )
                }

                if (!isMuted) {
                    scheduleListening(delayMs = 50L, recreate = true, gen = gen)
                }

                for (phrase in channel) {
                    if (!isSessionActive(gen)) break
                    if (isMuted) continue
                    handlePhrase(phrase, sourceLang, targetLang, gen)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Timed out downloading translation model", e)
                if (isSessionActive(gen)) {
                    surfaceFatalError(context.getString(R.string.translation_model_download_error))
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to prepare on-device translator", e)
                if (isSessionActive(gen)) {
                    val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.translation_model_download_error)
                    surfaceFatalError(msg)
                }
            }
        }
    }

    private suspend fun handlePhrase(
        phrase: String,
        sourceLang: VoiceLanguage,
        targetLang: VoiceLanguage,
        gen: Long
    ) {
        val cleaned = phrase.trim()
        if (cleaned.isEmpty()) return

        if (!outputQueue.isSpeaking()) {
            MegaphoneStateHolder.update {
                it.copy(
                    translationState = it.translationState.copy(
                        phase = TranslationPhase.TRANSLATING,
                        lastHeardText = cleaned
                    )
                )
            }
        } else {
            MegaphoneStateHolder.update {
                it.copy(
                    translationState = it.translationState.copy(lastHeardText = cleaned)
                )
            }
        }

        val translated = try {
            translator.translate(cleaned, sourceLang, targetLang)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "On-device translation failed", e)
            if (isSessionActive(gen)) {
                MegaphoneStateHolder.update {
                    it.copy(
                        translationState = it.translationState.copy(
                            phase = if (outputQueue.isSpeaking()) TranslationPhase.SPEAKING else TranslationPhase.LISTENING,
                            statusNote = e.localizedMessage ?: context.getString(R.string.translation_error_generic)
                        )
                    )
                }
            }
            return
        }

        if (translated.isBlank() || !isSessionActive(gen) || isMuted) {
            resetToListeningIfIdle()
            return
        }

        MegaphoneStateHolder.update {
            it.copy(
                translationState = it.translationState.copy(
                    lastHeardText = cleaned,
                    lastTranslatedText = translated,
                    statusNote = null,
                    errorMessage = null
                )
            )
        }

        synthesizeAndEnqueue(translated, targetLang, gen)
    }

    private fun isEchoSuppressed(): Boolean {
        val playingLocally = playOnLocalOutput || !BluetoothPeerManager.hasConnectedPeers()
        if (!playingLocally) return false
        if (outputQueue.isSpeaking()) return true
        val elapsed = System.currentTimeMillis() - lastLocalSpeechEndedMs
        return elapsed in 0 until LOCAL_ECHO_COOLDOWN_MS
    }

    private fun scheduleListening(delayMs: Long, recreate: Boolean, gen: Long) {
        mainHandler.post {
            rearmRunnable?.let { mainHandler.removeCallbacks(it) }
            val runnable = Runnable {
                if (!isSessionActive(gen) || isMuted) return@Runnable
                startListeningOnMain(recreate = recreate, gen = gen)
            }
            rearmRunnable = runnable
            if (delayMs <= 0L) {
                mainHandler.post(runnable)
            } else {
                mainHandler.postDelayed(runnable, delayMs)
            }
        }
    }

    private fun startListeningOnMain(recreate: Boolean, gen: Long) {
        if (!isSessionActive(gen) || isMuted) return
        if (recreate || speechRecognizer == null) {
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = runCatching {
                SpeechRecognizer.createSpeechRecognizer(context)
            }.getOrNull()
        }

        val recognizer = speechRecognizer
        if (recognizer == null) {
            surfaceFatalError(context.getString(R.string.translation_stt_unavailable))
            return
        }

        val sourceLang = TranslationLanguages.findByCode(inputLanguageCode)
        recognizer.setRecognitionListener(createRecognitionListener(gen, sourceLang.code))

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, sourceLang.code)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, sourceLang.code)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 800L)
            if (preferOfflineRecognition) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

        val started = runCatching {
            recognizer.startListening(intent)
        }.isSuccess

        if (!started) {
            scheduleListening(delayMs = BUSY_RECREATE_DELAY_MS, recreate = true, gen = gen)
        }
    }

    private fun createRecognitionListener(gen: Long, sourceCode: String): RecognitionListener {
        return object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!isSessionActive(gen) || isMuted) return
                consecutiveNetworkErrors = 0
                MegaphoneStateHolder.update { state ->
                    if (state.translationState.phase == TranslationPhase.CONNECTING) {
                        state.copy(
                            translationState = state.translationState.copy(phase = TranslationPhase.LISTENING)
                        )
                    } else {
                        state
                    }
                }
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
                if (!isSessionActive(gen) || isMuted || outputQueue.isSpeaking()) return
                // Android rmsdB typically ranges from -2 dB (quiet) to +10 dB (loud voice)
                val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                val dbfs = (-52f + normalized * 48f).coerceIn(-54f, 0f)
                MegaphoneStateHolder.update {
                    it.copy(vuLevel = normalized, peakDbfs = dbfs)
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (!isSessionActive(gen) || isMuted) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isEmpty()) return

                if (isEchoSuppressed()) {
                    return
                }

                MegaphoneStateHolder.update {
                    it.copy(
                        translationState = it.translationState.copy(partialHeardText = partial)
                    )
                }

                val clauses = segmenter.onPartial(partial, sourceCode)
                for (clause in clauses) {
                    phraseChannel?.trySend(clause)
                }
            }

            override fun onResults(results: Bundle?) {
                if (!isSessionActive(gen)) return
                val finalText = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()

                if (!isMuted && !isEchoSuppressed()) {
                    val tailClauses = segmenter.onFinal(finalText, sourceCode)
                    for (clause in tailClauses) {
                        phraseChannel?.trySend(clause)
                    }
                } else {
                    segmenter.reset()
                }

                MegaphoneStateHolder.update {
                    it.copy(
                        translationState = it.translationState.copy(partialHeardText = "")
                    )
                }

                if (!isMuted) {
                    scheduleListening(delayMs = SILENCE_REARM_DELAY_MS, recreate = false, gen = gen)
                }
            }

            override fun onError(error: Int) {
                if (!isSessionActive(gen) || isMuted) return
                segmenter.reset()
                MegaphoneStateHolder.update {
                    it.copy(
                        translationState = it.translationState.copy(partialHeardText = "")
                    )
                }

                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        scheduleListening(delayMs = SILENCE_REARM_DELAY_MS, recreate = false, gen = gen)
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                    SpeechRecognizer.ERROR_CLIENT,
                    SpeechRecognizer.ERROR_SERVER -> {
                        scheduleListening(delayMs = BUSY_RECREATE_DELAY_MS, recreate = true, gen = gen)
                    }
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                        consecutiveNetworkErrors++
                        if (consecutiveNetworkErrors >= 2) {
                            preferOfflineRecognition = true
                        }
                        val backoff = (500L * max(1, consecutiveNetworkErrors)).coerceAtMost(2500L)
                        scheduleListening(delayMs = backoff, recreate = true, gen = gen)
                    }
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        surfaceFatalError(context.getString(R.string.permission_mic_body))
                    }
                    else -> {
                        scheduleListening(delayMs = 400L, recreate = true, gen = gen)
                    }
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        }
    }

    private fun cancelListeningOnMain() {
        mainHandler.post {
            rearmRunnable?.let { mainHandler.removeCallbacks(it) }
            rearmRunnable = null
            runCatching { speechRecognizer?.cancel() }
        }
    }

    private fun destroyRecognizerOnMain() {
        mainHandler.post {
            rearmRunnable?.let { mainHandler.removeCallbacks(it) }
            rearmRunnable = null
            runCatching {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            }
            speechRecognizer = null
        }
    }

    private fun drainPhraseQueue() {
        val ch = phraseChannel ?: return
        while (ch.tryReceive().isSuccess) {
            // discard stale buffered phrases on mute
        }
    }

    private data class TtsSynthOutcome(
        val completed: Boolean,
        val errorCode: Int?,
        val stopped: Boolean
    )

    private data class TtsInitAttempt(
        val engine: TextToSpeech,
        val status: Int
    )

    private fun resolveCandidateTtsEngines(): List<String?> {
        val candidates = LinkedHashSet<String?>()
        candidates.add(null) // system default engine first
        candidates.add(GOOGLE_TTS_ENGINE)
        runCatching {
            val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
            val resolved = context.packageManager.queryIntentServices(intent, 0)
            for (info in resolved) {
                val pkg = info.serviceInfo?.packageName
                if (!pkg.isNullOrBlank()) {
                    candidates.add(pkg)
                }
            }
        }
        return candidates.toList()
    }

    private suspend fun initTtsCandidate(enginePackage: String?): TtsInitAttempt? {
        val appContext = context.applicationContext
        var createdEngine: TextToSpeech? = null
        val attempt = withTimeoutOrNull(TTS_INIT_TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<TtsInitAttempt?> { cont ->
                    val resumed = AtomicBoolean(false)
                    val listener = TextToSpeech.OnInitListener { status ->
                        val initialized = createdEngine
                        if (initialized != null && resumed.compareAndSet(false, true)) {
                            cont.resume(TtsInitAttempt(initialized, status))
                        }
                    }
                    val engine = try {
                        if (enginePackage == null) {
                            TextToSpeech(appContext, listener)
                        } else {
                            TextToSpeech(appContext, listener, enginePackage)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed creating TTS engine=${enginePackage ?: "default"}", e)
                        if (resumed.compareAndSet(false, true)) {
                            cont.resume(null)
                        }
                        return@suspendCancellableCoroutine
                    }
                    createdEngine = engine
                    cont.invokeOnCancellation {
                        if (resumed.compareAndSet(false, true)) {
                            mainHandler.post { runCatching { engine.shutdown() } }
                        }
                    }
                }
            }
        }
        if (attempt == null) {
            val orphaned = createdEngine
            if (orphaned != null) {
                withContext(Dispatchers.Main) {
                    runCatching { orphaned.shutdown() }
                }
            }
        }
        return attempt
    }

    private suspend fun ensureTtsReady(targetLang: VoiceLanguage, gen: Long): Boolean {
        return ttsInitMutex.withLock {
            if (ttsReady && tts != null) {
                configureTtsLanguage(targetLang)
                return@withLock true
            }
            if (!isSessionActive(gen)) return@withLock false

            val existing = tts
            if (existing != null) {
                withContext(Dispatchers.Main) {
                    runCatching { existing.shutdown() }
                }
                tts = null
                ttsReady = false
                configuredTtsCode = null
                activeTtsEngineName = null
            }

            val failures = mutableListOf<String>()
            for (candidate in resolveCandidateTtsEngines()) {
                if (!isSessionActive(gen)) return@withLock false
                val label = candidate ?: "default"
                val attempt = initTtsCandidate(candidate)
                if (attempt != null && attempt.status == TextToSpeech.SUCCESS) {
                    tts = attempt.engine
                    ttsReady = true
                    configuredTtsCode = null
                    activeTtsEngineName = runCatching { attempt.engine.defaultEngine }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: label
                    lastTtsInitError = null
                    Log.i(TAG, "TextToSpeech initialized using engine=$activeTtsEngineName (candidate=$label)")
                    configureTtsLanguage(targetLang)
                    return@withLock true
                }

                if (attempt != null) {
                    failures.add("$label:status=${attempt.status}")
                    withContext(Dispatchers.Main) {
                        runCatching { attempt.engine.shutdown() }
                    }
                } else {
                    failures.add("$label:timeout")
                }
            }

            val errorSummary = failures.joinToString(", ").ifBlank { "no engine" }
            lastTtsInitError = errorSummary
            Log.e(TAG, "TextToSpeech failed to initialize across candidates ($errorSummary)")
            if (isSessionActive(gen) && !isMuted) {
                MegaphoneStateHolder.update {
                    it.copy(
                        translationState = it.translationState.copy(
                            statusNote = "TTS init failed ($errorSummary)"
                        )
                    )
                }
            }
            false
        }
    }

    private suspend fun configureTtsLanguage(targetLang: VoiceLanguage) {
        if (configuredTtsCode.equals(targetLang.code, ignoreCase = true)) return
        val engine = tts ?: return
        val result = withContext(Dispatchers.Main) {
            var res = runCatching { engine.setLanguage(targetLang.toLocale()) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                val baseLocale = Locale.forLanguageTag(targetLang.code.substringBefore('-'))
                res = runCatching { engine.setLanguage(baseLocale) }.getOrDefault(res)
            }
            res
        }
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            if (!isMuted && running.get()) {
                MegaphoneStateHolder.update {
                    it.copy(
                        translationState = it.translationState.copy(
                            statusNote = context.getString(
                                R.string.translation_tts_lang_missing_fmt,
                                targetLang.englishName
                            )
                        )
                    )
                }
            }
        } else {
            configuredTtsCode = targetLang.code
        }
    }

    private suspend fun synthesizeAndEnqueue(text: String, targetLang: VoiceLanguage, gen: Long) {
        if (!isSessionActive(gen) || isMuted) {
            resetToListeningIfIdle()
            return
        }
        if (!ensureTtsReady(targetLang, gen) || !isSessionActive(gen) || isMuted) {
            resetToListeningIfIdle()
            return
        }
        val engine = tts ?: run {
            resetToListeningIfIdle()
            return
        }
        val utteranceId = "lingote_ondevice_${UUID.randomUUID()}"
        val tempWav = File(context.cacheDir, "$utteranceId.wav")
        runCatching { tempWav.parentFile?.mkdirs() }

        val rawLock = Any()
        val rawStream = ByteArrayOutputStream()
        var rawSampleRateHz = 0
        var rawAudioFormat = 0
        var rawChannelCount = 0
        var rawOverflow = false

        val outcome: TtsSynthOutcome? = try {
            withTimeoutOrNull(TTS_SYNTH_TIMEOUT_MS) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine<TtsSynthOutcome> { cont ->
                        val resumed = AtomicBoolean(false)
                        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(id: String?) {}

                            override fun onBeginSynthesis(
                                id: String?,
                                sampleRateInHz: Int,
                                audioFormat: Int,
                                channelCount: Int
                            ) {
                                if (id != utteranceId) return
                                synchronized(rawLock) {
                                    rawSampleRateHz = sampleRateInHz
                                    rawAudioFormat = audioFormat
                                    rawChannelCount = channelCount
                                    rawStream.reset()
                                    rawOverflow = false
                                }
                            }

                            override fun onAudioAvailable(id: String?, audio: ByteArray?) {
                                if (id != utteranceId || audio == null || audio.isEmpty()) return
                                synchronized(rawLock) {
                                    if (!rawOverflow && rawStream.size() + audio.size <= MAX_RAW_TTS_BYTES) {
                                        rawStream.write(audio)
                                    } else {
                                        rawOverflow = true
                                    }
                                }
                            }

                            override fun onDone(id: String?) {
                                if (id == utteranceId && resumed.compareAndSet(false, true)) {
                                    cont.resume(TtsSynthOutcome(completed = true, errorCode = null, stopped = false))
                                }
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(id: String?) {
                                if (id == utteranceId && resumed.compareAndSet(false, true)) {
                                    cont.resume(
                                        TtsSynthOutcome(
                                            completed = false,
                                            errorCode = TextToSpeech.ERROR,
                                            stopped = false
                                        )
                                    )
                                }
                            }

                            override fun onError(id: String?, errorCode: Int) {
                                if (id == utteranceId && resumed.compareAndSet(false, true)) {
                                    cont.resume(TtsSynthOutcome(completed = false, errorCode = errorCode, stopped = false))
                                }
                            }

                            override fun onStop(id: String?, interrupted: Boolean) {
                                if (id == utteranceId && resumed.compareAndSet(false, true)) {
                                    cont.resume(TtsSynthOutcome(completed = false, errorCode = null, stopped = true))
                                }
                            }
                        })

                        val params = Bundle().apply {
                            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
                        }
                        val enqueue = runCatching {
                            engine.synthesizeToFile(text, params, tempWav, utteranceId)
                        }.getOrDefault(TextToSpeech.ERROR)
                        if (enqueue != TextToSpeech.SUCCESS && resumed.compareAndSet(false, true)) {
                            cont.resume(TtsSynthOutcome(completed = false, errorCode = enqueue, stopped = false))
                        }

                        cont.invokeOnCancellation {
                            mainHandler.post { runCatching { engine.stop() } }
                            runCatching { tempWav.delete() }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            runCatching { tempWav.delete() }
            throw e
        }

        val rawBytes: ByteArray
        val streamRate: Int
        val streamFormat: Int
        val streamChannels: Int
        val streamOverflow: Boolean
        synchronized(rawLock) {
            rawBytes = rawStream.toByteArray()
            streamRate = rawSampleRateHz
            streamFormat = rawAudioFormat
            streamChannels = rawChannelCount
            streamOverflow = rawOverflow
        }

        var wavBytes: ByteArray? = null
        var silentStream: PcmWavAudio? = null
        var silentWav: PcmWavAudio? = null
        try {
            if (!isSessionActive(gen) || isMuted) {
                return
            }

            // Path 1: prefer audible in-memory PCM/float chunks captured via onBeginSynthesis + onAudioAvailable.
            if (!streamOverflow && rawBytes.isNotEmpty()) {
                val rawParsed = TtsAudioDecoder.decodeCapturedBytes(
                    bytes = rawBytes,
                    sampleRateHz = streamRate,
                    encoding = streamFormat,
                    channelCount = streamChannels
                )
                if (rawParsed != null) {
                    if (TtsAudioDecoder.hasAudibleAudio(rawParsed.monoSamples)) {
                        if (isSessionActive(gen) && !isMuted) {
                            if (!outputQueue.isRunning()) {
                                outputQueue.start()
                            }
                            Log.i(
                                TAG,
                                "Enqueuing raw TTS audio (${rawParsed.monoSamples.size} samples @ ${rawParsed.sampleRateHz}Hz, peers=${BluetoothPeerManager.hasConnectedPeers()})"
                            )
                            outputQueue.enqueue(rawParsed.monoSamples, rawParsed.sampleRateHz)
                        }
                        return
                    } else {
                        silentStream = rawParsed
                    }
                }
            }

            // Path 2: fall back to WAV file written by synthesizeToFile (with one brief flush retry).
            if (tempWav.exists() && tempWav.length() <= 44L && outcome?.completed == true) {
                delay(TTS_FILE_FLUSH_RETRY_MS)
            }
            if (!isSessionActive(gen) || isMuted) return

            wavBytes = withContext(Dispatchers.IO) {
                if (tempWav.exists()) runCatching { tempWav.readBytes() }.getOrNull() else null
            }
            val parsedWav = wavBytes?.let { WavPcmParser.parse(it) }
            if (parsedWav != null) {
                if (TtsAudioDecoder.hasAudibleAudio(parsedWav.monoSamples)) {
                    if (isSessionActive(gen) && !isMuted) {
                        if (!outputQueue.isRunning()) {
                            outputQueue.start()
                        }
                        Log.i(
                            TAG,
                            "Enqueuing WAV TTS audio (${parsedWav.monoSamples.size} samples @ ${parsedWav.sampleRateHz}Hz, peers=${BluetoothPeerManager.hasConnectedPeers()})"
                        )
                        outputQueue.enqueue(parsedWav.monoSamples, parsedWav.sampleRateHz)
                    }
                    return
                } else {
                    silentWav = parsedWav
                }
            }
        } finally {
            runCatching { tempWav.delete() }
        }

        if (!isSessionActive(gen) || isMuted) return

        // Path 3: if no Android Speaker peers are connected, let the engine speak locally as a last resort.
        if (!BluetoothPeerManager.hasConnectedPeers()) {
            Log.w(TAG, "No connected peers; attempting local engine.speak() fallback")
            if (speakLocallyFallback(engine, text, utteranceId, gen)) {
                return
            }
        }

        if (!isSessionActive(gen) || isMuted) return

        val engineLabel = activeTtsEngineName ?: "default"
        val diagnostic = when {
            outcome == null -> "TTS timed out ($engineLabel)"
            outcome.stopped -> "TTS synthesis interrupted ($engineLabel)"
            outcome.errorCode != null -> "TTS error ${outcome.errorCode} ($engineLabel)"
            silentStream != null || silentWav != null -> "TTS produced silence ($engineLabel)"
            wavBytes != null && wavBytes.isNotEmpty() -> "TTS audio unreadable (${WavPcmParser.describeHeader(wavBytes)})"
            rawBytes.isNotEmpty() -> "TTS stream unreadable (fmt=$streamFormat rate=$streamRate ch=$streamChannels bytes=${rawBytes.size})"
            else -> "TTS produced no audio ($engineLabel)"
        }
        Log.w(TAG, "TTS dual capture failed: $diagnostic")
        MegaphoneStateHolder.update {
            it.copy(
                translationState = it.translationState.copy(
                    statusNote = diagnostic
                )
            )
        }
        resetToListeningIfIdle()
    }

    private suspend fun speakLocallyFallback(
        engine: TextToSpeech,
        text: String,
        baseUtteranceId: String,
        gen: Long
    ): Boolean {
        val speakId = "${baseUtteranceId}_speak"
        val outcome: TtsSynthOutcome? = try {
            withTimeoutOrNull(TTS_SYNTH_TIMEOUT_MS) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine<TtsSynthOutcome> { cont ->
                        val resumed = AtomicBoolean(false)
                        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(id: String?) {
                                if (id == speakId && isSessionActive(gen) && !isMuted) {
                                    MegaphoneStateHolder.update {
                                        it.copy(
                                            translationState = it.translationState.copy(phase = TranslationPhase.SPEAKING)
                                        )
                                    }
                                }
                            }

                            override fun onDone(id: String?) {
                                if (id == speakId && resumed.compareAndSet(false, true)) {
                                    cont.resume(TtsSynthOutcome(completed = true, errorCode = null, stopped = false))
                                }
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(id: String?) {
                                if (id == speakId && resumed.compareAndSet(false, true)) {
                                    cont.resume(
                                        TtsSynthOutcome(
                                            completed = false,
                                            errorCode = TextToSpeech.ERROR,
                                            stopped = false
                                        )
                                    )
                                }
                            }

                            override fun onError(id: String?, errorCode: Int) {
                                if (id == speakId && resumed.compareAndSet(false, true)) {
                                    cont.resume(TtsSynthOutcome(completed = false, errorCode = errorCode, stopped = false))
                                }
                            }

                            override fun onStop(id: String?, interrupted: Boolean) {
                                if (id == speakId && resumed.compareAndSet(false, true)) {
                                    cont.resume(TtsSynthOutcome(completed = false, errorCode = null, stopped = true))
                                }
                            }
                        })

                        val params = Bundle().apply {
                            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, speakId)
                        }
                        val enqueue = runCatching {
                            engine.speak(text, TextToSpeech.QUEUE_ADD, params, speakId)
                        }.getOrDefault(TextToSpeech.ERROR)
                        if (enqueue != TextToSpeech.SUCCESS && resumed.compareAndSet(false, true)) {
                            cont.resume(TtsSynthOutcome(completed = false, errorCode = enqueue, stopped = false))
                        }

                        cont.invokeOnCancellation {
                            mainHandler.post { runCatching { engine.stop() } }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            lastLocalSpeechEndedMs = System.currentTimeMillis()
            resetToListeningIfIdle()
        }
        return outcome?.completed == true || outcome?.stopped == true
    }

    private fun isSessionActive(gen: Long): Boolean {
        return running.get() && sessionGeneration.get() == gen
    }

    private fun resetToListeningIfIdle() {
        if (!running.get() || isMuted) return
        MegaphoneStateHolder.update { state ->
            if (outputQueue.isSpeaking()) state
            else state.copy(
                translationState = state.translationState.copy(phase = TranslationPhase.LISTENING)
            )
        }
    }

    private fun surfaceFatalError(message: String) {
        val snackbarSummary = message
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
}
