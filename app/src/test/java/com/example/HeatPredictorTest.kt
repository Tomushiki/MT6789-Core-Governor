package com.example

import com.example.governor.HeatPredictor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeatPredictorTest {
    @Test fun steadyTemperatureNeverCuts() {
        val p = HeatPredictor()
        for (i in 0..60) assertEquals(100f, p.step(i * 1000L, 40f, 42f, 56f, 60f, 12f), 0.01f)
    }

    @Test fun climbingTemperatureCutsEarly() {
        val p = HeatPredictor()
        var cap = 100f
        for (i in 0..30) cap = p.step(i * 1000L, 35f + i * 0.2f, 42f, 56f, 60f, 12f)
        assertTrue(cap < 99f && cap >= 88f)
    }
}
