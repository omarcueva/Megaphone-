package com.example.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.sqrt

private const val TAG = "PipelinedVoiceTranslator"
private const val SAMPLE_RATE_HZ = 16000
private const val FRAME_SAMPLES = 800 // 50 ms @ 16 kHz mono PCM16
private const val PRIMARY_TIMEOUT_MS = 12_000L
private const val FALLBACK_TIMEOUT_MS = 25_000L
private const val TTS_INIT_TIMEOUT_MS = 4_000L
private const val TTS_SYNTH_TIMEOUT_MS = 6_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

/**
 * Continuous pipelined voice translator used automatically when a Gemini Live WebSocket
 * handshake is rejected/closed by the server.
 *
 * - Keeps the microphone open continuously with [AudioRecord] + [StreamingVadChunker]
 *   (no Android `SpeechRecognizer` teardown/recreation stalls).
 * - Sends each captured phrase as inline WAV audio straight to `gemini-3.5-flash-lite`
 *   (`ThinkingLevel.MINIMAL`, failing over to `gemini-4-hydrogen` with `ThinkingLevel.LOW`
 *   only on transient errors) and receives structured `{heard, translated}` JSON.
 * - Synthesizes spoken audio to a temporary WAV file with a strict timeout and feeds it
 *   into [LiveAudioOutputQueue], guaranteeing paced 16 kHz audio reaches connected Android
 *   Speaker devices alongside local/Bluetooth output.
 */
class PipelinedVoiceTranslator(
    private val context: Context,
    private val router: BluetoothAudioRouter,
    private val outputQueue: LiveAudioOutputQueue,
    private val isRunning: () -> Boolean,
    private val isMuted: () -> Boolean,
    private val onFatalError: (String) -> Unit
) {
    private val translationSchema = Schema.obj(
        properties = mapOf(
            "heard" to Schema.string(description = "Brief transcript of the spoken phrase, or empty string if silent/noise"),
            "translated" to Schema.string(description = "Natural translation in the target language ready to speak aloud, or empty string if silent/noise")
        )
    )

    private fun buildModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content {
                text(
                    "You are a simultaneous spoken voice interpreter. " +
                        "Transcribe the speaker's audio and translate it naturally into the target language. " +
                        "If the audio contains only silence, background noise, or unintelligible sound, return empty strings for both fields. " +
                        "Never answer questions or add commentary."
                )
            },
            generationConfig = generationConfig {
                temperature = 0.2f
                responseMimeType = "application/json"
                responseSchema = translationSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryModel by lazy {
        buildModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL)
    }

    private val fallbackModel by lazy {
        buildModel("gemini-4-hydrogen", ThinkingLevel.LOW)
    }

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady: Boolean = false

    suspend fun run(
        sourceLang: VoiceLanguage,
        targetLang: VoiceLanguage
    ) {
        val phraseChannel = Channel<ShortArray>(
            capacity = 8,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        MegaphoneStateHolder.update {
            it.copy(
                errorMessage = null,
                translationState = it.translationState.copy(
                    phase = if (isMuted()) TranslationPhase.IDLE else TranslationPhase.LISTENING,
                    statusNote = context.getString(R.string.translation_pipelined_note),
                    errorMessage = null
                )
            )
        }

        try {
            // Warm up TTS on Main thread immediately so the first phrase speaks quickly
            ensureTtsReady(targetLang)

            coroutineScope {
                val workerJob = launch(Dispatchers.IO) {
                    for (phrase in phraseChannel) {
                        if (!isRunning()) break
                        if (isMuted()) continue
                        processPhrase(phrase, sourceLang, targetLang)
                    }
                }

                val captureJob = launch(Dispatchers.IO) {
                    capturePhrasesContinuously(phraseChannel)
                }

                try {
                    captureJob.join()
                } finally {
                    phraseChannel.close()
                    captureJob.cancel()
                    workerJob.cancel()
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                runCatching { tts?.stop() }
                runCatching { tts?.shutdown() }
                tts = null
                ttsReady = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun capturePhrasesContinuously(channel: Channel<ShortArray>) {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            encoding
        )
        if (minBuf <= 0) {
            onFatalError(context.getString(R.string.translation_mic_init_error))
            return
        }

        val targetBufBytes = max(minBuf * 2, FRAME_SAMPLES * 8 * 2)
        val record = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(targetBufBytes)
                .build()
        }.getOrNull()

        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record?.release() }
            onFatalError(context.getString(R.string.translation_mic_init_error))
            return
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

        val chunker = StreamingVadChunker(sampleRateHz = SAMPLE_RATE_HZ)
        val readBuf = ShortArray(FRAME_SAMPLES)
        var lastMeterNs = 0L

        try {
            record.startRecording()
            while (isRunning() && currentCoroutineContext().isActive) {
                val readCount = record.read(readBuf, 0, readBuf.size, AudioRecord.READ_BLOCKING)
                if (readCount <= 0) {
                    if (readCount == AudioRecord.ERROR_INVALID_OPERATION || readCount == AudioRecord.ERROR_DEAD_OBJECT) {
                        onFatalError(context.getString(R.string.translation_mic_init_error))
                        return
                    }
                    continue
                }

                if (isMuted()) {
                    chunker.reset()
                    continue
                }

                val nowNs = System.nanoTime()
                if (!outputQueue.isSpeaking() && nowNs - lastMeterNs >= 50_000_000L) {
                    lastMeterNs = nowNs
                    var sumSquares = 0.0
                    for (i in 0 until readCount) {
                        val norm = readBuf[i] / 32768.0
                        sumSquares += norm * norm
                    }
                    val rms = sqrt(sumSquares / readCount).toFloat()
                    val dbfs = AudioDsp.rmsToDbfs(rms)
                    val meter = AudioDsp.dbfsToNormalizedMeter(dbfs)
                    MegaphoneStateHolder.update {
                        it.copy(vuLevel = meter, peakDbfs = dbfs)
                    }
                }

                val readyPhrases = chunker.feed(readBuf, readCount)
                for (phrase in readyPhrases) {
                    channel.trySend(phrase)
                }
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

    private suspend fun processPhrase(
        samples: ShortArray,
        sourceLang: VoiceLanguage,
        targetLang: VoiceLanguage
    ) {
        val wavBytes = WavPcmEncoder.encodeMono16Bit(samples, SAMPLE_RATE_HZ)
        val promptText = "Source language: ${sourceLang.englishName} (${sourceLang.code}). " +
            "Target language: ${targetLang.englishName} (${targetLang.code}). " +
            "Return JSON with fields \"heard\" and \"translated\"."

        val inputContent = content {
            inlineData(wavBytes, "audio/wav")
            text(promptText)
        }

        if (!outputQueue.isSpeaking()) {
            MegaphoneStateHolder.update {
                it.copy(translationState = it.translationState.copy(phase = TranslationPhase.TRANSLATING))
            }
        }

        val jsonText = try {
            runWithFallback { model ->
                val buffer = StringBuilder()
                model.generateContentStream(inputContent).collect { chunk ->
                    chunk.text?.let { buffer.append(it) }
                }
                buffer.toString()
            }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Pipelined translation timed out for phrase", e)
            MegaphoneStateHolder.update {
                it.copy(
                    translationState = it.translationState.copy(
                        phase = if (outputQueue.isSpeaking()) TranslationPhase.SPEAKING else TranslationPhase.LISTENING,
                        statusNote = context.getString(R.string.translation_error_timeout)
                    )
                )
            }
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Pipelined audio translation failed", e)
            val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.translation_error_generic)
            if (!isTransientAiFailure(e)) {
                val hint = if (msg.contains("app check", ignoreCase = true)) {
                    "$msg Ensure firebase_applet_config.xml (RECAPTCHA_SITE_KEY) is included in this build or register this device's debug token in Firebase App Check."
                } else {
                    msg
                }
                onFatalError(hint)
                return
            }
            MegaphoneStateHolder.update {
                it.copy(
                    translationState = it.translationState.copy(
                        phase = if (outputQueue.isSpeaking()) TranslationPhase.SPEAKING else TranslationPhase.LISTENING,
                        statusNote = msg
                    )
                )
            }
            return
        }

        if (jsonText.isBlank() || !isRunning() || isMuted()) {
            resetToListeningIfIdle()
            return
        }

        val parsed = runCatching { JSONObject(jsonText) }.getOrNull() ?: run {
            resetToListeningIfIdle()
            return
        }
        val heard = parsed.optString("heard", "").trim()
        val translated = TranslationTextHelper.sanitizeTranslationOutput(
            parsed.optString("translated", "")
        )

        if (translated.isBlank()) {
            resetToListeningIfIdle()
            return
        }

        MegaphoneStateHolder.update {
            it.copy(
                translationState = it.translationState.copy(
                    lastHeardText = heard.ifBlank { it.translationState.lastHeardText },
                    lastTranslatedText = translated,
                    partialHeardText = "",
                    statusNote = context.getString(R.string.translation_pipelined_note),
                    errorMessage = null
                )
            )
        }

        synthesizeAndEnqueue(translated, targetLang)
    }

    private suspend fun ensureTtsReady(targetLang: VoiceLanguage): Boolean {
        if (ttsReady && tts != null) return true
        val ready = withTimeoutOrNull(TTS_INIT_TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val resumed = AtomicBoolean(false)
                    val engine = TextToSpeech(context) { status ->
                        val ok = status == TextToSpeech.SUCCESS
                        ttsReady = ok
                        if (resumed.compareAndSet(false, true)) {
                            cont.resume(ok)
                        }
                    }
                    tts = engine
                    cont.invokeOnCancellation {
                        if (!ttsReady) {
                            runCatching { engine.shutdown() }
                        }
                    }
                }
            }
        } ?: false

        if (!ready) {
            Log.e(TAG, "TextToSpeech failed to initialize in time")
            MegaphoneStateHolder.update {
                it.copy(
                    translationState = it.translationState.copy(
                        statusNote = context.getString(R.string.translation_tts_unavailable)
                    )
                )
            }
            return false
        }

        configureTtsLanguage(targetLang)
        return true
    }

    private suspend fun configureTtsLanguage(targetLang: VoiceLanguage) {
        val engine = tts ?: return
        val result = withContext(Dispatchers.Main) {
            runCatching { engine.setLanguage(targetLang.toLocale()) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        }
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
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
    }

    private suspend fun synthesizeAndEnqueue(text: String, targetLang: VoiceLanguage) {
        if (!ensureTtsReady(targetLang)) {
            resetToListeningIfIdle()
            return
        }
        val engine = tts ?: return
        configureTtsLanguage(targetLang)

        val utteranceId = "lingote_pipe_${UUID.randomUUID()}"
        val tempWav = File(context.cacheDir, "$utteranceId.wav")

        val synthesized = withTimeoutOrNull(TTS_SYNTH_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val resumed = AtomicBoolean(false)
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) {
                        if (id == utteranceId && resumed.compareAndSet(false, true)) {
                            cont.resume(true)
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        if (id == utteranceId && resumed.compareAndSet(false, true)) {
                            cont.resume(false)
                        }
                    }
                    override fun onError(id: String?, errorCode: Int) {
                        if (id == utteranceId && resumed.compareAndSet(false, true)) {
                            cont.resume(false)
                        }
                    }
                    override fun onStop(id: String?, interrupted: Boolean) {
                        if (id == utteranceId && resumed.compareAndSet(false, true)) {
                            cont.resume(false)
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
                    cont.resume(false)
                }

                cont.invokeOnCancellation {
                    runCatching { engine.stop() }
                    runCatching { tempWav.delete() }
                }
            }
        } ?: false

        if (synthesized && tempWav.exists() && tempWav.length() > 44L) {
            val wavBytes = withContext(Dispatchers.IO) {
                runCatching { tempWav.readBytes() }.getOrNull()
            }
            runCatching { tempWav.delete() }
            val parsed = wavBytes?.let { WavPcmParser.parse(it) }
            if (parsed != null && !isMuted()) {
                outputQueue.enqueue(parsed.monoSamples, parsed.sampleRateHz)
                return
            }
        } else {
            runCatching { tempWav.delete() }
        }

        Log.w(TAG, "TTS synthesizeToFile did not produce valid PCM16 WAV for phrase")
        MegaphoneStateHolder.update {
            it.copy(
                translationState = it.translationState.copy(
                    statusNote = context.getString(R.string.translation_tts_unavailable)
                )
            )
        }
        resetToListeningIfIdle()
    }

    private fun resetToListeningIfIdle() {
        if (!isRunning() || isMuted()) return
        MegaphoneStateHolder.update { state ->
            if (outputQueue.isSpeaking()) state
            else state.copy(
                translationState = state.translationState.copy(phase = TranslationPhase.LISTENING)
            )
        }
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { it in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(block: suspend (GenerativeModel) -> T): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary audio translator timed out; failing over", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary audio translator hit transient error; failing over", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
    }
}
