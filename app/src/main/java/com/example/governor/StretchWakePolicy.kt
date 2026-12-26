/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.example.governor

import com.example.model.CpuPolicySpec

/**
 * v9.3.1 (Section 2): pure decision for the stretched sleep's wake probes.
 *
 * The old probe only looked at total CPU load and woke above 40%. It now looks at the busiest CPU cluster
 * with a named 60% threshold and at the locked GED GPU load node (60% load or a 30-point rise), which is read
 * together with /proc/stat in the same fast-reader request. The baseline snapshot that showed the spike is
 * returned so the next control tick can use it as its previous snapshot and trigger the launch burst.
 */
object StretchWakePolicy {
    const val CLUSTER_WAKE_LOAD_PCT = 60f
    const val GPU_WAKE_LOAD_PCT = 60f
    const val GPU_WAKE_RISE_PCT = 30f

    data class Result(
        val wake: Boolean,
        val maxClusterLoadPct: Float,
        val gpuLoadPct: Float?,
        val gpuRisePct: Float?,
        /** The previous probe snapshot: the next tick uses this as prevCpuTicks so its spike is visible. */
        val baselinePrevTicks: Map<Int, CpuTickSnapshot>?,
        val baselineClusterLoads: Map<Int, Float>,
        val currTicks: Map<Int, CpuTickSnapshot>?,
        /** GPU load the probe compared against when it decided to wake (for the next tick's spike baseline). */
        val baselineGpuLoadPct: Float?
    )

    fun evaluate(
        policies: List<CpuPolicySpec>,
        prevTicks: Map<Int, CpuTickSnapshot>,
        currTicks: Map<Int, CpuTickSnapshot>,
        prevGpuLoadPct: Float?,
        gpuLoadPct: Float?,
        useBusiestCore: Boolean
    ): Result {
        val baselineLoads = HashMap<Int, Float>()
        var maxCluster = 0f
        if (policies.isNotEmpty() && prevTicks.isNotEmpty() && currTicks.isNotEmpty()) {
            for (p in policies) {
                val load = SysfsParsers.computeClusterLoadPct(p.relatedCpus, prevTicks, currTicks, useBusiestCore)
                baselineLoads[p.policyId] = load
                if (load > maxCluster) maxCluster = load
            }
        }
        val allowed = prevTicks.isNotEmpty() && currTicks.isNotEmpty()
        val gpuRise = if (prevGpuLoadPct != null && gpuLoadPct != null) gpuLoadPct - prevGpuLoadPct else null
        val gpuSpike = gpuLoadPct != null &&
            (gpuLoadPct >= GPU_WAKE_LOAD_PCT || (gpuRise != null && gpuRise >= GPU_WAKE_RISE_PCT))
        val cpuSpike = maxCluster >= CLUSTER_WAKE_LOAD_PCT
        return Result(
            wake = cpuSpike || (gpuLoadPct != null && gpuSpike),
            maxClusterLoadPct = maxCluster,
            gpuLoadPct = gpuLoadPct,
            gpuRisePct = gpuRise,
            baselinePrevTicks = if (allowed) prevTicks else null,
            baselineClusterLoads = baselineLoads,
            currTicks = if (allowed) currTicks else null,
            baselineGpuLoadPct = if (gpuSpike) prevGpuLoadPct else gpuLoadPct
        )
    }
}
