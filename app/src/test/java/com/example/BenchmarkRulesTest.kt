package com.example

import com.example.benchmark.AbortReason
import com.example.benchmark.BenchEnv
import com.example.benchmark.BenchLimits
import com.example.benchmark.BenchMode
import com.example.benchmark.BenchmarkRules
import com.example.benchmark.Blocker
import com.example.benchmark.CpuWorkload
import com.example.benchmark.Stat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchmarkRulesTest {
    private val ok = BenchEnv(cpuC = 40f, gpuC = 40f, batteryC = 30f, batteryPct = 80)
    private val limits = BenchLimits(90f, 85f, ignoreThermal = false)

    private fun abort(env: BenchEnv, l: BenchLimits = limits, missed: Int = 0) = BenchmarkRules.abortReason(env, l, missed)

    @Test
    fun abortsAtTheUsersOwnCutoffs() {
        assertNull(abort(ok.copy(cpuC = 89.9f)))
        assertEquals(AbortReason.CPU_TEMP, abort(ok.copy(cpuC = 90f)))
        assertEquals(AbortReason.GPU_TEMP, abort(ok.copy(gpuC = 85f)))
        assertNull(abort(ok.copy(cpuC = 75f), limits.copy(cpuMaxC = 80f)))
        assertEquals(AbortReason.CPU_TEMP, abort(ok.copy(cpuC = 75f), limits.copy(cpuMaxC = 74f)))
    }

    @Test
    fun ignoreThermalCoversBatteryButNotPhoneState() {
        val off = limits.copy(ignoreThermal = true)
        assertNull(abort(ok.copy(cpuC = 110f, gpuC = 110f), off))
        assertNull(abort(ok.copy(batteryC = 50f), off))
        assertEquals(AbortReason.BATTERY_TEMP, abort(ok.copy(batteryC = 45f)))
        assertNull(abort(ok.copy(batteryC = Float.NaN), off))
        assertEquals(AbortReason.CHARGING, abort(ok.copy(plugged = true), off))
        assertEquals(AbortReason.SCREEN_OFF, abort(ok.copy(interactive = false), off))
        assertEquals(AbortReason.CALL, abort(ok.copy(inCall = true), off))
    }

    @Test
    fun lostTemperatureSensorStopsTheRun() {
        val blind = ok.copy(cpuC = Float.NaN)
        assertNull(abort(blind, missed = BenchmarkRules.MAX_MISSED - 1))
        assertEquals(AbortReason.SENSOR_LOST, abort(blind, missed = BenchmarkRules.MAX_MISSED))
    }

    @Test
    fun startConditions() {
        assertTrue(BenchmarkRules.blockers(ok, limits, BenchMode.UNTHROTTLED, false, true).isEmpty())
        val bad = ok.copy(batteryPct = 29, plugged = true, cpuC = 70f, batteryC = 39f)
        assertEquals(
            listOf(Blocker.LOW_BATTERY, Blocker.PLUGGED, Blocker.BATTERY_WARM, Blocker.NOT_COOL, Blocker.GOVERNOR_OFF),
            BenchmarkRules.blockers(bad, limits, BenchMode.MY_SETTINGS, false, true)
        )
    }

    @Test
    fun coreMasksAndLists() {
        assertEquals("3f", BenchmarkRules.affinityMask(listOf(0, 1, 2, 3, 4, 5)))
        assertEquals("c0", BenchmarkRules.affinityMask(listOf(6, 7)))
        assertEquals(setOf(0, 1, 2, 3, 6), BenchmarkRules.parseCpuList("0-3,6\n"))
    }

    @Test
    fun workloadIsDeterministicAndDependsOnItsSeed() {
        val a = CpuWorkload.chunk(1L, CpuWorkload.newBuffer())
        assertEquals(a, CpuWorkload.chunk(1L, CpuWorkload.newBuffer()))
        assertNotEquals(a, CpuWorkload.chunk(3L, CpuWorkload.newBuffer()))
    }

    @Test
    fun statSkipsMissingReadings() {
        val s = Stat()
        assertTrue(s.mean().isNaN())
        s.add(Float.NaN)
        s.add(2f)
        s.add(4f)
        assertEquals(3f, s.mean(), 0f)
        assertEquals(4f, s.max, 0f)
    }
}
