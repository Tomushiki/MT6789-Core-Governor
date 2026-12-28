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
 * v12.1.0 Phoenix Boost power planner (pure). Picks one clock ceiling per CPU cluster and the GPU so the
 * calibrated power estimate for the present load fits the limit. Ceilings come down at once when the limit is
 * exceeded and go up one step at a time with a margin, so the draw does not bounce.
 */
class PhoenixPlanner {
    /**
     * [steps] = allowed clocks in kHz, ascending, none below the base clock. [loadPct] and [curKhz] are what the
     * part is doing now. [weight] = how much a lost kHz of this part hurts.
     */
    data class Part(val id: String, val steps: List<Long>, val loadPct: Float, val curKhz: Long, val weight: Float)

    data class Plan(val ceilingKhz: Map<String, Long>, val predictedW: Float, val correction: Float)

    private val demandKhz = HashMap<String, Float>()
    private val level = HashMap<String, Int>()
    private var correction = 1f
    private var lastChangeMs = 0L
    private var lastUpMs = 0L

    fun reset() {
        demandKhz.clear()
        level.clear()
        correction = 1f
        lastChangeMs = 0L
        lastUpMs = 0L
    }

    fun step(nowMs: Long, base: CalibratedBase, parts: List<Part>, limitW: Float, measuredW: Float): Plan {
        for (p in parts) {
            val load = (p.loadPct / 100f).coerceIn(0f, 1f)
            // A saturated part wants everything: its real demand cannot be seen while it is capped.
            val want = if (load >= SATURATED) p.steps.last().toFloat() else load * p.curKhz
            val prev = demandKhz[p.id] ?: want
            demandKhz[p.id] = prev + (want - prev) * (if (want > prev) DEMAND_UP else DEMAND_DOWN)
            val at = level[p.id]
            level[p.id] = if (at == null) p.steps.lastIndex else at.coerceIn(0, p.steps.lastIndex)
        }

        // Slowly learn how far the calibration is from the measured draw, only while the ceilings are steady.
        if (measuredW > 0.3f && nowMs - lastChangeMs >= SETTLE_MS) {
            var mw = 0f
            for (p in parts) {
                val curve = base.curves[p.id] ?: continue
                mw += curve.at((p.curKhz / 1000L).toInt()).first * base.loadShare(p.id, (p.loadPct / 100f).coerceIn(0f, 1f))
            }
            val raw = (base.idleMw + mw * base.combinedFactor) / 1000f
            if (raw > 0.1f) {
                val seen = (measuredW / raw).coerceIn(MIN_CORRECTION, MAX_CORRECTION)
                correction += (seen - correction) * CORRECTION_ALPHA
            }
        }

        fun partMw(p: Part, index: Int): Float {
            val khz = p.steps[index]
            val curve = base.curves[p.id] ?: return 0f
            val util = ((demandKhz[p.id] ?: 0f) / khz).coerceIn(0f, 1f)
            return curve.at((khz / 1000L).toInt()).first * base.loadShare(p.id, util) * base.combinedFactor
        }

        fun totalW(): Float {
            var mw = base.idleMw
            for (p in parts) mw += partMw(p, level.getValue(p.id))
            return mw * correction / 1000f
        }

        // Over the limit: lower the part that loses the least work per watt saved, until it fits.
        var w = totalW()
        if (w > limitW * (1f + OVER_BAND)) {
            while (w > limitW) {
                var best: Part? = null
                var bestCost = Float.MAX_VALUE
                for (p in parts) {
                    val i = level.getValue(p.id)
                    if (i == 0) continue
                    val saved = (partMw(p, i) - partMw(p, i - 1)).coerceAtLeast(1f)
                    val want = demandKhz[p.id] ?: 0f
                    val lost = (minOf(want, p.steps[i].toFloat()) - minOf(want, p.steps[i - 1].toFloat())).coerceAtLeast(0f)
                    // Unused headroom costs next to nothing; among equals the bigger saving wins.
                    val cost = (lost * p.weight + 1f) / saved
                    if (cost < bestCost) {
                        bestCost = cost
                        best = p
                    }
                }
                val chosen = best ?: break
                level[chosen.id] = level.getValue(chosen.id) - 1
                lastChangeMs = nowMs
                w = totalW()
            }
        } else if (nowMs - lastChangeMs >= UP_HOLD_MS && nowMs - lastUpMs >= UP_HOLD_MS) {
            // Room to spare: raise the most starved part by one step, if that still leaves a margin.
            val order = parts.sortedByDescending {
                ((demandKhz[it.id] ?: 0f) - it.steps[level.getValue(it.id)]) * it.weight
            }
            for (p in order) {
                val i = level.getValue(p.id)
                if (i >= p.steps.lastIndex) continue
                level[p.id] = i + 1
                val next = totalW()
                if (next <= limitW * (1f - UP_MARGIN)) {
                    lastUpMs = nowMs
                    w = next
                    break
                }
                level[p.id] = i
            }
        }
        return Plan(parts.associate { it.id to it.steps[level.getValue(it.id)] }, w, correction)
    }

    private companion object {
        const val SATURATED = 0.92f
        const val DEMAND_UP = 0.4f
        const val DEMAND_DOWN = 0.08f
        const val SETTLE_MS = 800L
        const val UP_HOLD_MS = 600L
        const val OVER_BAND = 0.03f
        const val UP_MARGIN = 0.04f
        const val CORRECTION_ALPHA = 0.04f
        const val MIN_CORRECTION = 0.6f
        const val MAX_CORRECTION = 1.6f
    }
}
