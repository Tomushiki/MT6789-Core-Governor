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

import androidx.compose.ui.graphics.Color

// CoreGovernor: Phoenix (v10.0.0) — Material 3 Expressive + HyperOS 4 neutral graphite palette
// Dark graphite surfaces (calm, adult, no neon or wallpaper dynamic color by default)
val ObsCanvas = Color(0xFF101114)
val CarbonSurface = Color(0xFF191B1F)
val CarbonSurfaceHigh = Color(0xFF22252A)
val CarbonSurfaceHighest = Color(0xFF2B2F36)
val HairlineBorder = Color(0xFF2E3239)
val HairlineBorderStrong = Color(0xFF3C424B)

// Single primary accent: Ember (used only if the user has not chosen a custom accent)
val EmberAccent = Color(0xFFE8602C)
val EmberMuted = Color(0xFF332018)

// Restrained semantic colors (only for temperature thresholds 38/41/43 C and errors)
val SlateOptimal = Color(0xFF70A882)
val SlateOptimalMuted = Color(0xFF1B2B20)
val ThermalWarm = Color(0xFFC49D52)       // >= 38 C
val ThermalWarmMuted = Color(0xFF2E2514)
val ThermalHot = Color(0xFFD17A3A)        // >= 41 C
val ThermalHotMuted = Color(0xFF332013)
val ThermalVeryHot = Color(0xFFC95555)    // >= 43 C & errors
val ThermalVeryHotMuted = Color(0xFF311919)

// Secondary neutral ink for GPU / secondary series
val SecondarySeriesDark = Color(0xFFA6ADB8)
val SecondarySeriesLight = Color(0xFF565E69)

// Typography inks (Dark)
val TextPrimaryDark = Color(0xFFECEEF2)
val TextSecondaryDark = Color(0xFF939AA5)
val TextTertiaryDark = Color(0xFF666E79)

// Backward-compatible semantic aliases
val CyanAccent = EmberAccent
val CyanMuted = EmberMuted
val AmberAccent = ThermalWarm
val AmberMuted = ThermalWarmMuted
val EmeraldAccent = SlateOptimal
val EmeraldMuted = SlateOptimalMuted
val CoralThrottle = ThermalVeryHot
val CoralMuted = ThermalVeryHotMuted

// Light theme surfaces (calm neutral ceramic white)
val LabCanvas = Color(0xFFF3F4F6)
val LabSurface = Color(0xFFFFFFFF)
val LabSurfaceHigh = Color(0xFFECEEF2)
val LabSurfaceHighest = Color(0xFFE2E6EC)
val LabBorder = Color(0xFFD8DCE3)

val EmberDark = Color(0xFFC54B1D)
val EmberContainerLight = Color(0xFFFDEAE2)
val ThermalWarmDark = Color(0xFF8C691F)
val ThermalWarmContainerLight = Color(0xFFF8F0DD)
val ThermalHotDark = Color(0xFFA3521B)
val ThermalHotContainerLight = Color(0xFFF9E8DC)
val SlateOptimalDark = Color(0xFF2D6B42)
val SlateOptimalContainerLight = Color(0xFFE2F1E7)
val ThermalVeryHotDark = Color(0xFF9A2F2F)
val ThermalVeryHotContainerLight = Color(0xFFF9E2E2)

val CyanDark = EmberDark
val CyanContainerLight = EmberContainerLight
val AmberDark = ThermalWarmDark
val AmberContainerLight = ThermalWarmContainerLight
val EmeraldDark = SlateOptimalDark
val CoralDark = ThermalVeryHotDark

val TextPrimaryLight = Color(0xFF14161A)
val TextSecondaryLight = Color(0xFF5B636E)
val TextTertiaryLight = Color(0xFF848C98)
