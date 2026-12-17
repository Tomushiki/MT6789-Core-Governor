package com.example

import com.example.governor.BackgroundIsolator
import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundAttributionTest {
    private fun share(
        bg: Map<Int, Float>,
        cpus: List<Int>,
        load: Map<Int, Float>,
        fallback: Float = 0f
    ) = BackgroundIsolator.clusterBackgroundShare(bg, cpus, load, fallback)

    @Test
    fun backgroundShareIsBackgroundOverMeasuredLoad() {
        assertEquals(0.5f, share(mapOf(0 to 50f, 1 to 50f), listOf(0, 1), mapOf(0 to 100f, 1 to 100f)), 0.001f)
    }

    @Test
    fun noBackgroundWorkIsZero() {
        assertEquals(0f, share(emptyMap(), listOf(0, 1), mapOf(0 to 80f, 1 to 80f)), 0.001f)
    }

    @Test
    fun missingCoreLoadUsesTheClusterFallback() {
        assertEquals(0.5f, share(mapOf(0 to 40f), listOf(0), emptyMap(), fallback = 80f), 0.001f)
    }

    @Test
    fun backgroundAboveLoadIsClampedToOne() {
        assertEquals(1f, share(mapOf(0 to 90f), listOf(0), mapOf(0 to 10f)), 0.001f)
    }

    @Test
    fun emptyClusterIsZero() {
        assertEquals(0f, share(mapOf(0 to 50f), emptyList(), mapOf(0 to 50f)), 0.001f)
    }
}
