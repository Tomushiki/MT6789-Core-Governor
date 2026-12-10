package com.example

import com.example.governor.averageOfLast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowMathTest {
    private fun ref(v: List<Float>, n: Int) = v.takeLast(n).average()

    @Test
    fun matchesTakeLastAverageExactly() {
        val v = listOf(2.91f, 3.07f, 2.88f, 3.4f, 2.95f, 3.11f, 2.7f)
        for (n in 1..v.size + 2) assertEquals(ref(v, n), averageOfLast(v, n), 0.0)
    }

    @Test
    fun fewerSamplesThanRequestedUsesAll() {
        val v = listOf(1.5f, 2.5f)
        assertEquals(2.0, averageOfLast(v, 3), 0.0)
        assertEquals(1.5, averageOfLast(listOf(1.5f), 2), 0.0)
    }

    @Test
    fun emptyOrNonPositiveCountIsNaN() {
        assertTrue(averageOfLast(emptyList(), 3).isNaN())
        assertTrue(averageOfLast(listOf(1f), 0).isNaN())
    }

    @Test
    fun worksOnKotlinArrayDeque() {
        val d = ArrayDeque<Float>()
        for (x in listOf(1f, 2f, 3f, 4f)) d.addLast(x)
        d.removeFirst()
        assertEquals(ref(d.toList(), 3), averageOfLast(d, 3), 0.0)
        assertEquals(d.average(), averageOfLast(d, d.size), 0.0)
    }
}
