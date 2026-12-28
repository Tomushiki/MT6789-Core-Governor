package com.example.service

import com.example.model.TelemetryState
import kotlin.math.roundToInt

/** Pure maths for the Minimal overlay: one bar per CPU core and one for the GPU. */
object MinimalBars {
    /** height and peak are 0..1 of the view; peak is the faint outline showing how tall the bar can get. */
    data class Bar(val height: Float, val peak: Float, val load: Float, val group: Int, val gpu: Boolean = false)

    const val MIN_HEIGHT = 0.12f

    private fun frac(freq: Long, top: Long): Float =
        if (top <= 0L) MIN_HEIGHT else (freq.toFloat() / top).coerceIn(MIN_HEIGHT, 1f)

    /** [ownPeak] true: each cluster is measured against its own top clock; false: against the fastest core. */
    fun build(t: TelemetryState, ownPeak: Boolean): List<Bar> {
        val fastest = t.clusters.maxOfOrNull { it.maxAvailableKhz } ?: 0L
        val bars = ArrayList<Bar>()
        t.clusters.sortedBy { it.relatedCpus.minOrNull() ?: it.policyId }.forEachIndexed { group, c ->
            val top = if (ownPeak) c.maxAvailableKhz else fastest
            c.relatedCpus.sorted().forEach { cpu ->
                val load = t.coreLoadsPct[cpu] ?: c.smoothedLoadPct
                bars += Bar(frac(c.actualFreqKhz, top), frac(c.maxAvailableKhz, top), (load / 100f).coerceIn(0f, 1f), group)
            }
        }
        // Big cores first (left), as Haiku does; the GPU stays last.
        bars.reverse()
        if (t.gpu.available) {
            bars += Bar(
                frac(t.gpu.currentFreqKhz, t.gpu.maxAvailableKhz),
                1f,
                (t.gpu.smoothedLoadPct / 100f).coerceIn(0f, 1f),
                t.clusters.size,
                gpu = true
            )
        }
        return bars
    }

    const val STEPS = 20
    const val MIN_REDRAW_MS = 500

    /** Rounds to 5% steps, so changes too small to see compare equal and are not redrawn. */
    fun quantize(bars: List<Bar>): List<Bar> = bars.map {
        it.copy(height = step(it.height), peak = step(it.peak), load = step(it.load))
    }

    private fun step(v: Float): Float = (v * STEPS).roundToInt() / STEPS.toFloat()

    /** The overlay update setting, never faster than twice a second. */
    fun redrawIntervalMs(settingMs: Int): Long = maxOf(MIN_REDRAW_MS, settingMs).toLong()

    /** Little cores are thinnest, each faster cluster is wider, the GPU is widest. */
    fun widthFactor(bar: Bar, cpuGroups: Int): Float = when {
        bar.gpu -> 2.6f
        cpuGroups <= 1 -> 1f
        else -> 1f + 0.8f * bar.group / (cpuGroups - 1)
    }

    /** Base strip under each group, in colours the load scale never uses. */
    fun groupColor(bar: Bar, cpuGroups: Int): Int = when {
        bar.gpu -> 0xFF22D3EE.toInt()
        bar.group == 0 -> 0xFF3B82F6.toInt()
        bar.group == cpuGroups - 1 -> 0xFFC084FC.toInt()
        else -> 0xFFFFFFFF.toInt()
    }

    /** Green at idle, yellow at half, red at full load (ARGB). */
    fun color(load: Float): Int {
        val l = load.coerceIn(0f, 1f)
        val green = intArrayOf(0x2E, 0xD5, 0x73)
        val yellow = intArrayOf(0xFF, 0xC8, 0x1E)
        val red = intArrayOf(0xF4, 0x43, 0x36)
        val (from, to, f) = if (l < 0.5f) Triple(green, yellow, l * 2f) else Triple(yellow, red, (l - 0.5f) * 2f)
        val c = IntArray(3) { (from[it] + (to[it] - from[it]) * f).toInt() }
        return (0xFF shl 24) or (c[0] shl 16) or (c[1] shl 8) or c[2]
    }
}
