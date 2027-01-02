package com.example

import com.example.governor.BurstEligibility
import org.junit.Assert.*
import org.junit.Test

class BurstEligibilityTest {
    @Test fun busyAtLoweredCeilingIsPinned() {
        assertTrue(BurstEligibility.pinned(1_500_000L, 2_000_000L, 95f))
        assertFalse(BurstEligibility.pinned(1_500_000L, 2_000_000L, 20f))
        assertFalse(BurstEligibility.pinned(2_000_000L, 2_000_000L, 95f))
    }

    @Test fun burstIsFittedToTheGoal() {
        val steps = mapOf("a" to listOf(1L, 2L, 3L), "b" to listOf(1L, 2L, 3L))
        val out = BurstEligibility.fit(mapOf("a" to 3L, "b" to 3L), steps, mapOf("b" to 1L), 4f) { it.values.sum().toFloat() }
        assertEquals(3L, out["a"])
        assertEquals(1L, out["b"])
    }

    @Test fun ceilingDropIsNotASpike() {
        val drop = BurstEligibility.drop(2_000_000L, 1_000_000L)
        assertEquals(0f, BurstEligibility.spike(40f, 80f, drop), 0.01f)
        assertEquals(60f, BurstEligibility.spike(20f, 100f, drop), 0.01f)
    }
}
