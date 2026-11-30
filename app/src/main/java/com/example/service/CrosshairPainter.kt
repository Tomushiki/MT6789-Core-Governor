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

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import com.example.model.CrosshairStyle
import com.example.model.GameHudConfig
import kotlin.math.max
import kotlin.math.sqrt

/** Pure maths for the Game HUD, kept free of Android types so it can be unit tested. */
object GameHudMath {
    /**
     * Android 12+ blocks touches that pass through an overlay window above 80 % opacity, so both HUD
     * windows use 0.8 and the colours are drawn brighter to make up for it.
     */
    fun windowAlpha(sdk: Int): Float = if (sdk >= 31) 0.8f else 1f

    /**
     * v4.7.1: Android 12+ adds up the opacity of all of an app's overlay windows over a touched point and
     * blocks the touch above 0.8. The filter covers the whole screen, so it and the crosshair together must
     * stay under that: 1 - (1 - 0.4) * (1 - 0.5) = 0.7.
     */
    fun filterWindowAlpha(sdk: Int): Float = if (sdk >= 31) 0.4f else 1f

    fun crosshairWindowAlpha(sdk: Int): Float = if (sdk >= 31) 0.5f else 1f

    /** Combined opacity of overlapping windows the way Android adds them up. */
    fun combinedOpacity(vararg alphas: Float): Float = 1f - alphas.fold(1f) { acc, a -> acc * (1f - a) }

    /** Colour alpha (0..255) that gives [effectivePct] percent on screen through a window at [windowAlpha]. */
    fun layerAlpha(effectivePct: Float, windowAlpha: Float): Int =
        ((effectivePct / 100f) / windowAlpha).coerceIn(0f, 1f).times(255f).toInt()

    /** Amber layer strength at 100 % warmth (percent of screen colour replaced). */
    const val WARMTH_MAX_EFFECTIVE_PCT = 35f

    fun warmthEffectivePct(warmthPct: Int): Float = warmthPct.coerceIn(0, 100) / 100f * WARMTH_MAX_EFFECTIVE_PCT
}

/** Draws the crosshair shapes with plain strokes so one code path serves the overlay and the settings preview. */
class CrosshairPainter {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    /** Half the width of the square window the crosshair needs, in px. */
    fun extentPx(cfg: GameHudConfig, density: Float): Float =
        (cfg.crosshairGapDp + cfg.crosshairSizeDp + cfg.crosshairThicknessDp * 2 + 4) * density

    /** [alpha] is the fill alpha 0..255; the outline uses about three quarters of it. */
    fun draw(canvas: Canvas, cx: Float, cy: Float, cfg: GameHudConfig, density: Float, alpha: Int) {
        val th = cfg.crosshairThicknessDp * density
        if (cfg.crosshairOutline) {
            val ol = max(1f * density, th * 0.45f)
            paint.color = Color.argb((alpha * 0.75f).toInt().coerceIn(0, 255), 0, 0, 0)
            shape(canvas, cx, cy, cfg, density, th + ol * 2f, ol)
        }
        paint.color = (cfg.crosshairColor and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)
        shape(canvas, cx, cy, cfg, density, th, 0f)
    }

    private fun line(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, grow: Float) {
        val dx = x2 - x1
        val dy = y2 - y1
        val len = sqrt(dx * dx + dy * dy).coerceAtLeast(0.0001f)
        val ux = dx / len
        val uy = dy / len
        canvas.drawLine(x1 - ux * grow, y1 - uy * grow, x2 + ux * grow, y2 + uy * grow, paint)
    }

    /** [strokeW] is the line width of this pass, [grow] how far the pass extends past each line end. */
    private fun shape(canvas: Canvas, cx: Float, cy: Float, cfg: GameHudConfig, d: Float, strokeW: Float, grow: Float) {
        val size = cfg.crosshairSizeDp * d
        val gap = cfg.crosshairGapDp * d
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = strokeW
        paint.strokeCap = Paint.Cap.BUTT
        paint.strokeJoin = Paint.Join.MITER
        when (cfg.crosshairStyle) {
            CrosshairStyle.DOT -> {
                paint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy, max(size * 0.18f, cfg.crosshairThicknessDp * d * 1.2f) + grow, paint)
            }
            CrosshairStyle.PLUS -> {
                line(canvas, cx - size, cy, cx + size, cy, grow)
                line(canvas, cx, cy - size, cx, cy + size, grow)
            }
            CrosshairStyle.GAP_CROSS -> {
                line(canvas, cx - gap - size, cy, cx - gap, cy, grow)
                line(canvas, cx + gap, cy, cx + gap + size, cy, grow)
                line(canvas, cx, cy - gap - size, cx, cy - gap, grow)
                line(canvas, cx, cy + gap, cx, cy + gap + size, grow)
            }
            CrosshairStyle.CIRCLE -> canvas.drawCircle(cx, cy, size, paint)
            CrosshairStyle.CIRCLE_DOT -> {
                canvas.drawCircle(cx, cy, size, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy, max(size * 0.12f, cfg.crosshairThicknessDp * d) + grow, paint)
            }
            CrosshairStyle.T_SHAPE -> {
                line(canvas, cx - gap - size, cy, cx - gap, cy, grow)
                line(canvas, cx + gap, cy, cx + gap + size, cy, grow)
                line(canvas, cx, cy + gap, cx, cy + gap + size, grow)
            }
            CrosshairStyle.CHEVRON -> {
                path.reset()
                path.moveTo(cx - size, cy + size * 0.6f)
                path.lineTo(cx, cy - size * 0.4f)
                path.lineTo(cx + size, cy + size * 0.6f)
                canvas.drawPath(path, paint)
            }
            CrosshairStyle.X_MARK -> {
                val a = gap * 0.7071f
                val b = (gap + size) * 0.7071f
                line(canvas, cx - b, cy - b, cx - a, cy - a, grow)
                line(canvas, cx + a, cy - a, cx + b, cy - b, grow)
                line(canvas, cx - b, cy + b, cx - a, cy + a, grow)
                line(canvas, cx + a, cy + a, cx + b, cy + b, grow)
            }
        }
    }
}
