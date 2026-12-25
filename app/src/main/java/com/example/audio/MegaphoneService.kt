package com.example.audio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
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

class MegaphoneService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var router: BluetoothAudioRouter
    private lateinit var audioEngine: MegaphoneAudioEngine
    private lateinit var translatorEngine: OnDeviceLiveTranslatorEngine
    private lateinit var preferences: MegaphonePreferences
    private var wakeLock: PowerManager.WakeLock? = null
    private var serviceActive: Boolean = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        BluetoothPeerManager.initialize(applicationContext)
        router = BluetoothAudioRouter(applicationContext)
        router.startMonitoring()
        audioEngine = MegaphoneAudioEngine(applicationContext, router)
        translatorEngine = OnDeviceLiveTranslatorEngine(applicationContext, router)
        preferences = MegaphonePreferences(applicationContext)

        serviceScope.launch {
            preferences.settingsFlow.collectLatest { settings ->
                val currentMute = MegaphoneStateHolder.state.value.isMuted
                val shouldTranslate = TranslationLanguages.isTranslationActive(
                    settings.inputLanguageCode,
                    settings.outputLanguageCode
                )

                MegaphoneStateHolder.update { current ->
                    current.copy(
                        translationState = current.translationState.copy(
                            inputLanguageCode = settings.inputLanguageCode,
                            outputLanguageCode = settings.outputLanguageCode
                        )
                    )
                }

                translatorEngine.updateLanguages(
                    inputCode = settings.inputLanguageCode,
                    outputCode = settings.outputLanguageCode
                )
                translatorEngine.updateMixControls(
                    volume = settings.outputVolume,
                    muted = currentMute
                )
                translatorEngine.updatePlayOnLocalOutput(settings.playOnLocalOutput)
                translatorEngine.updateRoutingOptions(
                    bluetoothEnabled = settings.bluetoothRouteEnabled,
                    lowLatencySco = settings.lowLatencyScoMode
                )

                audioEngine.updateMixControls(
                    volume = settings.outputVolume,
                    gainDb = settings.inputGainDb,
                    muted = currentMute
                )
                audioEngine.updatePlayOnLocalOutput(settings.playOnLocalOutput)
                audioEngine.updateRoutingOptions(
                    bluetoothEnabled = settings.bluetoothRouteEnabled,
                    lowLatencySco = settings.lowLatencyScoMode,
                    echoFilter = settings.echoFilterEnabled
                )

                // Hot-switch between direct low-latency PCM passthrough and AI voice translation if languages change while live
                if (serviceActive) {
                    if (shouldTranslate && audioEngine.isRunning()) {
                        audioEngine.stop()
                        if (!translatorEngine.start()) {
                            stopBroadcast()
                        } else {
                            updateNotification()
                        }
                    } else if (!shouldTranslate && translatorEngine.isRunning()) {
                        translatorEngine.stop()
                        if (!audioEngine.start()) {
                            stopBroadcast()
                        } else {
                            updateNotification()
                        }
                    }
                }
            }
        }

        serviceScope.launch {
            MegaphoneStateHolder.state
                .map {
                    listOf(
                        it.isBroadcasting,
                        it.isMuted,
                        it.routeState.activeOutputName,
                        it.connectedPeerCount,
                        it.playOnLocalOutput,
                        it.translationState.inputLanguageCode,
                        it.translationState.outputLanguageCode
                    )
                }
                .distinctUntilChanged()
                .collectLatest {
                    if (MegaphoneStateHolder.state.value.isBroadcasting) {
                        updateNotification()
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startBroadcast()
            ACTION_STOP -> stopBroadcast()
            ACTION_TOGGLE_MUTE -> {
                val nextMuted = !MegaphoneStateHolder.state.value.isMuted
                applyMuteState(nextMuted)
            }
            ACTION_SET_MUTE -> {
                val nextMuted = intent.getBooleanExtra(EXTRA_MUTED, false)
                applyMuteState(nextMuted)
            }
            ACTION_REFRESH_ROUTE -> {
                router.refreshDevices()
                val current = MegaphoneStateHolder.state.value
                audioEngine.updateRoutingOptions(
                    bluetoothEnabled = current.routeState.bluetoothRouteEnabled,
                    lowLatencySco = current.lowLatencyScoMode,
                    echoFilter = current.echoFilterEnabled
                )
                translatorEngine.updateRoutingOptions(
                    bluetoothEnabled = current.routeState.bluetoothRouteEnabled,
                    lowLatencySco = current.lowLatencyScoMode
                )
            }
        }
        return START_NOT_STICKY
    }

    private fun applyMuteState(muted: Boolean) {
        val current = MegaphoneStateHolder.state.value
        audioEngine.updateMixControls(current.outputVolume, current.inputGainDb, muted)
        translatorEngine.updateMixControls(current.outputVolume, muted)
        updateNotification()
    }

    private fun startBroadcast() {
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            MegaphoneStateHolder.update {
                it.copy(
                    isBroadcasting = false,
                    errorMessage = getString(R.string.permission_mic_body)
                )
            }
            stopSelf()
            return
        }

        acquireWakeLock()
        serviceActive = true

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val currentState = MegaphoneStateHolder.state.value
        val useTranslation = currentState.translationState.isTranslationEnabled

        val started = if (useTranslation) {
            audioEngine.stop()
            translatorEngine.updateLanguages(
                inputCode = currentState.translationState.inputLanguageCode,
                outputCode = currentState.translationState.outputLanguageCode
            )
            translatorEngine.updateMixControls(
                volume = currentState.outputVolume,
                muted = currentState.isMuted
            )
            translatorEngine.updatePlayOnLocalOutput(currentState.playOnLocalOutput)
            translatorEngine.updateRoutingOptions(
                bluetoothEnabled = currentState.routeState.bluetoothRouteEnabled,
                lowLatencySco = currentState.lowLatencyScoMode
            )
            translatorEngine.start()
        } else {
            translatorEngine.stop()
            audioEngine.start()
        }

        if (!started) {
            stopBroadcast()
        } else {
            updateNotification()
        }
    }

    private fun stopBroadcast() {
        serviceActive = false
        audioEngine.stop()
        translatorEngine.stop()
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Megaphone::AudioStreamWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(4 * 60 * 60 * 1000L) // Safety timeout of 4 hours
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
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
        val state = MegaphoneStateHolder.state.value
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteIntent = Intent(this, MegaphoneService::class.java).apply {
            action = ACTION_TOGGLE_MUTE
        }
        val mutePendingIntent = PendingIntent.getService(
            this,
            1,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MegaphoneService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val trState = state.translationState
        val title = when {
            state.isMuted -> getString(R.string.notification_title_muted)
            trState.isTranslationEnabled -> getString(
                R.string.notification_title_translating_fmt,
                trState.inputLanguage.shortBadge,
                trState.outputLanguage.shortBadge
            )
            else -> getString(R.string.notification_title_live)
        }
        val destinationSummary = when {
            state.connectedPeerCount > 0 && state.playOnLocalOutput ->
                "${state.routeState.activeOutputName} + ${state.connectedPeerCount} app device(s)"
            state.connectedPeerCount > 0 ->
                "${state.connectedPeerCount} Lingote app device(s)"
            else -> state.routeState.activeOutputName
        }
        val routeText = getString(R.string.notification_text_route_fmt, destinationSummary)
        val muteActionTitle = if (state.isMuted) {
            getString(R.string.notification_action_unmute)
        } else {
            getString(R.string.notification_action_mute)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_megaphone_notif)
            .setContentTitle(title)
            .setContentText(routeText)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, muteActionTitle, mutePendingIntent)
            .addAction(0, getString(R.string.notification_action_stop), stopPendingIntent)
            .build()
    }

    override fun onDestroy() {
        serviceActive = false
        audioEngine.stop()
        translatorEngine.release()
        router.stopMonitoring()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "megaphone_live_channel"
        private const val NOTIFICATION_ID = 4201

        const val ACTION_START = "com.example.action.MEGAPHONE_START"
        const val ACTION_STOP = "com.example.action.MEGAPHONE_STOP"
        const val ACTION_TOGGLE_MUTE = "com.example.action.MEGAPHONE_TOGGLE_MUTE"
        const val ACTION_SET_MUTE = "com.example.action.MEGAPHONE_SET_MUTE"
        const val ACTION_REFRESH_ROUTE = "com.example.action.MEGAPHONE_REFRESH_ROUTE"
        const val EXTRA_MUTED = "extra_muted"

        fun start(context: Context) {
            val intent = Intent(context, MegaphoneService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, MegaphoneService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun setMuted(context: Context, muted: Boolean) {
            val intent = Intent(context, MegaphoneService::class.java).apply {
                action = ACTION_SET_MUTE
                putExtra(EXTRA_MUTED, muted)
            }
            context.startService(intent)
        }

        fun refreshRoute(context: Context) {
            val intent = Intent(context, MegaphoneService::class.java).apply {
                action = ACTION_REFRESH_ROUTE
            }
            context.startService(intent)
        }
    }
}
