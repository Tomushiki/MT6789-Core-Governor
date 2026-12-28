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

import com.example.governor.PowerModel
import com.example.model.BatteryState
import com.example.model.CpuPolicySpec
import com.example.model.EfficiencyMode
import com.example.model.GovernorConfig
import com.example.model.GpuOpp
import com.example.model.GpuSpec
import com.example.model.HardwareSpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File

class PowerModelTest {

    private lateinit var tempDir: File
    private lateinit var modelFile: File
    private lateinit var model: PowerModel

    private val sampleHw = HardwareSpec(
        discoveredAtMs = 1L,
        rootGranted = true,
        cpuPolicies = listOf(
            CpuPolicySpec(
                policyId = 0,
                name = "LITTLE",
                path = "/sys/devices/system/cpu/cpufreq/policy0",
                relatedCpus = listOf(0, 1, 2, 3, 4, 5),
                availableFreqsKhz = listOf(500_000L, 1_000_000L, 1_500_000L, 2_000_000L),
                origGovernor = "schedutil",
                origMinFreqKhz = 500_000L,
                origMaxFreqKhz = 2_000_000L
            )
        ),
        gpu = GpuSpec(
            discovered = true,
            oppTable = listOf(
                GpuOpp(oppIndex = 3, freqKhz = 400_000L),
                GpuOpp(oppIndex = 2, freqKhz = 600_000L),
                GpuOpp(oppIndex = 1, freqKhz = 800_000L),
                GpuOpp(oppIndex = 0, freqKhz = 1_000_000L)
            ),
            availableFreqsKhz = listOf(400_000L, 600_000L, 800_000L, 1_000_000L)
        )
    )

    @Before
    fun setUp() {
        tempDir = File(System.getProperty("java.io.tmpdir"), "cg_pm_test_${System.nanoTime()}").apply { mkdirs() }
        modelFile = File(tempDir, "power_model.json")
        model = PowerModel(modelFile)
        model.updateHardwareSpec(sampleHw)
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun defaultConfigEfficiencyDefaults() {
        val defaults = GovernorConfig()
        assertEquals(EfficiencyMode.BALANCED, defaults.efficiencyMode)
        assertEquals(60, defaults.minConfidencePct)
    }

    private fun freshModel(): PowerModel {
        val f = File(tempDir, "m_${System.nanoTime()}.json")
        return PowerModel(f).also { it.updateHardwareSpec(sampleHw) }
    }

    private fun tick(
        m: PowerModel,
        t: Long,
        watts: Float,
        cpuFreq: Int,
        cpuUtil: Float = 40f,
        gpuFreq: Int = 600,
        gpuUtil: Float = 30f,
        charging: Boolean = false
    ) {
        m.trainStepInternal(
            timestampMs = t, watts = watts, isCharging = charging, isInteractive = true,
            isSleepSaving = false, isGame = false, fgPkg = "com.app",
            clusterCount = 1, clusterPolicyIds = intArrayOf(0), clusterFreqMhz = intArrayOf(cpuFreq),
            clusterUtilPct = floatArrayOf(cpuUtil), clusterCoreCounts = intArrayOf(6),
            gpuAvailable = true, gpuFreqMhz = gpuFreq, gpuUtilPct = gpuUtil,
            batteryState = if (charging) BatteryState.CHARGING else BatteryState.DISCHARGING
        )
    }

    @Test
    fun recentErrorNeedsThreeMeasuredTicks() {
        val m = freshModel()
        assertEquals(100f, m.recentErrorPct(), 0.01f)
        // A draw far from the model's estimate pins the clamped error at 200%, so the value cannot be the sentinel.
        tick(m, 10_000L, 0.1f, cpuFreq = 1000)
        tick(m, 11_000L, 0.1f, cpuFreq = 1000)
        assertEquals(100f, m.recentErrorPct(), 0.01f)
        tick(m, 12_000L, 0.1f, cpuFreq = 1000)
        assertEquals(200f, m.recentErrorPct(), 0.1f)
    }
}
