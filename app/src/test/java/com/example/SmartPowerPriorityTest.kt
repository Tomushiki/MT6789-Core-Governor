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
import org.junit.Assert.assertFalse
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
        now: Long = 1_000L,
        minConfidence: Float = 0f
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
        minConfidencePct = minConfidence,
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
        val highError = Controller().step(input(parts, error = 13f))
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

    // ---- v7.2: change 1 (scan gating) ---------------------------------------------------------------

    @Test
    fun smartScanIsOnlyRequestedWhenItCanMatter() {
        assertFalse(SmartPowerPriority.smartScanNeeded(false, 3.99f, 3.99f, 5f))
        assertTrue(SmartPowerPriority.smartScanNeeded(false, 4.0f, 1f, 5f))
        assertTrue(SmartPowerPriority.smartScanNeeded(false, 1f, 4.0f, 5f))
        assertTrue(SmartPowerPriority.smartScanNeeded(true, 0f, 0f, 5f))
        assertFalse(SmartPowerPriority.smartScanNeeded(false, 0f, 0f, 0f))
        assertFalse(SmartPowerPriority.smartScanNeeded(false, 100f, 100f, 0f))
    }

    // ---- v7.2: change 4 (paused scan is reliable with zero background share) ----------------------

    @Test
    fun pausedScanIsReliableWhileStaleActiveScanIsNot() {
        assertTrue(SmartPowerPriority.attributionReliable(false, -1f, true))
        assertFalse(SmartPowerPriority.attributionReliable(false, 20f, false))
        assertFalse(SmartPowerPriority.attributionReliable(false, -1f, false))
        assertTrue(SmartPowerPriority.attributionReliable(true, 20f, false))
        // A paused scan means backgroundShare = 0 everywhere; with no active load smart mode still runs instead of
        // reporting "background attribution unavailable".
        val paused = part("cpu_b", load = 0f, bg = 0f, lowMw = 500f, highMw = 1500f)
        val reliable = SmartPowerPriority.attributionReliable(false, -1f, true)
        val out = Controller().step(input(listOf(paused), attribution = reliable))
        assertNull(out.fallbackReason)
        assertEquals(1, out.tiers.size)
    }

    // ---- v7.2: change 2 (fallback hysteresis and hard-invalid immediacy) --------------------------

    @Test
    fun softFallbackHoldsLastCutsThenDecaysOverOneSecond() {
        val parts = threeTiers()
        val c = Controller()
        val active = c.step(input(parts, now = 1_000L))
        assertNull(active.fallbackReason)
        val heldTotal = active.cutMw.values.sum()
        assertTrue(heldTotal > 1f)
        // Baseline cap drops during the fallback: held caps must never rise above it.
        val lowerBaseline = listOf(parts[0], parts[1], parts[2].copy(baselineCapPct = 80f))
        val first = c.step(input(lowerBaseline, error = 16f, now = 2_000L))
        assertTrue(first.fallbackReason!!.contains("model error"))
        assertEquals("first fallback tick keeps the last cuts", heldTotal, first.cutMw.values.sum(), 0.5f)
        assertTrue(first.capsPct.getValue("cpu_b") <= 80.001f)
        val second = c.step(input(lowerBaseline, error = 16f, now = 2_350L))
        assertEquals("second fallback tick still holds", heldTotal, second.cutMw.values.sum(), 0.5f)
        val third = c.step(input(lowerBaseline, error = 16f, now = 2_700L))
        assertEquals("third tick starts the decay", heldTotal, third.cutMw.values.sum(), 0.5f)
        val mid = c.step(input(lowerBaseline, error = 16f, now = 3_200L))
        val midTotal = mid.cutMw.values.sum()
        assertTrue("cuts decay after the hold", midTotal > 1f && midTotal < heldTotal)
        assertEquals("half of the one-second window elapsed", heldTotal * 0.5f, mid.cutMw.values.sum(), 1f)
        val end = c.step(input(lowerBaseline, error = 16f, now = 3_700L))
        assertEquals("decayed to zero after about 1 s", 0f, end.cutMw.values.sum(), 0.01f)
        assertEquals(80f, end.capsPct.getValue("cpu_b"), 0.01f)
    }

    @Test
    fun heldCutsAreClampedToCurrentCapacity() {
        val p = part("cpu_a", load = 50f, bg = 0.8f, lowMw = 500f, highMw = 1500f)
        val c = Controller()
        val active = c.step(input(listOf(p), rest = 4f, now = 1_000L))
        assertNull(active.fallbackReason)
        assertTrue(active.cutMw.getValue("cpu_a") > 200f)
        // Same model but much smaller usable range: capacity at the 20% floor shrinks to 240 mW.
        val narrow = listOf(p.copy(projection = proj(500f, 800f)))
        val held = c.step(input(narrow, rest = 4f, error = 16f, now = 2_000L))
        assertTrue(held.cutMw.getValue("cpu_a") <= 240.5f)
        assertEquals(held.cutMw.getValue("cpu_a"), held.capsPct.getValue("cpu_a").let { cap ->
            // 800 mW at 100%, 560 mW at 20% floor: cap for 240 mW cut is the floor.
            if (cap <= 20.5f) held.cutMw.getValue("cpu_a") else -1f
        }, 0.5f)
    }

    @Test
    fun hardInvalidInputsStillFallBackImmediately() {
        val parts = threeTiers()
        val c = Controller()
        assertNull(c.step(input(parts)).fallbackReason)
        val noParts = c.step(input(emptyList(), now = 2_000L))
        assertEquals("no parts", noParts.fallbackReason)
        assertTrue(noParts.cutMw.isEmpty())
        assertNull(c.step(input(parts, now = 3_000L)).fallbackReason)
        val badProjection = listOf(parts[0].copy(projection = emptyList()), parts[1], parts[2])
        val invalid = c.step(input(badProjection, now = 4_000L))
        assertTrue(invalid.fallbackReason!!.contains("empty or invalid model"))
        assertEquals(0f, invalid.cutMw.values.sum(), 0.01f)
        assertNull(c.step(input(parts, now = 5_000L)).fallbackReason)
        val badScale = c.step(input(parts, scale = 0f, now = 6_000L))
        assertEquals("model scale unavailable", badScale.fallbackReason)
        assertEquals(0f, badScale.cutMw.values.sum(), 0.01f)
    }

    @Test
    fun modelErrorGateEntersAtEightAndLeavesOnlyAboveTen() {
        // v7.3: thresholds are 12% on entry and 15% on leave; the old test name is kept.
        val parts = threeTiers()
        // Fresh controller: 13% is above the 12% entry and the absolute watt error (0.60 W) is above 6% of 5 W.
        assertTrue(Controller().step(input(parts, error = 13f)).fallbackReason!!.contains("model error"))
        assertNull(Controller().step(input(parts, error = 12f)).fallbackReason)
        val c = Controller()
        assertNull(c.step(input(parts, error = 2f, now = 1_000L)).fallbackReason)
        assertNull("once in, 14% is still trusted", c.step(input(parts, error = 14f, now = 1_500L)).fallbackReason)
        assertNull("15% is still inside the leave band", c.step(input(parts, error = 15f, now = 2_000L)).fallbackReason)
        val left = c.step(input(parts, error = 16f, now = 2_500L))
        assertTrue(left.fallbackReason!!.contains("model error"))
        // Gate re-opens at <=12% then.
        assertNull(c.step(input(parts, error = 12f, now = 4_000L)).fallbackReason)
    }

    @Test
    fun absoluteWattErrorWithinFourPercentOfLimitTrustsTheModel() {
        // v7.3: the absolute watt rule is 6% of the limit; the old test name is kept.
        val parts = threeTiers()
        // 30% of 1.0 W = 0.30 W <= 6% of 5 W = 0.30 W, even though the percentage error is above 12%.
        val trusted = Controller().step(input(parts, measured = 1.0f, fast = 1.0f, error = 30f))
        assertNull(trusted.fallbackReason)
        // 31% of 1.0 W = 0.31 W > 0.30 W and above 12% -> untrusted.
        val untrusted = Controller().step(input(parts, measured = 1.0f, fast = 1.0f, error = 31f))
        assertTrue(untrusted.fallbackReason!!.contains("model error"))
    }

    // ---- v7.3: change 1 (looser model-error gate, stricter predictive band) ----------------------

    @Test
    fun entersAtTwelvePercentModelError() {
        val out = Controller().step(input(threeTiers(), error = 12f))
        assertNull(out.fallbackReason)
    }

    @Test
    fun doesNotEnterAtThirteenPercentWhenTheWattRuleFails() {
        // 13% of 4.6 W = 0.60 W > 6% of 5 W = 0.30 W, and 13% > 12%.
        val out = Controller().step(input(threeTiers(), measured = 4.6f, fast = 4.6f, error = 13f))
        assertTrue(out.fallbackReason!!.contains("model error"))
    }

    @Test
    fun entersAtThirteenPercentWhenTheWattRulePasses() {
        // 13% of 2.0 W = 0.26 W <= 6% of 5 W = 0.30 W, so the absolute watt rule opens the gate.
        val out = Controller().step(input(threeTiers(), measured = 2.0f, fast = 2.0f, error = 13f))
        assertNull(out.fallbackReason)
    }

    @Test
    fun staysActiveAtFourteenPercentAndLeavesAtSixteenPercent() {
        val parts = threeTiers()
        val c = Controller()
        assertNull(c.step(input(parts, error = 2f, now = 1_000L)).fallbackReason)
        assertNull("14% is still inside the 15% leave band", c.step(input(parts, error = 14f, now = 1_500L)).fallbackReason)
        val left = c.step(input(parts, error = 16f, now = 2_000L))
        assertTrue(left.fallbackReason!!.contains("model error"))
        // Above 15% still stays active while the absolute watt error is within 6% of the limit.
        val c2 = Controller()
        assertNull(c2.step(input(parts, error = 2f, now = 1_000L)).fallbackReason)
        assertNull(
            "16% of 1.0 W = 0.16 W <= 6% of 5 W = 0.30 W, so the watt rule keeps it active",
            c2.step(input(parts, measured = 1.0f, fast = 1.0f, error = 16f, now = 1_500L)).fallbackReason
        )
    }

    @Test
    fun predictiveExtraIsNotAddedAtTenPercentModelError() {
        // The early cut keeps its own 8% band, stricter than the 12% entry gate.
        val atEight = Controller().step(
            input(threeTiers(), measured = 4.8f, fast = 4.8f, error = 8f)
        )
        assertNull(atEight.fallbackReason)
        assertTrue(atEight.usedPrediction)
        assertTrue(atEight.predictiveExtraMw > 0f)
        val out = Controller().step(
            input(threeTiers(), measured = 4.8f, fast = 4.8f, error = 10f)
        )
        assertNull("10% is inside the looser 12% entry band", out.fallbackReason)
        assertEquals(0f, out.predictiveExtraMw, 0.01f)
        assertEquals(0f, out.cutMw.values.sum(), 0.01f)
        assertFalse(out.usedPrediction)
    }

    // ---- v7.2: change 5 (projection confidence) ---------------------------------------------------

    @Test
    fun lowConfidenceBetweenFloorAndFullFallsBack() {
        val lowPoint = listOf(
            ProjectionPoint(0f, 500_000L, 500f, 100f),
            ProjectionPoint(60f, 1_000_000L, 800f, 30f),
            ProjectionPoint(100f, 2_000_000L, 1500f, 95f)
        )
        val p = part("cpu_a", load = 50f, bg = 0.8f).copy(projection = lowPoint)
        val out = Controller().step(input(listOf(p), minConfidence = 40f))
        assertEquals("low model confidence for cpu_a", out.fallbackReason)
        assertEquals(p.baselineCapPct, out.capsPct.getValue("cpu_a"), 0.01f)
    }

    @Test
    fun confidenceIgnoredBelowThePartsFloor() {
        // Little core floor is 55%: the 5% low-confidence points below it must not veto the projection.
        val points = listOf(
            ProjectionPoint(0f, 500_000L, 500f, 5f),
            ProjectionPoint(50f, 900_000L, 780f, 5f),
            ProjectionPoint(60f, 1_000_000L, 820f, 90f),
            ProjectionPoint(100f, 2_000_000L, 1500f, 90f)
        )
        val p = part("cpu_l", load = 50f, bg = 0.8f, isLittle = true).copy(projection = points)
        val out = Controller().step(input(listOf(p), minConfidence = 40f))
        assertNull(out.fallbackReason)
        // Threshold equality is accepted.
        val eq = listOf(
            ProjectionPoint(0f, 500_000L, 500f, 40f),
            ProjectionPoint(100f, 2_000_000L, 1500f, 40f)
        )
        val p2 = part("cpu_l", load = 50f, bg = 0.8f, isLittle = true).copy(projection = eq)
        assertNull(Controller().step(input(listOf(p2), minConfidence = 40f)).fallbackReason)
    }

    // ---- v7.2: change 6 (projection cache) --------------------------------------------------------

    private val cachedLadder = listOf(500_000L, 1_000_000L, 1_500_000L, 2_000_000L)

    @Test
    fun projectionCacheRebuildsOnlyOnKeyChangeOrEveryTwoSeconds() {
        val cache = SmartPowerPriority.ProjectionCache()
        var builds = 0
        fun build(s: String, load: Float): List<ProjectionPoint> {
            builds++
            return listOf(
                ProjectionPoint(0f, 500_000L, 500f + load, 90f),
                ProjectionPoint(100f, 2_000_000L, 1500f + (if (s == "game") 100f else 0f), 90f)
            )
        }
        fun get(scenario: String = "normal", load: Float = 42f, raw: Float = 40f, now: Long = 10_000L, minKhz: Long = 500_000L, maxKhz: Long = 2_000_000L): List<ProjectionPoint> =
            cache.projectionFor("cpu_0", cachedLadder, minKhz, maxKhz, scenario, load, raw, now) { build(scenario, load) }

        get()
        assertEquals(1, builds)
        get(load = 44f, now = 10_100L) // 44 rounds to the 45% bucket (42 is in the 40% bucket): rebuild.
        assertEquals(2, builds)
        get(load = 43f, now = 10_200L) // 43 also rounds to the 45% bucket: cache hit.
        assertEquals(2, builds)
        get(scenario = "game", load = 43f, now = 10_300L)
        assertEquals(3, builds)
        get(scenario = "game", load = 43f, now = 10_400L, minKhz = 1_000_000L)
        assertEquals(4, builds)
        get(scenario = "game", load = 43f, now = 12_400L, minKhz = 1_000_000L)
        assertEquals(5, builds)
        // A different ladder object with equal contents still counts as the same key.
        cache.projectionFor(
            "cpu_0", listOf(500_000L, 1_000_000L, 1_500_000L, 2_000_000L),
            1_000_000L, 2_000_000L, "game", 43f, 40f, 12_500L
        ) { build("game", 43f) }
        assertEquals(5, builds)
    }

    @Test
    fun projectionCacheRebuildsWhenRawLoadCrossesItsTenPercentBucket() {
        val cache = SmartPowerPriority.ProjectionCache()
        var builds = 0
        fun get(raw: Float, now: Long): List<ProjectionPoint> =
            cache.projectionFor(
                id = "cpu_0",
                ladderKey = cachedLadder,
                allowedMinKhz = 500_000L,
                allowedMaxKhz = 2_000_000L,
                scenarioKey = "normal",
                smoothedLoadPct = 42f,
                rawLoadPct = raw,
                nowMs = now
            ) {
                builds++
                proj(500f, 1500f)
            }
        get(44f, 10_000L) // raw bucket 40
        assertEquals(1, builds)
        get(46f, 10_100L) // raw bucket 50: rebuild despite the same smoothed bucket
        assertEquals(2, builds)
        get(49f, 10_200L) // still raw bucket 50: cache hit
        assertEquals(2, builds)
        get(44f, 10_300L) // back to raw bucket 40: rebuild
        assertEquals(3, builds)
    }

    @Test
    fun cachedProjectionPathReturnsTheSameCapsAsUncached() {
        val cache = SmartPowerPriority.ProjectionCache()
        val uncached = Controller()
        val cached = Controller()
        val scenario = "game"
        val proj1 = proj(900f, 1200f)
        for (i in 0 until 6) {
            val now = 1_000L + i * 400L
            val load = 30f + (i % 2) * 10f
            val p = part("cpu_l", load = load, bg = 0.8f, isLittle = true, lowMw = 900f, highMw = 1200f)
            val direct = listOf(p.copy(projection = proj1))
            // Cached path: key stays within one 5% bucket and under 2 s, so the cache may hit.
            val cachedProjection = cache.projectionFor(
                id = "cpu_l",
                ladderKey = cachedLadder,
                allowedMinKhz = 500_000L,
                allowedMaxKhz = 2_000_000L,
                scenarioKey = scenario,
                smoothedLoadPct = load,
                rawLoadPct = load,
                nowMs = now
            ) { proj1 }
            val viaCache = listOf(p.copy(projection = cachedProjection))
            val a = uncached.step(input(direct, rest = 4f, now = now))
            val b = cached.step(input(viaCache, rest = 4f, now = now))
            assertEquals(a.fallbackReason, b.fallbackReason)
            assertEquals(a.capsPct.getValue("cpu_l"), b.capsPct.getValue("cpu_l"), 0.001f)
            assertEquals(a.cutMw.getValue("cpu_l"), b.cutMw.getValue("cpu_l"), 0.001f)
            assertEquals(a.predictedAfterW, b.predictedAfterW, 0.001f)
        }
    }

    // ---- v7.2: change 6 (normalised fallback projection reused once) ------------------------------

    @Test
    fun fallbackUsesTheNormalisedProjectionForPredictedWatts() {
        val parts = threeTiers()
        val out = Controller().step(input(parts, attribution = false))
        assertNotNull(out.fallbackReason)
        // Same expected projected total as the active path's baseline projection (1 W rest + 5.8 W modeled).
        assertEquals(6.8f, out.predictedTotalW, 0.01f)
        assertEquals(out.predictedTotalW, out.predictedAfterW, 0.001f)
    }
}
