package com.example

import com.example.governor.PhoenixMemory
import com.example.governor.PhoenixMemory.Point
import com.example.governor.PhoenixMemory.Sample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoenixMemoryTest {
    private fun at(clock: Float, load: Float) = mapOf("cpu_0" to Point(clock, load))

    @Test
    fun missIsUsedAtOnce() {
        val m = PhoenixMemory()
        m.record(at(0.7f, 0.6f), 4f, 3f, 1L)
        assertEquals(4f / 3f, m.ratioAt(at(0.7f, 0.6f)), 0.05f)
        m.record(at(0.7f, 0.6f), 4.5f, 3f, 2L)
        assertTrue(m.ratioAt(at(0.7f, 0.6f)) > 1.4f)
    }

    @Test
    fun correctsNearbyPointsOnlyAndStaysSmall() {
        val m = PhoenixMemory()
        m.add(Sample(at(0.5f, 0.5f), 3f, 3f, 3f, 2f, 1, 1L, ""))
        assertTrue(m.ratioAt(at(0.5f, 0.5f)) > 1.3f)
        assertEquals(1f, m.ratioAt(at(1f, 1f)), 0.05f)
        for (i in 0..40) m.add(Sample(at(i / 40f, (i % 7) / 7f), 2f, 2f, 2f, 2f, 1, i + 2L, ""))
        assertTrue(m.snapshot().size <= 20)
    }
}
