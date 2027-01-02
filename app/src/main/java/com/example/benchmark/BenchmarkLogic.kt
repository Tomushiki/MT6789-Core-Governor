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

package com.example.benchmark

/** Pure benchmark rules (no Android dependencies): data, safety checks, core masks. */
enum class BenchMode { MY_SETTINGS, UNTHROTTLED }

enum class BenchKind { CPU_SINGLE, CPU_CLUSTER, CPU_ALL, GPU, CPU_GPU }

enum class AbortReason { CANCELLED, CPU_TEMP, GPU_TEMP, BATTERY_TEMP, SENSOR_LOST, CHARGING, SCREEN_OFF, CALL, APP_LEFT, GOVERNOR_CHANGED, ERROR }

enum class Blocker { NO_ROOT, LOW_BATTERY, PLUGGED, SCREEN_OFF, CALL, BATTERY_WARM, NOT_COOL, NO_TEMP_SENSOR, GOVERNOR_OFF }

/** Live readings. NaN = the phone does not report it. */
data class BenchEnv(
    val cpuC: Float = Float.NaN,
    val gpuC: Float = Float.NaN,
    val batteryC: Float = Float.NaN,
    val batteryPct: Int = -1,
    val plugged: Boolean = false,
    val interactive: Boolean = true,
    val inCall: Boolean = false
)

/** The user's own safety cutoffs, read fresh for every sample. */
data class BenchLimits(val cpuMaxC: Float, val gpuMaxC: Float, val ignoreThermal: Boolean)

object BenchmarkRules {
    /** [written] is null without a GPU control path. A clock within 3% of [targetMhz] counts as reached. */
    fun gpuPeak(written: Boolean?, targetMhz: Int, achievedMhz: Int?): GpuPeak = when {
        written == null -> GpuPeak.UNSUPPORTED
        !written || targetMhz <= 0 || achievedMhz == null || achievedMhz < targetMhz * 0.97f -> GpuPeak.FAILED
        else -> GpuPeak.VERIFIED
    }

    const val BATTERY_ABORT_C = 45f
    const val BATTERY_START_C = 38f
    const val MIN_BATTERY_PCT = 30
    /** A start is "cool" when each die is at least this far under its cutoff. */
    const val COOL_MARGIN_C = 25f
    const val CAL_COOL_MARGIN_C = 12f
    const val CAL_BATTERY_START_C = 42f
    const val CAL_MIN_BATTERY_PCT = 20
    /** Consecutive samples without a temperature before the run is stopped. */
    const val MAX_MISSED = 4
    /** Scores are only compared between runs made with the same workload code. */
    const val WORKLOAD_VERSION = 2

    fun abortReason(env: BenchEnv, limits: BenchLimits, missedSamples: Int): AbortReason? = when {
        !env.interactive -> AbortReason.SCREEN_OFF
        env.inCall -> AbortReason.CALL
        env.plugged -> AbortReason.CHARGING
        limits.ignoreThermal -> null
        env.batteryC.isNaN() -> AbortReason.SENSOR_LOST
        env.batteryC >= BATTERY_ABORT_C -> AbortReason.BATTERY_TEMP
        missedSamples >= MAX_MISSED -> AbortReason.SENSOR_LOST
        env.cpuC >= limits.cpuMaxC -> AbortReason.CPU_TEMP
        env.gpuC >= limits.gpuMaxC -> AbortReason.GPU_TEMP
        else -> null
    }

    fun isCool(env: BenchEnv, limits: BenchLimits, calibrating: Boolean = false): Boolean {
        val margin = if (calibrating) CAL_COOL_MARGIN_C else COOL_MARGIN_C
        return (env.cpuC.isNaN() || env.cpuC <= limits.cpuMaxC - margin) &&
            (env.gpuC.isNaN() || env.gpuC <= limits.gpuMaxC - margin)
    }

    fun blockers(env: BenchEnv, limits: BenchLimits, mode: BenchMode, governorRunning: Boolean, root: Boolean, calibrating: Boolean = false): List<Blocker> {
        val out = ArrayList<Blocker>()
        if (!root) out.add(Blocker.NO_ROOT)
        if (env.batteryPct < (if (calibrating) CAL_MIN_BATTERY_PCT else MIN_BATTERY_PCT)) out.add(Blocker.LOW_BATTERY)
        if (env.plugged) out.add(Blocker.PLUGGED)
        if (!env.interactive) out.add(Blocker.SCREEN_OFF)
        if (env.inCall) out.add(Blocker.CALL)
        if (!limits.ignoreThermal && (env.batteryC.isNaN() || env.batteryC > (if (calibrating) CAL_BATTERY_START_C else BATTERY_START_C))) out.add(Blocker.BATTERY_WARM)
        if (!isCool(env, limits, calibrating)) out.add(Blocker.NOT_COOL)
        if (!limits.ignoreThermal && (env.cpuC.isNaN() || env.gpuC.isNaN())) out.add(Blocker.NO_TEMP_SENSOR)
        if (mode == BenchMode.MY_SETTINGS && !governorRunning) out.add(Blocker.GOVERNOR_OFF)
        return out
    }

    /** Hex CPU mask for toybox taskset. */
    fun affinityMask(cpus: Collection<Int>): String {
        var mask = 0L
        for (c in cpus) if (c in 0..62) mask = mask or (1L shl c)
        return java.lang.Long.toHexString(mask)
    }

    /** Parses "0-3,6" as found in Cpus_allowed_list. */
    fun parseCpuList(text: String): Set<Int> {
        val out = HashSet<Int>()
        for (part in text.trim().split(',')) {
            val ends = part.split('-')
            val a = ends[0].trim().toIntOrNull() ?: continue
            val b = ends.getOrNull(1)?.trim()?.toIntOrNull() ?: a
            for (c in a..b) out.add(c)
        }
        return out
    }
}

/** Mean and peak of the samples that really arrived; NaN when there were none. */
class Stat {
    private var sum = 0.0
    var count = 0
        private set
    var max = Float.NaN
        private set

    fun add(v: Float) {
        if (v.isNaN() || v.isInfinite()) return
        sum += v
        count++
        if (max.isNaN() || v > max) max = v
    }

    fun mean(): Float = if (count == 0) Float.NaN else (sum / count).toFloat()
}
