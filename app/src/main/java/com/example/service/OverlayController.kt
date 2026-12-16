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
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import com.example.R
import com.example.data.LocaleHelper
import com.example.governor.GovernorEngine
import com.example.model.BatteryState
import com.example.model.GovernorConfig
import com.example.model.LogLevel
import com.example.model.GovernorMode
import com.example.model.AfterburnState
import com.example.model.overlayActiveBgOpacityPct
import com.example.model.overlayCompactScaleFor
import com.example.model.overlayDetailedScaleFor
import com.example.model.overlayExpandedScaleFor
import com.example.model.overlayPosPm
import com.example.model.withOverlayPosPm
import com.example.model.TelemetryState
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
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class OverlayStyle {
    COMPACT,
    EXPANDED,
    DETAILED
}

/** v3.8.1: the overlay redraws at most this often (it used to be once per second). */
private const val OVERLAY_REFRESH_MS = 150L
private const val SPARKLINE_SAMPLE_INTERVAL_MS = 500L

/** v4.6.5: cyan used for the launch boost indicator (bolt and rim) on every overlay style. */
private const val LAUNCH_BOOST_COLOR = 0xFF40C4FF.toInt()

/** v4.7.1: minimum time the launch boost indicator stays visible. */
private const val LAUNCH_BOOST_MIN_SHOWN_MS = 2500L

object OverlaySizing {
    const val MIN_SCALE_PCT = 25
    const val MAX_SCALE_PCT = 200
    const val DEFAULT_DETAILED_ROW_COUNT = 13

    fun defaultDetailedRowCount(showCpuGpuTemps: Boolean = false, extraRows: Int = 0): Int =
        (if (showCpuGpuTemps) DEFAULT_DETAILED_ROW_COUNT + 2 else DEFAULT_DETAILED_ROW_COUNT) + extraRows

    fun detailedRowCount(
        clusterCount: Int,
        totalCoreCount: Int,
        showCpuGpuTemps: Boolean,
        extraRows: Int = 0
    ): Int =
        if (clusterCount > 0) (if (showCpuGpuTemps) 5 else 3) + extraRows + clusterCount + totalCoreCount
        else defaultDetailedRowCount(showCpuGpuTemps, extraRows)

    fun formatTempDeg(tempC: Float): String =
        if (tempC >= 0f && tempC.isFinite()) "${tempC.roundToInt()}°" else "--"

    data class OverlayStrings(
        val tempLabel: String = "TEMP",
        val powerLabel: String = "POWER",
        val pwrShortLabel: String = "PWR",
        val chgLabel: String = "CHG",
        val plugLabel: String = "PLUG 0.0",
        val wattsLabel: String = "watts",
        val fullLabel: String = "full",
        val ofHzFormat: String = "of %1\$dHz",
        val naLabel: String = "n/a",
        val socLabel: String = "SoC",
        val ramLabel: String = "RAM",
        val batLabel: String = "BAT",
        val pingLabel: String = "PING",
        val onePctLowFormat: String = "1%%L %1\$s"
    ) {
        fun formatOfHz(hz: Int): String = String.format(Locale.US, ofHzFormat, hz)
        fun formatOnePctLow(fpsText: String): String = String.format(Locale.US, onePctLowFormat, fpsText)

        companion object {
            fun fromContext(context: Context): OverlayStrings {
                return OverlayStrings(
                    tempLabel = context.getString(R.string.overlay_temp),
                    powerLabel = context.getString(R.string.overlay_power),
                    pwrShortLabel = context.getString(R.string.overlay_pwr_short),
                    chgLabel = context.getString(R.string.overlay_chg),
                    plugLabel = context.getString(R.string.overlay_plug),
                    wattsLabel = context.getString(R.string.overlay_watts),
                    fullLabel = context.getString(R.string.overlay_full),
                    ofHzFormat = context.getString(R.string.overlay_of_hz),
                    naLabel = context.getString(R.string.common_na),
                    socLabel = context.getString(R.string.overlay_soc),
                    ramLabel = context.getString(R.string.overlay_ram),
                    batLabel = context.getString(R.string.overlay_bat),
                    pingLabel = context.getString(R.string.overlay_ping),
                    onePctLowFormat = context.getString(R.string.overlay_one_pct_low)
                )
            }
        }
    }

    private val measureLock = Any()
    private val compactLabelPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    }
    private val compactTextPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    }
    private val ringLabelPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    }
    private val ringSubPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    }
    private val detailedTextPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    }
    private val detailedBoldPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
    }

    /** Pure: orders the physical sides as (width, height) for the given orientation. */
    fun orderScreenSides(sideA: Int, sideB: Int, landscape: Boolean): Pair<Int, Int> {
        val longSide = max(sideA, sideB)
        val shortSide = min(sideA, sideB)
        return if (landscape) longSide to shortSide else shortSide to longSide
    }

    /**
     * Single source of truth for the overlay's screen size and orientation. Display.rotation can lag
     * or be wrong on some builds (GSI), so the orientation comes from the system configuration, the
     * same value the Compose UI uses, and only the rotation-independent long/short sides come from
     * the display. Use the second value of this pair's ordering as "landscape = width > height".
     */
    fun getScreenSizePx(windowManager: WindowManager): Pair<Int, Int> {
        @Suppress("DEPRECATION")
        val display = windowManager.defaultDisplay
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(dm)
        val landscape = when (android.content.res.Resources.getSystem().configuration.orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> true
            Configuration.ORIENTATION_PORTRAIT -> false
            else -> display.rotation == Surface.ROTATION_90 || display.rotation == Surface.ROTATION_270
        }
        return orderScreenSides(dm.widthPixels, dm.heightPixels, landscape)
    }

    fun measureNaturalSizeAtScaleOne(
        density: Float,
        style: OverlayStyle,
        detailedRowCount: Int? = null,
        extraRightColWidthAt1: Float = 0f,
        strings: OverlayStrings = OverlayStrings(),
        textScalePct: Int = 100,
        showCpuGpuTemps: Boolean = false,
        showPing: Boolean = false,
        showRam: Boolean = false,
        showBattery: Boolean = false,
        showFpsSparkline: Boolean = false
    ): Pair<Float, Float> {
        val d = density.coerceAtLeast(0.5f)
        val tm = textScalePct.coerceIn(70, 160) / 100f
        val extraDetailedRows = (if (showBattery) 1 else 0) + (if (showRam) 1 else 0) + (if (showPing) 1 else 0)
        val resolvedDetailedRows = (detailedRowCount ?: defaultDetailedRowCount(showCpuGpuTemps, extraDetailedRows)).coerceAtLeast(1)
        synchronized(measureLock) {
            return when (style) {
                OverlayStyle.COMPACT -> {
                    val hPad = 14f * d
                    val vPad = 8f * d
                    val dotR = 3.5f * d
                    val dotGap = 4f * d
                    val labelGap = 3f * d
                    val itemGap = 10f * d
                    compactLabelPaint.textSize = 9f * d * tm
                    compactTextPaint.textSize = 11.5f * d * tm
                    val cpuExtraW = if (showCpuGpuTemps) labelGap + compactTextPaint.measureText("100°") else 0f
                    val gpuExtraW = if (showCpuGpuTemps) {
                        labelGap + maxOf(
                            compactTextPaint.measureText("100°"),
                            compactLabelPaint.measureText(strings.socLabel) + labelGap + compactTextPaint.measureText("100°")
                        )
                    } else 0f
                    val cpuItemW = dotR * 2f + dotGap + compactLabelPaint.measureText("CPU") + labelGap + compactTextPaint.measureText("100%") + cpuExtraW
                    val gpuItemW = dotR * 2f + dotGap + compactLabelPaint.measureText("GPU") + labelGap + compactTextPaint.measureText("100%") + gpuExtraW
                    val tempItemW = dotR * 2f + dotGap + compactTextPaint.measureText("100°")
                    val fpsItemW = dotR * 2f + dotGap + compactLabelPaint.measureText("FPS") + labelGap + compactTextPaint.measureText("240")
                    val powerItemW = maxOf(
                        compactTextPaint.measureText("-10.00W"),
                        compactTextPaint.measureText("\u221210.00W"),
                        compactTextPaint.measureText("\u26A1+10.00W"),
                        compactTextPaint.measureText(strings.plugLabel)
                    )
                    val ramW = if (showRam) itemGap + compactLabelPaint.measureText(strings.ramLabel) + labelGap + compactTextPaint.measureText("100%") else 0f
                    val batW = if (showBattery) itemGap + compactTextPaint.measureText("\u26A1100%") else 0f
                    val pingW = if (showPing) itemGap + compactTextPaint.measureText("999ms") else 0f
                    val sparkW = if (showFpsSparkline) itemGap + 30f * d else 0f
                    val fm = compactTextPaint.fontMetrics
                    val textH = fm.descent - fm.ascent
                    val w = hPad * 2f + cpuItemW + itemGap + gpuItemW + itemGap + fpsItemW + itemGap + tempItemW + itemGap + powerItemW + ramW + batW + pingW + sparkW
                    val h = vPad * 2f + textH
                    w to h
                }
                OverlayStyle.EXPANDED -> {
                    val ringSize = 48f * d
                    val hPad = 12f * d
                    val vPad = 12f * d
                    val cellGap = 8f * d
                    val labelGap = 6f * d
                    val subGap = 2f * d
                    ringLabelPaint.textSize = 10f * d * tm
                    ringSubPaint.textSize = 9.5f * d * tm
                    val widestLabel = maxOf(
                        ringLabelPaint.measureText("CPU"),
                        ringLabelPaint.measureText("GPU"),
                        ringLabelPaint.measureText(strings.tempLabel),
                        ringLabelPaint.measureText("FPS"),
                        ringLabelPaint.measureText(strings.powerLabel),
                        ringLabelPaint.measureText(strings.chgLabel),
                        ringLabelPaint.measureText(strings.plugLabel)
                    )
                    val widestSub2 = if (showCpuGpuTemps) {
                        maxOf(
                            ringSubPaint.measureText("100°"),
                            ringSubPaint.measureText("${strings.socLabel} 100°")
                        )
                    } else 0f
                    val cellWidth = maxOf(ringSize, widestLabel, widestSub2)
                    val labelFm = ringLabelPaint.fontMetrics
                    val subFm = ringSubPaint.fontMetrics
                    val labelH = labelFm.descent - labelFm.ascent
                    val subH = subFm.descent - subFm.ascent
                    val extraSubH = if (showCpuGpuTemps) subGap + subH else 0f
                    val hasFooter = showBattery || showRam || showPing || showFpsSparkline
                    val footerH = if (hasFooter) {
                        6f * d + if (showFpsSparkline) maxOf(22f * d, subH + 4f * d) else subH + 2f * d
                    } else 0f
                    val w = hPad * 2f + cellWidth * 5f + cellGap * 4f
                    val h = vPad * 2f + ringSize + labelGap + labelH + subGap + subH + extraSubH + footerH
                    w to h
                }
                OverlayStyle.DETAILED -> {
                    val hPad = 14f * d
                    val vPad = 14f * d
                    val leftColW = 78f * d
                    val colGap = 16f * d
                    ringSubPaint.textSize = 12f * d * tm
                    detailedTextPaint.textSize = 14.5f * d * tm
                    detailedBoldPaint.textSize = 14.5f * d * tm
                    val refRightW = maxOf(
                        detailedTextPaint.measureText("DDR  4266 MHz"),
                        detailedBoldPaint.measureText("#0~5  2000MHz"),
                        detailedTextPaint.measureText("100%  2000M"),
                        detailedTextPaint.measureText("FPS  120.0"),
                        detailedTextPaint.measureText("${strings.pwrShortLabel}  -10.00W"),
                        detailedTextPaint.measureText("${strings.pwrShortLabel}  \u221210.00W"),
                        detailedTextPaint.measureText("${strings.pwrShortLabel}  \u26A1+10.00W ${strings.chgLabel}"),
                        detailedTextPaint.measureText("${strings.pwrShortLabel}  ${strings.plugLabel}"),
                        if (showCpuGpuTemps) detailedTextPaint.measureText("CPU  100°") else 0f,
                        if (showCpuGpuTemps) detailedTextPaint.measureText("GPU  100°") else 0f,
                        if (showCpuGpuTemps) detailedTextPaint.measureText("${strings.socLabel}  100°") else 0f,
                        if (showBattery) detailedTextPaint.measureText("${strings.batLabel}  \u26A1100%") else 0f,
                        if (showRam) detailedTextPaint.measureText("${strings.ramLabel}  12.0/16.0G (100%)") else 0f,
                        if (showPing) detailedTextPaint.measureText("${strings.pingLabel}  999ms ±99") else 0f
                    )
                    val rightW = maxOf(refRightW, extraRightColWidthAt1)
                    val subFm = ringSubPaint.fontMetrics
                    val subH = subFm.descent - subFm.ascent
                    val slotH = 66f * d + 4f * d + subH
                    val minLeftColH = 3f * slotH + 2f * (12f * d)
                    val rightColH = resolvedDetailedRows * (14.5f * d * tm * 1.5f)
                    val sparkGraphH = if (showFpsSparkline) 36f * d + subH else 0f
                    val contentH = maxOf(minLeftColH, rightColH) + sparkGraphH
                    val w = hPad * 2f + leftColW + colGap + rightW
                    val h = vPad * 2f + contentH
                    w to h
                }
            }
        }
    }

    fun maxScalePct(
        screenW: Int,
        screenH: Int,
        style: OverlayStyle,
        naturalWAt1: Float,
        naturalHAt1: Float
    ): Int {
        if (screenW <= 0 || screenH <= 0) return MIN_SCALE_PCT
        val wFactor = 0.85f
        val hFactor = 0.50f
        val allowedW = screenW.toFloat() * wFactor
        val allowedH = screenH.toFloat() * hFactor
        val ratio = minOf(
            allowedW / naturalWAt1.coerceAtLeast(1f),
            allowedH / naturalHAt1.coerceAtLeast(1f)
        )
        return floor((ratio * 100f).toDouble()).toInt().coerceIn(MIN_SCALE_PCT, MAX_SCALE_PCT)
    }

    fun computeWindowOriginPx(
        screenW: Int,
        screenH: Int,
        viewW: Int,
        viewH: Int,
        xPm: Int,
        yPm: Int
    ): Pair<Int, Int> {
        val freeW = max(0, screenW - viewW)
        val freeH = max(0, screenH - viewH)
        val x = (xPm.coerceIn(0, 1000) / 1000f * freeW).roundToInt().coerceIn(0, freeW)
        val y = (yPm.coerceIn(0, 1000) / 1000f * freeH).roundToInt().coerceIn(0, freeH)
        return x to y
    }
}

class OverlayController(
    context: Context,
    private val engine: GovernorEngine,
    private val scope: CoroutineScope,
    private val pingMonitor: GamePingMonitor? = null
) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val screenInteractive = MutableStateFlow(true)
    private var visibilityJob: Job? = null
    private var telemetryJob: Job? = null
    private var ramJob: Job? = null
    @Volatile private var cachedRamInfo: RamUsageInfo = RamUsageInfo()
    private val fpsSparkline = FpsSparklineBuffer(60)
    private var lastSparklineSampleMs: Long = 0L
    private var sparklineRev: Int = 0

    private var overlayView: OverlayPillView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isDragging = false
    private var lastAppliedXPm: Int = -1
    private var lastAppliedYPm: Int = -1
    private var overlayStrings: OverlaySizing.OverlayStrings =
        OverlaySizing.OverlayStrings.fromContext(LocaleHelper.wrap(appContext))

    fun refreshLocale() {
        overlayStrings = OverlaySizing.OverlayStrings.fromContext(LocaleHelper.wrap(appContext))
        val view = overlayView ?: return
        view.setStrings(overlayStrings)
        repositionForCurrentScreen()
    }

    // Re-applies the saved position for the new orientation after a rotation.
    private val rotationCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            // Window metrics settle a moment after the callback, so apply twice.
            mainHandler.removeCallbacks(repositionRunnable)
            mainHandler.postDelayed(repositionRunnable, 150L)
            mainHandler.postDelayed(repositionRunnable, 600L)
        }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onLowMemory() {}
    }
    private var rotationRegistered = false
    private val repositionRunnable = Runnable { repositionForCurrentScreen() }

    /** v5.0.4: how many times in a row addView failed; drives the retry delay. */
    private var addFailures = 0
    private val addRetryRunnable = Runnable { retryAddIfNeeded() }

    private fun retryAddIfNeeded() {
        if (overlayView != null) return
        if (visibilityJob?.isActive != true) return
        val cfg = engine.config.value
        val modeAllowed = !cfg.overlayGameOnly || engine.telemetry.value.activeMode == GovernorMode.GAME
        val shouldShow = cfg.overlayEnabled && Settings.canDrawOverlays(appContext) &&
            screenInteractive.value && modeAllowed
        if (shouldShow) showOrUpdate(cfg) else addFailures = 0
    }

    private fun repositionForCurrentScreen() {
        val view = overlayView ?: return
        val params = layoutParams ?: return
        if (isDragging) return
        view.refreshScaleForCurrentOrientation()
        view.requestLayout()
        applyPermillePosition(view, params, engine.config.value)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Throwable) {
        }
    }

    private var lastAppliedDisplay: DisplayData? = null
    private var lastApplyTimeMs: Long = 0L

    private data class CoreDisplay(
        val loadPct: Int,
        val effMhz: Long
    )

    private data class ClusterDisplay(
        val label: String,
        val freqMhz: Long,
        val cores: List<CoreDisplay>
    )

    private data class DisplayData(
        val cpuLoadPct: Int = 0,
        val cpuFreqMhz: Long = 0L,
        val gpuLoadPct: Int = 0,
        val gpuFreqMhz: Long = 0L,
        val tempDeg: Int = 0,
        val tempC: Float = 0f,
        val showCpuGpuTemps: Boolean = true,
        val cpuTempDeg: Int = -1,
        val cpuTempC: Float = -1f,
        val gpuTempDeg: Int = -1,
        val gpuTempC: Float = -1f,
        val gpuTempIsSocFallback: Boolean = false,
        val wattsCenti: Int = 0,
        val watts: Float = 0f,
        val chargeWattsCenti: Int = 0,
        val chargeWatts: Float = 0f,
        val batteryState: BatteryState = BatteryState.UNKNOWN,
        val ddrMhz: Long = 0L,
        val fps: Float = -1f,
        val refreshHz: Int = 60,
        val afterburn: AfterburnState = AfterburnState.OFF,
        /** v4.6.5: the launch boost (launch burst or wake boost) is holding clocks at the top right now. */
        val launchBoost: Boolean = false,
        val clusters: List<ClusterDisplay> = emptyList(),
        // v5.1.0 Phase 2 overlay extras
        val showPing: Boolean = false,
        val pingMs: Int = -1,
        val jitterMs: Int = -1,
        val pingTier: PingColorTier = PingColorTier.UNKNOWN,
        val showRam: Boolean = false,
        val ramInfo: RamUsageInfo = RamUsageInfo(),
        val showBattery: Boolean = false,
        val batteryPct: Int = -1,
        val showFpsSparkline: Boolean = false,
        val sparklineRev: Int = 0
    )

    fun start() {
        if (visibilityJob?.isActive == true) return
        if (!rotationRegistered) {
            appContext.registerComponentCallbacks(rotationCallbacks)
            rotationRegistered = true
        }
        visibilityJob = scope.launch(Dispatchers.Main.immediate) {
            combine(
                engine.config,
                engine.telemetry.map { it.activeMode }.distinctUntilChanged(),
                screenInteractive
            ) { cfg, activeMode, interactive ->
                Triple(cfg, activeMode, interactive)
            }.collect { (cfg, activeMode, interactive) ->
                val canDraw = Settings.canDrawOverlays(appContext)
                val modeAllowed = !cfg.overlayGameOnly || activeMode == GovernorMode.GAME
                val shouldShow = cfg.overlayEnabled && canDraw && interactive && modeAllowed
                pingMonitor?.setConsumerActive("overlay", shouldShow && cfg.overlayShowPing)
                syncRamPolling(shouldShow && cfg.overlayShowRam)
                if (!cfg.overlayShowFpsSparkline || !shouldShow) {
                    if (fpsSparkline.size() > 0 && !cfg.overlayShowFpsSparkline) {
                        fpsSparkline.reset()
                        sparklineRev = 0
                    }
                }
                if (shouldShow) {
                    showOrUpdate(cfg)
                } else {
                    hide()
                }
            }
        }
    }

    private fun syncRamPolling(active: Boolean) {
        if (!active) {
            ramJob?.cancel()
            ramJob = null
            if (cachedRamInfo != RamUsageInfo()) cachedRamInfo = RamUsageInfo()
            return
        }
        if (ramJob?.isActive == true) return
        ramJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val info = readProcMemInfoFast()
                if (info != cachedRamInfo) {
                    cachedRamInfo = info
                }
                delay(1500L)
            }
        }
    }

    private fun readProcMemInfoFast(): RamUsageInfo = try {
        val sb = StringBuilder(256)
        File("/proc/meminfo").bufferedReader().use { reader ->
            var lines = 0
            while (lines < 8) {
                val line = reader.readLine() ?: break
                sb.append(line).append('\n')
                lines++
            }
        }
        OverlayExtrasLogic.parseProcMemInfo(sb.toString())
    } catch (_: Throwable) {
        RamUsageInfo()
    }

    fun setScreenInteractive(interactive: Boolean) {
        screenInteractive.value = interactive
        if (!interactive) {
            pingMonitor?.setConsumerActive("overlay", false)
            syncRamPolling(false)
            if (Looper.myLooper() == Looper.getMainLooper()) {
                hide()
            } else {
                mainHandler.post { hide() }
            }
        }
    }

    fun stop() {
        visibilityJob?.cancel()
        visibilityJob = null
        pingMonitor?.setConsumerActive("overlay", false)
        syncRamPolling(false)
        if (rotationRegistered) {
            try { appContext.unregisterComponentCallbacks(rotationCallbacks) } catch (_: Throwable) {}
            rotationRegistered = false
        }
        mainHandler.removeCallbacks(repositionRunnable)
        mainHandler.removeCallbacks(addRetryRunnable)
        addFailures = 0
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hide()
        } else {
            mainHandler.post { hide() }
        }
    }

    private fun showOrUpdate(cfg: GovernorConfig) {
        val existingView = overlayView
        val existingParams = layoutParams
        val targetFlags = buildFlags(cfg.overlayClickThrough)
        val targetAlpha = cfg.overlayOpacityPct.coerceIn(30, 100) / 100f

        if (existingView == null || existingParams == null) {
            val view = OverlayPillView(appContext, overlayStrings)
            view.setExpanded(cfg.overlayExpanded && !cfg.overlayDetailed)
            view.setDetailed(cfg.overlayDetailed)
            view.setScales(
                compactPortraitPct = cfg.overlayCompactScaleFor(false),
                expandedPortraitPct = cfg.overlayExpandedScaleFor(false),
                compactLandscapePct = cfg.overlayCompactScaleFor(true),
                expandedLandscapePct = cfg.overlayExpandedScaleFor(true),
                detailedPortraitPct = cfg.overlayDetailedScaleFor(false),
                detailedLandscapePct = cfg.overlayDetailedScaleFor(true)
            )
            view.setTextScales(cfg.overlayCompactTextScalePct, cfg.overlayExpandedTextScalePct, cfg.overlayDetailedTextScalePct)
            view.setClickThrough(cfg.overlayClickThrough)
            view.setContentAlpha(targetAlpha)
            view.setBgOpacity(cfg.overlayActiveBgOpacityPct())

            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                targetFlags,
                PixelFormat.TRANSLUCENT
            ).apply {
                @Suppress("RtlHardcoded")
                gravity = Gravity.TOP or Gravity.LEFT
                // Let the overlay reach the status bar / notch area in both orientations.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            val initialData = toDisplayData(engine.telemetry.value)
            lastAppliedDisplay = initialData
            lastApplyTimeMs = System.currentTimeMillis()
            view.setDisplayData(initialData)
            applyPermillePosition(view, params, cfg)

            try {
                windowManager.addView(view, params)
                overlayView = view
                layoutParams = params
                addFailures = 0
                mainHandler.removeCallbacks(addRetryRunnable)
                startTelemetryCollection()
            } catch (t: Throwable) {
                overlayView = null
                layoutParams = null
                addFailures++
                // v5.0.4: never fail silently. Retry with a growing delay (0.5 s .. 5 s, then every 5 s).
                val delayMs = (500L * (1L shl (addFailures - 1).coerceAtMost(3))).coerceAtMost(5_000L)
                if (addFailures <= 3 || addFailures % 12 == 0) {
                    engine.log(LogLevel.WARN, "Overlay", "addView failed (#$addFailures): ${t.javaClass.simpleName}; retry in ${delayMs}ms")
                }
                mainHandler.removeCallbacks(addRetryRunnable)
                mainHandler.postDelayed(addRetryRunnable, delayMs)
            }
        } else {
            var layoutChanged = false
            var needsReposition = false
            existingView.setContentAlpha(targetAlpha)
            existingView.setBgOpacity(cfg.overlayActiveBgOpacityPct())
            existingView.setClickThrough(cfg.overlayClickThrough)
            val effectiveExpanded = cfg.overlayExpanded && !cfg.overlayDetailed
            val modeChanged = existingView.isExpandedMode() != effectiveExpanded || existingView.isDetailedMode() != cfg.overlayDetailed
            val cpuGpuTempVisChanged = existingView.isShowingCpuGpuTemps() != cfg.overlayShowCpuGpuTemps
            val extrasVisChanged = existingView.extrasVisibilityChanged(cfg, engine.telemetry.value)
            if (modeChanged || cpuGpuTempVisChanged || extrasVisChanged) {
                existingView.setExpanded(effectiveExpanded)
                existingView.setDetailed(cfg.overlayDetailed)
                val fresh = toDisplayData(engine.telemetry.value)
                lastAppliedDisplay = fresh
                lastApplyTimeMs = System.currentTimeMillis()
                existingView.setDisplayData(fresh)
                layoutChanged = true
                needsReposition = true
            }
            if (existingView.setScales(
                    compactPortraitPct = cfg.overlayCompactScaleFor(false),
                    expandedPortraitPct = cfg.overlayExpandedScaleFor(false),
                    compactLandscapePct = cfg.overlayCompactScaleFor(true),
                    expandedLandscapePct = cfg.overlayExpandedScaleFor(true),
                    detailedPortraitPct = cfg.overlayDetailedScaleFor(false),
                    detailedLandscapePct = cfg.overlayDetailedScaleFor(true)
                )
            ) {
                layoutChanged = true
                needsReposition = true
            }
            if (existingView.setTextScales(cfg.overlayCompactTextScalePct, cfg.overlayExpandedTextScalePct, cfg.overlayDetailedTextScalePct)) {
                layoutChanged = true
                needsReposition = true
            }
            if (existingParams.flags != targetFlags) {
                existingParams.flags = targetFlags
                layoutChanged = true
            }
            if (!isDragging) {
                val (xPm, yPm) = currentPosPm(cfg)
                if (needsReposition || xPm != lastAppliedXPm || yPm != lastAppliedYPm) {
                    applyPermillePosition(existingView, existingParams, cfg)
                    layoutChanged = true
                }
            }
            if (layoutChanged) {
                try {
                    windowManager.updateViewLayout(existingView, existingParams)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun isLandscapeNow(): Boolean {
        val (w, h) = getScreenSize()
        return w > h
    }

    private fun currentPosPm(cfg: GovernorConfig): Pair<Int, Int> =
        cfg.overlayPosPm(isLandscapeNow())

    private fun getScreenSize(): Pair<Int, Int> =
        OverlaySizing.getScreenSizePx(windowManager)

    private fun getMeasuredViewSize(view: View, screenW: Int, screenH: Int): Pair<Int, Int> {
        if (view.measuredWidth <= 0 || view.measuredHeight <= 0 || view.isLayoutRequested) {
            view.measure(
                View.MeasureSpec.makeMeasureSpec(screenW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(screenH, View.MeasureSpec.AT_MOST)
            )
        }
        return view.measuredWidth to view.measuredHeight
    }

    private fun applyPermillePosition(
        view: View,
        params: WindowManager.LayoutParams,
        cfg: GovernorConfig
    ) {
        val (xPm, yPm) = currentPosPm(cfg)
        val (screenW, screenH) = getScreenSize()
        val (viewW, viewH) = getMeasuredViewSize(view, screenW, screenH)
        val (x, y) = OverlaySizing.computeWindowOriginPx(screenW, screenH, viewW, viewH, xPm, yPm)
        params.x = x
        params.y = y
        lastAppliedXPm = xPm
        lastAppliedYPm = yPm
        engine.log(
            LogLevel.INFO,
            "Overlay",
            "Place: screen ${screenW}x$screenH, overlay ${viewW}x$viewH, pos $xPm/$yPm pm -> $x,$y px"
        )
    }

    private fun hide() {
        telemetryJob?.cancel()
        telemetryJob = null
        pingMonitor?.setConsumerActive("overlay", false)
        syncRamPolling(false)
        val view = overlayView
        overlayView = null
        layoutParams = null
        isDragging = false
        lastAppliedXPm = -1
        lastAppliedYPm = -1
        lastAppliedDisplay = null
        lastApplyTimeMs = 0L
        if (view != null) {
            try {
                windowManager.removeViewImmediate(view)
            } catch (_: Throwable) {
            }
        }
    }

    private fun startTelemetryCollection() {
        if (telemetryJob?.isActive == true) return
        telemetryJob = scope.launch(Dispatchers.Main.immediate) {
            val pingFlow = pingMonitor?.snapshot ?: MutableStateFlow(PingSnapshot())
            combine(engine.telemetry, pingFlow) { state, ping -> state to ping }.collect { (state, ping) ->
                val view = overlayView ?: return@collect
                val now = System.currentTimeMillis()
                val cfg = engine.config.value
                if (lastAppliedDisplay != null && now - lastApplyTimeMs < cfg.overlayRefreshMs.toLong()) {
                    return@collect
                }
                if (cfg.overlayShowFpsSparkline && state.fps >= 0f && now - lastSparklineSampleMs >= SPARKLINE_SAMPLE_INTERVAL_MS) {
                    lastSparklineSampleMs = now
                    val prevSize = fpsSparkline.size()
                    val prevLow = fpsSparkline.onePctLow
                    val lastAdded = lastAppliedDisplay?.fps
                    fpsSparkline.add(state.fps)
                    if (prevSize < 2 || lastAdded == null || abs(lastAdded - state.fps) >= 0.05f || abs(prevLow - fpsSparkline.onePctLow) >= 0.05f) {
                        sparklineRev++
                    }
                }
                val next = toDisplayData(state, ping, cfg)
                lastApplyTimeMs = now
                if (hasDisplayedValuesChanged(lastAppliedDisplay, next)) {
                    lastAppliedDisplay = next
                    if (view.setDisplayData(next)) {
                        repositionForCurrentScreen()
                    }
                }
            }
        }
    }

    private fun buildFlags(clickThrough: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (clickThrough) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return flags
    }

    /** v4.7.1: the launch boost lasts ~1.4 s, too short to notice, so the indicator stays up for at least this long. */
    private var boostShownUntilMs = 0L

    private fun isPingVisibleForState(cfg: GovernorConfig, state: TelemetryState): Boolean =
        cfg.overlayShowPing &&
            state.activeMode == GovernorMode.GAME &&
            state.foregroundPackage.isNotBlank() &&
            state.foregroundPackage in cfg.gamePackages

    private var cachedRefreshHz = 60
    private var cachedRefreshHzAtMs = 0L
    private val sortedCpusCache = HashMap<List<Int>, List<Int>>(8)

    private fun toDisplayData(
        state: TelemetryState,
        pingSnap: PingSnapshot = pingMonitor?.snapshot?.value ?: PingSnapshot(),
        cfg: GovernorConfig = engine.config.value
    ): DisplayData {
        val nowMs = System.currentTimeMillis()
        if (state.burstActive) boostShownUntilMs = nowMs + LAUNCH_BOOST_MIN_SHOWN_MS
        val boostShown = nowMs < boostShownUntilMs
        val cpuLoad = state.totalCpuLoadPct.roundToInt().coerceIn(0, 100)
        val cpuFreqMhz = (state.clusters.maxOfOrNull { it.actualFreqKhz } ?: 0L) / 1000L
        val gpuLoad = state.gpu.smoothedLoadPct.roundToInt().coerceIn(0, 100)
        val gpuFreqMhz = state.gpu.currentFreqKhz / 1000L
        val showCpuGpuTemps = cfg.overlayShowCpuGpuTemps
        val tempDeg = state.temperatureC.roundToInt()
        val cpuTempDeg = if (state.cpuTempC >= 0f && state.cpuTempC.isFinite()) state.cpuTempC.roundToInt() else -1
        val gpuTempDeg = if (state.gpuTempC >= 0f && state.gpuTempC.isFinite()) state.gpuTempC.roundToInt() else -1
        // v3.8.1: the overlay shows the fast reading; the limiter and the history keep the slow average.
        val shownWatts = if (state.batteryState == BatteryState.DISCHARGING && state.liveWatts > 0f) state.liveWatts else state.watts
        val wattsCenti = (shownWatts * 100f).roundToInt()
        // v6.1.8: refresh rate is read at most once per second (adaptive mode switches settle within that).
        if (nowMs - cachedRefreshHzAtMs >= 1000L) {
            cachedRefreshHzAtMs = nowMs
            @Suppress("DEPRECATION")
            cachedRefreshHz = try {
                windowManager.defaultDisplay?.refreshRate?.roundToInt()?.takeIf { it > 0 } ?: 60
            } catch (_: Throwable) {
                60
            }
        }
        val refreshHz = cachedRefreshHz
        val clusters = if (cfg.overlayDetailed) {
            state.clusters.map { c ->
                if (sortedCpusCache.size > 64) sortedCpusCache.clear()
                val sortedCpus = sortedCpusCache.getOrPut(c.relatedCpus) { c.relatedCpus.sorted() }
                val label = when {
                    sortedCpus.isEmpty() -> "#?"
                    sortedCpus.size == 1 -> "#${sortedCpus.first()}"
                    else -> "#${sortedCpus.first()}~${sortedCpus.last()}"
                }
                val freqMhz = c.actualFreqKhz / 1000L
                val cores = sortedCpus.map { cpuId ->
                    val coreLoad = (state.coreLoadsPct[cpuId] ?: 0f).roundToInt().coerceIn(0, 100)
                    val effMhz = ((coreLoad / 100f) * (c.actualFreqKhz / 1000f)).roundToLong()
                    CoreDisplay(loadPct = coreLoad, effMhz = effMhz)
                }
                ClusterDisplay(label = label, freqMhz = freqMhz, cores = cores)
            }
        } else {
            emptyList()
        }
        val showPing = isPingVisibleForState(cfg, state)
        return DisplayData(
            cpuLoadPct = cpuLoad,
            cpuFreqMhz = cpuFreqMhz,
            gpuLoadPct = gpuLoad,
            gpuFreqMhz = gpuFreqMhz,
            tempDeg = tempDeg,
            tempC = state.temperatureC,
            showCpuGpuTemps = showCpuGpuTemps,
            cpuTempDeg = cpuTempDeg,
            cpuTempC = state.cpuTempC,
            gpuTempDeg = gpuTempDeg,
            gpuTempC = state.gpuTempC,
            gpuTempIsSocFallback = state.gpuTempIsSocFallback,
            wattsCenti = wattsCenti,
            watts = shownWatts,
            chargeWattsCenti = (state.chargeWatts * 100f).roundToInt(),
            chargeWatts = state.chargeWatts,
            batteryState = state.batteryState,
            ddrMhz = state.ddrFreqMhz,
            fps = state.fps,
            refreshHz = refreshHz,
            afterburn = state.afterburnState,
            launchBoost = boostShown,
            clusters = clusters,
            showPing = showPing,
            pingMs = if (showPing) pingSnap.pingMs else -1,
            jitterMs = if (showPing) pingSnap.jitterMs else -1,
            pingTier = if (showPing) pingSnap.colorTier else PingColorTier.UNKNOWN,
            showRam = cfg.overlayShowRam,
            ramInfo = if (cfg.overlayShowRam) cachedRamInfo else RamUsageInfo(),
            showBattery = cfg.overlayShowBattery,
            batteryPct = state.batteryPct,
            showFpsSparkline = cfg.overlayShowFpsSparkline,
            sparklineRev = if (cfg.overlayShowFpsSparkline) sparklineRev else 0
        )
    }

    private fun hasDisplayedValuesChanged(prev: DisplayData?, next: DisplayData): Boolean {
        if (prev == null) return true
        val prevFpsTenth = if (prev.fps < 0f) -1 else (prev.fps * 10f).roundToInt()
        val nextFpsTenth = if (next.fps < 0f) -1 else (next.fps * 10f).roundToInt()
        return prev.cpuLoadPct != next.cpuLoadPct ||
            prev.cpuFreqMhz != next.cpuFreqMhz ||
            prev.gpuLoadPct != next.gpuLoadPct ||
            prev.gpuFreqMhz != next.gpuFreqMhz ||
            prev.tempDeg != next.tempDeg ||
            prev.showCpuGpuTemps != next.showCpuGpuTemps ||
            (next.showCpuGpuTemps && (
                prev.cpuTempDeg != next.cpuTempDeg ||
                prev.gpuTempDeg != next.gpuTempDeg ||
                prev.gpuTempIsSocFallback != next.gpuTempIsSocFallback
            )) ||
            prev.wattsCenti != next.wattsCenti ||
            prev.chargeWattsCenti != next.chargeWattsCenti ||
            prev.batteryState != next.batteryState ||
            prev.ddrMhz != next.ddrMhz ||
            prevFpsTenth != nextFpsTenth ||
            prev.refreshHz != next.refreshHz ||
            prev.afterburn != next.afterburn ||
            prev.launchBoost != next.launchBoost ||
            prev.clusters != next.clusters ||
            prev.showPing != next.showPing ||
            (next.showPing && (prev.pingMs != next.pingMs || prev.jitterMs != next.jitterMs)) ||
            prev.showRam != next.showRam ||
            (next.showRam && prev.ramInfo != next.ramInfo) ||
            prev.showBattery != next.showBattery ||
            (next.showBattery && prev.batteryPct != next.batteryPct) ||
            prev.showFpsSparkline != next.showFpsSparkline ||
            (next.showFpsSparkline && prev.sparklineRev != next.sparklineRev)
    }

    private inner class OverlayPillView(
        context: Context,
        private var strings: OverlaySizing.OverlayStrings
    ) : View(context) {

        private val baseDensity = resources.displayMetrics.density
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

        private var data = DisplayData()
        private var lastRenderedData: DisplayData? = null

        fun setStrings(next: OverlaySizing.OverlayStrings) {
            if (strings != next) {
                strings = next
                requestLayout()
                invalidate()
            }
        }
        private var expanded = false
        private var detailed = false
        private var clickThrough = false
        private var compactScalePctP = 100
        private var expandedScalePctP = 100
        private var compactScalePctL = 100
        private var expandedScalePctL = 100
        private var detailedScalePctP = 100
        private var detailedScalePctL = 100
        private var textPctCompact = 100
        private var textPctExpanded = 100
        private var textPctDetailed = 100
        private var effectiveScale = 1f

        /**
         * v5.3.9: the opacity setting fades the pill's box (background) only, the way Scene does it with a
         * translucent shape drawable. Both a window-level `view.alpha` and a canvas `saveLayerAlpha` make the
         * renderer build an offscreen layer on every redraw, which is a real cost for a pill that only changes
         * once a second - and this pill has no overlapping parts that need it.
         */
        private var contentAlpha = 1f
        private var bgOpacityPct = 85

        fun setContentAlpha(value: Float) {
            val next = value.coerceIn(0.05f, 1f)
            if (abs(next - contentAlpha) < 0.005f) return
            contentAlpha = next
            applyPaintAlphas()
            invalidate()
        }

        private fun applyPaintAlphas() {
            val box = ((255 * bgOpacityPct.coerceIn(0, 100)) / 100) * contentAlpha
            bgPaint.alpha = box.roundToInt().coerceIn(0, 255)
        }

        private fun styleTextPct(): Int = (if (detailed) textPctDetailed else if (expanded) textPctExpanded else textPctCompact)
            .coerceIn(70, 160)

        private fun textMul(): Float = styleTextPct() / 100f

        /** Per-style text size (label/value text; the ring-centre figure keeps its size). Returns true if the look changed. */
        fun setTextScales(compactPct: Int, expandedPct: Int, detailedPct: Int): Boolean {
            val c = compactPct.coerceIn(70, 160)
            val e = expandedPct.coerceIn(70, 160)
            val dd = detailedPct.coerceIn(70, 160)
            if (c == textPctCompact && e == textPctExpanded && dd == textPctDetailed) return false
            textPctCompact = c
            textPctExpanded = e
            textPctDetailed = dd
            applyPaintSizes(effectiveScale)
            requestLayout()
            invalidate()
            return true
        }

        private var downRawX = 0f
        private var downRawY = 0f
        private var downWinX = 0
        private var downWinY = 0

        private val bgColor = 0xFF16171A.toInt()
        private val borderColor = 0x1AFFFFFF
        private val trackColor = 0xFF34353A.toInt()
        private val greenColor = 0xFF4ADE80.toInt()
        private val orangeColor = 0xFFFB923C.toInt()
        private val redColor = 0xFFEF4444.toInt()
        private val amberColor = 0xFFFACC15.toInt()
        private val blueColor = 0xFF60A5FA.toInt()
        private val textPrimaryColor = 0xFFF3F4F6.toInt()
        private val textSecondaryColor = 0xFF9CA3AF.toInt()

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = borderColor
            style = Paint.Style.STROKE
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = trackColor
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val compactLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textSecondaryColor
            typeface = Typeface.MONOSPACE
        }
        private val compactTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textPrimaryColor
            typeface = Typeface.MONOSPACE
        }
        private val ringCenterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textPrimaryColor
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.CENTER
        }
        private val ringLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textPrimaryColor
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.CENTER
        }
        private val ringSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textSecondaryColor
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.CENTER
        }

        private val monoRegularTypeface = Typeface.MONOSPACE
        private val monoBoldTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        private val detailedTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = monoRegularTypeface
        }
        private val detailedBoldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = monoBoldTypeface
        }

        private val afterburnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val launchBoostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val launchBoostRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val launchBoostPath = Path()

        // Reused sparkline objects (zero allocations per frame)
        private val sparklinePath = Path()
        private val sparklineLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val sparklineLowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val sparklineBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x4D000000
        }
        private val sparklineBoxBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x26FFFFFF
        }
        private val sparklineBoxRect = RectF()
        private val sparklineSamplesScratch = FloatArray(60)

        private val pillRect = RectF()
        private val borderRect = RectF()
        private val arcRect = RectF()

        init {
            applyPaintSizes(1f)
        }

        private fun requestedScalePct(): Int {
            val land = isLandscapeNow()
            val pct = if (detailed) {
                if (land) detailedScalePctL else detailedScalePctP
            } else if (expanded) {
                if (land) expandedScalePctL else expandedScalePctP
            } else {
                if (land) compactScalePctL else compactScalePctP
            }
            return pct.coerceIn(OverlaySizing.MIN_SCALE_PCT, OverlaySizing.MAX_SCALE_PCT)
        }

        private fun requestedScale(): Float = requestedScalePct() / 100f

        private fun effDensityFor(s: Float): Float = baseDensity * s

        private fun applyPaintSizes(s: Float) {
            val d = effDensityFor(s)
            borderPaint.strokeWidth = 1f * d
            sparklineBoxBorderPaint.strokeWidth = 0.8f * d
            sparklineLinePaint.strokeWidth = 1.4f * d
            sparklineLowPaint.strokeWidth = 1f * d
            val ringStroke = if (detailed) 6f * d else 4f * d
            trackPaint.strokeWidth = ringStroke
            arcPaint.strokeWidth = ringStroke
            val tm = textMul()
            compactLabelPaint.textSize = 9f * d * tm
            compactTextPaint.textSize = 11.5f * d * tm
            ringCenterPaint.textSize = if (detailed) 16.5f * d else 11.5f * d
            ringLabelPaint.textSize = 10f * d * tm
            ringSubPaint.textSize = (if (detailed) 12f * d else 9.5f * d) * tm
            detailedTextPaint.textSize = 14.5f * d * tm
            detailedBoldPaint.textSize = 14.5f * d * tm
        }

        fun isExpandedMode(): Boolean = expanded

        fun isDetailedMode(): Boolean = detailed

        fun isShowingCpuGpuTemps(): Boolean = data.showCpuGpuTemps

        fun extrasVisibilityChanged(cfg: GovernorConfig, state: TelemetryState): Boolean {
            val pingNow = isPingVisibleForState(cfg, state)
            return data.showPing != pingNow ||
                data.showRam != cfg.overlayShowRam ||
                data.showBattery != cfg.overlayShowBattery ||
                data.showFpsSparkline != cfg.overlayShowFpsSparkline
        }

        fun setExpanded(value: Boolean) {
            if (expanded != value) {
                expanded = value
                effectiveScale = requestedScale()
                applyPaintSizes(effectiveScale)
                requestLayout()
                invalidate()
            }
        }

        fun setDetailed(value: Boolean) {
            if (detailed != value) {
                detailed = value
                effectiveScale = requestedScale()
                applyPaintSizes(effectiveScale)
                requestLayout()
                invalidate()
            }
        }

        fun refreshScaleForCurrentOrientation(): Boolean {
            val nextRequested = requestedScale()
            if (abs(nextRequested - effectiveScale) > 0.0001f) {
                effectiveScale = nextRequested
                applyPaintSizes(effectiveScale)
                requestLayout()
                invalidate()
                return true
            }
            return false
        }

        fun setScales(
            compactPortraitPct: Int,
            expandedPortraitPct: Int,
            compactLandscapePct: Int,
            expandedLandscapePct: Int,
            detailedPortraitPct: Int = expandedPortraitPct,
            detailedLandscapePct: Int = expandedLandscapePct
        ): Boolean {
            compactScalePctP = compactPortraitPct.coerceIn(OverlaySizing.MIN_SCALE_PCT, OverlaySizing.MAX_SCALE_PCT)
            expandedScalePctP = expandedPortraitPct.coerceIn(OverlaySizing.MIN_SCALE_PCT, OverlaySizing.MAX_SCALE_PCT)
            compactScalePctL = compactLandscapePct.coerceIn(OverlaySizing.MIN_SCALE_PCT, OverlaySizing.MAX_SCALE_PCT)
            expandedScalePctL = expandedLandscapePct.coerceIn(OverlaySizing.MIN_SCALE_PCT, OverlaySizing.MAX_SCALE_PCT)
            detailedScalePctP = detailedPortraitPct.coerceIn(OverlaySizing.MIN_SCALE_PCT, OverlaySizing.MAX_SCALE_PCT)
            detailedScalePctL = detailedLandscapePct.coerceIn(OverlaySizing.MIN_SCALE_PCT, OverlaySizing.MAX_SCALE_PCT)
            return refreshScaleForCurrentOrientation()
        }

        fun setClickThrough(value: Boolean) {
            clickThrough = value
        }

        fun setBgOpacity(pct: Int) {
            bgOpacityPct = pct.coerceIn(0, 100)
            val before = bgPaint.alpha
            applyPaintAlphas()
            if (bgPaint.alpha != before) {
                invalidate()
            }
        }

        fun setDisplayData(next: DisplayData): Boolean {
            // v5.3.8: ddrMhz used to be part of this test, and the DDR frequency reading flickers to 0 often
            // enough that "structure changed" fired on many updates - each firing a requestLayout() plus a
            // real updateViewLayout() (a window transaction) once per update. The DDR row now has a fixed
            // width, so a value appearing or disappearing cannot resize the pill.
            val structureChanged = data.showCpuGpuTemps != next.showCpuGpuTemps ||
                data.showPing != next.showPing ||
                data.showRam != next.showRam ||
                data.showBattery != next.showBattery ||
                data.showFpsSparkline != next.showFpsSparkline ||
                (detailed && (
                    data.clusters.size != next.clusters.size ||
                        data.clusters.sumOf { it.cores.size } != next.clusters.sumOf { it.cores.size }
                    ))
            data = next
            if (structureChanged) {
                requestLayout()
            }
            // v5.3.10: fire the redraw only when the frame really changes - same idea as Scene, whose timer
            // only posts text that actually changed. Redraws fired without a real content change are pure cost:
            // one custom-draw pass plus one window transaction per overlay update.
            val valuesChanged = lastRenderedData == null || hasDisplayedValuesChanged(lastRenderedData, next)
            if (structureChanged || valuesChanged) {
                lastRenderedData = next
                invalidate()
            }
            return structureChanged
        }

        private fun computeExpandedCellWidth(d: Float): Float {
            val ringSize = 48f * d
            val widestLabel = maxOf(
                ringLabelPaint.measureText("CPU"),
                ringLabelPaint.measureText("GPU"),
                ringLabelPaint.measureText(strings.tempLabel),
                ringLabelPaint.measureText("FPS"),
                ringLabelPaint.measureText(strings.powerLabel),
                ringLabelPaint.measureText(strings.chgLabel),
                ringLabelPaint.measureText(strings.plugLabel)
            )
            val widestSub2 = if (data.showCpuGpuTemps) {
                maxOf(
                    ringSubPaint.measureText("100°"),
                    ringSubPaint.measureText("${strings.socLabel} 100°")
                )
            } else 0f
            return maxOf(ringSize, widestLabel, widestSub2)
        }

        /**
         * v5.3.8: the pill is a WRAP_CONTENT window, so a measured-size change makes the window manager
         * reallocate this window's surface (a real window transaction) - visible as exactly one dropped frame
         * per overlay update. This used to measure every *live* row ("DDR 0 MHz", "100% 2000M", "FPS 120.0",
         * ping "43ms ±7"), so the width moved whenever a value gained or lost a digit.
         *
         * Width is now measured from fixed worst-case rows only. Live numbers are still drawn inside these
         * cells; they never feed the size, so the window keeps one size for the whole session.
         */
        private fun measureDetailedRightColWidth(): Float {
            val pwr = strings.pwrShortLabel
            var maxW = maxOf(
                detailedTextPaint.measureText("DDR  9999 MHz"),
                detailedTextPaint.measureText("100%  9999M"),
                detailedTextPaint.measureText("FPS  999.9"),
                detailedTextPaint.measureText("$pwr  -99.99W"),
                detailedTextPaint.measureText("$pwr  \u221299.99W"),
                detailedTextPaint.measureText("$pwr  \u26A1+99.99W ${strings.chgLabel}"),
                detailedTextPaint.measureText("$pwr  ${strings.plugLabel}"),
                if (data.showCpuGpuTemps) detailedTextPaint.measureText("CPU  100°") else 0f,
                if (data.showCpuGpuTemps) detailedTextPaint.measureText("GPU  100°") else 0f,
                if (data.showCpuGpuTemps) detailedTextPaint.measureText("${strings.socLabel}  100°") else 0f,
                if (data.showBattery) detailedTextPaint.measureText("${strings.batLabel}  \u26A1100%") else 0f,
                if (data.showRam) detailedTextPaint.measureText("${strings.ramLabel}  99.9/99.9G (100%)") else 0f,
                if (data.showPing) detailedTextPaint.measureText("${strings.pingLabel}  9999ms ±999") else 0f
            )
            // Cluster labels ("#0~5") only change when the core layout does, which already forces a relayout.
            for (c in data.clusters) {
                maxW = maxOf(maxW, detailedBoldPaint.measureText("${c.label}  9999MHz"))
            }
            return maxW
        }

        private fun detailedRowCount(dData: DisplayData): Int {
            val extra = (if (dData.showBattery) 1 else 0) +
                (if (dData.showRam) 1 else 0) +
                (if (dData.showPing) 1 else 0)
            return (if (dData.showCpuGpuTemps) 5 else 3) + extra + dData.clusters.sumOf { 1 + it.cores.size }
        }

        private fun measureDetailedContentHeight(d: Float): Float {
            val subFm = ringSubPaint.fontMetrics
            val subH = subFm.descent - subFm.ascent
            val slotH = 66f * d + 4f * d + subH
            val minLeftColH = 3f * slotH + 2f * (12f * d)
            val rightColH = detailedRowCount(data) * (14.5f * d * textMul() * 1.5f)
            val sparkGraphH = if (data.showFpsSparkline) 36f * d + subH else 0f
            return maxOf(minLeftColH, rightColH) + sparkGraphH
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val (screenW, screenH) = getScreenSize()
            val style = when {
                detailed -> OverlayStyle.DETAILED
                expanded -> OverlayStyle.EXPANDED
                else -> OverlayStyle.COMPACT
            }
            val extraRightWAt1 = if (detailed) {
                applyPaintSizes(1f)
                measureDetailedRightColWidth()
            } else {
                0f
            }
            val (natWAt1, natHAt1) = OverlaySizing.measureNaturalSizeAtScaleOne(
                density = baseDensity,
                style = style,
                detailedRowCount = detailedRowCount(data),
                extraRightColWidthAt1 = extraRightWAt1,
                strings = strings,
                textScalePct = styleTextPct(),
                showCpuGpuTemps = data.showCpuGpuTemps,
                showPing = data.showPing,
                showRam = data.showRam,
                showBattery = data.showBattery,
                showFpsSparkline = data.showFpsSparkline
            )
            val maxPct = OverlaySizing.maxScalePct(screenW, screenH, style, natWAt1, natHAt1)
            val effectivePct = minOf(requestedScalePct(), maxPct)
                .coerceIn(OverlaySizing.MIN_SCALE_PCT, OverlaySizing.MAX_SCALE_PCT)
            val clampedS = effectivePct / 100f
            effectiveScale = clampedS
            applyPaintSizes(clampedS)
            val d = effDensityFor(clampedS)

            if (detailed) {
                val hPad = 14f * d
                val vPad = 14f * d
                val leftColW = 78f * d
                val colGap = 16f * d
                val contentH = measureDetailedContentHeight(d)

                val width = ceil((hPad * 2f + leftColW + colGap + measureDetailedRightColWidth()).toDouble()).toInt()
                val height = ceil((vPad * 2f + contentH).toDouble()).toInt()
                setMeasuredDimension(width, height)
                return
            }

            if (expanded) {
                val ringSize = 48f * d
                val hPad = 12f * d
                val vPad = 12f * d
                val cellGap = 8f * d
                val cellWidth = computeExpandedCellWidth(d)
                val labelGap = 6f * d
                val subGap = 2f * d

                val labelFm = ringLabelPaint.fontMetrics
                val subFm = ringSubPaint.fontMetrics
                val labelH = labelFm.descent - labelFm.ascent
                val subH = subFm.descent - subFm.ascent
                val extraSubH = if (data.showCpuGpuTemps) subGap + subH else 0f
                val hasFooter = data.showBattery || data.showRam || data.showPing || data.showFpsSparkline
                val footerH = if (hasFooter) {
                    6f * d + if (data.showFpsSparkline) maxOf(22f * d, subH + 4f * d) else subH + 2f * d
                } else 0f

                val width = ceil((hPad * 2f + cellWidth * 5f + cellGap * 4f).toDouble()).toInt()
                val height = ceil((vPad * 2f + ringSize + labelGap + labelH + subGap + subH + extraSubH + footerH).toDouble()).toInt()
                setMeasuredDimension(width, height)
            } else {
                val hPad = 14f * d
                val vPad = 8f * d
                val dotR = 3.5f * d
                val dotGap = 4f * d
                val labelGap = 3f * d
                val itemGap = 10f * d

                val cpuExtraW = if (data.showCpuGpuTemps) labelGap + compactTextPaint.measureText("100°") else 0f
                val gpuExtraW = if (data.showCpuGpuTemps) {
                    labelGap + maxOf(
                        compactTextPaint.measureText("100°"),
                        compactLabelPaint.measureText(strings.socLabel) + labelGap + compactTextPaint.measureText("100°")
                    )
                } else 0f
                val cpuItemW = dotR * 2f + dotGap + compactLabelPaint.measureText("CPU") + labelGap + compactTextPaint.measureText("100%") + cpuExtraW
                val gpuItemW = dotR * 2f + dotGap + compactLabelPaint.measureText("GPU") + labelGap + compactTextPaint.measureText("100%") + gpuExtraW
                val tempItemW = dotR * 2f + dotGap + compactTextPaint.measureText("100°")
                val fpsItemW = dotR * 2f + dotGap + compactLabelPaint.measureText("FPS") + labelGap + compactTextPaint.measureText("240")
                val powerItemW = maxOf(
                    compactTextPaint.measureText("-10.00W"),
                    compactTextPaint.measureText("\u221210.00W"),
                    compactTextPaint.measureText("\u26A1+10.00W"),
                    compactTextPaint.measureText(strings.plugLabel)
                )
                val ramW = if (data.showRam) itemGap + compactLabelPaint.measureText(strings.ramLabel) + labelGap + compactTextPaint.measureText("100%") else 0f
                val batW = if (data.showBattery) itemGap + compactTextPaint.measureText("\u26A1100%") else 0f
                val pingW = if (data.showPing) itemGap + compactTextPaint.measureText("999ms") else 0f
                val sparkW = if (data.showFpsSparkline) itemGap + 30f * d else 0f

                val contentW = cpuItemW + itemGap + gpuItemW + itemGap + fpsItemW + itemGap + tempItemW + itemGap + powerItemW + ramW + batW + pingW + sparkW
                val fm = compactTextPaint.fontMetrics
                val textH = fm.descent - fm.ascent

                val width = ceil((hPad * 2f + contentW).toDouble()).toInt()
                val height = ceil((vPad * 2f + textH).toDouble()).toInt()
                setMeasuredDimension(width, height)
            }
        }

        /** v5.3.8: diagnostic - a logged resize means the overlay window itself changed size, i.e. a real
         *  window transaction. If the hitch remains but this never logs, the cause is the redraw, not sizing. */
        private var resizeLogCount = 0

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (oldw > 0 && oldh > 0 && (w != oldw || h != oldh) && resizeLogCount < 40) {
                resizeLogCount++
                engine.log(LogLevel.INFO, "Overlay", "Pill resized ${oldw}x$oldh -> ${w}x$h")
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = effDensityFor(effectiveScale)
            pillRect.set(0f, 0f, width.toFloat(), height.toFloat())
            // v5.3.9: no saveLayerAlpha here any more - opacity lives in bgPaint (see [contentAlpha]), so a
            // redraw stays one plain pass with no offscreen buffer and no extra GPU work.
            val corner = when {
                detailed -> 16f * d
                expanded -> 20f * d
                else -> height / 2f
            }
            canvas.drawRoundRect(pillRect, corner, corner, bgPaint)

            val halfBorder = borderPaint.strokeWidth / 2f
            borderRect.set(halfBorder, halfBorder, width - halfBorder, height - halfBorder)
            val borderCorner = (corner - halfBorder).coerceAtLeast(0f)
            canvas.drawRoundRect(borderRect, borderCorner, borderCorner, borderPaint)
            if (data.launchBoost) {
                // v4.7.1: cyan wash over the whole pill so the boost is obvious at a glance.
                launchBoostPaint.color = (LAUNCH_BOOST_COLOR and 0x00FFFFFF) or (0x59 shl 24)
                canvas.drawRoundRect(pillRect, corner, corner, launchBoostPaint)
                // v4.6.5: cyan rim over the normal border while the launch boost is active (same size, any style).
                launchBoostRimPaint.color = LAUNCH_BOOST_COLOR
                launchBoostRimPaint.strokeWidth = 2.6f * d
                val rimInset = launchBoostRimPaint.strokeWidth / 2f
                borderRect.set(rimInset, rimInset, width - rimInset, height - rimInset)
                val rimCorner = (corner - rimInset).coerceAtLeast(0f)
                canvas.drawRoundRect(borderRect, rimCorner, rimCorner, launchBoostRimPaint)
            }

            when {
                detailed -> drawDetailed(canvas, d)
                expanded -> drawExpanded(canvas, d)
                else -> drawCompact(canvas, d)
            }
            drawAfterburnDot(canvas, d)
            drawLaunchBoostBolt(canvas, d)
        }

        /**
         * v4.6.5: a small lightning bolt in the top-left corner while the launch boost is active, on all
         * three styles. It sits inside the padding like the Afterburn dot, so it never changes the
         * measured size of any style.
         */
        private fun drawLaunchBoostBolt(canvas: Canvas, d: Float) {
            if (!data.launchBoost) return
            val compact = !expanded && !detailed
            val w = (if (compact) 8f else 11f) * d
            val h = (if (compact) 13f else 17f) * d
            val left = (if (compact) 4f else 5f) * d
            val top = if (compact) (height - h) / 2f else 5f * d
            launchBoostPath.reset()
            launchBoostPath.moveTo(left + w * 0.60f, top)
            launchBoostPath.lineTo(left + w * 0.05f, top + h * 0.55f)
            launchBoostPath.lineTo(left + w * 0.45f, top + h * 0.55f)
            launchBoostPath.lineTo(left + w * 0.35f, top + h)
            launchBoostPath.lineTo(left + w * 0.95f, top + h * 0.40f)
            launchBoostPath.lineTo(left + w * 0.55f, top + h * 0.40f)
            launchBoostPath.close()
            launchBoostPaint.color = LAUNCH_BOOST_COLOR
            canvas.drawPath(launchBoostPath, launchBoostPaint)
        }

        /**
         * v3.7.1: a small dot in the top-right corner shows what Afterburn is doing for the app in front:
         * green = boosting, amber = reduced, red = blocked (heat or battery). Nothing is drawn while it is
         * off or idle. It sits inside the padding, so it never changes the measured size of any style.
         */
        private fun drawAfterburnDot(canvas: Canvas, d: Float) {
            val color = when (data.afterburn) {
                AfterburnState.BOOSTING -> 0xFF3DDC84.toInt()
                AfterburnState.REDUCED -> 0xFFFFB300.toInt()
                AfterburnState.BLOCKED_THERMAL, AfterburnState.BLOCKED_BATTERY -> 0xFFFF5252.toInt()
                else -> return
            }
            val compact = !expanded && !detailed
            val r = (if (compact) 2.5f else 3.5f) * d
            val cx = width - (if (compact) 7f else 9f) * d
            val cy = (if (compact) 6f else 9f) * d
            afterburnPaint.color = color
            canvas.drawCircle(cx, cy, r, afterburnPaint)
        }

        private fun drawCompact(canvas: Canvas, d: Float) {
            val dotR = 3.5f * d
            val dotGap = 4f * d
            val labelGap = 3f * d
            val itemGap = 10f * d
            val centerY = height / 2f
            val valFm = compactTextPaint.fontMetrics
            val valBaselineY = centerY - (valFm.ascent + valFm.descent) / 2f
            val lblFm = compactLabelPaint.fontMetrics
            val lblBaselineY = centerY - (lblFm.ascent + lblFm.descent) / 2f

            val cpuVal = "${data.cpuLoadPct}%"
            val gpuVal = "${data.gpuLoadPct}%"
            val fpsVal = if (data.fps < 0f) "--" else data.fps.roundToInt().toString()
            val tempVal = "${data.tempDeg}°"
            val (powerVal, powerColor) = when (data.batteryState) {
                BatteryState.CHARGING -> "\u26A1+${String.format(Locale.US, "%.2f", data.chargeWatts)}W" to greenColor
                BatteryState.FULL_PLUGGED -> strings.plugLabel to greenColor
                BatteryState.DISCHARGING -> "${formatSignedWatts(if (data.watts > 0.005f) -data.watts else 0f)}W" to blueColor
                BatteryState.UNKNOWN -> "--W" to textSecondaryColor
            }

            val showCG = data.showCpuGpuTemps
            val cpuTempVal = if (data.cpuTempDeg >= 0) "${data.cpuTempDeg}°" else "--"
            val gpuTempVal = if (data.gpuTempDeg >= 0) "${data.gpuTempDeg}°" else "--"
            val gpuTempTag = if (data.gpuTempIsSocFallback) strings.socLabel else ""
            val cpuExtraW = if (showCG) labelGap + compactTextPaint.measureText(cpuTempVal) else 0f
            val gpuExtraW = if (showCG) {
                labelGap + (if (gpuTempTag.isNotEmpty()) compactLabelPaint.measureText(gpuTempTag) + labelGap else 0f) +
                    compactTextPaint.measureText(gpuTempVal)
            } else 0f

            val ramVal = if (data.showRam) OverlayExtrasLogic.formatRamCompact(data.ramInfo) else ""
            val batVal = if (data.showBattery) formatBatteryString(data) else ""
            val pingVal = if (data.showPing) OverlayExtrasLogic.formatPingText(data.pingMs, compact = true) else ""
            val ramItemW = if (data.showRam) itemGap + compactLabelPaint.measureText(strings.ramLabel) + labelGap + compactTextPaint.measureText(ramVal) else 0f
            val batItemW = if (data.showBattery) itemGap + compactTextPaint.measureText(batVal) else 0f
            val pingItemW = if (data.showPing) itemGap + compactTextPaint.measureText(pingVal) else 0f
            val sparkW = 30f * d
            val sparkItemW = if (data.showFpsSparkline) itemGap + sparkW else 0f

            val cpuItemW = dotR * 2f + dotGap + compactLabelPaint.measureText("CPU") + labelGap + compactTextPaint.measureText(cpuVal) + cpuExtraW
            val gpuItemW = dotR * 2f + dotGap + compactLabelPaint.measureText("GPU") + labelGap + compactTextPaint.measureText(gpuVal) + gpuExtraW
            val fpsItemW = dotR * 2f + dotGap + compactLabelPaint.measureText("FPS") + labelGap + compactTextPaint.measureText(fpsVal)
            val tempItemW = dotR * 2f + dotGap + compactTextPaint.measureText(tempVal)
            val powerItemW = compactTextPaint.measureText(powerVal)
            val totalContentW = cpuItemW + itemGap + gpuItemW + itemGap + fpsItemW + itemGap + tempItemW + itemGap + powerItemW + ramItemW + batItemW + pingItemW + sparkItemW

            var x = (width - totalContentW) / 2f

            fun drawLabeledDotItem(
                label: String,
                value: String,
                dotColor: Int,
                tempSubLabel: String = "",
                tempValue: String? = null,
                tempC: Float = -1f
            ) {
                dotPaint.color = dotColor
                canvas.drawCircle(x + dotR, centerY, dotR, dotPaint)
                x += dotR * 2f + dotGap
                canvas.drawText(label, x, lblBaselineY, compactLabelPaint)
                x += compactLabelPaint.measureText(label) + labelGap
                compactTextPaint.color = textPrimaryColor
                canvas.drawText(value, x, valBaselineY, compactTextPaint)
                x += compactTextPaint.measureText(value)
                if (tempValue != null) {
                    x += labelGap
                    if (tempSubLabel.isNotEmpty()) {
                        canvas.drawText(tempSubLabel, x, lblBaselineY, compactLabelPaint)
                        x += compactLabelPaint.measureText(tempSubLabel) + labelGap
                    }
                    compactTextPaint.color = tempValueColor(tempC)
                    canvas.drawText(tempValue, x, valBaselineY, compactTextPaint)
                    x += compactTextPaint.measureText(tempValue)
                }
                x += itemGap
            }

            drawLabeledDotItem(
                label = "CPU",
                value = cpuVal,
                dotColor = loadColor(data.cpuLoadPct),
                tempValue = if (showCG) cpuTempVal else null,
                tempC = data.cpuTempC
            )
            drawLabeledDotItem(
                label = "GPU",
                value = gpuVal,
                dotColor = loadColor(data.gpuLoadPct),
                tempSubLabel = if (showCG) gpuTempTag else "",
                tempValue = if (showCG) gpuTempVal else null,
                tempC = data.gpuTempC
            )
            drawLabeledDotItem("FPS", fpsVal, fpsColor(data.fps, data.refreshHz))

            dotPaint.color = tempColor(data.tempC)
            canvas.drawCircle(x + dotR, centerY, dotR, dotPaint)
            x += dotR * 2f + dotGap
            compactTextPaint.color = textPrimaryColor
            canvas.drawText(tempVal, x, valBaselineY, compactTextPaint)
            x += compactTextPaint.measureText(tempVal) + itemGap

            compactTextPaint.color = powerColor
            canvas.drawText(powerVal, x, valBaselineY, compactTextPaint)
            x += powerItemW

            if (data.showRam) {
                x += itemGap
                canvas.drawText(strings.ramLabel, x, lblBaselineY, compactLabelPaint)
                x += compactLabelPaint.measureText(strings.ramLabel) + labelGap
                compactTextPaint.color = ramColor(data.ramInfo.usedPct)
                canvas.drawText(ramVal, x, valBaselineY, compactTextPaint)
                x += compactTextPaint.measureText(ramVal)
            }
            if (data.showBattery) {
                x += itemGap
                compactTextPaint.color = batteryColor(data.batteryPct, data.batteryState)
                canvas.drawText(batVal, x, valBaselineY, compactTextPaint)
                x += compactTextPaint.measureText(batVal)
            }
            if (data.showPing) {
                x += itemGap
                compactTextPaint.color = pingColor(data.pingTier)
                canvas.drawText(pingVal, x, valBaselineY, compactTextPaint)
                x += compactTextPaint.measureText(pingVal)
            }
            if (data.showFpsSparkline) {
                x += itemGap
                val sparkH = (height - 10f * d).coerceIn(10f * d, 16f * d)
                drawSparkline(canvas, d, x, centerY - sparkH / 2f, sparkW, sparkH, drawBox = false)
            }
        }

        private fun drawExpanded(canvas: Canvas, d: Float) {
            val ringSize = 48f * d
            val stroke = 4f * d
            val hPad = 12f * d
            val vPad = 12f * d
            val cellGap = 8f * d
            val cellWidth = computeExpandedCellWidth(d)
            val labelGap = 6f * d
            val subGap = 2f * d

            val baseCenterSize = 11.5f * d
            val baseLabelSize = 10f * d * textMul()
            val baseSubSize = 9.5f * d * textMul()

            ringLabelPaint.textSize = baseLabelSize
            val baseLabelFm = ringLabelPaint.fontMetrics
            val baseLabelH = baseLabelFm.descent - baseLabelFm.ascent

            val innerDiameter = (ringSize - 2f * stroke).coerceAtLeast(1f)
            val maxCenterW = innerDiameter * 0.8f

            ringSubPaint.textSize = baseSubSize
            val baseSubFm = ringSubPaint.fontMetrics
            val baseSubH = baseSubFm.descent - baseSubFm.ascent

            fun drawRingCell(
                index: Int,
                fraction: Float,
                ringColor: Int,
                centerText: String,
                label: String,
                subText: String,
                centerColor: Int = textPrimaryColor,
                labelColor: Int = textPrimaryColor,
                sub2Text: String = "",
                sub2Color: Int = textSecondaryColor
            ) {
                val cellLeft = hPad + index * (cellWidth + cellGap)
                val cx = cellLeft + cellWidth / 2f
                val ringTop = vPad
                val ringCy = ringTop + ringSize / 2f
                val inset = stroke / 2f

                arcRect.set(
                    cx - ringSize / 2f + inset,
                    ringTop + inset,
                    cx + ringSize / 2f - inset,
                    ringTop + ringSize - inset
                )
                canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)
                val sweep = fraction.coerceIn(0f, 1f) * 360f
                if (sweep > 0f) {
                    arcPaint.color = ringColor
                    canvas.drawArc(arcRect, -90f, sweep, false, arcPaint)
                }

                ringCenterPaint.color = centerColor
                ringCenterPaint.textSize = baseCenterSize
                val centerW = ringCenterPaint.measureText(centerText)
                if (centerW > maxCenterW && centerW > 0f) {
                    ringCenterPaint.textSize = baseCenterSize * (maxCenterW / centerW)
                }
                val centerFm = ringCenterPaint.fontMetrics
                val centerBaseline = ringCy - (centerFm.ascent + centerFm.descent) / 2f
                canvas.drawText(centerText, cx, centerBaseline, ringCenterPaint)
                ringCenterPaint.color = textPrimaryColor

                ringLabelPaint.color = labelColor
                ringLabelPaint.textSize = baseLabelSize
                val labelW = ringLabelPaint.measureText(label)
                if (labelW > cellWidth && labelW > 0f) {
                    ringLabelPaint.textSize = baseLabelSize * (cellWidth / labelW)
                }
                val labelFm = ringLabelPaint.fontMetrics
                val labelBaseline = ringTop + ringSize + labelGap - labelFm.ascent
                canvas.drawText(label, cx, labelBaseline, ringLabelPaint)
                ringLabelPaint.color = textPrimaryColor

                if (subText.isNotEmpty()) {
                    ringSubPaint.color = textSecondaryColor
                    ringSubPaint.textSize = baseSubSize
                    val subW = ringSubPaint.measureText(subText)
                    if (subW > cellWidth && subW > 0f) {
                        ringSubPaint.textSize = baseSubSize * (cellWidth / subW)
                    }
                    val subFm = ringSubPaint.fontMetrics
                    val subBaseline = ringTop + ringSize + labelGap + baseLabelH + subGap - subFm.ascent
                    canvas.drawText(subText, cx, subBaseline, ringSubPaint)
                }
                if (sub2Text.isNotEmpty()) {
                    ringSubPaint.color = sub2Color
                    ringSubPaint.textSize = baseSubSize
                    val sub2W = ringSubPaint.measureText(sub2Text)
                    if (sub2W > cellWidth && sub2W > 0f) {
                        ringSubPaint.textSize = baseSubSize * (cellWidth / sub2W)
                    }
                    val sub2Fm = ringSubPaint.fontMetrics
                    val sub2Baseline = ringTop + ringSize + labelGap + baseLabelH + subGap + baseSubH + subGap - sub2Fm.ascent
                    canvas.drawText(sub2Text, cx, sub2Baseline, ringSubPaint)
                    ringSubPaint.color = textSecondaryColor
                }
            }

            val cpuSub2 = if (data.showCpuGpuTemps) {
                if (data.cpuTempDeg >= 0) "${data.cpuTempDeg}°" else "--"
            } else ""
            val gpuSub2 = if (data.showCpuGpuTemps) {
                val deg = if (data.gpuTempDeg >= 0) "${data.gpuTempDeg}°" else "--"
                if (data.gpuTempIsSocFallback) "${strings.socLabel} $deg" else deg
            } else ""

            drawRingCell(
                index = 0,
                fraction = data.cpuLoadPct / 100f,
                ringColor = loadColor(data.cpuLoadPct),
                centerText = "${data.cpuLoadPct}%",
                label = "CPU",
                subText = "${data.cpuFreqMhz}MHz",
                sub2Text = cpuSub2,
                sub2Color = tempValueColor(data.cpuTempC, chip = true)
            )
            drawRingCell(
                index = 1,
                fraction = data.gpuLoadPct / 100f,
                ringColor = loadColor(data.gpuLoadPct),
                centerText = "${data.gpuLoadPct}%",
                label = "GPU",
                subText = FlagshipHudMath.formatFreqMhzText(data.gpuFreqMhz),
                sub2Text = gpuSub2,
                sub2Color = tempValueColor(data.gpuTempC, chip = true)
            )
            drawRingCell(
                index = 2,
                fraction = tempRingFraction(data.tempC),
                ringColor = tempColor(data.tempC),
                centerText = "${data.tempDeg}°",
                label = strings.tempLabel,
                subText = "\u00b0C"
            )
            drawRingCell(
                index = 3,
                fraction = if (data.fps < 0f) 0f else (data.fps / data.refreshHz.coerceAtLeast(1)).coerceIn(0f, 1f),
                ringColor = fpsColor(data.fps, data.refreshHz),
                centerText = if (data.fps < 0f) "--" else data.fps.roundToInt().toString(),
                label = "FPS",
                subText = strings.formatOfHz(data.refreshHz)
            )
            when (data.batteryState) {
                BatteryState.CHARGING -> drawRingCell(
                    index = 4,
                    fraction = data.chargeWatts / 15f,
                    ringColor = greenColor,
                    centerText = "\u26A1+${String.format(Locale.US, "%.1f", data.chargeWatts)}",
                    label = strings.chgLabel,
                    subText = strings.wattsLabel,
                    centerColor = greenColor,
                    labelColor = greenColor
                )
                BatteryState.FULL_PLUGGED -> drawRingCell(
                    index = 4,
                    fraction = 1f,
                    ringColor = greenColor,
                    centerText = "0.0",
                    label = strings.plugLabel,
                    subText = strings.fullLabel,
                    centerColor = greenColor,
                    labelColor = greenColor
                )
                BatteryState.DISCHARGING -> drawRingCell(
                    index = 4,
                    fraction = abs(data.watts) / 10f,
                    ringColor = blueColor,
                    centerText = formatSignedWatts(if (data.watts > 0.005f) -data.watts else 0f),
                    label = strings.powerLabel,
                    subText = strings.wattsLabel
                )
                BatteryState.UNKNOWN -> drawRingCell(
                    index = 4,
                    fraction = 0f,
                    ringColor = textSecondaryColor,
                    centerText = "--",
                    label = strings.powerLabel,
                    subText = strings.naLabel,
                    centerColor = textSecondaryColor
                )
            }

            // Extras footer strip (RAM, Battery %, Ping, FPS Sparkline)
            val hasFooter = data.showBattery || data.showRam || data.showPing || data.showFpsSparkline
            if (hasFooter) {
                val extraSubH = if (data.showCpuGpuTemps) subGap + baseSubH else 0f
                val footerTop = vPad + ringSize + labelGap + baseLabelH + subGap + baseSubH + extraSubH + 6f * d
                val footerH = height - vPad - footerTop
                var fx = hPad
                ringSubPaint.textSize = baseSubSize
                ringSubPaint.textAlign = Paint.Align.LEFT
                val sFm = ringSubPaint.fontMetrics
                val footerCenterY = footerTop + footerH / 2f
                val baselineY = footerCenterY - (sFm.ascent + sFm.descent) / 2f
                val tokenGap = 8f * d

                if (data.showBattery) {
                    val txt = "${strings.batLabel} ${formatBatteryString(data)}"
                    ringSubPaint.color = batteryColor(data.batteryPct, data.batteryState)
                    canvas.drawText(txt, fx, baselineY, ringSubPaint)
                    fx += ringSubPaint.measureText(txt) + tokenGap
                }
                if (data.showRam) {
                    val txt = "${strings.ramLabel} ${OverlayExtrasLogic.formatRamCompact(data.ramInfo)}"
                    ringSubPaint.color = ramColor(data.ramInfo.usedPct)
                    canvas.drawText(txt, fx, baselineY, ringSubPaint)
                    fx += ringSubPaint.measureText(txt) + tokenGap
                }
                if (data.showPing) {
                    val txt = OverlayExtrasLogic.formatPingText(data.pingMs, data.jitterMs, compact = false)
                    ringSubPaint.color = pingColor(data.pingTier)
                    canvas.drawText(txt, fx, baselineY, ringSubPaint)
                    fx += ringSubPaint.measureText(txt) + tokenGap
                }
                if (data.showFpsSparkline) {
                    val availW = (width - hPad - fx).coerceAtLeast(38f * d)
                    val boxW = availW.coerceAtMost(96f * d)
                    val boxX = width - hPad - boxW
                    val lowFps = fpsSparkline.onePctLow
                    if (lowFps >= 0f && boxW >= 72f * d) {
                        val lowTxt = strings.formatOnePctLow("${lowFps.roundToInt()}")
                        val lowW = ringSubPaint.measureText(lowTxt) + 4f * d
                        if (boxX - lowW >= fx - 2f * d) {
                            ringSubPaint.color = textSecondaryColor
                            canvas.drawText(lowTxt, boxX - lowW, baselineY, ringSubPaint)
                        }
                    }
                    drawSparkline(canvas, d, boxX, footerTop + 1f * d, boxW, (footerH - 2f * d).coerceAtLeast(10f * d), drawBox = true)
                }
                ringSubPaint.textAlign = Paint.Align.CENTER
                ringSubPaint.color = textSecondaryColor
            }
        }

        private fun drawDetailed(canvas: Canvas, d: Float) {
            val hPad = 14f * d
            val vPad = 14f * d
            val leftColW = 78f * d
            val colGap = 16f * d
            val ringSize = 66f * d
            val stroke = 6f * d
            val subGap = 4f * d
            val minRingGap = 12f * d

            val baseCenterSize = 16.5f * d
            val baseSubSize = 12f * d * textMul()
            ringSubPaint.textSize = baseSubSize
            val subFm = ringSubPaint.fontMetrics
            val subH = subFm.descent - subFm.ascent

            val textSize = 14.5f * d * textMul()
            val lineHeight = textSize * 1.5f
            val rowCount = detailedRowCount(data)
            val rightColH = rowCount * lineHeight

            val slotHeight = ringSize + subGap + subH
            val minLeftColH = 3f * slotHeight + 2f * minRingGap
            val contentH = maxOf(minLeftColH, rightColH)
            val ringGap = ((contentH - 3f * slotHeight) / 2f).coerceAtLeast(minRingGap)
            val rightTop = vPad + ((contentH - rightColH) / 2f).coerceAtLeast(0f)

            val innerDiameter = (ringSize - 2f * stroke).coerceAtLeast(1f)
            val maxCenterW = innerDiameter * 0.8f
            val cx = hPad + leftColW / 2f

            fun drawStackedRing(
                slot: Int,
                fraction: Float,
                ringColor: Int,
                centerText: String,
                subText: String
            ) {
                val ringTop = vPad + slot * (slotHeight + ringGap)
                val ringCy = ringTop + ringSize / 2f
                val inset = stroke / 2f

                arcRect.set(
                    cx - ringSize / 2f + inset,
                    ringTop + inset,
                    cx + ringSize / 2f - inset,
                    ringTop + ringSize - inset
                )
                canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)
                val sweep = fraction.coerceIn(0f, 1f) * 360f
                if (sweep > 0f) {
                    arcPaint.color = ringColor
                    canvas.drawArc(arcRect, -90f, sweep, false, arcPaint)
                }

                ringCenterPaint.textSize = baseCenterSize
                val centerW = ringCenterPaint.measureText(centerText)
                if (centerW > maxCenterW && centerW > 0f) {
                    ringCenterPaint.textSize = baseCenterSize * (maxCenterW / centerW)
                }
                val centerFm = ringCenterPaint.fontMetrics
                val centerBaseline = ringCy - (centerFm.ascent + centerFm.descent) / 2f
                canvas.drawText(centerText, cx, centerBaseline, ringCenterPaint)

                ringSubPaint.textSize = baseSubSize
                val subW = ringSubPaint.measureText(subText)
                if (subW > leftColW && subW > 0f) {
                    ringSubPaint.textSize = baseSubSize * (leftColW / subW)
                }
                val sFm = ringSubPaint.fontMetrics
                val subBaseline = ringTop + ringSize + subGap - sFm.ascent
                canvas.drawText(subText, cx, subBaseline, ringSubPaint)
            }

            drawStackedRing(
                slot = 0,
                fraction = data.cpuLoadPct / 100f,
                ringColor = loadColor(data.cpuLoadPct),
                centerText = "${data.cpuLoadPct}%",
                subText = "${data.cpuFreqMhz}M"
            )
            drawStackedRing(
                slot = 1,
                fraction = data.gpuLoadPct / 100f,
                ringColor = loadColor(data.gpuLoadPct),
                centerText = "${data.gpuLoadPct}%",
                subText = "${data.gpuFreqMhz}M"
            )
            drawStackedRing(
                slot = 2,
                fraction = tempRingFraction(data.tempC),
                ringColor = tempColor(data.tempC),
                centerText = "${data.tempDeg}°",
                subText = "${strings.tempLabel} \u00b0C"
            )

            val rightLeft = hPad + leftColW + colGap
            detailedTextPaint.textSize = textSize
            detailedBoldPaint.textSize = textSize
            val fm = detailedTextPaint.fontMetrics
            val grayColor = 0xFFAAAAAA.toInt()
            val whiteColor = 0xFFFFFFFF.toInt()

            var rowIdx = 0
            fun rowBaseline(): Float {
                val top = rightTop + rowIdx * lineHeight
                rowIdx++
                return top + (lineHeight - (fm.descent - fm.ascent)) / 2f - fm.ascent
            }

            fun drawLabelValueRow(label: String, value: String, valueColor: Int) {
                val y = rowBaseline()
                detailedTextPaint.color = grayColor
                canvas.drawText(label, rightLeft, y, detailedTextPaint)
                val labelW = detailedTextPaint.measureText(label)
                detailedTextPaint.color = valueColor
                canvas.drawText(value, rightLeft + labelW, y, detailedTextPaint)
            }

            val ddrValue = if (data.ddrMhz == 0L) "--" else "${data.ddrMhz} MHz"
            drawLabelValueRow("DDR  ", ddrValue, whiteColor)

            for (cluster in data.clusters) {
                val headerY = rowBaseline()
                detailedBoldPaint.color = whiteColor
                canvas.drawText("${cluster.label}  ${cluster.freqMhz}MHz", rightLeft, headerY, detailedBoldPaint)

                for (core in cluster.cores) {
                    val coreY = rowBaseline()
                    val pctCol = "${core.loadPct}".padStart(3) + "%"
                    detailedTextPaint.color = grayColor
                    canvas.drawText("$pctCol  ${core.effMhz}M", rightLeft, coreY, detailedTextPaint)
                }
            }

            if (data.showCpuGpuTemps) {
                val cpuT = if (data.cpuTempDeg >= 0) "${data.cpuTempDeg}°" else "--"
                drawLabelValueRow("CPU  ", cpuT, tempValueColor(data.cpuTempC, chip = true))
                val gpuLbl = if (data.gpuTempIsSocFallback) "${strings.socLabel}  " else "GPU  "
                val gpuT = if (data.gpuTempDeg >= 0) "${data.gpuTempDeg}°" else "--"
                drawLabelValueRow(gpuLbl, gpuT, tempValueColor(data.gpuTempC, chip = true))
            }

            val fpsStr = if (data.fps < 0f) "--" else String.format(Locale.US, "%.1f", data.fps)
            drawLabelValueRow("FPS  ", fpsStr, fpsColor(data.fps, data.refreshHz))
            val (pwrStr, pwrColor) = when (data.batteryState) {
                BatteryState.CHARGING -> "\u26A1+${String.format(Locale.US, "%.2f", data.chargeWatts)}W ${strings.chgLabel}" to greenColor
                BatteryState.FULL_PLUGGED -> strings.plugLabel to greenColor
                BatteryState.DISCHARGING -> "${formatSignedWatts(if (data.watts > 0.005f) -data.watts else 0f)}W" to whiteColor
                BatteryState.UNKNOWN -> "--W" to grayColor
            }
            drawLabelValueRow("${strings.pwrShortLabel}  ", pwrStr, pwrColor)

            if (data.showBattery) {
                drawLabelValueRow("${strings.batLabel}  ", formatBatteryString(data), batteryColor(data.batteryPct, data.batteryState))
            }
            if (data.showRam) {
                drawLabelValueRow("${strings.ramLabel}  ", OverlayExtrasLogic.formatRamUsedTotal(data.ramInfo), ramColor(data.ramInfo.usedPct))
            }
            if (data.showPing) {
                drawLabelValueRow("${strings.pingLabel}  ", OverlayExtrasLogic.formatPingText(data.pingMs, data.jitterMs, compact = false), pingColor(data.pingTier))
            }
            if (data.showFpsSparkline) {
                val graphTop = maxOf(vPad + contentH - 32f * d - subH, rightTop + rowIdx * lineHeight + 4f * d)
                val graphW = (width - hPad * 2f).coerceAtLeast(60f * d)
                val graphH = 26f * d
                drawSparkline(canvas, d, hPad, graphTop, graphW, graphH, drawBox = true)
                val lowFps = fpsSparkline.onePctLow
                val lowText = strings.formatOnePctLow(if (lowFps >= 0f) String.format(Locale.US, "%.0f", lowFps) else "--")
                ringSubPaint.textSize = baseSubSize
                ringSubPaint.textAlign = Paint.Align.LEFT
                ringSubPaint.color = textSecondaryColor
                canvas.drawText(lowText, hPad, graphTop + graphH + 3f * d - subFm.ascent, ringSubPaint)
                ringSubPaint.textAlign = Paint.Align.CENTER
            }
        }

        private fun drawSparkline(
            canvas: Canvas,
            d: Float,
            left: Float,
            top: Float,
            w: Float,
            h: Float,
            drawBox: Boolean
        ) {
            if (w <= 4f || h <= 4f) return
            if (drawBox) {
                sparklineBoxRect.set(left, top, left + w, top + h)
                val r = 4f * d
                canvas.drawRoundRect(sparklineBoxRect, r, r, sparklineBoxPaint)
                canvas.drawRoundRect(sparklineBoxRect, r, r, sparklineBoxBorderPaint)
            }
            val count = fpsSparkline.copyChronological(sparklineSamplesScratch)
            if (count < 2) {
                val midY = top + h / 2f
                sparklineLinePaint.color = textSecondaryColor
                canvas.drawLine(left + 2f * d, midY, left + w - 2f * d, midY, sparklineLinePaint)
                return
            }
            val padX = 2f * d
            val padY = 2f * d
            val usableW = (w - padX * 2f).coerceAtLeast(1f)
            val usableH = (h - padY * 2f).coerceAtLeast(1f)
            val minFps = minOf(fpsSparkline.minSample, (data.refreshHz * 0.4f).coerceAtMost(30f))
            val maxFps = maxOf(fpsSparkline.maxSample, data.refreshHz.toFloat(), minFps + 10f)
            val range = (maxFps - minFps).coerceAtLeast(5f)

            val lowFps = fpsSparkline.onePctLow
            if (lowFps >= 0f) {
                val lowNorm = ((lowFps - minFps) / range).coerceIn(0f, 1f)
                val lowY = top + padY + usableH * (1f - lowNorm)
                sparklineLowPaint.color = 0x80FB923C.toInt()
                canvas.drawLine(left + padX, lowY, left + padX + usableW, lowY, sparklineLowPaint)
            }

            sparklinePath.reset()
            val denom = (count - 1).coerceAtLeast(1).toFloat()
            for (i in 0 until count) {
                val px = left + padX + (i / denom) * usableW
                val norm = ((sparklineSamplesScratch[i] - minFps) / range).coerceIn(0f, 1f)
                val py = top + padY + usableH * (1f - norm)
                if (i == 0) sparklinePath.moveTo(px, py) else sparklinePath.lineTo(px, py)
            }
            sparklineLinePaint.color = fpsColor(data.fps, data.refreshHz)
            canvas.drawPath(sparklinePath, sparklineLinePaint)
        }

        private fun formatBatteryString(dData: DisplayData): String {
            if (dData.batteryPct < 0) return "--%"
            val prefix = if (dData.batteryState == BatteryState.CHARGING) "\u26A1" else ""
            return "$prefix${dData.batteryPct}%"
        }

        private fun batteryColor(pct: Int, state: BatteryState): Int = when {
            state == BatteryState.CHARGING || state == BatteryState.FULL_PLUGGED -> greenColor
            pct < 0 -> textSecondaryColor
            pct <= 15 -> redColor
            pct <= 30 -> orangeColor
            else -> textPrimaryColor
        }

        private fun ramColor(usedPct: Int): Int = when {
            usedPct <= 0 -> textSecondaryColor
            usedPct < 70 -> greenColor
            usedPct <= 88 -> orangeColor
            else -> redColor
        }

        private fun pingColor(tier: PingColorTier): Int = when (tier) {
            PingColorTier.GOOD -> greenColor
            PingColorTier.WARN -> orangeColor
            PingColorTier.HIGH -> redColor
            PingColorTier.UNKNOWN -> textSecondaryColor
        }

        private fun fpsColor(fps: Float, refreshHz: Int): Int = when {
            fps < 0f -> 0xFF888888.toInt()
            fps >= 0.85f * refreshHz -> greenColor
            fps >= 0.5f * refreshHz -> orangeColor
            else -> redColor
        }

        private fun loadColor(pct: Int): Int = when {
            pct < 60 -> greenColor
            pct <= 85 -> orangeColor
            else -> redColor
        }

        /**
         * v5.5.5: battery / system temperature, judged the way a hand feels it: 38-40 C is already warm,
         * 41-42 C is getting hot, 43 C and up is very hot. (CPU/GPU chip sensors use [chipTempColor].)
         */
        private fun tempColor(tempC: Float): Int = when {
            tempC < 38f -> greenColor
            tempC < 41f -> amberColor
            tempC < 43f -> orangeColor
            else -> redColor
        }

        private fun chipTempColor(tempC: Float): Int = when {
            tempC < 50f -> greenColor
            tempC <= 70f -> orangeColor
            else -> redColor
        }

        /** v5.5.5: ring fill for battery/system temp. Full at 45 C so 39 C reads as mostly used, not as plenty of headroom. */
        private fun tempRingFraction(tempC: Float): Float = ((tempC - 30f) / 15f).coerceIn(0f, 1f)

        private fun tempValueColor(tempC: Float, chip: Boolean = false): Int =
            if (tempC < 0f || !tempC.isFinite()) textSecondaryColor
            else if (chip) chipTempColor(tempC) else tempColor(tempC)

        private fun formatSignedWatts(watts: Float): String {
            val rounded = (watts * 100f).roundToInt() / 100f
            val normalized = if (rounded == -0.0f) 0.0f else rounded
            val formatted = String.format(Locale.US, "%+.2f", normalized)
            return formatted.replace('-', '\u2212')
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (clickThrough) return false
            val params = this@OverlayController.layoutParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downWinX = params.x
                    downWinY = params.y
                    isDragging = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDragging && (dx * dx + dy * dy > touchSlop * touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val (screenW, screenH) = getScreenSize()
                        val (viewW, viewH) = getMeasuredViewSize(this, screenW, screenH)
                        val maxX = max(0, screenW - viewW)
                        val maxY = max(0, screenH - viewH)
                        params.x = (downWinX + dx).roundToInt().coerceIn(0, maxX)
                        params.y = (downWinY + dy).roundToInt().coerceIn(0, maxY)
                        try {
                            windowManager.updateViewLayout(this, params)
                        } catch (_: Throwable) {
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        isDragging = false
                        val (screenW, screenH) = getScreenSize()
                        val (viewW, viewH) = getMeasuredViewSize(this, screenW, screenH)
                        val freeW = max(0, screenW - viewW)
                        val freeH = max(0, screenH - viewH)
                        var xPm = if (freeW <= 0) 0 else (params.x * 1000f / max(1, freeW)).roundToInt().coerceIn(0, 1000)
                        var yPm = if (freeH <= 0) 0 else (params.y * 1000f / max(1, freeH)).roundToInt().coerceIn(0, 1000)
                        xPm = when {
                            xPm <= 8 -> 0
                            xPm >= 992 -> 1000
                            abs(xPm - 500) <= 8 -> 500
                            else -> xPm
                        }
                        yPm = when {
                            yPm <= 8 -> 0
                            yPm >= 992 -> 1000
                            else -> yPm
                        }
                        val (finalX, finalY) = OverlaySizing.computeWindowOriginPx(
                            screenW, screenH, viewW, viewH, xPm, yPm
                        )
                        params.x = finalX
                        params.y = finalY
                        lastAppliedXPm = xPm
                        lastAppliedYPm = yPm
                        try {
                            windowManager.updateViewLayout(this, params)
                        } catch (_: Throwable) {
                        }
                        val land = screenW > screenH
                        engine.log(
                            LogLevel.INFO,
                            "Overlay",
                            "Drag end: screen ${screenW}x$screenH, overlay ${viewW}x$viewH, raw ${params.x},${params.y} -> $xPm/$yPm pm (${if (land) "landscape" else "portrait"})"
                        )
                        engine.updateConfig {
                            // Save into the slot for the orientation the user dragged in.
                            it.withOverlayPosPm(land, xPm, yPm)
                        }
                    } else {
                        engine.updateConfig {
                            when {
                                it.overlayDetailed -> it.copy(overlayExpanded = false, overlayDetailed = false)
                                it.overlayExpanded -> it.copy(overlayExpanded = false, overlayDetailed = true)
                                else -> it.copy(overlayExpanded = true, overlayDetailed = false)
                            }
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
