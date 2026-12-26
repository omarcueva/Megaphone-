package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.audio.ReceiverState
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.BluetoothAzure
import com.example.ui.theme.LiveEmerald
import com.example.ui.theme.PeakAmber
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun ReceiverConsoleView(
    receiverState: ReceiverState,
    bluetoothEnabled: Boolean,
    hasBluetoothPermission: Boolean,
    onToggleListening: () -> Unit,
    onToggleMute: () -> Unit,
    onVolumeChange: (Float) -> Unit,
    onMakeDiscoverable: () -> Unit,
    onRequestBluetoothPermission: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isMuted = receiverState.isLocalMuted || receiverState.isHostMuted
    val smoothedVu by animateFloatAsState(
        targetValue = if (receiverState.isConnected && !isMuted) receiverState.vuLevel else 0f,
        animationSpec = spring(stiffness = 500f, dampingRatio = 0.75f),
        label = "rx_vu_smooth"
    )

    val infiniteTransition = rememberInfiniteTransition(label = "rx_pulse")
    val pulseFraction by infiniteTransition.animateFloat(
        initialValue = 0.95f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "rx_pulse_frac"
    )

    val coreColor by animateColorAsState(
        targetValue = when {
            receiverState.isConnected && isMuted -> AlertCrimson
            receiverState.isConnected -> LiveEmerald
            receiverState.isListening -> BluetoothAzure
            else -> MaterialTheme.colorScheme.surfaceVariant
        },
        label = "rx_core_color"
    )

    val ringActiveColor = when {
        receiverState.isConnected && isMuted -> AlertCrimson
        receiverState.isConnected -> LiveEmerald
        receiverState.isListening -> BluetoothAzure
        else -> MaterialTheme.colorScheme.outline
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Receiver status & discoverable card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = if (receiverState.isConnected) {
                LiveEmerald.copy(alpha = 0.10f)
            } else {
                MaterialTheme.colorScheme.surface
            },
            border = BorderStroke(
                width = 1.dp,
                color = if (receiverState.isConnected) {
                    LiveEmerald.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.outline
                }
            )
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(ringActiveColor.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (receiverState.isConnected) {
                                Icons.Rounded.BluetoothAudio
                            } else {
                                Icons.Rounded.Hearing
                            },
                            contentDescription = null,
                            tint = ringActiveColor,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.receiver_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = when {
                                receiverState.isConnected && receiverState.packetsReceived > 0L -> stringResource(
                                    R.string.receiver_subtitle_connected_fmt,
                                    receiverState.hostDeviceName ?: "Lingote Mic",
                                    receiverState.packetsReceived
                                )
                                receiverState.isConnected -> stringResource(
                                    R.string.receiver_subtitle_connected_idle_fmt,
                                    receiverState.hostDeviceName ?: "Lingote Mic"
                                )
                                receiverState.isListening -> stringResource(R.string.receiver_subtitle_listening)
                                else -> stringResource(R.string.receiver_subtitle_idle)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (!hasBluetoothPermission) {
                        FilledTonalButton(
                            onClick = onRequestBluetoothPermission,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("receiver_allow_bt_button")
                        ) {
                            Icon(Icons.Rounded.Bluetooth, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Allow Bluetooth", style = MaterialTheme.typography.labelLarge)
                        }
                    } else if (!bluetoothEnabled) {
                        FilledTonalButton(
                            onClick = onOpenBluetoothSettings,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("receiver_bt_settings_button")
                        ) {
                            Icon(Icons.Rounded.Bluetooth, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.receiver_open_bt_settings),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    } else {
                        FilledTonalButton(
                            onClick = onMakeDiscoverable,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("make_discoverable_button")
                        ) {
                            Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.receiver_make_discoverable),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            }
        }

        // Large Receiver Listen / Live Ring
        val inactiveBarColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
        Box(
            modifier = Modifier
                .widthIn(max = 264.dp)
                .fillMaxWidth(0.76f)
                .aspectRatio(1f),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val maxRadius = size.minDimension / 2f

                if (receiverState.isListening) {
                    val auraScale = if (receiverState.isConnected && !isMuted) pulseFraction else 1.01f
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(ringActiveColor.copy(alpha = 0.22f), Color.Transparent),
                            center = center,
                            radius = maxRadius * auraScale
                        ),
                        radius = maxRadius * auraScale,
                        center = center
                    )
                }

                val segmentCount = 36
                val innerR = maxRadius * 0.73f
                val baseOuterR = maxRadius * 0.85f
                val maxPeakExtension = maxRadius * 0.13f

                for (i in 0 until segmentCount) {
                    val angleDeg = -90.0 + (i.toDouble() / segmentCount) * 360.0
                    val angleRad = angleDeg * PI / 180.0
                    val threshold = if (i <= segmentCount / 2) {
                        i.toFloat() / (segmentCount / 2f)
                    } else {
                        (segmentCount - i).toFloat() / (segmentCount / 2f)
                    }

                    val lit = receiverState.isConnected && !isMuted && smoothedVu >= threshold * 0.92f
                    val barColor = when {
                        receiverState.isConnected && isMuted -> AlertCrimson.copy(alpha = 0.4f)
                        lit && threshold > 0.82f -> AlertCrimson
                        lit && threshold > 0.62f -> PeakAmber
                        lit -> LiveEmerald
                        receiverState.isListening && !receiverState.isConnected -> BluetoothAzure.copy(alpha = 0.45f)
                        else -> inactiveBarColor
                    }

                    val outerR = if (lit) {
                        baseOuterR + (smoothedVu * maxPeakExtension)
                    } else {
                        baseOuterR
                    }

                    drawLine(
                        color = barColor,
                        start = Offset(
                            x = center.x + (innerR * cos(angleRad)).toFloat(),
                            y = center.y + (innerR * sin(angleRad)).toFloat()
                        ),
                        end = Offset(
                            x = center.x + (outerR * cos(angleRad)).toFloat(),
                            y = center.y + (outerR * sin(angleRad)).toFloat()
                        ),
                        strokeWidth = if (lit) 5.dp.toPx() else 3.5.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            val powerCd = stringResource(R.string.cd_receiver_power)
            val interactionSource = remember { MutableInteractionSource() }

            Box(
                modifier = Modifier
                    .fillMaxSize(0.62f)
                    .shadow(
                        elevation = if (receiverState.isListening) 18.dp else 6.dp,
                        shape = CircleShape,
                        ambientColor = coreColor,
                        spotColor = coreColor
                    )
                    .clip(CircleShape)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(coreColor, coreColor.copy(alpha = 0.82f))
                        )
                    )
                    .border(
                        width = 2.dp,
                        color = if (receiverState.isListening) {
                            Color.White.copy(alpha = 0.25f)
                        } else {
                            MaterialTheme.colorScheme.outline
                        },
                        shape = CircleShape
                    )
                    .clickable(
                        interactionSource = interactionSource,
                        indication = ripple(bounded = true),
                        role = Role.Button,
                        onClick = onToggleListening
                    )
                    .testTag("receiver_listen_toggle_button")
                    .semantics { contentDescription = powerCd },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.padding(12.dp)
                ) {
                    Icon(
                        imageVector = when {
                            isMuted && receiverState.isConnected -> Icons.AutoMirrored.Rounded.VolumeOff
                            receiverState.isListening -> Icons.AutoMirrored.Rounded.VolumeUp
                            else -> Icons.Rounded.Hearing
                        },
                        contentDescription = null,
                        tint = if (receiverState.isListening) Color.White else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = when {
                            receiverState.isConnected && isMuted -> stringResource(R.string.speaker_is_muted)
                            receiverState.isConnected -> stringResource(R.string.receiving_live)
                            receiverState.isListening -> stringResource(R.string.waiting_for_mic)
                            else -> stringResource(R.string.tap_to_listen)
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (receiverState.isListening) Color.White else MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        // Receiver Volume & Mute Console
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                val muteContainerColor by animateColorAsState(
                    targetValue = if (receiverState.isLocalMuted) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    label = "rx_mute_bg"
                )
                val muteContentColor by animateColorAsState(
                    targetValue = if (receiverState.isLocalMuted) {
                        MaterialTheme.colorScheme.onError
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    label = "rx_mute_fg"
                )

                Button(
                    onClick = onToggleMute,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("receiver_mute_button"),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = muteContainerColor,
                        contentColor = muteContentColor
                    ),
                    border = if (!receiverState.isLocalMuted) {
                        BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    } else {
                        null
                    }
                ) {
                    Icon(
                        imageVector = if (receiverState.isLocalMuted) {
                            Icons.AutoMirrored.Rounded.VolumeOff
                        } else {
                            Icons.AutoMirrored.Rounded.VolumeUp
                        },
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (receiverState.isLocalMuted) {
                            stringResource(R.string.receiver_unmute_button)
                        } else {
                            stringResource(R.string.receiver_mute_button)
                        },
                        style = MaterialTheme.typography.titleSmall
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.receiver_volume_label),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "${(receiverState.volume * 100f).roundToInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                    Slider(
                        value = receiverState.volume,
                        onValueChange = onVolumeChange,
                        valueRange = 0f..1f,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("receiver_volume_slider"),
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.tertiary,
                            activeTrackColor = MaterialTheme.colorScheme.tertiary,
                            inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh
                        )
                    )
                }
            }
        }
    }
}
