package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.audio.PeerConnectionStatus
import com.example.audio.PeerDeviceItem
import com.example.ui.theme.LiveEmerald
import com.example.ui.theme.PeakAmber

@Composable
fun PeerDevicesCard(
    peers: List<PeerDeviceItem>,
    connectedCount: Int,
    framesSent: Long = 0L,
    bluetoothEnabled: Boolean,
    hasBluetoothPermissions: Boolean,
    isScanning: Boolean,
    playOnLocalOutput: Boolean,
    onTogglePlayLocalOutput: (Boolean) -> Unit,
    onScanPeers: () -> Unit,
    onConnectPeer: (String) -> Unit,
    onDisconnectPeer: (String) -> Unit,
    onRequestPermissions: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hasActivePeers = connectedCount > 0
    val accentColor = if (hasActivePeers) LiveEmerald else MaterialTheme.colorScheme.secondary

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (hasActivePeers) {
            LiveEmerald.copy(alpha = 0.08f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (hasActivePeers) {
                LiveEmerald.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.outline
            }
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header row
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
                        imageVector = Icons.Rounded.Devices,
                        contentDescription = stringResource(R.string.cd_app_device_icon),
                        tint = accentColor,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.peer_section_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (hasActivePeers) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = LiveEmerald.copy(alpha = 0.18f)
                            ) {
                                Text(
                                    text = "$connectedCount LIVE",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = LiveEmerald,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }

                    Text(
                        text = when {
                            hasActivePeers && framesSent > 0L -> stringResource(
                                R.string.peer_section_subtitle_connected_fmt,
                                connectedCount,
                                framesSent
                            )
                            hasActivePeers -> stringResource(
                                R.string.peer_section_subtitle_connected_idle_fmt,
                                connectedCount
                            )
                            else -> stringResource(R.string.peer_section_subtitle_none)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                FilledTonalButton(
                    onClick = {
                        if (hasBluetoothPermissions) onScanPeers() else onRequestPermissions()
                    },
                    enabled = !isScanning,
                    modifier = Modifier.testTag("scan_peer_devices_button")
                ) {
                    if (isScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.peer_scanning),
                            style = MaterialTheme.typography.labelSmall
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.BluetoothSearching,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.peer_scan_button),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            // Local output coexistence toggle when broadcasting to Android peers
            if (hasActivePeers) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.peer_local_output_label),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = playOnLocalOutput,
                            onCheckedChange = onTogglePlayLocalOutput,
                            modifier = Modifier.testTag("play_local_output_switch"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = MaterialTheme.colorScheme.primary
                            )
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            when {
                !hasBluetoothPermissions -> {
                    Text(
                        text = stringResource(R.string.bluetooth_permission_needed),
                        style = MaterialTheme.typography.bodySmall,
                        color = PeakAmber
                    )
                }
                !bluetoothEnabled -> {
                    Text(
                        text = stringResource(R.string.peer_bt_off),
                        style = MaterialTheme.typography.bodySmall,
                        color = PeakAmber
                    )
                }
                peers.isEmpty() -> {
                    Text(
                        text = stringResource(R.string.peer_empty_list),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                else -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        peers.forEach { peer ->
                            PeerDeviceRow(
                                peer = peer,
                                onConnect = { onConnectPeer(peer.address) },
                                onDisconnect = { onDisconnectPeer(peer.address) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PeerDeviceRow(
    peer: PeerDeviceItem,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit
) {
    val isConnected = peer.status == PeerConnectionStatus.CONNECTED
    val isConnecting = peer.status == PeerConnectionStatus.CONNECTING
    val isFailed = peer.status == PeerConnectionStatus.FAILED

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isConnected) {
            LiveEmerald.copy(alpha = 0.12f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (isConnected) {
                LiveEmerald.copy(alpha = 0.4f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (isConnected) Icons.Rounded.CheckCircle else Icons.Rounded.PhoneAndroid,
                contentDescription = null,
                tint = when {
                    isConnected -> LiveEmerald
                    isFailed -> PeakAmber
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(20.dp)
            )

            Spacer(modifier = Modifier.width(10.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = peer.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val badge = when {
                    isConnected -> stringResource(R.string.peer_connected)
                    isConnecting -> stringResource(R.string.peer_connecting)
                    peer.isBonded -> stringResource(R.string.peer_paired_label)
                    else -> stringResource(R.string.peer_nearby_label)
                }
                Text(
                    text = if (isFailed) "$badge · Tap to retry" else badge,
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        isConnected -> LiveEmerald
                        isFailed -> PeakAmber
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            if (isConnected) {
                IconButton(
                    onClick = onDisconnect,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("disconnect_peer_${peer.address}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.peer_disconnect),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                FilledTonalButton(
                    onClick = onConnect,
                    enabled = !isConnecting,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("connect_peer_${peer.address}")
                ) {
                    if (isConnecting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Link,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.peer_connect),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        }
    }
}
