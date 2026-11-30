package com.example

import com.example.governor.SmoothPowerLimiter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The fast switcher may sleep between flips (v5.0.1). A scheduler that is only called when [msUntilNextFlip] says
 * so, or when a new duty arrives, must flip at exactly the same moments as one called every 20 ms.
 */
class FastSwitcherSleepTest {
    private val tick = 20L
    private val cap = 100L

    @Test
    fun sleepingSchedulerFlipsLikeTheTwentyMsLoop() {
        val rnd = Random(7)
        var callsEvery = 0
        var callsSleep = 0
        repeat(200) {
            val minPhase = listOf(50L, 60L, 100L, 150L, 300L).random(rnd)
            val a = SmoothPowerLimiter.DutyScheduler().also { s -> s.minPhaseMs = minPhase }
            val b = SmoothPowerLimiter.DutyScheduler().also { s -> s.minPhaseMs = minPhase }
            val flipsA = ArrayList<Pair<Long, Boolean>>()
            val flipsB = ArrayList<Pair<Long, Boolean>>()
            var duty = rnd.nextFloat()
            var lastDuty: Float? = null
            var lastCallB = -1L
            var nextB = 0L
            var t = 0L
            while (t < 15_000L) {
                if (t % 150L == 0L) {
                    // a new plan arrives: duty changes and the sleeper is woken
                    duty = when (rnd.nextInt(4)) { 0 -> 0.02f; 1 -> 0.98f; else -> rnd.nextFloat() }
                    nextB = t
                }
                val before = a.high
                a.update(t, duty)
                callsEvery++
                if (a.high != before) flipsA.add(t to a.high)

                if (t >= nextB) {
                    val hb = b.high
                    val ld = lastDuty
                    if (ld != null && ld != duty && lastCallB >= 0L && t - lastCallB > tick + tick / 2) {
                        b.update(t - tick, ld)
                        callsSleep++
                    }
                    b.update(t, duty)
                    callsSleep++
                    lastDuty = duty
                    lastCallB = t
                    if (b.high != hb) flipsB.add(t to b.high)
                    val until = b.msUntilNextFlip(t, duty)
                    nextB = t + when {
                        until <= tick -> tick
                        until >= cap -> cap
                        else -> (until + tick - 1) / tick * tick
                    }
                }
                t += tick
            }
            assertEquals(flipsA, flipsB)
        }
        assertTrue("sleeping must make far fewer calls ($callsSleep vs $callsEvery)", callsSleep < callsEvery / 2)
    }
}
