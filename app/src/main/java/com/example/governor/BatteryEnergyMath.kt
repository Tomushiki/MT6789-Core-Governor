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

/**
 * v5.3.0 pure maths for the battery runtime estimate (no Android dependencies).
 *
 * Energy left is not linear in the charge percent (the voltage is lower near empty), and at a heavier load more
 * energy is lost inside the cell as current x internal resistance.
 */
object BatteryEnergyMath {
    /** Energy from empty up to each whole percent, one unit per volt-percent (the cell's voltage curve summed up). */
    private val cumulative: FloatArray = FloatArray(101).also { c ->
        for (i in 1..100) {
            c[i] = c[i - 1] + (BatteryTruthMath.ocvAtPct((i - 1).toFloat()) + BatteryTruthMath.ocvAtPct(i.toFloat())) / 2f
        }
    }

    /** Share (0..1) of the full energy that is left at this charge level. */
    fun energyFraction(pct: Float): Float {
        val x = pct.coerceIn(0f, 100f)
        val lo = x.toInt().coerceAtMost(99)
        val part = x - lo
        val value = cumulative[lo] + (cumulative[lo + 1] - cumulative[lo]) * part
        return (value / cumulative[100]).coerceIn(0f, 1f)
    }

    /** Share of the cell's energy that reaches the phone at this current (the rest is lost in the cell). */
    fun terminalShare(currentMa: Float, voltageMv: Float, resistanceMohm: Float): Float {
        if (currentMa <= 0f || voltageMv <= 0f || resistanceMohm <= 0f) return 1f
        val dropMv = currentMa * resistanceMohm / 1000f
        return voltageMv / (voltageMv + dropMv)
    }

    /**
     * How much the energy that is really usable at the present load differs from the energy at the load the
     * capacity was learned at (below 1 when the present load is heavier). Limited to a sane range; 1 when the
     * internal resistance or a current is not known.
     */
    fun loadFactor(nowMa: Float, refMa: Float, voltageMv: Float, resistanceMohm: Float): Float {
        if (nowMa <= 0f || refMa <= 0f || voltageMv <= 0f || resistanceMohm <= 0f) return 1f
        val ref = terminalShare(refMa, voltageMv, resistanceMohm)
        if (ref <= 0f) return 1f
        return (terminalShare(nowMa, voltageMv, resistanceMohm) / ref).coerceIn(0.7f, 1.15f)
    }

    /** The load the capacity estimate comes from: segment currents weighted the way the capacity itself is. */
    fun weightedReferenceMa(avgCurrentsMa: List<Float>, deltaPcts: List<Int>): Float {
        var sum = 0.0
        var weights = 0.0
        val n = minOf(avgCurrentsMa.size, deltaPcts.size)
        for (i in 0 until n) {
            val w = BatteryEstimatorMath.segmentWeight(deltaPcts[i], avgCurrentsMa[i]).toDouble()
            if (w <= 0.0) continue
            sum += avgCurrentsMa[i] * w
            weights += w
        }
        return if (weights > 0.0) (sum / weights).toFloat() else 0f
    }
}
