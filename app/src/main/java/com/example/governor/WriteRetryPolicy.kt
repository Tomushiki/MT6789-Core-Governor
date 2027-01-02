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

/**
 * v9.3.1 (Section 5): write failure retry delays and failure-log throttling.
 *
 * CPU frequency/governor nodes and the GPU fix-opp + GPU devfreq governor nodes retry after 750 ms;
 * every other sysfs path keeps the old 6 s retry delay.
 */
object WriteRetryPolicy {
    const val FAST_RETRY_MS = 750L
    const val SLOW_RETRY_MS = 6_000L
    const val FAILURE_LOG_INTERVAL_MS = 10_000L

    fun retryDelayMs(path: String): Long {
        val p = path.lowercase()
        if (p.contains("/cpufreq/")) return FAST_RETRY_MS
        if (p.endsWith("/fix_target_opp_index") || GpuNodes.isLegacy(p)) return FAST_RETRY_MS
        val excluded = p.contains("dvfsrc") || p.contains("ddr") || p.contains("dmc") ||
            p.contains("dram") || p.contains("/mif") || p.contains("bus")
        if (!excluded && p.endsWith("/governor") &&
            ((p.contains("/devfreq/") && (p.contains("mali") || p.contains("gpu"))) ||
                (p.contains("/kgsl/kgsl-3d0/devfreq") || p.contains("/kgsl-3d0/devfreq")))
        ) return FAST_RETRY_MS
        return SLOW_RETRY_MS
    }

    /** True when the failure message for [path] should be logged now (at most once per 10 s per path). */
    class FailureLogThrottle(
        private val intervalMs: Long = FAILURE_LOG_INTERVAL_MS
    ) {
        private val lastLogged = java.util.concurrent.ConcurrentHashMap<String, Long>()

        fun shouldLog(path: String, nowMs: Long): Boolean {
            val prev = lastLogged[path]
            if (prev != null && nowMs >= prev && nowMs - prev < intervalMs) return false
            lastLogged[path] = nowMs
            return true
        }

        fun clear(path: String) {
            lastLogged.remove(path)
        }

        fun clearAll() {
            lastLogged.clear()
        }
    }
}
