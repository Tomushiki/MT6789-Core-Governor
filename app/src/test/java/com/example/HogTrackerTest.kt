package com.example

import com.example.governor.HogTracker
import org.junit.Assert.assertEquals
import org.junit.Test

class HogTrackerTest {
    @Test
    fun pinsAfterTwoHeavySamplesAndDropsWhenGone() {
        val t = HogTracker()
        assertEquals(emptySet<Int>(), t.step(mapOf(5 to 80f), 50f))
        assertEquals(setOf(5), t.step(mapOf(5 to 80f), 50f))
        assertEquals(setOf(5), t.step(mapOf(5 to 10f), 50f))
        assertEquals(emptySet<Int>(), t.step(emptyMap(), 50f))
    }
}
