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

import com.example.governor.PollPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PollPolicyTest {

    private fun inputs(
        nowMs: Long,
        enabled: Boolean = true,
        base: Long = 150L,
        game: Boolean = false,
        burst: Boolean = false,
        temp: Boolean = false,
        power: Boolean = false,
        cpu: Float = 5f,
        gpu: Float = 2f,
        spike: Float = 0f,
        touch: Long = 0L,
        screen: Boolean = true,
        fgChanged: Boolean = false,
        powerDraw: Float = 0f,
        powerLimit: Float = 0f
    ) = PollPolicy.Inputs(
        nowMs = nowMs,
        enabled = enabled,
        baseIntervalMs = base,
        gameMode = game,
        burstActive = burst,
        tempThrottleActive = temp,
        powerThrottleActive = power,
        cpuLoadPct = cpu,
        gpuLoadPct = gpu,
        maxLoadSpikePct = spike,
        lastTouchMs = touch,
        screenInteractive = screen,
        foregroundChanged = fgChanged,
        powerDrawWatts = powerDraw,
        powerLimitWatts = powerLimit
    )

    /** Runs calm ticks every [stepMs] from [startMs] until [endMs] and returns the last decision. */
    private fun runCalm(startMs: Long, endMs: Long, stepMs: Long = 150L): PollPolicy.Decision {
        var d = PollPolicy.decide(PollPolicy.State(), inputs(startMs))
        var state = d.state
        var t = startMs
        while (t < endMs) {
            t += stepMs
            d = PollPolicy.decide(state, inputs(t))
            state = d.state
        }
        return d
    }

    @Test
    fun calmFromTheStartStillUsesBaseIntervalUntilHoldElapsed() {
        val d = PollPolicy.decide(PollPolicy.State(), inputs(10_000L))
        assertEquals(150L, d.intervalMs)
        assertFalse(d.stretched)
    }

    @Test
    fun stretchesAfterCalmHold() {
        // v6.0.0: after the calm hold the stretch starts at twice the base interval, then grows over the ramp.
        val first = PollPolicy.decide(PollPolicy.State(), inputs(10_000L))
        val atHold = PollPolicy.decide(first.state, inputs(10_000L + PollPolicy.CALM_HOLD_MS))
        assertTrue(atHold.stretched)
        assertEquals(300L, atHold.intervalMs)
        val middle = PollPolicy.decide(
            first.state,
            inputs(10_000L + PollPolicy.CALM_HOLD_MS + PollPolicy.STRETCH_RAMP_MS / 2)
        )
        assertTrue("middle ${middle.intervalMs} must be between the start and the limit", middle.intervalMs in 301L..799L)
        val atEnd = PollPolicy.decide(
            first.state,
            inputs(10_000L + PollPolicy.CALM_HOLD_MS + PollPolicy.STRETCH_RAMP_MS)
        )
        assertEquals(PollPolicy.MAX_STRETCH_MS, atEnd.intervalMs)
    }

    @Test
    fun configuredStretchLimitIsUsed() {
        val first = PollPolicy.decide(PollPolicy.State(), inputs(0L).copy(maxStretchMs = 1_200L))
        val d = PollPolicy.decide(
            first.state,
            inputs(PollPolicy.CALM_HOLD_MS + PollPolicy.STRETCH_RAMP_MS).copy(maxStretchMs = 1_200L)
        )
        assertTrue(d.stretched)
        assertEquals(1_200L, d.intervalMs)
    }

    @Test
    fun outOfRangeStretchLimitIsClamped() {
        val lowFirst = PollPolicy.decide(PollPolicy.State(), inputs(0L).copy(maxStretchMs = 1L))
        val low = PollPolicy.decide(lowFirst.state, inputs(10_000L).copy(maxStretchMs = 1L))
        assertEquals(PollPolicy.MIN_STRETCH_MS, low.intervalMs)
        val highFirst = PollPolicy.decide(PollPolicy.State(), inputs(0L).copy(maxStretchMs = 99_000L))
        val high = PollPolicy.decide(highFirst.state, inputs(10_000L).copy(maxStretchMs = 99_000L))
        assertEquals(PollPolicy.MAX_STRETCH_LIMIT_MS, high.intervalMs)
    }

    @Test
    fun stillBaseJustBeforeHoldElapses() {
        val d = runCalm(10_000L, 10_000L + PollPolicy.CALM_HOLD_MS - 300L)
        assertFalse(d.stretched)
        assertEquals(150L, d.intervalMs)
    }

    @Test
    fun disabledAlwaysUsesBase() {
        var state = PollPolicy.State()
        var d = PollPolicy.decide(state, inputs(1_000L, enabled = false))
        for (i in 1..40) {
            state = d.state
            d = PollPolicy.decide(state, inputs(1_000L + i * 150L, enabled = false))
        }
        assertFalse(d.stretched)
        assertEquals(150L, d.intervalMs)
    }

    @Test
    fun everyNonCalmConditionSnapsBackImmediately() {
        val calm = runCalm(0L, 5_000L)
        assertTrue(calm.stretched)
        val now = 6_000L
        val cases = listOf(
            "game" to inputs(now, game = true),
            "burst" to inputs(now, burst = true),
            "temp throttle" to inputs(now, temp = true),
            "power throttle" to inputs(now, power = true),
            "near power limit" to inputs(now, powerDraw = 4.8f, powerLimit = 6f),
            "cpu load" to inputs(now, cpu = PollPolicy.CALM_CPU_LOAD_PCT + 1f),
            "gpu load" to inputs(now, gpu = PollPolicy.CALM_GPU_LOAD_PCT + 1f),
            "spike" to inputs(now, spike = PollPolicy.SPIKE_PCT),
            "touch" to inputs(now, touch = now - 200L),
            "screen off" to inputs(now, screen = false),
            "foreground change" to inputs(now, fgChanged = true)
        )
        for ((name, i) in cases) {
            val d = PollPolicy.decide(calm.state, i)
            assertEquals("case $name", 150L, d.intervalMs)
            assertFalse("case $name", d.stretched)
        }
    }

    @Test
    fun calmHoldRestartsAfterActivity() {
        val calm = runCalm(0L, 5_000L)
        val busy = PollPolicy.decide(calm.state, inputs(5_150L, spike = 30f))
        assertFalse(busy.stretched)
        // Calm again, but the 2 s hold starts over.
        val again = PollPolicy.decide(busy.state, inputs(5_300L))
        assertFalse(again.stretched)
        assertEquals(150L, again.intervalMs)
        var state = again.state
        var t = 5_300L
        var d = again
        while (t < 5_300L + PollPolicy.CALM_HOLD_MS + 150L) {
            t += 150L
            d = PollPolicy.decide(state, inputs(t))
            state = d.state
        }
        assertTrue(d.stretched)
    }

    @Test
    fun oldTouchDoesNotBlockCalm() {
        val calm = runCalm(0L, 5_000L)
        val d = PollPolicy.decide(calm.state, inputs(6_000L, touch = 6_000L - PollPolicy.TOUCH_QUIET_MS - 1L))
        assertTrue(d.stretched)
    }

    @Test
    fun neverBelowBaseOrAboveMaxForLargeBase() {
        // A configured interval at or above the stretch limit is never shortened.
        val base = PollPolicy.MAX_STRETCH_MS + 100L
        var state = PollPolicy.State()
        var d = PollPolicy.decide(state, inputs(0L, base = base))
        for (i in 1..40) {
            state = d.state
            d = PollPolicy.decide(state, inputs(i * base, base = base))
            assertTrue(d.intervalMs >= base)
        }
        assertEquals(base, d.intervalMs)
        assertFalse(d.stretched)
    }

    @Test
    fun intervalStaysWithinBounds() {
        for (base in listOf(50L, 80L, 150L, 350L, 600L)) {
            var state = PollPolicy.State()
            var t = 0L
            for (i in 0..60) {
                val d = PollPolicy.decide(state, inputs(t, base = base, cpu = (i % 7).toFloat()))
                assertTrue(d.intervalMs >= base)
                assertTrue(d.intervalMs <= maxOf(base, PollPolicy.MAX_STRETCH_MS))
                state = d.state
                t += base
            }
        }
    }

    @Test
    fun clockGoingBackwardsDoesNotStretch() {
        val calm = runCalm(10_000L, 15_000L)
        // nowMs earlier than the recorded calm start: treated as a fresh calm period.
        val d = PollPolicy.decide(calm.state, inputs(1_000L))
        assertFalse(d.stretched)
        assertEquals(150L, d.intervalMs)
    }

    @Test
    fun drawNearWattLimitKeepsBasePollInterval() {
        // v6.4.2: at or above 80% of the 6 W limit (4.8 W), calm sleep is not allowed.
        val nearFirst = PollPolicy.decide(PollPolicy.State(), inputs(0L, powerDraw = 4.8f, powerLimit = 6f))
        assertFalse(nearFirst.stretched)
        assertEquals(150L, nearFirst.intervalMs)
        val near = PollPolicy.decide(
            nearFirst.state,
            inputs(PollPolicy.CALM_HOLD_MS + PollPolicy.STRETCH_RAMP_MS, powerDraw = 4.8f, powerLimit = 6f)
        )
        assertFalse(near.stretched)
        assertEquals(150L, near.intervalMs)

        // Just below the 80% share stays calm and still stretches after the hold.
        val belowFirst = PollPolicy.decide(PollPolicy.State(), inputs(0L, powerDraw = 4.7f, powerLimit = 6f))
        val below = PollPolicy.decide(
            belowFirst.state,
            inputs(PollPolicy.CALM_HOLD_MS + PollPolicy.STRETCH_RAMP_MS, powerDraw = 4.7f, powerLimit = 6f)
        )
        assertTrue(below.stretched)
        assertTrue(below.intervalMs > 150L)
    }

    @Test
    fun visibleOverlayKeepsBaseIntervalEvenWhenCalm() {
        var state = PollPolicy.State()
        var t = 10_000L
        var d = PollPolicy.decide(state, inputs(t).copy(overlayLive = true))
        while (t < 10_000L + PollPolicy.CALM_HOLD_MS + 600L) {
            state = d.state
            t += 150L
            d = PollPolicy.decide(state, inputs(t).copy(overlayLive = true))
        }
        assertFalse(d.stretched)
        assertEquals(150L, d.intervalMs)
    }
}
