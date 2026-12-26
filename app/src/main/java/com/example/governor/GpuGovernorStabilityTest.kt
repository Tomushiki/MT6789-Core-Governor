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
 * v9.3.1 (Section 6): Auto-GPU-only governor stability test state machine (pure).
 *
 * When at least 5 GPU override rewrites happen within 30 s, try the available candidates one at a time for
 * 30 s of active, uncapped GPU time each, choose the candidate with the fewest overrides (performance wins
 * ties), and return the result to be saved keyed by kernel release. The engine handles sysfs writes,
 * persistence and the once-per-boot rule; this object only decides when and what to try.
 */
class GpuGovernorStabilityTest {
    companion object {
        const val TRIGGER_WINDOW_MS = 30_000L
        const val TRIGGER_OVERRIDES = 5
        const val CANDIDATE_WINDOW_MS = 30_000L
        const val MIN_ACTIVE_LOAD_PCT = 15f

        /**
         * A stability-test window is usable only when the screen is on, no sleep saving is active,
         * no thermal/power cap is active, and the GPU is at least minimally busy.
         */
        fun isWindowUsable(
            screenOn: Boolean,
            sleepSaving: Boolean,
            thermalCapped: Boolean,
            powerCapped: Boolean,
            gpuLoadPct: Float
        ): Boolean = screenOn && !sleepSaving && !thermalCapped && !powerCapped &&
            gpuLoadPct >= MIN_ACTIVE_LOAD_PCT
    }

    enum class Action { NONE, APPLY_CANDIDATE, FINISH }

    data class State(
        val testing: Boolean = false,
        val candidates: List<String> = emptyList(),
        val candidateIndex: Int = 0,
        val candidateActiveMs: Long = 0L,
        val candidateOverrides: Int = 0,
        val results: Map<String, Int> = emptyMap(),
        val chosen: String? = null,
        val done: Boolean = false
    )

    data class StepResult(val state: State, val action: Action, val candidate: String? = null)

    fun recentOverrideCount(overrideTimesMs: List<Long>, nowMs: Long): Int =
        overrideTimesMs.count { it <= nowMs && nowMs - it <= TRIGGER_WINDOW_MS }

    fun shouldStart(state: State, overrideTimesMs: List<Long>, nowMs: Long, autoGpu: Boolean): Boolean =
        autoGpu && !state.testing && !state.done &&
            recentOverrideCount(overrideTimesMs, nowMs) >= TRIGGER_OVERRIDES

    fun begin(candidates: List<String>): StepResult {
        if (candidates.isEmpty()) {
            return StepResult(State(done = true), Action.NONE)
        }
        val state = State(
            testing = true,
            candidates = candidates,
            candidateIndex = 0,
            candidateActiveMs = 0L,
            candidateOverrides = 0
        )
        return StepResult(state, Action.APPLY_CANDIDATE, candidates.first())
    }

    /**
     * Advance one control tick. Active time only accumulates in usable windows (GPU busy, no thermal/power
     * cap, screen on, not sleep saving) so idle/capped time never shortens a candidate's 30 s trial.
     */
    fun step(
        state: State,
        nowMs: Long,
        deltaActiveMs: Long,
        windowUsable: Boolean,
        overridesSinceLastTick: Int
    ): StepResult {
        if (!state.testing || state.candidates.isEmpty()) return StepResult(state, Action.NONE)
        var s = state
        if (windowUsable) {
            val add = deltaActiveMs.coerceAtLeast(0L)
            s = s.copy(
                candidateActiveMs = s.candidateActiveMs + add,
                candidateOverrides = s.candidateOverrides + overridesSinceLastTick.coerceAtLeast(0)
            )
        }
        if (s.candidateActiveMs < CANDIDATE_WINDOW_MS) {
            return StepResult(s, Action.NONE)
        }
        val candidate = s.candidates[s.candidateIndex]
        val results = s.results + (candidate to s.candidateOverrides)
        val nextIndex = s.candidateIndex + 1
        if (nextIndex < s.candidates.size) {
            val next = s.copy(
                candidateIndex = nextIndex,
                candidateActiveMs = 0L,
                candidateOverrides = 0,
                results = results
            )
            return StepResult(next, Action.APPLY_CANDIDATE, s.candidates[nextIndex])
        }
        // All trials finished: fewest overrides wins, performance wins ties.
        var best: String? = null
        var bestCount = Int.MAX_VALUE
        for (name in s.candidates) {
            val c = results[name] ?: Int.MAX_VALUE
            if (c < bestCount || (c == bestCount && name == "performance")) {
                best = name
                bestCount = c
            }
        }
        if (best != "performance" && results["performance"] == bestCount) best = "performance"
        val done = s.copy(results = results, chosen = best, testing = false, done = true)
        return StepResult(done, Action.FINISH, best)
    }

}