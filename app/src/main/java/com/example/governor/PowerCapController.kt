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

package com.example.governor

import com.example.model.PowerThrottleConfig

/**
 * v3.7.0 power-cap controller (pure, no Android dependencies).
 *
 * The old loop lowered the cap by a fixed step once per second and raised it every tick, so the
 * draw sat above the limit and sawtoothed. This one:
 *  - steps down in proportion to how far over the limit the draw is (1x..4x the step),
 *  - once the cap is engaged keeps stepping down instead of waiting for the sustain time again,
 *  - detects the over-limit draw and starts the sustain timer from the existing 3-sample fast watts
 *    (engaged or not); the long averaging window stays for display, history and release,
 *  - judges the draw on a short window while engaged, so it reacts to what the last step did
 *    instead of a long average that still holds the old, higher readings,
 *  - skips the sustain wait for a big spike (more than 35% over),
 *  - starts an engagement from the current clock position (see [PowerCapEngagement]) and applies
 *    one bounded first cut sized from limit / fast watts, so the first cut is not eaten by the
 *    distance between 100% and the clock the phone was already running at,
 *  - after engagement only steps again when the battery current reading produced a new value since
 *    the last step (or after [STALE_SAMPLE_TIMEOUT_MS] so a static gauge cannot block it forever),
 *  - only releases after the draw has stayed under the limit for [HOLD_AFTER_OVER_MS], so it
 *    settles on the limit instead of bouncing across it.
 */
object PowerCapController {
    const val STEP_INTERVAL_MS = 350L
    const val HOLD_AFTER_OVER_MS = 1500L
    /** v4.0.6: was 4x. A noisy 3-sample reading used to cut up to 12% per 350 ms while release crept up at 1-2%. */
    const val MAX_STEP_MULT = 2.5f
    /** v4.0.6: how much faster the cap lifts when the draw is far under the limit (headroom x this, up to [MAX_RELEASE_MULT]). */
    const val RELEASE_HEADROOM_GAIN = 10f
    const val MAX_RELEASE_MULT = 8f
    const val SPIKE_RATIO = 1.35f
    const val RELEASE_BELOW_RATIO = 0.95f
    const val ENGAGED_BELOW_PCT = 99.5f
    /** v5.3.1: while the thermal cap is the one holding the clocks down, the power cap only lifts at this share of its speed. */
    const val HELD_RELEASE_FACTOR = 0.25f
    /** v5.3.1: with the phone fully warmed up (pressure 1) the power cap steps down this much harder. */
    const val HEAT_STEP_GAIN = 0.5f

    /** v6.4.2: engagement cut gain: (1 - limit / fastWatts) * this, before the conservative bounds. */
    const val FIRST_CUT_RATIO_GAIN = 30f
    /** v6.4.2: hard upper bound on the one engagement cut (percentage points of the allowed range). */
    const val MAX_FIRST_CUT_PCT = 12f
    /** v6.4.2: a stale current_now may not block the next engaged down-step longer than this. */
    const val STALE_SAMPLE_TIMEOUT_MS = 1500L

    data class State(
        val capPct: Float = 100f,
        /** When the draw first went over the limit (this run), or -1 if it is not over. */
        val overSinceMs: Long = -1L,
        val lastStepMs: Long = 0L,
        val lastOverMs: Long = 0L,
        /** Last raw current_now value observed (used to notice a new gauge sample). */
        val lastSeenRawCurrent: Long? = null,
        /** Counts observed changes of current_now; compared with [lastStepRawGeneration]. */
        val rawCurrentGeneration: Long = 0L,
        /** Value of [rawCurrentGeneration] when the last down-step was taken. */
        val lastStepRawGeneration: Long = -1L
    )

    fun step(
        prev: State,
        nowMs: Long,
        avgWatts: Float,
        fastWatts: Float,
        cfg: PowerThrottleConfig,
        floorPct: Float,
        bypassed: Boolean,
        /** v5.3.1: thermal is the tighter limiter right now, so the low draw is its doing: do not release the power cap. */
        thermalHolding: Boolean = false,
        /** v5.3.1: 0..1 how close the phone is to its thermal limits; makes the power cap react earlier when warm. */
        heatPressure: Float = 0f,
        /** v6.4.2: raw battery current_now for this tick, used to wait for a fresh gauge sample between steps. */
        rawCurrent: Long? = null,
        /** v6.4.2: base cap that puts the highest currently running CPU/GPU clock at its current position. */
        baselineCapPct: Float = 100f
    ): State {
        val limit = cfg.limitWatts.coerceAtLeast(0.1f)
        val floor = floorPct.coerceIn(0f, 99f)
        val engaged = prev.capPct < ENGAGED_BELOW_PCT

        // Remember every observed current_now change, even on ticks that cannot step.
        val rawChanged = rawCurrent != null && prev.lastSeenRawCurrent != null && rawCurrent != prev.lastSeenRawCurrent
        val generation = prev.rawCurrentGeneration + if (rawChanged) 1L else 0L
        val base = if (rawCurrent != null) {
            prev.copy(lastSeenRawCurrent = rawCurrent, rawCurrentGeneration = generation)
        } else {
            prev
        }

        // v6.4.2: start the sustain timer from the existing 3-sample fast watts, engaged or not.
        val isOver = fastWatts > limit
        if (isOver && bypassed) {
            // Afterburn is bypassing the cap: hold the stored cap so it does not sink while boosting.
            return base.copy(overSinceMs = -1L)
        }

        if (isOver) {
            val since = if (prev.overSinceMs >= 0L) prev.overSinceMs else nowMs
            val sustain = if (fastWatts > limit * SPIKE_RATIO) cfg.sustainMs / 2L else cfg.sustainMs
            val waiting = !engaged && nowMs - since < sustain
            val tooSoon = nowMs - prev.lastStepMs < STEP_INTERVAL_MS
            val blend = (fastWatts + avgWatts) * 0.5f
            // Once engaged, a clear fast spike still steps promptly even while the long average catches up.
            // For small movements around the limit the blend decides, so a noisy fast sample does not slam it.
            val stepW = if (!engaged) fastWatts else if (fastWatts > limit * 1.05f) fastWatts else blend
            val shouldCut = !engaged || stepW > limit
            val freshSample = rawCurrent == null || generation > prev.lastStepRawGeneration ||
                nowMs - prev.lastStepMs >= STALE_SAMPLE_TIMEOUT_MS
            val sampleGate = !engaged || freshSample
            if (waiting || tooSoon || !shouldCut || !sampleGate) {
                return base.copy(overSinceMs = since, lastOverMs = nowMs)
            }
            val next: Float
            if (!engaged) {
                // v6.4.2: remove the dead zone. Begin at the highest actual clock position (converted back
                // through the active split / cluster factors / reliefs) and apply one bounded first cut.
                val startCap = minOf(prev.capPct, baselineCapPct.coerceIn(floor, 100f))
                val cut = firstEngagementCutPct(startCap, fastWatts, limit, cfg, floor, heatPressure)
                next = (startCap - cut).coerceIn(floor, 100f)
            } else {
                val overFrac = (blend / limit - 1f).coerceAtLeast(0f)
                val mult = (1f + overFrac * 6f).coerceIn(1f, MAX_STEP_MULT) *
                    (1f + HEAT_STEP_GAIN * heatPressure.coerceIn(0f, 1f))
                next = (prev.capPct - cfg.stepPct * mult).coerceIn(floor, 100f)
            }
            return base.copy(
                capPct = next,
                overSinceMs = since,
                lastStepMs = nowMs,
                lastOverMs = nowMs,
                lastStepRawGeneration = base.rawCurrentGeneration
            )
        }

        var next = prev.capPct
        var lastStep = prev.lastStepMs
        // Release stays on the existing slow/fast blend, hold time, headroom gain and thermal factor.
        val releaseW = (avgWatts + fastWatts) * 0.5f
        if (releaseW < limit * RELEASE_BELOW_RATIO && prev.capPct < 100f &&
            nowMs - prev.lastOverMs >= HOLD_AFTER_OVER_MS &&
            nowMs - prev.lastStepMs >= STEP_INTERVAL_MS
        ) {
            val headroom = RELEASE_BELOW_RATIO - releaseW / limit
            val baseMult = (1f + headroom * RELEASE_HEADROOM_GAIN).coerceIn(1f, MAX_RELEASE_MULT)
            val mult = if (thermalHolding) baseMult * HELD_RELEASE_FACTOR else baseMult
            next = (prev.capPct + cfg.releaseStepPct * mult).coerceIn(floor, 100f)
            lastStep = nowMs
        }
        return base.copy(capPct = next, overSinceMs = -1L, lastStepMs = lastStep, lastOverMs = prev.lastOverMs)
    }

    /** One conservatively bounded engagement cut sized from limit / fastWatts, respecting the floor. */
    fun firstEngagementCutPct(
        startCapPct: Float,
        fastWatts: Float,
        limitWatts: Float,
        cfg: PowerThrottleConfig,
        floorPct: Float,
        heatPressure: Float = 0f
    ): Float {
        val limit = limitWatts.coerceAtLeast(0.1f)
        val ratio = (limit / fastWatts.coerceAtLeast(0.001f)).coerceIn(0f, 1f)
        val sized = (1f - ratio) * FIRST_CUT_RATIO_GAIN
        val bound = maxOf(cfg.stepPct, MAX_FIRST_CUT_PCT)
        val baseCut = maxOf(cfg.stepPct, sized).coerceAtMost(bound)
        val heat = 1f + HEAT_STEP_GAIN * heatPressure.coerceIn(0f, 1f)
        val room = (startCapPct - floorPct.coerceIn(0f, 99f)).coerceAtLeast(0f)
        return (baseCut * heat).coerceAtMost(bound).coerceAtMost(room)
    }
}
