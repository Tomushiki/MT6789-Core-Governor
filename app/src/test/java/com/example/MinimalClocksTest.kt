package com.example

import com.example.service.MinimalBars
import org.junit.Assert.assertEquals
import org.junit.Test

class MinimalClocksTest {
    @Test
    fun formatsClocks() {
        assertEquals("--", MinimalBars.clockText(0L))
        assertEquals("950M", MinimalBars.clockText(950_000L))
        assertEquals("1.0G", MinimalBars.clockText(999_600L))
        assertEquals("2.2G", MinimalBars.clockText(2_200_000L))
    }
}
