package com.example

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.MegaphoneScreen
import com.example.ui.MegaphoneViewModel
import com.example.ui.theme.MegaphoneTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MegaphoneViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Configure Firebase App Check with launch intent before any UI, ViewModels, or Firebase calls
        configureAppCheck(this, intent)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()

            LaunchedEffect(uiState.isDarkMode) {
                val barStyle = if (uiState.isDarkMode) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(
                    statusBarStyle = barStyle,
                    navigationBarStyle = barStyle
                )
            }

            MegaphoneTheme(darkTheme = uiState.isDarkMode) {
                MegaphoneScreen(
                    uiState = uiState,
                    onSelectMode = viewModel::selectMode,
                    onToggleBroadcast = viewModel::toggleBroadcast,
                    onToggleMute = viewModel::toggleMute,
                    onVolumeChange = viewModel::setOutputVolume,
                    onGainDbChange = viewModel::setInputGainDb,
                    onInputLanguageChange = viewModel::setInputLanguage,
                    onOutputLanguageChange = viewModel::setOutputLanguage,
                    onSwapLanguages = viewModel::swapLanguages,
                    onToggleBluetoothRoute = viewModel::setBluetoothRouteEnabled,
                    onTogglePlayLocalOutput = viewModel::setPlayOnLocalOutput,
                    onToggleLowLatencySco = viewModel::setLowLatencyScoMode,
                    onToggleEchoFilter = viewModel::setEchoFilterEnabled,
                    onScanPeers = viewModel::startPeerScan,
                    onConnectPeer = viewModel::connectPeer,
                    onDisconnectPeer = viewModel::disconnectPeer,
                    onToggleReceiverListening = viewModel::toggleReceiverListening,
                    onToggleReceiverMute = viewModel::toggleReceiverMute,
                    onReceiverVolumeChange = viewModel::setReceiverVolume,
                    onToggleDarkMode = viewModel::toggleDarkMode,
                    onPermissionsUpdated = viewModel::refreshPermissionsAndDevices,
                    onDismissError = viewModel::dismissError
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshPermissionsAndDevices()
    }
}
