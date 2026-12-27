package com.example.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import com.example.governor.GovernorEngine
import com.example.model.GovernorConfig
import com.example.model.GovernorMode
import com.example.model.fpsPillPosFor
import com.example.model.withFpsPillPos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** Tiny FPS pill: drag it anywhere, it can snap to an edge and dim after a few seconds. */
class FpsPillController(
    context: Context,
    private val engine: GovernorEngine,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val interactive = MutableStateFlow(true)
    private var view: PillView? = null
    private var job: Job? = null

    /** The pill's own settings, so unrelated config writes do not wake a dimmed pill. */
    private data class Look(
        val show: Boolean, val locked: Boolean, val snap: Boolean, val size: Int, val bg: Int,
        val fadeSec: Int, val dim: Int, val portrait: Pair<Int, Int>, val landscape: Pair<Int, Int>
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
            ) { c: GovernorConfig, mode, on ->
                Look(
                    c.fpsPill && on && (!c.fpsPillGameOnly || mode == GovernorMode.GAME),
                    c.fpsPillLocked, c.fpsPillSnap, c.fpsPillSizePct, c.fpsPillBgPct,
                    c.fpsPillFadeSec, c.fpsPillDimPct, c.fpsPillPosFor(false), c.fpsPillPosFor(true)
                )
            }.distinctUntilChanged().collectLatest { look ->
                if (!look.show) {
                    remove()
                } else {
                    var first = true
                    engine.telemetry.collect {
                        if (Settings.canDrawOverlays(appContext)) {
                            draw(look, it.fps)
                            if (first) view?.wake()
                            first = false
                        }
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

    private fun remove() {
        view?.let {
            it.cancelFade()
            try {
                wm.removeView(it)
            } catch (_: Throwable) {
            }
        }
        view = null
    }

    private fun draw(look: Look, fps: Float) {
        val current = view
        val target = current ?: PillView(appContext)
        target.look = look
        target.setFps(if (fps < 0f) "--" else fps.roundToInt().toString())
        if (target.dragging) return

        val unit = appContext.resources.displayMetrics.density * look.size / 100f
        target.setUnit(unit)
        val width = target.pillWidth
        val height = target.pillHeight
        val bounds = OverlaySizing.getScreenSizePx(wm)
        val pos = if (bounds.first > bounds.second) look.landscape else look.portrait
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (look.locked) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

        val params = WindowManager.LayoutParams(
            width,
            height,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            @Suppress("RtlHardcoded")
            gravity = Gravity.TOP or Gravity.LEFT
            x = (bounds.first - width).coerceAtLeast(0) * pos.first / 1000
            y = (bounds.second - height).coerceAtLeast(0) * pos.second / 1000
            // Android 12+ blocks touches under a more opaque pass-through window.
            alpha = if (look.locked) 0.8f else 1f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            if (current == null) {
                wm.addView(target, params)
                view = target
            } else {
                val old = current.layoutParams as WindowManager.LayoutParams
                if (old.x != params.x || old.y != params.y || old.width != width ||
                    old.height != height || old.flags != params.flags
                ) {
                    wm.updateViewLayout(current, params)
                }
            }
        } catch (_: Throwable) {
            view = null
        }
    }

    /** Saves where the finger left the pill, after snapping to the nearest edge if wanted. */
    private fun drop(target: PillView) {
        val params = target.layoutParams as? WindowManager.LayoutParams ?: return
        val bounds = OverlaySizing.getScreenSizePx(wm)
        val maxX = (bounds.first - params.width).coerceAtLeast(1)
        val maxY = (bounds.second - params.height).coerceAtLeast(1)
        var x = params.x.coerceIn(0, maxX)
        var y = params.y.coerceIn(0, maxY)
        if (target.look?.snap == true) {
            val nearest = minOf(x, maxX - x, y, maxY - y)
            when (nearest) {
                x -> x = 0
                maxX - x -> x = maxX
                y -> y = 0
                else -> y = maxY
            }
        }
        params.x = x
        params.y = y
        try {
            wm.updateViewLayout(target, params)
        } catch (_: Throwable) {
        }
        val landscape = bounds.first > bounds.second
        val xPm = (x * 1000f / maxX).roundToInt()
        val yPm = (y * 1000f / maxY).roundToInt()
        engine.updateConfig(markMidSession = false) { it.withFpsPillPos(landscape, xPm, yPm) }
    }

    private inner class PillView(context: Context) : View(context) {
        var look: Look? = null
        var dragging = false
            private set
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var text = "--"
        private var unit = 0f
        var pillWidth = 1
            private set
        var pillHeight = 1
            private set
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0

        private val dimNow = Runnable {
            val l = look ?: return@Runnable
            animate().alpha(l.dim / 100f).setDuration(600L).start()
        }

        fun setFps(value: String) {
            if (value == text) return
            text = value
            invalidate()
        }

        fun setUnit(value: Float) {
            if (value == unit) return
            unit = value
            paint.textSize = 13f * unit
            // Sized for three digits so the pill never resizes while the number changes.
            pillWidth = (paint.measureText("888") + 14f * unit).roundToInt()
            pillHeight = (19f * unit).roundToInt()
            invalidate()
        }

        /** Shows the pill clearly and restarts the dim timer. */
        fun wake() {
            cancelFade()
            alpha = 1f
            val seconds = look?.fadeSec ?: 0
            if (seconds > 0) postDelayed(dimNow, seconds * 1000L)
        }

        fun cancelFade() {
            removeCallbacks(dimNow)
            animate().cancel()
        }

        override fun onDraw(canvas: Canvas) {
            val bg = look?.bg ?: return
            paint.color = (bg * 255 / 100) shl 24
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), height / 2f, height / 2f, paint)
            paint.color = -1
            // A thin shadow keeps the number readable with no background.
            paint.setShadowLayer(unit * 1.5f, 0f, 0f, -0x1000000)
            val baseline = height / 2f - (paint.ascent() + paint.descent()) / 2f
            canvas.drawText(text, width / 2f, baseline, paint)
            paint.clearShadowLayer()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val params = layoutParams as? WindowManager.LayoutParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelFade()
                    alpha = 1f
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        val bounds = OverlaySizing.getScreenSizePx(wm)
                        params.x = (startX + dx.roundToInt()).coerceIn(0, (bounds.first - width).coerceAtLeast(0))
                        params.y = (startY + dy.roundToInt()).coerceIn(0, (bounds.second - height).coerceAtLeast(0))
                        try {
                            wm.updateViewLayout(this, params)
                        } catch (_: Throwable) {
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        drop(this)
                    }
                    wake()
                }
            }
            return true
        }
    }
}
