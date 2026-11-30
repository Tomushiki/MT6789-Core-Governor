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

package com.example.service

import com.example.model.ColorMatrixConfig
import java.util.Locale

/** One ready-made colour look. Values use the same units as [ColorMatrixConfig]. */
data class ColorPreset(
    val id: String,
    val name: String,
    val contrast: Int = 100,
    val saturation: Int = 100,
    val brightness: Int = 0,
    val warmth: Int = 0,
    val red: Int = 100,
    val green: Int = 100,
    val blue: Int = 100
)

object ColorPresets {
    val all: List<ColorPreset> = listOf(
        ColorPreset("off", "Off"),
        ColorPreset("sharp", "Sharp", contrast = 125, saturation = 115),
        ColorPreset("crisp_hd", "Crisp HD", contrast = 135, saturation = 125, brightness = 2),
        ColorPreset("vivid", "Vivid", contrast = 110, saturation = 150),
        ColorPreset("hdr", "HDR pop", contrast = 130, saturation = 140, brightness = 3),
        ColorPreset("amoled", "AMOLED punch", contrast = 140, saturation = 130, brightness = -4),
        ColorPreset("competitive", "Competitive", contrast = 125, saturation = 110, brightness = 8),
        ColorPreset("dark_lift", "Dark scenes", contrast = 110, saturation = 105, brightness = 12),
        ColorPreset("night_ops", "Night ops", contrast = 120, saturation = 100, brightness = 10, red = 90, green = 115, blue = 90),
        ColorPreset("cinema", "Cinema", contrast = 115, saturation = 90, brightness = -3, warmth = 10),
        ColorPreset("warm", "Warm", saturation = 105, warmth = 35),
        ColorPreset("sunset", "Sunset", contrast = 105, saturation = 115, warmth = 60),
        ColorPreset("cool", "Cool", saturation = 105, warmth = -35),
        ColorPreset("ice", "Ice", contrast = 110, saturation = 110, warmth = -70),
        ColorPreset("soft", "Soft", contrast = 90, saturation = 95, brightness = 3),
        ColorPreset("pastel", "Pastel", contrast = 90, saturation = 120, brightness = 6),
        ColorPreset("mono", "Black & white", contrast = 110, saturation = 0),
        ColorPreset("mono_hc", "High-contrast B&W", contrast = 160, saturation = 0)
    )

    fun byId(id: String): ColorPreset? = all.firstOrNull { it.id == id }

    /** Applies [p] to [cur]: keeps the switch and the game-only choice, replaces every value. */
    fun apply(p: ColorPreset, cur: ColorMatrixConfig): ColorMatrixConfig = cur.copy(
        enabled = p.id != "off",
        presetId = p.id,
        contrastPct = p.contrast, saturationPct = p.saturation, brightnessPct = p.brightness,
        warmth = p.warmth, redPct = p.red, greenPct = p.green, bluePct = p.blue
    )
}

/** Builds the 4x4 colour matrix (16 floats, column-major, translation in 12..14) the display compositor takes. */
object ColorMatrixMath {
    private const val LR = 0.2126f
    private const val LG = 0.7152f
    private const val LB = 0.0722f

    /** Brightness 100 % = this much added to every channel (0..1 scale). */
    const val BRIGHTNESS_MAX_OFFSET = 0.3f

    fun isIdentity(c: ColorMatrixConfig): Boolean =
        c.contrastPct == 100 && c.saturationPct == 100 && c.brightnessPct == 0 && c.warmth == 0 &&
            c.redPct == 100 && c.greenPct == 100 && c.bluePct == 100

    fun matrix(c: ColorMatrixConfig): FloatArray {
        val s = c.saturationPct.coerceIn(0, 250) / 100f
        val ct = c.contrastPct.coerceIn(50, 200) / 100f
        val br = c.brightnessPct.coerceIn(-50, 50) / 100f * BRIGHTNESS_MAX_OFFSET
        val w = c.warmth.coerceIn(-100, 100) / 100f
        val gain = floatArrayOf(
            c.redPct.coerceIn(50, 150) / 100f * (1f + 0.12f * w),
            c.greenPct.coerceIn(50, 150) / 100f * (1f + 0.02f * w),
            c.bluePct.coerceIn(50, 150) / 100f * (1f - 0.22f * w)
        )
        val sat = arrayOf(
            floatArrayOf(LR * (1 - s) + s, LG * (1 - s), LB * (1 - s)),
            floatArrayOf(LR * (1 - s), LG * (1 - s) + s, LB * (1 - s)),
            floatArrayOf(LR * (1 - s), LG * (1 - s), LB * (1 - s) + s)
        )
        val m = FloatArray(16)
        for (row in 0..2) {
            for (col in 0..2) m[col * 4 + row] = gain[row] * ct * sat[row][col]
            // out = gain * (contrast * (sat * in - 0.5) + 0.5) + brightness
            m[12 + row] = gain[row] * 0.5f * (1f - ct) + br
        }
        m[15] = 1f
        return m
    }

    /**
     * v4.7.4: some firmwares read the numbers differently. 1 = column-major with the offsets in 12..14 (default),
     * 2 = row-major (transposed), 3 = column-major without offsets (contrast then only scales, brightness is lost).
     */
    fun layoutFor(m: FloatArray, method: Int): FloatArray = when (method) {
        2 -> FloatArray(16) { i -> m[(i % 4) * 4 + i / 4] }
        3 -> m.copyOf().also { it[12] = 0f; it[13] = 0f; it[14] = 0f }
        else -> m
    }

    /** Shell command that sets [c] on the display, or clears it when [c] has no effect. */
    fun command(c: ColorMatrixConfig): String =
        if (isIdentity(c)) resetCommand() else setCommand(layoutFor(matrix(c), c.method))

    fun setCommand(m: FloatArray): String =
        "service call SurfaceFlinger 1015 i32 1 " + m.joinToString(" ") { "f " + String.format(Locale.US, "%.4f", it) }

    fun resetCommand(): String = "service call SurfaceFlinger 1015 i32 0"
}
