package com.example

import com.example.governor.GpuSpikeDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuSpikeDetectorTest {
    private fun input(
        now: Long,
        load: Float?,
        freq: Long? = 1_000_000L,
        gate: Boolean = true,
        burst: Boolean = false
    ) = GpuSpikeDetector.Input(now, load, freq, gate, burst)

    @Test
    fun triggersOnRiseOf30ToLoadOf60() {
        val d = GpuSpikeDetector()
        var state = GpuSpikeDetector.State()
        var r = d.step(state, input(0L, 25f))
        assertFalse(r.trigger)
        state = r.state
        // 25 -> 54 is only +29, not enough.
        r = d.step(state, input(100L, 54f))
        assertFalse(r.trigger)
        state = r.state
        // 54 -> 70 is +16, not enough even though load is above 60.
        r = d.step(state, input(200L, 70f))
        assertFalse(r.trigger)
        state = GpuSpikeDetector.State(prevLoadPct = 30f, lastFreqKhz = 1_000_000L)
        // 30 -> 60 is +30 and load 60: triggers.
        r = d.step(state, input(100L, 60f))
        assertTrue(r.trigger)
    }

    @Test
    fun gateDisallowedDoesNotTrigger() {
        val d = GpuSpikeDetector()
        val state = GpuSpikeDetector.State(prevLoadPct = 20f, lastFreqKhz = 1_000_000L)
        val r = d.step(state, input(100L, 90f, gate = false))
        assertFalse(r.trigger)
    }

    @Test
    fun noRetriggerAfterClockDropWithinCooldown() {
        val d = GpuSpikeDetector()
        val state = GpuSpikeDetector.State(
            prevLoadPct = 20f, lastFreqKhz = 1_200_000L, armed = true
        )
        val afterDrop = d.step(state, input(1_000L, 80f, freq = 800_000L))
        assertFalse(afterDrop.trigger)
        var s = afterDrop.state
        // Load falls below the threshold and rises hard again, but the clock-drop cooldown is active.
        s = d.step(s, input(1_100L, 20f, freq = 800_000L)).state
        val reRise = d.step(s, input(1_200L, 90f, freq = 800_000L))
        assertFalse(reRise.trigger)
        // Still ignored until the cooldown passes.
        val later = d.step(reRise.state, input(3_000L, 90f, freq = 800_000L))
        assertFalse(later.trigger)
    }

    @Test
    fun burstEndCooldownPreventsImmediateRetrigger() {
        val d = GpuSpikeDetector()
        var state = GpuSpikeDetector.State(prevLoadPct = 20f, lastFreqKhz = 1_000_000L)
        val fired = d.step(state, input(1_000L, 80f, burst = true))
        assertTrue(fired.trigger)
        state = fired.state
        // Burst ends while load is still high.
        val ended = d.step(state, input(1_500L, 80f, burst = false))
        assertFalse(ended.trigger)
        state = ended.state
        state = d.step(state, input(1_600L, 30f, burst = false)).state
        val again = d.step(state, input(1_700L, 95f, burst = false))
        assertFalse(again.trigger)
    }

    @Test
    fun triggerDisarmsUntilLoadFallsBelowThreshold() {
        val d = GpuSpikeDetector()
        val s0 = GpuSpikeDetector.State(prevLoadPct = 10f, lastFreqKhz = 1_000_000L)
        val r1 = d.step(s0, input(1_000L, 80f))
        assertTrue(r1.trigger)
        // Still high and no drop below 60: cannot trigger again after cooldown without re-arming.
        val high = d.step(r1.state.copy(ignoreUntilMs = 0L, lastTriggerMs = 0L), input(5_000L, 95f))
        assertFalse(high.trigger)
        val low = d.step(high.state, input(5_100L, 40f))
        assertFalse(low.trigger)
        val r2 = d.step(low.state, input(5_200L, 80f))
        assertTrue(r2.trigger)
    }
}
