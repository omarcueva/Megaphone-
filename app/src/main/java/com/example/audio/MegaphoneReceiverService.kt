package com.example.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.MegaphonePreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Foreground service that turns this Android device into a Bluetooth Megaphone Receiver.
 * Accepts an incoming RFCOMM connection from another phone running Megaphone in Mic mode
 * and plays the live 16 kHz PCM16 voice stream with low latency.
 */
class MegaphoneReceiverService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val running = AtomicBoolean(false)

    private var serverSocket: BluetoothServerSocket? = null
    private var activeClientSocket: BluetoothSocket? = null
    private var acceptThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var receiverVolume: Float = 0.90f

    @Volatile
    private var localMuted: Boolean = false

    private lateinit var preferences: MegaphonePreferences

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        BluetoothPeerManager.initialize(applicationContext)
        preferences = MegaphonePreferences(applicationContext)

        serviceScope.launch {
            preferences.settingsFlow.collectLatest { settings ->
                receiverVolume = settings.receiverVolume.coerceIn(0f, 1f)
                MegaphoneStateHolder.update {
                    it.copy(receiverState = it.receiverState.copy(volume = receiverVolume))
                }
            }
        }

        serviceScope.launch {
            MegaphoneStateHolder.state
                .map { it.receiverState }
                .distinctUntilChanged { a, b ->
                    a.isListening == b.isListening &&
                        a.isConnected == b.isConnected &&
                        a.hostDeviceName == b.hostDeviceName &&
                        a.isLocalMuted == b.isLocalMuted &&
                        a.isHostMuted == b.isHostMuted
                }
                .collectLatest {
                    if (it.isListening) {
                        updateNotification()
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startListening()
            ACTION_STOP -> stopListening()
            ACTION_TOGGLE_MUTE -> {
                localMuted = !localMuted
                MegaphoneStateHolder.update {
                    it.copy(receiverState = it.receiverState.copy(isLocalMuted = localMuted))
                }
                updateNotification()
            }
            ACTION_SET_MUTE -> {
                localMuted = intent.getBooleanExtra(EXTRA_MUTED, false)
                MegaphoneStateHolder.update {
                    it.copy(receiverState = it.receiverState.copy(isLocalMuted = localMuted))
                }
                updateNotification()
            }
        }
        return START_NOT_STICKY
    }

    private fun startListening() {
        if (!BluetoothPeerManager.hasConnectPermission(this)) {
            MegaphoneStateHolder.update {
                it.copy(errorMessage = getString(R.string.receiver_perm_required))
            }
            stopSelf()
            return
        }
        if (!BluetoothPeerManager.isBluetoothEnabled()) {
            MegaphoneStateHolder.update {
                it.copy(errorMessage = getString(R.string.receiver_bt_required))
            }
            stopSelf()
            return
        }

        if (running.getAndSet(true)) {
            return
        }

        acquireWakeLock()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        BluetoothPeerManager.disconnectAllPeers()

        MegaphoneStateHolder.update {
            it.copy(
                receiverState = it.receiverState.copy(
                    isListening = true,
                    isConnected = false,
                    hostDeviceName = null,
                    isHostMuted = false,
                    vuLevel = 0f,
                    peakDbfs = -54f,
                    packetsReceived = 0L
                )
            )
        }

        acceptThread = Thread(::runServerLoop, "MegaphoneReceiverServer").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun stopListening() {
        running.set(false)
        runCatching { activeClientSocket?.close() }
        activeClientSocket = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.let { t ->
            t.interrupt()
            runCatching { t.join(500) }
        }
        acceptThread = null
        releaseWakeLock()
        MegaphoneStateHolder.update {
            it.copy(
                receiverState = it.receiverState.copy(
                    isListening = false,
                    isConnected = false,
                    hostDeviceName = null,
                    isHostMuted = false,
                    vuLevel = 0f,
                    peakDbfs = -54f
                )
            )
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun runServerLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        while (running.get()) {
            val server = BluetoothPeerManager.openReceiverServerSocket(applicationContext)
            if (server == null) {
                MegaphoneStateHolder.update {
                    it.copy(errorMessage = getString(R.string.receiver_bt_required))
                }
                break
            }
            serverSocket = server

            val client: BluetoothSocket? = try {
                server.accept()
            } catch (_: IOException) {
                null
            } finally {
                runCatching { server.close() }
                serverSocket = null
            }

            if (client == null) {
                if (!running.get()) break
                continue
            }

            activeClientSocket = client
            val initialHostName = BluetoothPeerManager.safeDeviceName(client.remoteDevice)
            MegaphoneStateHolder.update {
                it.copy(
                    receiverState = it.receiverState.copy(
                        isConnected = true,
                        hostDeviceName = initialHostName,
                        isHostMuted = false,
                        packetsReceived = 0L
                    )
                )
            }

            handleConnectedBroadcaster(client, initialHostName)

            runCatching { client.close() }
            activeClientSocket = null
            MegaphoneStateHolder.update {
                it.copy(
                    receiverState = it.receiverState.copy(
                        isConnected = false,
                        hostDeviceName = null,
                        isHostMuted = false,
                        vuLevel = 0f,
                        peakDbfs = -54f,
                        packetsReceived = 0L
                    )
                )
            }
        }

        if (running.get()) {
            serviceScope.launch { stopListening() }
        }
    }

    private fun handleConnectedBroadcaster(socket: BluetoothSocket, defaultHostName: String) {
        val sampleRate = MegaphonePeerProtocol.STREAM_SAMPLE_RATE_HZ
        var audioTrack = createReceiverAudioTrack(sampleRate) ?: run {
            Log.e(TAG, "Failed to initialize receiver AudioTrack at $sampleRate Hz")
            MegaphoneStateHolder.update {
                it.copy(errorMessage = "Could not start speaker playback on this device.")
            }
            return
        }
        val headerBuf = ByteArray(MegaphonePeerProtocol.HEADER_SIZE)
        val payloadBuf = ByteArray(MegaphonePeerProtocol.MAX_PAYLOAD_BYTES)
        val sampleBuf = ShortArray(MegaphonePeerProtocol.MAX_PAYLOAD_BYTES / 2)
        var lastMeterUpdateNs = 0L
        var receivedAudioPackets = 0L

        try {
            val input = socket.inputStream
            runCatching { audioTrack.play() }.onFailure { err ->
                Log.w(TAG, "Receiver audioTrack.play() threw; recreating", err)
                runCatching { audioTrack.release() }
                audioTrack = createReceiverAudioTrack(sampleRate) ?: run {
                    MegaphoneStateHolder.update {
                        it.copy(errorMessage = "Could not start speaker playback on this device.")
                    }
                    return
                }
                audioTrack.play()
            }

            while (running.get()) {
                val packet = MegaphonePeerProtocol.readNextPacket(input, headerBuf, payloadBuf)
                    ?: break

                when (packet.type) {
                    MegaphonePeerProtocol.TYPE_HELLO -> {
                        val parsedName = String(packet.payload, 0, packet.payloadLength, Charsets.UTF_8)
                            .trim()
                            .takeIf { it.isNotBlank() }
                            ?: defaultHostName
                        MegaphoneStateHolder.update {
                            it.copy(
                                receiverState = it.receiverState.copy(
                                    isConnected = true,
                                    hostDeviceName = parsedName
                                )
                            )
                        }
                    }

                    MegaphonePeerProtocol.TYPE_MUTE_STATE -> {
                        MegaphoneStateHolder.update {
                            it.copy(
                                receiverState = it.receiverState.copy(
                                    isHostMuted = packet.isMuted,
                                    vuLevel = if (packet.isMuted) 0f else it.receiverState.vuLevel,
                                    peakDbfs = if (packet.isMuted) -54f else it.receiverState.peakDbfs
                                )
                            )
                        }
                    }

                    MegaphonePeerProtocol.TYPE_AUDIO_PCM16 -> {
                        val count = MegaphonePeerProtocol.decodePcm16(
                            payload = packet.payload,
                            payloadLength = packet.payloadLength,
                            outSamples = sampleBuf
                        )
                        if (count <= 0) continue

                        receivedAudioPackets++
                        if (receivedAudioPackets == 1L || receivedAudioPackets % 50L == 0L) {
                            Log.d(TAG, "Received audio packet #$receivedAudioPackets (samples=$count, hostMuted=${packet.isMuted}, localMuted=$localMuted)")
                        }

                        val hostMuted = packet.isMuted
                        val muted = localMuted || hostMuted
                        val vol = receiverVolume

                        var sumSquares = 0.0
                        for (i in 0 until count) {
                            if (muted) {
                                sampleBuf[i] = 0
                            } else {
                                val scaled = (sampleBuf[i] * vol).roundToInt().coerceIn(-32768, 32767)
                                sampleBuf[i] = scaled.toShort()
                                val norm = scaled / 32768.0
                                sumSquares += norm * norm
                            }
                        }

                        if (audioTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            runCatching { audioTrack.play() }
                        }

                        val written = audioTrack.write(sampleBuf, 0, count, AudioTrack.WRITE_BLOCKING)
                        if (written < 0) {
                            // Recover cleanly if the output route changed or AudioTrack died
                            runCatching {
                                audioTrack.pause()
                                audioTrack.flush()
                                audioTrack.stop()
                                audioTrack.release()
                            }
                            audioTrack = createReceiverAudioTrack(sampleRate) ?: break
                            audioTrack.play()
                            audioTrack.write(sampleBuf, 0, count, AudioTrack.WRITE_BLOCKING)
                        }

                        val now = System.nanoTime()
                        if (receivedAudioPackets == 1L || now - lastMeterUpdateNs >= 40_000_000L) {
                            lastMeterUpdateNs = now
                            val rms = sqrt(sumSquares / count).toFloat()
                            val dbfs = AudioDsp.rmsToDbfs(rms)
                            val meter = AudioDsp.dbfsToNormalizedMeter(dbfs)
                            val latencyMs = ((audioTrack.bufferSizeInFrames.toFloat() / sampleRate) * 1000f)
                                .roundToInt()
                                .coerceAtLeast(16)
                            val pktCount = receivedAudioPackets
                            MegaphoneStateHolder.update {
                                it.copy(
                                    receiverState = it.receiverState.copy(
                                        isHostMuted = hostMuted,
                                        vuLevel = meter,
                                        peakDbfs = dbfs,
                                        estimatedLatencyMs = latencyMs,
                                        packetsReceived = pktCount
                                    )
                                )
                            }
                        }
                    }
                }
            }
        } catch (e: IOException) {
            Log.i(TAG, "Broadcaster disconnected after $receivedAudioPackets audio packet(s): ${e.message}")
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected receiver playback failure", t)
        } finally {
            runCatching {
                audioTrack.pause()
                audioTrack.flush()
                audioTrack.stop()
                audioTrack.release()
            }
        }
    }

    private fun createReceiverAudioTrack(sampleRate: Int): AudioTrack? {
        return buildReceiverTrack(sampleRate, lowLatency = true)
            ?: buildReceiverTrack(sampleRate, lowLatency = false)
    }

    private fun buildReceiverTrack(sampleRate: Int, lowLatency: Boolean): AudioTrack? {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            encoding
        )
        if (minBuf <= 0) return null

        // Target ~80 ms jitter-resistant buffer (1280 frames @ 16 kHz) for smooth Bluetooth RFCOMM playback
        val chunkFrames = 320
        val multiplier = if (lowLatency) 6 else 8
        val targetBufBytes = max(minBuf * 2, chunkFrames * multiplier * 2)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val builder = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(targetBufBytes)

        if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }

        val track = runCatching { builder.build() }.getOrNull() ?: return null
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return null
        }

        runCatching {
            val minFrames = max(minBuf / 2, chunkFrames * 4)
            val desiredFrames = min(minFrames, track.bufferCapacityInFrames)
            track.setBufferSizeInFrames(desiredFrames)
        }
        runCatching { track.setVolume(AudioTrack.getMaxVolume()) }
        return track
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Megaphone::ReceiverWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.receiver_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.receiver_notif_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val rState = MegaphoneStateHolder.state.value.receiverState
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            10,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteIntent = Intent(this, MegaphoneReceiverService::class.java).apply {
            action = ACTION_TOGGLE_MUTE
        }
        val mutePending = PendingIntent.getService(
            this,
            11,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MegaphoneReceiverService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            12,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (rState.isConnected) {
            getString(
                R.string.receiver_notif_title_live,
                rState.hostDeviceName ?: "Lingote Mic"
            )
        } else {
            getString(R.string.receiver_notif_title_listening)
        }

        val text = when {
            rState.isLocalMuted || rState.isHostMuted -> getString(R.string.receiver_notif_text_muted)
            rState.isConnected -> getString(R.string.receiver_notif_text_live)
            else -> getString(R.string.receiver_notif_text_listening)
        }

        val muteLabel = if (rState.isLocalMuted) {
            getString(R.string.notification_action_unmute)
        } else {
            getString(R.string.notification_action_mute)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_megaphone_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, muteLabel, mutePending)
            .addAction(0, getString(R.string.notification_action_stop), stopPending)
            .build()
    }

    override fun onDestroy() {
        stopListening()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "MegaphoneReceiver"
        private const val CHANNEL_ID = "megaphone_receiver_channel"
        private const val NOTIFICATION_ID = 4202

        const val ACTION_START = "com.example.action.RECEIVER_START"
        const val ACTION_STOP = "com.example.action.RECEIVER_STOP"
        const val ACTION_TOGGLE_MUTE = "com.example.action.RECEIVER_TOGGLE_MUTE"
        const val ACTION_SET_MUTE = "com.example.action.RECEIVER_SET_MUTE"
        const val EXTRA_MUTED = "extra_muted"

        fun start(context: Context) {
            val intent = Intent(context, MegaphoneReceiverService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, MegaphoneReceiverService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun setMuted(context: Context, muted: Boolean) {
            val intent = Intent(context, MegaphoneReceiverService::class.java).apply {
                action = ACTION_SET_MUTE
                putExtra(EXTRA_MUTED, muted)
            }
            context.startService(intent)
        }
    }
}
