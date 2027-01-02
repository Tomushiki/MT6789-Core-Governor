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

    data class Scenario(val key: String, val cpuLoad: Float, val gpuLoad: Float)
    data class Row(val scenario: Scenario, val solution: Solution)

    /** The first three are always shown; the rest sit behind "Show more". */
    val SCENARIOS = listOf(
        Scenario("full", 1f, 1f), Scenario("game", 0.6f, 1f), Scenario("cpu_heavy", 1f, 0.3f),
        Scenario("balanced", 0.5f, 0.5f), Scenario("cpu_only", 1f, 0f), Scenario("gpu_only", 0f, 1f),
        Scenario("light", 0.25f, 0.25f)
    )

    /**
     * Highest base clocks whose draw at these loads fits the budget. [freqsKhz] is ascending per part id
     * ("cpu_<policy>", "gpu"). Returns null unless every part has a usable calibration curve.
     * [userBudgetW] 0 = auto. [limitW] 0 = no power limit; otherwise the budget never exceeds it.
     */
    fun solve(base: CalibratedBase, freqsKhz: Map<String, List<Long>>, userBudgetW: Float, limitW: Float,
        cpuLoad: Float = 1f, gpuLoad: Float = 1f, correction: Float = 1f
    ): Solution? {
        if (freqsKhz.isEmpty()) return null
        for ((id, list) in freqsKhz) {
            if (list.isEmpty() || base.curves[id]?.isUsable != true) return null
        }
        val top = freqsKhz.mapValues { it.value.last() }
        fun loadOf(id: String) = if (id == "gpu") gpuLoad else cpuLoad
        val loads = freqsKhz.keys.associateWith { loadOf(it) }
        fun watts(clocks: Map<String, Long>) = base.draw(clocks, loads, top) * correction / 1000f
        // The auto budget is always a share of full load, whatever scenario is being solved.
        val full = base.draw(top, freqsKhz.keys.associateWith { 1f }, top) * correction / 1000f
        var budget = when {
            userBudgetW > 0f -> userBudgetW
            limitW > 0f -> limitW
            else -> full * AUTO_SHARE
        }
        if (limitW > 0f) budget = minOf(budget, limitW)
        var step = 100
        while (true) {
            val clocks = freqsKhz.mapValues { (id, list) ->
                if (loadOf(id) <= 0f) return@mapValues list.first()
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

    /** Phoenix Boost's state on load: a config from before 12.5.0 with a watt limit turns it on, once. */
    fun enabledOnLoad(saved: Boolean, fromBefore1250: Boolean, powerLimitOn: Boolean): Boolean =
        saved || (fromBefore1250 && powerLimitOn)

    /** GPU cap percents count OPP positions in the allowed range (see selectGpuOppPosition), not kHz. */
    fun gpuCapPctFor(khz: Long, oppKhz: List<Long>, allowedMinKhz: Long, allowedMaxKhz: Long): Float {
        val inRange = oppKhz.filter { it in allowedMinKhz..allowedMaxKhz }.sorted()
        if (inRange.size < 2) return 100f
        val pos = inRange.indexOfLast { it <= khz }.coerceAtLeast(0)
        return pos * 100f / inRange.lastIndex
    }

    /**
     * Keeps an app-profile or orchestrator ceiling [requestedPct] from going under the base clock.
     * [drivenPct] is the power planner's ceiling: when the watt limit forces it under base, it still wins.
     * A null [basePct] (Phoenix off, or an emergency) protects nothing.
     */
    fun protectCap(requestedPct: Float, currentPct: Float, basePct: Float?, drivenPct: Float?): Float {
        if (basePct == null) return requestedPct
        val protectedPct = minOf(basePct, drivenPct ?: basePct, currentPct)
        return maxOf(requestedPct, protectedPct)
    }
}

/** What Phoenix Boost is doing right now, for the Tuning card. Null = not in control. */
object PhoenixBoostStatus {
    val solution = MutableStateFlow<PhoenixBoost.Solution?>(null)
    val scenarios = MutableStateFlow<List<PhoenixBoost.Row>>(emptyList())
    /** Measured watts and calibration correction while the planner drives. */
    val measured = MutableStateFlow<Pair<Float, Float>?>(null)
    /** The power planner's latest estimate and limit in watts; null while it is not driving. */
    val drive = MutableStateFlow<Pair<Float, Float>?>(null)
}
