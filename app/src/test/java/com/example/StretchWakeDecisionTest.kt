package com.example

import com.example.governor.CpuTickSnapshot
import com.example.governor.StretchWakePolicy
import com.example.model.CpuPolicySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StretchWakeDecisionTest {
    private fun policy(id: Int, cpus: List<Int>) = CpuPolicySpec(
        policyId = id,
        name = "policy$id",
        path = "/sys/devices/system/cpu/cpufreq/policy$id",
        relatedCpus = cpus,
        availableFreqsKhz = listOf(1_000_000L, 2_000_000L),
        origGovernor = "schedutil",
        origMinFreqKhz = 1_000_000L,
        origMaxFreqKhz = 2_000_000L
    )

    private fun tick(cpu: Int, total: Long, idle: Long) = CpuTickSnapshot(cpu, total, idle)

    @Test
    fun busiestClusterThresholdIs60NotTotal40() {
        // Two single-core clusters, each 50% busy: total 50% would wake the old 40% rule, but no cluster reaches 60%.
        val policies = listOf(policy(0, listOf(0)), policy(1, listOf(1)))
        val prev = mapOf(0 to tick(0, 1_000L, 500L), 1 to tick(1, 1_000L, 500L))
        val curr = mapOf(0 to tick(0, 2_000L, 1_000L), 1 to tick(1, 2_000L, 1_000L))
        val r = StretchWakePolicy.evaluate(policies, prev, curr, null, null, false)
        assertFalse(r.wake)
        assertEquals(50f, r.maxClusterLoadPct, 0.1f)
    }

    @Test
    fun wakesWhenBusiestClusterReaches60() {
        // One 70% core and one 10% core: cluster max 70 >= 60.
        val policies = listOf(policy(0, listOf(0)), policy(1, listOf(1)))
        val prev = mapOf(0 to tick(0, 1_000L, 500L), 1 to tick(1, 1_000L, 500L))
        val curr = mapOf(
            0 to tick(0, 2_000L, 800L),  // 70% busy
            1 to tick(1, 2_000L, 1_400L) // 10% busy
        )
        val r = StretchWakePolicy.evaluate(policies, prev, curr, null, null, false)
        assertTrue(r.wake)
        assertEquals(70f, r.maxClusterLoadPct, 0.1f)
        assertEquals(prev, r.baselinePrevTicks)
        assertEquals(curr, r.currTicks)
    }

    @Test
    fun gpuOnlySpikeWakesAndReturnsPreviousSnapshotForNextTick() {
        val policies = listOf(policy(0, listOf(0)))
        val prev = mapOf(0 to tick(0, 1_000L, 900L))
        val curr = mapOf(0 to tick(0, 2_000L, 1_900L))
        val r = StretchWakePolicy.evaluate(policies, prev, curr, prevGpuLoadPct = 20f, gpuLoadPct = 80f, useBusiestCore = false)
        assertTrue(r.wake)
        assertEquals(20f, r.baselineGpuLoadPct)
        assertEquals(prev, r.baselinePrevTicks)
        assertTrue((r.gpuRisePct ?: 0f) >= 30f)
    }

    @Test
    fun lowGpuLoadDoesNotWake() {
        val policies = listOf(policy(0, listOf(0)))
        val prev = mapOf(0 to tick(0, 1_000L, 900L))
        val curr = mapOf(0 to tick(0, 2_000L, 1_900L))
        val r = StretchWakePolicy.evaluate(policies, prev, curr, 10f, 25f, false)
        assertFalse(r.wake)
        assertNull(r.baselinePrevTicks?.get(99))
    }
}
