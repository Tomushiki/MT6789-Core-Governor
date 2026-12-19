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
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.TrafficStats
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.example.MainActivity
import com.example.NavTab
import com.example.R
import com.example.data.LocaleHelper
import com.example.governor.GovernorEngine
import com.example.model.GameHudConfig
import com.example.model.GameHudStyle
import com.example.model.GameNotificationMode
import com.example.model.GovernorConfig
import com.example.model.GovernorMode
import com.example.model.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
 * In-game quick HUD controller: shows a thin handle on the screen edge while in Game mode.
 * Supports Flagship tactical HUD (default ON, v5.1.0 Phase 3) and Classic side-sheet drawer.
 * All dynamic HUD polling (Ping consumer, 1s network speed/clock) runs ONLY while the sheet is open.
 */
class QuickPanelController(
    context: Context,
    private val engine: GovernorEngine,
    private val scope: CoroutineScope,
    private val pingMonitor: GamePingMonitor? = null,
    private val gameExtrasController: GameExtrasController? = null
) {
    private val ctx = context.applicationContext
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = ctx.resources.displayMetrics.density
    private val screenInteractive = MutableStateFlow(true)
    private var job: Job? = null
    private var liveJob: Job? = null
    private var keepJob: Job? = null
    private var configJob: Job? = null
    private var flagshipTickJob: Job? = null
    private var flagshipPingJob: Job? = null

    private var handle: View? = null
    private var sheet: FrameLayout? = null
    private var flagshipView: QuickHudView? = null
    private var statsText: TextView? = null
    private var keepButton: TextView? = null
    private val refreshers = mutableListOf<(GovernorConfig) -> Unit>()
    private var dragging = false

    private var shownRight = false
    private var shownY = -1
    private var shownStyle: GameHudStyle = GameHudStyle.FLAGSHIP

    private data class HandleSpec(
        val enabled: Boolean,
        val right: Boolean,
        val yPermille: Int,
        val style: GameHudStyle
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wantedHandle: HandleSpec? = null
    private var handleAddFailures = 0
    private var overlayPermissionWarned = false
    private var lastHiddenReason = ""
    private val handleRetryRunnable = Runnable { retryHandleIfNeeded() }
    private val handleBoundsRunnable = Runnable { correctHandleBounds() }

    // v6.1.4: the handle is created with the screen metrics of the moment it appears; a game can
    // rotate while the handle exists, so its x/y are re-checked against the current screen size
    // whenever DisplayManager reports a display change (see start()).
    // v6.1.8: event-driven screen size instead of polling every 500 ms for the service lifetime.

    /** Current window screen size; updated only when DisplayManager reports a change. */
    private val screenSizeFlow = MutableStateFlow(screenSize())
    private val displayManager = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private var displayListenerRegistered = false
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            refreshScreenSize()
        }
    }

    private fun refreshScreenSize() {
        val size = screenSize()
        if (screenSizeFlow.value != size) screenSizeFlow.value = size
    }

    /** Corrects the handle position after a rotation (the scheduled checks may run before the metrics do). */
    private fun correctHandleBounds() {
        val spec = wantedHandle ?: return
        val view = handle ?: return
        val p = view.layoutParams as? WindowManager.LayoutParams ?: return
        val (sw, sh) = screenSize()
        if (sw <= 0 || sh <= 0) return
        val expectedX = if (spec.right) (sw - p.width).coerceAtLeast(0) else 0
        val expectedY = HandleSnap.yFromPermille(spec.yPermille, p.height, sh)
        if (p.x != expectedX || p.y != expectedY) {
            p.x = expectedX
            p.y = expectedY
            try { wm.updateViewLayout(view, p) } catch (_: Throwable) {}
            shownRight = spec.right
            shownY = spec.yPermille
        }
    }

    private fun scheduleBoundsChecks() {
        mainHandler.removeCallbacks(handleBoundsRunnable)
        // Rotation races: the callback and the final metrics can arrive a bit apart.
        mainHandler.postDelayed(handleBoundsRunnable, 600L)
        mainHandler.postDelayed(handleBoundsRunnable, 1_800L)
        mainHandler.postDelayed(handleBoundsRunnable, 4_000L)
    }

    fun start() {
        if (job?.isActive == true) return
        refreshScreenSize()
        if (!displayListenerRegistered) {
            try {
                displayManager?.registerDisplayListener(displayListener, mainHandler)
                displayListenerRegistered = true
            } catch (_: Throwable) {
            }
        }
        job = scope.launch(Dispatchers.Main.immediate) {
            try {
                combine(
                    engine.config.map {
                        HandleSpec(
                            enabled = it.gameHud.quickPanelEnabled,
                            right = it.gameHud.quickPanelRight,
                            yPermille = it.gameHud.quickPanelYPermille,
                            style = it.gameHud.hudStyle
                        )
                    }.distinctUntilChanged(),
                    engine.telemetry.map { it.activeMode == GovernorMode.GAME }.distinctUntilChanged(),
                    engine.config.map { it.modeOverride == com.example.model.ModeOverride.FORCE_GAME }.distinctUntilChanged(),
                    screenInteractive,
                    screenSizeFlow
                ) { cfg, gameMode, forcedGame, on, _size ->
                    // games-only: show in detected GAME mode, or when the user forced Game mode.
                    // (Not shown in forced-normal / normal; the notification HUD action remains available.)
                    Triple(cfg, gameMode || forcedGame, on)
                }
                    .collect { (cfg, inGame, on) ->
                        val canDraw = Settings.canDrawOverlays(ctx)
                        if (cfg.enabled && !canDraw && !overlayPermissionWarned) {
                            overlayPermissionWarned = true
                            engine.log(
                                LogLevel.WARN,
                                "GameHUD",
                                "Display over other apps is not allowed; the in-game HUD cannot show."
                            )
                        } else if (canDraw) {
                            overlayPermissionWarned = false
                        }
                        // Games-only quick panel: show in detected/forced Game mode (and only then),
                        // when enabled + screen on + overlay permission granted.
                        val show = cfg.enabled && inGame && on && canDraw
                        if (show) {
                            lastHiddenReason = ""
                            wantedHandle = cfg
                            showHandle(cfg.right, cfg.yPermille, cfg.style)
                            // Re-check the handle bounds after this tick, so a rotation
                            // between the show and now is corrected (screenSizeFlow).
                            scheduleBoundsChecks()
                        } else {
                            // One line per reason change (not per tick), so a missing handle can be explained.
                            val reason = when {
                                !cfg.enabled -> "quick panel is off"
                                !inGame -> "no game detected and Game mode not forced"
                                !on -> "screen is off"
                                else -> "Display over other apps is not allowed"
                            }
                            if (reason != lastHiddenReason) {
                                lastHiddenReason = reason
                                engine.log(LogLevel.INFO, "GameHUD", "handle hidden: $reason")
                            }
                            wantedHandle = null
                            mainHandler.removeCallbacks(handleRetryRunnable)
                            handleAddFailures = 0
                            closeSheet()
                            removeHandle()
                        }
                    }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                engine.log(LogLevel.WARN, "GameHUD", "Quick panel flow stopped: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        configJob?.cancel()
        configJob = scope.launch(Dispatchers.Main.immediate) {
            engine.config.collect { cfg ->
                if (sheet != null) {
                    refreshers.toList().forEach { it(cfg) }
                    flagshipView?.updateConfig(cfg, engine.presets.value)
                }
            }
        }
    }

    fun setScreenInteractive(on: Boolean) {
        screenInteractive.value = on
        if (on) refreshScreenSize()
    }

    fun stop() {
        job?.cancel(); job = null
        configJob?.cancel(); configJob = null
        if (displayListenerRegistered) {
            try {
                displayManager?.unregisterDisplayListener(displayListener)
            } catch (_: Throwable) {
            }
            displayListenerRegistered = false
        }
        wantedHandle = null
        handleAddFailures = 0
        mainHandler.removeCallbacks(handleRetryRunnable)
        closeSheet(); removeHandle()
    }

    private fun dp(v: Int) = (v * density).roundToInt()
    private fun type() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat()
    }

    private fun screenSize(): Pair<Int, Int> {
        // Use the real display metrics plus the system configuration orientation (same approach as
        // OverlayController). currentWindowMetrics/application-context displayMetrics can report the
        // wrong orientation in landscape, which placed the handle off-screen.
        try {
            @Suppress("DEPRECATION")
            val display = wm.defaultDisplay
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
            val w = dm.widthPixels
            val h = dm.heightPixels
            if (w > 0 && h > 0) {
                val landscape = when (android.content.res.Resources.getSystem().configuration.orientation) {
                    android.content.res.Configuration.ORIENTATION_LANDSCAPE -> true
                    android.content.res.Configuration.ORIENTATION_PORTRAIT -> false
                    else -> @Suppress("DEPRECATION") (display.rotation == android.view.Surface.ROTATION_90 ||
                        display.rotation == android.view.Surface.ROTATION_270)
                }
                val longSide = kotlin.math.max(w, h)
                val shortSide = kotlin.math.min(w, h)
                return if (landscape) (longSide to shortSide) else (shortSide to longSide)
            }
        } catch (_: Throwable) {
        }
        // Never place the handle off-screen on a device whose window metrics are unusable.
        val dm = ctx.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val landscape = android.content.res.Resources.getSystem().configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        return if (landscape) (kotlin.math.max(w, h) to kotlin.math.min(w, h)) else (kotlin.math.min(w, h) to kotlin.math.max(w, h))
    }

    /** v4.7.3: the handle can be dragged anywhere and snaps to the nearest left or right edge when let go. */
    @SuppressLint("ClickableViewAccessibility")
    private fun showHandle(right: Boolean, yPermille: Int, style: GameHudStyle) {
        if (handle != null && shownRight == right && shownY == yPermille && shownStyle == style) return
        removeHandle()
        val w = dp(12)
        val h = dp(88)
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        val (sw, sh) = screenSize()
        if (sw <= 0 || sh <= 0) {
            scheduleHandleRetry(null)
            return
        }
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
        val isFlagship = style != GameHudStyle.CLASSIC
        val idle = rounded(if (isFlagship) 0xB3F5B041.toInt() else 0x99E53935.toInt(), 5)
        val active = rounded(if (isFlagship) 0xFFFFD54F.toInt() else 0xFFFF5252.toInt(), 5)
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
            handle = v; shownRight = right; shownY = yPermille; shownStyle = style
            handleAddFailures = 0
            mainHandler.removeCallbacks(handleRetryRunnable)
            engine.log(
                LogLevel.INFO,
                "GameHUD",
                "handle shown at ${p.x},${p.y} (${p.width}x${p.height}px), right=$right"
            )
        } catch (t: Throwable) {
            handle = null
            scheduleHandleRetry(t)
        }
    }

    /** v6.1.3: never fail silently; retry a failed handle add with a growing delay (0.5 s .. 5 s). */
    private fun scheduleHandleRetry(t: Throwable?) {
        if (wantedHandle == null) return
        handleAddFailures++
        val delayMs = (500L * (1L shl (handleAddFailures - 1).coerceAtMost(3))).coerceAtMost(5_000L)
        if (handleAddFailures <= 3 || handleAddFailures % 12 == 0) {
            val reason = t?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "no usable screen size"
            engine.log(
                LogLevel.WARN,
                "GameHUD",
                "handle addView failed (#$handleAddFailures): $reason; retry in ${delayMs}ms"
            )
        }
        mainHandler.removeCallbacks(handleRetryRunnable)
        mainHandler.postDelayed(handleRetryRunnable, delayMs)
    }

    private fun retryHandleIfNeeded() {
        val spec = wantedHandle ?: return
        if (handle != null) return
        showHandle(spec.right, spec.yPermille, spec.style)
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
        flagshipTickJob?.cancel(); flagshipTickJob = null
        flagshipPingJob?.cancel(); flagshipPingJob = null
        pingMonitor?.setConsumerActive("hud", false)
        pingMonitor?.setConsumerActive("gt", false)
        engine.setHudFpsWanted(false)
        flagshipView = null
        val v = sheet ?: return
        sheet = null; statsText = null; keepButton = null; refreshers.clear(); dragging = false
        try { wm.removeViewImmediate(v) } catch (_: Throwable) {}
    }

    /** v5.0.0: colour actions only work after the colour warning was accepted on the HUD page. */
    private fun colorHud(transform: (GameHudConfig) -> GameHudConfig) {
        if (!engine.config.value.gameHud.color.warned) {
            Toast.makeText(LocaleHelper.wrap(ctx), R.string.hud_color_warn_first, Toast.LENGTH_LONG).show()
            return
        }
        hud(transform)
    }

    private fun hud(transform: (GameHudConfig) -> GameHudConfig) =
        engine.updateConfig(markMidSession = false) { it.copy(gameHud = transform(it.gameHud)) }

    /**
     * v6.1.5: opens (or closes) the HUD from outside, e.g. the notification action, so the quick panel
     * stays usable even when its edge handle cannot be shown.
     */
    fun toggleHudFromExternal() {
        mainHandler.post {
            if (sheet != null) {
                closeSheet()
            } else {
                openSheet(engine.config.value.gameHud.quickPanelRight)
            }
        }
    }

    private fun openSheet(right: Boolean) {
        if (sheet != null) return
        try {
            if (engine.config.value.gameHud.hudStyle != GameHudStyle.CLASSIC) {
                openFlagshipSheet(right)
            } else {
                openClassicSheet(right)
            }
        } catch (t: Throwable) {
            engine.log(LogLevel.WARN, "GameHUD", "HUD failed to open: ${t.javaClass.simpleName}: ${t.message}")
            closeSheet()
        }
    }

    private fun openFlagshipSheet(right: Boolean) {
        val localized = LocaleHelper.wrap(ctx)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, type(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            // v5.1.4: no system window animation (it can scale/fade the half-built HUD), and the whole window stays
            // fully transparent until the HUD has finished laying out (see FlagshipHudView.onRevealed).
            windowAnimations = android.R.style.Animation
            alpha = 0f
        }

        val rates = readSupportedRefreshRates()
        val hudView: QuickHudView = if (engine.config.value.gameHud.hudStyle == GameHudStyle.GT_BOOST) {
            GtBoostHudView(
                context = localized,
                onDismiss = { closeSheet() },
                onNavigateHome = { launchMainTab(NavTab.MONITOR, monitorPage = 0) },
                onNavigateHudSettings = { launchMainTab(NavTab.MONITOR, monitorPage = 2) },
                onCycleMode = { engine.cycleModeOverride() },
                onSelectPreset = { p -> engine.applyPresetPerformanceOnly(p) },
                onToggleAfterburn = {
                    engine.updateConfig(markMidSession = false) {
                        it.copy(afterburn = it.afterburn.copy(enabled = !it.afterburn.enabled))
                    }
                },
                onCycleRefreshHz = { cycleRefreshRate(rates) },
                onCycleNotifications = { cycleNotificationMode(localized) },
                onToggleBrightnessLock = {
                    hud { it.copy(brightnessLockEnabled = !it.brightnessLockEnabled) }
                },
                onCleanRam = {
                    gameExtrasController?.triggerManualRamClean()
                },
                onTogglePingHud = {
                    engine.updateConfig(markMidSession = false) { it.copy(overlayShowPing = !it.overlayShowPing) }
                },
                onToggleStatsHud = {
                    engine.updateConfig(markMidSession = false) { it.copy(overlayEnabled = !it.overlayEnabled) }
                },
                onToggleCrosshair = {
                    hud { it.copy(crosshairEnabled = !it.crosshairEnabled) }
                },
                onToggleFilter = {
                    hud { it.copy(filterEnabled = !it.filterEnabled) }
                },
                onToggleColour = {
                    colorHud { it.copy(color = it.color.copy(enabled = !it.color.enabled)) }
                },
                onToggleTouchThrough = {
                    hud { it.copy(touchThrough = !it.touchThrough) }
                },
                onConfirmColorTrial = { ColorMatrixStatus.confirm() },
                onBrightnessPreview = { pct -> applySystemBrightness(pct, allowRootFallback = false, commitLock = false) },
                onBrightnessCommit = { pct -> applySystemBrightness(pct, allowRootFallback = true, commitLock = true) },
                onVolumeChange = { pct -> applyMediaVolume(pct) },
                initialPresets = engine.presets.value
            )
        } else {
                    FlagshipHudView(
                context = localized,
                onDismiss = { closeSheet() },
                onNavigateHome = { launchMainTab(NavTab.MONITOR, monitorPage = 0) },
                onNavigateHudSettings = { launchMainTab(NavTab.MONITOR, monitorPage = 2) },
                onNavigateTuning = { launchMainTab(NavTab.TUNING, monitorPage = null) },
                onCycleMode = { engine.cycleModeOverride() },
                onSelectPreset = { p -> engine.loadPreset(p) },
                onToggleAfterburn = {
                    engine.updateConfig(markMidSession = false) {
                        it.copy(afterburn = it.afterburn.copy(enabled = !it.afterburn.enabled))
                    }
                },
                onCycleRefreshHz = { cycleRefreshRate(rates) },
                onCycleNotifications = { cycleNotificationMode(localized) },
                onToggleBrightnessLock = {
                    hud { it.copy(brightnessLockEnabled = !it.brightnessLockEnabled) }
                },
                onCleanRam = {
                    gameExtrasController?.triggerManualRamClean()
                },
                onTogglePingHud = {
                    engine.updateConfig(markMidSession = false) { it.copy(overlayShowPing = !it.overlayShowPing) }
                },
                onToggleStatsHud = {
                    engine.updateConfig(markMidSession = false) { it.copy(overlayEnabled = !it.overlayEnabled) }
                },
                onToggleCrosshair = {
                    hud { it.copy(crosshairEnabled = !it.crosshairEnabled) }
                },
                onToggleFilter = {
                    hud { it.copy(filterEnabled = !it.filterEnabled) }
                },
                onToggleColour = {
                    colorHud { it.copy(color = it.color.copy(enabled = !it.color.enabled)) }
                },
                onToggleTouchThrough = {
                    hud { it.copy(touchThrough = !it.touchThrough) }
                },
                onConfirmColorTrial = { ColorMatrixStatus.confirm() },
                onApplyFilterLook = { transform -> hud(transform) },
                onApplyColorPreset = { cp -> colorHud { it.copy(color = ColorPresets.apply(cp, it.color)) } },
                onUpdateHudSlider = { transform -> hud(transform) },
                onBrightnessPreview = { pct -> applySystemBrightness(pct, allowRootFallback = false, commitLock = false) },
                onBrightnessCommit = { pct -> applySystemBrightness(pct, allowRootFallback = true, commitLock = true) },
                onVolumeChange = { pct -> applyMediaVolume(pct) },
                initialPresets = engine.presets.value
            )
        }

        hudView.onRevealed = {
            if (flagshipView === hudView && lp.alpha < 1f) {
                lp.alpha = 1f
                try { wm.updateViewLayout(hudView.asView, lp) } catch (_: Throwable) {}
            }
        }
        hudView.setSupportedRefreshRates(rates)
        hudView.setInitialSliders(readCurrentBrightnessPct(), readCurrentVolumePct())
        hudView.updateConfig(engine.config.value, engine.presets.value)
        hudView.updateTelemetry(engine.telemetry.value, engine.batteryEstimator.snapshot.value.timeRemainingMin)

        try {
            wm.addView(hudView.asView, lp)
            sheet = hudView.asView as FrameLayout
            flagshipView = hudView
        } catch (t: Throwable) {
            sheet = null
            flagshipView = null
            engine.log(
                LogLevel.WARN,
                "GameHUD",
                "Flagship HUD addView failed: ${t.javaClass.simpleName}: ${t.message}; using the Classic HUD"
            )
            openClassicSheet(right)
            return
        }

        // v6.1.3: if the layout-driven reveal never runs, do not leave an invisible HUD window that also
        // blocks the handle from opening it again.
        mainHandler.postDelayed({
            if (flagshipView === hudView && lp.alpha < 1f) {
                engine.log(LogLevel.WARN, "GameHUD", "Flagship HUD did not reveal; forcing it visible")
                hudView.ensureVisible()
                lp.alpha = 1f
                try { wm.updateViewLayout(hudView.asView, lp) } catch (_: Throwable) {}
            }
        }, 1500L)

        pingMonitor?.setConsumerActive("hud", true)
        if (hudView is GtBoostHudView) {
            // v7.4: the GT Boost HUD always shows FPS and ping, even with the stats overlay / ping overlay off.
            engine.setHudFpsWanted(true)
            pingMonitor?.setConsumerActive("gt", true)
        }

        liveJob = scope.launch(Dispatchers.Main.immediate) {
            engine.telemetry.collect { t ->
                flagshipView?.updateTelemetry(t, engine.batteryEstimator.snapshot.value.timeRemainingMin)
            }
        }

        keepJob?.cancel()
        keepJob = scope.launch(Dispatchers.Main.immediate) {
            ColorMatrixStatus.pending.collect { pending ->
                flagshipView?.updateDynamicStatus(
                    clockText = currentClockText(),
                    netSpeedBytesPerSec = 0L,
                    pingSnap = pingMonitor?.snapshot?.value ?: PingSnapshot(),
                    showPing = engine.config.value.overlayShowPing,
                    colorTrialPending = pending
                )
            }
        }

        flagshipPingJob?.cancel()
        flagshipPingJob = scope.launch(Dispatchers.Main.immediate) {
            val flow = pingMonitor?.snapshot ?: return@launch
            flow.collect { snap ->
                flagshipView?.updateDynamicStatus(
                    clockText = currentClockText(),
                    netSpeedBytesPerSec = 0L,
                    pingSnap = snap,
                    showPing = engine.config.value.overlayShowPing,
                    colorTrialPending = ColorMatrixStatus.pending.value
                )
            }
        }

        // Sample clock & network speed delta ONLY while Flagship HUD is open (1s period).
        flagshipTickJob?.cancel()
        flagshipTickJob = scope.launch(Dispatchers.Main.immediate) {
            var prevBytes = readTotalNetBytes()
            var prevRt = SystemClock.elapsedRealtime()
            while (isActive && flagshipView != null) {
                val nowRt = SystemClock.elapsedRealtime()
                val curBytes = readTotalNetBytes()
                val dtMs = (nowRt - prevRt).coerceAtLeast(1L)
                val delta = if (prevBytes >= 0L && curBytes >= prevBytes) curBytes - prevBytes else 0L
                val speed = (delta * 1000L) / dtMs
                prevBytes = curBytes
                prevRt = nowRt
                flagshipView?.updateDynamicStatus(
                    clockText = currentClockText(),
                    netSpeedBytesPerSec = speed,
                    pingSnap = pingMonitor?.snapshot?.value ?: PingSnapshot(),
                    showPing = engine.config.value.overlayShowPing,
                    colorTrialPending = ColorMatrixStatus.pending.value
                )
                delay(1000L)
            }
        }
    }

    private fun launchMainTab(tab: NavTab, monitorPage: Int?) {
        closeSheet()
        try {
            val intent = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(MainActivity.EXTRA_NAV_TAB, tab.name)
                if (monitorPage != null) putExtra(MainActivity.EXTRA_MONITOR_PAGE, monitorPage)
            }
            ctx.startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    private fun readSupportedRefreshRates(): List<Int> = try {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return emptyList()
        val d = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return emptyList()
        val cur = d.mode
        d.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .map { it.refreshRate.roundToInt() }
            .distinct()
            .sorted()
    } catch (_: Throwable) {
        emptyList()
    }

    private fun cycleRefreshRate(rates: List<Int>) {
        if (rates.size < 2) return
        engine.updateConfig(markMidSession = false) { cfg ->
            if (!cfg.adaptiveRefreshEnabled) {
                val nextHz = rates.last()
                cfg.copy(adaptiveRefreshEnabled = true, adaptiveIdleHz = nextHz, adaptiveActiveHz = nextHz)
            } else {
                val curIdx = rates.indexOf(cfg.adaptiveActiveHz)
                if (curIdx <= 0) {
                    cfg.copy(adaptiveRefreshEnabled = false)
                } else {
                    val nextHz = rates[curIdx - 1]
                    cfg.copy(adaptiveRefreshEnabled = true, adaptiveIdleHz = nextHz, adaptiveActiveHz = nextHz)
                }
            }
        }
    }

    private fun cycleNotificationMode(localized: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val dndGranted = nm?.isNotificationPolicyAccessGranted == true
        val cur = engine.config.value.gameHud.notifSuppressMode
        val next = when (cur) {
            GameNotificationMode.OFF -> if (dndGranted) GameNotificationMode.DND else {
                Toast.makeText(localized, R.string.hud_extras_dnd_missing, Toast.LENGTH_SHORT).show()
                GameNotificationMode.HEADS_UP_ONLY
            }
            GameNotificationMode.DND -> GameNotificationMode.HEADS_UP_ONLY
            GameNotificationMode.HEADS_UP_ONLY -> GameNotificationMode.OFF
        }
        hud { it.copy(notifSuppressMode = next) }
    }

    private fun readCurrentBrightnessPct(): Int {
        val cfg = engine.config.value.gameHud
        return try {
            val raw = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            ((raw * 100f) / 255f).roundToInt().coerceIn(5, 100)
        } catch (_: Throwable) {
            cfg.brightnessLockPct.coerceIn(5, 100)
        }
    }

    private fun applySystemBrightness(pct: Int, allowRootFallback: Boolean, commitLock: Boolean) {
        val clamped = GameExtrasLogic.clampBrightnessPct(pct)
        val sysVal = GameExtrasLogic.brightnessPctToSystem(clamped)
        var wrote = false
        if (Settings.System.canWrite(ctx)) {
            try {
                Settings.System.putInt(
                    ctx.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, sysVal)
                wrote = true
            } catch (_: Throwable) {
            }
        }
        if (!wrote && allowRootFallback) {
            scope.launch(Dispatchers.IO) {
                engine.scanShell.exec(GameExtrasLogic.buildBrightnessApplyCommand(sysVal))
            }
        }
        if (commitLock && engine.config.value.gameHud.brightnessLockEnabled) {
            hud { it.copy(brightnessKeepCurrent = false, brightnessLockPct = clamped) }
        }
    }

    private fun readCurrentVolumePct(): Int {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 50
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
            ((cur * 100f) / max.toFloat()).roundToInt().coerceIn(0, 100)
        } catch (_: Throwable) {
            50
        }
    }

    private fun applyMediaVolume(pct: Int) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val target = ((pct.coerceIn(0, 100) / 100f) * max).roundToInt().coerceIn(0, max)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (_: Throwable) {
        }
    }

    private fun readTotalNetBytes(): Long {
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        if (rx < 0L || tx < 0L) return -1L
        return rx + tx
    }

    private val clockFormatter = ThreadLocal<Pair<Locale, SimpleDateFormat>>()

    private fun currentClockText(): String {
        val locale = Locale.getDefault()
        val cached = clockFormatter.get()
        val fmt = if (cached != null && cached.first == locale) cached.second else {
            SimpleDateFormat("HH:mm", locale).also { clockFormatter.set(locale to it) }
        }
        return fmt.format(Date())
    }

    private fun openClassicSheet(right: Boolean) {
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
        try {
            wm.addView(root, lp)
            sheet = root
        } catch (t: Throwable) {
            sheet = null
            engine.log(LogLevel.WARN, "GameHUD", "Classic HUD addView failed: ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        refreshers.forEach { it(engine.config.value) }
        keepJob?.cancel()
        keepJob = scope.launch(Dispatchers.Main.immediate) {
            ColorMatrixStatus.pending.collect { keepButton?.visibility = if (it) View.VISIBLE else View.GONE }
        }
        liveJob = scope.launch(Dispatchers.Main.immediate) {
            var lastBuildMs = -1L
            engine.telemetry.collect { t ->
                val nowMs = SystemClock.elapsedRealtime()
                if (lastBuildMs >= 0L && nowMs - lastBuildMs < 500L) return@collect
                lastBuildMs = nowMs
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
