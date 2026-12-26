package com.example.audio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Singleton managing Bluetooth Classic RFCOMM peer-to-peer audio streams between
 * Android devices that have the Megaphone app installed.
 *
 * - Broadcaster role: connects to one or more Android peers running Megaphone in Speaker mode
 *   and fans out 16 kHz mono PCM16 frames with per-peer bounded queues so one slow link
 *   never stalls the local speaker or other receivers.
 * - Receiver role: managed by [MegaphoneReceiverService], accepts incoming Megaphone streams
 *   and delivers decoded audio frames to a low-latency callback.
 */
object BluetoothPeerManager {

    private const val TAG = "BluetoothPeerManager"
    private const val MAX_QUEUED_FRAMES_PER_PEER = 25

    private val sequenceCounter = AtomicInteger(0)
    private val sentAudioFrameCounter = AtomicLong(0L)
    private val activePeers = ConcurrentHashMap<String, PeerConnection>()
    private val discoveredDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val connectingAddresses = ConcurrentHashMap.newKeySet<String>()
    private val failedAddresses = ConcurrentHashMap.newKeySet<String>()

    private var discoveryRegistered = false
    private var appContext: Context? = null
    private var bluetoothAdapter: BluetoothAdapter? = null

    private val stateReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    if (device != null && isCandidateAndroidPeer(device)) {
                        discoveredDevices[device.address] = device
                        publishPeerList()
                    }
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    MegaphoneStateHolder.update { it.copy(isScanningPeers = false) }
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    val enabled = btState == BluetoothAdapter.STATE_ON
                    MegaphoneStateHolder.update { it.copy(bluetoothEnabledOnPhone = enabled) }
                    if (!enabled) {
                        disconnectAllPeers()
                    }
                    publishPeerList()
                }
            }
        }
    }

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothAdapter = manager?.adapter

        if (!discoveryRegistered) {
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            ContextCompat.registerReceiver(
                ctx,
                stateReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            discoveryRegistered = true
        }
        refreshPeers()
    }

    fun hasConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun hasScanPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isBluetoothEnabled(): Boolean {
        return runCatching { bluetoothAdapter?.isEnabled == true }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun refreshPeers() {
        val ctx = appContext ?: return
        val adapter = bluetoothAdapter
        val enabled = adapter != null && runCatching { adapter.isEnabled }.getOrDefault(false)
        MegaphoneStateHolder.update { it.copy(bluetoothEnabledOnPhone = enabled) }

        if (!enabled || !hasConnectPermission(ctx)) {
            publishPeerList()
            return
        }
        publishPeerList()
    }

    @SuppressLint("MissingPermission")
    fun startDiscovery() {
        val ctx = appContext ?: return
        val adapter = bluetoothAdapter ?: run {
            MegaphoneStateHolder.update {
                it.copy(errorMessage = "Bluetooth is not available on this device.")
            }
            return
        }
        if (!hasConnectPermission(ctx) || !hasScanPermission(ctx)) {
            MegaphoneStateHolder.update {
                it.copy(errorMessage = "Allow Bluetooth permissions to scan for nearby Android devices.")
            }
            return
        }
        if (!adapter.isEnabled) {
            MegaphoneStateHolder.update {
                it.copy(errorMessage = "Turn on Bluetooth to scan for nearby Lingote devices.")
            }
            return
        }

        failedAddresses.clear()
        runCatching {
            if (adapter.isDiscovering) {
                adapter.cancelDiscovery()
            }
            val started = adapter.startDiscovery()
            MegaphoneStateHolder.update { it.copy(isScanningPeers = started) }
        }.onFailure {
            MegaphoneStateHolder.update {
                it.copy(
                    isScanningPeers = false,
                    errorMessage = "Could not start Bluetooth scan."
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun stopDiscovery() {
        val ctx = appContext ?: return
        if (!hasScanPermission(ctx)) return
        runCatching {
            bluetoothAdapter?.takeIf { it.isDiscovering }?.cancelDiscovery()
        }
        MegaphoneStateHolder.update { it.copy(isScanningPeers = false) }
    }

    @SuppressLint("MissingPermission")
    fun connectToPeer(address: String) {
        val ctx = appContext ?: return
        val adapter = bluetoothAdapter ?: return
        if (!hasConnectPermission(ctx)) {
            MegaphoneStateHolder.update {
                it.copy(errorMessage = "Bluetooth permission is required to connect.")
            }
            return
        }
        if (!adapter.isEnabled) {
            MegaphoneStateHolder.update {
                it.copy(errorMessage = "Turn on Bluetooth first.")
            }
            return
        }
        if (activePeers.containsKey(address) || connectingAddresses.contains(address)) {
            return
        }

        val device = runCatching {
            discoveredDevices[address] ?: adapter.getRemoteDevice(address)
        }.getOrNull() ?: return

        failedAddresses.remove(address)
        connectingAddresses.add(address)
        publishPeerList()

        Thread({
            var socket: BluetoothSocket? = null
            try {
                if (hasScanPermission(ctx)) {
                    runCatching {
                        if (adapter.isDiscovering) {
                            adapter.cancelDiscovery()
                        }
                    }
                    MegaphoneStateHolder.update { it.copy(isScanningPeers = false) }
                }

                socket = device.createInsecureRfcommSocketToServiceRecord(
                    MegaphonePeerProtocol.SERVICE_UUID
                )
                socket.connect()

                val safeName = safeDeviceName(device)
                val connection = PeerConnection(
                    address = address,
                    name = safeName,
                    socket = socket,
                    onClosed = {
                        activePeers.remove(address)
                        publishPeerList()
                    }
                )
                if (activePeers.isEmpty()) {
                    sentAudioFrameCounter.set(0L)
                }
                activePeers[address] = connection
                connection.start()

                // Send broadcaster device name handshake packet
                val hostName = runCatching {
                    adapter.name?.takeIf { it.isNotBlank() }
                }.getOrNull() ?: Build.MODEL ?: "Lingote Mic"
                val nameBytes = hostName.toByteArray(Charsets.UTF_8).take(128).toByteArray()
                val helloPacket = MegaphonePeerProtocol.encodePacket(
                    type = MegaphonePeerProtocol.TYPE_HELLO,
                    sequence = nextSequence(),
                    payload = nameBytes
                )
                connection.enqueue(helloPacket)
                // Immediately synchronize current mute state so receivers never stay stuck muted
                val initialMuteFlags = if (MegaphoneStateHolder.state.value.isMuted) {
                    MegaphonePeerProtocol.FLAG_MUTED
                } else {
                    0
                }
                val mutePacket = MegaphonePeerProtocol.encodePacket(
                    type = MegaphonePeerProtocol.TYPE_MUTE_STATE,
                    sequence = nextSequence(),
                    flags = initialMuteFlags
                )
                connection.enqueue(mutePacket)
                Log.i(TAG, "Connected to peer $safeName ($address), synced muted=${initialMuteFlags != 0}")
            } catch (_: IOException) {
                runCatching { socket?.close() }
                failedAddresses.add(address)
                val displayName = safeDeviceName(device)
                MegaphoneStateHolder.update {
                    it.copy(
                        errorMessage = "Could not reach $displayName. Open Lingote in Speaker mode on that device and try again."
                    )
                }
            } catch (t: Throwable) {
                runCatching { socket?.close() }
                failedAddresses.add(address)
                MegaphoneStateHolder.update {
                    it.copy(errorMessage = t.localizedMessage ?: "Bluetooth peer connection failed.")
                }
            } finally {
                connectingAddresses.remove(address)
                publishPeerList()
            }
        }, "MegaphonePeerConnect-$address").start()
    }

    fun disconnectPeer(address: String) {
        activePeers.remove(address)?.close()
        connectingAddresses.remove(address)
        failedAddresses.remove(address)
        publishPeerList()
    }

    fun disconnectAllPeers() {
        val snapshot = activePeers.values.toList()
        activePeers.clear()
        connectingAddresses.clear()
        sentAudioFrameCounter.set(0L)
        snapshot.forEach { it.close() }
        publishPeerList()
    }

    fun hasConnectedPeers(): Boolean = activePeers.isNotEmpty()

    /**
     * Broadcasts a chunk of 16 kHz mono PCM16 audio to all connected Android receivers.
     * Drops the oldest queued frame per peer if a single Bluetooth link slows down.
     */
    fun broadcastAudioFrame(
        samples16k: ShortArray,
        sampleCount: Int,
        isMuted: Boolean
    ) {
        if (activePeers.isEmpty() || sampleCount <= 0) return

        val byteCount = MegaphonePeerProtocol.HEADER_SIZE + (sampleCount * 2)
        val packet = ByteArray(byteCount)
        val encodedLen = MegaphonePeerProtocol.encodePcm16Into(
            dest = packet,
            samples = samples16k,
            sampleCount = sampleCount,
            sequence = nextSequence(),
            isMuted = isMuted
        )
        if (encodedLen <= MegaphonePeerProtocol.HEADER_SIZE) return

        activePeers.values.forEach { peer ->
            peer.enqueue(packet)
        }
        val count = sentAudioFrameCounter.incrementAndGet()
        if (count == 1L || count % 10L == 0L) {
            MegaphoneStateHolder.update { it.copy(peerAudioFramesSent = count) }
        }
        if (count == 1L || count % 50L == 0L) {
            Log.d(TAG, "Broadcast audio frame #$count to ${activePeers.size} peer(s), muted=$isMuted, bytes=${packet.size}")
        }
    }

    fun broadcastMuteState(isMuted: Boolean) {
        if (activePeers.isEmpty()) return
        val flags = if (isMuted) MegaphonePeerProtocol.FLAG_MUTED else 0
        val packet = MegaphonePeerProtocol.encodePacket(
            type = MegaphonePeerProtocol.TYPE_MUTE_STATE,
            sequence = nextSequence(),
            flags = flags
        )
        activePeers.values.forEach { it.enqueue(packet) }
    }

    @SuppressLint("MissingPermission")
    fun openReceiverServerSocket(context: Context): BluetoothServerSocket? {
        val adapter = bluetoothAdapter ?: return null
        if (!hasConnectPermission(context) || !adapter.isEnabled) return null
        return runCatching {
            adapter.listenUsingInsecureRfcommWithServiceRecord(
                MegaphonePeerProtocol.SERVICE_NAME,
                MegaphonePeerProtocol.SERVICE_UUID
            )
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    fun safeDeviceName(device: BluetoothDevice): String {
        val ctx = appContext
        if (ctx != null && !hasConnectPermission(ctx)) {
            return "Android Device"
        }
        return runCatching {
            device.name?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: device.address ?: "Android Device"
    }

    private fun nextSequence(): Int = sequenceCounter.incrementAndGet() and 0xFFFF

    @SuppressLint("MissingPermission")
    private fun isCandidateAndroidPeer(device: BluetoothDevice): Boolean {
        val ctx = appContext ?: return true
        if (!hasConnectPermission(ctx)) return true
        val majorClass = runCatching { device.bluetoothClass?.majorDeviceClass }.getOrNull()
        // Exclude pure speakers/headphones; include phones, tablets, computers, and unclassified Android devices
        return majorClass != BluetoothClass.Device.Major.AUDIO_VIDEO &&
            majorClass != BluetoothClass.Device.Major.WEARABLE &&
            majorClass != BluetoothClass.Device.Major.PERIPHERAL &&
            majorClass != BluetoothClass.Device.Major.IMAGING &&
            majorClass != BluetoothClass.Device.Major.HEALTH
    }

    @SuppressLint("MissingPermission")
    private fun publishPeerList() {
        val ctx = appContext
        val adapter = bluetoothAdapter
        val btOn = adapter != null && runCatching { adapter.isEnabled }.getOrDefault(false)
        val hasPerm = ctx != null && hasConnectPermission(ctx)

        val map = linkedMapOf<String, PeerDeviceItem>()

        if (btOn && hasPerm) {
            val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
            bonded.filter { isCandidateAndroidPeer(it) }.forEach { device ->
                val addr = device.address
                map[addr] = PeerDeviceItem(
                    address = addr,
                    name = safeDeviceName(device),
                    isBonded = true,
                    status = resolveStatus(addr)
                )
            }
        }

        discoveredDevices.values.forEach { device ->
            val addr = device.address
            if (!map.containsKey(addr)) {
                map[addr] = PeerDeviceItem(
                    address = addr,
                    name = safeDeviceName(device),
                    isBonded = false,
                    status = resolveStatus(addr)
                )
            }
        }

        // Ensure any actively connected peer is always visible
        activePeers.values.forEach { peer ->
            if (!map.containsKey(peer.address)) {
                map[peer.address] = PeerDeviceItem(
                    address = peer.address,
                    name = peer.name,
                    isBonded = false,
                    status = PeerConnectionStatus.CONNECTED
                )
            }
        }

        val sorted = map.values.sortedWith(
            compareByDescending<PeerDeviceItem> { it.status == PeerConnectionStatus.CONNECTED }
                .thenByDescending { it.status == PeerConnectionStatus.CONNECTING }
                .thenByDescending { it.isBonded }
                .thenBy { it.name.lowercase() }
        )

        if (activePeers.isEmpty()) {
            sentAudioFrameCounter.set(0L)
        }
        val sentFrames = if (activePeers.isEmpty()) 0L else sentAudioFrameCounter.get()
        MegaphoneStateHolder.update {
            it.copy(
                peerDevices = sorted,
                connectedPeerCount = activePeers.size,
                peerAudioFramesSent = sentFrames,
                bluetoothEnabledOnPhone = btOn
            )
        }
    }

    private fun resolveStatus(address: String): PeerConnectionStatus {
        return when {
            activePeers.containsKey(address) -> PeerConnectionStatus.CONNECTED
            connectingAddresses.contains(address) -> PeerConnectionStatus.CONNECTING
            failedAddresses.contains(address) -> PeerConnectionStatus.FAILED
            else -> PeerConnectionStatus.DISCONNECTED
        }
    }

    private class PeerConnection(
        val address: String,
        val name: String,
        private val socket: BluetoothSocket,
        private val onClosed: () -> Unit
    ) {
        private val alive = AtomicBoolean(true)
        private val queue = ArrayBlockingQueue<ByteArray>(MAX_QUEUED_FRAMES_PER_PEER)
        private var writerThread: Thread? = null

        fun start() {
            writerThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                try {
                    val out = socket.outputStream
                    while (alive.get()) {
                        val frame = queue.take()
                        out.write(frame)
                        out.flush()
                    }
                } catch (_: InterruptedException) {
                    // Normal shutdown
                } catch (e: IOException) {
                    Log.w(TAG, "Peer writer disconnected for $name ($address): ${e.message}")
                } catch (t: Throwable) {
                    Log.e(TAG, "Unexpected peer writer failure for $name ($address)", t)
                } finally {
                    close()
                }
            }, "MegaphonePeerWriter-$address").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        }

        fun enqueue(frame: ByteArray) {
            if (!alive.get()) return
            // Drop oldest frame if this specific peer falls behind to keep latency ultra low
            while (!queue.offer(frame)) {
                queue.poll()
            }
        }

        fun close() {
            if (!alive.getAndSet(false)) return
            queue.clear()
            writerThread?.interrupt()
            runCatching { socket.close() }
            onClosed()
        }
    }
}
