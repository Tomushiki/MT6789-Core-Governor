package com.example

import com.example.governor.PowerCapController
import com.example.governor.ThermalArbiter
import com.example.model.HeatZone
import com.example.model.PowerThrottleConfig
import com.example.model.TempThrottleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalArbiterTest {
    // Component band: 70 C .. 90 C cutoff. Fast reaction so one step is easy to read.
    private val cfg = TempThrottleConfig(
        cpuMaxReductionPct = 60f,
        gpuMaxReductionPct = 60f,
        reactionSpeed = 1f,
        componentStartC = 70f,
        cpuCutoffC = 90f,
        gpuCutoffC = 90f
    )

    private fun run(cpu: Float, gpu: Float, sys: Float = 30f, c: TempThrottleConfig = cfg, prev: ThermalArbiter.State = ThermalArbiter.State()) =
        ThermalArbiter.step(prev, cpu, gpu, sys, c, 20f, false)

    @Test fun hotCpuCutsCpuHarderThanGpu() {
        val r = run(cpu = 82f, gpu = 55f)
        assertEquals(HeatZone.CPU, r.zone)
        assertTrue(r.cpuCapPct < r.gpuCapPct)
        // neighbour still gets a share of the cut (40%), not nothing and not all of it
        assertTrue(r.gpuCapPct < 100f)
        assertEquals(100f - (100f - r.cpuCapPct) * ThermalArbiter.NEIGHBOR_SPILL, r.gpuCapPct, 0.01f)
    }

    @Test fun hotGpuCutsGpuHarderThanCpu() {
        val r = run(cpu = 55f, gpu = 82f)
        assertEquals(HeatZone.GPU, r.zone)
        assertTrue(r.gpuCapPct < r.cpuCapPct)
    }

    @Test fun bothHotOrSystemHotIsSystem() {
        assertEquals(HeatZone.SYSTEM, run(cpu = 82f, gpu = 81f).zone)
        // system sensor leading, components mildly warm
        assertEquals(HeatZone.SYSTEM, run(cpu = 72f, gpu = 71f, sys = 56f).zone)
    }

    @Test fun coolPhoneHasNoZoneAndNoCut() {
        val r = run(cpu = 50f, gpu = 50f, sys = 35f)
        assertEquals(HeatZone.NONE, r.zone)
        assertEquals(100f, r.cpuCapPct, 0.001f)
        assertEquals(100f, r.gpuCapPct, 0.001f)
    }

    @Test fun zoneAwareOffIgnoresComponentTemps() {
        val r = run(cpu = 85f, gpu = 85f, c = cfg.copy(zoneAware = false))
        assertEquals(100f, r.cpuCapPct, 0.001f)
        assertEquals(HeatZone.NONE, r.zone)
    }

    @Test fun missingSensorDoesNotCut() {
        val r = run(cpu = -1f, gpu = -1f)
        assertEquals(100f, r.cpuCapPct, 0.001f)
        assertFalse(r.cpuCutoffActive)
    }

    @Test fun cutoffForcesFloorImmediatelyAndHoldsUntilCooledFiveDegrees() {
        var r = run(cpu = 91f, gpu = 50f)
        assertTrue(r.cpuCutoffActive)
        assertFalse(r.gpuCutoffActive)
        assertEquals(20f, r.cpuCapPct, 0.001f)
        // still inside the release band: holds
        r = run(cpu = 87f, gpu = 50f, prev = r.state)
        assertTrue(r.cpuCutoffActive)
        assertEquals(20f, r.cpuCapPct, 0.001f)
        // cooled 5 C below: released
        r = run(cpu = 84.9f, gpu = 50f, prev = r.state)
        assertFalse(r.cpuCutoffActive)
        assertTrue(r.cpuCapPct > 20f)
    }

    @Test fun cutoffIsAdjustableAndClamped() {
        assertTrue(run(cpu = 94f, gpu = 40f, c = cfg.copy(cpuCutoffC = 95f)).cpuCutoffActive.not())
        assertTrue(run(cpu = 95.5f, gpu = 40f, c = cfg.copy(cpuCutoffC = 99f)).cpuCutoffActive) // clamped to 95
        assertTrue(run(cpu = 76f, gpu = 40f, c = cfg.copy(cpuCutoffC = 75f)).cpuCutoffActive)
        assertTrue(run(cpu = 71f, gpu = 40f, c = cfg.copy(cpuCutoffC = 50f)).cpuCutoffActive) // clamped to 70
    }

    @Test fun cutoffStaysActiveWhenThermalThrottleIsOff() {
        val r = run(cpu = 92f, gpu = 40f, c = cfg.copy(enabled = false))
        assertTrue(r.cpuCutoffActive)
        assertEquals(20f, r.cpuCapPct, 0.001f)
        // and nothing else is cut
        assertEquals(100f, r.gpuCapPct, 0.001f)
    }

    @Test fun cpuCutoffAlsoPullsGpuDownThroughNeighbourShare() {
        val r = run(cpu = 91f, gpu = 50f)
        assertTrue(r.gpuCapPct < 100f)
        assertTrue(r.gpuCapPct > r.cpuCapPct)
    }

    // ---- agreement step ----

    @Test fun mergeWithZeroBlendIsTheOldLowestWins() {
        assertEquals(80f, ThermalArbiter.merge(80f, 90f, 20f, 0f), 0.001f)
        assertEquals(70f, ThermalArbiter.merge(95f, 70f, 20f, 0f), 0.001f)
    }

    @Test fun mergeAddsAShareOfTheWeakerCut() {
        // both want a 20 percent cut: old code gave 80, now both are heard
        val m = ThermalArbiter.merge(80f, 80f, 20f, 0.4f)
        assertTrue(m < 80f)
        assertEquals(74f, m, 0.01f) // 20 + 0.4*20*(1-20/80)
    }

    @Test fun mergeIsSymmetricAndOnlyOneSideActiveEqualsThatSide() {
        assertEquals(ThermalArbiter.merge(70f, 85f, 20f, 0.4f), ThermalArbiter.merge(85f, 70f, 20f, 0.4f), 0.001f)
        assertEquals(85f, ThermalArbiter.merge(100f, 85f, 20f, 0.4f), 0.001f)
        assertEquals(100f, ThermalArbiter.merge(100f, 100f, 20f, 1f), 0.001f)
    }

    @Test fun mergeNeverGoesBelowTheFloor() {
        assertEquals(20f, ThermalArbiter.merge(20f, 20f, 20f, 1f), 0.001f)
        assertTrue(ThermalArbiter.merge(25f, 25f, 20f, 1f) >= 20f)
    }

    @Test fun thermalHoldingWhenThermalIsTheTighterSide() {
        assertTrue(ThermalArbiter.thermalIsHolding(thermalCapPct = 70f, powerCapPct = 90f))
        assertFalse(ThermalArbiter.thermalIsHolding(thermalCapPct = 90f, powerCapPct = 70f))
        assertFalse(ThermalArbiter.thermalIsHolding(thermalCapPct = 100f, powerCapPct = 100f))
    }

    // ---- power controller listening to thermal ----

    private val pcfg = PowerThrottleConfig(limitWatts = 6f, sustainMs = 2000L, stepPct = 3f, releaseStepPct = 1f)

    @Test fun powerCapReleasesSlowerWhileThermalHolds() {
        val start = PowerCapController.State(capPct = 60f, overSinceMs = -1L, lastStepMs = 0L, lastOverMs = 0L)
        val free = PowerCapController.step(start, 10_000L, 3f, 3f, pcfg, 20f, false)
        val held = PowerCapController.step(start, 10_000L, 3f, 3f, pcfg, 20f, false, thermalHolding = true)
        assertTrue(free.capPct > 60f)
        assertTrue(held.capPct > 60f)
        assertTrue(held.capPct - 60f < (free.capPct - 60f) / 2f)
    }

    @Test fun powerCapStepsDownHarderWhenThePhoneIsWarm() {
        val start = PowerCapController.State(capPct = 90f, overSinceMs = 0L, lastStepMs = 0L, lastOverMs = 0L)
        val cold = PowerCapController.step(start, 10_000L, 7f, 7f, pcfg, 20f, false, heatPressure = 0f)
        val warm = PowerCapController.step(start, 10_000L, 7f, 7f, pcfg, 20f, false, heatPressure = 1f)
        assertTrue(warm.capPct < cold.capPct)
    }
}
