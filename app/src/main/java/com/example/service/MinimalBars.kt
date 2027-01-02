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

    /** One clock readout; [color] matches the strip under the same group of bars. */
    data class Clock(val text: String, val color: Int)

    // Fixed colour tables hoisted out of the per-bar [color] call so the overlay redraw
    // (several bars, a few times a second) does not allocate arrays every frame.
    private val LOAD_GREEN = intArrayOf(0x2E, 0xD5, 0x73)
    private val LOAD_YELLOW = intArrayOf(0xFF, 0xC8, 0x1E)
    private val LOAD_RED = intArrayOf(0xF4, 0x43, 0x36)

    /** Clusters in the same order as the bars (big cores first), then the GPU. */
    fun clocks(t: TelemetryState): List<Clock> {
        val count = t.clusters.size
        val out = ArrayList<Clock>()
        t.clusters.sortedBy { it.relatedCpus.minOrNull() ?: it.policyId }
            .mapIndexed { group, c ->
                Clock(clockText(c.actualFreqKhz), groupColor(group, false, count))
            }
            .asReversed()
            .forEach { out += it }
        if (t.gpu.available) {
            out += Clock(clockText(t.gpu.currentFreqKhz), groupColor(count, true, count))
        }
        return out
    }

    /** "2.2G" from 1 GHz up, "950M" below, "--" when there is no reading. */
    fun clockText(khz: Long): String {
        if (khz <= 0L) return "--"
        val mhz = (khz + 500L) / 1000L
        if (mhz < 1000L) return "${mhz}M"
        val tenths = (mhz + 50L) / 100L
        return "${tenths / 10}.${tenths % 10}G"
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
    fun groupColor(bar: Bar, cpuGroups: Int): Int = groupColor(bar.group, bar.gpu, cpuGroups)

    /** Primitive form so callers that only know the group index avoid allocating a [Bar]. */
    fun groupColor(group: Int, gpu: Boolean, cpuGroups: Int): Int = when {
        gpu -> 0xFF22D3EE.toInt()
        group == 0 -> 0xFF3B82F6.toInt()
        group == cpuGroups - 1 -> 0xFFC084FC.toInt()
        else -> 0xFFFFFFFF.toInt()
    }

    /** Green at idle, yellow at half, red at full load (ARGB). Allocation-free on the draw path. */
    fun color(load: Float): Int {
        val l = load.coerceIn(0f, 1f)
        val from: IntArray
        val to: IntArray
        val f: Float
        if (l < 0.5f) {
            from = LOAD_GREEN; to = LOAD_YELLOW; f = l * 2f
        } else {
            from = LOAD_YELLOW; to = LOAD_RED; f = (l - 0.5f) * 2f
        }
        val r = (from[0] + (to[0] - from[0]) * f).toInt()
        val g = (from[1] + (to[1] - from[1]) * f).toInt()
        val b = (from[2] + (to[2] - from[2]) * f).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
