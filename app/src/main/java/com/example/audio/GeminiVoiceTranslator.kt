package com.example.audio

import android.content.Context
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

private const val TAG = "GeminiVoiceTranslator"
private const val PRIMARY_TIMEOUT_MS = 12_000L
private const val FALLBACK_TIMEOUT_MS = 25_000L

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

private val SYSTEM_PROMPT = content {
    text(
        "You are a real-time spoken voice translator. " +
            "Translate the user's spoken phrase naturally and accurately into the requested target language. " +
            "Output ONLY the translated text ready to be spoken aloud. " +
            "Do not include explanations, labels, quotation marks, phonetic spelling, or markdown."
    )
}

class GeminiVoiceTranslator(
    private val context: Context? = null
) : VoiceTranslator {

    private fun createModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = SYSTEM_PROMPT,
            generationConfig = generationConfig {
                temperature = 0.2f
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    // Latency-sensitive live speech translation uses gemini-3.5-flash-lite (MINIMAL) first
    // with automatic split-timeout failover to gemini-4-hydrogen (LOW).
    private val primaryModel by lazy {
        createModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
    }

    private val fallbackModel by lazy {
        createModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }

    private fun ensureFirebaseInitialized() {
        val ctx = context?.applicationContext ?: return
        val existing = FirebaseApp.getApps(ctx).firstOrNull()
        if (existing != null) return

        val initialized = FirebaseApp.initializeApp(ctx)
        if (initialized == null) {
            throw IllegalStateException(
                "Firebase is missing in this APK build. Include app/google-services.json " +
                    "(or set the GOOGLE_SERVICES_JSON secret in GitHub Actions) and rebuild."
            )
        }
    }

    override suspend fun translate(
        text: String,
        sourceLanguage: VoiceLanguage,
        targetLanguage: VoiceLanguage
    ): String {
        val cleanedInput = text.trim()
        if (cleanedInput.isEmpty()) return ""
        if (!TranslationLanguages.isTranslationActive(sourceLanguage.code, targetLanguage.code)) {
            return cleanedInput
        }
        ensureFirebaseInitialized()

        val prompt = TranslationTextHelper.buildPrompt(cleanedInput, sourceLanguage, targetLanguage)
        val rawOutput = try {
            runWithFallback { model ->
                val buffer = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        buffer.append(delta)
                    }
                }
                buffer.toString()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.localizedMessage.orEmpty()
            if (msg.contains("app check", ignoreCase = true)) {
                throw IllegalStateException(
                    "$msg Ensure firebase_applet_config.xml (RECAPTCHA_SITE_KEY) is included in this build or register this device's debug token in Firebase App Check.",
                    e
                )
            }
            throw e
        }

        val sanitized = TranslationTextHelper.sanitizeTranslationOutput(rawOutput)
        if (sanitized.isBlank()) {
            throw IllegalStateException("Translation service returned an empty response.")
        }
        return sanitized
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(block: suspend (GenerativeModel) -> T): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary translation model timed out after ${PRIMARY_TIMEOUT_MS}ms; failing over", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary translation model hit transient error; failing over", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
    }
}
