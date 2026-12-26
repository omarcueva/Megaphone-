package com.example.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.audio.AppMode
import com.example.ui.components.AudioSettingsSheet
import com.example.ui.components.BluetoothRouteBar
import com.example.ui.components.GainAndVolumeConsole
import com.example.ui.components.PeerDevicesCard
import com.example.ui.components.ReceiverConsoleView
import com.example.ui.components.VoiceLanguageCard
import com.example.ui.components.VuVisualizerRing
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.BluetoothAzure
import com.example.ui.theme.LiveEmerald
import com.example.ui.theme.SignalCoral

@Composable
fun MegaphoneScreen(
    uiState: MegaphoneUiState,
    onSelectMode: (AppMode) -> Unit,
    onToggleBroadcast: () -> Unit,
    onToggleMute: () -> Unit,
    onVolumeChange: (Float) -> Unit,
    onGainDbChange: (Float) -> Unit,
    onInputLanguageChange: (String) -> Unit,
    onOutputLanguageChange: (String) -> Unit,
    onSwapLanguages: () -> Unit,
    onToggleBluetoothRoute: (Boolean) -> Unit,
    onTogglePlayLocalOutput: (Boolean) -> Unit,
    onToggleLowLatencySco: (Boolean) -> Unit,
    onToggleEchoFilter: (Boolean) -> Unit,
    onScanPeers: () -> Unit,
    onConnectPeer: (String) -> Unit,
    onDisconnectPeer: (String) -> Unit,
    onToggleReceiverListening: () -> Unit,
    onToggleReceiverMute: () -> Unit,
    onReceiverVolumeChange: (Float) -> Unit,
    onToggleDarkMode: () -> Unit,
    onPermissionsUpdated: () -> Unit,
    onDismissError: () -> Unit
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var showAudioSettings by remember { mutableStateOf(false) }

    val requiredMicPermissions = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    val requiredBluetoothPermissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        onPermissionsUpdated()
    }

    val btPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        onPermissionsUpdated()
    }

    LaunchedEffect(uiState.engine.errorMessage) {
        val message = uiState.engine.errorMessage
        if (!message.isNullOrBlank()) {
            snackbarHostState.showSnackbar(message)
            onDismissError()
        }
    }

    val engine = uiState.engine
    val isReceiveMode = uiState.appMode == AppMode.RECEIVE
    val ambientGlowColor = when {
        isReceiveMode && engine.receiverState.isConnected -> LiveEmerald.copy(alpha = 0.14f)
        isReceiveMode && engine.receiverState.isListening -> BluetoothAzure.copy(alpha = 0.14f)
        engine.isBroadcasting && engine.isMuted -> AlertCrimson.copy(alpha = 0.14f)
        engine.isBroadcasting -> SignalCoral.copy(alpha = 0.16f)
        else -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.06f)
    }

    val openBtSettings = {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
        Unit
    }

    val makeDiscoverable = {
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 180)
        }
        runCatching { context.startActivity(intent) }
        Unit
    }

    val requestBtPermissions = {
        if (requiredBluetoothPermissions.isNotEmpty()) {
            btPermissionLauncher.launch(requiredBluetoothPermissions)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(ambientGlowColor, Color.Transparent),
                        radius = 1100f
                    )
                )
                .padding(innerPadding)
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                contentAlignment = Alignment.TopCenter
            ) {
                val isWideLayout = maxWidth >= 680.dp

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = if (isWideLayout) 960.dp else 540.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Studio Top Header
                    MegaphoneTopHeader(
                        appMode = uiState.appMode,
                        isBroadcasting = engine.isBroadcasting,
                        isMuted = engine.isMuted,
                        receiverState = engine.receiverState,
                        isDarkMode = uiState.isDarkMode,
                        onOpenSettings = { showAudioSettings = true },
                        onToggleDarkMode = onToggleDarkMode
                    )

                    // Mode Switcher: Mic (Broadcast) / Speaker (Receive)
                    ModeSwitcherBar(
                        selectedMode = uiState.appMode,
                        connectedPeerCount = engine.connectedPeerCount,
                        isReceiverConnected = engine.receiverState.isConnected,
                        onSelectMode = onSelectMode
                    )

                    if (isReceiveMode) {
                        val handleListenTap = {
                            if (!uiState.hasBluetoothPermission) {
                                requestBtPermissions()
                            } else {
                                onToggleReceiverListening()
                            }
                        }

                        ReceiverConsoleView(
                            receiverState = engine.receiverState,
                            bluetoothEnabled = engine.bluetoothEnabledOnPhone,
                            hasBluetoothPermission = uiState.hasBluetoothPermission,
                            onToggleListening = handleListenTap,
                            onToggleMute = onToggleReceiverMute,
                            onVolumeChange = onReceiverVolumeChange,
                            onMakeDiscoverable = makeDiscoverable,
                            onRequestBluetoothPermission = requestBtPermissions,
                            onOpenBluetoothSettings = openBtSettings,
                            modifier = Modifier.widthIn(max = 560.dp).align(Alignment.CenterHorizontally)
                        )
                    } else {
                        // Permission banner if Microphone permission is not yet granted
                        AnimatedVisibility(visible = !uiState.hasMicPermission) {
                            MicPermissionBanner(
                                onRequestPermissions = {
                                    permissionLauncher.launch(requiredMicPermissions)
                                }
                            )
                        }

                        val handlePowerTap = {
                            if (!uiState.hasMicPermission) {
                                permissionLauncher.launch(requiredMicPermissions)
                            } else {
                                onToggleBroadcast()
                            }
                        }

                        val hasAllBtPerms = uiState.hasBluetoothPermission && uiState.hasBluetoothScanPermission

                        if (isWideLayout) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(20.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    BluetoothRouteBar(
                                        routeState = engine.routeState,
                                        lowLatencyScoMode = engine.lowLatencyScoMode,
                                        hasBluetoothPermission = uiState.hasBluetoothPermission,
                                        isConnecting = engine.isConnectingRoute,
                                        onToggleBluetoothRoute = onToggleBluetoothRoute,
                                        onToggleLowLatencySco = onToggleLowLatencySco,
                                        onOpenBluetoothSettings = openBtSettings,
                                        onRequestBluetoothPermission = requestBtPermissions
                                    )
                                    VoiceLanguageCard(
                                        translationState = engine.translationState,
                                        isBroadcasting = engine.isBroadcasting,
                                        isMuted = engine.isMuted,
                                        onSelectInputLanguage = onInputLanguageChange,
                                        onSelectOutputLanguage = onOutputLanguageChange,
                                        onSwapLanguages = onSwapLanguages
                                    )
                                    PeerDevicesCard(
                                        peers = engine.peerDevices,
                                        connectedCount = engine.connectedPeerCount,
                                        framesSent = engine.peerAudioFramesSent,
                                        bluetoothEnabled = engine.bluetoothEnabledOnPhone,
                                        hasBluetoothPermissions = hasAllBtPerms,
                                        isScanning = engine.isScanningPeers,
                                        playOnLocalOutput = engine.playOnLocalOutput,
                                        onTogglePlayLocalOutput = onTogglePlayLocalOutput,
                                        onScanPeers = onScanPeers,
                                        onConnectPeer = onConnectPeer,
                                        onDisconnectPeer = onDisconnectPeer,
                                        onRequestPermissions = requestBtPermissions
                                    )
                                }

                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    VuVisualizerRing(
                                        isBroadcasting = engine.isBroadcasting,
                                        isMuted = engine.isMuted,
                                        vuLevel = engine.vuLevel,
                                        peakDbfs = engine.peakDbfs,
                                        isClipping = engine.isClipping,
                                        estimatedLatencyMs = engine.estimatedLatencyMs,
                                        sampleRateHz = engine.sampleRateHz,
                                        onToggleBroadcast = handlePowerTap
                                    )
                                    GainAndVolumeConsole(
                                        isMuted = engine.isMuted,
                                        outputVolume = engine.outputVolume,
                                        inputGainDb = engine.inputGainDb,
                                        onToggleMute = onToggleMute,
                                        onVolumeChange = onVolumeChange,
                                        onGainDbChange = onGainDbChange
                                    )
                                }
                            }
                        } else {
                            BluetoothRouteBar(
                                routeState = engine.routeState,
                                lowLatencyScoMode = engine.lowLatencyScoMode,
                                hasBluetoothPermission = uiState.hasBluetoothPermission,
                                isConnecting = engine.isConnectingRoute,
                                onToggleBluetoothRoute = onToggleBluetoothRoute,
                                onToggleLowLatencySco = onToggleLowLatencySco,
                                onOpenBluetoothSettings = openBtSettings,
                                onRequestBluetoothPermission = requestBtPermissions
                            )

                            VoiceLanguageCard(
                                translationState = engine.translationState,
                                isBroadcasting = engine.isBroadcasting,
                                isMuted = engine.isMuted,
                                onSelectInputLanguage = onInputLanguageChange,
                                onSelectOutputLanguage = onOutputLanguageChange,
                                onSwapLanguages = onSwapLanguages
                            )

                            PeerDevicesCard(
                                peers = engine.peerDevices,
                                connectedCount = engine.connectedPeerCount,
                                framesSent = engine.peerAudioFramesSent,
                                bluetoothEnabled = engine.bluetoothEnabledOnPhone,
                                hasBluetoothPermissions = hasAllBtPerms,
                                isScanning = engine.isScanningPeers,
                                playOnLocalOutput = engine.playOnLocalOutput,
                                onTogglePlayLocalOutput = onTogglePlayLocalOutput,
                                onScanPeers = onScanPeers,
                                onConnectPeer = onConnectPeer,
                                onDisconnectPeer = onDisconnectPeer,
                                onRequestPermissions = requestBtPermissions
                            )

                            Spacer(modifier = Modifier.height(2.dp))

                            VuVisualizerRing(
                                isBroadcasting = engine.isBroadcasting,
                                isMuted = engine.isMuted,
                                vuLevel = engine.vuLevel,
                                peakDbfs = engine.peakDbfs,
                                isClipping = engine.isClipping,
                                estimatedLatencyMs = engine.estimatedLatencyMs,
                                sampleRateHz = engine.sampleRateHz,
                                onToggleBroadcast = handlePowerTap
                            )

                            GainAndVolumeConsole(
                                isMuted = engine.isMuted,
                                outputVolume = engine.outputVolume,
                                inputGainDb = engine.inputGainDb,
                                onToggleMute = onToggleMute,
                                onVolumeChange = onVolumeChange,
                                onGainDbChange = onGainDbChange
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }

    if (showAudioSettings) {
        AudioSettingsSheet(
            engineState = engine,
            onToggleLowLatencySco = onToggleLowLatencySco,
            onToggleEchoFilter = onToggleEchoFilter,
            onDismiss = { showAudioSettings = false }
        )
    }
}

@Composable
private fun ModeSwitcherBar(
    selectedMode: AppMode,
    connectedPeerCount: Int,
    isReceiverConnected: Boolean,
    onSelectMode: (AppMode) -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            ModeSegment(
                label = if (connectedPeerCount > 0) {
                    "${stringResource(R.string.mode_tab_broadcast)} ($connectedPeerCount)"
                } else {
                    stringResource(R.string.mode_tab_broadcast)
                },
                icon = Icons.Rounded.Mic,
                selected = selectedMode == AppMode.BROADCAST,
                onClick = { onSelectMode(AppMode.BROADCAST) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("mode_tab_broadcast")
            )
            ModeSegment(
                label = stringResource(R.string.mode_tab_receive),
                icon = Icons.Rounded.Hearing,
                selected = selectedMode == AppMode.RECEIVE,
                highlightDot = isReceiverConnected,
                onClick = { onSelectMode(AppMode.RECEIVE) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("mode_tab_receive")
            )
        }
    }
}

@Composable
private fun ModeSegment(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    highlightDot: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        Color.Transparent
    }
    val contentColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Box(
        modifier = modifier
            .height(48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .clickable(role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                color = contentColor
            )
            if (highlightDot) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(LiveEmerald)
                )
            }
        }
    }
}

@Composable
private fun MegaphoneTopHeader(
    appMode: AppMode,
    isBroadcasting: Boolean,
    isMuted: Boolean,
    receiverState: com.example.audio.ReceiverState,
    isDarkMode: Boolean,
    onOpenSettings: () -> Unit,
    onToggleDarkMode: () -> Unit
) {
    val statusText = when {
        appMode == AppMode.RECEIVE && receiverState.isConnected -> stringResource(R.string.status_receiving)
        appMode == AppMode.RECEIVE && receiverState.isListening -> stringResource(R.string.status_waiting_host)
        isBroadcasting && isMuted -> stringResource(R.string.status_muted)
        isBroadcasting -> stringResource(R.string.status_live)
        else -> stringResource(R.string.status_standby)
    }

    val statusColor = when {
        appMode == AppMode.RECEIVE && receiverState.isConnected -> LiveEmerald
        appMode == AppMode.RECEIVE && receiverState.isListening -> BluetoothAzure
        isBroadcasting && isMuted -> AlertCrimson
        isBroadcasting -> LiveEmerald
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Campaign,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor
                    )
                }
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("audio_settings_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = stringResource(R.string.cd_audio_settings),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            IconButton(
                onClick = onToggleDarkMode,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("theme_toggle_button")
            ) {
                Icon(
                    imageVector = if (isDarkMode) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                    contentDescription = stringResource(R.string.cd_toggle_theme),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun MicPermissionBanner(
    onRequestPermissions: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Mic,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.permission_mic_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Text(
                text = stringResource(R.string.permission_mic_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Button(
                onClick = onRequestPermissions,
                modifier = Modifier.testTag("allow_mic_button")
            ) {
                Text(
                    text = stringResource(R.string.permission_grant_button),
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}
