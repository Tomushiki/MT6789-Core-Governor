/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */

package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

data class GovernorExtendedColors(
    val optimal: Color,
    val optimalContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val hot: Color,
    val hotContainer: Color,
    val throttle: Color,
    val throttleContainer: Color,
    val gpuAccent: Color,
    val chartGrid: Color,
    val tertiaryText: Color
) {
    /** Restrained thermal severity color for 38 C / 41 C / 43 C thresholds. */
    fun tempColor(tempC: Float, fallback: Color): Color = when {
        tempC >= 43f -> throttle
        tempC >= 41f -> hot
        tempC >= 38f -> warning
        else -> fallback
    }

    /** Soft thermal container tone matching 38 C / 41 C / 43 C thresholds. */
    fun tempContainer(tempC: Float, fallback: Color): Color = when {
        tempC >= 43f -> throttleContainer
        tempC >= 41f -> hotContainer
        tempC >= 38f -> warningContainer
        else -> fallback
    }
}

val LocalExtendedColors = staticCompositionLocalOf {
    GovernorExtendedColors(
        optimal = SlateOptimal,
        optimalContainer = SlateOptimalMuted,
        warning = ThermalWarm,
        warningContainer = ThermalWarmMuted,
        hot = ThermalHot,
        hotContainer = ThermalHotMuted,
        throttle = ThermalVeryHot,
        throttleContainer = ThermalVeryHotMuted,
        gpuAccent = SecondarySeriesDark,
        chartGrid = HairlineBorder,
        tertiaryText = TextTertiaryDark
    )
}

private val DarkColorScheme = darkColorScheme(
    primary = EmberAccent,
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = EmberMuted,
    onPrimaryContainer = TextPrimaryDark,
    secondary = SecondarySeriesDark,
    onSecondary = ObsCanvas,
    secondaryContainer = CarbonSurfaceHighest,
    onSecondaryContainer = TextPrimaryDark,
    tertiary = SlateOptimal,
    onTertiary = ObsCanvas,
    tertiaryContainer = SlateOptimalMuted,
    onTertiaryContainer = TextPrimaryDark,
    error = ThermalVeryHot,
    onError = Color(0xFFFFFFFF),
    errorContainer = ThermalVeryHotMuted,
    onErrorContainer = TextPrimaryDark,
    background = ObsCanvas,
    onBackground = TextPrimaryDark,
    surface = CarbonSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = CarbonSurfaceHigh,
    onSurfaceVariant = TextSecondaryDark,
    surfaceContainerLow = CarbonSurface,
    surfaceContainer = CarbonSurfaceHigh,
    surfaceContainerHigh = CarbonSurfaceHighest,
    outline = HairlineBorder,
    outlineVariant = HairlineBorder.copy(alpha = 0.65f)
)

private val LightColorScheme = lightColorScheme(
    primary = EmberDark,
    onPrimary = Color.White,
    primaryContainer = EmberContainerLight,
    onPrimaryContainer = TextPrimaryLight,
    secondary = SecondarySeriesLight,
    onSecondary = Color.White,
    secondaryContainer = LabSurfaceHighest,
    onSecondaryContainer = TextPrimaryLight,
    tertiary = SlateOptimalDark,
    onTertiary = Color.White,
    tertiaryContainer = SlateOptimalContainerLight,
    onTertiaryContainer = TextPrimaryLight,
    error = ThermalVeryHotDark,
    onError = Color.White,
    errorContainer = ThermalVeryHotContainerLight,
    onErrorContainer = TextPrimaryLight,
    background = LabCanvas,
    onBackground = TextPrimaryLight,
    surface = LabSurface,
    onSurface = TextPrimaryLight,
    surfaceVariant = LabSurfaceHigh,
    onSurfaceVariant = TextSecondaryLight,
    surfaceContainerLow = LabSurface,
    surfaceContainer = LabSurfaceHigh,
    surfaceContainerHigh = LabSurfaceHighest,
    outline = LabBorder,
    outlineVariant = LabBorder.copy(alpha = 0.7f)
)

/**
 * CoreGovernor: Phoenix Material 3 Expressive theme with HyperOS 4 calm graphite surfaces.
 * Uses no wallpaper dynamic color by default; Ember #E8602C is used only when the user has not
 * picked a custom accent in Appearance settings.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CoreGovernorTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val border = Appearance.borderColor
    val accent = Appearance.accent
    val mode = Appearance.themeMode
    val dark = when (mode) {
        ThemeMode.SYSTEM -> darkTheme
        ThemeMode.LIGHT -> false
        else -> true
    }
    val surfaceAlpha = 1f - Appearance.transparency
    var colorScheme = if (dark) DarkColorScheme else LightColorScheme

    if (mode == ThemeMode.AMOLED) {
        colorScheme = colorScheme.copy(
            background = Color.Black,
            surface = Color(0xFF0E1013),
            surfaceVariant = Color(0xFF171A1F),
            surfaceContainerLow = Color(0xFF0E1013),
            surfaceContainer = Color(0xFF171A1F),
            surfaceContainerHigh = Color(0xFF20242B),
            outline = Color(0xFF23272E),
            outlineVariant = Color(0xFF1D2127)
        )
    }

    if (accent != null) {
        val resolved = if (dark) accent else Color(
            red = accent.red * 0.62f,
            green = accent.green * 0.62f,
            blue = accent.blue * 0.62f
        )
        colorScheme = colorScheme.copy(
            primary = resolved,
            // Black or white, whichever contrasts more with this accent (crossover luminance 0.179).
            onPrimary = if (resolved.luminance() > 0.179f) Color.Black else Color.White,
            primaryContainer = lerp(colorScheme.surface, resolved, 0.24f)
        )
    }

    if (border != null) {
        colorScheme = colorScheme.copy(outline = border, outlineVariant = border)
    }

    if (surfaceAlpha < 1f) {
        colorScheme = colorScheme.copy(
            surface = colorScheme.surface.copy(alpha = surfaceAlpha),
            surfaceVariant = colorScheme.surfaceVariant.copy(alpha = surfaceAlpha),
            surfaceContainerLow = colorScheme.surfaceContainerLow.copy(alpha = surfaceAlpha),
            surfaceContainer = colorScheme.surfaceContainer.copy(alpha = surfaceAlpha),
            surfaceContainerHigh = colorScheme.surfaceContainerHigh.copy(alpha = surfaceAlpha)
        )
    }

    // Expressive rounded shape scale scaled gently from user's Appearance corner radius choice.
    val base = Appearance.cornerRadius.coerceAtLeast(0f)
    val outer = (base + 6f).coerceIn(0f, 32f).dp
    val inner = (base * 0.45f).coerceIn(0f, 16f).dp
    val shapes = Shapes(
        extraSmall = RoundedCornerShape(inner),
        small = RoundedCornerShape((base * 0.75f).coerceIn(0f, 20f).dp),
        medium = RoundedCornerShape(base.dp),
        large = RoundedCornerShape(outer),
        extraLarge = RoundedCornerShape((outer + 4.dp).coerceAtMost(36.dp))
    )

    val baseExtended = if (dark) {
        GovernorExtendedColors(
            optimal = SlateOptimal,
            optimalContainer = SlateOptimalMuted,
            warning = ThermalWarm,
            warningContainer = ThermalWarmMuted,
            hot = ThermalHot,
            hotContainer = ThermalHotMuted,
            throttle = ThermalVeryHot,
            throttleContainer = ThermalVeryHotMuted,
            gpuAccent = SecondarySeriesDark,
            chartGrid = if (mode == ThemeMode.AMOLED) Color(0xFF23272E) else HairlineBorder,
            tertiaryText = TextTertiaryDark
        )
    } else {
        GovernorExtendedColors(
            optimal = SlateOptimalDark,
            optimalContainer = SlateOptimalContainerLight,
            warning = ThermalWarmDark,
            warningContainer = ThermalWarmContainerLight,
            hot = ThermalHotDark,
            hotContainer = ThermalHotContainerLight,
            throttle = ThermalVeryHotDark,
            throttleContainer = ThermalVeryHotContainerLight,
            gpuAccent = SecondarySeriesLight,
            chartGrid = LabBorder,
            tertiaryText = TextTertiaryLight
        )
    }
    val extended = if (border != null) baseExtended.copy(chartGrid = border) else baseExtended

    CompositionLocalProvider(LocalExtendedColors provides extended) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = MotionScheme.expressive(),
            shapes = shapes,
            typography = Typography,
            content = content
        )
    }
}
