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
 * v9.3.1 (Section 7): CPU base governor selection rules (pure).
 */
object BaseGovernorPolicy {
    const val AUTO = "auto"

    private val CPU_ORDER = listOf(
        "performance", "schedutil", "ondemand", "conservative", "powersave", "userspace"
    )

    /** Governors truly offered on every CPU policy, plus Auto is added by the UI. */
    fun cpuOptions(perPolicyAvailable: List<List<String>>): List<String> {
        val lists = perPolicyAvailable.map { list -> list.map { it.trim().lowercase() }.filter { it.isNotEmpty() } }
        if (lists.isEmpty()) return emptyList()
        val common = lists.drop(1).fold(lists.first().toSet()) { acc, list -> acc intersect list.toSet() }
        if (common.isEmpty()) return emptyList()
        val ordered = ArrayList<String>()
        for (g in CPU_ORDER) if (g in common) ordered.add(g)
        common.filter { it !in ordered }.sorted().forEach { ordered.add(it) }
        return ordered
    }

    fun sanitize(choice: String?, options: List<String>): String {
        val clean = choice?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty() || clean == AUTO) return AUTO
        if (options.isNotEmpty() && clean !in options.map { it.lowercase() }) return AUTO
        return clean
    }

    fun isSpecific(choice: String?): Boolean {
        val clean = choice?.trim()?.lowercase().orEmpty()
        return clean.isNotEmpty() && clean != AUTO
    }

    /** What Auto means for CPU: performance when available, powersave otherwise. Specific choices stay strict. */
    fun autoGovernor(performanceAvailable: Boolean): String =
        if (performanceAvailable) "performance" else "powersave"

    /** Whether CPU min=max pinning must fall back to max-only writes. */
    fun writesMaxOnly(choice: String?, minRejected: Boolean): Boolean {
        if (isSpecific(choice)) return minRejected
        // Auto: performance pins max-only until min is confirmed to stick; powersave keeps min/max pairing.
        return minRejected
    }

    const val WARN_CPU_MIN_IGNORED = "cpu_min_ignored"
    const val WARN_CPU_POWERSAVE_SLOW = "cpu_powersave_slow"
    const val WARN_CPU_WRITE_FAILED = "cpu_write_failed"
    const val WARN_GPU_WRITE_FAILED = "gpu_write_failed"
    const val WARN_GPU_FALLBACK = "gpu_fallback"
    const val WARN_GPU_TEST_DONE = "gpu_test_done"
    const val WARN_GPU_TEST_NONE = "gpu_test_none"
    const val WARN_GPU_CLOCK_MISMATCH = "gpu_clock_mismatch"
}

/**
 * v9.3.1 (Section 6/7): GPU governor rules (pure).
 */
object GpuGovernorPolicy {
    const val AUTO = BaseGovernorPolicy.AUTO

    private val GPU_ORDER = listOf(
        "performance", "simple_ondemand", "dummy", "powersave", "userspace",
        "msm-adreno-tz", "mali", "ondemand", "conservative", "schedutil"
    )

    fun options(available: List<String>): List<String> {
        val clean = available.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        val ordered = ArrayList<String>()
        for (g in GPU_ORDER) if (g in clean) ordered.add(g)
        clean.filter { it !in ordered }.sorted().forEach { ordered.add(it) }
        return ordered
    }

    fun sanitize(choice: String?, available: List<String>): String {
        val clean = choice?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty() || clean == AUTO) return AUTO
        if (available.isNotEmpty() && clean !in available.map { it.lowercase() }) return AUTO
        return clean
    }

    fun isSpecific(choice: String?): Boolean {
        val clean = choice?.trim()?.lowercase().orEmpty()
        return clean.isNotEmpty() && clean != AUTO
    }

    /** Auto GPU base governor: performance when offered (Section 6), otherwise the original governor. */
    fun autoGovernor(available: List<String>, originalGovernor: String?): String? {
        val lower = available.map { it.lowercase() }
        if ("performance" in lower) return "performance"
        return originalGovernor?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun desiredGovernor(choice: String?, available: List<String>, originalGovernor: String?): String? =
        if (isSpecific(choice)) choice?.trim()?.lowercase() else autoGovernor(available, originalGovernor)

    /** The stability test only ever tries these candidates, never powersave/userspace. */
    val STABILITY_CANDIDATES = listOf("performance", "dummy", "simple_ondemand")

    fun stabilityCandidates(available: List<String>): List<String> {
        val lower = available.map { it.lowercase() }
        return STABILITY_CANDIDATES.filter { it in lower }
    }

    /**
     * Sleep saving wants the lowest GPU clock. If the chosen governor is performance and it blocks the
     * lowest step, temporarily switch to the saved original governor (restored on wake).
     */
    fun governorForSleep(
        choice: String?,
        available: List<String>,
        originalGovernor: String?,
        performanceBlocksLowest: Boolean
    ): String? {
        val desired = desiredGovernor(choice, available, originalGovernor)
        if (desired == "performance" && performanceBlocksLowest) {
            val orig = originalGovernor?.trim()
            return if (!orig.isNullOrEmpty() && orig.lowercase() != "performance") orig else desired
        }
        return desired
    }

    /** Auto GPU may fall back to the previous governor when a clock check fails; a specific choice may not. */
    fun mayAutoFallback(choice: String?): Boolean = !isSpecific(choice)
}

/**
 * v9.3.1 (Section 8): pure usage-stats query gap selection.
 */
object ForegroundQueryPolicy {
    const val TOUCH_RECENT_MS = 1_500L
    const val TOUCH_QUERY_GAP_MS = 250L
    const val BURST_QUERY_GAP_MS = 500L
    const val STEADY_QUERY_GAP_MS = 1_000L

    fun usageGapMs(nowMs: Long, burst: Boolean, lastTouchMs: Long): Long {
        if (lastTouchMs > 0L && nowMs >= lastTouchMs && nowMs - lastTouchMs <= TOUCH_RECENT_MS) {
            return TOUCH_QUERY_GAP_MS
        }
        return if (burst) BURST_QUERY_GAP_MS else STEADY_QUERY_GAP_MS
    }
}
