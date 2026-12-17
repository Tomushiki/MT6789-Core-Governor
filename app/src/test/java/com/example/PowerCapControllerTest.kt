package com.example

import com.example.governor.PowerCapController
import com.example.governor.PowerCapEngagement
import com.example.model.PowerThrottleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerCapControllerTest {
    private val cfg = PowerThrottleConfig(limitWatts = 6f, sustainMs = 2000L, stepPct = 3f, releaseStepPct = 1f)

    private fun step(
        s: PowerCapController.State,
        t: Long,
        avg: Float,
        fast: Float = avg,
        bypass: Boolean = false,
        baseline: Float = 100f,
        rawCurrent: Long? = null,
        thermalHolding: Boolean = false
    ) = PowerCapController.step(
        s, t, avg, fast, cfg, 20f, bypass,
        thermalHolding = thermalHolding,
        rawCurrent = rawCurrent,
        baselineCapPct = baseline
    )

    @Test fun waitsForSustainBeforeEngaging() {
        var s = PowerCapController.State()
        s = step(s, 1000L, 6.5f)
        s = step(s, 2500L, 6.5f)
        assertEquals(100f, s.capPct, 0.001f)
        s = step(s, 3200L, 6.5f)
        assertTrue(s.capPct < 100f)
    }

    @Test fun bigSpikeEngagesAfterHalfTheSustain() {
        var s = PowerCapController.State()
        s = step(s, 1000L, 9f)
        s = step(s, 2100L, 9f)
        assertTrue(s.capPct < 100f)
    }

    @Test fun engagedCapKeepsSteppingWithoutNewSustainWait() {
        var s = PowerCapController.State(capPct = 90f, overSinceMs = 0L, lastStepMs = 0L, lastOverMs = 0L)
        val first = step(s, 1000L, 6.5f)
        val second = step(first, 1400L, 6.5f)
        assertTrue(second.capPct < first.capPct)
    }

    @Test fun biggerOvershootCutsHarder() {
        val s = PowerCapController.State(capPct = 90f, overSinceMs = 0L, lastStepMs = 0L, lastOverMs = 0L)
        val small = step(s, 1000L, 6.2f)
        val big = step(s, 1000L, 8f)
        assertTrue(big.capPct < small.capPct)
    }

    @Test fun neverGoesBelowFloor() {
        var s = PowerCapController.State(capPct = 21f, overSinceMs = 0L, lastStepMs = 0L, lastOverMs = 0L)
        s = step(s, 1000L, 12f)
        assertEquals(20f, s.capPct, 0.001f)
    }

    @Test fun releaseWaitsAfterBeingOver() {
        val s = PowerCapController.State(capPct = 80f, overSinceMs = -1L, lastStepMs = 0L, lastOverMs = 10_000L)
        assertEquals(80f, step(s, 10_500L, 4f).capPct, 0.001f)
        assertTrue(step(s, 12_000L, 4f).capPct > 80f)
    }

    @Test fun farUnderTheLimitReleasesMuchFasterThanNearIt() {
        val s = PowerCapController.State(capPct = 42f, overSinceMs = -1L, lastStepMs = 0L, lastOverMs = 0L)
        val far = step(s, 20_000L, 2.5f)   // well under the 6 W limit
        val near = step(s, 20_000L, 5.6f)  // just under the release line
        assertTrue(far.capPct - 42f > 4f)
        assertTrue(far.capPct - 42f > (near.capPct - 42f) * 3f)
    }

    @Test fun oneNoisyFastSampleDoesNotSlamAnEngagedCap() {
        val s = PowerCapController.State(capPct = 80f, overSinceMs = 0L, lastStepMs = 0L, lastOverMs = 0L)
        val r = step(s, 1000L, avg = 5.5f, fast = 7.5f)  // blended 6.5 W: small overshoot
        assertTrue(80f - r.capPct <= 5f)
    }

    @Test fun holdsInsideTheDeadBand() {
        val s = PowerCapController.State(capPct = 80f, overSinceMs = -1L, lastStepMs = 0L, lastOverMs = 0L)
        assertEquals(80f, step(s, 20_000L, 5.8f).capPct, 0.001f)
    }

    @Test fun afterburnBypassHoldsTheCap() {
        val s = PowerCapController.State(capPct = 80f, overSinceMs = 0L, lastStepMs = 0L, lastOverMs = 0L)
        val r = step(s, 5000L, 9f, bypass = true, baseline = 50f)
        assertEquals(80f, r.capPct, 0.001f)
        assertEquals(-1L, r.overSinceMs)
    }

    // ---- v6.4.2 power-cap lag fixes ----

    @Test fun spikeFromIdleStartsSustainFromFastWatts() {
        var s = PowerCapController.State()
        // Long average is still idle (3 W) while the existing 3-sample fast reading is over the 6 W limit.
        s = step(s, 1000L, avg = 3f, fast = 9f)
        assertEquals(100f, s.capPct, 0.001f)
        // Big spike skips half the sustain (1000 ms), still judged from fast watts, not the stale average.
        s = step(s, 2000L, avg = 3f, fast = 9f)
        assertTrue(s.capPct < 100f)
    }

    @Test fun deadZoneEngagementStartsFromActualClockPosition() {
        // CPU runs at 80% of its allowed range; its base cap has a 0.5x split factor, so base 60% is its 80%.
        val baseline = PowerCapEngagement.computeBaseline(
            listOf(
                PowerCapEngagement.Part(name = "cpu_0", actualPosPct = 80f, splitFactor = 0.5f),
                PowerCapEngagement.Part(name = "gpu", actualPosPct = 70f, splitFactor = 1f)
            ),
            20f
        )
        assertEquals(60f, baseline.capPct, 0.2f)
        var s = PowerCapController.State()
        s = step(s, 1000L, avg = 3f, fast = 9f)
        s = step(s, 2000L, avg = 3f, fast = 9f, baseline = baseline.capPct)
        assertTrue("first step must start below the baseline, not at 100%", s.capPct < baseline.capPct)
        assertTrue(s.capPct >= 20f)
    }

    @Test fun engagementBaselineSupportsFactorsThermalMergeAndAfterburn() {
        // Cluster cut factor 1.25 on a 0.5 split -> 0.625 effective; target 90% needs base 84%.
        val clustered = PowerCapEngagement.computeBaseline(
            listOf(PowerCapEngagement.Part("cpu", 90f, splitFactor = 0.5f, clusterFactor = 1.25f)),
            20f
        )
        assertEquals(84f, clustered.capPct, 0.2f)

        // Thermal agreement merge: thermal 90%, blend 0.4, actual position 80% -> effective merge 80%.
        val merged = PowerCapEngagement.computeBaseline(
            listOf(
                PowerCapEngagement.Part(
                    "cpu", 80f, thermalCapPct = 90f, mergeBlend = 0.4f
                )
            ),
            20f
        )
        assertEquals(80f, PowerCapEngagement.effectiveCap(
            PowerCapEngagement.Part("cpu", 80f, thermalCapPct = 90f, mergeBlend = 0.4f),
            merged.capPct, 20f
        ), 0.2f)

        // When thermal already holds the clock at/below the actual position, power must catch up too
        // (no dead zone): the power side is inverted directly and starts at the same 60% ceiling.
        val thermalHeld = PowerCapEngagement.computeBaseline(
            listOf(PowerCapEngagement.Part("cpu", 60f, thermalCapPct = 60f)),
            20f
        )
        assertEquals(60f, thermalHeld.capPct, 0.2f)

        // Partial Afterburn relief lifts a base cut once; invert it for the baseline.
        val afterburn = PowerCapEngagement.computeBaseline(
            listOf(PowerCapEngagement.Part("cpu", 80f, afterburnLevel = 0.5f)),
            20f
        )
        assertEquals(60f, afterburn.capPct, 0.2f)
    }

    @Test fun staleFuelGaugeBlocksNextStepUntilNewValueOrTimeout() {
        var s = PowerCapController.State(capPct = 80f, overSinceMs = 0L, lastStepMs = 0L, lastOverMs = 0L)
        s = step(s, 1000L, avg = 7f, rawCurrent = 1000L)
        val first = s.capPct
        assertTrue(first < 80f)
        val blocked = step(s, 1500L, avg = 7f, rawCurrent = 1000L)
        assertEquals("same current_now must not step again", first, blocked.capPct, 0.001f)
        val fresh = step(blocked, 1600L, avg = 7f, rawCurrent = 1100L)
        assertTrue("a new current_now value allows the next step", fresh.capPct < first)
        val stale = step(fresh, 1700L, avg = 7f, rawCurrent = 1100L)
        assertEquals(fresh.capPct, stale.capPct, 0.001f)
        val timedOut = step(stale, fresh.lastStepMs + PowerCapController.STALE_SAMPLE_TIMEOUT_MS, avg = 7f, rawCurrent = 1100L)
        assertTrue("timeout lets a static gauge progress", timedOut.capPct < fresh.capPct)
    }

    @Test fun drawHoveringAtLimitDoesNotOscillate() {
        var s = PowerCapController.State(capPct = 80f, overSinceMs = -1L, lastStepMs = 0L, lastOverMs = 0L)
        var t = 1000L
        var raw = 1000L
        val pairs = listOf(
            // Fast jitters around the 6 W limit, but the engaged blend never clearly exceeds it
            // and never drops under the 95% release line: the cap must stay put (no oscillation).
            5.98f to 6.02f, 5.90f to 5.96f, 5.99f to 6.01f, 5.92f to 5.98f,
            5.97f to 6.02f, 5.88f to 5.94f, 5.99f to 6.00f, 5.90f to 5.97f
        )
        repeat(24) { i ->
            val (avg, fast) = pairs[i % pairs.size]
            t += 400L
            raw += 1L
            s = step(s, t, avg = avg, fast = fast, rawCurrent = raw)
            assertEquals("hovering around the limit must hold the cap", 80f, s.capPct, 0.001f)
        }
    }

    @Test fun thermalHoldingStillCutsOverLimitButSlowsRelease() {
        val over = PowerCapController.State(capPct = 80f, overSinceMs = 0L, lastStepMs = 0L, lastOverMs = 0L)
        val stepped = step(over, 12_000L, avg = 7f, thermalHolding = true)
        assertTrue("thermal holding must not block an over-limit down-step", stepped.capPct < 80f)

        val under = PowerCapController.State(capPct = 80f, overSinceMs = -1L, lastStepMs = 0L, lastOverMs = 10_000L)
        val free = step(under, 12_000L, avg = 4f, thermalHolding = false)
        val held = step(under, 12_000L, avg = 4f, thermalHolding = true)
        assertTrue(free.capPct > 80f)
        assertTrue(held.capPct > 80f)
        assertTrue(held.capPct - 80f < (free.capPct - 80f) / 2f)
    }
}

class ThreadEnumCommandTest {
    @Test fun perThreadLoopForksNothing() {
        val cmd = com.example.governor.GameThreadLogic.buildThreadEnumCommand(1234)!!
        val loop = cmd.substringAfter("for t in").substringBefore("done;")
        assertTrue(loop.contains("read -r name"))
        assertTrue(!loop.contains("cat ") && !loop.contains("| tr"))
    }
}
