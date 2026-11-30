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

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.example.governor.GovernorEngine
import com.example.model.GameHudConfig
import com.example.model.GovernorMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * v4.7.0 Game HUD: a click-through crosshair window (small, centred) and a click-through full-screen colour
 * filter window (tint, warmth, dim). Both ignore touches, never take focus, and follow the same rules as the
 * stats overlay: only while the screen is on, only with the overlay permission, and optionally only in games.
 */
class GameHudController(
    context: Context,
    private val engine: GovernorEngine,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val screenInteractive = MutableStateFlow(true)
    private var job: Job? = null

    private var crosshairView: CrosshairView? = null
    private var crosshairParams: WindowManager.LayoutParams? = null
    private var filterView: FilterView? = null
    private var filterParams: WindowManager.LayoutParams? = null

    private val crosshairAlpha = GameHudMath.crosshairWindowAlpha(Build.VERSION.SDK_INT)
    private val filterAlpha = GameHudMath.filterWindowAlpha(Build.VERSION.SDK_INT)
    private val touchUnblock = TouchUnblocker(appContext)

    fun start() {
        if (job?.isActive == true) return
        touchUnblock.restoreStale()
        job = scope.launch(Dispatchers.Main.immediate) {
            combine(
                engine.config.map { it.gameHud }.distinctUntilChanged(),
                engine.telemetry.map { it.activeMode }.distinctUntilChanged(),
                screenInteractive
            ) { hud, mode, interactive -> Triple(hud, mode, interactive) }
                .collect { (hud, mode, interactive) -> apply(hud, mode, interactive) }
        }
    }

    fun setScreenInteractive(interactive: Boolean) {
        screenInteractive.value = interactive
    }

    fun stop() {
        job?.cancel()
        job = null
        removeCrosshair()
        removeFilter()
        touchUnblock.setWanted(false)
    }

    private fun apply(hud: GameHudConfig, mode: GovernorMode, interactive: Boolean) {
        val canDraw = Settings.canDrawOverlays(appContext)
        val inGame = mode == GovernorMode.GAME
        val showCross = hud.crosshairEnabled && canDraw && interactive && (!hud.crosshairGameOnly || inGame)
        val showFilter = hud.filterEnabled && hud.hasFilterEffect && canDraw && interactive && (!hud.filterGameOnly || inGame)
        touchUnblock.setWanted(hud.touchThrough && (showCross || showFilter))
        if (showFilter) showOrUpdateFilter(hud) else removeFilter()
        // Added after the filter so the crosshair stays on top of the tint.
        if (showCross) showOrUpdateCrosshair(hud) else removeCrosshair()
    }

    private fun baseFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun WindowManager.LayoutParams.allowCutout() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun showOrUpdateCrosshair(hud: GameHudConfig) {
        val density = appContext.resources.displayMetrics.density
        val view = crosshairView
        val params = crosshairParams
        if (view == null || params == null) {
            val v = CrosshairView(appContext, crosshairAlpha)
            v.setConfig(hud)
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                baseFlags(),
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
                x = (hud.crosshairOffsetXDp * density).roundToInt()
                y = (hud.crosshairOffsetYDp * density).roundToInt()
                alpha = crosshairAlpha
                allowCutout()
            }
            try {
                windowManager.addView(v, p)
                crosshairView = v
                crosshairParams = p
            } catch (_: Throwable) {
                crosshairView = null
                crosshairParams = null
            }
        } else {
            view.setConfig(hud)
            params.x = (hud.crosshairOffsetXDp * density).roundToInt()
            params.y = (hud.crosshairOffsetYDp * density).roundToInt()
            try {
                windowManager.updateViewLayout(view, params)
            } catch (_: Throwable) {
            }
        }
    }

    private fun showOrUpdateFilter(hud: GameHudConfig) {
        val view = filterView
        if (view == null) {
            val v = FilterView(appContext, filterAlpha)
            v.setConfig(hud)
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType(),
                baseFlags(),
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                alpha = filterAlpha
                allowCutout()
            }
            try {
                windowManager.addView(v, p)
                filterView = v
                filterParams = p
            } catch (_: Throwable) {
                filterView = null
                filterParams = null
            }
        } else {
            view.setConfig(hud)
        }
    }

    private fun removeCrosshair() {
        val v = crosshairView ?: return
        crosshairView = null
        crosshairParams = null
        try { windowManager.removeViewImmediate(v) } catch (_: Throwable) {}
    }

    private fun removeFilter() {
        val v = filterView ?: return
        filterView = null
        filterParams = null
        try { windowManager.removeViewImmediate(v) } catch (_: Throwable) {}
    }

    @SuppressLint("ViewConstructor")
    private class CrosshairView(context: Context, private val windowAlpha: Float) : View(context) {
        private var cfg = GameHudConfig()
        private val painter = CrosshairPainter()
        private val density = resources.displayMetrics.density

        fun setConfig(next: GameHudConfig) {
            cfg = next
            requestLayout()
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val side = ceil(painter.extentPx(cfg, density) * 2f).toInt()
            setMeasuredDimension(side, side)
        }

        override fun onDraw(canvas: Canvas) {
            val alpha = GameHudMath.layerAlpha(cfg.crosshairOpacityPct.toFloat(), windowAlpha)
            painter.draw(canvas, width / 2f, height / 2f, cfg, density, alpha)
        }
    }

    @SuppressLint("ViewConstructor")
    private class FilterView(context: Context, private val windowAlpha: Float) : View(context) {
        private var cfg = GameHudConfig()

        fun setConfig(next: GameHudConfig) {
            cfg = next
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val warmth = GameHudMath.layerAlpha(GameHudMath.warmthEffectivePct(cfg.filterWarmthPct), windowAlpha)
            if (warmth > 0) canvas.drawColor(Color.argb(warmth, 255, 154, 46))
            val tint = GameHudMath.layerAlpha(cfg.filterTintPct.toFloat(), windowAlpha)
            if (tint > 0) {
                val c = cfg.filterTintColor
                canvas.drawColor(Color.argb(tint, Color.red(c), Color.green(c), Color.blue(c)))
            }
            val dim = GameHudMath.layerAlpha(cfg.filterDimPct.toFloat(), windowAlpha)
            if (dim > 0) canvas.drawColor(Color.argb(dim, 0, 0, 0))
        }
    }
}
