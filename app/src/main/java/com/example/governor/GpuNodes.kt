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

import com.example.model.GpuOpp

/**
 * v12.25.1: the two MediaTek GPU frequency interfaces.
 *
 * gpufreqv2 (e.g. Helio G99) pins by OPP index and releases with -1. The legacy gpufreq driver
 * (e.g. Helio G90, kernel 4.14) pins by frequency in kHz and releases with 0.
 */
object GpuNodes {
    const val V1_OPP_DUMP = "/proc/gpufreq/gpufreq_opp_dump"
    const val V1_VAR_DUMP = "/proc/gpufreq/gpufreq_var_dump"
    const val V1_OPP_FREQ = "/proc/gpufreq/gpufreq_opp_freq"

    fun isLegacy(path: String): Boolean = path == V1_OPP_FREQ

    /** What to write to [path] to pin [opp]. */
    fun pinValue(path: String, opp: GpuOpp): String =
        if (isLegacy(path)) opp.freqKhz.toString() else opp.oppIndex.toString()

    /** What to write to [path] to hand the clock back to the kernel. */
    fun releaseValue(path: String): String = if (isLegacy(path)) "0" else "-1"

    /** The legacy driver pins the first entry with a matching frequency, so later duplicates are unreachable. */
    fun legacyTable(table: ParsedOppTableResult): ParsedOppTableResult =
        table.copy(sortedOpps = table.sortedOpps.sortedBy { it.oppIndex }.distinctBy { it.freqKhz }.sortedBy { it.freqKhz })
}
