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
 * v9.3.1 (Section 4): pure GPU override verifier.
 *
 * Compares the real OPP index in gpufreq_status with the last written index, but only on reads at least
 * 300 ms after a write and only when the status actually carries a real OPP index. A mismatch rewrites the
 * same index at most once per 400 ms. After three failed rewrites while the live clock is lower than the
 * requested OPP's clock, it backs off for 5 s (and asks the engine to log once), then retries normally.
 * Rewrites are summarised at most once per minute.
 */
class GpuOverrideVerifier {
    companion object {
        const val MIN_READ_AFTER_WRITE_MS = 300L
        const val MIN_REWRITE_GAP_MS = 400L
        const val MAX_FAILED_REWRITES = 3
        const val BACKOFF_MS = 5_000L
        const val SUMMARY_INTERVAL_MS = 60_000L
    }

    data class State(
        val lastWrittenIndex: Int? = null,
        val lastWriteAtMs: Long = 0L,
        val lastRewriteAtMs: Long = 0L,
        val mismatchSinceMs: Long = 0L,
        val rewritesForMismatch: Int = 0,
        val failedRewrites: Int = 0,
        val backoffUntilMs: Long = 0L,
        val backoffLogged: Boolean = false,
        val overridesInSummary: Int = 0,
        val totalOverrides: Long = 0L,
        val lastSummaryLogMs: Long = 0L
    )

    data class StepResult(
        val state: State,
        val rewriteIndex: Int? = null,
        val enteredBackoff: Boolean = false,
        val summaryOverrideCount: Int = 0
    )

    @Volatile
    var state: State = State()
        private set

    @Synchronized
    fun markWrite(index: Int, nowMs: Long) {
        state = state.copy(
            lastWrittenIndex = index,
            lastWriteAtMs = nowMs,
            lastRewriteAtMs = 0L,
            mismatchSinceMs = 0L,
            rewritesForMismatch = 0,
            failedRewrites = 0,
            backoffUntilMs = 0L,
            backoffLogged = false
        )
    }

    @Synchronized
    fun markWriteFailed(index: Int) {
        if (state.lastWrittenIndex == index) {
            state = state.copy(lastWrittenIndex = null, lastWriteAtMs = 0L)
        }
    }

    @Synchronized
    fun reset() {
        val prev = state
        state = State(
            overridesInSummary = 0,
            totalOverrides = prev.totalOverrides,
            lastSummaryLogMs = prev.lastSummaryLogMs
        )
    }

    @Synchronized
    fun resetAll() {
        state = State()
    }

    @Synchronized
    fun step(
        nowMs: Long,
        writtenIndex: Int?,
        liveIndex: Int?,
        expectedFreqKhz: Long,
        liveFreqKhz: Long,
        fastOwned: Boolean,
        sleepSaving: Boolean,
        running: Boolean
    ): StepResult {
        if (!running) {
            if (state.lastWrittenIndex != null || state.lastWriteAtMs != 0L) {
                state = state.copy(
                    lastWrittenIndex = null, lastWriteAtMs = 0L, lastRewriteAtMs = 0L,
                    mismatchSinceMs = 0L, rewritesForMismatch = 0, failedRewrites = 0,
                    backoffUntilMs = 0L, backoffLogged = false
                )
            }
            return StepResult(state)
        }
        if (sleepSaving || fastOwned || writtenIndex == null || writtenIndex < 0) {
            // Ownership/state changes are covered by the control loop: clear mismatch tracking, not counters.
            if (state.mismatchSinceMs != 0L || state.rewritesForMismatch != 0 || state.failedRewrites != 0) {
                state = state.copy(mismatchSinceMs = 0L, rewritesForMismatch = 0, failedRewrites = 0)
            }
            return StepResult(state)
        }
        if (state.lastWrittenIndex != writtenIndex || state.lastWriteAtMs == 0L) {
            // Keep the loop's mirror as the source of truth for a write not seen by markWrite.
            state = state.copy(
                lastWrittenIndex = writtenIndex,
                lastWriteAtMs = if (state.lastWrittenIndex == writtenIndex) state.lastWriteAtMs else nowMs,
                mismatchSinceMs = 0L, rewritesForMismatch = 0, failedRewrites = 0
            )
        }
        var s = state
        if (s.backoffUntilMs > 0L && nowMs >= s.backoffUntilMs) {
            s = s.copy(backoffUntilMs = 0L, backoffLogged = false, failedRewrites = 0, mismatchSinceMs = 0L, rewritesForMismatch = 0)
            state = s
        }
        if (s.backoffUntilMs > nowMs) {
            return maybeSummary(s, nowMs)
        }
        // Reads too soon after a write are ignored completely (the kernel may not have applied it yet).
        if (nowMs - s.lastWriteAtMs < MIN_READ_AFTER_WRITE_MS) return StepResult(s)
        // A status without a real OPP index is ignored (never fabricate an index from frequency).
        if (liveIndex == null || liveIndex < 0) return StepResult(s)

        if (liveIndex == writtenIndex) {
            if (s.mismatchSinceMs != 0L || s.rewritesForMismatch != 0 || s.failedRewrites != 0) {
                s = s.copy(mismatchSinceMs = 0L, rewritesForMismatch = 0, failedRewrites = 0)
                state = s
            }
            return maybeSummary(s, nowMs)
        }

        // Mismatch. First observation starts the tracking; repeated rewrites are limited by MIN_REWRITE_GAP_MS.
        if (s.mismatchSinceMs == 0L) {
            s = s.copy(mismatchSinceMs = nowMs)
        }
        val liveLower = liveFreqKhz > 0L && expectedFreqKhz > 0L && liveFreqKhz < expectedFreqKhz
        val gapOk = s.lastRewriteAtMs == 0L || nowMs - s.lastRewriteAtMs >= MIN_REWRITE_GAP_MS
        val postRewriteRead = s.lastRewriteAtMs == 0L || nowMs - s.lastRewriteAtMs >= MIN_READ_AFTER_WRITE_MS
        if (s.rewritesForMismatch == 0) {
            if (!gapOk) { state = s; return StepResult(s) }
            return issueRewrite(s, writtenIndex, nowMs)
        }
        if (!postRewriteRead) {
            state = s
            return StepResult(s)
        }
        // Persistent mismatch after a rewrite: count one failed rewrite per issued rewrite, and only
        // when the live clock is actually lower than the requested OPP. Repeated ticks between rewrites
        // must not inflate the failure count.
        var failures = s.failedRewrites
        if (liveLower && s.failedRewrites < s.rewritesForMismatch) failures += 1
        if (failures >= MAX_FAILED_REWRITES && liveLower) {
            s = s.copy(
                failedRewrites = failures,
                backoffUntilMs = nowMs + BACKOFF_MS,
                backoffLogged = true,
                mismatchSinceMs = 0L,
                rewritesForMismatch = 0,
                lastRewriteAtMs = nowMs
            )
            state = s
            return maybeSummary(s, nowMs, enteredBackoff = true)
        }
        s = s.copy(failedRewrites = failures)
        if (gapOk) {
            return issueRewrite(s, writtenIndex, nowMs)
        }
        state = s
        return maybeSummary(s, nowMs)
    }

    private fun issueRewrite(s: State, index: Int, nowMs: Long): StepResult {
        val updated = s.copy(
            lastRewriteAtMs = nowMs,
            rewritesForMismatch = s.rewritesForMismatch + 1,
            overridesInSummary = s.overridesInSummary + 1,
            totalOverrides = s.totalOverrides + 1
        )
        state = updated
        return maybeSummary(updated, nowMs, rewriteIndex = index)
    }

    private fun maybeSummary(
        s: State,
        nowMs: Long,
        rewriteIndex: Int? = null,
        enteredBackoff: Boolean = false
    ): StepResult {
        if (s.overridesInSummary <= 0 || (s.lastSummaryLogMs > 0L && nowMs - s.lastSummaryLogMs < SUMMARY_INTERVAL_MS)) {
            return StepResult(s, rewriteIndex = rewriteIndex, enteredBackoff = enteredBackoff)
        }
        val count = s.overridesInSummary
        val updated = s.copy(overridesInSummary = 0, lastSummaryLogMs = nowMs)
        state = updated
        return StepResult(
            updated,
            rewriteIndex = rewriteIndex,
            enteredBackoff = enteredBackoff,
            summaryOverrideCount = count
        )
    }
}
