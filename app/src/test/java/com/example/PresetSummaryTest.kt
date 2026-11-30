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

package com.example

import com.example.governor.PresetSummarizer
import com.example.model.CpuPolicySpec
import com.example.model.FreqRange
import com.example.model.GovernorConfig
import com.example.model.GpuSpec
import com.example.model.HardwareSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PresetSummaryTest {

    private fun policy(id: Int, freqs: List<Long>) = CpuPolicySpec(
        policyId = id,
        name = "policy$id",
        path = "/sys/devices/system/cpu/cpufreq/policy$id",
        relatedCpus = listOf(id),
        availableFreqsKhz = freqs,
        origGovernor = "schedutil",
        origMinFreqKhz = freqs.first(),
        origMaxFreqKhz = freqs.last()
    )

    private val little = listOf(500_000L, 1_000_000L, 2_000_000L)
    private val big = listOf(800_000L, 1_600_000L, 2_600_000L)
    private val gpu = listOf(300_000L, 600_000L, 900_000L)

    private fun hw(withGpu: Boolean = true) = HardwareSpec(
        cpuPolicies = listOf(policy(6, big), policy(0, little)),
        gpu = if (withGpu) GpuSpec(discovered = true, availableFreqsKhz = gpu) else GpuSpec()
    )

    @Test fun missingRangesFallBackToTheFullHardwareRange() {
        val s = PresetSummarizer.summarize(GovernorConfig(), hw())
        assertEquals(listOf(0, 6), s.normal.cpu.map { it.policyId })
        val row = s.normal.cpu.first()
        assertEquals(500_000L, row.allowedMinKhz)
        assertEquals(2_000_000L, row.allowedMaxKhz)
        assertEquals(row.availMaxKhz, row.allowedMaxKhz)
        assertNotNull(s.normal.gpu)
        assertEquals(900_000L, s.normal.gpu!!.allowedMaxKhz)
    }

    @Test fun savedRangesAreClampedToWhatTheHardwareOffers() {
        val base = GovernorConfig()
        val cfg = base.copy(
            normalMode = base.normalMode.copy(
                cpuRangesKhz = mapOf(0 to FreqRange(100_000L, 9_000_000L)),
                gpuRangeKhz = FreqRange(600_000L, 600_000L)
            )
        )
        val s = PresetSummarizer.summarize(cfg, hw())
        val row = s.normal.cpu.first { it.policyId == 0 }
        assertEquals(500_000L, row.allowedMinKhz)
        assertEquals(2_000_000L, row.allowedMaxKhz)
        assertEquals(600_000L, s.normal.gpu!!.allowedMinKhz)
        assertEquals(600_000L, s.normal.gpu!!.allowedMaxKhz)
    }

    @Test fun noGpuMeansNoGpuRow() {
        assertNull(PresetSummarizer.summarize(GovernorConfig(), hw(withGpu = false)).normal.gpu)
    }

    @Test fun launchBurstFlagFollowsEnabledAndDuration() {
        val base = GovernorConfig()
        val s = PresetSummarizer.summarize(base, hw())
        assertEquals(true, s.normal.launchBurst)
        assertEquals(false, s.game.launchBurst)
        val off = base.copy(normalMode = base.normalMode.copy(launchBurstDurationMs = 0L))
        assertEquals(false, PresetSummarizer.summarize(off, hw()).normal.launchBurst)
    }

    @Test fun formatKhzSwitchesBetweenMhzAndGhz() {
        assertEquals("850 MHz", PresetSummarizer.formatKhz(850_000L))
        assertEquals("2.60 GHz", PresetSummarizer.formatKhz(2_600_000L))
    }

    @Test fun headlineListsTopClocksAndLimits() {
        val s = PresetSummarizer.summarize(GovernorConfig(), hw())
        val h = PresetSummarizer.headline(s)
        assertEquals(true, h.startsWith("CPU 2.60 GHz"))
        assertEquals(true, h.contains("GPU 900 MHz"))
    }
}
