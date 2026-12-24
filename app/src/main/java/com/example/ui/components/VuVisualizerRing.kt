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
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.LiveEmerald
import com.example.ui.theme.PeakAmber
import com.example.ui.theme.SignalCoral
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun VuVisualizerRing(
    isBroadcasting: Boolean,
    isMuted: Boolean,
    vuLevel: Float,
    peakDbfs: Float,
    isClipping: Boolean,
    estimatedLatencyMs: Int,
    sampleRateHz: Int,
    onToggleBroadcast: () -> Unit,
    modifier: Modifier = Modifier
) {
    val smoothedVu by animateFloatAsState(
        targetValue = if (isBroadcasting && !isMuted) vuLevel else 0f,
        animationSpec = spring(stiffness = 500f, dampingRatio = 0.75f),
        label = "vu_smooth"
    )

    val infiniteTransition = rememberInfiniteTransition(label = "pulse_anim")
    val pulseFraction by infiniteTransition.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )

    val coreColor by animateColorAsState(
        targetValue = when {
            isBroadcasting && isMuted -> AlertCrimson
            isBroadcasting -> SignalCoral
            else -> MaterialTheme.colorScheme.surfaceVariant
        },
        label = "core_color"
    )

    val ringActiveColor by animateColorAsState(
        targetValue = when {
            isBroadcasting && isMuted -> AlertCrimson
            isBroadcasting && isClipping -> PeakAmber
            isBroadcasting -> LiveEmerald
            else -> MaterialTheme.colorScheme.outline
        },
        label = "ring_color"
    )

    val inactiveBarColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    val surfaceColor = MaterialTheme.colorScheme.surface

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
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

                // Outer subtle aura when broadcasting
                if (isBroadcasting) {
                    val auraScale = if (isMuted) 0.94f else pulseFraction
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                ringActiveColor.copy(alpha = 0.22f),
                                Color.Transparent
                            ),
                            center = center,
                            radius = maxRadius * auraScale
                        ),
                        radius = maxRadius * auraScale,
                        center = center
                    )
                }

                // 36 radial VU meter segments
                val segmentCount = 36
                val innerR = maxRadius * 0.73f
                val baseOuterR = maxRadius * 0.85f
                val maxPeakExtension = maxRadius * 0.13f

                for (i in 0 until segmentCount) {
                    val angleDeg = -90.0 + (i.toDouble() / segmentCount) * 360.0
                    val angleRad = angleDeg * PI / 180.0
                    val normalizedIdx = i.toFloat() / segmentCount

                    // Mirror symmetry from top for balanced stereo-console look
                    val threshold = if (i <= segmentCount / 2) {
                        i.toFloat() / (segmentCount / 2f)
                    } else {
                        (segmentCount - i).toFloat() / (segmentCount / 2f)
                    }

                    val lit = isBroadcasting && !isMuted && smoothedVu >= threshold * 0.92f
                    val barColor = when {
                        isBroadcasting && isMuted -> AlertCrimson.copy(alpha = 0.4f)
                        lit && threshold > 0.82f -> AlertCrimson
                        lit && threshold > 0.62f -> PeakAmber
                        lit -> ringActiveColor
                        else -> inactiveBarColor
                    }

                    val outerR = if (lit) {
                        baseOuterR + (smoothedVu * maxPeakExtension * (0.4f + 0.6f * (1f - normalizedIdx * 0.15f)))
                    } else {
                        baseOuterR
                    }

                    val start = Offset(
                        x = center.x + (innerR * cos(angleRad)).toFloat(),
                        y = center.y + (innerR * sin(angleRad)).toFloat()
                    )
                    val end = Offset(
                        x = center.x + (outerR * cos(angleRad)).toFloat(),
                        y = center.y + (outerR * sin(angleRad)).toFloat()
                    )

                    drawLine(
                        color = barColor,
                        start = start,
                        end = end,
                        strokeWidth = if (lit) 5.dp.toPx() else 3.5.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            val powerDescription = stringResource(R.string.cd_master_power)
            val interactionSource = remember { MutableInteractionSource() }

            Box(
                modifier = Modifier
                    .fillMaxSize(0.62f)
                    .shadow(
                        elevation = if (isBroadcasting) 18.dp else 6.dp,
                        shape = CircleShape,
                        ambientColor = coreColor,
                        spotColor = coreColor
                    )
                    .clip(CircleShape)
                    .background(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                coreColor,
                                coreColor.copy(alpha = 0.82f)
                            )
                        )
                    )
                    .border(
                        width = 2.dp,
                        color = if (isBroadcasting) {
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
                        onClick = onToggleBroadcast
                    )
                    .testTag("broadcast_toggle_button")
                    .semantics { contentDescription = powerDescription },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.padding(12.dp)
                ) {
                    Icon(
                        imageVector = if (isBroadcasting && isMuted) {
                            Icons.Rounded.MicOff
                        } else {
                            Icons.Rounded.Campaign
                        },
                        contentDescription = null,
                        tint = if (isBroadcasting) Color.White else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = when {
                            isBroadcasting && isMuted -> stringResource(R.string.mic_is_muted)
                            isBroadcasting -> stringResource(R.string.broadcasting_live)
                            else -> stringResource(R.string.tap_to_speak)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isBroadcasting) Color.White else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Live telemetry readout strip
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = surfaceColor,
            modifier = Modifier.border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant,
                shape = RoundedCornerShape(14.dp)
            )
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val levelText = when {
                    !isBroadcasting -> "-- dBFS"
                    isMuted -> "MUTED"
                    isClipping -> "PEAK!"
                    else -> "${peakDbfs.toInt()} dBFS"
                }
                val levelColor = when {
                    isBroadcasting && isMuted -> AlertCrimson
                    isBroadcasting && isClipping -> PeakAmber
                    isBroadcasting -> LiveEmerald
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }

                Text(
                    text = levelText,
                    style = MaterialTheme.typography.labelMedium,
                    color = levelColor
                )

                Text(
                    text = "•",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.outline
                )

                Text(
                    text = "~$estimatedLatencyMs ms",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Text(
                    text = "•",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.outline
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(
                                if (isBroadcasting) LiveEmerald else MaterialTheme.colorScheme.outline
                            )
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isBroadcasting) {
                            "${sampleRateHz / 1000} kHz BG"
                        } else {
                            stringResource(R.string.background_ready_badge)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
