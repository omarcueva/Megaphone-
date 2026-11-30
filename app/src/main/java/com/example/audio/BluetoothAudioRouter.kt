package com.example.audio

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat

class BluetoothAudioRouter(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var isRegistered = false
    private var bluetoothRouteEnabled = true
    private var lowLatencyScoMode = false
    private var isBroadcasting = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
        }
    }

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) {
                val scoState = intent.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                )
                val scoActive = scoState == AudioManager.SCO_AUDIO_STATE_CONNECTED
                val connecting = scoState == AudioManager.SCO_AUDIO_STATE_CONNECTING
                MegaphoneStateHolder.update { current ->
                    current.copy(
                        isConnectingRoute = connecting && bluetoothRouteEnabled && lowLatencyScoMode,
                        routeState = current.routeState.copy(scoAudioActive = scoActive)
                    )
                }
                refreshDevices()
            }
        }
    }

    fun startMonitoring() {
        if (isRegistered) return
        isRegistered = true
        audioManager.registerAudioDeviceCallback(deviceCallback, null)
        ContextCompat.registerReceiver(
            context,
            scoReceiver,
            IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        refreshDevices()
    }

    fun stopMonitoring() {
        if (!isRegistered) return
        isRegistered = false
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        runCatching { context.unregisterReceiver(scoReceiver) }
        teardownCommunicationRoute()
    }

    fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isLowLatencyCommunicationBtAvailable(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val hasDirectComm = outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || isBleAudioOutput(it) }
        if (hasDirectComm) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return audioManager.availableCommunicationDevices.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || isBleAudioOutput(it)
            }
        }
        return false
    }

    fun hasBleAudioOutput(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (outputs.any { isBleAudioOutput(it) }) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return audioManager.availableCommunicationDevices.any { isBleAudioOutput(it) }
        }
        return false
    }

    fun refreshDevices(): AudioRouteState {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)

        val a2dpDevice = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val scoDevice = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val bleDevice = outputs.firstOrNull { isBleAudioOutput(it) }
        val wiredDevice = outputs.firstOrNull { isWiredOutput(it) }
        val builtInMic = inputs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val supportsLowLatencyCommBt = isLowLatencyCommunicationBtAvailable()

        val btDevices = listOfNotNull(a2dpDevice, bleDevice, scoDevice)
            .mapNotNull { deviceLabel(it) }
            .distinct()

        // Prefer high-bandwidth BLE Audio first, then A2DP (clean), and only SCO when explicitly enabled
        val preferredBt = when {
            lowLatencyScoMode -> bleDevice ?: scoDevice ?: a2dpDevice
            else -> bleDevice ?: a2dpDevice ?: scoDevice
        }

        val activeDevice = if (bluetoothRouteEnabled) {
            preferredBt ?: wiredDevice
        } else {
            wiredDevice
        }

        val activeRouteType = when {
            activeDevice == null -> OutputRouteType.PHONE_SPEAKER
            activeDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> OutputRouteType.BLUETOOTH_A2DP
            activeDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> OutputRouteType.BLUETOOTH_SCO
            isBleAudioOutput(activeDevice) -> OutputRouteType.BLUETOOTH_BLE
            isWiredOutput(activeDevice) -> OutputRouteType.WIRED_HEADSET
            else -> OutputRouteType.PHONE_SPEAKER
        }

        val btName = preferredBt?.let { deviceLabel(it) }
        val activeName = activeDevice?.let { deviceLabel(it) } ?: "Phone Speaker"

        val routeState = AudioRouteState(
            bluetoothConnected = preferredBt != null,
            bluetoothDeviceName = btName,
            activeRouteType = activeRouteType,
            activeOutputName = activeName,
            builtInMicAvailable = builtInMic,
            scoAudioActive = isScoOrCommActive(),
            supportsLowLatencyCommBt = supportsLowLatencyCommBt,
            bluetoothRouteEnabled = bluetoothRouteEnabled,
            availableBluetoothDevices = btDevices
        )

        MegaphoneStateHolder.update { it.copy(routeState = routeState) }
        return routeState
    }

    fun findPreferredOutputDevice(
        bluetoothEnabled: Boolean,
        preferSco: Boolean
    ): AudioDeviceInfo? {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (!bluetoothEnabled) {
            return outputs.firstOrNull { isWiredOutput(it) }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        }

        val a2dp = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val sco = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val ble = outputs.firstOrNull { isBleAudioOutput(it) }

        return if (preferSco) {
            ble ?: sco ?: a2dp ?: outputs.firstOrNull { isWiredOutput(it) }
        } else {
            ble ?: a2dp ?: sco ?: outputs.firstOrNull { isWiredOutput(it) }
        }
    }

    fun findBuiltInMic(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    fun configureRoute(
        bluetoothEnabled: Boolean,
        lowLatencySco: Boolean,
        broadcasting: Boolean
    ): Boolean {
        this.bluetoothRouteEnabled = bluetoothEnabled
        this.lowLatencyScoMode = lowLatencySco
        this.isBroadcasting = broadcasting

        if (!broadcasting) {
            teardownCommunicationRoute()
            refreshDevices()
            return false
        }

        // Auto-use BLE Audio (clean & low latency) when available;
        // only enter classic SCO call mode when user explicitly enables lowLatencySco.
        val usingCommChannel = if (bluetoothEnabled && (hasBleAudioOutput() || lowLatencySco)) {
            activateCommunicationRoute(allowClassicSco = lowLatencySco)
        } else {
            teardownCommunicationRoute()
            false
        }
        refreshDevices()
        return usingCommChannel
    }

    private fun activateCommunicationRoute(allowClassicSco: Boolean): Boolean {
        val commDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val avail = audioManager.availableCommunicationDevices
            avail.firstOrNull { isBleAudioOutput(it) }
                ?: if (allowClassicSco) avail.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } else null
        } else if (allowClassicSco) {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        } else {
            null
        }

        if (commDevice == null) {
            teardownCommunicationRoute()
            return false
        }

        return runCatching {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.setCommunicationDevice(commDevice)
            } else {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
            }
            true
        }.getOrElse {
            teardownCommunicationRoute()
            false
        }
    }

    private fun teardownCommunicationRoute() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                if (audioManager.isBluetoothScoOn) {
                    audioManager.isBluetoothScoOn = false
                    audioManager.stopBluetoothSco()
                }
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun isScoOrCommActive(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val current = audioManager.communicationDevice
            current != null && (current.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || isBleAudioOutput(current))
        } else {
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn
        }
    }

    private fun isBleAudioOutput(device: AudioDeviceInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
        ) {
            return true
        }
        return false
    }

    private fun isWiredOutput(device: AudioDeviceInfo): Boolean {
        return device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            device.type == AudioDeviceInfo.TYPE_USB_DEVICE
    }

    private fun deviceLabel(device: AudioDeviceInfo): String {
        val raw = runCatching { device.productName?.toString()?.trim() }.getOrNull()
        if (!raw.isNullOrBlank()) return raw
        return when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth Speaker"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Headset"
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Audio"
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio"
            else -> if (isBleAudioOutput(device)) "BLE Audio Speaker" else "Phone Speaker"
        }
    }
}
