package com.example

import com.example.benchmark.CalibrationRules
import com.example.governor.*
import org.junit.Assert.*
import org.junit.Test

class PhoenixPowerTest {
    private val curve = CalibratedCurve(listOf(CalPoint(500, 500f), CalPoint(2000, 3000f)))
    private val base = CalibratedBase(500f, mapOf("cpu_0" to curve, "gpu" to curve))
    private val freqs = listOf(500_000L, 1_000_000L, 1_500_000L, 2_000_000L)

    @Test fun goesUnderBaseWhenTheMeasuredDrawStaysOverTheLimit() {
        val planner = PhoenixPlanner()
        var plan: PhoenixPlanner.Plan? = null
        for (i in 0..20) {
            val parts = listOf("cpu_0", "gpu").map {
                PhoenixPlanner.Part(it, freqs, 100f, plan?.ceilingKhz?.get(it) ?: 2_000_000L, 1f, 1_500_000L)
            }
            plan = planner.step(i * 1000L, base, parts, 4f, 6f)
        }
        assertTrue(plan!!.ceilingKhz.values.any { it < 1_500_000L })
    }

    @Test fun measuredMixSetsTheFactor() {
        val mixed = base.copy(states = listOf(LoadState(1f, 1f, 1f, 1f, 1.4f), LoadState(1f, 1f, 1f, 0f, 1f)))
        assertEquals(1.4f, mixed.factorFor(1f, 1f, 1f, 1f), 0.01f)
        assertEquals(1f, mixed.factorFor(1f, 1f, 1f, 0f), 0.01f)
    }

    @Test fun idlePartStaysLowInASingleSidedScenario() {
        val s = PhoenixBoost.solve(base, mapOf("cpu_0" to freqs, "gpu" to freqs), 4f, 0f, 1f, 0f)!!
        assertEquals(500_000L, s.baseKhz["gpu"])
    }

    @Test fun extendedCoversEachSideAloneAndTogether() {
        val mixes = CalibrationRules.mixes(true)
        assertEquals(26, mixes.size)
        assertTrue(mixes.any { it.gpuLoad == 0 } && mixes.any { it.cpuLoad == 100 && it.gpuLoad == 100 })
    }
}
