package com.example

import com.example.governor.PowerSplit
import com.example.governor.PowerSplit.Splitter
import com.example.governor.SmoothPowerLimiter
import com.example.governor.SmoothPowerLimiter.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerSplitTest {
    private val minConf = 60f

    /** Parts: 0 = little cluster, 1 = big cluster, 2 = GPU. */
    private fun splitter(
        little: Float = 500f, big: Float = 1500f, gpu: Float = 2000f,
        confLittle: Float = 90f, confBig: Float = 90f, confGpu: Float = 90f,
        proxyLittle: Float = 0.2f, proxyBig: Float = 0.5f, proxyGpu: Float = 0.4f
    ): Splitter {
        val s = Splitter(8)
        s.begin(3)
        s.set(0, false, little, confLittle, proxyLittle)
        s.set(1, false, big, confBig, proxyBig)
        s.set(2, true, gpu, confGpu, proxyGpu)
        return s
    }

    // ---- shares ----------------------------------------------------------------------------------------------

    @Test fun shareIsTheModelShareWithNoGpuWeight() {
        val s = splitter(little = 500f, big = 1500f, gpu = 2000f)
        assertTrue(s.update(1000L, 0f, false, minConf))
        // 2000 of 4000 mW. The old proxy would have weighted the GPU x1.3.
        assertEquals(0.5f, s.gpuShare(), 0.0001f)
        assertEquals(0.125f, s.share(0), 0.0001f)
        assertEquals(0.375f, s.share(1), 0.0001f)
        assertEquals(1f, s.share(0) + s.share(1) + s.share(2), 0.0001f)
    }

    @Test fun cpuClustersKeepTheirOwnEstimate() {
        val s = splitter()
        s.update(1000L, 0f, false, minConf)
        assertEquals(500f, s.estMw(0), 0.001f)
        assertEquals(1500f, s.estMw(1), 0.001f)
        assertEquals(2000f, s.cpuEstSumMw(), 0.001f)
    }

    @Test fun sharesAreSmoothedLikeTheProxyWas() {
        val s = splitter(little = 1000f, big = 1000f, gpu = 2000f)
        s.update(1000L, 0f, false, minConf)
        assertEquals(0.5f, s.gpuShare(), 0.0001f)
        // GPU drops to 0 draw-equivalent (400 of 2400 mW): the share moves 20% of the way, not all of it.
        s.begin(3)
        s.set(0, false, 1000f, 90f, 0.2f)
        s.set(1, false, 1000f, 90f, 0.5f)
        s.set(2, true, 400f, 90f, 0.1f)
        s.update(1100L, 0f, false, minConf)
        val raw = 400f / 2400f
        assertEquals(0.5f + (raw - 0.5f) * PowerSplit.SHARE_ALPHA, s.gpuShare(), 0.001f)
        assertEquals(1f, s.share(0) + s.share(1) + s.share(2), 0.0001f)
    }

    @Test fun changingThePartCountRestartsTheShares() {
        val s = splitter()
        s.update(1000L, 0f, false, minConf)
        s.begin(2)
        s.set(0, false, 1000f, 90f, 0.2f)
        s.set(1, false, 3000f, 90f, 0.5f)
        s.update(1100L, 0f, false, minConf)
        assertEquals(0.25f, s.share(0), 0.0001f)
        assertEquals(0.75f, s.share(1), 0.0001f)
        assertFalse(s.hasGpu())
        assertEquals(0f, s.gpuShare(), 0.0001f)
    }

    // ---- model confidence ------------------------------------------------------------------------------------

    @Test fun lowConfidencePartUsesTheOldProxyConvertedToMilliwatts() {
        // CPU parts are trusted: 2000 mW for proxy 0.7 -> 2857 mW per proxy unit. GPU: proxy 0.4 x 1.3 weight.
        val s = splitter(confGpu = 20f, gpu = 9999f)
        assertTrue(s.update(1000L, 0f, false, minConf))
        val perProxy = 2000f / 0.7f
        assertEquals(0.4f * PowerSplit.GPU_PROXY_WEIGHT * perProxy, s.estMw(2), 0.5f)
        assertEquals(2, s.modelParts)
        // the untrusted model value (9999 mW) is not used
        assertTrue(s.estMw(2) < 2000f)
    }

    @Test fun noTrustedPartMeansNoModelSplit() {
        val s = splitter(confLittle = 10f, confBig = 10f, confGpu = 10f)
        assertFalse(s.update(1000L, 5f, true, minConf))
        assertFalse(s.modelBacked)
        assertEquals(0f, s.share(0), 0f)
        assertEquals(-1f, s.allowMw(0, 6f), 0f)
    }

    @Test fun confidenceExactlyAtTheMinimumIsTrusted() {
        val s = splitter(confGpu = 60f)
        assertTrue(s.update(1000L, 0f, false, 60f))
        assertEquals(3, s.modelParts)
    }

    @Test fun mixedSetNeedsAProxyToConvert() {
        // GPU untrusted and the trusted parts have no activity at all: nothing to calibrate the proxy with.
        val s = splitter(confGpu = 10f, proxyLittle = 0f, proxyBig = 0f)
        assertFalse(s.update(1000L, 0f, false, minConf))
    }

    @Test fun idleSumIsNotSplit() {
        val s = splitter(little = 5f, big = 5f, gpu = 5f)
        assertFalse(s.update(1000L, 0f, false, minConf))
    }

    // ---- scale to the measured watts -------------------------------------------------------------------------

    @Test fun estimatesAddUpToMeasuredMinusRest() {
        val s = splitter() // model says 4.0 W
        s.update(1000L, 3.0f, false, minConf) // measured 3.0 W, rest 1.0 W -> parts 2.0 W: the model reads 2x high
        assertEquals(0.5f, s.scale, 0.001f)
        assertEquals(2.0f, s.totalW, 0.001f)
        assertEquals(2.0f, s.partW(0) + s.partW(1) + s.partW(2), 0.001f)
        assertEquals(1.0f, s.gpuW(), 0.001f)
        assertEquals(1.0f, s.cpuW(), 0.001f)
        assertEquals(3.0f, s.partW(0) + s.partW(1) + s.partW(2) + s.restW, 0.001f)
    }

    @Test fun aLowReadingModelIsScaledUp() {
        val s = splitter(little = 250f, big = 750f, gpu = 1000f) // model says 2.0 W
        s.update(1000L, 4.0f, false, minConf)             // 3.0 W for the parts
        assertEquals(1.5f, s.scale, 0.001f)
        assertEquals(3.0f, s.totalW, 0.001f)
    }

    @Test fun scaleIsClampedToASaneBand() {
        val high = splitter()
        high.update(1000L, 12f, false, minConf)
        assertEquals(PowerSplit.SCALE_MAX, high.scale, 0.0001f)
        val low = splitter()
        low.update(1000L, 1.35f, false, minConf) // only 0.35 W left for 4 W of model
        assertEquals(PowerSplit.SCALE_MIN, low.scale, 0.0001f)
    }

    @Test fun scaleFollowsGraduallyAfterTheFirstSample() {
        val s = splitter() // 4 W
        s.update(1000L, 3.0f, false, minConf) // 0.5
        s.update(1100L, 5.0f, false, minConf) // raw 1.0
        val expected = 0.5f + (1.0f - 0.5f) * (100f / (PowerSplit.SCALE_TAU_MS + 100f))
        assertEquals(expected, s.scale, 0.001f)
        for (k in 1..200) s.update(1100L + k * 100L, 5.0f, false, minConf)
        assertEquals(1.0f, s.scale, 0.01f)
    }

    @Test fun noMeasurementKeepsTheScale() {
        val s = splitter()
        s.update(1000L, 3.0f, false, minConf)
        s.update(1100L, 0f, false, minConf)
        s.update(1200L, Float.NaN, false, minConf)
        assertEquals(0.5f, s.scale, 0.001f)
    }

    @Test fun measuredBelowTheRestAllowanceDoesNotMoveTheScale() {
        val s = splitter()
        s.update(1000L, 3.0f, false, minConf)
        s.update(1100L, 1.1f, false, minConf) // only 0.1 W above the 1.0 W rest: not a usable reading
        assertEquals(0.5f, s.scale, 0.001f)
    }

    // ---- rest-of-phone allowance -----------------------------------------------------------------------------

    @Test fun restStartsAtItsDefaultAndMovesSlowly() {
        val s = splitter() // model 4 W
        s.update(1000L, 6.0f, true, minConf) // measured - model = 2.0 W
        assertEquals(PowerSplit.REST_DEFAULT_W, s.restW, 0.0001f) // first tick has no time step yet
        s.update(1100L, 6.0f, true, minConf)
        assertTrue(s.restW > PowerSplit.REST_DEFAULT_W)
        assertTrue(s.restW < PowerSplit.REST_DEFAULT_W + 0.01f) // 100 ms of a 60 s average
    }

    @Test fun restConvergesToMeasuredMinusModel() {
        val s = splitter() // model 4 W
        for (k in 0..3000) s.update(1000L + k * 100L, 6.0f, true, minConf) // 5 minutes
        assertEquals(2.0f, s.restW, 0.05f)
    }

    @Test fun restIsClamped() {
        val hi = splitter()
        for (k in 0..6000) hi.update(1000L + k * 100L, 14.0f, true, minConf) // measured - model = 10 W
        assertEquals(PowerSplit.REST_MAX_W, hi.restW, 0.01f)
        val lo = splitter(little = 2000f, big = 3000f, gpu = 3000f) // model 8 W
        for (k in 0..6000) lo.update(1000L + k * 100L, 5.0f, true, minConf) // model reads above the measurement
        assertEquals(PowerSplit.REST_MIN_W, lo.restW, 0.01f)
    }

    @Test fun restIsNotLearnedWhenNotAllowed() {
        val s = splitter()
        for (k in 0..3000) s.update(1000L + k * 100L, 6.0f, false, minConf)
        assertEquals(PowerSplit.REST_DEFAULT_W, s.restW, 0.0001f)
    }

    @Test fun restIsNotLearnedWhenAPartIsOnTheProxy() {
        val s = splitter(confGpu = 10f)
        for (k in 0..3000) s.update(1000L + k * 100L, 6.0f, true, minConf)
        assertEquals(PowerSplit.REST_DEFAULT_W, s.restW, 0.0001f)
    }

    @Test fun softResetKeepsTheLearnedRest() {
        val s = splitter()
        for (k in 0..3000) s.update(1000L + k * 100L, 6.0f, true, minConf)
        val learned = s.restW
        s.softReset()
        assertEquals(learned, s.restW, 0f)
        s.reset()
        assertEquals(PowerSplit.REST_DEFAULT_W, s.restW, 0f)
    }

    // ---- watt budget split -----------------------------------------------------------------------------------

    @Test fun partBudgetsTogetherEqualTheLimitMinusRest() {
        val s = splitter()
        s.update(1000L, 3.0f, false, minConf) // scale 0.5, rest 1.0
        val limit = 5f
        var sumRealW = 0f
        for (i in 0 until 3) sumRealW += s.allowMw(i, limit) * s.scale / 1000f
        assertEquals(limit - s.restW, sumRealW, 0.001f)
    }

    @Test fun budgetFollowsTheShares() {
        val s = splitter(little = 500f, big = 1500f, gpu = 2000f)
        s.update(1000L, 0f, false, minConf) // no measurement: scale stays 1
        val gpu = s.allowMw(2, 6f)
        val big = s.allowMw(1, 6f)
        val little = s.allowMw(0, 6f)
        assertEquals(gpu / big, 2000f / 1500f, 0.001f)
        assertEquals(big / little, 3f, 0.001f)
        assertEquals((6f - PowerSplit.REST_DEFAULT_W) * 1000f, gpu + big + little, 0.5f)
    }

    @Test fun budgetNeverFallsBelowAQuarterOfTheLimit() {
        val s = splitter()
        for (k in 0..6000) s.update(1000L + k * 100L, 14.0f, true, minConf) // rest -> 2.5 W
        assertEquals(PowerSplit.REST_MAX_W, s.restW, 0.01f)
        assertEquals(0.5f, s.budgetW(2f), 0.0001f) // 2 W limit - 2.5 W rest would be negative
        assertEquals(3.5f, s.budgetW(6f), 0.01f)
        assertEquals(0f, s.budgetW(0f), 0f)
    }

    @Test fun noAllowanceWhenThereIsNoLimit() {
        val s = splitter()
        s.update(1000L, 3.0f, false, minConf)
        assertEquals(-1f, s.allowMw(0, 0f), 0f)
        assertEquals(-1f, s.allowMw(9, 5f), 0f)
    }

    // ---- the old proxy (kept for the fallback and for "switch off") -----------------------------------------

    @Test fun oldProxyIsUnchanged() {
        assertEquals(0.5f, PowerSplit.proxyGpuShare(0f, 0f), 0f)
        // GPU 0.2 x 1.3 = 0.26 against CPU 0.26: even
        assertEquals(0.5f, PowerSplit.proxyGpuShare(0.26f, 0.2f), 0.0001f)
        assertEquals(1f, PowerSplit.proxyGpuShare(0f, 0.5f), 0.0001f)
        assertEquals(0.25f, PowerSplit.proxyActivity(100f, 500_000L, 1_000_000L), 0.0001f)
        assertEquals(0.18f, PowerSplit.proxyActivity(50f, 600_000L, 1_000_000L), 0.0001f)
        // an unknown max frequency counts as ratio 1 (never divides by zero)
        assertEquals(0.5f, PowerSplit.proxyActivity(50f, 600_000L, 0L), 0.0001f)
    }

    // ---- planBudget with a watt allowance --------------------------------------------------------------------

    // 1.0 .. 2.0 GHz, power grows faster than frequency (convex): 1000, 1300, 1800, 2600, 3800 mW
    private val steps = listOf(
        Step(1_000_000L, 1000f, 90f), Step(1_250_000L, 1300f, 90f), Step(1_500_000L, 1800f, 90f),
        Step(1_750_000L, 2600f, 90f), Step(2_000_000L, 3800f, 90f)
    )

    private fun plan(
        allow: Float, thermal: Float = 100f, blend: Float = 0.4f, trim: Float = 0f, over: Float = 0f,
        list: List<Step> = steps
    ) = SmoothPowerLimiter.planBudget(list, thermal, 100f, 100f, blend, 50f, trim, over, allow)

    private fun avgPower(pl: SmoothPowerLimiter.Plan, list: List<Step> = steps): Float =
        list[pl.lowIdx].powerMw * (1f - pl.duty) + list[pl.highIdx].powerMw * pl.duty

    private fun avgFreq(pl: SmoothPowerLimiter.Plan): Double =
        steps[pl.lowIdx].freqKhz * (1.0 - pl.duty) + steps[pl.highIdx].freqKhz * pl.duty

    @Test fun allowanceBetweenTwoStepsGivesThatAveragePower() {
        val pl = plan(2200f) // between 1800 (1.5 GHz) and 2600 (1.75 GHz)
        assertTrue(pl.smooth)
        assertEquals(2, pl.lowIdx)
        assertEquals(3, pl.highIdx)
        assertEquals(2200f, avgPower(pl), 1f)
        assertEquals(0.5f, pl.duty, 0.001f)
    }

    @Test fun allowanceOnAStepSitsOnThatStep() {
        val pl = plan(1800f)
        // exactly on the 1.5 GHz step (one float step either way is the same average)
        assertEquals(1800f, avgPower(pl), 1f)
        assertEquals(1_500_000.0, avgFreq(pl), 2_000.0)
    }

    @Test fun allowanceAboveTheTopStepIsNoCap() {
        val pl = plan(9000f)
        assertEquals(4, pl.lowIdx)
        assertEquals(4, pl.highIdx)
        assertTrue(pl.smooth)
    }

    @Test fun allowanceBelowTheLowestStepSitsOnTheLowestStep() {
        val pl = plan(200f)
        assertEquals(0, pl.lowIdx)
        assertEquals(0f, pl.duty, 0.001f)
    }

    @Test fun noAllowanceIsTheOldBehaviour() {
        val old = SmoothPowerLimiter.planBudget(steps, 100f, 50f, 50f, 0.4f, 50f, 0f, 0f)
        val same = SmoothPowerLimiter.planBudget(steps, 100f, 50f, 50f, 0.4f, 50f, 0f, 0f, -1f)
        assertEquals(old.lowIdx, same.lowIdx)
        assertEquals(old.highIdx, same.highIdx)
        assertEquals(old.duty, same.duty, 0f)
        // and the old "no cap" shortcut still applies without an allowance
        assertEquals("no cap", SmoothPowerLimiter.planBudget(steps, 100f, 100f, 100f, 0.4f, 50f, 0f, 0f).reason)
    }

    @Test fun thermalStaysAFrequencyCeilingWithAnAllowance() {
        // The watt budget is huge, thermal says 50% of the frequency range = 1.5 GHz.
        val pl = plan(9000f, thermal = 50f)
        assertEquals(1_500_000.0, avgFreq(pl), 20_000.0)
    }

    @Test fun theTighterOfAllowanceAndThermalWins() {
        val thermalOnly = plan(9000f, thermal = 50f)
        val both = plan(1500f, thermal = 50f)
        assertTrue(avgFreq(both) < avgFreq(thermalOnly))
        val powerOnly = plan(1500f)
        assertTrue(avgFreq(both) <= avgFreq(powerOnly) + 1.0)
    }

    @Test fun tightenAndBankStillActOnTheAllowance() {
        val base = avgPower(plan(2200f))
        assertTrue(avgPower(plan(2200f, trim = -0.1f)) < base)
        assertTrue(avgPower(plan(2200f, over = 0.25f)) > base)
        // the bank's extra is proportional to the allowance, exactly as before
        assertEquals(2200f * 1.25f, avgPower(plan(2200f, over = 0.25f)), 2f)
    }

    @Test fun lowConfidenceStillFallsBackToThePlainCap() {
        val weak = steps.map { it.copy(confidencePct = 10f) }
        val pl = SmoothPowerLimiter.planBudget(weak, 100f, 100f, 60f, 0.4f, 50f, 0f, 0f, 2200f)
        assertFalse(pl.smooth)
        assertTrue(pl.reason.startsWith("low model confidence"))
    }

    // ---- both parts together ---------------------------------------------------------------------------------

    @Test fun twoPartsTogetherAreHeldToTheLimit() {
        // CPU ladder (as above) and a GPU ladder at 60% of its power. Model reads 25% high (scale 0.8).
        val gpuSteps = steps.map { it.copy(powerMw = it.powerMw * 0.6f) }
        val s = Splitter(8)
        s.begin(2)
        s.set(0, false, 2600f, 90f, 0.5f)    // CPU sits on its 1.75 GHz step
        s.set(1, true, 1560f, 90f, 0.5f)     // GPU on the matching step (0.6 x 2600)
        val measured = 1.0f + (2600f + 1560f) / 1000f * 0.8f // rest 1.0 W + scaled parts
        s.update(1000L, measured, false, minConf)
        assertEquals(0.8f, s.scale, 0.001f)
        val limit = 3.8f // budget 2.8 W of real draw for the parts, under the 3.33 W now
        val cpu = plan(s.allowMw(0, limit))
        val gpu = plan(s.allowMw(1, limit), list = gpuSteps)
        val realW = (avgPower(cpu) + avgPower(gpu, gpuSteps)) * s.scale / 1000f
        assertEquals(limit - s.restW, realW, 0.02f)
        assertEquals(limit, realW + s.restW, 0.02f)
        // the balance between the parts is kept: CPU keeps 62.5% of the budget
        assertEquals(s.share(0), avgPower(cpu) / (avgPower(cpu) + avgPower(gpu, gpuSteps)), 0.01f)
    }
}
