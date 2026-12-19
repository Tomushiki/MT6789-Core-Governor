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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.example.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.example.R
import com.example.model.GameNotificationMode
import com.example.model.GovernorConfig
import com.example.model.GovernorMode
import com.example.model.ModeOverride
import com.example.model.PresetItem
import com.example.model.TelemetryState
import kotlin.math.min
import kotlin.math.roundToInt

private const val GT_GREEN = 0xFF3DE000.toInt()
private const val GT_RED = 0xFFFF3B30.toInt()
private const val GT_PANEL = 0xF0171A1F.toInt()
private const val GT_TILE = 0xFF262A31.toInt()
private const val GT_TEXT = 0xFFE6E9EE.toInt()
private const val GT_TEXT_DIM = 0xFF8E949E.toInt()

/** Built-in presets behind the Power-saving / Balanced / GT selector, in that order. */
private val GT_LEVEL_IDS = listOf("builtin_cool", "builtin_balanced", "builtin_gaming")

/**
 * v7.4 second flagship HUD, styled after the Realme "GT Boost" game space: a slim vertical tab rail
 * (Performance / Tools), a dark rounded panel with frame-rate / battery / network gauges, a
 * Power-saving / Balanced / GT selector (green, turns red in GT), a touch-response switch and a
 * Tools tab with a live status row, brightness / volume sliders and a 3-column tile grid.
 *
 * Every control maps to an existing CoreGovernor action; nothing here writes to the system itself.
 */
@SuppressLint("ViewConstructor")
class GtBoostHudView(
    context: Context,
    private val onDismiss: () -> Unit,
    private val onNavigateHome: () -> Unit,
    private val onNavigateHudSettings: () -> Unit,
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
    private val onBrightnessPreview: (Int) -> Unit,
    private val onBrightnessCommit: (Int) -> Unit,
    private val onVolumeChange: (Int) -> Unit,
    initialPresets: List<PresetItem>
) : FrameLayout(context), QuickHudView {

    override val asView: View get() = this
    override var onRevealed: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).roundToInt()

    // ---- state -------------------------------------------------------------------------------
    private var presets: List<PresetItem> = initialPresets
    private var lastConfig: GovernorConfig? = null
    private var lastActiveMode: GovernorMode? = null
    private var lastModeOverride: ModeOverride? = null
    private var supportedRefreshRates: List<Int> = emptyList()
    private var tab = 0 // 0 = Performance, 1 = Tools
    private var level = -1 // 0 saver, 1 balanced, 2 GT, -1 custom
    private var ultraTouch = false
    private var ramFlashUntilMs = 0L
    private var revealed = false
    private var draggingSlider = false

    private var fpsValue = -1f
    private var pingMs = -1
    private var tempC = 0f
    private var batteryPct = -1
    private var charging = false
    private var pingProtocol = ""

    private val accent: Int get() = if (level == 2) GT_RED else GT_GREEN

    // ---- views -------------------------------------------------------------------------------
    private val fpsGauge = RingGaugeView(context)
    private val pingGauge = RingGaugeView(context)
    private val batteryValue = TextView(context)
    private val levelViews = ArrayList<TextView>(3)
    private val touchSmart = TextView(context)
    private val touchUltra = TextView(context)
    private val refreshChip = TextView(context)
    private val keepBanner = TextView(context)
    private val tabPerf = TextView(context)
    private val tabTools = TextView(context)
    private val hexButton = TextView(context)
    private val perfPage = LinearLayout(context)
    private val toolsPage = LinearLayout(context)
    private val statNet = TextView(context)
    private val statFps = TextView(context)
    private val statTemp = TextView(context)
    private val brightnessBar = SeekBar(context)
    private val volumeBar = SeekBar(context)
    private val row = LinearLayout(context)
    private val panelScroll = ScrollView(context)
    private val panelFrame = FrameLayout(context)

    private class Tile(
        val root: LinearLayout,
        val glyph: TextView,
        val label: TextView,
        var active: Boolean = false,
        var enabled: Boolean = true
    )

    private val tiles = ArrayList<Tile>(12)

    init {
        setBackgroundColor(0x66000000)
        isClickable = true
        setOnClickListener { onDismiss() }
        buildRail()
        buildPerformancePage()
        buildToolsPage()
        buildPanel()
        row.isClickable = true // taps inside the HUD must not dismiss it
        addView(
            row,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                marginStart = dp(20)
            }
        )
        render()
    }

    // ---- QuickHudView ------------------------------------------------------------------------

    override fun ensureVisible() {
        revealed = true
        onRevealed?.invoke()
    }

    override fun setSupportedRefreshRates(rates: List<Int>) {
        supportedRefreshRates = rates
        lastConfig?.let { refreshChipState(it) }
    }

    override fun setInitialSliders(brightnessPct: Int, volumePct: Int) {
        brightnessBar.progress = brightnessPct.coerceIn(0, 100)
        volumeBar.progress = volumePct.coerceIn(0, 100)
    }

    override fun updateTelemetry(t: TelemetryState, timeRemainingMin: Int) {
        fpsValue = t.fps
        tempC = t.temperatureC
        batteryPct = t.batteryPct
        charging = t.batteryState.isPluggedOrCharging
        if (t.activeMode != lastActiveMode || t.modeOverride != lastModeOverride) {
            lastActiveMode = t.activeMode
            lastModeOverride = t.modeOverride
            lastConfig?.let { refreshTiles(it) }
        }
        renderLive()
    }

    override fun updateDynamicStatus(
        clockText: String,
        netSpeedBytesPerSec: Long,
        pingSnap: PingSnapshot,
        showPing: Boolean,
        colorTrialPending: Boolean
    ) {
        pingMs = pingSnap.pingMs
        pingProtocol = pingSnap.protocol
        val wantKeep = if (colorTrialPending) View.VISIBLE else View.GONE
        if (keepBanner.visibility != wantKeep) keepBanner.visibility = wantKeep
        if (ramFlashUntilMs > 0L && System.currentTimeMillis() >= ramFlashUntilMs) {
            ramFlashUntilMs = 0L
            lastConfig?.let { refreshTiles(it) }
        }
        renderLive()
    }

    override fun updateConfig(cfg: GovernorConfig, currentPresets: List<PresetItem>) {
        lastConfig = cfg
        presets = currentPresets
        level = levelOf(cfg)
        ultraTouch = cfg.afterburn.enabled
        render()
        refreshChipState(cfg)
        refreshTiles(cfg)
    }

    // ---- layout ------------------------------------------------------------------------------

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val panelW = min(dp(310), w - dp(64 + 20 + 24)).coerceAtLeast(dp(220))
        val panelH = min(h - dp(24), dp(340)).coerceAtLeast(dp(160))
        panelFrame.layoutParams = LinearLayout.LayoutParams(panelW, panelH).apply { marginStart = dp(8) }
        row.requestLayout()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (!revealed && width > 0 && height > 0) {
            revealed = true
            post { onRevealed?.invoke() }
        }
    }

    private fun buildRail() {
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL

        val rail = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = bg(GT_PANEL, 28)
            setPadding(dp(4), dp(14), dp(4), dp(14))
        }
        configureTab(tabPerf, "◔", context.getString(R.string.gt_hud_tab_performance)) { setTab(0) }
        configureTab(tabTools, "▦", context.getString(R.string.gt_hud_tab_tools)) { setTab(1) }
        hexButton.apply {
            text = "⬢"
            textSize = 30f
            gravity = Gravity.CENTER
            setOnClickListener { onNavigateHome() }
        }
        val edit = TextView(context).apply {
            text = "✎"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(GT_TEXT)
            background = bg(0xFF3A3F47.toInt(), 22)
            setOnClickListener { onNavigateHudSettings() }
        }
        rail.addView(tabPerf, LinearLayout.LayoutParams(dp(60), ViewGroup.LayoutParams.WRAP_CONTENT))
        rail.addView(
            tabTools,
            LinearLayout.LayoutParams(dp(60), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        )
        rail.addView(
            hexButton,
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { topMargin = dp(26) }
        )
        rail.addView(
            edit,
            LinearLayout.LayoutParams(dp(36), dp(36)).apply { topMargin = dp(14) }
        )
        row.addView(rail, LinearLayout.LayoutParams(dp(68), ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun configureTab(v: TextView, glyph: String, name: String, onClick: () -> Unit) {
        v.apply {
            text = "$glyph\n$name"
            textSize = 10.5f
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener { onClick() }
        }
    }

    private fun buildPanel() {
        panelScroll.isVerticalScrollBarEnabled = false
        val holder = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        holder.addView(
            keepBanner.apply {
                text = context.getString(R.string.gt_hud_keep_colour)
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(0xFF101216.toInt())
                background = bg(0xFFFFD54F.toInt(), 10)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                visibility = View.GONE
                setOnClickListener { onConfirmColorTrial() }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(10), dp(10), dp(10), 0) }
        )
        holder.addView(perfPage)
        holder.addView(toolsPage)
        panelScroll.addView(holder)
        panelFrame.background = bg(GT_PANEL, 26)
        panelFrame.isClickable = true
        panelFrame.addView(
            panelScroll,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        row.addView(panelFrame, LinearLayout.LayoutParams(dp(300), dp(300)).apply { marginStart = dp(8) })
    }

    private fun buildPerformancePage() {
        perfPage.orientation = LinearLayout.VERTICAL
        perfPage.setPadding(dp(14), dp(8), dp(14), dp(14))

        perfPage.addView(
            label(context.getString(R.string.gt_hud_title), 10f, GT_TEXT_DIM, bold = true).apply {
                gravity = Gravity.CENTER
                letterSpacing = 0.25f
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val gauges = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fpsGauge.labelText = context.getString(R.string.gt_hud_frame_rate)
        fpsGauge.unitText = "fps"
        pingGauge.labelText = context.getString(R.string.gt_hud_network)
        pingGauge.unitText = "ms"
        gauges.addView(fpsGauge, LinearLayout.LayoutParams(0, dp(92), 1.25f))
        val center = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        center.addView(
            label(context.getString(R.string.gt_hud_battery), 10.5f, GT_TEXT_DIM).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        batteryValue.apply {
            textSize = 15f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(GT_TEXT)
        }
        center.addView(
            batteryValue,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        gauges.addView(center, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        gauges.addView(pingGauge, LinearLayout.LayoutParams(0, dp(92), 1.25f))
        perfPage.addView(
            gauges,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6) }
        )

        // Power-saving / Balanced / GT selector
        val seg = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = bg(0xFF22262C.toInt(), 22)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val names = listOf(
            context.getString(R.string.gt_hud_level_saver),
            context.getString(R.string.gt_hud_level_balanced),
            context.getString(R.string.gt_hud_level_gt)
        )
        for (i in names.indices) {
            val v = TextView(context).apply {
                text = names[i]
                textSize = 12f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(4), dp(8), dp(4), dp(8))
                setOnClickListener { selectLevel(i) }
            }
            levelViews += v
            seg.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        perfPage.addView(
            seg,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10) }
        )

        perfPage.addView(
            label(context.getString(R.string.gt_hud_touch_title), 13f, GT_TEXT, bold = true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(14) }
        )
        perfPage.addView(label(context.getString(R.string.gt_hud_touch_desc), 10f, GT_TEXT_DIM))

        val touchRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        touchSmart.apply {
            text = context.getString(R.string.gt_hud_touch_smart)
            gravity = Gravity.CENTER
            textSize = 12f
            setPadding(dp(4), dp(10), dp(4), dp(10))
            setOnClickListener { if (ultraTouch) onToggleAfterburn() }
        }
        touchUltra.apply {
            text = context.getString(R.string.gt_hud_touch_ultra)
            gravity = Gravity.CENTER
            textSize = 12f
            maxLines = 2
            setPadding(dp(4), dp(10), dp(4), dp(10))
            setOnClickListener { if (!ultraTouch) onToggleAfterburn() }
        }
        touchRow.addView(
            touchSmart,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) }
        )
        touchRow.addView(
            touchUltra,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply { marginStart = dp(5) }
        )
        perfPage.addView(
            touchRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8) }
        )

        perfPage.addView(
            label(context.getString(R.string.gt_hud_refresh_title), 13f, GT_TEXT, bold = true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(14) }
        )
        refreshChip.apply {
            gravity = Gravity.CENTER
            textSize = 12f
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener { onCycleRefreshHz() }
        }
        perfPage.addView(
            refreshChip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8) }
        )
    }

    private fun buildToolsPage() {
        toolsPage.orientation = LinearLayout.VERTICAL
        toolsPage.setPadding(dp(14), dp(10), dp(14), dp(14))

        val stats = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        fun statColumn(title: String, value: TextView) {
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(label(title, 10.5f, GT_TEXT))
            value.apply {
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
            }
            col.addView(value)
            stats.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        statColumn(context.getString(R.string.gt_hud_network), statNet)
        statColumn(context.getString(R.string.gt_hud_frame_rate), statFps)
        statColumn(context.getString(R.string.gt_hud_temperature), statTemp)
        toolsPage.addView(
            stats,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        toolsPage.addView(
            sliderRow("☀", brightnessBar, onChange = { p, fromUser -> if (fromUser) onBrightnessPreview(p) },
                onDone = { p -> onBrightnessCommit(p) }),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8) }
        )
        toolsPage.addView(
            sliderRow("♪", volumeBar, onChange = { p, fromUser -> if (fromUser) onVolumeChange(p) }, onDone = { }),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val specs = listOf(
            Triple("◐", { onCycleMode() }, 0),
            Triple("✦", { onToggleAfterburn() }, 1),
            Triple("↻", { onCycleRefreshHz() }, 2),
            Triple("✉", { onCycleNotifications() }, 3),
            Triple("☀", { onToggleBrightnessLock() }, 4),
            Triple("✧", {
                ramFlashUntilMs = System.currentTimeMillis() + 900L
                lastConfig?.let { refreshTiles(it) }
                onCleanRam()
            }, 5),
            Triple("◎", { onTogglePingHud() }, 6),
            Triple("▤", { onToggleStatsHud() }, 7),
            Triple("✛", { onToggleCrosshair() }, 8),
            Triple("◑", { onToggleFilter() }, 9),
            Triple("◈", { onToggleColour() }, 10),
            Triple("☞", { onToggleTouchThrough() }, 11)
        )
        for (s in specs) tiles += createTile(s.first, s.second)

        var idx = 0
        while (idx < tiles.size) {
            val r = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 3) {
                if (idx < tiles.size) {
                    r.addView(
                        tiles[idx++].root,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
                    )
                } else {
                    r.addView(View(context), LinearLayout.LayoutParams(0, dp(1), 1f))
                }
            }
            toolsPage.addView(
                r,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
    }

    private fun sliderRow(
        glyph: String,
        bar: SeekBar,
        onChange: (Int, Boolean) -> Unit,
        onDone: (Int) -> Unit
    ): LinearLayout {
        val r = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg(0xFF22262C.toInt(), 20)
            setPadding(dp(10), dp(2), dp(10), dp(2))
        }
        r.addView(label(glyph, 16f, GT_TEXT), LinearLayout.LayoutParams(dp(26), ViewGroup.LayoutParams.WRAP_CONTENT))
        bar.max = 100
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) = onChange(progress, fromUser)
            override fun onStartTrackingTouch(sb: SeekBar) { draggingSlider = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                draggingSlider = false
                onDone(sb.progress)
            }
        })
        r.addView(bar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(6)
        r.layoutParams = lp
        return r
    }

    private fun createTile(glyph: String, onClick: () -> Unit): Tile {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(2), dp(9), dp(2), dp(8))
            setOnClickListener { onClick() }
        }
        val g = label(glyph, 19f, GT_TEXT_DIM).apply { gravity = Gravity.CENTER }
        val l = label("", 10f, GT_TEXT_DIM).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        box.addView(g)
        box.addView(l)
        val t = Tile(box, g, l)
        box.background = bg(GT_TILE, 14)
        return t
    }

    // ---- state -> views ----------------------------------------------------------------------

    private fun setTab(t: Int) {
        tab = t
        render()
    }

    private fun selectLevel(i: Int) {
        val p = presets.firstOrNull { it.id == GT_LEVEL_IDS[i] } ?: return
        level = i
        render()
        onSelectPreset(p)
    }

    private fun levelOf(cfg: GovernorConfig): Int {
        for (i in GT_LEVEL_IDS.indices) {
            val p = presets.firstOrNull { it.id == GT_LEVEL_IDS[i] } ?: continue
            val c = p.config
            if (c.gameMode == cfg.gameMode && c.normalMode == cfg.normalMode &&
                c.powerThrottle == cfg.powerThrottle && c.tempThrottle == cfg.tempThrottle
            ) return i
        }
        return -1
    }

    /** Re-applies everything that depends on the tab, the power level or the accent colour. */
    private fun render() {
        val a = accent
        perfPage.visibility = if (tab == 0) View.VISIBLE else View.GONE
        toolsPage.visibility = if (tab == 1) View.VISIBLE else View.GONE
        tabPerf.setTextColor(if (tab == 0) a else GT_TEXT_DIM)
        tabTools.setTextColor(if (tab == 1) a else GT_TEXT_DIM)
        hexButton.setTextColor(a)

        for (i in levelViews.indices) {
            val sel = i == level
            levelViews[i].background = if (sel) bg(a, 18) else null
            levelViews[i].setTextColor(if (sel) 0xFF0B0D10.toInt() else GT_TEXT)
        }
        touchSmart.background = bgTouch(!ultraTouch, a)
        touchSmart.setTextColor(if (!ultraTouch) a else GT_TEXT)
        touchUltra.background = bgTouch(ultraTouch, a)
        touchUltra.setTextColor(if (ultraTouch) a else GT_TEXT)

        fpsGauge.accent = a
        pingGauge.accent = a
        fpsGauge.invalidate()
        pingGauge.invalidate()
        brightnessBar.progressTintList = ColorStateList.valueOf(a)
        brightnessBar.thumbTintList = ColorStateList.valueOf(a)
        volumeBar.progressTintList = ColorStateList.valueOf(a)
        volumeBar.thumbTintList = ColorStateList.valueOf(a)
        statNet.setTextColor(a)
        statFps.setTextColor(a)
        statTemp.setTextColor(a)
        lastConfig?.let { refreshTiles(it) }
        renderLive()
    }

    private fun renderLive() {
        val maxHz = (supportedRefreshRates.maxOrNull() ?: 120).coerceAtLeast(60)
        val fpsText = if (fpsValue >= 0f) fpsValue.roundToInt().toString() else "--"
        fpsGauge.valueText = fpsText
        fpsGauge.fraction = if (fpsValue >= 0f) fpsValue / maxHz else 0f
        val pingText = if (pingMs >= 0) pingMs.toString() else "--"
        pingGauge.valueText = pingText
        pingGauge.unitText = if (pingProtocol.isNotBlank()) "ms · $pingProtocol" else "ms"
        pingGauge.fraction = if (pingMs >= 0) 1f - (pingMs.coerceAtMost(200) / 200f) else 0f
        fpsGauge.invalidate()
        pingGauge.invalidate()
        batteryValue.text = when {
            batteryPct < 0 -> "--%"
            charging -> "⚡$batteryPct%"
            else -> "$batteryPct%"
        }
        statNet.text = if (pingMs >= 0) "$pingMs ms" else "-- ms"
        statFps.text = if (fpsValue >= 0f) "$fpsText fps" else "-- fps"
        statTemp.text = if (tempC > 0f) "${tempC.roundToInt()}°C" else "--°C"
    }

    private fun refreshChipState(cfg: GovernorConfig) {
        val enabled = supportedRefreshRates.size >= 2
        val text = when {
            !cfg.adaptiveRefreshEnabled -> context.getString(R.string.gt_hud_refresh_auto)
            cfg.adaptiveActiveHz > 0 && cfg.adaptiveIdleHz == cfg.adaptiveActiveHz -> "${cfg.adaptiveActiveHz} Hz"
            else -> context.getString(R.string.hud_tile_refresh)
        }
        refreshChip.text = text
        refreshChip.alpha = if (enabled) 1f else 0.45f
        refreshChip.isClickable = enabled
        refreshChip.setTextColor(accent)
        refreshChip.background = bgTouch(true, accent)
    }

    private fun refreshTiles(cfg: GovernorConfig) {
        if (tiles.size < 12) return
        val hud = cfg.gameHud
        val modeActive = cfg.modeOverride == ModeOverride.FORCE_GAME ||
            (lastActiveMode ?: GovernorMode.GAME) == GovernorMode.GAME
        val modeLabel = when (cfg.modeOverride) {
            ModeOverride.AUTO -> context.getString(R.string.hud_tile_mode)
            ModeOverride.FORCE_GAME -> context.getString(R.string.mode_game)
            ModeOverride.FORCE_NORMAL -> context.getString(R.string.mode_normal)
        }
        setTile(0, modeActive, modeLabel)
        setTile(1, cfg.afterburn.enabled, context.getString(R.string.hud_tile_afterburn))
        val refreshActive = cfg.adaptiveRefreshEnabled && supportedRefreshRates.size >= 2
        val refreshLabel = when {
            !cfg.adaptiveRefreshEnabled -> context.getString(R.string.hud_tile_refresh_auto)
            cfg.adaptiveActiveHz > 0 && cfg.adaptiveIdleHz == cfg.adaptiveActiveHz -> "${cfg.adaptiveActiveHz}Hz"
            else -> context.getString(R.string.hud_tile_refresh)
        }
        setTile(2, refreshActive, refreshLabel, enabled = supportedRefreshRates.size >= 2)
        val notifLabel = when (hud.notifSuppressMode) {
            GameNotificationMode.OFF -> context.getString(R.string.hud_tile_notif_off)
            GameNotificationMode.DND -> context.getString(R.string.hud_tile_notif_dnd)
            GameNotificationMode.HEADS_UP_ONLY -> context.getString(R.string.hud_tile_notif_headsup)
        }
        setTile(3, hud.notifSuppressMode != GameNotificationMode.OFF, notifLabel)
        setTile(4, hud.brightnessLockEnabled, context.getString(R.string.hud_tile_bright_lock))
        setTile(5, System.currentTimeMillis() < ramFlashUntilMs, context.getString(R.string.hud_tile_clean_ram))
        setTile(6, cfg.overlayShowPing, context.getString(R.string.hud_tile_ping))
        setTile(7, cfg.overlayEnabled, context.getString(R.string.hud_tile_stats))
        setTile(8, hud.crosshairEnabled, context.getString(R.string.hud_tile_crosshair))
        setTile(9, hud.filterEnabled, context.getString(R.string.hud_tile_filter))
        setTile(10, hud.color.enabled, context.getString(R.string.hud_tile_colour))
        setTile(11, hud.touchThrough, context.getString(R.string.hud_tile_touch))
    }

    private fun setTile(index: Int, active: Boolean, labelText: String, enabled: Boolean = true) {
        val t = tiles[index]
        t.active = active
        t.enabled = enabled
        t.root.background = if (active && enabled) bg(0xFF2E3A2A.toInt(), 14, accent, 1) else bg(GT_TILE, 14)
        t.glyph.setTextColor(if (active && enabled) accent else GT_TEXT_DIM)
        t.label.setTextColor(if (active && enabled) GT_TEXT else GT_TEXT_DIM)
        t.root.alpha = if (enabled) 1f else 0.45f
        t.root.isClickable = enabled
        if (t.label.text?.toString() != labelText) t.label.text = labelText
    }

    // ---- small helpers -----------------------------------------------------------------------

    private fun bg(fill: Int, radiusDp: Int, stroke: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != 0) setStroke(dp(strokeDp.coerceAtLeast(1)), stroke)
        }

    private fun bgTouch(selected: Boolean, accentColor: Int): GradientDrawable =
        if (selected) bg(0xFF22262C.toInt(), 12, accentColor, 2) else bg(0xFF22262C.toInt(), 12)

    private fun label(s: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(context).apply {
            text = s
            textSize = sizeSp
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    /** Circular gauge: a 270-degree track with a coloured progress arc, a big value and a small label. */
    private class RingGaugeView(context: Context) : View(context) {
        var accent: Int = GT_GREEN
        var fraction: Float = 0f
        var valueText: String = "--"
        var unitText: String = ""
        var labelText: String = ""

        private val d = resources.displayMetrics.density
        private val rect = RectF()
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = 0x33FFFFFF
        }
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = GT_TEXT
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
        }
        private val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = GT_TEXT_DIM
            textAlign = Paint.Align.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            val stroke = 5f * d
            track.strokeWidth = stroke
            arc.strokeWidth = stroke
            arc.color = accent
            val size = min(width, height).toFloat()
            val cx = width / 2f
            val cy = height / 2f
            val half = size / 2f - stroke
            rect.set(cx - half, cy - half, cx + half, cy + half)
            canvas.drawArc(rect, 135f, 270f, false, track)
            val sweep = 270f * fraction.coerceIn(0f, 1f)
            if (sweep > 0f) canvas.drawArc(rect, 135f, sweep, false, arc)

            smallPaint.textSize = 10f * d
            canvas.drawText(labelText, cx, cy - 16f * d, smallPaint)
            valuePaint.textSize = 24f * d
            canvas.drawText(valueText, cx, cy + 10f * d, valuePaint)
            smallPaint.textSize = 10f * d
            canvas.drawText(unitText, cx, cy + 26f * d, smallPaint)
        }
    }
}
