package com.example.audio

import android.util.Log
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "OnDeviceVoiceTranslator"
private const val MODEL_DOWNLOAD_TIMEOUT_MS = 90_000L
private const val TRANSLATE_TIMEOUT_MS = 10_000L

/**
 * Maps Lingote's BCP-47 voice language tags to Google ML Kit on-device translation language codes.
 */
object MlKitLanguageMapper {
    fun toMlKitCode(bcp47Code: String): String? {
        return when (bcp47Code.substringBefore('-').lowercase()) {
            "en" -> TranslateLanguage.ENGLISH
            "es" -> TranslateLanguage.SPANISH
            "fr" -> TranslateLanguage.FRENCH
            "de" -> TranslateLanguage.GERMAN
            "it" -> TranslateLanguage.ITALIAN
            "pt" -> TranslateLanguage.PORTUGUESE
            "ja" -> TranslateLanguage.JAPANESE
            "ko" -> TranslateLanguage.KOREAN
            "zh" -> TranslateLanguage.CHINESE
            "hi" -> TranslateLanguage.HINDI
            "ar" -> TranslateLanguage.ARABIC
            "nl" -> TranslateLanguage.DUTCH
            "ru" -> TranslateLanguage.RUSSIAN
            "tr" -> TranslateLanguage.TURKISH
            "pl" -> TranslateLanguage.POLISH
            else -> TranslateLanguage.fromLanguageTag(bcp47Code.substringBefore('-').lowercase())
        }
    }
}

/**
 * Fully on-device neural translator powered by Google ML Kit Translate.
 *
 * - Zero Firebase / App Check / reCAPTCHA dependencies
 * - Zero API keys, quotas, or server handshakes
 * - Downloads each compact (~30 MB) language model once, then runs offline in ~20–50 ms per phrase.
 */
class OnDeviceVoiceTranslator(
    private val onDownloadStatusChanged: (isDownloading: Boolean, pairLabel: String) -> Unit = { _, _ -> }
) : VoiceTranslator {

    private val mutex = Mutex()
    private var activeTranslator: Translator? = null
    private var activeSourceCode: String? = null
    private var activeTargetCode: String? = null
    private var activeReady: Boolean = false

    suspend fun prepare(sourceLanguage: VoiceLanguage, targetLanguage: VoiceLanguage) {
        if (!TranslationLanguages.isTranslationActive(sourceLanguage.code, targetLanguage.code)) {
            return
        }
        mutex.withLock {
            ensureTranslatorLocked(sourceLanguage, targetLanguage)
        }
    }

    override suspend fun translate(
        text: String,
        sourceLanguage: VoiceLanguage,
        targetLanguage: VoiceLanguage
    ): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return ""
        if (!TranslationLanguages.isTranslationActive(sourceLanguage.code, targetLanguage.code)) {
            return cleaned
        }

        val translator = mutex.withLock {
            ensureTranslatorLocked(sourceLanguage, targetLanguage)
        }

        val translated = withTimeout(TRANSLATE_TIMEOUT_MS) {
            awaitTask(translator.translate(cleaned))
        }
        return TranslationTextHelper.sanitizeTranslationOutput(translated)
    }

    fun close() {
        runCatching { activeTranslator?.close() }
        activeTranslator = null
        activeSourceCode = null
        activeTargetCode = null
        activeReady = false
    }

    private suspend fun ensureTranslatorLocked(
        sourceLanguage: VoiceLanguage,
        targetLanguage: VoiceLanguage
    ): Translator {
        val srcMlKit = MlKitLanguageMapper.toMlKitCode(sourceLanguage.code)
            ?: throw IllegalStateException("${sourceLanguage.englishName} is not supported for offline translation.")
        val tgtMlKit = MlKitLanguageMapper.toMlKitCode(targetLanguage.code)
            ?: throw IllegalStateException("${targetLanguage.englishName} is not supported for offline translation.")

        val existing = activeTranslator
        if (existing != null &&
            activeReady &&
            activeSourceCode == srcMlKit &&
            activeTargetCode == tgtMlKit
        ) {
            return existing
        }

        if (existing != null && (activeSourceCode != srcMlKit || activeTargetCode != tgtMlKit)) {
            runCatching { existing.close() }
            activeTranslator = null
            activeReady = false
        }

        val translator = activeTranslator ?: Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(srcMlKit)
                .setTargetLanguage(tgtMlKit)
                .build()
        ).also {
            activeTranslator = it
            activeSourceCode = srcMlKit
            activeTargetCode = tgtMlKit
            activeReady = false
        }

        val pairLabel = "${sourceLanguage.englishName} → ${targetLanguage.englishName}"
        onDownloadStatusChanged(true, pairLabel)
        try {
            // Allow download over either Wi-Fi or cellular so users testing outside Wi-Fi still succeed.
            val conditions = DownloadConditions.Builder().build()
            Log.i(TAG, "Ensuring ML Kit model downloaded for $pairLabel")
            withTimeout(MODEL_DOWNLOAD_TIMEOUT_MS) {
                awaitTask(translator.downloadModelIfNeeded(conditions))
            }
            activeReady = true
            Log.i(TAG, "ML Kit model ready for $pairLabel")
        } finally {
            onDownloadStatusChanged(false, pairLabel)
        }

        return translator
    }

    private suspend fun <T> awaitTask(task: com.google.android.gms.tasks.Task<T>): T {
        return suspendCancellableCoroutine { cont ->
            task.addOnSuccessListener { result ->
                if (cont.isActive) cont.resume(result)
            }.addOnFailureListener { error ->
                if (cont.isActive) cont.resumeWithException(error)
            }.addOnCanceledListener {
                if (cont.isActive) cont.cancel()
            }
        }
    }
}
