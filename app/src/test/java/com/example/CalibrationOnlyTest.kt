package com.example

import com.example.benchmark.CalibrationRules
import org.junit.Assert.assertEquals
import org.junit.Test

class CalibrationOnlyTest {
    @Test
    fun extendedRunIsHalfAgainAsLong() {
        assertEquals(6_000L, CalibrationRules.windowMs(6_000L, false))
        assertEquals(9_000L, CalibrationRules.windowMs(6_000L, true))
    }

    @Test
    fun steadyNeedsEnoughAgreeingReadings() {
        assertEquals(false, CalibrationRules.steady(listOf(1000f, 1000f)))
        assertEquals(true, CalibrationRules.steady(listOf(400f, 1000f, 1005f, 1000f, 995f, 1000f)))
        assertEquals(false, CalibrationRules.steady(listOf(800f, 900f, 1000f, 1100f, 1200f)))
    }

    @Test
    fun measureCapStaysInRange() {
        assertEquals(3_000L, CalibrationRules.measureCapMs(0L, 10))
        assertEquals(7_000L, CalibrationRules.measureCapMs(570_000L, 10))
        assertEquals(5_000L, CalibrationRules.measureCapMs(90_000L, 10))
    }
}
