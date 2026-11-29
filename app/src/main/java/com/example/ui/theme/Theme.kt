package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val StudioDarkColorScheme = darkColorScheme(
    primary = SignalCoral,
    onPrimary = OnSignalCoral,
    primaryContainer = SignalCoralContainer,
    onPrimaryContainer = SignalCoralGlow,
    secondary = BluetoothAzure,
    onSecondary = OnSignalCoral,
    secondaryContainer = BluetoothAzureContainer,
    onSecondaryContainer = StudioTextPrimary,
    tertiary = LiveEmerald,
    onTertiary = StudioObsidian,
    tertiaryContainer = LiveEmeraldContainer,
    onTertiaryContainer = LiveEmerald,
    error = AlertCrimson,
    onError = OnSignalCoral,
    errorContainer = AlertCrimsonContainer,
    onErrorContainer = AlertCrimson,
    background = StudioObsidian,
    onBackground = StudioTextPrimary,
    surface = StudioSurface,
    onSurface = StudioTextPrimary,
    surfaceVariant = StudioSurfaceElevated,
    onSurfaceVariant = StudioTextSecondary,
    surfaceContainerHigh = StudioSurfaceHighlight,
    outline = StudioBorder,
    outlineVariant = StudioBorder.copy(alpha = 0.5f)
)

private val DaylightColorScheme = lightColorScheme(
    primary = SignalCoral,
    onPrimary = OnSignalCoral,
    primaryContainer = DaylightCoralContainer,
    onPrimaryContainer = SignalCoral,
    secondary = BluetoothAzure,
    onSecondary = OnSignalCoral,
    secondaryContainer = DaylightBlueContainer,
    onSecondaryContainer = BluetoothAzure,
    tertiary = LiveEmerald,
    onTertiary = DaylightTextPrimary,
    error = AlertCrimson,
    onError = OnSignalCoral,
    errorContainer = DaylightCrimsonContainer,
    onErrorContainer = AlertCrimson,
    background = DaylightBg,
    onBackground = DaylightTextPrimary,
    surface = DaylightSurface,
    onSurface = DaylightTextPrimary,
    surfaceVariant = DaylightSurfaceVariant,
    onSurfaceVariant = DaylightTextSecondary,
    outline = DaylightTextSecondary.copy(alpha = 0.25f),
    outlineVariant = DaylightTextSecondary.copy(alpha = 0.14f)
)

val MegaphoneShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(36.dp)
)

@Composable
fun MegaphoneTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) StudioDarkColorScheme else DaylightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = MegaphoneTypography,
        shapes = MegaphoneShapes,
        content = content
    )
}
