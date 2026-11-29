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
                    onToggleBroadcast = viewModel::toggleBroadcast,
                    onToggleMute = viewModel::toggleMute,
                    onVolumeChange = viewModel::setOutputVolume,
                    onGainDbChange = viewModel::setInputGainDb,
                    onToggleBluetoothRoute = viewModel::setBluetoothRouteEnabled,
                    onToggleLowLatencySco = viewModel::setLowLatencyScoMode,
                    onToggleEchoFilter = viewModel::setEchoFilterEnabled,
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
