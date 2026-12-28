package com.example

import com.example.governor.SmoothSlice
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmoothDriftTest {
    @Test
    fun fixesOnlyWhenAllowed() {
        assertTrue(SmoothSlice.shouldFixDrift(true, false, true, 1_000L, 0L))
        assertFalse(SmoothSlice.shouldFixDrift(true, true, true, 1_000L, 0L))
        assertFalse(SmoothSlice.shouldFixDrift(true, false, true, 100L, 0L))
    }
}
