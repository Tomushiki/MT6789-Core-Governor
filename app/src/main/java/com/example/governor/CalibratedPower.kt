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

package com.example.governor

/** Full-load draw above idle of one component at one measured clock. */
data class CalPoint(val mhz: Int, val mw: Float)

/**
 * Measured power-vs-clock curve of one component. Clocks between measured points are linearly
 * interpolated; readings are forced non-decreasing with clock so noise cannot make a higher clock cheaper.
 */
class CalibratedCurve(points: List<CalPoint>) {
    private val mhz: IntArray
    private val mw: FloatArray

    init {
        val merged = points.filter { it.mhz > 0 && it.mw > 0f }.groupBy { it.mhz }.toSortedMap()
        mhz = merged.keys.toIntArray()
        mw = merged.values.map { list -> list.map { it.mw }.average().toFloat() }.toFloatArray()
        for (i in 1 until mw.size) if (mw[i] < mw[i - 1]) mw[i] = mw[i - 1]
    }

    val isUsable: Boolean get() = mhz.size >= 2

    /** v12.9.0: full-load mW by MHz, each worked out once. */
    private val table = FloatArray(TABLE_MHZ)

    /** Same mW as [at], from the table. Only call when [isUsable]. */
    fun mwAt(f: Int): Float {
        if (f <= 0 || f >= TABLE_MHZ) return at(f).first
        val known = table[f]
        if (known > 0f) return known
        return at(f).first.also { table[f] = it }
    }

    /** Full-load mW at [f] and how far to trust it (0..1). Only call when [isUsable]. */
    fun at(f: Int): Pair<Float, Float> {
        val last = mhz.lastIndex
        if (f <= mhz[0]) return mw[0] * (f.coerceAtLeast(0).toFloat() / mhz[0]) to if (near(f, mhz[0])) MEASURED else BELOW
        for (i in 1..last) {
            if (f <= mhz[i]) {
                val t = (f - mhz[i - 1]).toFloat() / (mhz[i] - mhz[i - 1])
                val conf = if (near(f, mhz[i]) || near(f, mhz[i - 1])) MEASURED else BETWEEN
                return mw[i - 1] + (mw[i] - mw[i - 1]) * t to conf
            }
        }
        // Above the highest clock the phone allowed: continue the last slope, with low trust.
        val slope = (mw[last] - mw[last - 1]) / (mhz[last] - mhz[last - 1])
        return mw[last] + slope * (f - mhz[last]) to if (near(f, mhz[last])) MEASURED else ABOVE
    }

    private fun near(a: Int, b: Int) = kotlin.math.abs(a - b) <= b / 100

    private companion object {
        const val MEASURED = 0.8f
        const val BETWEEN = 0.7f
        const val BELOW = 0.65f
        const val ABOVE = 0.3f
        const val TABLE_MHZ = 4096
    }
}

/** A measured CPU+GPU state (clocks and loads 0..1) and measured over predicted draw above idle. */
data class LoadState(val cpuClock: Float, val gpuClock: Float, val cpuLoad: Float, val gpuLoad: Float, val ratio: Float)

/** The calibrated base of the power model; component ids match PowerModel ("cpu_<policy>", "gpu"). */
data class CalibratedBase(
    val idleMw: Float,
    val curves: Map<String, CalibratedCurve>,
    val halfShare: Map<String, Float> = emptyMap(),
    val combinedFactor: Float = 1f,
    val states: List<LoadState> = emptyList()
) {
    /** Correction for this mix of CPU and GPU use, weighted towards the nearest measured states. */
    fun factorFor(cpuClock: Float, gpuClock: Float, cpuLoad: Float, gpuLoad: Float): Float {
        if (states.isEmpty()) return combinedFactor
        var sum = 0f
        var weights = 0f
        for (s in states) {
            fun sq(x: Float) = x * x
            // Loads decide the draw far more than the clock mix, so they weigh more.
            val d = sq(s.cpuLoad - cpuLoad) + sq(s.gpuLoad - gpuLoad) +
                0.5f * (sq(s.cpuClock - cpuClock) + sq(s.gpuClock - gpuClock))
            val w = 1f / (d * d + 1e-5f)
            sum += w * s.ratio
            weights += w
        }
        return sum / weights
    }

    /** Whole-phone mW for these clocks and loads (0..1). [topKhz] is each part's hardware maximum. */
    fun draw(khz: Map<String, Long>, load: Map<String, Float>, topKhz: Map<String, Long>): Float {
        var mw = 0f
        var cpuClock = 0f
        var cpuLoad = 0f
        var cpus = 0
        var gpuClock = 0f
        var gpuLoad = 0f
        for ((id, f) in khz) {
            val u = (load[id] ?: 0f).coerceIn(0f, 1f)
            val clock = f.toFloat() / (topKhz[id] ?: f).coerceAtLeast(1L)
            if (id == "gpu") {
                gpuClock = clock
                gpuLoad = u
            } else {
                cpuClock += clock
                cpuLoad += u
                cpus++
            }
            val curve = curves[id] ?: continue
            mw += curve.mwAt((f / 1000L).toInt()) * loadShare(id, u)
        }
        if (cpus > 0) {
            cpuClock /= cpus
            cpuLoad /= cpus
        }
        return idleMw + mw * factorFor(cpuClock, gpuClock, cpuLoad, gpuLoad)
    }

    /** Share of full-load power drawn at [u] (0..1) load; the measured 50% point shapes it when present. */
    fun loadShare(component: String, u: Float): Float {
        val half = halfShare[component]?.coerceIn(FLOOR, 1f) ?: return FLOOR + (1f - FLOOR) * u
        return if (u <= 0.5f) FLOOR + (half - FLOOR) * u * 2f else half + (1f - half) * (u - 0.5f) * 2f
    }

    private companion object {
        const val FLOOR = 0.18f
    }
}
