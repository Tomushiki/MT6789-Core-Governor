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

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * v12.0.0 Phoenix Boost: a base clock the phone can hold at full load inside a sustained watt budget,
 * and boost above it on demand (pure, no Android dependencies).
 */
object PhoenixBoost {
    /** Share of calibrated full load used as the budget when no watt value is set anywhere. */
    const val AUTO_SHARE = 0.55f
    /** The GPU gets this much more of its range than the CPU, because games lean on it. */
    const val GPU_BIAS = 1.2f
    /** Below-base cuts are allowed again this far above the full-throttle temperature. */
    const val RELEASE_ABOVE_FULL_C = 3f

    data class Solution(val budgetW: Float, val estimatedW: Float, val baseKhz: Map<String, Long>, val fits: Boolean)

    /**
     * Highest base clocks whose combined full-load draw fits the budget. [freqsKhz] is ascending per part id
     * ("cpu_<policy>", "gpu"). Returns null unless every part has a usable calibration curve.
     * [userBudgetW] 0 = auto. [limitW] 0 = no power limit; otherwise the budget never exceeds it.
     */
    fun solve(base: CalibratedBase, freqsKhz: Map<String, List<Long>>, userBudgetW: Float, limitW: Float): Solution? {
        if (freqsKhz.isEmpty()) return null
        for ((id, list) in freqsKhz) {
            if (list.isEmpty() || base.curves[id]?.isUsable != true) return null
        }
        fun watts(clocks: Map<String, Long>): Float {
            var mw = 0f
            for ((id, khz) in clocks) mw += base.curves.getValue(id).at((khz / 1000L).toInt()).first
            return (base.idleMw + mw * base.combinedFactor) / 1000f
        }
        val full = watts(freqsKhz.mapValues { it.value.last() })
        var budget = when {
            userBudgetW > 0f -> userBudgetW
            limitW > 0f -> limitW
            else -> full * AUTO_SHARE
        }
        if (limitW > 0f) budget = minOf(budget, limitW)
        var step = 100
        while (true) {
            val clocks = freqsKhz.mapValues { (id, list) ->
                val ratio = (step / 100f * (if (id == "gpu") GPU_BIAS else 1f)).coerceAtMost(1f)
                val wanted = (list.last() * ratio).toLong()
                list.lastOrNull { it <= wanted } ?: list.first()
            }
            val w = watts(clocks)
            if (w <= budget || step == 0) return Solution(budget, w, clocks, w <= budget)
            step--
        }
    }

    /** Cap percent (relative to the allowed range) that keeps [baseKhz] reachable. */
    fun capPctFor(baseKhz: Long, allowedMinKhz: Long, allowedMaxKhz: Long): Float {
        if (allowedMaxKhz <= allowedMinKhz) return 100f
        val b = baseKhz.coerceIn(allowedMinKhz, allowedMaxKhz)
        return ((b - allowedMinKhz) * 100f / (allowedMaxKhz - allowedMinKhz) + 0.01f).coerceIn(0f, 100f)
    }
}

/** What Phoenix Boost is doing right now, for the Tuning card. Null = not in control. */
object PhoenixBoostStatus {
    val solution = MutableStateFlow<PhoenixBoost.Solution?>(null)
    /** The power planner's latest estimate and limit in watts; null while it is not driving. */
    val drive = MutableStateFlow<Pair<Float, Float>?>(null)
}
