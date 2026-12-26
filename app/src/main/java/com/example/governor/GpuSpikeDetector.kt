/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.example.governor

/**
 * v9.3.1 (Section 3): pure GPU load spike detector for the separate GPU-only burst.
 *
 * A spike is a rise of at least 30 points to a load of at least 60%. After the GPU clock drops, or after a
 * GPU burst ends, rises are ignored for a cooldown so a burst lowering the clock/load cannot re-trigger itself.
 * Once triggered, the detector stays disarmed until load falls below the threshold again.
 */
class GpuSpikeDetector {
    companion object {
        const val RISE_PCT = 30f
        const val MIN_LOAD_PCT = 60f
        const val IGNORE_AFTER_CLOCK_DROP_MS = 2_000L
        const val COOLDOWN_AFTER_BURST_MS = 1_500L
    }

    data class State(
        val prevLoadPct: Float = -1f,
        val lastFreqKhz: Long = -1L,
        val ignoreUntilMs: Long = 0L,
        val lastTriggerMs: Long = 0L,
        val gpuBurstWasActive: Boolean = false,
        val armed: Boolean = true
    )

    data class Input(
        val nowMs: Long,
        val loadPct: Float?,
        val freqKhz: Long?,
        /** Duration/gate permission supplied by the engine (burst enabled, battery/temp gates, screen on). */
        val gateAllowed: Boolean,
        val gpuBurstActive: Boolean
    )

    data class Result(val trigger: Boolean, val state: State)

    fun step(prev: State, input: Input): Result {
        var ignoreUntil = prev.ignoreUntilMs
        var armed = prev.armed
        var prevLoad = prev.prevLoadPct
        val freq = input.freqKhz?.takeIf { it > 0L }

        // A GPU burst ending must not immediately count the load drop/recovery as a new spike.
        if (prev.gpuBurstWasActive && !input.gpuBurstActive) {
            ignoreUntil = maxOf(ignoreUntil, input.nowMs + COOLDOWN_AFTER_BURST_MS)
            armed = false
        }
        // A frequency reduction means the GPU is being throttled; ignore the following load rise briefly.
        if (freq != null && prev.lastFreqKhz > 0L && freq < prev.lastFreqKhz) {
            ignoreUntil = maxOf(ignoreUntil, input.nowMs + IGNORE_AFTER_CLOCK_DROP_MS)
            prevLoad = input.loadPct ?: prevLoad
            armed = (input.loadPct ?: 0f) < MIN_LOAD_PCT
        }

        var trigger = false
        val load = input.loadPct
        if (load != null) {
            if (load < MIN_LOAD_PCT) {
                armed = true
            }
            val rise = if (prevLoad >= 0f) load - prevLoad else 0f
            if (input.gateAllowed && armed && input.nowMs >= ignoreUntil &&
                load >= MIN_LOAD_PCT && rise >= RISE_PCT &&
                (prev.lastTriggerMs <= 0L || input.nowMs - prev.lastTriggerMs >= COOLDOWN_AFTER_BURST_MS)
            ) {
                trigger = true
                armed = false
                ignoreUntil = input.nowMs + COOLDOWN_AFTER_BURST_MS
            }
        }

        val next = State(
            prevLoadPct = load ?: prevLoad,
            lastFreqKhz = freq ?: prev.lastFreqKhz,
            ignoreUntilMs = ignoreUntil,
            lastTriggerMs = if (trigger) input.nowMs else prev.lastTriggerMs,
            gpuBurstWasActive = input.gpuBurstActive,
            armed = armed
        )
        return Result(trigger, next)
    }
}
