package com.example

import com.example.governor.ladderInRange
import org.junit.Assert.assertEquals
import org.junit.Test

class FrequencyLadderTest {
    private val ladder = listOf(500_000L, 700_000L, 700_000L, 900_000L, 1_200_000L, 2_000_000L)

    private fun ref(min: Long, max: Long) = ladder.filter { it in min..max }

    @Test
    fun matchesFilterForEveryBoundCombination() {
        val bounds = listOf(0L, 400_000L, 500_000L, 600_000L, 700_000L, 900_000L, 1_200_000L, 1_500_000L, 2_000_000L, 3_000_000L)
        for (mn in bounds) for (mx in bounds) assertEquals("min=$mn max=$mx", ref(mn, mx), ladderInRange(ladder, mn, mx))
    }

    @Test
    fun keepsDuplicatesLikeTheOriginalCpuFilter() {
        assertEquals(listOf(700_000L, 700_000L), ladderInRange(ladder, 700_000L, 700_000L))
    }

    @Test
    fun emptyInputsAndInvertedRange() {
        assertEquals(emptyList<Long>(), ladderInRange(emptyList(), 0L, 10L))
        assertEquals(emptyList<Long>(), ladderInRange(ladder, 900_000L, 500_000L))
    }
}
