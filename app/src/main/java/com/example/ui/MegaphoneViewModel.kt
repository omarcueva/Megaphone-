package com.example.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.AppMode
import com.example.audio.BluetoothAudioRouter
import com.example.audio.BluetoothPeerManager
import com.example.audio.MegaphoneEngineState
import com.example.audio.MegaphoneReceiverService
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
    val appMode: AppMode = AppMode.BROADCAST,
    val isDarkMode: Boolean = true,
    val hasMicPermission: Boolean = false,
    val hasBluetoothPermission: Boolean = true,
    val hasBluetoothScanPermission: Boolean = true,
    val hasNotificationPermission: Boolean = true
)

class MegaphoneViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val preferences = MegaphonePreferences(appContext)
    private val previewRouter = BluetoothAudioRouter(appContext)

    private val permissionState = MutableStateFlow(readPermissions())
    private val appModeState = MutableStateFlow(
        if (MegaphoneStateHolder.state.value.receiverState.isListening) {
            AppMode.RECEIVE
        } else {
            AppMode.BROADCAST
        }
    )

    val uiState: StateFlow<MegaphoneUiState> = combine(
        MegaphoneStateHolder.state,
        preferences.settingsFlow,
        permissionState,
        appModeState
    ) { engine, settings, perms, mode ->
        val syncedEngine = if (engine.isBroadcasting) {
            engine
        } else {
            engine.copy(
                outputVolume = settings.outputVolume,
                inputGainDb = settings.inputGainDb,
                lowLatencyScoMode = settings.lowLatencyScoMode,
                echoFilterEnabled = settings.echoFilterEnabled,
                playOnLocalOutput = settings.playOnLocalOutput,
                receiverState = engine.receiverState.copy(
                    volume = settings.receiverVolume
                ),
                routeState = engine.routeState.copy(
                    bluetoothRouteEnabled = settings.bluetoothRouteEnabled
                ),
                translationState = engine.translationState.copy(
                    inputLanguageCode = settings.inputLanguageCode,
                    outputLanguageCode = settings.outputLanguageCode
                )
            )
        }
        MegaphoneUiState(
            engine = syncedEngine,
            appMode = mode,
            isDarkMode = settings.isDarkMode,
            hasMicPermission = perms.micGranted,
            hasBluetoothPermission = perms.btConnectGranted,
            hasBluetoothScanPermission = perms.btScanGranted,
            hasNotificationPermission = perms.notifGranted
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = MegaphoneUiState()
    )

    init {
        BluetoothPeerManager.initialize(appContext)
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
        BluetoothPeerManager.refreshPeers()
    }

    fun selectMode(mode: AppMode) {
        if (appModeState.value == mode) return
        val engine = MegaphoneStateHolder.state.value
        if (mode == AppMode.RECEIVE) {
            if (engine.isBroadcasting) {
                MegaphoneService.stop(appContext)
            }
            BluetoothPeerManager.disconnectAllPeers()
        } else if (mode == AppMode.BROADCAST && engine.receiverState.isListening) {
            MegaphoneReceiverService.stop(appContext)
        }
        appModeState.value = mode
        refreshPermissionsAndDevices()
    }

    fun toggleBroadcast() {
        val current = uiState.value
        if (!current.hasMicPermission) return

        if (current.engine.isBroadcasting) {
            MegaphoneService.stop(appContext)
        } else {
            if (current.engine.receiverState.isListening) {
                MegaphoneReceiverService.stop(appContext)
            }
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

    fun setPlayOnLocalOutput(enabled: Boolean) {
        MegaphoneStateHolder.update { it.copy(playOnLocalOutput = enabled) }
        viewModelScope.launch {
            preferences.setPlayOnLocalOutput(enabled)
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

    fun setInputLanguage(code: String) {
        MegaphoneStateHolder.update {
            it.copy(
                translationState = it.translationState.copy(
                    inputLanguageCode = code,
                    errorMessage = null
                )
            )
        }
        viewModelScope.launch {
            preferences.setInputLanguageCode(code)
        }
    }

    fun setOutputLanguage(code: String) {
        MegaphoneStateHolder.update {
            it.copy(
                translationState = it.translationState.copy(
                    outputLanguageCode = code,
                    errorMessage = null
                )
            )
        }
        viewModelScope.launch {
            preferences.setOutputLanguageCode(code)
        }
    }

    fun swapLanguages() {
        val current = uiState.value.engine.translationState
        val newIn = current.outputLanguageCode
        val newOut = current.inputLanguageCode
        MegaphoneStateHolder.update {
            it.copy(
                translationState = it.translationState.copy(
                    inputLanguageCode = newIn,
                    outputLanguageCode = newOut,
                    errorMessage = null
                )
            )
        }
        viewModelScope.launch {
            preferences.setLanguages(newIn, newOut)
        }
    }

    fun startPeerScan() {
        BluetoothPeerManager.startDiscovery()
    }

    fun connectPeer(address: String) {
        BluetoothPeerManager.connectToPeer(address)
    }

    fun disconnectPeer(address: String) {
        BluetoothPeerManager.disconnectPeer(address)
    }

    fun toggleReceiverListening() {
        val current = uiState.value
        if (current.engine.receiverState.isListening) {
            MegaphoneReceiverService.stop(appContext)
        } else {
            if (current.engine.isBroadcasting) {
                MegaphoneService.stop(appContext)
            }
            MegaphoneReceiverService.start(appContext)
        }
    }

    fun toggleReceiverMute() {
        val current = uiState.value.engine.receiverState
        val nextMuted = !current.isLocalMuted
        if (current.isListening) {
            MegaphoneReceiverService.setMuted(appContext, nextMuted)
        } else {
            MegaphoneStateHolder.update {
                it.copy(receiverState = it.receiverState.copy(isLocalMuted = nextMuted))
            }
        }
    }

    fun setReceiverVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        MegaphoneStateHolder.update {
            it.copy(receiverState = it.receiverState.copy(volume = clamped))
        }
        viewModelScope.launch {
            preferences.setReceiverVolume(clamped)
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

        val btConnect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val btScan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_SCAN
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

        return PermissionSnapshot(mic, btConnect, btScan, notif)
    }

    override fun onCleared() {
        BluetoothPeerManager.stopDiscovery()
        previewRouter.stopMonitoring()
        super.onCleared()
    }

    private data class PermissionSnapshot(
        val micGranted: Boolean,
        val btConnectGranted: Boolean,
        val btScanGranted: Boolean,
        val notifGranted: Boolean
    )
}
