/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.example

import com.example.governor.GpuNodes
import com.example.governor.SysfsParsers
import org.junit.Assert.assertEquals
import org.junit.Test

class GpuNodesTest {
    private val dump = """
        [00] freq = 806000, volt = 80000, vsram = 87500, gpufreq_power = 726
        [01] freq = 500000, volt = 70000, vsram = 87500, gpufreq_power = 419
        [02] freq = 500000, volt = 69000, vsram = 87500, gpufreq_power = 400
        [03] freq = 390000, volt = 65000, vsram = 87500, gpufreq_power = 286
    """.trimIndent()

    @Test
    fun legacyTableKeepsReachableOppsLowestFirst() {
        val table = GpuNodes.legacyTable(SysfsParsers.parseGpufreqOppTable(dump)).sortedOpps
        assertEquals(listOf(390_000L, 500_000L, 806_000L), table.map { it.freqKhz })
        assertEquals(listOf(3, 1, 0), table.map { it.oppIndex })
    }

    @Test
    fun legacyPinsByFrequencyAndV2ByIndex() {
        val opp = GpuNodes.legacyTable(SysfsParsers.parseGpufreqOppTable(dump)).sortedOpps.first()
        assertEquals("390000", GpuNodes.pinValue(GpuNodes.V1_OPP_FREQ, opp))
        assertEquals("0", GpuNodes.releaseValue(GpuNodes.V1_OPP_FREQ))
        assertEquals("3", GpuNodes.pinValue("/proc/gpufreqv2/fix_target_opp_index", opp))
        assertEquals("-1", GpuNodes.releaseValue("/proc/gpufreqv2/fix_target_opp_index"))
    }

    @Test
    fun varDumpReadsTheCurrentOpp() {
        val raw = """
            g_cur_opp_idx = 1, g_cur_opp_freq = 500000, g_cur_opp_vgpu = 70000, g_cur_opp_vsram_gpu = 87500
            real clock freq = 499999, MFGPLL freq = 2000000, real vgpu = 70000, real vsram_gpu = 87500
            gpu_loading = 42
        """.trimIndent()
        val parsed = SysfsParsers.parseGpufreqStatus(raw, emptyList())
        assertEquals(1, parsed.oppIndex)
        assertEquals(500_000L, parsed.freqKhz)
        assertEquals(42f, parsed.utilPct!!, 0.01f)
    }
}
