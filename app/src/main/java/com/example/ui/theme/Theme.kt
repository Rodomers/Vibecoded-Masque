package com.example.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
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
    onPrimaryContainer = LightOnTealContainer,
    secondary = LightCyanSecondary,
    onSecondary = LightSurface,
    secondaryContainer = LightCyanContainer,
    onSecondaryContainer = LightOnCyanContainer,
    tertiary = LightAmberTertiary,
    onTertiary = LightSurface,
    tertiaryContainer = LightAmberContainer,
    onTertiaryContainer = LightOnAmberContainer,
    error = LightCoralError,
    onError = LightSurface,
    errorContainer = LightCoralContainer,
    onErrorContainer = LightOnCoralContainer,
    background = LightCanvas,
    onBackground = LightInk,
    surface = LightSurface,
    onSurface = LightInk,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightMuted,
    surfaceContainerLowest = LightSurfaceLow,
    surfaceContainerLow = LightSurface,
    surfaceContainer = LightSurfaceVariant,
    surfaceContainerHigh = LightSurfaceHigh,
    outline = LightOutline,
    outlineVariant = LightOutlineSubtle
)

val MasqueShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
private fun animateSchemeColor(target: Color, label: String): Color =
    animateColorAsState(targetValue = target, animationSpec = tween(durationMillis = 280), label = label).value

@Composable
private fun ColorScheme.animated(): ColorScheme = copy(
    primary = animateSchemeColor(primary, "primary"),
    onPrimary = animateSchemeColor(onPrimary, "onPrimary"),
    primaryContainer = animateSchemeColor(primaryContainer, "primaryContainer"),
    onPrimaryContainer = animateSchemeColor(onPrimaryContainer, "onPrimaryContainer"),
    secondary = animateSchemeColor(secondary, "secondary"),
    onSecondary = animateSchemeColor(onSecondary, "onSecondary"),
    secondaryContainer = animateSchemeColor(secondaryContainer, "secondaryContainer"),
    onSecondaryContainer = animateSchemeColor(onSecondaryContainer, "onSecondaryContainer"),
    tertiary = animateSchemeColor(tertiary, "tertiary"),
    onTertiary = animateSchemeColor(onTertiary, "onTertiary"),
    tertiaryContainer = animateSchemeColor(tertiaryContainer, "tertiaryContainer"),
    onTertiaryContainer = animateSchemeColor(onTertiaryContainer, "onTertiaryContainer"),
    error = animateSchemeColor(error, "error"),
    onError = animateSchemeColor(onError, "onError"),
    errorContainer = animateSchemeColor(errorContainer, "errorContainer"),
    onErrorContainer = animateSchemeColor(onErrorContainer, "onErrorContainer"),
    background = animateSchemeColor(background, "background"),
    onBackground = animateSchemeColor(onBackground, "onBackground"),
    surface = animateSchemeColor(surface, "surface"),
    onSurface = animateSchemeColor(onSurface, "onSurface"),
    surfaceVariant = animateSchemeColor(surfaceVariant, "surfaceVariant"),
    onSurfaceVariant = animateSchemeColor(onSurfaceVariant, "onSurfaceVariant"),
    surfaceContainerLowest = animateSchemeColor(surfaceContainerLowest, "surfaceContainerLowest"),
    surfaceContainerLow = animateSchemeColor(surfaceContainerLow, "surfaceContainerLow"),
    surfaceContainer = animateSchemeColor(surfaceContainer, "surfaceContainer"),
    surfaceContainerHigh = animateSchemeColor(surfaceContainerHigh, "surfaceContainerHigh"),
    outline = animateSchemeColor(outline, "outline"),
    outlineVariant = animateSchemeColor(outlineVariant, "outlineVariant")
)

@Composable
fun MasqueVpnTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val targetScheme = if (darkTheme) MasqueDarkColorScheme else MasqueLightColorScheme
    val animatedScheme = targetScheme.animated()

    MaterialTheme(
        colorScheme = animatedScheme,
        typography = AppTypography,
        shapes = MasqueShapes,
        content = content
    )
}
