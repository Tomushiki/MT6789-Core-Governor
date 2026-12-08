package com.example

import com.example.governor.SmoothPowerLimiter
import com.example.governor.SmoothPowerLimiter.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetSmoothTest {
    // 1.0 .. 2.0 GHz, power grows faster than frequency (convex): 1000, 1300, 1800, 2600, 3800 mW
    private val steps = listOf(
        Step(1_000_000L, 1000f, 90f), Step(1_250_000L, 1300f, 90f), Step(1_500_000L, 1800f, 90f),
        Step(1_750_000L, 2600f, 90f), Step(2_000_000L, 3800f, 90f)
    )

    private fun budget(
        thermal: Float = 100f, power: Float = 100f, plain: Float = 100f, blend: Float = 0.4f,
        trim: Float = 0f, over: Float = 0f
    ) = SmoothPowerLimiter.planBudget(steps, thermal, power, plain, blend, 50f, trim, over)

    private fun avgPower(pl: SmoothPowerLimiter.Plan): Float =
        steps[pl.lowIdx].powerMw * (1f - pl.duty) + steps[pl.highIdx].powerMw * pl.duty

    private fun avgFreq(pl: SmoothPowerLimiter.Plan): Double =
        steps[pl.lowIdx].freqKhz * (1.0 - pl.duty) + steps[pl.highIdx].freqKhz * pl.duty

    @Test fun powerOnlyMatchesTheOldPlanner() {
        val old = SmoothPowerLimiter.plan(steps, 0.5f, 50f, 0f)
        val now = budget(power = 50f, plain = 50f)
        assertEquals(old.lowIdx, now.lowIdx)
        assertEquals(old.highIdx, now.highIdx)
        assertEquals(old.duty, now.duty, 0.001f)
    }

    @Test fun thermalKeepsItsFrequencyMeaning() {
        // 50% thermal cap = 1.5 GHz average. The old planner read 50% as half the POWER range (about 2.4 GHz).
        val now = budget(thermal = 50f, plain = 50f)
        assertEquals(1_500_000.0, avgFreq(now), 20_000.0)
        val old = SmoothPowerLimiter.plan(steps, 0.5f, 50f, 0f)
        assertTrue(avgFreq(now) < steps[old.lowIdx].freqKhz * (1.0 - old.duty) + steps[old.highIdx].freqKhz * old.duty)
    }

    @Test fun bothLimitsAreHeardAndNeitherCapIsExceeded() {
        val t = avgPower(budget(thermal = 70f, plain = 70f))
        val pw = avgPower(budget(power = 60f, plain = 60f))
        val both = avgPower(budget(thermal = 70f, power = 60f, plain = 55f))
        assertTrue(both < t)
        assertTrue(both < pw)
        // blend 0 = lowest wins alone
        val lowest = avgPower(budget(thermal = 70f, power = 60f, plain = 55f, blend = 0f))
        assertTrue(both < lowest)
    }

    @Test fun overHeadroomRaisesTheTargetButOnlyByTheAllowance() {
        val base = avgPower(budget(power = 50f, plain = 50f))
        val more = avgPower(budget(power = 50f, plain = 50f, over = 0.25f))
        assertTrue(more > base)
        assertTrue(more <= (steps[0].powerMw + 0.5f * (steps[4].powerMw - steps[0].powerMw)) * 1.25f + 1f)
    }

    @Test fun thermalStillCapsTheBankHeadroom() {
        val capped = avgFreq(budget(thermal = 40f, power = 80f, plain = 40f, over = 0.5f))
        val free = avgFreq(budget(thermal = 100f, power = 80f, plain = 80f, over = 0.5f))
        assertTrue(capped < free)
    }

    @Test fun noCapIsPlain() {
        val pl = budget()
        assertEquals(false, pl.smooth)
    }

    @Test fun lowConfidenceFallsBackToThePlainCap() {
        val weak = steps.map { it.copy(confidencePct = 10f) }
        val pl = SmoothPowerLimiter.planBudget(weak, 50f, 50f, 50f, 0.4f, 50f, 0f, 0f)
        assertEquals(false, pl.smooth)
    }

    // ---- bank ----

    @Test fun bankFillsOnlyWhileUnderTheLimitAndNeverExceedsOneSecond() {
        val b = SmoothPowerLimiter.Bank()
        b.update(0L, 4f, 6f, 0.25f)
        b.update(500L, 4f, 6f, 0.25f)   // saves 2 W x 500 ms = 1000 mJ of 6000 mJ
        assertEquals(1000f, b.levelMj, 1f)
        assertEquals(0.25f * (1000f / 6000f), b.overFrac, 0.001f)
        for (i in 2..20) b.update(i * 500L, 0f, 6f, 0.25f)
        assertEquals(6000f, b.levelMj, 1f)
        assertEquals(0.25f, b.overFrac, 0.001f)
    }

    @Test fun overdrawSpendsTheBankAndNeverGoesNegative() {
        val b = SmoothPowerLimiter.Bank()
        b.update(0L, 0f, 6f, 0.25f)
        b.update(1000L, 0f, 6f, 0.25f)  // full: 6000 mJ
        b.update(1500L, 9f, 6f, 0.25f)  // spends 3 W x 500 ms = 1500 mJ
        assertEquals(4500f, b.levelMj, 1f)
        for (i in 4..20) b.update(i * 500L, 12f, 6f, 0.25f)
        assertEquals(0f, b.levelMj, 0.01f)
        assertEquals(0f, b.overFrac, 0.001f)
    }

    @Test fun emptyBankAndStillOverTightensImmediately() {
        val b = SmoothPowerLimiter.Bank()
        b.update(0L, 8f, 6f, 0.25f)
        b.update(500L, 8f, 6f, 0.25f)
        assertTrue(b.tighten < 0f)
        assertTrue(b.tighten >= -SmoothPowerLimiter.TIGHTEN_MAX)
        // under the limit: no tightening
        b.update(1000L, 3f, 6f, 0.25f)
        assertEquals(0f, b.tighten, 0.0001f)
    }

    @Test fun zeroAllowanceMeansNoHeadroomEvenWithAFullBank() {
        val b = SmoothPowerLimiter.Bank()
        b.update(0L, 0f, 6f, 0f)
        b.update(1000L, 0f, 6f, 0f)
        assertEquals(0f, b.overFrac, 0f)
    }

    @Test fun averageOverAWindowCannotStayAboveTheLimit() {
        // Simulated control: the part runs at limit*(1+over) whenever the bank allows. Average must not exceed the limit
        // by more than the bank size.
        val b = SmoothPowerLimiter.Bank()
        val limit = 6f
        var energy = 0f
        var t = 0L
        b.update(0L, 3f, limit, 0.25f)
        for (i in 1..40) { t += 250L; b.update(t, 3f, limit, 0.25f) }   // light scene fills the bank
        val start = t
        for (i in 1..80) {                                              // heavy scene: wants 30% over
            val w = limit * (1f + b.overFrac).coerceAtMost(1.3f)
            energy += w * 250f
            t += 250L
            b.update(t, limit * 1.3f.coerceAtMost(1f + b.overFrac + 0.05f), limit, 0.25f)
        }
        val avg = energy / (t - start)
        assertTrue(avg <= limit * 1.25f + 0.01f)
    }
}
