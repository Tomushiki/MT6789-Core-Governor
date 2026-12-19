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

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.model.BatteryState
import com.example.model.GameHudConfig
import com.example.model.GameNotificationMode
import com.example.model.GovernorConfig
import com.example.model.GovernorMode
import com.example.model.ModeOverride
import com.example.model.PresetItem
import com.example.model.TelemetryState
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * v5.1.0 Phase 3 Flagship tactical in-game HUD:
 * - Translucent dark scrim keeping center gameplay clear
 * - Slanted left '>' (CPU load) & right '<' (GPU load) glowing segmented chevron meters
 * - Digital italic CPU GHz & GPU MHz readouts above golden elliptical rings & gold-outlined hex pills
 * - Bottom-side draggable Brightness & Media Volume segmented wedge sliders
 * - Top navigation/battery bar, adaptive 2-col (landscape) / 3-col (portrait) control tile grid,
 *   collapsible left quick-tweaks drawer, inline preset picker, and bottom telemetry/network strip.
 *
 * Designed for zero per-frame allocations and zero idle animations; redraws only on value changes.
 */
@SuppressLint("ViewConstructor")
class FlagshipHudView(
    context: Context,
    private val onDismiss: () -> Unit,
    private val onNavigateHome: () -> Unit,
    private val onNavigateHudSettings: () -> Unit,
    private val onNavigateTuning: () -> Unit,
    private val onCycleMode: () -> Unit,
    private val onSelectPreset: (PresetItem) -> Unit,
    private val onToggleAfterburn: () -> Unit,
    private val onCycleRefreshHz: () -> Unit,
    private val onCycleNotifications: () -> Unit,
    private val onToggleBrightnessLock: () -> Unit,
    private val onCleanRam: () -> Unit,
    private val onTogglePingHud: () -> Unit,
    private val onToggleStatsHud: () -> Unit,
    private val onToggleCrosshair: () -> Unit,
    private val onToggleFilter: () -> Unit,
    private val onToggleColour: () -> Unit,
    private val onToggleTouchThrough: () -> Unit,
    private val onConfirmColorTrial: () -> Unit,
    private val onApplyFilterLook: ((GameHudConfig) -> GameHudConfig) -> Unit,
    private val onApplyColorPreset: (ColorPreset) -> Unit,
    private val onUpdateHudSlider: ((GameHudConfig) -> GameHudConfig) -> Unit,
    private val onBrightnessPreview: (Int) -> Unit,
    private val onBrightnessCommit: (Int) -> Unit,
    private val onVolumeChange: (Int) -> Unit,
    initialPresets: List<PresetItem>
) : FrameLayout(context), QuickHudView {

    override val asView: View get() = this

    private val density = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).roundToInt()
    private fun dpF(v: Float): Float = v * density

    private val spaceTypeface: Typeface = try {
        ResourcesCompat.getFont(context, R.font.space_grotesk) ?: Typeface.DEFAULT
    } catch (_: Throwable) {
        Typeface.DEFAULT
    }
    private val digitalItalicTypeface: Typeface = Typeface.create(spaceTypeface, Typeface.BOLD_ITALIC)
    private val boldTypeface: Typeface = Typeface.create(spaceTypeface, Typeface.BOLD)
    private val monoTypeface: Typeface = try {
        ResourcesCompat.getFont(context, R.font.jetbrains_mono) ?: Typeface.MONOSPACE
    } catch (_: Throwable) {
        Typeface.MONOSPACE
    }

    // --- Pre-allocated Canvas Paints & Paths (zero per-frame allocations) ---
    private val scrimPaint = Paint().apply { color = 0xB0050609.toInt() }
    private val trackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC12161E.toInt() }
    private val trackBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpF(1.3f)
        color = 0x88E6A832.toInt()
    }
    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val segGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFD54F
    }
    private val readoutNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = digitalItalicTypeface
        textSkewX = -0.18f
    }
    private val readoutUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFD0D8E4.toInt()
        textAlign = Paint.Align.CENTER
        typeface = spaceTypeface
    }
    private val wingLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF2C249.toInt()
        textAlign = Paint.Align.CENTER
        typeface = digitalItalicTypeface
        textSkewX = -0.15f
    }
    private val ringPaintOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x38FFB300
    }
    private val ringPaintMid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x99FBC02D.toInt()
    }
    private val ringPaintInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFFFE082.toInt()
    }
    private val ringAuraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x26FFB300
    }

    private val workPath = Path()
    private val leftTrackPath = Path()
    private val rightTrackPath = Path()
    private val ovalRect = RectF()

    // Cached geometry metrics
    private var isPortrait = false
    private var rightPanelWidthPx = 0
    private var wingTopY = 0f
    private var wingBotY = 0f
    private var wingKneeY = 0f
    private var leftTopX = 0f
    private var leftKneeX = 0f
    private var leftBotX = 0f
    private var rightTopX = 0f
    private var rightKneeX = 0f
    private var rightBotX = 0f
    private var railHalfW = 0f
    private var leftReadoutCenterX = 0f
    private var rightReadoutCenterX = 0f
    private var readoutBaseY = 0f
    private var ringCenterY = 0f
    private var wingLabelY = 0f

    // Cached live values to avoid redundant invalidations
    private var cpuGhzStr = "--"
    private var gpuMhzStr = "--"
    private var cpuUnitStr = "GHz"
    private var gpuUnitStr = "MHz"
    private var cpuLoadPct = 0
    private var gpuLoadPct = 0
    private var cpuActiveSegs = 0
    private var gpuActiveSegs = 0
    private var lastBatPct = -1
    private var lastCharging = false
    private var lastTimeRemStr = "--"
    private var lastClockStr = "--:--"
    private var lastNetStr = "0.00 KB/S"
    private var lastPingText = "-- ms"
    private var lastPingTier = PingColorTier.UNKNOWN
    private var lastPingEnabled = false
    private var lastModeOverride: ModeOverride? = null
    private var lastActiveMode: GovernorMode? = null
    private var lastDrawerOpen = false
    private var lastPresetsOpen = false
    private var draggingHudSlider = false
    private var lastConfig: GovernorConfig? = null
    private var presets: List<PresetItem> = initialPresets

    // Child Interactive Views
    private lateinit var leftHexPill: HexPillView
    private lateinit var rightHexPill: HexPillView
    private lateinit var brightnessSlider: SegmentSliderView
    private lateinit var volumeSlider: SegmentSliderView

    private lateinit var topLeftBar: LinearLayout
    private lateinit var tweaksTogglePill: LinearLayout
    private lateinit var topCenterPill: LinearLayout
    private lateinit var batteryPillText: TextView
    private lateinit var timePillText: TextView
    private lateinit var topRightBar: LinearLayout
    private lateinit var keepColorBanner: TextView

    private lateinit var tilesScroll: ScrollView
    private lateinit var tilesContainer: LinearLayout
    private val tileHolders = ArrayList<HudTileHolder>(12)

    private lateinit var bottomStatusBar: LinearLayout
    private lateinit var bottomClockText: TextView
    private lateinit var bottomBatteryText: TextView
    private lateinit var bottomNetText: TextView
    private lateinit var bottomPingText: TextView

    private lateinit var leftDrawerScroll: ScrollView
    private lateinit var leftDrawerContent: LinearLayout
    private var drawerWarmthSlider: SeekBar? = null
    private var drawerDimSlider: SeekBar? = null
    private var drawerSizeSlider: SeekBar? = null
    private var drawerWarmthLabel: TextView? = null
    private var drawerDimLabel: TextView? = null
    private var drawerSizeLabel: TextView? = null
    private var drawerPresetsRow: LinearLayout? = null

    private lateinit var presetPopupScroll: ScrollView
    private lateinit var presetPopupList: LinearLayout

    // Quick state labels for tiles
    private var supportedRefreshRates: List<Int> = emptyList()
    private var ramFlashUntilMs: Long = 0L

    /**
     * v5.1.3: hidden until the layout has stopped changing. The first pass can be followed by more passes (window
     * size settling, tile grid rebuilt, children re-sized), and 5.1.1 revealed after a fixed 3 frames, so those
     * later passes could still be seen. Now every size change hides the HUD again (instantly) and it fades in
     * only once its size and its main children have kept the same size for several frames in a row.
     */
    private var revealToken = 0

    private fun layoutSignature(): Long {
        var h = 17L
        fun mix(v: Int) { h = h * 31L + v }
        mix(width); mix(height)
        mix(tilesScroll.width); mix(tilesScroll.height)
        mix(brightnessSlider.width); mix(brightnessSlider.height)
        mix(leftHexPill.width); mix(rightHexPill.width)
        mix(topLeftBar.width); mix(topRightBar.width)
        return h
    }

    private fun scheduleReveal() {
        val token = ++revealToken
        animate().cancel()
        introAnimator?.cancel()
        alpha = 0f
        var stableFrames = 0
        var lastSig = 0L
        val step = object : Runnable {
            override fun run() {
                if (token != revealToken || !isAttachedToWindow) return
                val ready = isLaidOut && width > 0 && height > 0 && tilesScroll.height > 0 && topLeftBar.width > 0
                val sig = if (ready) layoutSignature() else 0L
                if (ready && sig == lastSig) stableFrames++ else stableFrames = 0
                lastSig = sig
                if (stableFrames >= REVEAL_STABLE_FRAMES) {
                    reveal(140L)
                } else {
                    postOnAnimation(this)
                }
            }
        }
        postOnAnimation(step)
        // Safety: never stay hidden if the frame callbacks do not arrive.
        postDelayed({
            if (token == revealToken && alpha < 1f) reveal(100L)
        }, 900L)
    }

    /** v5.1.4: set by the controller; makes the (until now fully transparent) window visible, then the view fades in. */
    override var onRevealed: (() -> Unit)? = null

    /** v6.1.3: last-resort reveal when the layout-driven one never ran (the window would stay invisible). */
    override fun ensureVisible() {
        if (alpha >= 1f) return
        revealToken++
        introAnimator?.cancel()
        setIntro(1f)
        alpha = 1f
        try { onRevealed?.invoke() } catch (_: Throwable) {}
    }

    private fun reveal(@Suppress("UNUSED_PARAMETER") fadeMs: Long) {
        introAnimator?.cancel()
        // v5.1.5: gaming-style entrance. Everything starts off-screen, THEN the window becomes visible, so nothing flashes.
        setIntro(0f)
        alpha = 1f
        try { onRevealed?.invoke() } catch (_: Throwable) {}
        introAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = INTRO_MS
            interpolator = LinearInterpolator()
            addUpdateListener { setIntro(it.animatedValue as Float) }
            start()
        }
    }

    // ---- v5.1.5 entrance animation: CPU wing + left controls slide in from the left, GPU wing + right controls from the right,
    // the top pill drops down and the status bar rises, all with a fast decelerate and a small stagger. ----
    private var introAnimator: ValueAnimator? = null
    private var introP = 1f

    private val leftIntroViews by lazy { listOf<View>(leftHexPill, brightnessSlider, topLeftBar, tweaksTogglePill) }
    private val rightIntroViews by lazy { listOf<View>(rightHexPill, volumeSlider, topRightBar, tilesScroll) }

    private fun easeOut(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        val i = 1f - c
        return 1f - i * i * i * i
    }

    private fun introDistPx(): Float = max(dpF(170f), width * 0.38f)

    private fun setIntro(p: Float) {
        introP = p
        val sideE = easeOut((p - 0.12f) / 0.88f)
        val dist = introDistPx()
        val a = (sideE * 1.6f).coerceIn(0f, 1f)
        for (v in leftIntroViews) { v.translationX = -dist * (1f - sideE); v.alpha = a }
        for (v in rightIntroViews) { v.translationX = dist * (1f - sideE); v.alpha = a }
        val midE = easeOut((p - 0.25f) / 0.75f)
        topCenterPill.translationY = -dpF(26f) * (1f - midE); topCenterPill.alpha = midE
        bottomStatusBar.translationY = dpF(26f) * (1f - midE); bottomStatusBar.alpha = midE
        invalidate()
    }

    override fun onDetachedFromWindow() {
        introAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    init {
        alpha = 0f
        setWillNotDraw(false)
        isClickable = true
        setOnClickListener {
            when {
                lastPresetsOpen -> togglePresetPopup(false)
                lastDrawerOpen -> toggleTweaksDrawer(false)
                else -> onDismiss()
            }
        }
        buildChildViews()
    }

    override fun setSupportedRefreshRates(rates: List<Int>) {
        supportedRefreshRates = rates
        lastConfig?.let { refreshTiles(it) }
    }

    override fun setInitialSliders(brightnessPct: Int, volumePct: Int) {
        brightnessSlider.setPercent(brightnessPct)
        volumeSlider.setPercent(volumePct)
    }

    override fun updateTelemetry(
        t: TelemetryState,
        timeRemainingMin: Int
    ) {
        var maxCpuFreqKhz = 0L
        var cpuLoadSum = 0f
        var cpuLoadCount = 0
        for (c in t.clusters) {
            val f = if (c.actualFreqKhz > 0L) c.actualFreqKhz else c.targetFreqKhz
            if (f > maxCpuFreqKhz) maxCpuFreqKhz = f
            cpuLoadSum += c.loadPct
            cpuLoadCount++
        }
        val cpuPct = if (t.totalCpuLoadPct > 0f || cpuLoadCount == 0) {
            t.totalCpuLoadPct.roundToInt().coerceIn(0, 100)
        } else {
            (cpuLoadSum / cpuLoadCount).roundToInt().coerceIn(0, 100)
        }
        val gpuFreqKhz = if (t.gpu.currentFreqKhz > 0L) t.gpu.currentFreqKhz else t.gpu.targetFreqKhz
        val gpuPct = t.gpu.loadPct.roundToInt().coerceIn(0, 100)

        val (ghzNum, cpuUnit) = FlagshipHudMath.formatCpuGhz(maxCpuFreqKhz)
        val (mhzNum, gpuUnit) = FlagshipHudMath.formatGpuMhz(gpuFreqKhz)
        val cSegs = FlagshipHudMath.activeSegments(cpuPct, CHEVRON_SEGMENTS)
        val gSegs = FlagshipHudMath.activeSegments(gpuPct, CHEVRON_SEGMENTS)

        var wingDirty = false
        if (ghzNum != cpuGhzStr || mhzNum != gpuMhzStr || cpuUnit != cpuUnitStr || gpuUnit != gpuUnitStr || cSegs != cpuActiveSegs || gSegs != gpuActiveSegs ||
            cpuPct != cpuLoadPct || gpuPct != gpuLoadPct
        ) {
            cpuGhzStr = ghzNum
            gpuMhzStr = mhzNum
            cpuUnitStr = cpuUnit
            gpuUnitStr = gpuUnit
            cpuLoadPct = cpuPct
            gpuLoadPct = gpuPct
            cpuActiveSegs = cSegs
            gpuActiveSegs = gSegs
            wingDirty = true
        }

        val charging = t.batteryState.isPluggedOrCharging
        val batPct = t.batteryPct
        val timeStr = FlagshipHudMath.formatTimeRemaining(timeRemainingMin)
        if (batPct != lastBatPct || charging != lastCharging) {
            lastBatPct = batPct
            lastCharging = charging
            val prefix = if (charging) "⚡" else ""
            val txt = if (batPct >= 0) "$prefix$batPct%" else "--%"
            batteryPillText.text = txt
            bottomBatteryText.text = txt
        }
        if (timeStr != lastTimeRemStr) {
            lastTimeRemStr = timeStr
            timePillText.text = timeStr
        }

        if (t.activeMode != lastActiveMode || t.modeOverride != lastModeOverride) {
            lastActiveMode = t.activeMode
            lastModeOverride = t.modeOverride
            updateModeHexText()
            lastConfig?.let { refreshTiles(it) }
        }

        if (wingDirty) invalidate()
    }

    override fun updateDynamicStatus(
        clockText: String,
        netSpeedBytesPerSec: Long,
        pingSnap: PingSnapshot,
        showPing: Boolean,
        colorTrialPending: Boolean
    ) {
        if (clockText != lastClockStr) {
            lastClockStr = clockText
            bottomClockText.text = clockText
        }
        val netText = FlagshipHudMath.formatNetSpeedBytesPerSec(netSpeedBytesPerSec)
        if (netText != lastNetStr) {
            lastNetStr = netText
            bottomNetText.text = netText
        }
        val pingStr = OverlayExtrasLogic.formatPingText(pingSnap.pingMs, pingSnap.jitterMs, compact = false)
        if (showPing != lastPingEnabled || pingStr != lastPingText || pingSnap.colorTier != lastPingTier) {
            lastPingEnabled = showPing
            lastPingText = pingStr
            lastPingTier = pingSnap.colorTier
            bottomPingText.visibility = if (showPing) View.VISIBLE else View.GONE
            if (showPing) {
                bottomPingText.text = pingStr
                bottomPingText.setTextColor(pingColorFor(pingSnap.colorTier))
            }
        }
        val wantKeep = if (colorTrialPending) View.VISIBLE else View.GONE
        if (keepColorBanner.visibility != wantKeep) {
            keepColorBanner.visibility = wantKeep
        }
        if (ramFlashUntilMs > 0L && System.currentTimeMillis() >= ramFlashUntilMs) {
            ramFlashUntilMs = 0L
            lastConfig?.let { refreshTiles(it) }
        }
    }

    override fun updateConfig(cfg: GovernorConfig, currentPresets: List<PresetItem>) {
        lastConfig = cfg
        if (currentPresets != presets) {
            presets = currentPresets
            rebuildPresetViews()
        }
        updatePresetHexText(cfg)
        updateModeHexText()
        refreshTiles(cfg)
        if (!draggingHudSlider) {
            val h = cfg.gameHud
            drawerWarmthSlider?.progress = h.filterWarmthPct
            drawerWarmthLabel?.text = "${context.getString(R.string.hud_panel_warmth)}  ${h.filterWarmthPct}%"
            drawerDimSlider?.progress = h.filterDimPct
            drawerDimLabel?.text = "${context.getString(R.string.hud_panel_dim)}  ${h.filterDimPct}%"
            drawerSizeSlider?.progress = (h.crosshairSizeDp - 6).coerceAtLeast(0)
            drawerSizeLabel?.text = "${context.getString(R.string.hud_panel_size)}  ${h.crosshairSizeDp} dp"
        }
    }

    private fun updatePresetHexText(cfg: GovernorConfig) {
        val matched = presets.firstOrNull { p ->
            p.config.gameMode == cfg.gameMode &&
                p.config.normalMode == cfg.normalMode &&
                p.config.powerThrottle == cfg.powerThrottle &&
                p.config.tempThrottle == cfg.tempThrottle
        }
        val label = matched?.name ?: context.getString(R.string.hud_flagship_custom)
        leftHexPill.setLabel(label)
    }

    private fun updateModeHexText() {
        val ov = lastModeOverride ?: lastConfig?.modeOverride ?: ModeOverride.AUTO
        val active = lastActiveMode ?: GovernorMode.GAME
        val text = when (ov) {
            ModeOverride.AUTO -> {
                val activeStr = context.getString(if (active == GovernorMode.GAME) R.string.mode_game else R.string.mode_normal)
                "${context.getString(R.string.hud_flagship_mode_auto)} · $activeStr"
            }
            ModeOverride.FORCE_GAME -> context.getString(R.string.hud_flagship_mode_game)
            ModeOverride.FORCE_NORMAL -> context.getString(R.string.hud_flagship_mode_normal)
        }
        rightHexPill.setLabel(text)
    }

    private fun buildChildViews() {
        // 1. Gold-outlined hexagon pills (Left = CPU/Presets, Right = Mode/GPU)
        leftHexPill = HexPillView(context).apply {
            setOnClickListener { togglePresetPopup(!lastPresetsOpen) }
        }
        rightHexPill = HexPillView(context).apply {
            setOnClickListener { onCycleMode() }
        }
        addView(leftHexPill)
        addView(rightHexPill)

        // 2. Vertical Draggable Segmented Sliders (Brightness Left, Media Volume Right)
        brightnessSlider = SegmentSliderView(context, SegmentIconKind.SUN).apply {
            onValuePreview = { pct -> onBrightnessPreview(pct) }
            onValueCommit = { pct -> onBrightnessCommit(pct) }
        }
        volumeSlider = SegmentSliderView(context, SegmentIconKind.VOLUME).apply {
            onValuePreview = { pct -> onVolumeChange(pct) }
            onValueCommit = { pct -> onVolumeChange(pct) }
        }
        addView(brightnessSlider)
        addView(volumeSlider)

        // 3. Top-left circular action buttons + Phoenix badge + Quick-tweaks toggle pill
        topLeftBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topLeftBar.addView(circleActionButton(NavIconKind.HOME, R.string.hud_flagship_cd_home) {
            onNavigateHome()
        })
        topLeftBar.addView(circleActionButton(NavIconKind.EDIT, R.string.hud_flagship_cd_edit) {
            onNavigateHudSettings()
        }, marginStartLp(8))
        topLeftBar.addView(circleActionButton(NavIconKind.TUNING, R.string.hud_flagship_cd_settings) {
            onNavigateTuning()
        }, marginStartLp(8))

        val phoenixBadge = ImageView(context).apply {
            setImageResource(R.drawable.ic_launcher_phoenix_mono)
            setColorFilter(0xFFFFD54F.toInt(), PorterDuff.Mode.SRC_IN)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = circleBg(0xAA161A22.toInt(), 0x88F5B041.toInt())
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        topLeftBar.addView(phoenixBadge, LayoutParams(dp(34), dp(34)).apply { marginStart = dp(10) })
        addView(topLeftBar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        tweaksTogglePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg(0xD920242C.toInt(), 0x77FFFFFF.toInt(), 16)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            contentDescription = context.getString(R.string.hud_flagship_cd_tweaks)
            addView(SmallVectorIconView(context, NavIconKind.SLIDERS), LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(View(context).apply { setBackgroundColor(0x55FFFFFF) }, LinearLayout.LayoutParams(dp(1), dp(14)).apply {
                marginStart = dp(10); marginEnd = dp(10)
            })
            addView(SmallVectorIconView(context, NavIconKind.GRID), LinearLayout.LayoutParams(dp(18), dp(18)))
            setOnClickListener { toggleTweaksDrawer(!lastDrawerOpen) }
        }
        addView(tweaksTogglePill, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        // 4. Top-center Battery + Estimated Time Pill
        topCenterPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg(0xBB10141C.toInt(), 0x33FFFFFF, 16)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            addView(SmallVectorIconView(context, NavIconKind.BATTERY), LinearLayout.LayoutParams(dp(15), dp(15)))
            batteryPillText = TextView(context).apply {
                text = "--%"
                textSize = 12f
                typeface = monoTypeface
                setTextColor(Color.WHITE)
                setPadding(dp(6), 0, dp(12), 0)
            }
            addView(batteryPillText)
            addView(SmallVectorIconView(context, NavIconKind.CLOCK), LinearLayout.LayoutParams(dp(14), dp(14)))
            timePillText = TextView(context).apply {
                text = "--"
                textSize = 12f
                typeface = monoTypeface
                setTextColor(0xFFD0D8E4.toInt())
                setPadding(dp(6), 0, 0, 0)
            }
            addView(timePillText)
        }
        addView(topCenterPill, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        // 5. Top-right Keep-color confirmation + Collapse button
        topRightBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        keepColorBanner = TextView(context).apply {
            text = context.getString(R.string.hud_color_keep)
            textSize = 12f
            typeface = boldTypeface
            setTextColor(0xFF141004.toInt())
            background = pillBg(0xFFFFD54F.toInt(), 0xFFFFE082.toInt(), 16)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            visibility = if (ColorMatrixStatus.pending.value) View.VISIBLE else View.GONE
            setOnClickListener { onConfirmColorTrial() }
        }
        topRightBar.addView(keepColorBanner)
        topRightBar.addView(circleActionButton(NavIconKind.COLLAPSE, R.string.hud_flagship_cd_collapse) {
            onDismiss()
        }, marginStartLp(8))
        addView(topRightBar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        // 6. Control Tiles Scroll Grid
        tilesContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        tilesScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(tilesContainer)
        }
        buildTileDefinitions()
        addView(tilesScroll)

        // 7. Bottom Status Bar (CoreGovernor Phoenix + wordmark + clock + battery + net speed + Ping)
        bottomStatusBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg(0xCC0C0F16.toInt(), 0x55F5B041, 18)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            isClickable = true
        }
        val botPhoenix = ImageView(context).apply {
            setImageResource(R.drawable.ic_launcher_phoenix_mono)
            setColorFilter(0xFFFFD54F.toInt(), PorterDuff.Mode.SRC_IN)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        bottomStatusBar.addView(botPhoenix, LinearLayout.LayoutParams(dp(16), dp(16)))
        val brandText = TextView(context).apply {
            text = context.getString(R.string.app_name).uppercase()
            textSize = 11f
            letterSpacing = 0.08f
            typeface = boldTypeface
            setTextColor(0xFFEAEFF7.toInt())
            setPadding(dp(6), 0, dp(10), 0)
        }
        bottomStatusBar.addView(brandText)
        bottomClockText = TextView(context).apply {
            text = "--:--"
            textSize = 11f
            typeface = monoTypeface
            setTextColor(0xFFB8C2D1.toInt())
            setPadding(0, 0, dp(10), 0)
        }
        bottomStatusBar.addView(bottomClockText)
        bottomStatusBar.addView(SmallVectorIconView(context, NavIconKind.BATTERY), LinearLayout.LayoutParams(dp(12), dp(12)))
        bottomBatteryText = TextView(context).apply {
            text = "--%"
            textSize = 11f
            typeface = monoTypeface
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(10), 0)
        }
        bottomStatusBar.addView(bottomBatteryText)
        bottomNetText = TextView(context).apply {
            text = "0.00 KB/S"
            textSize = 11f
            typeface = monoTypeface
            setTextColor(0xFFD0D8E4.toInt())
        }
        bottomStatusBar.addView(bottomNetText)
        bottomPingText = TextView(context).apply {
            text = "-- ms"
            textSize = 11f
            typeface = monoTypeface
            setTextColor(0xFF9AA7B5.toInt())
            setPadding(dp(10), 0, 0, 0)
            visibility = View.GONE
        }
        bottomStatusBar.addView(bottomPingText)
        addView(bottomStatusBar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        // 8. Collapsible Left Quick-Tweaks Drawer
        leftDrawerContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg(0xEE12161F.toInt(), 0x88F5B041.toInt(), 16)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isClickable = true
        }
        leftDrawerScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            visibility = View.GONE
            addView(leftDrawerContent)
        }
        buildQuickTweaksDrawer()
        addView(leftDrawerScroll)

        // 9. Inline Preset Selector Popup
        presetPopupList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg(0xF212161F.toInt(), 0xAAF5B041.toInt(), 14)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            isClickable = true
        }
        presetPopupScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            visibility = View.GONE
            addView(presetPopupList)
        }
        rebuildPresetViews()
        addView(presetPopupScroll)
    }

    private fun buildQuickTweaksDrawer() {
        val header = TextView(context).apply {
            text = context.getString(R.string.hud_flagship_tweaks)
            textSize = 12f
            typeface = boldTypeface
            setTextColor(0xFFFFD54F.toInt())
        }
        leftDrawerContent.addView(header)

        // Filter Looks
        leftDrawerContent.addView(drawerSubLabel(R.string.hud_looks))
        val looksRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        fun addLook(res: Int, t: (GameHudConfig) -> GameHudConfig) =
            looksRow.addView(drawerChip(context.getString(res)) { onApplyFilterLook(t) })
        addLook(R.string.hud_look_off) { it.copy(filterTintPct = 0, filterWarmthPct = 0, filterDimPct = 0) }
        addLook(R.string.hud_look_warm) { it.copy(filterTintPct = 0, filterWarmthPct = 40, filterDimPct = 0, filterEnabled = true) }
        addLook(R.string.hud_look_night) { it.copy(filterTintPct = 0, filterWarmthPct = 60, filterDimPct = 25, filterEnabled = true) }
        addLook(R.string.hud_look_cool) { it.copy(filterTintColor = 0xFF2979FF.toInt(), filterTintPct = 12, filterWarmthPct = 0, filterDimPct = 0, filterEnabled = true) }
        addLook(R.string.hud_look_green) { it.copy(filterTintColor = 0xFF00E676.toInt(), filterTintPct = 22, filterWarmthPct = 0, filterDimPct = 10, filterEnabled = true) }
        leftDrawerContent.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(looksRow)
        })

        // Colour Matrix Presets
        leftDrawerContent.addView(drawerSubLabel(R.string.hud_color_presets))
        val colorRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        ColorPresets.all.forEach { cp ->
            colorRow.addView(drawerChip(cp.name) { onApplyColorPreset(cp) })
        }
        leftDrawerContent.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(colorRow)
        })

        // Sliders
        val (wLbl, wBar) = addDrawerSlider(R.string.hud_panel_warmth, 0, 100) { v ->
            onUpdateHudSlider { it.copy(filterWarmthPct = v, filterEnabled = true) }
        }
        drawerWarmthLabel = wLbl; drawerWarmthSlider = wBar

        val (dLbl, dBar) = addDrawerSlider(R.string.hud_panel_dim, 0, 70) { v ->
            onUpdateHudSlider { it.copy(filterDimPct = v, filterEnabled = true) }
        }
        drawerDimLabel = dLbl; drawerDimSlider = dBar

        val (sLbl, sBar) = addDrawerSlider(R.string.hud_panel_size, 6, 60) { v ->
            onUpdateHudSlider { it.copy(crosshairSizeDp = v) }
        }
        drawerSizeLabel = sLbl; drawerSizeSlider = sBar

        // Presets row
        leftDrawerContent.addView(drawerSubLabel(R.string.hud_panel_presets))
        drawerPresetsRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        leftDrawerContent.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(drawerPresetsRow)
        })
    }

    private fun rebuildPresetViews() {
        presetPopupList.removeAllViews()
        val title = TextView(context).apply {
            text = context.getString(R.string.hud_flagship_pick_preset)
            textSize = 11f
            typeface = boldTypeface
            setTextColor(0xFFFFD54F.toInt())
            setPadding(dp(4), dp(2), dp(4), dp(6))
        }
        presetPopupList.addView(title)
        presets.forEach { p ->
            val item = TextView(context).apply {
                text = p.name
                textSize = 12.5f
                typeface = spaceTypeface
                setTextColor(Color.WHITE)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = pillBg(0xFF232834.toInt(), 0x44F5B041, 10)
                setOnClickListener {
                    onSelectPreset(p)
                    togglePresetPopup(false)
                }
            }
            presetPopupList.addView(item, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) })
        }

        drawerPresetsRow?.let { row ->
            row.removeAllViews()
            presets.forEach { p ->
                row.addView(drawerChip(p.name) { onSelectPreset(p) })
            }
        }
    }

    private fun buildTileDefinitions() {
        tileHolders.clear()
        val defs = listOf(
            TileDef(TileIconKind.MODE) { onCycleMode() },
            TileDef(TileIconKind.AFTERBURN) { onToggleAfterburn() },
            TileDef(TileIconKind.REFRESH) { onCycleRefreshHz() },
            TileDef(TileIconKind.ALERTS) { onCycleNotifications() },
            TileDef(TileIconKind.BRIGHTNESS_LOCK) { onToggleBrightnessLock() },
            TileDef(TileIconKind.CLEAN_RAM) {
                ramFlashUntilMs = System.currentTimeMillis() + 900L
                lastConfig?.let { refreshTiles(it) }
                onCleanRam()
            },
            TileDef(TileIconKind.PING) { onTogglePingHud() },
            TileDef(TileIconKind.STATS) { onToggleStatsHud() },
            TileDef(TileIconKind.CROSSHAIR) { onToggleCrosshair() },
            TileDef(TileIconKind.FILTER) { onToggleFilter() },
            TileDef(TileIconKind.COLOUR) { onToggleColour() },
            TileDef(TileIconKind.TOUCH) { onToggleTouchThrough() }
        )
        defs.forEach { d ->
            tileHolders += createTileHolder(d)
        }
    }

    private fun layoutTileGrid(columns: Int) {
        tilesContainer.removeAllViews()
        var idx = 0
        while (idx < tileHolders.size) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            for (c in 0 until columns) {
                if (idx < tileHolders.size) {
                    val holder = tileHolders[idx++]
                    (holder.root.parent as? ViewGroup)?.removeView(holder.root)
                    val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        val m = dp(3)
                        setMargins(m, m, m, m)
                    }
                    row.addView(holder.root, lp)
                } else {
                    row.addView(View(context), LinearLayout.LayoutParams(0, dp(1), 1f))
                }
            }
            tilesContainer.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    private fun createTileHolder(def: TileDef): HudTileHolder {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(2), dp(2), dp(2), dp(4))
            setOnClickListener { def.onClick() }
        }
        val iconFrame = FrameLayout(context).apply {
            background = tileBg(false)
        }
        val iconView = TileVectorIconView(context, def.icon).apply {
            layoutParams = LayoutParams(dp(26), dp(26), Gravity.CENTER)
        }
        iconFrame.addView(iconView)
        box.addView(iconFrame, LinearLayout.LayoutParams(dp(56), dp(52)))

        val label = TextView(context).apply {
            textSize = 10.5f
            typeface = spaceTypeface
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(0xFFD5DCE6.toInt())
            setPadding(0, dp(3), 0, 0)
        }
        box.addView(label, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        return HudTileHolder(box, iconFrame, iconView, label, def.icon)
    }

    private fun refreshTiles(cfg: GovernorConfig) {
        if (tileHolders.size < 12) return
        val hud = cfg.gameHud
        val modeActive = cfg.modeOverride == ModeOverride.FORCE_GAME ||
            (lastActiveMode ?: GovernorMode.GAME) == GovernorMode.GAME
        val modeLabel = when (cfg.modeOverride) {
            ModeOverride.AUTO -> context.getString(R.string.hud_tile_mode)
            ModeOverride.FORCE_GAME -> context.getString(R.string.mode_game)
            ModeOverride.FORCE_NORMAL -> context.getString(R.string.mode_normal)
        }
        setTileState(0, modeActive, modeLabel)
        setTileState(1, cfg.afterburn.enabled, context.getString(R.string.hud_tile_afterburn))

        val refreshActive = cfg.adaptiveRefreshEnabled && supportedRefreshRates.size >= 2
        val refreshLabel = when {
            !cfg.adaptiveRefreshEnabled -> context.getString(R.string.hud_tile_refresh_auto)
            cfg.adaptiveActiveHz > 0 && cfg.adaptiveIdleHz == cfg.adaptiveActiveHz -> "${cfg.adaptiveActiveHz}Hz"
            else -> context.getString(R.string.hud_tile_refresh)
        }
        setTileState(2, refreshActive, refreshLabel, enabled = supportedRefreshRates.size >= 2)

        val notifActive = hud.notifSuppressMode != GameNotificationMode.OFF
        val notifLabel = when (hud.notifSuppressMode) {
            GameNotificationMode.OFF -> context.getString(R.string.hud_tile_notif_off)
            GameNotificationMode.DND -> context.getString(R.string.hud_tile_notif_dnd)
            GameNotificationMode.HEADS_UP_ONLY -> context.getString(R.string.hud_tile_notif_headsup)
        }
        setTileState(3, notifActive, notifLabel)
        setTileState(4, hud.brightnessLockEnabled, context.getString(R.string.hud_tile_bright_lock))
        setTileState(5, System.currentTimeMillis() < ramFlashUntilMs, context.getString(R.string.hud_tile_clean_ram))
        setTileState(6, cfg.overlayShowPing, context.getString(R.string.hud_tile_ping))
        setTileState(7, cfg.overlayEnabled, context.getString(R.string.hud_tile_stats))
        setTileState(8, hud.crosshairEnabled, context.getString(R.string.hud_tile_crosshair))
        setTileState(9, hud.filterEnabled, context.getString(R.string.hud_tile_filter))
        setTileState(10, hud.color.enabled, context.getString(R.string.hud_tile_colour))
        setTileState(11, hud.touchThrough, context.getString(R.string.hud_tile_touch))
    }

    private fun setTileState(index: Int, active: Boolean, labelText: String, enabled: Boolean = true) {
        val h = tileHolders[index]
        if (h.active != active || h.enabled != enabled) {
            h.active = active
            h.enabled = enabled
            h.boxBg.background = tileBg(active, enabled)
            h.iconView.setActive(active, enabled)
            h.root.alpha = if (enabled) 1f else 0.45f
            h.root.isClickable = enabled
        }
        if (h.label.text?.toString() != labelText) {
            h.label.text = labelText
        }
    }

    private fun toggleTweaksDrawer(open: Boolean) {
        lastDrawerOpen = open
        if (open) togglePresetPopup(false)
        leftDrawerScroll.visibility = if (open) View.VISIBLE else View.GONE
    }

    private fun togglePresetPopup(open: Boolean) {
        lastPresetsOpen = open
        if (open) toggleTweaksDrawer(false)
        presetPopupScroll.visibility = if (open) View.VISIBLE else View.GONE
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wasPortrait = isPortrait
        isPortrait = h > w
        computeWingGeometry(w.toFloat(), h.toFloat())
        layoutTileGrid(if (isPortrait) 3 else 2)
        if (wasPortrait != isPortrait) {
            lastConfig?.let { refreshTiles(it) }
        }
        positionChildren(w, h)
        scheduleReveal()
    }

    private fun computeWingGeometry(w: Float, h: Float) {
        if (isPortrait) {
            rightPanelWidthPx = w.roundToInt()
            wingTopY = dpF(96f)
            wingBotY = h * 0.49f
            val spanH = wingBotY - wingTopY
            wingKneeY = wingTopY + spanH * 0.34f
            leftTopX = w * 0.25f
            leftKneeX = w * 0.36f
            leftBotX = w * 0.16f
            rightTopX = w * 0.75f
            rightKneeX = w * 0.64f
            rightBotX = w * 0.84f
            railHalfW = dpF(10f)
            leftReadoutCenterX = w * 0.145f
            rightReadoutCenterX = w * 0.855f
            readoutBaseY = wingTopY + spanH * 0.23f
            ringCenterY = wingTopY + spanH * 0.39f
            wingLabelY = wingTopY + spanH * 0.50f
        } else {
            rightPanelWidthPx = min(dp(168), (w * 0.22f).roundToInt()).coerceAtLeast(dp(132))
            val contentRightEdge = w - rightPanelWidthPx - dpF(6f)
            wingTopY = 0f
            wingBotY = h
            wingKneeY = h * 0.295f
            leftTopX = w * 0.225f
            leftKneeX = w * 0.345f
            leftBotX = w * 0.135f
            rightTopX = contentRightEdge * 0.91f
            rightKneeX = contentRightEdge * 0.755f
            rightBotX = contentRightEdge * 0.97f
            railHalfW = dpF(12.5f)
            leftReadoutCenterX = w * 0.142f
            rightReadoutCenterX = (rightKneeX + contentRightEdge) * 0.53f
            readoutBaseY = h * 0.255f
            ringCenterY = h * 0.345f
            wingLabelY = h * 0.415f
        }

        // Pre-build wing rail frame paths
        buildChevronTrackPath(leftTrackPath, leftTopX, wingTopY, leftKneeX, wingKneeY, leftBotX, wingBotY, railHalfW)
        buildChevronTrackPath(rightTrackPath, rightTopX, wingTopY, rightKneeX, wingKneeY, rightBotX, wingBotY, railHalfW)

        // Update font sizes once on resize
        val numSize = if (isPortrait) dpF(24f) else min(dpF(31f), h * 0.082f)
        readoutNumPaint.textSize = numSize
        readoutUnitPaint.textSize = numSize * 0.37f
        wingLabelPaint.textSize = numSize * 0.42f
        ringPaintOuter.strokeWidth = dpF(4f)
        ringPaintMid.strokeWidth = dpF(2f)
        ringPaintInner.strokeWidth = dpF(1.4f)
    }

    private fun buildChevronTrackPath(
        out: Path,
        topX: Float, topY: Float,
        kneeX: Float, kneeY: Float,
        botX: Float, botY: Float,
        halfW: Float
    ) {
        out.rewind()
        out.moveTo(topX - halfW, topY)
        out.lineTo(kneeX - halfW, kneeY)
        out.lineTo(botX - halfW, botY)
        out.lineTo(botX + halfW, botY)
        out.lineTo(kneeX + halfW, kneeY)
        out.lineTo(topX + halfW, topY)
        out.close()
    }

    private fun positionChildren(w: Int, h: Int) {
        val safeTop = dp(12)
        val safeSide = dp(14)

        (topLeftBar.layoutParams as LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = safeSide; topMargin = safeTop
        }
        (topRightBar.layoutParams as LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.END
            rightMargin = safeSide; topMargin = safeTop
        }
        (topCenterPill.layoutParams as LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = if (isPortrait) dp(56) else safeTop
        }
        (tweaksTogglePill.layoutParams as LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = safeSide
            topMargin = if (isPortrait) dp(56) else dp(58)
        }

        val hexW = if (isPortrait) dp(96) else dp(116)
        val hexH = if (isPortrait) dp(28) else dp(32)
        val hexY = (wingLabelY + dpF(10f)).roundToInt()
        leftHexPill.layoutParams = LayoutParams(hexW, hexH).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = (leftReadoutCenterX - hexW / 2f).roundToInt().coerceAtLeast(dp(6))
            topMargin = hexY
        }
        rightHexPill.layoutParams = LayoutParams(hexW, hexH).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = (rightReadoutCenterX - hexW / 2f).roundToInt().coerceAtMost(w - hexW - dp(6))
            topMargin = hexY
        }

        // Brightness & Media Volume Sliders
        val sliderW = dp(38)
        val sliderTop = hexY + hexH + dp(10)
        val sliderBotLimit = if (isPortrait) (wingBotY.roundToInt() - dp(4)) else (h - dp(48))
        val sliderH = (sliderBotLimit - sliderTop).coerceIn(dp(64), dp(148))
        val brightX = if (isPortrait) (leftReadoutCenterX - sliderW / 2f).roundToInt() else (w * 0.11f - sliderW / 2f).roundToInt()
        val volX = if (isPortrait) (rightReadoutCenterX - sliderW / 2f).roundToInt() else (rightReadoutCenterX + dpF(26f) - sliderW / 2f).roundToInt()

        brightnessSlider.layoutParams = LayoutParams(sliderW, sliderH).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = brightX.coerceIn(dp(6), w - sliderW - dp(6))
            topMargin = sliderTop
        }
        volumeSlider.layoutParams = LayoutParams(sliderW, sliderH).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = volX.coerceIn(dp(6), w - sliderW - dp(6))
            topMargin = sliderTop
        }

        // Tile Grid placement
        if (isPortrait) {
            val gridTop = (wingBotY + dpF(8f)).roundToInt()
            val gridH = (h - dp(50) - gridTop).coerceAtLeast(dp(80))
            tilesScroll.layoutParams = LayoutParams(w - dp(24), gridH).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = gridTop
            }
        } else {
            val gridTop = dp(58)
            val gridH = (h - dp(52) - gridTop).coerceAtLeast(dp(80))
            tilesScroll.layoutParams = LayoutParams(rightPanelWidthPx, gridH).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = gridTop
                rightMargin = dp(8)
            }
        }

        // Bottom status strip
        (bottomStatusBar.layoutParams as LayoutParams).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(8)
        }

        // Collapsible left drawer & preset popup
        val drawerW = min(dp(260), (w * 0.68f).roundToInt())
        val drawerH = (h - dp(120)).coerceAtLeast(dp(120))
        leftDrawerScroll.layoutParams = LayoutParams(drawerW, min(drawerH, dp(290))).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = safeSide
            topMargin = if (isPortrait) dp(96) else dp(98)
        }

        val popW = min(dp(190), w - dp(24))
        presetPopupScroll.layoutParams = LayoutParams(popW, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = (leftReadoutCenterX - popW / 2f).roundToInt().coerceIn(dp(8), w - popW - dp(8))
            topMargin = (hexY + hexH + dp(6)).coerceAtMost(h - dp(160))
        }
    }

    override fun onDraw(canvas: Canvas) {
        val p = introP
        if (p >= 1f) {
            drawBody(canvas, 0f)
        } else {
            val e = easeOut(p)
            val layer = canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (255f * (e * 1.5f).coerceIn(0f, 1f)).toInt())
            drawBody(canvas, introDistPx() * (1f - e))
            canvas.restoreToCount(layer)
        }
        super.onDraw(canvas)
    }

    /** [slide] = how far (px) the CPU wing is off to the left and the GPU wing off to the right. */
    private fun drawBody(canvas: Canvas, slide: Float) {
        // 1. Dark transparent scrim
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        // 2 + 3. Left: CPU chevron wing + readout
        canvas.save()
        canvas.translate(-slide, 0f)
        drawChevronWing(canvas, leftTrackPath, leftTopX, wingTopY, leftKneeX, wingKneeY, leftBotX, wingBotY, cpuActiveSegs)
        drawWingReadout(canvas, leftReadoutCenterX, cpuGhzStr, cpuUnitStr, "CPU")
        canvas.restore()

        // Right: GPU chevron wing + readout
        canvas.save()
        canvas.translate(slide, 0f)
        drawChevronWing(canvas, rightTrackPath, rightTopX, wingTopY, rightKneeX, wingKneeY, rightBotX, wingBotY, gpuActiveSegs)
        drawWingReadout(canvas, rightReadoutCenterX, gpuMhzStr, gpuUnitStr, "GPU")
        canvas.restore()
    }

    private fun drawChevronWing(
        canvas: Canvas,
        trackPath: Path,
        topX: Float, topY: Float,
        kneeX: Float, kneeY: Float,
        botX: Float, botY: Float,
        activeSegs: Int
    ) {
        canvas.drawPath(trackPath, trackBgPaint)
        canvas.drawPath(trackPath, trackBorderPaint)

        val totalSpan = (botY - topY).coerceAtLeast(1f)
        val segMarginY = dpF(2.5f)
        val segH = (totalSpan / CHEVRON_SEGMENTS) - segMarginY * 2f
        if (segH <= 1f) return
        val innerHalf = railHalfW - dpF(3.5f)

        for (i in 0 until CHEVRON_SEGMENTS) {
            val y0 = topY + i * (totalSpan / CHEVRON_SEGMENTS) + segMarginY
            val y1 = y0 + segH
            val cx0 = chevronCenterX(y0, topX, topY, kneeX, kneeY, botX, botY)
            val cx1 = chevronCenterX(y1, topX, topY, kneeX, kneeY, botX, botY)

            workPath.rewind()
            workPath.moveTo(cx0 - innerHalf, y0)
            workPath.lineTo(cx0 + innerHalf, y0)
            workPath.lineTo(cx1 + innerHalf, y1)
            workPath.lineTo(cx1 - innerHalf, y1)
            workPath.close()

            val lit = i < activeSegs
            if (lit) {
                val frac = i / max(1, CHEVRON_SEGMENTS - 1).toFloat()
                segPaint.color = interpolateGoldOrange(frac)
                canvas.drawPath(workPath, segGlowPaint)
            } else {
                segPaint.color = 0xFF282D36.toInt()
            }
            canvas.drawPath(workPath, segPaint)
        }
    }

    private fun chevronCenterX(
        y: Float,
        topX: Float, topY: Float,
        kneeX: Float, kneeY: Float,
        botX: Float, botY: Float
    ): Float {
        return if (y <= kneeY) {
            val t = ((y - topY) / (kneeY - topY).coerceAtLeast(1f)).coerceIn(0f, 1f)
            topX + (kneeX - topX) * t
        } else {
            val t = ((y - kneeY) / (botY - kneeY).coerceAtLeast(1f)).coerceIn(0f, 1f)
            kneeX + (botX - kneeX) * t
        }
    }

    private fun interpolateGoldOrange(frac: Float): Int {
        // 0.0 (top) = bright yellow #FFF06A -> 0.5 = amber #FF9E1A -> 1.0 (bottom) = deep orange #FF5E1A
        val t = frac.coerceIn(0f, 1f)
        val r = 255
        val g = (240 - t * 146).roundToInt().coerceIn(80, 255)
        val b = (106 - t * 90).roundToInt().coerceIn(10, 140)
        return Color.argb(245, r, g, b)
    }

    private fun drawWingReadout(
        canvas: Canvas,
        centerX: Float,
        valueStr: String,
        unitStr: String,
        titleStr: String
    ) {
        canvas.drawText(valueStr, centerX, readoutBaseY, readoutNumPaint)
        canvas.drawText(unitStr, centerX, readoutBaseY + readoutUnitPaint.textSize * 1.15f, readoutUnitPaint)

        // Glowing golden elliptical vortex rings
        val rxOuter = dpF(if (isPortrait) 38f else 48f)
        val ryOuter = dpF(if (isPortrait) 10f else 12.5f)
        ovalRect.set(centerX - rxOuter, ringCenterY - ryOuter, centerX + rxOuter, ringCenterY + ryOuter)
        canvas.drawOval(ovalRect, ringAuraPaint)
        canvas.drawOval(ovalRect, ringPaintOuter)

        ovalRect.set(
            centerX - rxOuter * 0.72f,
            ringCenterY - ryOuter * 0.72f - dpF(2f),
            centerX + rxOuter * 0.72f,
            ringCenterY + ryOuter * 0.72f - dpF(2f)
        )
        canvas.drawOval(ovalRect, ringPaintMid)

        ovalRect.set(
            centerX - rxOuter * 0.44f,
            ringCenterY - ryOuter * 0.46f - dpF(4f),
            centerX + rxOuter * 0.44f,
            ringCenterY + ryOuter * 0.46f - dpF(4f)
        )
        canvas.drawOval(ovalRect, ringPaintInner)

        canvas.drawText(titleStr, centerX, wingLabelY, wingLabelPaint)
    }

    private fun pingColorFor(tier: PingColorTier): Int = when (tier) {
        PingColorTier.GOOD -> 0xFF69F0AE.toInt()
        PingColorTier.WARN -> 0xFFFFD54F.toInt()
        PingColorTier.HIGH -> 0xFFFF5252.toInt()
        PingColorTier.UNKNOWN -> 0xFF9AA7B5.toInt()
    }

    private fun circleActionButton(kind: NavIconKind, cdRes: Int, onClick: () -> Unit): FrameLayout {
        val btn = FrameLayout(context).apply {
            background = circleBg(0xD932363F.toInt(), 0x44FFFFFF)
            contentDescription = context.getString(cdRes)
            setOnClickListener { onClick() }
        }
        btn.addView(SmallVectorIconView(context, kind), LayoutParams(dp(18), dp(18), Gravity.CENTER))
        btn.layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        return btn
    }

    private fun marginStartLp(startDp: Int) = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
        marginStart = dp(startDp)
    }

    private fun circleBg(fill: Int, stroke: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        setStroke(dp(1), stroke)
    }

    private fun pillBg(fill: Int, stroke: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dpF(radiusDp.toFloat())
        setStroke(dp(1), stroke)
    }

    private fun tileBg(active: Boolean, enabled: Boolean = true) = GradientDrawable().apply {
        cornerRadius = dpF(13f)
        if (active && enabled) {
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(0xFFE59D18.toInt(), 0xFFB87008.toInt())
            setStroke(dp(1), 0xFFFFE082.toInt())
        } else {
            setColor(0xFF282B33.toInt())
            setStroke(dp(1), 0x33FFFFFF)
        }
    }

    private fun drawerSubLabel(res: Int) = TextView(context).apply {
        text = context.getString(res)
        textSize = 11f
        typeface = boldTypeface
        setTextColor(0xFFB4BFCF.toInt())
        setPadding(0, dp(8), 0, dp(4))
    }

    private fun drawerChip(label: String, onClick: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 11.5f
        typeface = spaceTypeface
        setTextColor(Color.WHITE)
        background = pillBg(0xFF232834.toInt(), 0x44F5B041, 12)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(6)
        }
        setOnClickListener { onClick() }
    }

    private fun addDrawerSlider(res: Int, min: Int, max: Int, onChange: (Int) -> Unit): Pair<TextView, SeekBar> {
        val lbl = TextView(context).apply {
            text = context.getString(res)
            textSize = 11f
            setTextColor(0xFFD0D8E4.toInt())
            setPadding(0, dp(6), 0, 0)
        }
        val bar = SeekBar(context).apply {
            this.max = max - min
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = p + min
                    lbl.text = "${context.getString(res)}  $v"
                    onChange(v)
                }
                override fun onStartTrackingTouch(s: SeekBar?) { draggingHudSlider = true }
                override fun onStopTrackingTouch(s: SeekBar?) { draggingHudSlider = false }
            })
        }
        leftDrawerContent.addView(lbl)
        leftDrawerContent.addView(bar)
        return lbl to bar
    }

    private enum class NavIconKind {
        HOME, EDIT, TUNING, COLLAPSE, SLIDERS, GRID, BATTERY, CLOCK
    }

    private enum class SegmentIconKind {
        SUN, VOLUME
    }

    private enum class TileIconKind {
        MODE, AFTERBURN, REFRESH, ALERTS, BRIGHTNESS_LOCK, CLEAN_RAM,
        PING, STATS, CROSSHAIR, FILTER, COLOUR, TOUCH
    }

    private data class TileDef(val icon: TileIconKind, val onClick: () -> Unit)

    private class HudTileHolder(
        val root: LinearLayout,
        val boxBg: FrameLayout,
        val iconView: TileVectorIconView,
        val label: TextView,
        val kind: TileIconKind,
        var active: Boolean = false,
        var enabled: Boolean = true
    )

    /** Gold-outlined hexagon-ended selector pill with small downward arrow. */
    private inner class HexPillView(ctx: Context) : View(ctx) {
        private var labelText = ""
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6151922.toInt() }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.4f)
            color = 0xFFF5B041.toInt()
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = boldTypeface
            textSize = dpF(11.5f)
        }
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.5f)
            strokeCap = Paint.Cap.ROUND
            color = 0xFFE6EDF7.toInt()
        }
        private val hexPath = Path()
        private val arrowPath = Path()

        fun setLabel(text: String) {
            if (labelText == text) return
            labelText = text
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val fw = w.toFloat()
            val fh = h.toFloat()
            val cut = dpF(9f).coerceAtMost(fw * 0.2f)
            val pad = dpF(1.5f)
            val pillH = fh - dpF(7f)
            hexPath.rewind()
            hexPath.moveTo(pad + cut, pad)
            hexPath.lineTo(fw - pad - cut, pad)
            hexPath.lineTo(fw - pad, pillH * 0.5f)
            hexPath.lineTo(fw - pad - cut, pillH - pad)
            hexPath.lineTo(pad + cut, pillH - pad)
            hexPath.lineTo(pad, pillH * 0.5f)
            hexPath.close()

            val ay = pillH + dpF(1.5f)
            val cx = fw * 0.5f
            arrowPath.rewind()
            arrowPath.moveTo(cx - dpF(4.5f), ay)
            arrowPath.lineTo(cx, ay + dpF(4f))
            arrowPath.lineTo(cx + dpF(4.5f), ay)
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawPath(hexPath, fillPaint)
            canvas.drawPath(hexPath, strokePaint)
            val fm = textPaint.fontMetrics
            val pillMidY = (height - dpF(7f)) * 0.5f
            val baseY = pillMidY - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(labelText, width * 0.5f, baseY, textPaint)
            canvas.drawPath(arrowPath, arrowPaint)
        }
    }

    /** Draggable vertical 16-segment wedge slider with crisp Sun or Speaker icon at the bottom. */
    private inner class SegmentSliderView(
        ctx: Context,
        private val iconKind: SegmentIconKind
    ) : View(ctx) {
        var onValuePreview: ((Int) -> Unit)? = null
        var onValueCommit: ((Int) -> Unit)? = null

        private var percent = 50
        private var lastActiveCount = -1
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFEAEFF7.toInt()
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.5f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFEAEFF7.toInt()
        }
        private val barRect = RectF()
        private val iconPath = Path()

        fun setPercent(pct: Int) {
            val clamped = pct.coerceIn(0, 100)
            val active = FlagshipHudMath.activeSegments(clamped, SLIDER_SEGMENTS)
            if (clamped != percent || active != lastActiveCount) {
                percent = clamped
                lastActiveCount = active
                invalidate()
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val iconZone = dpF(24f)
            val usableH = (height - iconZone).coerceAtLeast(1f)
            val pctFromY = { y: Float ->
                val ratio = 1f - (y / usableH).coerceIn(0f, 1f)
                (ratio * 100f).roundToInt().coerceIn(5, 100)
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val p = pctFromY(event.y)
                    setPercent(p)
                    onValuePreview?.invoke(p)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val p = pctFromY(event.y)
                    if (p != percent) {
                        setPercent(p)
                        onValuePreview?.invoke(p)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    onValueCommit?.invoke(percent)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val iconArea = dpF(22f)
            val barsH = (h - iconArea).coerceAtLeast(dpF(20f))
            val step = barsH / SLIDER_SEGMENTS
            val barH = (step * 0.56f).coerceAtLeast(dpF(2f))
            val activeCount = FlagshipHudMath.activeSegments(percent, SLIDER_SEGMENTS)

            for (i in 0 until SLIDER_SEGMENTS) {
                val fracFromTop = i / max(1, SLIDER_SEGMENTS - 1).toFloat()
                // Taper width cleanly from top (wider) to bottom (narrower), matching screenshot wedge!
                val halfW = (w * 0.44f) * (1f - fracFromTop * 0.62f)
                val y = i * step + (step - barH) * 0.5f
                val isLit = (SLIDER_SEGMENTS - 1 - i) < activeCount
                barPaint.color = if (isLit) 0xFFF3F6FA.toInt() else 0x55474E5A
                barRect.set(w * 0.5f - halfW, y, w * 0.5f + halfW, y + barH)
                canvas.drawRoundRect(barRect, dpF(1f), dpF(1f), barPaint)
            }

            // Icon centered at bottom
            val cx = w * 0.5f
            val cy = h - dpF(9f)
            if (iconKind == SegmentIconKind.SUN) {
                val r = dpF(3.2f)
                canvas.drawCircle(cx, cy, r, iconFillPaint)
                val rayIn = dpF(5.2f)
                val rayOut = dpF(7.4f)
                for (k in 0 until 8) {
                    val ang = (k * Math.PI / 4.0)
                    val cosA = kotlin.math.cos(ang).toFloat()
                    val sinA = kotlin.math.sin(ang).toFloat()
                    canvas.drawLine(cx + cosA * rayIn, cy + sinA * rayIn, cx + cosA * rayOut, cy + sinA * rayOut, iconPaint)
                }
            } else {
                iconPath.rewind()
                iconPath.moveTo(cx - dpF(5.5f), cy - dpF(2.5f))
                iconPath.lineTo(cx - dpF(2.5f), cy - dpF(2.5f))
                iconPath.lineTo(cx + dpF(1.5f), cy - dpF(5.5f))
                iconPath.lineTo(cx + dpF(1.5f), cy + dpF(5.5f))
                iconPath.lineTo(cx - dpF(2.5f), cy + dpF(2.5f))
                iconPath.lineTo(cx - dpF(5.5f), cy + dpF(2.5f))
                iconPath.close()
                canvas.drawPath(iconPath, iconFillPaint)
                barRect.set(cx + dpF(1f), cy - dpF(4f), cx + dpF(5.5f), cy + dpF(4f))
                canvas.drawArc(barRect, -45f, 90f, false, iconPaint)
            }
        }
    }

    /** Crisp custom vector icons for top/bottom bar elements (zero bitmap loading overhead). */
    private inner class SmallVectorIconView(
        ctx: Context,
        private val kind: NavIconKind
    ) : View(ctx) {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.6f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val path = Path()
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w * 0.5f
            val cy = h * 0.5f
            val u = min(w, h) * 0.1f
            when (kind) {
                NavIconKind.HOME -> {
                    path.rewind()
                    path.moveTo(cx, cy - 3.6f * u)
                    path.lineTo(cx - 3.8f * u, cy - 0.2f * u)
                    path.lineTo(cx - 2.6f * u, cy - 0.2f * u)
                    path.lineTo(cx - 2.6f * u, cy + 3.4f * u)
                    path.lineTo(cx + 2.6f * u, cy + 3.4f * u)
                    path.lineTo(cx + 2.6f * u, cy - 0.2f * u)
                    path.lineTo(cx + 3.8f * u, cy - 0.2f * u)
                    path.close()
                    canvas.drawPath(path, stroke)
                }
                NavIconKind.EDIT -> {
                    path.rewind()
                    path.moveTo(cx - 3.2f * u, cy + 3.2f * u)
                    path.lineTo(cx - 2.5f * u, cy + 0.8f * u)
                    path.lineTo(cx + 2.0f * u, cy - 3.4f * u)
                    path.lineTo(cx + 3.5f * u, cy - 1.9f * u)
                    path.lineTo(cx - 1.0f * u, cy + 2.5f * u)
                    path.close()
                    canvas.drawPath(path, stroke)
                }
                NavIconKind.TUNING -> {
                    path.rewind()
                    for (k in 0 until 6) {
                        val a = k * Math.PI / 3.0
                        val px = cx + (3.6f * u * kotlin.math.cos(a)).toFloat()
                        val py = cy + (3.6f * u * kotlin.math.sin(a)).toFloat()
                        if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    path.close()
                    canvas.drawPath(path, stroke)
                    canvas.drawCircle(cx, cy, 1.4f * u, stroke)
                }
                NavIconKind.COLLAPSE -> {
                    path.rewind()
                    path.moveTo(cx - 3.0f * u, cy - 1.4f * u)
                    path.lineTo(cx, cy + 1.8f * u)
                    path.lineTo(cx + 3.0f * u, cy - 1.4f * u)
                    canvas.drawPath(path, stroke)
                }
                NavIconKind.SLIDERS -> {
                    canvas.drawLine(cx - 3.6f * u, cy - 2.4f * u, cx + 3.6f * u, cy - 2.4f * u, stroke)
                    canvas.drawLine(cx - 3.6f * u, cy, cx + 3.6f * u, cy, stroke)
                    canvas.drawLine(cx - 3.6f * u, cy + 2.4f * u, cx + 3.6f * u, cy + 2.4f * u, stroke)
                    canvas.drawCircle(cx - 1.4f * u, cy - 2.4f * u, 1.1f * u, fill)
                    canvas.drawCircle(cx + 1.4f * u, cy, 1.1f * u, fill)
                }
                NavIconKind.GRID -> {
                    val s = 1.6f * u
                    rect.set(cx - 3.2f * u, cy - 3.2f * u, cx - 3.2f * u + s * 1.6f, cy - 3.2f * u + s * 1.6f)
                    canvas.drawRect(rect, fill)
                    rect.set(cx + 0.6f * u, cy - 3.2f * u, cx + 3.2f * u, cy - 3.2f * u + s * 1.6f)
                    canvas.drawRect(rect, fill)
                    rect.set(cx - 3.2f * u, cy + 0.6f * u, cx - 3.2f * u + s * 1.6f, cy + 3.2f * u)
                    canvas.drawRect(rect, fill)
                    rect.set(cx + 0.6f * u, cy + 0.6f * u, cx + 3.2f * u, cy + 3.2f * u)
                    canvas.drawRect(rect, fill)
                }
                NavIconKind.BATTERY -> {
                    rect.set(cx - 2.6f * u, cy - 3.4f * u, cx + 2.6f * u, cy + 3.6f * u)
                    canvas.drawRoundRect(rect, u * 0.6f, u * 0.6f, stroke)
                    rect.set(cx - 1.2f * u, cy - 4.4f * u, cx + 1.2f * u, cy - 3.4f * u)
                    canvas.drawRect(rect, fill)
                }
                NavIconKind.CLOCK -> {
                    canvas.drawCircle(cx, cy, 3.4f * u, stroke)
                    canvas.drawLine(cx, cy, cx, cy - 1.8f * u, stroke)
                    canvas.drawLine(cx, cy, cx + 1.5f * u, cy + 0.8f * u, stroke)
                }
            }
        }
    }

    /** Clean vector icon inside each rounded-square Flagship control tile. */
    private inner class TileVectorIconView(
        ctx: Context,
        private val kind: TileIconKind
    ) : View(ctx) {
        private var isActive = false
        private var isEnabled = true
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.8f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = 0xFFEAEFF7.toInt()
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEAEFF7.toInt() }
        private val path = Path()
        private val rect = RectF()

        fun setActive(active: Boolean, enabled: Boolean) {
            if (isActive == active && isEnabled == enabled) return
            isActive = active
            isEnabled = enabled
            val col = when {
                !enabled -> 0xFF7D8594.toInt()
                active -> Color.WHITE
                else -> 0xFFE2E8F2.toInt()
            }
            stroke.color = col
            fill.color = col
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w * 0.5f
            val cy = h * 0.5f
            val u = min(w, h) * 0.1f

            when (kind) {
                TileIconKind.MODE -> {
                    rect.set(cx - 3.4f * u, cy - 3.4f * u, cx + 3.4f * u, cy + 3.4f * u)
                    canvas.drawArc(rect, -210f, 240f, false, stroke)
                    canvas.drawLine(cx, cy, cx + 2.2f * u, cy - 2.0f * u, stroke)
                    canvas.drawCircle(cx, cy, 1.0f * u, fill)
                }
                TileIconKind.AFTERBURN -> {
                    path.rewind()
                    path.moveTo(cx + 0.8f * u, cy - 4.0f * u)
                    path.lineTo(cx - 2.6f * u, cy + 0.4f * u)
                    path.lineTo(cx + 0.1f * u, cy + 0.4f * u)
                    path.lineTo(cx - 0.8f * u, cy + 4.0f * u)
                    path.lineTo(cx + 2.6f * u, cy - 0.4f * u)
                    path.lineTo(cx - 0.1f * u, cy - 0.4f * u)
                    path.close()
                    canvas.drawPath(path, fill)
                }
                TileIconKind.REFRESH -> {
                    rect.set(cx - 3.4f * u, cy - 2.6f * u, cx + 3.4f * u, cy + 2.6f * u)
                    canvas.drawRoundRect(rect, 1.0f * u, 1.0f * u, stroke)
                    canvas.drawLine(cx - 1.8f * u, cy - 1.0f * u, cx - 1.8f * u, cy + 1.0f * u, stroke)
                    canvas.drawLine(cx + 1.8f * u, cy - 1.0f * u, cx + 1.8f * u, cy + 1.0f * u, stroke)
                    canvas.drawLine(cx - 1.8f * u, cy, cx + 1.8f * u, cy, stroke)
                }
                TileIconKind.ALERTS -> {
                    path.rewind()
                    path.moveTo(cx - 2.8f * u, cy + 1.8f * u)
                    path.lineTo(cx - 2.4f * u, cy - 1.6f * u)
                    path.quadTo(cx, cy - 4.2f * u, cx + 2.4f * u, cy - 1.6f * u)
                    path.lineTo(cx + 2.8f * u, cy + 1.8f * u)
                    path.close()
                    canvas.drawPath(path, stroke)
                    canvas.drawCircle(cx, cy + 3.0f * u, 0.8f * u, fill)
                    if (isActive) {
                        canvas.drawLine(cx - 3.4f * u, cy - 3.4f * u, cx + 3.4f * u, cy + 3.4f * u, stroke)
                    }
                }
                TileIconKind.BRIGHTNESS_LOCK -> {
                    canvas.drawCircle(cx, cy, 1.8f * u, fill)
                    for (k in 0 until 8) {
                        val a = k * Math.PI / 4.0
                        val ca = kotlin.math.cos(a).toFloat()
                        val sa = kotlin.math.sin(a).toFloat()
                        canvas.drawLine(cx + ca * 2.8f * u, cy + sa * 2.8f * u, cx + ca * 3.9f * u, cy + sa * 3.9f * u, stroke)
                    }
                }
                TileIconKind.CLEAN_RAM -> {
                    path.rewind()
                    path.moveTo(cx, cy - 4.0f * u)
                    path.lineTo(cx + 2.6f * u, cy - 0.6f * u)
                    path.lineTo(cx + 1.6f * u, cy + 2.4f * u)
                    path.lineTo(cx - 1.6f * u, cy + 2.4f * u)
                    path.lineTo(cx - 2.6f * u, cy - 0.6f * u)
                    path.close()
                    canvas.drawPath(path, stroke)
                    canvas.drawLine(cx - 1.2f * u, cy + 3.8f * u, cx - 1.2f * u, cy + 2.6f * u, stroke)
                    canvas.drawLine(cx + 1.2f * u, cy + 3.8f * u, cx + 1.2f * u, cy + 2.6f * u, stroke)
                }
                TileIconKind.PING -> {
                    canvas.drawCircle(cx, cy + 2.5f * u, 0.9f * u, fill)
                    rect.set(cx - 2.2f * u, cy + 0.2f * u, cx + 2.2f * u, cy + 4.4f * u)
                    canvas.drawArc(rect, -135f, 90f, false, stroke)
                    rect.set(cx - 3.8f * u, cy - 1.8f * u, cx + 3.8f * u, cy + 5.8f * u)
                    canvas.drawArc(rect, -135f, 90f, false, stroke)
                }
                TileIconKind.STATS -> {
                    rect.set(cx - 3.6f * u, cy - 2.8f * u, cx + 3.6f * u, cy + 2.8f * u)
                    canvas.drawRoundRect(rect, 0.9f * u, 0.9f * u, stroke)
                    path.rewind()
                    path.moveTo(cx - 2.6f * u, cy)
                    path.lineTo(cx - 1.0f * u, cy)
                    path.lineTo(cx - 0.2f * u, cy - 1.6f * u)
                    path.lineTo(cx + 0.8f * u, cy + 1.6f * u)
                    path.lineTo(cx + 1.6f * u, cy)
                    path.lineTo(cx + 2.6f * u, cy)
                    canvas.drawPath(path, stroke)
                }
                TileIconKind.CROSSHAIR -> {
                    canvas.drawCircle(cx, cy, 2.5f * u, stroke)
                    canvas.drawLine(cx - 4.0f * u, cy, cx - 1.4f * u, cy, stroke)
                    canvas.drawLine(cx + 1.4f * u, cy, cx + 4.0f * u, cy, stroke)
                    canvas.drawLine(cx, cy - 4.0f * u, cx, cy - 1.4f * u, stroke)
                    canvas.drawLine(cx, cy + 1.4f * u, cx, cy + 4.0f * u, stroke)
                }
                TileIconKind.FILTER -> {
                    canvas.drawCircle(cx - 1.3f * u, cy + 0.5f * u, 2.2f * u, stroke)
                    canvas.drawCircle(cx + 1.3f * u, cy + 0.5f * u, 2.2f * u, stroke)
                    canvas.drawCircle(cx, cy - 1.6f * u, 2.2f * u, stroke)
                }
                TileIconKind.COLOUR -> {
                    rect.set(cx - 3.3f * u, cy - 3.3f * u, cx + 3.3f * u, cy + 3.3f * u)
                    canvas.drawOval(rect, stroke)
                    canvas.drawCircle(cx - 1.2f * u, cy - 1.0f * u, 0.7f * u, fill)
                    canvas.drawCircle(cx + 1.3f * u, cy - 0.8f * u, 0.7f * u, fill)
                    canvas.drawCircle(cx + 0.2f * u, cy + 1.5f * u, 0.8f * u, fill)
                }
                TileIconKind.TOUCH -> {
                    canvas.drawCircle(cx, cy - 0.8f * u, 1.4f * u, fill)
                    rect.set(cx - 3.0f * u, cy - 3.8f * u, cx + 3.0f * u, cy + 2.2f * u)
                    canvas.drawArc(rect, -160f, 140f, false, stroke)
                    canvas.drawLine(cx, cy - 0.8f * u, cx, cy + 3.8f * u, stroke)
                }
            }
        }
    }

    companion object {
        private const val CHEVRON_SEGMENTS = 20
        private const val SLIDER_SEGMENTS = 16
    }
}

private const val REVEAL_STABLE_FRAMES = 4
private const val INTRO_MS = 460L
