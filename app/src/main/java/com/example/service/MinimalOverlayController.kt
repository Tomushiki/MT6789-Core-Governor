package com.example.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.example.governor.GovernorEngine
import com.example.model.BatteryState
import com.example.model.GovernorConfig
import com.example.model.GovernorMode
import com.example.model.TelemetryState
import com.example.model.minimalSizeFor
import com.example.model.minimalXFor
import com.example.model.minimalYFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Tiny always-on-top bars: height follows the clock, colour follows the load. Touches pass through. */
class MinimalOverlayController(
    context: Context,
    private val engine: GovernorEngine,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val interactive = MutableStateFlow(true)
    private var view: BarsView? = null
    private var job: Job? = null
    private var peakW = 0f
    private var hud = Hud()
    private var chargeGrade = -1

    /** What is drawn above the bars. watts: -1 = no reading yet. grade: -1 = none. Temps: -1 = unavailable. */
    private data class Hud(
        val power: Boolean = false, val temps: Boolean = false,
        val watts: Int = -1, val peak: Int = 0,
        val charging: Boolean = false, val full: Boolean = false, val grade: Int = -1,
        val cpu: Int = -1, val gpu: Int = -1, val gpuIsSoc: Boolean = false,
        val battery: Int = -1, val tempMode: Int = 0,
        val clocks: List<MinimalBars.Clock> = emptyList()
    )

    fun setScreenInteractive(on: Boolean) {
        interactive.value = on
    }

    fun start() {
        if (job != null) return
        job = scope.launch(Dispatchers.Main.immediate) {
            combine(
                engine.config,
                engine.telemetry.map { it.activeMode }.distinctUntilChanged(),
                interactive
            ) { cfg, mode, on ->
                val show = cfg.overlayMinimal && !cfg.overlayEnabled && on &&
                    (!cfg.overlayGameOnly || mode == GovernorMode.GAME)
                cfg to show
            }.collectLatest { (cfg, show) ->
                if (!show) {
                    remove()
                } else {
                    // Only listen to telemetry while visible.
                    // StateFlow keeps only the newest value, so waiting here skips the ticks in between.
                    engine.telemetry.collect {
                        if (Settings.canDrawOverlays(appContext)) {
                            hud = readHud(cfg, it)
                            draw(cfg, MinimalBars.quantize(MinimalBars.build(it, cfg.minimalOwnPeak)))
                        }
                        delay(MinimalBars.redrawIntervalMs(cfg.overlayRefreshMs))
                    }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        remove()
    }

    private fun readHud(cfg: GovernorConfig, t: TelemetryState): Hud {
        val charging = t.batteryState.isPluggedOrCharging
        if (!charging && t.liveWatts > peakW) peakW = t.liveWatts
        val inW = if (t.batteryState == BatteryState.CHARGING) t.chargeWatts else 0f
        chargeGrade = if (inW > 0f) MinimalHud.grade(inW, chargeGrade) else -1
        return Hud(
            power = cfg.minimalPower,
            temps = cfg.minimalTemps,
            watts = when {
                charging -> if (inW > 0f) MinimalHud.tenths(inW) else -1
                t.liveWatts > 0f -> MinimalHud.tenths(t.liveWatts)
                else -> -1
            },
            peak = MinimalHud.tenths(peakW),
            charging = charging,
            full = t.batteryState == BatteryState.FULL_PLUGGED,
            grade = chargeGrade,
            cpu = if (t.cpuTempC > 0f) t.cpuTempC.roundToInt() else -1,
            gpu = if (t.gpuTempC > 0f) t.gpuTempC.roundToInt() else -1,
            gpuIsSoc = t.gpuTempIsSocFallback,
            battery = if (t.batteryTempC > 0f) t.batteryTempC.roundToInt() else -1,
            tempMode = cfg.minimalTempMode,
            clocks = if (cfg.minimalClocks) MinimalBars.clocks(t) else emptyList()
        )
    }

    private fun remove() {
        // The peak belongs to one viewing session.
        peakW = 0f
        chargeGrade = -1
        view?.let {
            try {
                wm.removeView(it)
            } catch (_: Throwable) {
            }
        }
        view = null
    }

    private fun draw(cfg: GovernorConfig, bars: List<MinimalBars.Bar>) {
        if (bars.isEmpty()) return
        val metrics = appContext.resources.displayMetrics
        // Same source as the other overlays: window metrics can keep reporting portrait in landscape on some GSIs.
        val bounds = OverlaySizing.getScreenSizePx(wm)
        val landscape = bounds.first > bounds.second
        val unit = metrics.density * cfg.minimalSizeFor(landscape) / 100f
        val barW = 4f * unit
        val gap = 1.5f * unit
        val groups = bars.map { it.group }.distinct().size
        val pad = 2f * unit
        val cpuGroups = bars.filterNot { it.gpu }.map { it.group }.distinct().size
        val barsWidth = bars.sumOf { (barW * MinimalBars.widthFactor(it, cpuGroups)).toDouble() }.toFloat()
        val barsSpan = barsWidth + (bars.size - 1) * gap + (groups - 1) * gap * 4 + pad * 2
        // With clocks on, every group gets an equal column shared by its pill and its bars.
        val count = hud.clocks.size
        val width = if (count == 0) barsSpan.toInt()
        else (pad * 2 + CLOCK_W * unit * count + COLUMN_GAP * unit * (count - 1)).toInt()
        val clockH = if (hud.clocks.isEmpty()) 0f else CLOCK_H * unit
        val powerH = if (hud.power) POWER_H * unit else 0f
        val tempH = if (hud.temps) TEMP_H * unit else 0f
        val height = (25f * unit + powerH + tempH + clockH + pad * 2).toInt()

        val params = WindowManager.LayoutParams(
            width,
            height,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            @Suppress("RtlHardcoded")
            gravity = Gravity.TOP or Gravity.LEFT
            x = ((bounds.first - width).coerceAtLeast(0) * cfg.minimalXFor(landscape) / 1000)
            y = ((bounds.second - height).coerceAtLeast(0) * cfg.minimalYFor(landscape) / 1000)
            // Android 12+ blocks touches under a more opaque pass-through window.
            alpha = 0.8f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val current = view
        val target = current ?: BarsView(appContext)
        target.set(bars, barW, gap, pad, cfg.minimalBgPct, hud, unit)
        try {
            if (current == null) {
                wm.addView(target, params)
                view = target
            } else {
                val old = current.layoutParams as WindowManager.LayoutParams
                if (old.x != params.x || old.y != params.y || old.width != width || old.height != height) {
                    wm.updateViewLayout(current, params)
                }
            }
        } catch (_: Throwable) {
            view = null
        }
    }

    private class BarsView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var bars: List<MinimalBars.Bar> = emptyList()
        private var barW = 0f
        private var gap = 0f
        private var pad = 0f
        private var bgPct = 0
        private var hud = Hud()
        private var unit = 1f
        private val shape = Path()
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }

        fun set(b: List<MinimalBars.Bar>, width: Float, spacing: Float, padding: Float, background: Int, top: Hud, scale: Float) {
            if (b == bars && width == barW && spacing == gap && background == bgPct && top == hud && scale == unit) return
            bars = b
            barW = width
            gap = spacing
            pad = padding
            bgPct = background
            hud = top
            unit = scale
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (bgPct > 0) {
                paint.color = (bgPct * 255 / 100) shl 24
                canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), pad * 2, pad * 2, paint)
            }
            // The bottom strip identifies the group; bars grow upwards from just above it.
            val strip = minOf(barW * 0.5f, 2f * unit)
            val bottom = height - pad - strip * 1.8f
            val top = pad + (if (hud.temps) TEMP_H * unit else 0f) + (if (hud.power) POWER_H * unit else 0f) +
                (if (hud.clocks.isEmpty()) 0f else CLOCK_H * unit)
            val full = bottom - top
            if (hud.temps) drawTemps(canvas, pad)
            if (hud.power) {
                val y = pad + (if (hud.temps) TEMP_H * unit else 0f)
                if (hud.charging) drawCharge(canvas, y) else drawPower(canvas, y)
            }
            if (hud.clocks.isNotEmpty()) drawClocks(canvas, top - CLOCK_H * unit)
            val cpuGroups = bars.filterNot { it.gpu }.map { it.group }.distinct().size
            if (hud.clocks.isNotEmpty()) {
                drawColumns(canvas, bottom, full, strip, cpuGroups)
                return
            }
            var x = pad
            var group = bars.firstOrNull()?.group ?: return
            var groupStart = x
            var previous = bars.first()
            fun drawStrip(bar: MinimalBars.Bar, from: Float, to: Float) {
                paint.color = MinimalBars.groupColor(bar, cpuGroups)
                canvas.drawRect(from, height - pad - strip, to, height - pad, paint)
            }
            for (bar in bars) {
                if (bar.group != group) {
                    drawStrip(previous, groupStart, x - gap)
                    x += gap * 4
                    groupStart = x
                    group = bar.group
                }
                val w = barW * MinimalBars.widthFactor(bar, cpuGroups)
                // The GPU gets rounded tops so it never reads as another core.
                val r = if (bar.gpu) w / 2 else 0f
                val color = MinimalBars.color(bar.load)
                paint.color = (color and 0x00FFFFFF) or (0x40 shl 24)
                canvas.drawRoundRect(x, bottom - full * bar.peak, x + w, bottom, r, r, paint)
                paint.color = color
                canvas.drawRoundRect(x, bottom - full * bar.height, x + w, bottom, r, r, paint)
                x += w + gap
                previous = bar
            }
            drawStrip(previous, groupStart, x - gap)
        }

        /** Large white text with a black outline, shrunk only if it would not fit [maxWidth]. */
        private fun label(
            canvas: Canvas, s: String, x: Float, baseline: Float, align: Paint.Align, size: Float,
            maxWidth: Float = Float.MAX_VALUE
        ) {
            text.textSize = size * unit
            val measured = text.measureText(s)
            if (measured > maxWidth && measured > 0f) text.textSize *= maxWidth / measured
            text.textAlign = align
            text.style = Paint.Style.STROKE
            text.strokeJoin = Paint.Join.ROUND
            text.strokeWidth = unit * 1.8f
            text.color = 0xFF000000.toInt()
            canvas.drawText(s, x, baseline, text)
            text.style = Paint.Style.FILL
            text.color = -1
            canvas.drawText(s, x, baseline, text)
        }

        /** A pill-shaped track with its fill clipped to the same round ends. */
        private fun cell(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, fill: Float, color: Int) {
            val radius = (bottom - top) / 2f
            shape.reset()
            shape.addRoundRect(left, top, right, bottom, radius, radius, Path.Direction.CW)
            paint.color = 0x99000000.toInt()
            canvas.drawPath(shape, paint)
            canvas.save()
            canvas.clipPath(shape)
            paint.color = color
            canvas.drawRect(left, top, left + (right - left) * fill, bottom, paint)
            canvas.restore()
        }

        /** Left edge and width of clock column [i]; pills and bars both use it. */
        private fun column(i: Int): Pair<Float, Float> {
            val space = COLUMN_GAP * unit
            val count = hud.clocks.size
            val w = (width - pad * 2 - space * (count - 1)) / count
            return (pad + i * (w + space)) to w
        }

        /** Each group's bars fill the column under its clock pill edge to edge. */
        private fun drawColumns(canvas: Canvas, bottom: Float, full: Float, strip: Float, cpuGroups: Int) {
            bars.groupBy { it.group }.values.take(hud.clocks.size).forEachIndexed { i, members ->
                val (left, span) = column(i)
                val inner = 1.2f * unit
                val w = (span - inner * (members.size - 1)) / members.size
                members.forEachIndexed { n, bar ->
                    val x = left + n * (w + inner)
                    // The GPU keeps rounded tops, capped so a wide bar does not turn into a dome.
                    val r = if (bar.gpu) minOf(w / 2, 5f * unit) else 0f
                    val color = MinimalBars.color(bar.load)
                    paint.color = (color and 0x00FFFFFF) or (0x40 shl 24)
                    canvas.drawRoundRect(x, bottom - full * bar.peak, x + w, bottom, r, r, paint)
                    paint.color = color
                    canvas.drawRoundRect(x, bottom - full * bar.height, x + w, bottom, r, r, paint)
                }
                paint.color = MinimalBars.groupColor(members.first(), cpuGroups)
                canvas.drawRect(left, height - pad - strip, left + span, height - pad, paint)
            }
        }

        /** White numbers on near-black pills, each underlined in its group's colour. */
        private fun drawClocks(canvas: Canvas, y: Float) {
            val bottom = y + 15f * unit
            hud.clocks.forEachIndexed { i, clock ->
                val (x, pill) = column(i)
                paint.color = 0xE6000000.toInt()
                canvas.drawRoundRect(x, y, x + pill, bottom, 3f * unit, 3f * unit, paint)
                paint.color = clock.color
                canvas.drawRect(x + 4f * unit, bottom - 2.6f * unit, x + pill - 4f * unit, bottom - 1f * unit, paint)
                label(canvas, clock.text, x + pill / 2f, bottom - 4.2f * unit, Paint.Align.CENTER, 10f, pill - 2f * unit)
            }
        }

        private fun drawPower(canvas: Canvas, y: Float) {
            val left = pad
            val right = width - pad
            val barTop = y + 10f * unit
            val barBottom = barTop + 7.5f * unit
            val watts = hud.watts / 10f
            val peak = hud.peak / 10f
            val scale = MinimalHud.scaleW(peak)
            // Markers and the peak line stay clear of the rounded ends.
            fun at(w: Float) = (left + (right - left) * (w / scale)).coerceIn(left + 3f * unit, right - 3f * unit)

            val now = if (hud.watts < 0) "--W" else "${watts}W"
            label(canvas, now, left, y + 8.5f * unit, Paint.Align.LEFT, 10f)
            if (hud.peak > 0) label(canvas, "PK $peak", right, y + 8.5f * unit, Paint.Align.RIGHT, 8f)

            val fill = if (hud.watts > 0) (watts / scale).coerceIn(0f, 1f) else 0f
            cell(canvas, left, barTop, right, barBottom, fill, MinimalBars.color(MinimalHud.heat(watts)))
            if (hud.peak > 0) {
                val px = at(peak)
                paint.color = -1
                canvas.drawRect(px - unit * 0.6f, barTop, px + unit * 0.6f, barBottom, paint)
            }
            for (mark in MinimalHud.markers(scale)) {
                label(canvas, mark.toString(), at(mark.toFloat()), barBottom - unit * 1.1f, Paint.Align.CENTER, 7.5f)
            }
        }

        /** Watts into the battery, the grade's name, and one lit segment per grade reached. */
        private fun drawCharge(canvas: Canvas, y: Float) {
            val left = pad
            val right = width - pad
            val barTop = y + 10f * unit
            val barBottom = barTop + 7.5f * unit
            val half = (right - left - unit * 2) / 2f
            val now = when {
                hud.full -> "FULL"
                hud.watts < 0 -> "\u26A1--W"
                else -> "\u26A1${hud.watts / 10f}W"
            }
            label(canvas, now, left, y + 8.5f * unit, Paint.Align.LEFT, 10f, half)
            val grade = MinimalHud.GRADES.getOrNull(hud.grade)
            if (grade != null) label(canvas, grade.label, right, y + 8.5f * unit, Paint.Align.RIGHT, 9f, half)

            val count = MinimalHud.GRADES.size
            val space = unit
            val segment = (right - left - space * (count - 1)) / count
            for (i in 0 until count) {
                val x = left + i * (segment + space)
                val lit = hud.full || i <= hud.grade
                val color = if (hud.full) 0xFF2ED573.toInt() else grade?.color ?: 0
                cell(canvas, x, barTop, x + segment, barBottom, if (lit) 1f else 0f, color)
            }
        }

        private fun drawTemps(canvas: Canvas, y: Float) {
            val gpuName = if (hud.gpuIsSoc) "S" else "G"
            val gap = 1.2f * unit
            fun chip(name: String, c: Int, left: Float, right: Float) = drawTemp(
                canvas, name, c, MinimalHud.tempFill(c.toFloat()), MinimalHud.tempHeat(c.toFloat()), left, right, y
            )
            fun battery(name: String, left: Float, right: Float) = drawTemp(
                canvas, name, hud.battery, MinimalHud.batteryFill(hud.battery.toFloat()),
                MinimalHud.batteryHeat(hud.battery.toFloat()), left, right, y
            )
            when (hud.tempMode) {
                1 -> battery("BAT ", pad, width - pad)
                2 -> {
                    val w = (width - pad * 2 - gap * 2) / 3f
                    chip("C", hud.cpu, pad, pad + w)
                    chip(gpuName, hud.gpu, pad + w + gap, pad + w * 2 + gap)
                    battery("B", width - pad - w, width - pad)
                }
                else -> {
                    val w = (width - pad * 2 - gap) / 2f
                    chip("C ", hud.cpu, pad, pad + w)
                    chip("$gpuName ", hud.gpu, width - pad - w, width - pad)
                }
            }
        }

        private fun drawTemp(
            canvas: Canvas, name: String, c: Int, fill: Float, heat: Float, left: Float, right: Float, y: Float
        ) {
            val bottom = y + 10f * unit
            cell(canvas, left, y, right, bottom, if (c >= 0) fill else 0f, MinimalBars.color(heat))
            val value = if (c >= 0) "$name$c\u00B0" else "$name--"
            label(canvas, value, (left + right) / 2f, bottom - unit * 1.8f, Paint.Align.CENTER, 9f, right - left - unit)
        }
    }

    private companion object {
        const val POWER_H = 19f
        const val TEMP_H = 11.5f
        const val CLOCK_H = 17f
        const val CLOCK_W = 28f
        const val COLUMN_GAP = 3f
    }
}
