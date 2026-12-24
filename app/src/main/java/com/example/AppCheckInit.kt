package com.example

import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.recaptcha.RecaptchaAppCheckProviderFactory
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

private const val TAG = "AppCheckInit"

private const val DEBUG_TOKEN_EXTRA = "FIREBASE_APPCHECK_DEBUG_TOKEN"
private const val DEBUG_STORE_PREFIX = "com.google.firebase.appcheck.debug.store."
private const val DEBUG_SECRET_KEY = "com.google.firebase.appcheck.debug.DEBUG_SECRET"
private const val HARNESS_PREFS_NAME = "lingote_app_check_prefs"
private const val KEY_HAS_HARNESS_TOKEN = "has_harness_debug_token"
private const val RECAPTCHA_SITE_KEY_RES = "recaptcha_site_key"
private const val PLACEHOLDER_SITE_KEY = "recaptcha-site-key-pending-publish"
private const val TOKEN_PROBE_TIMEOUT_MS = 2500L

enum class AppCheckProviderKind(val label: String) {
    UNINITIALIZED("Not initialized"),
    DEBUG_HARNESS("Debug (harness token)"),
    DEBUG_LOCAL("Debug (unregistered device token)"),
    RECAPTCHA("reCAPTCHA Enterprise")
}

data class AppCheckStatusSnapshot(
    val provider: AppCheckProviderKind = AppCheckProviderKind.UNINITIALIZED,
    val hasSiteKey: Boolean = false,
    val siteKeyPreview: String? = null,
    val initError: String? = null,
    val packageName: String? = null,
    val persistenceKey: String? = null
)

object AppCheckDiagnostics {
    @Volatile
    var status: AppCheckStatusSnapshot = AppCheckStatusSnapshot()
        internal set

    fun readLocalDebugToken(context: Context): String? {
        val persistenceKey = status.persistenceKey
            ?: runCatching { FirebaseApp.getApps(context).firstOrNull()?.persistenceKey }.getOrNull()
            ?: return null
        val store = context.getSharedPreferences(
            "$DEBUG_STORE_PREFIX$persistenceKey",
            Context.MODE_PRIVATE
        )
        return store.getString(DEBUG_SECRET_KEY, null)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun formatSiteKeyPreview(siteKey: String): String {
        val trimmed = siteKey.trim()
        return if (trimmed.length <= 10) trimmed else "${trimmed.take(4)}…${trimmed.takeLast(4)}"
    }

    suspend fun probeTokenError(): String? {
        return withTimeoutOrNull(TOKEN_PROBE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val appCheck = runCatching { FirebaseAppCheck.getInstance() }.getOrNull()
                if (appCheck == null) {
                    cont.resume("FirebaseAppCheck instance unavailable.")
                    return@suspendCancellableCoroutine
                }
                appCheck.getAppCheckToken(false)
                    .addOnSuccessListener {
                        if (cont.isActive) cont.resume(null)
                    }
                    .addOnFailureListener { ex ->
                        if (cont.isActive) {
                            cont.resume(ex.localizedMessage ?: ex.javaClass.simpleName)
                        }
                    }
            }
        }
    }

    suspend fun buildActionableError(context: Context, rawMessage: String): String {
        val base = rawMessage.trim().ifBlank { "Firebase App Check token is invalid." }
        val snap = status
        val tokenError = probeTokenError()
        val detail = buildString {
            append(base)
            when (snap.provider) {
                AppCheckProviderKind.RECAPTCHA -> {
                    val keyTag = snap.siteKeyPreview ?: "unknown"
                    append(" [Provider: reCAPTCHA $keyTag")
                    if (!tokenError.isNullOrBlank()) {
                        append(" — $tokenError")
                    }
                    append("]")
                    append(
                        " Make sure this reCAPTCHA Android site key matches ${snap.packageName ?: context.packageName} " +
                            "and is registered in Firebase App Check, or register this device's debug token."
                    )
                }
                AppCheckProviderKind.DEBUG_LOCAL -> {
                    val secret = readLocalDebugToken(context)
                    append(" [Provider: Debug; recaptcha_site_key missing in APK]")
                    if (!secret.isNullOrBlank()) {
                        append(" Register debug token $secret in Firebase Console → App Check, or rebuild with RECAPTCHA_SITE_KEY.")
                    } else {
                        append(" Rebuild with RECAPTCHA_SITE_KEY in GitHub Actions secrets.")
                    }
                }
                AppCheckProviderKind.DEBUG_HARNESS -> {
                    append(" [Provider: Debug harness")
                    if (!tokenError.isNullOrBlank()) append(" — $tokenError")
                    append("]")
                }
                AppCheckProviderKind.UNINITIALIZED -> {
                    if (!snap.initError.isNullOrBlank()) {
                        append(" [Init error: ${snap.initError}]")
                    } else {
                        append(" [Provider: not initialized]")
                    }
                }
            }
        }
        return detail
    }
}

fun configureAppCheck(context: Context, intent: Intent?) {
    try {
        val appContext = context.applicationContext
        val firebaseApp = FirebaseApp.getApps(appContext).firstOrNull()
            ?: FirebaseApp.initializeApp(appContext)
        if (firebaseApp == null) {
            val err = "FirebaseApp could not be initialized. Verify app/google-services.json is included in this build."
            Log.e(TAG, err)
            AppCheckDiagnostics.status = AppCheckStatusSnapshot(
                provider = AppCheckProviderKind.UNINITIALIZED,
                initError = err,
                packageName = appContext.packageName
            )
            return
        }

        val appCheck = FirebaseAppCheck.getInstance()
        val recaptchaSiteKey = resolveRecaptchaSiteKey(appContext)
        val preview = recaptchaSiteKey?.let { AppCheckDiagnostics.formatSiteKeyPreview(it) }
        val persistenceKey = firebaseApp.persistenceKey

        if (BuildConfig.DEBUG) {
            val debugToken = intent?.getStringExtra(DEBUG_TOKEN_EXTRA)
            val harnessPrefs = appContext.getSharedPreferences(HARNESS_PREFS_NAME, Context.MODE_PRIVATE)

            if (!debugToken.isNullOrEmpty()) {
                val debugStore = appContext.getSharedPreferences(
                    "$DEBUG_STORE_PREFIX$persistenceKey",
                    Context.MODE_PRIVATE
                )
                // Synchronous commit ensures DebugAppCheckProviderFactory sees the token immediately.
                debugStore.edit()
                    .putString(DEBUG_SECRET_KEY, debugToken)
                    .commit()
                harnessPrefs.edit()
                    .putBoolean(KEY_HAS_HARNESS_TOKEN, true)
                    .commit()
                appCheck.installAppCheckProviderFactory(DebugAppCheckProviderFactory.getInstance())
                AppCheckDiagnostics.status = AppCheckStatusSnapshot(
                    provider = AppCheckProviderKind.DEBUG_HARNESS,
                    hasSiteKey = recaptchaSiteKey != null,
                    siteKeyPreview = preview,
                    packageName = appContext.packageName,
                    persistenceKey = persistenceKey
                )
                Log.d(TAG, "DebugAppCheckProviderFactory installed with supplied debug token.")
            } else if (harnessPrefs.getBoolean(KEY_HAS_HARNESS_TOKEN, false)) {
                appCheck.installAppCheckProviderFactory(DebugAppCheckProviderFactory.getInstance())
                AppCheckDiagnostics.status = AppCheckStatusSnapshot(
                    provider = AppCheckProviderKind.DEBUG_HARNESS,
                    hasSiteKey = recaptchaSiteKey != null,
                    siteKeyPreview = preview,
                    packageName = appContext.packageName,
                    persistenceKey = persistenceKey
                )
                Log.d(TAG, "DebugAppCheckProviderFactory installed using previously supplied harness token.")
            } else if (recaptchaSiteKey != null) {
                appCheck.installAppCheckProviderFactory(
                    RecaptchaAppCheckProviderFactory.getInstance(recaptchaSiteKey)
                )
                AppCheckDiagnostics.status = AppCheckStatusSnapshot(
                    provider = AppCheckProviderKind.RECAPTCHA,
                    hasSiteKey = true,
                    siteKeyPreview = preview,
                    packageName = appContext.packageName,
                    persistenceKey = persistenceKey
                )
                Log.d(TAG, "RecaptchaAppCheckProviderFactory installed for sideloaded debug build ($preview).")
            } else {
                appCheck.installAppCheckProviderFactory(DebugAppCheckProviderFactory.getInstance())
                AppCheckDiagnostics.status = AppCheckStatusSnapshot(
                    provider = AppCheckProviderKind.DEBUG_LOCAL,
                    hasSiteKey = false,
                    siteKeyPreview = null,
                    packageName = appContext.packageName,
                    persistenceKey = persistenceKey
                )
                Log.w(TAG, "No debug token or valid recaptcha_site_key found; falling back to DebugAppCheckProviderFactory.")
            }
        } else {
            if (recaptchaSiteKey != null) {
                appCheck.installAppCheckProviderFactory(
                    RecaptchaAppCheckProviderFactory.getInstance(recaptchaSiteKey)
                )
                AppCheckDiagnostics.status = AppCheckStatusSnapshot(
                    provider = AppCheckProviderKind.RECAPTCHA,
                    hasSiteKey = true,
                    siteKeyPreview = preview,
                    packageName = appContext.packageName,
                    persistenceKey = persistenceKey
                )
                Log.d(TAG, "RecaptchaAppCheckProviderFactory installed ($preview).")
            } else {
                val err = "recaptcha_site_key string resource not found, blank, or placeholder in package."
                Log.e(TAG, err)
                AppCheckDiagnostics.status = AppCheckStatusSnapshot(
                    provider = AppCheckProviderKind.UNINITIALIZED,
                    hasSiteKey = false,
                    initError = err,
                    packageName = appContext.packageName,
                    persistenceKey = persistenceKey
                )
            }
        }
    } catch (e: Exception) {
        val err = e.localizedMessage ?: e.javaClass.simpleName
        Log.e(TAG, "Failed to initialize Firebase App Check", e)
        AppCheckDiagnostics.status = AppCheckStatusSnapshot(
            provider = AppCheckProviderKind.UNINITIALIZED,
            initError = err,
            packageName = context.packageName
        )
    }
}

private fun resolveRecaptchaSiteKey(context: Context): String? {
    val resId = context.resources.getIdentifier(
        RECAPTCHA_SITE_KEY_RES,
        "string",
        context.packageName
    )
    if (resId == 0) return null
    val cleaned = runCatching { context.getString(resId) }
        .getOrNull()
        ?.trim()
        ?.trim('"', '\'')
        ?.takeIf { it.isNotBlank() && !it.equals(PLACEHOLDER_SITE_KEY, ignoreCase = true) }
    return cleaned
}
