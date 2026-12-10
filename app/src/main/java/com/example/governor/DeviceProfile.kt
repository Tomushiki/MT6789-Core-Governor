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

import com.example.model.CpuPolicySpec
import com.example.model.DeviceCapabilities

/**
 * v5.4.8 device profile (pure, no Android dependencies).
 *
 * One place that answers "what is this device really like", instead of the same literals being re-guessed in the
 * discovery layer, the control loop and the UI:
 *
 *  - **Cluster roles from measured data** (top OPP of each policy + core count), not from absolute MHz thresholds.
 *    2100/2050 MHz happened to describe one phone; a 4-core cluster capped at 2.0 GHz by the bootloader, a
 *    2+2+2+2 layout or a 6-core device were all labelled wrongly.
 *  - **Ladder quality.** A policy exposing only two steps (kernels that publish `scaling_available_freq` instead
 *    of `scaling_available_frequencies`, or only `cpuinfo_min/max`) cannot do graded selection; the profile says
 *    so instead of the loop silently working on a 2-step ladder.
 *  - **Learned floor.** Vendor power/thermal HALs clamp `scaling_min_freq` upward on some kernels. The old loop
 *    kept writing the same rejected value every 400 ms. [FloorBook] learns the real floor after a few
 *    consistent refusals and forgets it again as soon as a lower value is accepted (a thermal clamp is temporary,
 *    a hardware floor is not).
 *  - **Capacity weights.** Relative capacity of an OPP inside its own ladder, used by the capacity-based
 *    frequency selection.
 */
object DeviceProfile {

    enum class ClusterRole(val label: String) {
        PRIME("Prime"),
        PERFORMANCE("Performance"),
        EFFICIENCY("Efficiency"),
        UNKNOWN("Cluster")
    }

    data class Cluster(
        val policyId: Int,
        val relatedCpus: List<Int>,
        val cores: Int,
        val minKhz: Long,
        val maxKhz: Long,
        val steps: Int,
        /** 0..1: this cluster's top OPP against the device's fastest cluster. */
        val capacityShare: Float,
        val role: ClusterRole,
        /** The ladder has an uneven spread of steps, where index-based selection drifts from capacity. */
        val irregularLadder: Boolean
    )

    data class Summary(
        val clusters: List<Cluster> = emptyList(),
        val totalCores: Int = 0,
        val topMaxKhz: Long = 0L,
        /** Policies whose OPP ladder has fewer than four steps: graded selection is not really possible. */
        val thinLadders: List<Int> = emptyList(),
        val notes: List<String> = emptyList()
    ) {
        val hasPrime: Boolean get() = clusters.any { it.role == ClusterRole.PRIME }
        val maxSteps: Int get() = clusters.maxOfOrNull { it.steps } ?: 0
    }

    /** First-order relative capacity of [freqKhz] inside a ladder that tops out at [maxKhz] (identical cores). */
    fun capacityWeight(freqKhz: Long, maxKhz: Long): Float {
        if (maxKhz <= 0L) return 0f
        return (freqKhz.toFloat() / maxKhz.toFloat()).coerceIn(0f, 1f)
    }

    /** A kernel feature and one path that proves it exists. */
    data class CapabilityProbe(val key: String, val path: String)

    /**
     * Probed in one root shell call. Paths are only tested with `-e`, never written, so a missing one
     * costs nothing and a vendor-specific one simply reports false.
     */
    val capabilityProbes: List<CapabilityProbe> = listOf(
        CapabilityProbe("kernelThermalEngine", "/sys/class/thermal/thermal_zone0/mode"),
        CapabilityProbe("eas", "/sys/devices/system/cpu/cpu0/cpufreq/schedutil"),
        CapabilityProbe("uclamp", "/proc/sys/kernel/sched_util_clamp_min"),
        CapabilityProbe("cgroupV2", "/sys/fs/cgroup/cgroup.controllers"),
        CapabilityProbe("ged", "/sys/kernel/ged"),
        CapabilityProbe("gpufreqV2", "/proc/gpufreqv2"),
        CapabilityProbe("kgsl", "/sys/class/kgsl/kgsl-3d0"),
        CapabilityProbe("ddrDevfreq", "/sys/class/devfreq"),
        CapabilityProbe("coreCtl", "/dev/cpuset/top-app"),
        CapabilityProbe("lmkdInCgroup", "/sys/module/lowmemorykiller")
    )

    fun capabilitiesFrom(existingKeys: Set<String>): DeviceCapabilities = DeviceCapabilities(
        kernelThermalEngine = "kernelThermalEngine" in existingKeys,
        eas = "eas" in existingKeys,
        uclamp = "uclamp" in existingKeys,
        cgroupV2 = "cgroupV2" in existingKeys,
        ged = "ged" in existingKeys,
        gpufreqV2 = "gpufreqV2" in existingKeys,
        kgsl = "kgsl" in existingKeys,
        ddrDevfreq = "ddrDevfreq" in existingKeys,
        coreCtl = "coreCtl" in existingKeys,
        lmkdInCgroup = "lmkdInCgroup" in existingKeys
    )

    /**
     * Merges every frequency source into one ladder: the main table, the boost table and the hardware
     * min/max. Entries outside the hardware range are dropped, but the original list is kept when that
     * would leave fewer than two steps (a boot-limited scaling_max must not shrink the ladder to nothing).
     */
    fun resolveFreqLadder(
        primary: List<Long>,
        boost: List<Long>,
        hardwareMinKhz: Long,
        hardwareMaxKhz: Long
    ): List<Long> {
        val all = (primary + boost + listOfNotNull(
            hardwareMinKhz.takeIf { it > 0L },
            hardwareMaxKhz.takeIf { it > 0L }
        )).filter { it > 0L }.distinct().sorted()
        if (all.size <= 2 || hardwareMinKhz <= 0L || hardwareMaxKhz <= hardwareMinKhz) return all
        val bounded = all.filter { it in hardwareMinKhz..hardwareMaxKhz }
        return if (bounded.size >= 2) bounded else all
    }

    /** True when the gaps between OPPs differ enough that position-in-ladder stops tracking capacity. */
    fun isIrregularLadder(freqsKhz: List<Long>): Boolean {
        if (freqsKhz.size < 4) return false
        val sorted = freqsKhz.filter { it > 0L }.distinct().sorted()
        if (sorted.size < 4) return false
        var minGap = Long.MAX_VALUE
        var maxGap = 0L
        for (i in 1 until sorted.size) {
            val gap = sorted[i] - sorted[i - 1]
            if (gap <= 0L) continue
            if (gap < minGap) minGap = gap
            if (gap > maxGap) maxGap = gap
        }
        if (minGap == Long.MAX_VALUE || minGap <= 0L) return false
        // Typical ladders step 100 MHz at the bottom and 200-400 MHz at the top: a factor of 2 is normal, more is not.
        return maxGap.toFloat() / minGap.toFloat() > 2.5f
    }

    /**
     * Roles from measured facts only: the fastest cluster is the prime/big one (Prime only when it has a
     * single core), the slowest is efficiency, the rest are performance. A single-policy device gets
     * [ClusterRole.UNKNOWN] rather than a role it does not have.
     */
    fun roleOf(
        maxKhz: Long,
        cores: Int,
        topMaxKhz: Long,
        clusterCount: Int,
        sameTopAsAnother: Boolean,
        isLowest: Boolean = false
    ): ClusterRole {
        if (clusterCount <= 1) return ClusterRole.UNKNOWN
        if (topMaxKhz <= 0L) return ClusterRole.UNKNOWN
        val isTop = maxKhz >= topMaxKhz
        return when {
            isTop && cores <= 1 -> ClusterRole.PRIME
            // Two clusters tied on top: the wider one is the efficiency partner, the narrower one the big cluster.
            isTop && sameTopAsAnother -> ClusterRole.EFFICIENCY
            isTop -> ClusterRole.PERFORMANCE
            isLowest -> ClusterRole.EFFICIENCY
            else -> ClusterRole.PERFORMANCE
        }
    }

    fun describe(policies: List<CpuPolicySpec>): Summary {
        if (policies.isEmpty()) return Summary(notes = listOf("No CPU policies to profile."))

        val topMax = policies.maxOfOrNull { it.availableFreqsKhz.maxOrNull() ?: it.origMaxFreqKhz } ?: 0L
        val bottomMax = policies.minOfOrNull { it.availableFreqsKhz.maxOrNull() ?: it.origMaxFreqKhz } ?: 0L
        val topCores = policies
            .filter { (it.availableFreqsKhz.maxOrNull() ?: it.origMaxFreqKhz) == topMax }
            .map { it.relatedCpus.size.coerceAtLeast(1) }
        val topCount = topCores.size
        val narrowestTopCores = topCores.minOrNull() ?: 1

        val clusters = policies.map { p ->
            val maxKhz = p.availableFreqsKhz.maxOrNull() ?: p.origMaxFreqKhz
            val minKhz = p.availableFreqsKhz.minOrNull() ?: p.origMinFreqKhz
            val steps = p.availableFreqsKhz.size
            val cores = p.relatedCpus.size.coerceAtLeast(1)
            val sameTopAsAnother = topCount > 1 && cores > narrowestTopCores
            Cluster(
                policyId = p.policyId,
                relatedCpus = p.relatedCpus,
                cores = cores,
                minKhz = minKhz,
                maxKhz = maxKhz,
                steps = steps,
                capacityShare = capacityWeight(maxKhz, topMax),
                role = roleOf(maxKhz, cores, topMax, policies.size, sameTopAsAnother, isLowest = maxKhz == bottomMax),
                irregularLadder = isIrregularLadder(p.availableFreqsKhz)
            )
        }.sortedBy { it.policyId }

        val thin = clusters.filter { it.steps < 4 }.map { it.policyId }
        val irregular = clusters.filter { it.irregularLadder }.map { it.policyId }

        val notes = mutableListOf<String>()
        notes.add(
            "Device profile: ${clusters.size} cluster(s), ${clusters.sumOf { it.cores }} core(s), " +
                "top OPP ${topMax / 1000} MHz."
        )
        if (thin.isNotEmpty()) {
            notes.add(
                "Device profile: policy ${thin.joinToString()} exposes fewer than 4 OPP steps; " +
                    "graded frequency selection is limited there (kernel publishes no full frequency list)."
            )
        }
        if (irregular.isNotEmpty()) {
            notes.add(
                "Device profile: policy ${irregular.joinToString()} has an uneven OPP ladder; " +
                    "capacities are measured per step instead of assumed evenly spaced."
            )
        }
        return Summary(
            clusters = clusters,
            totalCores = clusters.sumOf { it.cores },
            topMaxKhz = topMax,
            thinLadders = thin,
            notes = notes
        )
    }

    /**
     * Learns the lowest frequency a policy actually accepts.
     *
     * Only after [confirmCount] consistent refusals inside [confirmWindowMs], so a one-off rejection during a
     * governor switch is not mistaken for a hardware floor. [noteAccepted] clears the floor immediately when the
     * kernel later takes a lower value, which is how a temporary thermal/power-HAL clamp is forgotten again.
     * A floor that is not re-confirmed for [floorTtlMs] also expires, so a temporary clamp is retried instead of
     * being pinned forever (the loop stops asking below a learned floor, which would otherwise never re-test it).
     */
    class FloorBook(
        private val confirmCount: Int = 6,
        private val confirmWindowMs: Long = 6_000L,
        private val floorTtlMs: Long = 30_000L
    ) {
        private class Entry {
            var candidateKhz = 0L
            var count = 0
            var firstSeenMs = 0L
            var floorKhz = 0L
            var confirmedMs = 0L
        }

        private val entries = HashMap<Int, Entry>()

        fun reset() = entries.clear()

        fun learnedFloor(policyId: Int): Long = entries[policyId]?.floorKhz ?: 0L

        /**
         * The kernel kept [clampedKhz] even though a lower value was written.
         * @return true when a floor was learned (or raised) by this call
         */
        fun noteClamped(policyId: Int, clampedKhz: Long, nowMs: Long): Boolean {
            if (clampedKhz <= 0L) return false
            val e = entries.getOrPut(policyId) { Entry() }
            if (e.floorKhz > 0L && clampedKhz <= e.floorKhz) {
                // Still clamped at the known floor: keep it alive.
                e.confirmedMs = nowMs
                return false
            }
            if (e.candidateKhz != clampedKhz || nowMs - e.firstSeenMs > confirmWindowMs) {
                e.candidateKhz = clampedKhz
                e.count = 0
                e.firstSeenMs = nowMs
            }
            e.count++
            if (e.count >= confirmCount && clampedKhz > e.floorKhz) {
                e.floorKhz = clampedKhz
                e.confirmedMs = nowMs
                e.count = 0
                return true
            }
            return false
        }

        /** The kernel accepted [acceptedKhz]; a learned floor above it was only a temporary clamp. */
        fun noteAccepted(policyId: Int, acceptedKhz: Long): Boolean {
            val e = entries[policyId] ?: return false
            if (acceptedKhz <= 0L) return false
            if (e.floorKhz > 0L && acceptedKhz < e.floorKhz) {
                e.floorKhz = 0L
                e.candidateKhz = 0L
                e.count = 0
                e.confirmedMs = 0L
                return true
            }
            return false
        }

        /** [requestedKhz] raised to the learned floor, or unchanged when nothing was learned (or it expired). */
        fun effectiveMin(policyId: Int, requestedKhz: Long, nowMs: Long = 0L): Long {
            val e = entries[policyId] ?: return requestedKhz
            if (e.floorKhz <= 0L) return requestedKhz
            if (nowMs > 0L && e.confirmedMs > 0L && nowMs - e.confirmedMs > floorTtlMs) {
                // Not re-confirmed for a while: forget it and let the loop retry a lower step once.
                e.floorKhz = 0L
                e.candidateKhz = 0L
                e.count = 0
                e.confirmedMs = 0L
                return requestedKhz
            }
            return if (e.floorKhz > requestedKhz) e.floorKhz else requestedKhz
        }
    }
}
