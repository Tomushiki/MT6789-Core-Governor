package com.example.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.example.governor.GovernorEngine
import com.example.model.GovernorConfig
import com.example.model.GovernorMode
import com.example.model.minimalSizeFor
import com.example.model.minimalXFor
import com.example.model.minimalYFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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
                    engine.telemetry.collect { if (Settings.canDrawOverlays(appContext)) draw(cfg, MinimalBars.build(it, cfg.minimalOwnPeak)) }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        remove()
    }

    private fun remove() {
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
        val width = (barsWidth + (bars.size - 1) * gap + (groups - 1) * gap * 4 + pad * 2).toInt()
        val height = (25f * unit + pad * 2).toInt()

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
        target.set(bars, barW, gap, pad, cfg.minimalBgPct)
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

        fun set(b: List<MinimalBars.Bar>, width: Float, spacing: Float, padding: Float, background: Int) {
            if (b == bars && width == barW && spacing == gap && background == bgPct) return
            bars = b
            barW = width
            gap = spacing
            pad = padding
            bgPct = background
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (bgPct > 0) {
                paint.color = (bgPct * 255 / 100) shl 24
                canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), pad * 2, pad * 2, paint)
            }
            // The bottom strip identifies the group; bars grow upwards from just above it.
            val strip = barW * 0.5f
            val bottom = height - pad - strip * 1.8f
            val full = bottom - pad
            val cpuGroups = bars.filterNot { it.gpu }.map { it.group }.distinct().size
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
    }
}
