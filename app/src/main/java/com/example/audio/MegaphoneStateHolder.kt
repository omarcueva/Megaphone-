package com.example.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class AppMode {
    BROADCAST,
    RECEIVE
}

enum class OutputRouteType {
    BLUETOOTH_A2DP,
    BLUETOOTH_SCO,
    BLUETOOTH_BLE,
    WIRED_HEADSET,
    PHONE_SPEAKER,
    NONE
}

enum class PeerConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    FAILED
}

data class PeerDeviceItem(
    val address: String,
    val name: String,
    val isBonded: Boolean,
    val status: PeerConnectionStatus = PeerConnectionStatus.DISCONNECTED
)

data class ReceiverState(
    val isListening: Boolean = false,
    val isConnected: Boolean = false,
    val hostDeviceName: String? = null,
    val isHostMuted: Boolean = false,
    val isLocalMuted: Boolean = false,
    val volume: Float = 0.90f,
    val vuLevel: Float = 0f,
    val peakDbfs: Float = -54f,
    val estimatedLatencyMs: Int = 24,
    val packetsReceived: Long = 0L
)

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
    val playOnLocalOutput: Boolean = false,
    val bluetoothEnabledOnPhone: Boolean = true,
    val isScanningPeers: Boolean = false,
    val peerDevices: List<PeerDeviceItem> = emptyList(),
    val connectedPeerCount: Int = 0,
    val peerAudioFramesSent: Long = 0L,
    val receiverState: ReceiverState = ReceiverState(),
    val routeState: AudioRouteState = AudioRouteState(),
    val translationState: TranslationState = TranslationState(),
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
