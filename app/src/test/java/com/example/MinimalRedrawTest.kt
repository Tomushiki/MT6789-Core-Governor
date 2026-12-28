package com.example

import com.example.service.MinimalBars
import org.junit.Assert.assertEquals
import org.junit.Test

class MinimalRedrawTest {
    private fun bar(v: Float) = MinimalBars.Bar(v, v, v, 0)

    @Test
    fun tinyChangesCompareEqual() {
        assertEquals(MinimalBars.quantize(listOf(bar(0.50f))), MinimalBars.quantize(listOf(bar(0.51f))))
    }

    @Test
    fun intervalHasAFloor() {
        assertEquals(500L, MinimalBars.redrawIntervalMs(100))
        assertEquals(1300L, MinimalBars.redrawIntervalMs(1300))
    }
}
