package com.example

import com.example.governor.GpuOverrideVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuOverrideVerifierTest {
    private fun step(
        v: GpuOverrideVerifier,
        now: Long,
        written: Int? = 1,
        live: Int? = 0,
        expectedFreq: Long = 800_000L,
        liveFreq: Long = 400_000L
    ) = v.step(
        nowMs = now,
        writtenIndex = written,
        liveIndex = live,
        expectedFreqKhz = expectedFreq,
        liveFreqKhz = liveFreq,
        fastOwned = false,
        sleepSaving = false,
        running = true
    )

    @Test
    fun ignoresReadsBefore300MsAfterWrite() {
        val v = GpuOverrideVerifier()
        v.markWrite(1, 1_000L)
        val r = step(v, 1_299L)
        assertNull(r.rewriteIndex)
        assertEquals(0L, v.state.totalOverrides)
    }

    @Test
    fun ignoresStatusWithoutRealOppIndex() {
        val v = GpuOverrideVerifier()
        v.markWrite(1, 1_000L)
        val r = step(v, 2_000L, live = null)
        assertNull(r.rewriteIndex)
        assertEquals(0L, v.state.totalOverrides)
    }

    @Test
    fun rewritesSameIndexAtMostOncePer400Ms() {
        val v = GpuOverrideVerifier()
        v.markWrite(1, 1_000L)
        val first = step(v, 1_300L)
        assertEquals(1, first.rewriteIndex)
        assertEquals(1L, v.state.totalOverrides)
        // Too soon for a second rewrite (less than 400 ms after the first one).
        val second = step(v, 1_600L)
        assertNull(second.rewriteIndex)
        assertEquals(1L, v.state.totalOverrides)
        val third = step(v, 1_700L)
        assertEquals(1, third.rewriteIndex)
        assertEquals(2L, v.state.totalOverrides)
    }

    @Test
    fun backsOffFiveSecondsAfterThreeFailedRewritesWhileClockLower() {
        val v = GpuOverrideVerifier()
        v.markWrite(1, 1_000L)
        assertEquals(1, step(v, 1_300L).rewriteIndex)
        // One failure per issued rewrite, not one per control tick.
        assertNull(step(v, 1_600L).rewriteIndex)
        assertEquals(1, step(v, 1_700L).rewriteIndex)
        assertNull(step(v, 2_000L).rewriteIndex)
        assertEquals(1, step(v, 2_100L).rewriteIndex)
        val backoff = step(v, 2_400L)
        assertNull(backoff.rewriteIndex)
        assertTrue(backoff.enteredBackoff)
        assertTrue(v.state.backoffUntilMs >= 2_400L + GpuOverrideVerifier.BACKOFF_MS)
        // No rewrites while backing off.
        assertNull(step(v, 3_000L).rewriteIndex)
        assertNull(step(v, 7_300L).rewriteIndex)
        // Backoff expires and the next mismatch retries normally.
        val retry = step(v, 7_401L)
        assertEquals(1, retry.rewriteIndex)
    }

    @Test
    fun noBackoffWhenLiveClockIsNotLower() {
        val v = GpuOverrideVerifier()
        v.markWrite(1, 1_000L)
        assertEquals(1, step(v, 1_300L, liveFreq = 900_000L).rewriteIndex)
        assertNull(step(v, 1_600L, liveFreq = 900_000L).rewriteIndex)
        assertEquals(1, step(v, 1_700L, liveFreq = 900_000L).rewriteIndex)
        assertNull(step(v, 2_000L, liveFreq = 900_000L).rewriteIndex)
        assertEquals(1, step(v, 2_100L, liveFreq = 900_000L).rewriteIndex)
        val r = step(v, 2_400L, liveFreq = 900_000L)
        assertFalse(r.enteredBackoff)
        assertNull(r.rewriteIndex)
        assertEquals(1, step(v, 2_500L, liveFreq = 900_000L).rewriteIndex)
    }

    @Test
    fun matchingIndexClearsMismatchAndSummaryIsRateLimited() {
        val v = GpuOverrideVerifier()
        v.markWrite(1, 1_000L)
        // The first override may log its summary immediately (same as CpuDrift).
        val first = step(v, 1_300L)
        assertEquals(1, first.rewriteIndex)
        assertEquals(1, first.summaryOverrideCount)
        val matched = step(v, 1_700L, live = 1)
        assertNull(matched.rewriteIndex)
        assertEquals(0, matched.summaryOverrideCount)
        assertEquals(0L, v.state.mismatchSinceMs)
        // Further overrides inside the one-minute window are counted but not logged early.
        val second = step(v, 2_000L)
        assertEquals(1, second.rewriteIndex)
        assertEquals(0, second.summaryOverrideCount)
        val soon = step(v, 2_400L, live = 1)
        assertEquals(0, soon.summaryOverrideCount)
        val third = step(v, 60_500L)
        assertEquals(1, third.rewriteIndex)
        assertEquals(0, third.summaryOverrideCount)
        // After the 60 s window the accumulated override count is reported once.
        val later = step(v, 61_400L, live = 1)
        assertNull(later.rewriteIndex)
        assertEquals(2, later.summaryOverrideCount)
        assertEquals(0, step(v, 61_500L, live = 1).summaryOverrideCount)
    }

    @Test
    fun sleepingStoppingAndFastSwitcherOwnershipDoNotRewrite() {
        val v = GpuOverrideVerifier()
        v.markWrite(1, 1_000L)
        val fast = v.step(1_500L, 1, 0, 800_000L, 400_000L, fastOwned = true, sleepSaving = false, running = true)
        assertNull(fast.rewriteIndex)
        val sleep = v.step(1_500L, 1, 0, 800_000L, 400_000L, fastOwned = false, sleepSaving = true, running = true)
        assertNull(sleep.rewriteIndex)
        val stopped = v.step(1_500L, 1, 0, 800_000L, 400_000L, fastOwned = false, sleepSaving = false, running = false)
        assertNull(stopped.rewriteIndex)
        assertNull(v.state.lastWrittenIndex)
    }
}
