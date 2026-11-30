package com.example.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class OutputRouteType {
    BLUETOOTH_A2DP,
    BLUETOOTH_SCO,
    BLUETOOTH_BLE,
    WIRED_HEADSET,
    PHONE_SPEAKER,
    NONE
}

data class AudioRouteState(
    val bluetoothConnected: Boolean = false,
    val bluetoothDeviceName: String? = null,
    val activeRouteType: OutputRouteType = OutputRouteType.PHONE_SPEAKER,
    val activeOutputName: String = "Phone Speaker",
    val builtInMicAvailable: Boolean = true,
    val scoAudioActive: Boolean = false,
    val supportsLowLatencyCommBt: Boolean = false,
    val bluetoothRouteEnabled: Boolean = true,
    val availableBluetoothDevices: List<String> = emptyList()
)

data class MegaphoneEngineState(
    val isBroadcasting: Boolean = false,
    val isMuted: Boolean = false,
    val isConnectingRoute: Boolean = false,
    val outputVolume: Float = 0.85f,
    val inputGainDb: Float = 6.0f,
    val vuLevel: Float = 0f,
    val peakDbfs: Float = -54f,
    val isClipping: Boolean = false,
    val sampleRateHz: Int = 48000,
    val bufferFrames: Int = 192,
    val activeBufferFrames: Int = 384,
    val estimatedLatencyMs: Int = 8,
    val aecSupported: Boolean = false,
    val nsSupported: Boolean = false,
    val echoFilterEnabled: Boolean = false,
    val lowLatencyScoMode: Boolean = false,
    val routeState: AudioRouteState = AudioRouteState(),
    val errorMessage: String? = null
)

object MegaphoneStateHolder {
    private val _state = MutableStateFlow(MegaphoneEngineState())
    val state: StateFlow<MegaphoneEngineState> = _state.asStateFlow()

    fun update(transform: (MegaphoneEngineState) -> MegaphoneEngineState) {
        _state.update(transform)
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }
}
