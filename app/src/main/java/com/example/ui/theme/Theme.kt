package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val MasqueDarkColorScheme = darkColorScheme(
    primary = OpticTeal,
    onPrimary = OnOpticTeal,
    primaryContainer = OpticTealContainer,
    onPrimaryContainer = OnOpticTealContainer,
    secondary = SignalCyan,
    onSecondary = OnSignalCyan,
    secondaryContainer = SignalCyanContainer,
    onSecondaryContainer = OnSignalCyanContainer,
    tertiary = AmberPulse,
    onTertiary = OnAmberPulse,
    tertiaryContainer = AmberPulseContainer,
    onTertiaryContainer = OnAmberPulseContainer,
    error = CoralAlert,
    onError = OnCoralAlert,
    errorContainer = CoralAlertContainer,
    onErrorContainer = OnCoralAlertContainer,
    background = ObsidianBackground,
    onBackground = SlateInk,
    surface = ObsidianSurface,
    onSurface = SlateInk,
    surfaceVariant = ObsidianSurfaceVariant,
    onSurfaceVariant = SlateMuted,
    surfaceContainerLowest = ObsidianBackground,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurfaceVariant,
    surfaceContainerHigh = ObsidianSurfaceHigh,
    outline = ObsidianOutline,
    outlineVariant = ObsidianOutlineSubtle
)

private val MasqueLightColorScheme = lightColorScheme(
    primary = LightTealPrimary,
    onPrimary = LightSurface,
    primaryContainer = LightTealContainer,
    onPrimaryContainer = OnOpticTeal,
    secondary = SignalCyan,
    onSecondary = LightSurface,
    secondaryContainer = OnSignalCyanContainer,
    onSecondaryContainer = OnSignalCyan,
    tertiary = AmberPulse,
    onTertiary = LightSurface,
    tertiaryContainer = OnAmberPulseContainer,
    onTertiaryContainer = OnAmberPulse,
    error = CoralAlert,
    onError = LightSurface,
    errorContainer = OnCoralAlertContainer,
    onErrorContainer = OnCoralAlert,
    background = LightCanvas,
    onBackground = LightInk,
    surface = LightSurface,
    onSurface = LightInk,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightMuted,
    outline = LightOutline,
    outlineVariant = LightSurfaceVariant
)

val MasqueShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun MasqueVpnTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) MasqueDarkColorScheme else MasqueLightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = AppTypography,
        shapes = MasqueShapes,
        content = content
    )
}
