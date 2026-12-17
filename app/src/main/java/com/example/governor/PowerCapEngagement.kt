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
 * v6.4.2 power-cap engagement baseline (pure, no Android dependencies).
 *
 * The base power cap is described before the CPU/GPU split, the per-cluster cut factors, Kswapd relief
 * and Afterburn relief. A cap of 100% means "no cap"; lowering it by a few points barely moves a
 * component whose factor is small. Starting the first power step from 100% therefore spent several
 * steps just reaching the clock a cluster or the GPU was already running at (the dead zone).
 *
 * On engagement we find the highest actual clock position (within each part's allowed range) across all
 * CPU clusters and the GPU, then invert the active cap chain to the base cap that puts that part's
 * effective ceiling at the same position. The controller then applies the engagement step below it, so
 * the first step reaches the clock immediately instead of crossing a dead zone. Because the base cap only
 * moves down (never above 100%), and every transform is monotone, no clock is raised.
 */
object PowerCapEngagement {
    /**
     * One controlled part (a CPU cluster or the GPU) with the transforms that apply to it right now.
     * [splitFactor] and [clusterFactor] are the multipliers from [GovernorMath.splitPowerCap] and
     * [GovernorMath.clusterCutFactor] (1 for no split/no cluster factor). [thermalCapPct] and [mergeBlend]
     * describe the thermal agreement step. [afterburnLevel] is 0..1 Afterburn relief.
     */
    data class Part(
        val name: String,
        val actualPosPct: Float?,
        val splitFactor: Float = 1f,
        val clusterFactor: Float = 1f,
        val afterburnLevel: Float = 0f,
        val thermalCapPct: Float = 100f,
        val mergeBlend: Float = 0f,
        val reliefPct: Int = 0
    )

    data class Baseline(val capPct: Float = 100f)

    /** Current frequency as a percentage of the allowed range, or null when the reading is unavailable. */
    fun actualPositionPct(curKhz: Long, allowedMinKhz: Long, allowedMaxKhz: Long): Float? {
        if (curKhz <= 0L || allowedMaxKhz <= allowedMinKhz) return null
        val span = (allowedMaxKhz - allowedMinKhz).toFloat()
        return ((curKhz - allowedMinKhz).toFloat() / span * 100f).coerceIn(0f, 100f)
    }

    /** Cap after the CPU/GPU split, Afterburn relief, cluster cut factor and Kswapd relief (before thermal merge). */
    fun powerChainCap(part: Part, baseCapPct: Float, floorPct: Float): Float {
        val floor = floorPct.coerceIn(0f, 99f)
        val split = (100f - (100f - baseCapPct) * part.splitFactor.coerceAtLeast(0.01f)).coerceIn(floor, 100f)
        val relieved = if (part.afterburnLevel > 0f) {
            AfterburnLogic.relieveCap(split, part.afterburnLevel).coerceIn(floor, 100f)
        } else {
            split
        }
        val clustered = (100f - (100f - relieved) * part.clusterFactor.coerceAtLeast(0.01f)).coerceIn(floor, 100f)
        return if (part.reliefPct > 0) KswapdRelief.relieve(clustered, part.reliefPct) else clustered
    }

    /** Final effective cap including the thermal agreement merge. */
    fun effectiveCap(part: Part, baseCapPct: Float, floorPct: Float): Float {
        val floor = floorPct.coerceIn(0f, 99f)
        val power = powerChainCap(part, baseCapPct, floor)
        val thermalBase = part.thermalCapPct.coerceIn(floor, 100f)
        val thermal = if (part.reliefPct > 0) KswapdRelief.relieve(thermalBase, part.reliefPct) else thermalBase
        return ThermalArbiter.merge(thermal, power, floor, part.mergeBlend)
    }

    /**
     * Base cap that puts the highest currently running part at its current position (or slightly below it
     * when its transform amplifies cuts). Returns 100% when no actual frequency is available.
     */
    fun computeBaseline(parts: List<Part>, floorPct: Float): Baseline {
        val floor = floorPct.coerceIn(0f, 99f)
        val valid = parts.mapNotNull { part -> part.actualPosPct?.let { part to it } }
        if (valid.isEmpty()) return Baseline(100f)
        val highest = valid.maxOf { it.second }
        // Include parts tied with the highest position so none of them starts above its current clock.
        val top = valid.filter { it.second >= highest - 0.05f }.map { it.first }
        var best = 100f
        for (part in top) {
            // When thermal is already at/below the current clock, the power side must itself catch up to the
            // clock or the first power cut is absorbed until power reaches thermal (a dead zone under thermal).
            // When thermal is looser, invert the full agreement merge so the effective ceiling starts at the
            // actual position; both paths are monotone in the base cap.
            val targetAt: (Float) -> Float = if (part.thermalCapPct > highest + 0.01f) {
                { base -> effectiveCap(part, base, floor) }
            } else {
                { base -> powerChainCap(part, base, floor) }
            }
            best = minOf(best, highestBaseAtOrBelow(highest, floor, targetAt))
        }
        return Baseline(best.coerceIn(floor, 100f))
    }

    private inline fun highestBaseAtOrBelow(
        target: Float,
        floor: Float,
        capAt: (Float) -> Float
    ): Float {
        if (capAt(floor) > target) return floor
        if (capAt(100f) <= target) return 100f
        var lo = floor
        var hi = 100f
        repeat(28) {
            val mid = (lo + hi) * 0.5f
            if (capAt(mid) <= target) lo = mid else hi = mid
            if (hi - lo < 0.001f) return lo
        }
        return lo
    }
}
