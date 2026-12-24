package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothConnected
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.audio.AudioRouteState
import com.example.audio.OutputRouteType
import com.example.ui.theme.LiveEmerald
import com.example.ui.theme.PeakAmber

@Composable
fun BluetoothRouteBar(
    routeState: AudioRouteState,
    lowLatencyScoMode: Boolean,
    hasBluetoothPermission: Boolean,
    isConnecting: Boolean,
    onToggleBluetoothRoute: (Boolean) -> Unit,
    onToggleLowLatencySco: (Boolean) -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onRequestBluetoothPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isBtActive = routeState.bluetoothRouteEnabled && routeState.bluetoothConnected
    val accentColor by animateColorAsState(
        targetValue = when {
            isBtActive -> MaterialTheme.colorScheme.secondary
            routeState.bluetoothRouteEnabled -> MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        },
        label = "bt_accent"
    )

    val containerColor = if (isBtActive) {
        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surface
    }

    val routeBadgeText = when (routeState.activeRouteType) {
        OutputRouteType.BLUETOOTH_A2DP -> "BT A2DP (~180ms HW)"
        OutputRouteType.BLUETOOTH_SCO -> "BT SCO LOW-LAT"
        OutputRouteType.BLUETOOTH_BLE -> "BLE AUDIO LOW-LAT"
        OutputRouteType.WIRED_HEADSET -> "WIRED ZERO-LAG"
        OutputRouteType.PHONE_SPEAKER -> "SPEAKER"
        OutputRouteType.NONE -> "OFF"
    }

    val statusSubtitle = when {
        !hasBluetoothPermission -> stringResource(R.string.bluetooth_permission_needed)
        isConnecting -> stringResource(R.string.status_connecting)
        routeState.bluetoothConnected && routeState.bluetoothRouteEnabled -> {
            stringResource(
                R.string.bluetooth_connected_fmt,
                routeState.bluetoothDeviceName ?: "Bluetooth Speaker"
            )
        }
        routeState.bluetoothConnected && !routeState.bluetoothRouteEnabled -> {
            stringResource(
                R.string.bluetooth_ready_fmt,
                routeState.bluetoothDeviceName ?: "Bluetooth Speaker"
            )
        }
        routeState.activeRouteType == OutputRouteType.WIRED_HEADSET -> {
            stringResource(R.string.output_route_wired)
        }
        else -> stringResource(R.string.bluetooth_no_device)
    }

    val icon = when {
        !routeState.bluetoothRouteEnabled -> Icons.Rounded.BluetoothDisabled
        routeState.bluetoothConnected -> Icons.Rounded.BluetoothConnected
        routeState.activeRouteType == OutputRouteType.WIRED_HEADSET -> Icons.Rounded.Headphones
        routeState.bluetoothRouteEnabled -> Icons.Rounded.Bluetooth
        else -> Icons.Rounded.Speaker
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        border = BorderStroke(
            width = 1.dp,
            color = if (isBtActive) {
                MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.outline
            }
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = stringResource(R.string.cd_bluetooth_icon),
                        tint = accentColor,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = stringResource(R.string.bluetooth_route_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = accentColor.copy(alpha = 0.16f)
                        ) {
                            Text(
                                text = routeBadgeText,
                                style = MaterialTheme.typography.labelSmall,
                                color = accentColor,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }

                    Text(
                        text = statusSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                val toggleDesc = stringResource(R.string.bluetooth_connection_toggle_desc)
                Switch(
                    checked = routeState.bluetoothRouteEnabled,
                    onCheckedChange = onToggleBluetoothRoute,
                    modifier = Modifier
                        .testTag("bluetooth_connection_toggle")
                        .semantics { contentDescription = toggleDesc },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                        checkedTrackColor = MaterialTheme.colorScheme.secondary,
                        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                )
            }

            // Direct Bluetooth Latency Mode switcher & honest A2DP hardware-buffer guidance
            if (isBtActive) {
                if (routeState.supportsLowLatencyCommBt && routeState.activeRouteType != OutputRouteType.BLUETOOTH_BLE) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = !lowLatencyScoMode,
                            onClick = { onToggleLowLatencySco(false) },
                            label = {
                                Text(
                                    text = "Clean Audio (A2DP)",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("bt_mode_a2dp_chip"),
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                selectedLabelColor = Color.White
                            )
                        )
                        FilterChip(
                            selected = lowLatencyScoMode,
                            onClick = { onToggleLowLatencySco(true) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Speed,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = "Low-Lag Call (SCO)",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("bt_mode_sco_chip"),
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = LiveEmerald.copy(alpha = 0.22f),
                                selectedLabelColor = LiveEmerald
                            )
                        )
                    }
                } else if (routeState.activeRouteType == OutputRouteType.BLUETOOTH_A2DP) {
                    Text(
                        text = stringResource(R.string.a2dp_hardware_latency_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = PeakAmber
                    )
                }
            }

            if (!hasBluetoothPermission || !routeState.bluetoothConnected) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    if (!hasBluetoothPermission) {
                        FilledTonalButton(
                            onClick = onRequestBluetoothPermission,
                            modifier = Modifier.testTag("grant_bluetooth_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Bluetooth,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Allow Bluetooth",
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    } else {
                        FilledTonalButton(
                            onClick = onOpenBluetoothSettings,
                            modifier = Modifier.testTag("pair_speaker_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.bluetooth_open_settings),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            }
        }
    }
}
