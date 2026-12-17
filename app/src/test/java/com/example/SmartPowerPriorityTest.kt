/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */

package com.example

import com.example.governor.SmartPowerPriority
import com.example.governor.SmartPowerPriority.Controller
import com.example.governor.SmartPowerPriority.Input
import com.example.governor.SmartPowerPriority.Part
import com.example.governor.SmartPowerPriority.ProjectionPoint
import com.example.governor.SmartPowerPriority.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartPowerPriorityTest {

    /** Two-point projection: linear in cap between [lowMw] (0%) and [highMw] (100%). */
    private fun proj(lowMw: Float, highMw: Float) = listOf(
        ProjectionPoint(0f, 500_000L, lowMw, 90f),
        ProjectionPoint(100f, 2_000_000L, highMw, 90f)
    )

    private fun part(
        id: String,
        load: Float = 50f,
        bg: Float = 0f,
        isLittle: Boolean = false,
        isGpu: Boolean = false,
        baseline: Float = 100f,
        lowMw: Float = 500f,
        highMw: Float = 1500f
    ) = Part(
        id = id,
        displayName = id,
        isGpu = isGpu,
        isLittle = isLittle,
        loadPct = load,
        backgroundShare = bg,
        foregroundShare = (1f - bg).coerceIn(0f, 1f),
        currentFreqKhz = 1_000_000L,
        baselineCapPct = baseline,
        projection = proj(lowMw, highMw)
    )

    private fun input(
        parts: List<Part>,
        measured: Float = 4.6f,
        fast: Float = 4.6f,
        limit: Float = 5f,
        error: Float = 2f,
        trusted: Boolean = true,
        attribution: Boolean = true,
        rest: Float = 1f,
        scale: Float = 1f,
        now: Long = 1_000L
    ) = Input(
        nowMs = now,
        limitW = limit,
        measuredW = measured,
        fastW = fast,
        restW = rest,
        scale = scale,
        modelErrorPct = error,
        modelTrusted = trusted,
        attributionReliable = attribution,
        safetyFloorPct = 20f,
        parts = parts
    )

    /** Little cluster hogged by background work, a spare mid cluster, a busy foreground big cluster. */
    private fun threeTiers() = listOf(
        part("cpu_l", load = 80f, bg = 0.8f, isLittle = true, lowMw = 900f, highMw = 1000f),
        part("cpu_m", load = 30f, lowMw = 800f, highMw = 900f),
        part("cpu_b", load = 80f, lowMw = 900f, highMw = 3900f)
    )

    @Test
    fun cutsBackgroundFirstThenSpareThenForeground() {
        val out = Controller().step(input(threeTiers()))
        assertNull(out.fallbackReason)
        assertEquals(Tier.BACKGROUND, out.tiers["cpu_l"])
        assertEquals(Tier.SPARE, out.tiers["cpu_m"])
        assertEquals(Tier.FOREGROUND, out.tiers["cpu_b"])
        // 1 W rest + 5.8 W modeled at the baseline = 6.8 W > 5 W limit -> the 6% predictive share (300 mW) is cut.
        assertEquals(300f, out.cutMw.values.sum(), 1f)
        // Capacities: little 45 mW, spare 80 mW, foreground much more -> the little hog absorbs first, then the spare.
        assertEquals(45f, out.cutMw.getValue("cpu_l"), 0.5f)
        assertEquals(80f, out.cutMw.getValue("cpu_m"), 0.5f)
        assertTrue("foreground cut only after both cheaper tiers", out.cutMw.getValue("cpu_b") > 170f)
        assertTrue(out.usedPrediction)
    }

    @Test
    fun releaseIsTheExactReverseOrder() {
        val c = Controller()
        val base = threeTiers()
        c.step(input(base))
        // Draw falls well under the limit: no prediction, only the baseline cut is wanted. A 95% baseline on the
        // foreground part is worth 150 mW, so 150 mW must be released from the foreground part alone.
        val second = c.step(
            input(
                listOf(base[0], base[1], base[2].copy(baselineCapPct = 95f)),
                measured = 3.0f,
                fast = 3.0f,
                now = 2_000L
            )
        )
        assertEquals(150f, second.cutMw.values.sum(), 1f)
        assertEquals(45f, second.cutMw.getValue("cpu_l"), 0.5f)
        assertEquals(80f, second.cutMw.getValue("cpu_m"), 0.5f)
        assertEquals(25f, second.cutMw.getValue("cpu_b"), 0.5f)
        // Down to 25 mW: the rest of the foreground cut goes first, then the spare, and the background-heavy
        // little cluster is the last one to give anything back.
        val third = c.step(
            input(
                listOf(base[0], base[1], base[2].copy(baselineCapPct = 99.1667f)),
                measured = 3.0f,
                fast = 3.0f,
                now = 3_000L
            )
        )
        assertEquals(150f - 125f, third.cutMw.values.sum(), 1f)
        assertEquals(0f, third.cutMw.getValue("cpu_b"), 0.01f)
        assertEquals(0f, third.cutMw.getValue("cpu_m"), 0.5f)
        assertEquals(25f, third.cutMw.getValue("cpu_l"), 0.5f)
        // Last 25 mW: only the background-heavy little cluster is left to release.
        val fourth = c.step(
            input(base, measured = 3.0f, fast = 3.0f, now = 4_000L)
        )
        assertEquals(0f, fourth.cutMw.values.sum(), 0.5f)
    }

    @Test
    fun allForegroundLoadKeepsTheBaselineCaps() {
        val parts = listOf(
            part("cpu_l", load = 60f, isLittle = true, baseline = 80f),
            part("cpu_b", load = 70f, baseline = 60f)
        )
        val out = Controller().step(input(parts))
        assertEquals("all load foreground", out.fallbackReason)
        assertEquals(80f, out.capsPct.getValue("cpu_l"), 0.01f)
        assertEquals(60f, out.capsPct.getValue("cpu_b"), 0.01f)
        assertEquals(0f, out.predictiveExtraMw, 0.01f)
    }

    @Test
    fun aBaselineBelowTheLittleFloorIsNeverRaised() {
        val parts = listOf(part("cpu_l", load = 60f, isLittle = true, baseline = 40f))
        val out = Controller().step(input(parts, attribution = false))
        assertNotNull(out.fallbackReason)
        assertEquals(40f, out.capsPct.getValue("cpu_l"), 0.01f)
    }

    @Test
    fun gpuBoundGameCutsBackgroundAndSpareBeforeTheGpu() {
        val parts = listOf(
            part("cpu_l", load = 80f, bg = 0.8f, isLittle = true, lowMw = 500f, highMw = 1000f),
            part("cpu_m", load = 30f, lowMw = 400f, highMw = 800f),
            part("gpu", load = 80f, isGpu = true, lowMw = 1000f, highMw = 4000f)
        )
        val out = Controller().step(input(parts))
        assertNull(out.fallbackReason)
        assertEquals(Tier.BACKGROUND, out.tiers["cpu_l"])
        assertEquals(Tier.SPARE, out.tiers["cpu_m"])
        assertEquals(Tier.FOREGROUND, out.tiers["gpu"])
        assertEquals(300f, out.cutMw.values.sum(), 1f)
        assertEquals(0f, out.cutMw.getValue("gpu"), 0.01f)
        assertEquals(100f, out.capsPct.getValue("gpu"), 0.01f)
        assertTrue(out.cutMw.getValue("cpu_l") > out.cutMw.getValue("cpu_m"))
    }

    @Test
    fun emptyFlatAndInvalidModelsFallBackToTheBaseline() {
        fun check(p: Part, reasonPart: String) {
            // Not all-foreground, so the model checks (not the foreground fallback) decide.
            val out = Controller().step(input(listOf(p.copy(backgroundShare = 0.8f, foregroundShare = 0.2f))))
            assertNotNull(out.fallbackReason)
            assertTrue(out.fallbackReason!!.contains(reasonPart))
            assertEquals(p.baselineCapPct, out.capsPct.getValue(p.id), 0.01f)
        }
        check(part("cpu_a").copy(projection = emptyList()), "empty or invalid model")
        check(part("cpu_a").copy(projection = listOf(ProjectionPoint(0f, 0L, 900f), ProjectionPoint(100f, 0L, 900f))), "flat model")
        check(part("cpu_a").copy(projection = listOf(ProjectionPoint(0f, 0L, -5f), ProjectionPoint(100f, 0L, 900f))), "empty or invalid model")
        val none = Controller().step(input(emptyList()))
        assertEquals("no parts", none.fallbackReason)
    }

    @Test
    fun predictionsOnlyWhileTheModelErrorIsSmallAndTheDrawIsNear() {
        val parts = threeTiers()
        assertNotNull(Controller().step(input(parts, trusted = false)).fallbackReason)
        val highError = Controller().step(input(parts, error = 12f))
        assertNotNull(highError.fallbackReason)
        assertTrue(highError.fallbackReason!!.contains("model error"))
        // Measured draw comfortably under the limit vetoes the early cut even when the fast sample is high.
        val safe = Controller().step(input(parts, measured = 3.0f, fast = 4.9f))
        assertNull(safe.fallbackReason)
        assertEquals(0f, safe.predictiveExtraMw, 0.01f)
        assertEquals(0f, safe.cutMw.values.sum(), 0.01f)
        assertTrue(!safe.usedPrediction)
        // Near the limit and trusted: the early cut is used, bounded to 6% of the limit.
        val near = Controller().step(input(parts, measured = 4.8f, fast = 4.8f))
        assertTrue(near.usedPrediction)
        assertTrue(near.predictiveExtraMw > 0f)
        assertTrue(near.predictiveExtraMw <= 5f * 1000f * SmartPowerPriority.MAX_PREDICTIVE_SHARE + 1f)
        // A rising draw trend can only add, never remove, the measured decision (same controller keeps history).
        val trendC = Controller()
        trendC.step(input(parts, measured = 4.8f, fast = 4.8f, now = 1_000L))
        val rising = trendC.step(input(parts, measured = 4.8f, fast = 4.9f, now = 1_200L))
        assertTrue(rising.drawTrendWPerSec > 0f)
        assertNotNull(Controller().step(input(parts, attribution = false)).fallbackReason)
    }

    @Test
    fun littleCoresKeepAUsableFloor() {
        val little = part("cpu_l", load = 80f, bg = 0.8f, isLittle = true, lowMw = 398f, highMw = 400f)
        val out = Controller().step(input(listOf(little), limit = 0.9f, measured = 0.85f, fast = 0.85f, rest = 0.5f))
        assertNull(out.fallbackReason)
        assertEquals(SmartPowerPriority.LITTLE_CORE_FLOOR_PCT, out.capsPct.getValue("cpu_l"), 0.05f)
    }
}
