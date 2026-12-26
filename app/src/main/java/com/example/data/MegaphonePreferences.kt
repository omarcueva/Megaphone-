package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.audio.TranslationLanguages
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.megaphoneDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "megaphone_settings"
)

data class MegaphoneUserSettings(
    val outputVolume: Float = 0.85f,
    val inputGainDb: Float = 6.0f,
    val isDarkMode: Boolean = true,
    val bluetoothRouteEnabled: Boolean = true,
    val lowLatencyScoMode: Boolean = false,
    val echoFilterEnabled: Boolean = false,
    val playOnLocalOutput: Boolean = false,
    val receiverVolume: Float = 0.90f,
    val inputLanguageCode: String = TranslationLanguages.DEFAULT_CODE,
    val outputLanguageCode: String = TranslationLanguages.DEFAULT_CODE
)

class MegaphonePreferences(private val context: Context) {

    private object Keys {
        val OUTPUT_VOLUME = floatPreferencesKey("output_volume")
        val INPUT_GAIN_DB = floatPreferencesKey("input_gain_db")
        val IS_DARK_MODE = booleanPreferencesKey("is_dark_mode")
        val BLUETOOTH_ROUTE_ENABLED = booleanPreferencesKey("bluetooth_route_enabled")
        val LOW_LATENCY_SCO_V4 = booleanPreferencesKey("low_latency_sco_v4")
        val ECHO_FILTER_V4 = booleanPreferencesKey("echo_filter_v4")
        val PLAY_ON_LOCAL_OUTPUT = booleanPreferencesKey("play_on_local_output_v2")
        val RECEIVER_VOLUME = floatPreferencesKey("receiver_volume")
        val INPUT_LANGUAGE_CODE = stringPreferencesKey("input_language_code")
        val OUTPUT_LANGUAGE_CODE = stringPreferencesKey("output_language_code")
    }

    val settingsFlow: Flow<MegaphoneUserSettings> = context.megaphoneDataStore.data.map { prefs ->
        MegaphoneUserSettings(
            outputVolume = (prefs[Keys.OUTPUT_VOLUME] ?: 0.85f).coerceIn(0f, 1f),
            inputGainDb = (prefs[Keys.INPUT_GAIN_DB] ?: 6.0f).coerceIn(0f, 18f),
            isDarkMode = prefs[Keys.IS_DARK_MODE] ?: true,
            bluetoothRouteEnabled = prefs[Keys.BLUETOOTH_ROUTE_ENABLED] ?: true,
            lowLatencyScoMode = prefs[Keys.LOW_LATENCY_SCO_V4] ?: false,
            echoFilterEnabled = prefs[Keys.ECHO_FILTER_V4] ?: false,
            playOnLocalOutput = prefs[Keys.PLAY_ON_LOCAL_OUTPUT] ?: false,
            receiverVolume = (prefs[Keys.RECEIVER_VOLUME] ?: 0.90f).coerceIn(0f, 1f),
            inputLanguageCode = prefs[Keys.INPUT_LANGUAGE_CODE] ?: TranslationLanguages.DEFAULT_CODE,
            outputLanguageCode = prefs[Keys.OUTPUT_LANGUAGE_CODE] ?: TranslationLanguages.DEFAULT_CODE
        )
    }

    suspend fun setOutputVolume(volume: Float) {
        context.megaphoneDataStore.edit { it[Keys.OUTPUT_VOLUME] = volume.coerceIn(0f, 1f) }
    }

    suspend fun setInputGainDb(gainDb: Float) {
        context.megaphoneDataStore.edit { it[Keys.INPUT_GAIN_DB] = gainDb.coerceIn(0f, 18f) }
    }

    suspend fun setDarkMode(enabled: Boolean) {
        context.megaphoneDataStore.edit { it[Keys.IS_DARK_MODE] = enabled }
    }

    suspend fun setBluetoothRouteEnabled(enabled: Boolean) {
        context.megaphoneDataStore.edit { it[Keys.BLUETOOTH_ROUTE_ENABLED] = enabled }
    }

    suspend fun setLowLatencyScoMode(enabled: Boolean) {
        context.megaphoneDataStore.edit { it[Keys.LOW_LATENCY_SCO_V4] = enabled }
    }

    suspend fun setEchoFilterEnabled(enabled: Boolean) {
        context.megaphoneDataStore.edit { it[Keys.ECHO_FILTER_V4] = enabled }
    }

    suspend fun setPlayOnLocalOutput(enabled: Boolean) {
        context.megaphoneDataStore.edit { it[Keys.PLAY_ON_LOCAL_OUTPUT] = enabled }
    }

    suspend fun setReceiverVolume(volume: Float) {
        context.megaphoneDataStore.edit { it[Keys.RECEIVER_VOLUME] = volume.coerceIn(0f, 1f) }
    }

    suspend fun setInputLanguageCode(code: String) {
        val resolved = TranslationLanguages.findByCode(code).code
        context.megaphoneDataStore.edit { it[Keys.INPUT_LANGUAGE_CODE] = resolved }
    }

    suspend fun setOutputLanguageCode(code: String) {
        val resolved = TranslationLanguages.findByCode(code).code
        context.megaphoneDataStore.edit { it[Keys.OUTPUT_LANGUAGE_CODE] = resolved }
    }

    suspend fun setLanguages(inputCode: String, outputCode: String) {
        val resolvedIn = TranslationLanguages.findByCode(inputCode).code
        val resolvedOut = TranslationLanguages.findByCode(outputCode).code
        context.megaphoneDataStore.edit {
            it[Keys.INPUT_LANGUAGE_CODE] = resolvedIn
            it[Keys.OUTPUT_LANGUAGE_CODE] = resolvedOut
        }
    }
}
