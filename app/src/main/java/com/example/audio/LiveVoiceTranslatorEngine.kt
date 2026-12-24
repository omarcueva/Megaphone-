package com.example.audio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.example.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val TAG = "LiveVoiceTranslator"

/**
 * Live voice translation engine for Mic (broadcast) mode:
 * 1. Captures speech phrases in [inputLanguageCode] via Android [SpeechRecognizer] (Main thread).
 * 2. Translates each finalized phrase to [outputLanguageCode] via [VoiceTranslator] (Gemini / Firebase AI Logic).
 * 3. Synthesizes spoken audio via [TextToSpeech] to a temporary WAV file, parses PCM16 with [WavPcmParser],
 *    plays it on the selected local/Bluetooth speaker, and fans it out as paced 20ms 16 kHz frames to all
 *    connected Lingote Android peer devices.
 *
 * Pauses recognition while speaking to prevent self-translation feedback loops, then resumes automatically.
 */
class LiveVoiceTranslatorEngine(
    private val context: Context,
    private val router: BluetoothAudioRouter,
    private val translator: VoiceTranslator = GeminiVoiceTranslator(context)
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val running = AtomicBoolean(false)

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var currentPlaybackJob: Job? = null
    private var restartListeningJob: Job? = null
    private var isSpeakingOutput: Boolean = false
    private var activeTrack: AudioTrack? = null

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
        MegaphoneStateHolder.update {
            it.copy(
                outputVolume = outputVolume,
                isMuted = isMuted
            )
        }
        if (muteChanged && running.get()) {
            BluetoothPeerManager.broadcastMuteState(muted)
            if (muted) {
                stopRecognitionOnly()
                stopActivePlayback()
                MegaphoneStateHolder.update {
                    it.copy(
                        vuLevel = 0f,
                        peakDbfs = -54f,
                        translationState = it.translationState.copy(
                            phase = TranslationPhase.IDLE,
                            partialHeardText = ""
                        )
                    )
                }
            } else if (!isSpeakingOutput) {
                scheduleListeningRestart(delayMs = 150L)
            }
        }
    }

    fun updatePlayOnLocalOutput(enabled: Boolean) {
        playOnLocalOutput = enabled
        MegaphoneStateHolder.update { it.copy(playOnLocalOutput = enabled) }
    }

    fun updateRoutingOptions(bluetoothEnabled: Boolean, lowLatencySco: Boolean) {
        bluetoothRouteEnabled = bluetoothEnabled
        lowLatencyScoMode = lowLatencySco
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
        val changed = inputLanguageCode != inputCode || outputLanguageCode != outputCode
        inputLanguageCode = inputCode
        outputLanguageCode = outputCode
        if (changed && running.get() && !isMuted && !isSpeakingOutput) {
            scheduleListeningRestart(delayMs = 120L)
        }
    }

    fun start(): Boolean {
        if (running.getAndSet(true)) return true

        val recognitionAvailable = SpeechRecognizer.isRecognitionAvailable(context)
        if (!recognitionAvailable) {
            running.set(false)
            val msg = context.getString(R.string.translation_stt_unavailable)
            MegaphoneStateHolder.update {
                it.copy(
                    isBroadcasting = false,
                    errorMessage = msg,
                    translationState = it.translationState.copy(
                        phase = TranslationPhase.ERROR,
                        speechRecognitionAvailable = false,
                        errorMessage = msg
                    )
                )
            }
            return false
        }

        MegaphoneStateHolder.clearError()
        router.configureRoute(bluetoothRouteEnabled, lowLatencyScoMode, broadcasting = true)

        MegaphoneStateHolder.update {
            it.copy(
                isBroadcasting = true,
                isConnectingRoute = false,
                translationState = it.translationState.copy(
                    phase = TranslationPhase.LISTENING,
                    speechRecognitionAvailable = true,
                    partialHeardText = "",
                    errorMessage = null,
                    statusNote = null
                )
            )
        }

        ensureTtsInitialized()
        if (!isMuted) {
            startListeningInternal()
        }
        return true
    }

    fun stop() {
        running.set(false)
        restartListeningJob?.cancel()
        restartListeningJob = null
        stopRecognitionOnly()
        stopActivePlayback()
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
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

    private fun ensureTtsInitialized() {
        if (tts != null) return
        tts = TextToSpeech(context) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (!ttsReady) {
                Log.e(TAG, "TextToSpeech initialization failed with status=$status")
                MegaphoneStateHolder.update {
                    it.copy(
                        translationState = it.translationState.copy(
                            statusNote = context.getString(R.string.translation_tts_unavailable)
                        )
                    )
                }
            } else {
                configureTtsVoiceLanguage(TranslationLanguages.findByCode(outputLanguageCode))
            }
        }
    }

    private fun configureTtsVoiceLanguage(language: VoiceLanguage): Boolean {
        val engine = tts ?: return false
        if (!ttsReady) return false
        val result = runCatching { engine.setLanguage(language.toLocale()) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        return if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            Log.w(TAG, "TTS language missing or unsupported for ${language.code} (code=$result)")
            MegaphoneStateHolder.update {
                it.copy(
                    translationState = it.translationState.copy(
                        statusNote = context.getString(
                            R.string.translation_tts_lang_missing_fmt,
                            language.englishName
                        )
                    )
                )
            }
            false
        } else {
            MegaphoneStateHolder.update {
                it.copy(translationState = it.translationState.copy(statusNote = null))
            }
            true
        }
    }

    private fun startListeningInternal() {
        if (!running.get() || isMuted || isSpeakingOutput) return

        val recognizer = speechRecognizer ?: runCatching {
            SpeechRecognizer.createSpeechRecognizer(context).also { rec ->
                rec.setRecognitionListener(recognitionListener)
            }
        }.onFailure { err ->
            Log.e(TAG, "Failed to create SpeechRecognizer", err)
        }.getOrNull()

        if (recognizer == null) {
            val msg = context.getString(R.string.translation_stt_unavailable)
            MegaphoneStateHolder.update {
                it.copy(
                    errorMessage = msg,
                    translationState = it.translationState.copy(
                        phase = TranslationPhase.ERROR,
                        errorMessage = msg
                    )
                )
            }
            return
        }
        speechRecognizer = recognizer

        val inputLang = TranslationLanguages.findByCode(inputLanguageCode)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, inputLang.code)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, inputLang.code)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }

        MegaphoneStateHolder.update {
            it.copy(
                translationState = it.translationState.copy(
                    phase = TranslationPhase.LISTENING,
                    partialHeardText = ""
                )
            )
        }

        runCatching {
            recognizer.startListening(intent)
        }.onFailure { err ->
            Log.w(TAG, "SpeechRecognizer startListening failed, retrying", err)
            scheduleListeningRestart(delayMs = 500L)
        }
    }

    private fun stopRecognitionOnly() {
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
    }

    private fun stopActivePlayback() {
        currentPlaybackJob?.cancel()
        currentPlaybackJob = null
        isSpeakingOutput = false
        runCatching {
            activeTrack?.pause()
            activeTrack?.flush()
            activeTrack?.stop()
            activeTrack?.release()
        }
        activeTrack = null
        runCatching { tts?.stop() }
    }

    private fun scheduleListeningRestart(delayMs: Long = 220L) {
        restartListeningJob?.cancel()
        if (!running.get() || isMuted || isSpeakingOutput) return
        restartListeningJob = engineScope.launch {
            delay(delayMs)
            if (running.get() && !isMuted && !isSpeakingOutput) {
                stopRecognitionOnly()
                startListeningInternal()
            }
        }
    }

    private fun handleRecognizedPhrase(phrase: String) {
        val cleaned = phrase.trim()
        if (cleaned.isEmpty() || !running.get() || isMuted) {
            scheduleListeningRestart(delayMs = 180L)
            return
        }

        val sourceLang = TranslationLanguages.findByCode(inputLanguageCode)
        val targetLang = TranslationLanguages.findByCode(outputLanguageCode)

        stopRecognitionOnly()
        isSpeakingOutput = true

        MegaphoneStateHolder.update {
            it.copy(
                vuLevel = 0f,
                peakDbfs = -54f,
                translationState = it.translationState.copy(
                    phase = TranslationPhase.TRANSLATING,
                    lastHeardText = cleaned,
                    partialHeardText = "",
                    errorMessage = null
                )
            )
        }

        currentPlaybackJob?.cancel()
        currentPlaybackJob = engineScope.launch {
            try {
                val translated = translator.translate(cleaned, sourceLang, targetLang)
                if (!running.get() || isMuted) return@launch

                MegaphoneStateHolder.update {
                    it.copy(
                        translationState = it.translationState.copy(
                            phase = TranslationPhase.SPEAKING,
                            lastTranslatedText = translated,
                            errorMessage = null
                        )
                    )
                }

                speakTranslatedAudio(translated, targetLang)
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Translation timed out", e)
                val msg = context.getString(R.string.translation_error_timeout)
                MegaphoneStateHolder.update {
                    it.copy(
                        errorMessage = msg,
                        translationState = it.translationState.copy(
                            phase = TranslationPhase.ERROR,
                            errorMessage = msg
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Voice translation failed", e)
                val msg = e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.translation_error_generic)
                MegaphoneStateHolder.update {
                    it.copy(
                        errorMessage = msg,
                        translationState = it.translationState.copy(
                            phase = TranslationPhase.ERROR,
                            errorMessage = msg
                        )
                    )
                }
            } finally {
                isSpeakingOutput = false
                MegaphoneStateHolder.update {
                    it.copy(
                        vuLevel = 0f,
                        peakDbfs = -54f,
                        translationState = if (it.translationState.phase == TranslationPhase.SPEAKING) {
                            it.translationState.copy(phase = TranslationPhase.LISTENING)
                        } else {
                            it.translationState
                        }
                    )
                }
                if (running.get() && !isMuted) {
                    // Brief acoustic tail prevents our own translated speaker output from triggering STT.
                    scheduleListeningRestart(delayMs = if (playOnLocalOutput) 260L else 100L)
                }
            }
        }
    }

    private suspend fun speakTranslatedAudio(text: String, targetLanguage: VoiceLanguage) {
        if (!ttsReady) {
            ensureTtsInitialized()
            delay(350L)
        }
        val ttsEngine = tts ?: return
        if (!ttsReady) {
            MegaphoneStateHolder.update {
                it.copy(
                    errorMessage = context.getString(R.string.translation_tts_unavailable)
                )
            }
            return
        }

        configureTtsVoiceLanguage(targetLanguage)
        val utteranceId = "lingote_tr_${UUID.randomUUID()}"
        val tempWav = File(context.cacheDir, "$utteranceId.wav")

        val synthesized = synthesizeToWavFile(ttsEngine, text, tempWav, utteranceId)
        if (synthesized && tempWav.exists() && tempWav.length() > 44L) {
            val wavBytes = withContext(Dispatchers.IO) {
                runCatching { tempWav.readBytes() }.getOrNull()
            }
            runCatching { tempWav.delete() }
            val parsed = wavBytes?.let { WavPcmParser.parse(it) }
            if (parsed != null) {
                playPcmToOutputs(parsed)
                return
            }
        } else {
            runCatching { tempWav.delete() }
        }

        // Fallback if OEM TTS engine does not write standard PCM16 WAV files: play directly via TTS.
        if (playOnLocalOutput && !isMuted) {
            speakDirectlyViaTts(ttsEngine, text, utteranceId)
        }
    }

    private suspend fun synthesizeToWavFile(
        ttsEngine: TextToSpeech,
        text: String,
        outputFile: File,
        utteranceId: String
    ): Boolean = suspendCancellableCoroutine { cont ->
        val resumed = AtomicBoolean(false)
        ttsEngine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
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
        })

        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        val enqueue = runCatching {
            ttsEngine.synthesizeToFile(text, params, outputFile, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        if (enqueue != TextToSpeech.SUCCESS && resumed.compareAndSet(false, true)) {
            cont.resume(false)
        }

        cont.invokeOnCancellation {
            runCatching { ttsEngine.stop() }
            runCatching { outputFile.delete() }
        }
    }

    private suspend fun speakDirectlyViaTts(
        ttsEngine: TextToSpeech,
        text: String,
        utteranceId: String
    ): Boolean = suspendCancellableCoroutine { cont ->
        val resumed = AtomicBoolean(false)
        ttsEngine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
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
        })

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, outputVolume)
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        val enqueue = runCatching {
            ttsEngine.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        if (enqueue != TextToSpeech.SUCCESS && resumed.compareAndSet(false, true)) {
            cont.resume(false)
        }

        cont.invokeOnCancellation {
            runCatching { ttsEngine.stop() }
        }
    }

    private suspend fun playPcmToOutputs(audio: PcmWavAudio) = withContext(Dispatchers.IO) {
        val sampleRate = audio.sampleRateHz
        val samples = audio.monoSamples
        val hasPeers = BluetoothPeerManager.hasConnectedPeers()
        val playLocal = playOnLocalOutput

        val useCommBt = bluetoothRouteEnabled && (router.hasBleAudioOutput() || lowLatencyScoMode)
        val audioTrack = if (playLocal) createPlaybackTrack(sampleRate, useCommBt) else null
        activeTrack = audioTrack

        if (audioTrack != null) {
            router.findPreferredOutputDevice(
                bluetoothEnabled = bluetoothRouteEnabled,
                preferSco = useCommBt
            )?.let { target ->
                audioTrack.setPreferredDevice(target)
            }
            audioTrack.play()
        }

        val chunkFrames = (sampleRate / 50).coerceAtLeast(160) // 20 ms chunks
        val localChunk = ShortArray(chunkFrames)
        val downsampler = PcmDownsampler(sampleRate, MegaphonePeerProtocol.STREAM_SAMPLE_RATE_HZ)
        val peerScratch = ShortArray(chunkFrames)
        val peerPacketFrames = 320 // 20 ms @ 16 kHz mono PCM16
        val peerAccum = ShortArray(peerPacketFrames)
        var peerAccumCount = 0

        try {
            var offset = 0
            while (offset < samples.size && running.get() && !isMuted) {
                val frameStartNs = System.nanoTime()
                val count = min(chunkFrames, samples.size - offset)
                val vol = outputVolume
                var sumSquares = 0.0

                for (i in 0 until count) {
                    val s = samples[offset + i]
                    val scaled = (s * vol).roundToInt().coerceIn(-32768, 32767).toShort()
                    localChunk[i] = scaled
                    val norm = s / 32768.0
                    sumSquares += norm * norm
                }

                // Fan out pre-volume 16 kHz PCM16 frames to connected Android Lingote receivers.
                if (hasPeers || BluetoothPeerManager.hasConnectedPeers()) {
                    val dsCount = downsampler.process(
                        input = samples.copyOfRange(offset, offset + count),
                        inputCount = count,
                        output = peerScratch
                    )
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
                                sampleCount = peerAccumCount,
                                isMuted = false
                            )
                            peerAccumCount = 0
                        }
                    }
                }

                if (audioTrack != null && playOnLocalOutput) {
                    audioTrack.write(localChunk, 0, count, AudioTrack.WRITE_BLOCKING)
                } else {
                    // Pace peer-only streaming at real-time 20ms cadence so receivers don't drop frames.
                    val elapsedMs = (System.nanoTime() - frameStartNs) / 1_000_000L
                    val remainingMs = 20L - elapsedMs
                    if (remainingMs > 0L) delay(remainingMs)
                }

                val rms = sqrt(sumSquares / count).toFloat()
                val dbfs = AudioDsp.rmsToDbfs(rms)
                val meter = AudioDsp.dbfsToNormalizedMeter(dbfs)
                MegaphoneStateHolder.update {
                    it.copy(vuLevel = meter, peakDbfs = dbfs)
                }

                offset += count
            }

            // Flush any tail samples to connected Android receivers.
            if (peerAccumCount > 0 && BluetoothPeerManager.hasConnectedPeers() && !isMuted) {
                for (i in peerAccumCount until peerPacketFrames) peerAccum[i] = 0
                BluetoothPeerManager.broadcastAudioFrame(
                    samples16k = peerAccum,
                    sampleCount = peerPacketFrames,
                    isMuted = false
                )
            }
        } finally {
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.stop()
                audioTrack?.release()
            }
            if (activeTrack === audioTrack) {
                activeTrack = null
            }
        }
    }

    private fun createPlaybackTrack(sampleRate: Int, useCommUsage: Boolean): AudioTrack? {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, encoding)
        if (minBuf <= 0) return null
        val targetBuf = (minBuf * 2).coerceAtLeast(sampleRate / 10 * 2)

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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }

        val track = runCatching { builder.build() }.getOrNull() ?: return null
        return if (track.state == AudioTrack.STATE_INITIALIZED) track else {
            track.release()
            null
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!running.get() || isMuted || isSpeakingOutput) return
            MegaphoneStateHolder.update {
                it.copy(
                    translationState = it.translationState.copy(phase = TranslationPhase.LISTENING)
                )
            }
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
            if (!running.get() || isMuted || isSpeakingOutput) return
            // Map Android SpeechRecognizer RMS dB (~ -2..10 dB) into a lively 0..1 ring meter.
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            MegaphoneStateHolder.update {
                it.copy(
                    vuLevel = normalized,
                    peakDbfs = -54f + normalized * 48f
                )
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {}

        override fun onError(error: Int) {
            if (!running.get() || isMuted || isSpeakingOutput) return
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    scheduleListeningRestart(delayMs = 150L)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    scheduleListeningRestart(delayMs = 450L)
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    val msg = context.getString(R.string.permission_mic_body)
                    MegaphoneStateHolder.update {
                        it.copy(
                            errorMessage = msg,
                            translationState = it.translationState.copy(
                                phase = TranslationPhase.ERROR,
                                errorMessage = msg
                            )
                        )
                    }
                }
                else -> {
                    Log.w(TAG, "SpeechRecognizer transient error code=$error; restarting")
                    scheduleListeningRestart(delayMs = 600L)
                }
            }
        }

        override fun onResults(results: Bundle?) {
            val topMatch = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            handleRecognizedPhrase(topMatch)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (partial.isNotEmpty() && !isSpeakingOutput) {
                MegaphoneStateHolder.update {
                    it.copy(
                        translationState = it.translationState.copy(
                            partialHeardText = partial
                        )
                    )
                }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
