package com.example

import com.example.benchmark.CalibrationRules
import com.example.governor.SmoothSlice
import org.junit.Assert.assertEquals
import org.junit.Test

class CalibrationOnlyTest {
    @Test
    fun sliceFollowsWriteTime() {
        assertEquals(50, SmoothSlice.fromWriteMs(5f))
        assertEquals(30, SmoothSlice.fromWriteMs(1f))
        assertEquals(400, SmoothSlice.fromWriteMs(200f))
        assertEquals(SmoothSlice.DEFAULT_MS, SmoothSlice.fromWriteMs(0f))
    }

    @Test
    fun extendedRunIsHalfAgainAsLong() {
        assertEquals(6_000L, CalibrationRules.windowMs(6_000L, false))
        assertEquals(9_000L, CalibrationRules.windowMs(6_000L, true))
    }
}
