package com.example.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.BluetoothAudioRouter
import com.example.audio.MegaphoneEngineState
import com.example.audio.MegaphoneService
import com.example.audio.MegaphoneStateHolder
import com.example.data.MegaphonePreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MegaphoneUiState(
    val engine: MegaphoneEngineState = MegaphoneEngineState(),
    val isDarkMode: Boolean = true,
    val hasMicPermission: Boolean = false,
    val hasBluetoothPermission: Boolean = true,
    val hasNotificationPermission: Boolean = true
)

class MegaphoneViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val preferences = MegaphonePreferences(appContext)
    private val previewRouter = BluetoothAudioRouter(appContext)

    private val permissionState = MutableStateFlow(readPermissions())

    val uiState: StateFlow<MegaphoneUiState> = combine(
        MegaphoneStateHolder.state,
        preferences.settingsFlow,
        permissionState
    ) { engine, settings, perms ->
        val syncedEngine = if (engine.isBroadcasting) {
            engine
        } else {
            engine.copy(
                outputVolume = settings.outputVolume,
                inputGainDb = settings.inputGainDb,
                lowLatencyScoMode = settings.lowLatencyScoMode,
                echoFilterEnabled = settings.echoFilterEnabled,
                routeState = engine.routeState.copy(
                    bluetoothRouteEnabled = settings.bluetoothRouteEnabled
                )
            )
        }
        MegaphoneUiState(
            engine = syncedEngine,
            isDarkMode = settings.isDarkMode,
            hasMicPermission = perms.micGranted,
            hasBluetoothPermission = perms.btGranted,
            hasNotificationPermission = perms.notifGranted
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = MegaphoneUiState()
    )

    init {
        previewRouter.startMonitoring()
        viewModelScope.launch {
            preferences.settingsFlow.collect { settings ->
                previewRouter.configureRoute(
                    bluetoothEnabled = settings.bluetoothRouteEnabled,
                    lowLatencySco = settings.lowLatencyScoMode,
                    broadcasting = MegaphoneStateHolder.state.value.isBroadcasting
                )
            }
        }
    }

    fun refreshPermissionsAndDevices() {
        permissionState.value = readPermissions()
        previewRouter.refreshDevices()
    }

    fun toggleBroadcast() {
        val current = uiState.value
        if (!current.hasMicPermission) return

        if (current.engine.isBroadcasting) {
            MegaphoneService.stop(appContext)
        } else {
            MegaphoneService.start(appContext)
        }
    }

    fun toggleMute() {
        val current = uiState.value.engine
        val nextMuted = !current.isMuted
        if (current.isBroadcasting) {
            MegaphoneService.setMuted(appContext, nextMuted)
        } else {
            MegaphoneStateHolder.update { it.copy(isMuted = nextMuted) }
        }
    }

    fun setOutputVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        MegaphoneStateHolder.update { it.copy(outputVolume = clamped) }
        viewModelScope.launch {
            preferences.setOutputVolume(clamped)
        }
    }

    fun setInputGainDb(gainDb: Float) {
        val clamped = gainDb.coerceIn(0f, 18f)
        MegaphoneStateHolder.update { it.copy(inputGainDb = clamped) }
        viewModelScope.launch {
            preferences.setInputGainDb(clamped)
        }
    }

    fun setBluetoothRouteEnabled(enabled: Boolean) {
        MegaphoneStateHolder.update {
            it.copy(routeState = it.routeState.copy(bluetoothRouteEnabled = enabled))
        }
        viewModelScope.launch {
            preferences.setBluetoothRouteEnabled(enabled)
        }
    }

    fun setLowLatencyScoMode(enabled: Boolean) {
        MegaphoneStateHolder.update { it.copy(lowLatencyScoMode = enabled) }
        viewModelScope.launch {
            preferences.setLowLatencyScoMode(enabled)
        }
    }

    fun setEchoFilterEnabled(enabled: Boolean) {
        MegaphoneStateHolder.update { it.copy(echoFilterEnabled = enabled) }
        viewModelScope.launch {
            preferences.setEchoFilterEnabled(enabled)
        }
    }

    fun toggleDarkMode() {
        val next = !uiState.value.isDarkMode
        viewModelScope.launch {
            preferences.setDarkMode(next)
        }
    }

    fun dismissError() {
        MegaphoneStateHolder.clearError()
    }

    private fun readPermissions(): PermissionSnapshot {
        val mic = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val bt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        return PermissionSnapshot(mic, bt, notif)
    }

    override fun onCleared() {
        previewRouter.stopMonitoring()
        super.onCleared()
    }

    private data class PermissionSnapshot(
        val micGranted: Boolean,
        val btGranted: Boolean,
        val notifGranted: Boolean
    )
}
