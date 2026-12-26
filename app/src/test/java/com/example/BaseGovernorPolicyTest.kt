package com.example

import com.example.governor.BaseGovernorPolicy
import com.example.governor.GpuGovernorPolicy
import com.example.governor.GpuGovernorStabilityTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BaseGovernorPolicyTest {
    @Test
    fun cpuOptionsOnlyIncludeGovernorsOnEveryPolicy() {
        val options = BaseGovernorPolicy.cpuOptions(
            listOf(
                listOf("performance", "schedutil", "powersave", "userspace"),
                listOf("performance", "schedutil", "powersave", "ondemand"),
                listOf("performance", "schedutil", "powersave")
            )
        )
        assertEquals(listOf("performance", "schedutil", "powersave"), options)
    }

    @Test
    fun sanitizeAndSpecificRules() {
        val options = listOf("performance", "schedutil", "powersave")
        assertEquals("auto", BaseGovernorPolicy.sanitize(null, options))
        assertEquals("auto", BaseGovernorPolicy.sanitize("  ", options))
        assertEquals("auto", BaseGovernorPolicy.sanitize("USERSPACE", options))
        assertEquals("schedutil", BaseGovernorPolicy.sanitize(" SchedUtil ", options))
        assertFalse(BaseGovernorPolicy.isSpecific("auto"))
        assertTrue(BaseGovernorPolicy.isSpecific("schedutil"))
        assertEquals("performance", BaseGovernorPolicy.autoGovernor(true))
        assertEquals("powersave", BaseGovernorPolicy.autoGovernor(false))
    }

    @Test
    fun gpuSanitizeAutoAndSpecificRules() {
        val avail = listOf("performance", "simple_ondemand", "powersave", "userspace")
        assertEquals("auto", GpuGovernorPolicy.sanitize("dummy", avail))
        assertEquals("simple_ondemand", GpuGovernorPolicy.sanitize("SIMPLE_ONDEMAND", avail))
        assertEquals("performance", GpuGovernorPolicy.autoGovernor(avail, "simple_ondemand"))
        assertEquals("simple_ondemand", GpuGovernorPolicy.autoGovernor(listOf("simple_ondemand"), "simple_ondemand"))
        assertNull(GpuGovernorPolicy.autoGovernor(emptyList(), null))
        // Stability candidates never include powersave or userspace.
        assertEquals(
            listOf("performance", "dummy", "simple_ondemand"),
            GpuGovernorPolicy.stabilityCandidates(listOf("powersave", "userspace", "simple_ondemand", "performance", "dummy"))
        )
        assertFalse(GpuGovernorPolicy.stabilityCandidates(listOf("powersave", "userspace")).isNotEmpty())
    }

    @Test
    fun sleepSavingDropsPerformanceWhenItBlocksLowestClock() {
        val avail = listOf("performance", "simple_ondemand", "powersave")
        assertEquals(
            "simple_ondemand",
            GpuGovernorPolicy.governorForSleep("auto", avail, "simple_ondemand", performanceBlocksLowest = true)
        )
        assertEquals(
            "performance",
            GpuGovernorPolicy.governorForSleep("auto", avail, "simple_ondemand", performanceBlocksLowest = false)
        )
        assertEquals(
            "simple_ondemand",
            GpuGovernorPolicy.governorForSleep("simple_ondemand", avail, "performance", performanceBlocksLowest = true)
        )
    }

    @Test
    fun gpuStabilityTestNeedsFiveOverridesIn30Seconds() {
        val t = GpuGovernorStabilityTest()
        val state = GpuGovernorStabilityTest.State()
        assertFalse(t.shouldStart(state, listOf(1_000L, 2_000L, 3_000L, 4_000L), 5_000L, autoGpu = true))
        assertTrue(t.shouldStart(state, listOf(1_000L, 2_000L, 3_000L, 4_000L, 5_000L), 5_000L, autoGpu = true))
        assertFalse(t.shouldStart(state, listOf(1_000L, 2_000L, 3_000L, 4_000L, 5_000L), 5_000L, autoGpu = false))
        assertFalse(t.shouldStart(state, listOf(1_000L, 2_000L, 3_000L, 4_000L, 40_000L), 41_000L, autoGpu = true))
    }

    @Test
    fun stabilityTestChoosesFewestOverridesAndPerformanceWinsTie() {
        val t = GpuGovernorStabilityTest()
        var r = t.begin(listOf("performance", "dummy", "simple_ondemand"))
        assertEquals(GpuGovernorStabilityTest.Action.APPLY_CANDIDATE, r.action)
        var state = r.state
        // Idle windows do not count toward the 30 s trial.
        r = t.step(state, nowMs = 10_000L, deltaActiveMs = 30_000L, windowUsable = false, overridesSinceLastTick = 0)
        assertEquals(GpuGovernorStabilityTest.Action.NONE, r.action)
        assertEquals(0L, r.state.candidateActiveMs)
        // performance: 2 overrides
        state = t.step(r.state, 20_000L, 30_000L, true, 2).state
        // dummy: 0 overrides
        r = t.step(state, 40_000L, 1_000L, true, 0)
        assertEquals(GpuGovernorStabilityTest.Action.APPLY_CANDIDATE, r.action)
        assertEquals("dummy", r.candidate)
        state = t.step(r.state, 70_000L, 30_000L, true, 0).state
        // simple_ondemand: 3 overrides -> dummy wins with 0
        r = t.step(state, 100_000L, 30_000L, true, 3)
        assertEquals(GpuGovernorStabilityTest.Action.FINISH, r.action)
        assertEquals("dummy", r.candidate)
        assertTrue(r.state.done)

        // Tie between performance and dummy: performance wins.
        var r2 = t.begin(listOf("dummy", "performance"))
        var s2 = t.step(r2.state, 10_000L, 30_000L, true, 1).state
        r2 = t.step(s2, 40_000L, 30_000L, true, 1)
        assertEquals(GpuGovernorStabilityTest.Action.FINISH, r2.action)
        assertEquals("performance", r2.candidate)
    }

    @Test
    fun stabilityWindowsSkipIdleThermalAndPowerCap() {
        assertTrue(GpuGovernorStabilityTest.isWindowUsable(true, false, false, false, 30f))
        assertFalse(GpuGovernorStabilityTest.isWindowUsable(true, false, false, false, 5f))
        assertFalse(GpuGovernorStabilityTest.isWindowUsable(true, false, true, false, 80f))
        assertFalse(GpuGovernorStabilityTest.isWindowUsable(true, false, false, true, 80f))
        assertFalse(GpuGovernorStabilityTest.isWindowUsable(false, false, false, false, 80f))
        assertFalse(GpuGovernorStabilityTest.isWindowUsable(true, true, false, false, 80f))
    }
}
