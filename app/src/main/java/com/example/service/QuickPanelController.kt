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
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.example.R
import com.example.governor.GovernorEngine
import com.example.model.GameHudConfig
import com.example.model.GovernorConfig
import com.example.model.GovernorMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** v4.7.3: where the handle snaps to, kept free of Android types so it can be unit tested. */
object HandleSnap {
    /** Left edge if the handle's centre is on the left half, right edge otherwise. */
    fun snapX(x: Int, w: Int, screenW: Int): Int = if (x + w / 2 > screenW / 2) screenW - w else 0

    fun isRight(x: Int, w: Int, screenW: Int): Boolean = snapX(x, w, screenW) != 0

    fun yPermille(y: Int, h: Int, screenH: Int): Int {
        val room = (screenH - h).coerceAtLeast(1)
        return (y * 1000f / room).roundToInt().coerceIn(0, 1000)
    }

    fun yFromPermille(permille: Int, h: Int, screenH: Int): Int =
        ((screenH - h).coerceAtLeast(0) * permille.coerceIn(0, 1000) / 1000f).roundToInt()
}

/**
 * v4.7.1 in-game quick panel in the style of a gaming-phone game HUD: a thin handle on the screen edge
 * (only while a game is in front), tap or swipe it and a side sheet slides out with quick switches
 * (crosshair, colour filter, stats overlay), filter looks, sliders and the presets. Tap outside to close.
 * The handle window is tiny; the sheet window only exists while it is open.
 */
class QuickPanelController(
    context: Context,
    private val engine: GovernorEngine,
    private val scope: CoroutineScope
) {
    private val ctx = context.applicationContext
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = ctx.resources.displayMetrics.density
    private val screenInteractive = MutableStateFlow(true)
    private var job: Job? = null
    private var liveJob: Job? = null
    private var keepJob: Job? = null
    private var configJob: Job? = null

    private var handle: View? = null
    private var sheet: FrameLayout? = null
    private var statsText: TextView? = null
    private var keepButton: TextView? = null
    private val refreshers = mutableListOf<(GovernorConfig) -> Unit>()
    private var dragging = false

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.Main.immediate) {
            combine(
                engine.config.map { Triple(it.gameHud.quickPanelEnabled, it.gameHud.quickPanelRight, it.gameHud.quickPanelYPermille) }.distinctUntilChanged(),
                engine.telemetry.map { it.activeMode == GovernorMode.GAME }.distinctUntilChanged(),
                screenInteractive
            ) { cfg, inGame, on -> Triple(cfg, inGame, on) }
                .collect { (cfg, inGame, on) ->
                    val show = cfg.first && inGame && on && Settings.canDrawOverlays(ctx)
                    if (show) showHandle(cfg.second, cfg.third) else { closeSheet(); removeHandle() }
                }
        }
        configJob?.cancel()
        configJob = scope.launch(Dispatchers.Main.immediate) {
            engine.config.collect { cfg -> if (sheet != null) refreshers.toList().forEach { it(cfg) } }
        }
    }

    fun setScreenInteractive(on: Boolean) { screenInteractive.value = on }

    fun stop() {
        job?.cancel(); job = null
        configJob?.cancel(); configJob = null
        closeSheet(); removeHandle()
    }

    private fun dp(v: Int) = (v * density).roundToInt()
    private fun type() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat()
    }

    private var shownRight = false
    private var shownY = -1

    private fun screenSize(): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }

    /** v4.7.3: the handle can be dragged anywhere and snaps to the nearest left or right edge when let go. */
    @SuppressLint("ClickableViewAccessibility")
    private fun showHandle(right: Boolean, yPermille: Int) {
        if (handle != null && shownRight == right && shownY == yPermille) return
        removeHandle()
        val w = dp(12)
        val h = dp(88)
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        val (sw, sh) = screenSize()
        val p = WindowManager.LayoutParams(
            w, h, type(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (right) sw - w else 0
            y = HandleSnap.yFromPermille(yPermille, h, sh)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        val idle = rounded(0x99E53935.toInt(), 5)
        val active = rounded(0xFFFF5252.toInt(), 5)
        val v = View(ctx).apply {
            background = idle
            setOnTouchListener { view, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y; moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        if (!moved && (abs(dx) > slop || abs(dy) > slop)) { moved = true; view.background = active }
                        if (moved) {
                            p.x = (startX + dx).roundToInt().coerceIn(0, sw - w)
                            p.y = (startY + dy).roundToInt().coerceIn(0, sh - h)
                            try { wm.updateViewLayout(view, p) } catch (_: Throwable) {}
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        view.background = idle
                        if (!moved) {
                            openSheet(shownRight)
                        } else {
                            val nowRight = HandleSnap.isRight(p.x, w, sw)
                            p.x = HandleSnap.snapX(p.x, w, sw)
                            try { wm.updateViewLayout(view, p) } catch (_: Throwable) {}
                            val y = HandleSnap.yPermille(p.y, h, sh)
                            shownRight = nowRight
                            shownY = y
                            hud { it.copy(quickPanelRight = nowRight, quickPanelYPermille = y) }
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> view.background = idle
                }
                true
            }
        }
        try {
            wm.addView(v, p)
            handle = v; shownRight = right; shownY = yPermille
        } catch (_: Throwable) { handle = null }
    }

    private fun removeHandle() {
        val v = handle ?: return
        handle = null
        shownY = -1
        try { wm.removeViewImmediate(v) } catch (_: Throwable) {}
    }

    private fun closeSheet() {
        liveJob?.cancel(); liveJob = null
        keepJob?.cancel(); keepJob = null
        val v = sheet ?: return
        sheet = null; statsText = null; keepButton = null; refreshers.clear(); dragging = false
        try { wm.removeViewImmediate(v) } catch (_: Throwable) {}
    }

    /** v5.0.0: colour actions only work after the colour warning was accepted on the HUD page. */
    private fun colorHud(transform: (GameHudConfig) -> GameHudConfig) {
        if (!engine.config.value.gameHud.color.warned) {
            android.widget.Toast.makeText(ctx, R.string.hud_color_warn_first, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        hud(transform)
    }

    private fun hud(transform: (GameHudConfig) -> GameHudConfig) =
        engine.updateConfig(markMidSession = false) { it.copy(gameHud = transform(it.gameHud)) }

    private fun openSheet(right: Boolean) {
        if (sheet != null) return
        val root = FrameLayout(ctx).apply { setBackgroundColor(0x66000000) }
        root.setOnClickListener { closeSheet() }

        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xF2141A21.toInt(), 18)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            isClickable = true
        }
        val scroll = android.widget.ScrollView(ctx).apply { addView(panel); isVerticalScrollBarEnabled = false }
        root.addView(scroll, FrameLayout.LayoutParams(dp(310), ViewGroup.LayoutParams.MATCH_PARENT).apply {
            gravity = if (right) Gravity.END else Gravity.START
            setMargins(dp(8), dp(8), dp(8), dp(8))
        })

        panel.addView(label(ctx.getString(R.string.hud_panel_title), 16f, true))
        keepButton = chip(ctx.getString(R.string.hud_color_keep)) { ColorMatrixStatus.confirm() }.also {
            it.visibility = if (ColorMatrixStatus.pending.value) View.VISIBLE else View.GONE
            panel.addView(it)
        }
        statsText = label("", 12f, false).also { it.setTextColor(0xFF9AA7B5.toInt()); panel.addView(it) }
        space(panel, 10)

        val tiles = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        tiles.addView(tile(R.string.hud_panel_crosshair, { it.gameHud.crosshairEnabled }) { on -> hud { it.copy(crosshairEnabled = on) } }, tileLp())
        tiles.addView(tile(R.string.hud_panel_filter, { it.gameHud.filterEnabled }) { on -> hud { it.copy(filterEnabled = on) } }, tileLp())
        tiles.addView(tile(R.string.hud_panel_colour, { it.gameHud.color.enabled }) { on -> colorHud { it.copy(color = it.color.copy(enabled = on)) } }, tileLp())
        tiles.addView(tile(R.string.hud_panel_stats, { it.overlayEnabled }) { on -> engine.updateConfig(markMidSession = false) { it.copy(overlayEnabled = on) } }, tileLp())
        panel.addView(tiles)
        space(panel, 12)

        panel.addView(label(ctx.getString(R.string.hud_looks), 12f, false).also { it.setTextColor(0xFF9AA7B5.toInt()) })
        val looks = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        fun look(res: Int, t: (GameHudConfig) -> GameHudConfig) = looks.addView(chip(ctx.getString(res)) { hud(t) })
        look(R.string.hud_look_off) { it.copy(filterTintPct = 0, filterWarmthPct = 0, filterDimPct = 0) }
        look(R.string.hud_look_warm) { it.copy(filterTintPct = 0, filterWarmthPct = 40, filterDimPct = 0, filterEnabled = true) }
        look(R.string.hud_look_night) { it.copy(filterTintPct = 0, filterWarmthPct = 60, filterDimPct = 25, filterEnabled = true) }
        look(R.string.hud_look_cool) { it.copy(filterTintColor = 0xFF2979FF.toInt(), filterTintPct = 12, filterWarmthPct = 0, filterDimPct = 0, filterEnabled = true) }
        look(R.string.hud_look_green) { it.copy(filterTintColor = 0xFF00E676.toInt(), filterTintPct = 22, filterWarmthPct = 0, filterDimPct = 10, filterEnabled = true) }
        panel.addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(looks) })
        space(panel, 10)

        panel.addView(label(ctx.getString(R.string.hud_color_presets), 12f, false).also { it.setTextColor(0xFF9AA7B5.toInt()) })
        val colorRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        ColorPresets.all.forEach { cp -> colorRow.addView(chip(cp.name) { colorHud { it.copy(color = ColorPresets.apply(cp, it.color)) } }) }
        panel.addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(colorRow) })
        space(panel, 6)
        slider(panel, R.string.hud_panel_contrast, 50, 200, { it.gameHud.color.contrastPct }) { v -> colorHud { it.copy(color = it.color.copy(contrastPct = v, enabled = true, presetId = "custom")) } }
        slider(panel, R.string.hud_panel_saturation, 0, 250, { it.gameHud.color.saturationPct }) { v -> colorHud { it.copy(color = it.color.copy(saturationPct = v, enabled = true, presetId = "custom")) } }
        space(panel, 6)
        slider(panel, R.string.hud_panel_warmth, 0, 100, { it.gameHud.filterWarmthPct }) { v -> hud { it.copy(filterWarmthPct = v, filterEnabled = true) } }
        slider(panel, R.string.hud_panel_dim, 0, 70, { it.gameHud.filterDimPct }) { v -> hud { it.copy(filterDimPct = v, filterEnabled = true) } }
        slider(panel, R.string.hud_panel_size, 6, 60, { it.gameHud.crosshairSizeDp }) { v -> hud { it.copy(crosshairSizeDp = v) } }

        space(panel, 6)
        val presets = engine.presets.value
        if (presets.isNotEmpty()) {
            panel.addView(label(ctx.getString(R.string.hud_panel_presets), 12f, false).also { it.setTextColor(0xFF9AA7B5.toInt()) })
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            presets.forEach { p -> row.addView(chip(p.name) { engine.loadPreset(p) }) }
            panel.addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(row) })
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, type(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        try { wm.addView(root, lp); sheet = root } catch (_: Throwable) { sheet = null; return }
        refreshers.forEach { it(engine.config.value) }
        keepJob?.cancel()
        keepJob = scope.launch(Dispatchers.Main.immediate) {
            ColorMatrixStatus.pending.collect { keepButton?.visibility = if (it) View.VISIBLE else View.GONE }
        }
        liveJob = scope.launch(Dispatchers.Main.immediate) {
            engine.telemetry.collect { t ->
                val fps = if (t.fps > 0f) "${t.fps.roundToInt()} FPS" else "-- FPS"
                val txt = "$fps · ${"%.1f".format(t.watts)} W · ${t.temperatureC.roundToInt()}°C"
                if (statsText?.text?.toString() != txt) statsText?.text = txt
            }
        }
    }

    private fun label(text: String, sp: Float, bold: Boolean) = TextView(ctx).apply {
        this.text = text; textSize = sp; setTextColor(Color.WHITE)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun space(parent: LinearLayout, h: Int) = parent.addView(View(ctx), LinearLayout.LayoutParams(1, dp(h)))

    private fun tileLp() = LinearLayout.LayoutParams(0, dp(64), 1f).apply { setMargins(dp(3), 0, dp(3), 0) }

    private fun tile(res: Int, isOn: (GovernorConfig) -> Boolean, onToggle: (Boolean) -> Unit): TextView {
        var on = false
        val t = TextView(ctx).apply {
            text = ctx.getString(res); textSize = 12f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
            setOnClickListener { onToggle(!on) }
        }
        val paint = { v: Boolean -> on = v; t.background = rounded(if (v) 0xFFE53935.toInt() else 0xFF252D38.toInt(), 12) }
        paint(false)
        refreshers += { cfg -> paint(isOn(cfg)) }
        return t
    }

    private fun chip(text: String, onClick: () -> Unit) = TextView(ctx).apply {
        this.text = text; textSize = 12f; setTextColor(Color.WHITE)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = rounded(0xFF252D38.toInt(), 14)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, dp(6), dp(6), dp(6))
        }
        setOnClickListener { onClick() }
    }

    private fun slider(parent: LinearLayout, res: Int, min: Int, max: Int, get: (GovernorConfig) -> Int, onChange: (Int) -> Unit) {
        val title = label("", 12f, false)
        val bar = SeekBar(ctx).apply { this.max = max - min }
        fun caption(v: Int) { title.text = "${ctx.getString(res)}  $v" }
        caption(get(engine.config.value))
        bar.progress = get(engine.config.value) - min
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                caption(p + min); onChange(p + min)
            }
            override fun onStartTrackingTouch(s: SeekBar?) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar?) { dragging = false }
        })
        // Sliders follow outside changes (a look chip) but never fight a drag in progress.
        refreshers += { cfg -> if (!dragging) { val v = get(cfg); bar.progress = v - min; caption(v) } }
        parent.addView(title)
        parent.addView(bar)
    }
}
