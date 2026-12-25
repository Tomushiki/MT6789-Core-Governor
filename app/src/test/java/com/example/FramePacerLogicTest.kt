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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 */

package com.example

import com.example.governor.FramePacerLogic
import com.example.governor.FramePacerLogic.DutyWindow
import com.example.governor.FramePacerLogic.FrameContext
import com.example.governor.FramePacerLogic.MissCause
import com.example.governor.FramePacerLogic.PidRole
import com.example.governor.FramePacerLogic.RawThread
import com.example.governor.FramePacerLogic.SavedThread
import com.example.governor.FramePacerLogic.ThreadKind
import com.example.governor.FramePacerOwnership
import com.example.model.GovernorConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FramePacerLogicTest {

    private fun raw(
        comm: String = "RenderThread",
        pid: Int = 100,
        tid: Int = 101,
        start: Long = 1234L,
        nice: Int = 0,
        state: Char = 'R',
        umin: Int = 0,
        umax: Int = 1024,
        mask: Long = 0xFF,
        cpuUs: Long = 0L,
        waitUs: Long = 0L,
        lastCpu: Int = 7
    ) = RawThread(
        pid = pid, tid = tid, comm = comm, starttime = start, nice = nice, state = state,
        policy = 0, uclampMin = umin, uclampMax = umax, affinityMask = mask,
        cpuMs = cpuUs / 1000L, waitUs = waitUs, lastCpu = lastCpu
    )

    private fun ctx(
        frameMiss: Boolean = false,
        touchAgeMs: Long = Long.MAX_VALUE,
        launchAgeMs: Long = Long.MAX_VALUE,
        fps: Float = 0f,
        thermalOrPowerCapped: Boolean = false,
        gpuLoadPct: Float = 20f,
        thermalCapPct: Float = 100f,
        powerCapPct: Float = 100f,
        preferredCores: Set<Int> = setOf(6, 7),
        affinityEnabled: Boolean = true
    ) = FrameContext(
        nowMs = 10_000L,
        foregroundPackage = "com.example.game",
        isGame = true,
        touchAgeMs = touchAgeMs,
        launchAgeMs = launchAgeMs,
        fps = fps,
        targetFps = 60f,
        frameMiss = frameMiss,
        thermalOrPowerCapped = thermalOrPowerCapped,
        gpuLoadPct = gpuLoadPct,
        thermalCapPct = thermalCapPct,
        powerCapPct = powerCapPct,
        screenInteractive = true,
        sleepSaving = false,
        preferredCores = preferredCores,
        affinityEnabled = affinityEnabled
    )

    // ---- nice: only improves, never below the floor, never worsens an already lower value ----

    @Test fun niceRampsOneStepAtATimeTowardTarget() {
        assertEquals(-1, FramePacerLogic.nextBoostNice(0, -8, 1, -10))
        assertEquals(-3, FramePacerLogic.nextBoostNice(-1, -8, 2, -10))
        assertEquals(-8, FramePacerLogic.nextBoostNice(-8, -8, 1, -10))
        // already better than the target: untouched
        assertEquals(-9, FramePacerLogic.nextBoostNice(-9, -5, 1, -10))
        // externally lowered below the floor: never raised (worsened) by FramePacer
        assertEquals(-12, FramePacerLogic.nextBoostNice(-12, -8, 4, -10))
    }

    @Test fun niceFloorIsClampedAtMinusTenAndNeverMinusTwenty() {
        assertEquals(-10, FramePacerLogic.clampNiceFloor(-20))
        assertEquals(-10, FramePacerLogic.clampNiceFloor(-10))
        assertEquals(-1, FramePacerLogic.clampNiceFloor(0))
        assertEquals(-10, FramePacerLogic.clampDesiredNice(-20, -20))
        assertEquals(-4, FramePacerLogic.nextBoostNice(0, -20, 4, -20))
        // floor above desired raises the aim to the floor
        assertEquals(-3, FramePacerLogic.clampDesiredNice(-8, -3))
        assertEquals(-3, FramePacerLogic.nextBoostNice(-2, -8, 1, -3))
    }

    // ---- uclamp: never lowers min, never exceeds current max ----

    @Test fun uclampMinOnlyRisesAndIsCappedByCurrentMax() {
        assertEquals(512, FramePacerLogic.nextBoostUclampMin(0, 1024, 512))
        assertEquals(256, FramePacerLogic.nextBoostUclampMin(0, 256, 512))
        assertEquals(512, FramePacerLogic.nextBoostUclampMin(400, 1024, 512))
        // already above the target: unchanged (never lowered)
        assertEquals(600, FramePacerLogic.nextBoostUclampMin(600, 1024, 512))
        assertEquals(0, FramePacerLogic.nextBoostUclampMin(0, 1024, 0))
        assertEquals(1024, FramePacerLogic.nextBoostUclampMin(0, 1024, 4096))
        assertEquals(512, FramePacerLogic.nextBoostUclampMin(0, 0, 512))
        assertEquals(1024, FramePacerLogic.clampUclampMin(9999))
        assertEquals(0, FramePacerLogic.clampUclampMin(-5))
    }

    // ---- affinity: only narrows, never adds a core, unchanged on empty/disjoint ----

    @Test fun affinityOnlyNarrowsInsideAllowedMask() {
        val all = 0xFFL
        val fastest = FramePacerLogic.coresToMask(setOf(6, 7))
        assertEquals(0xC0L, fastest)
        assertEquals(0xC0L, FramePacerLogic.nextAffinityMask(all, fastest))
        assertEquals(fastest, FramePacerLogic.nextAffinityMask(fastest, all))
        // allowed cores outside current mask are never added
        assertEquals(0x03L, FramePacerLogic.nextAffinityMask(0x03L, all))
        // disjoint / empty allowed mask leaves affinity untouched
        assertEquals(0x03L, FramePacerLogic.nextAffinityMask(0x03L, 0xC0L))
        assertEquals(all, FramePacerLogic.nextAffinityMask(all, 0L))
        assertEquals(setOf(6, 7), FramePacerLogic.maskToCores(fastest))
        assertEquals("c0", FramePacerLogic.formatMaskHex(fastest))
        assertEquals(0xC0L, FramePacerLogic.parseMaskHex("C0"))
        assertNull(FramePacerLogic.parseMaskHex("zz"))
    }

    // ---- candidate classification / runtime evidence; no package whitelist ----

    @Test fun classificationUsesStateAndRoleNotAPackageWhitelist() {
        assertEquals(ThreadKind.UI_MAIN, FramePacerLogic.classifyThread(100, 100, "com.any.app", PidRole.FG, false))
        assertEquals(ThreadKind.RENDER, FramePacerLogic.classifyThread(100, 101, "RenderThread", PidRole.FG, false))
        assertEquals(ThreadKind.GPU_SUBMIT, FramePacerLogic.classifyThread(100, 102, "UnityGfxDeviceW", PidRole.FG, true))
        assertEquals(ThreadKind.GAME_BUSY, FramePacerLogic.classifyThread(100, 103, "Job.Worker 7", PidRole.FG, true))
        assertEquals(
            ThreadKind.FOREGROUND_ACTIVE,
            FramePacerLogic.classifyThread(100, 104, "MysteryThread", PidRole.FG, false)
        )
        assertEquals(ThreadKind.EXCLUDED, FramePacerLogic.classifyThread(100, 105, "dex2oat", PidRole.FG, true))
        assertEquals(ThreadKind.EXCLUDED, FramePacerLogic.classifyThread(100, 106, "Binder:100_2", PidRole.FG, true))
        assertEquals(ThreadKind.EXCLUDED, FramePacerLogic.classifyThread(100, 107, "kworker/0:1", PidRole.FG, true))
        // system_server only allows input/animation threads, never its binder/kernel workers
        assertEquals(ThreadKind.INPUT_ANIM, FramePacerLogic.classifyThread(200, 201, "InputReader", PidRole.SYSTEM_SERVER, true))
        assertEquals(ThreadKind.EXCLUDED, FramePacerLogic.classifyThread(200, 202, "system_server", PidRole.SYSTEM_SERVER, true))
        // display process leader and display-named threads
        assertEquals(ThreadKind.DISPLAY, FramePacerLogic.classifyThread(300, 300, "surfaceflinger", PidRole.SURFACE_FLINGER, false))
        assertEquals(ThreadKind.DISPLAY, FramePacerLogic.classifyThread(300, 301, "RenderEngine", PidRole.SURFACE_FLINGER, false))
        assertEquals(ThreadKind.EXCLUDED, FramePacerLogic.classifyThread(300, 302, "binder:300_1", PidRole.SURFACE_FLINGER, false))
    }

    @Test fun unknownForegroundThreadBecomesCandidateFromRuntimeWait() {
        val prev = raw(comm = "MysteryThread", pid = 77, tid = 501, state = 'R', cpuUs = 0, waitUs = 0)
        val cur = raw(comm = "MysteryThread", pid = 77, tid = 501, state = 'R', cpuUs = 2500, waitUs = 10_000)
        val ev = FramePacerLogic.evidenceFor(cur, PidRole.FG, false, prev.cpuMs, prev.waitUs, 250L)
        assertEquals(ThreadKind.FOREGROUND_ACTIVE, ev.kind)
        assertTrue(ev.candidate)
        assertTrue(ev.score >= FramePacerLogic.ENTER_SCORE)
        assertEquals(10f, ev.waitDeltaMs, 0.001f)
        assertEquals(0.8f, ev.cpuPct, 0.001f)
        assertTrue(FramePacerLogic.eligibleForBoost(ev, nowMs = 1_000L, cooldownUntil = emptyMap()))
    }

    @Test fun smallWaitOnUnknownThreadDoesNotTriggerBoost() {
        val prev = raw(comm = "MysteryThread", pid = 77, tid = 502, cpuUs = 0, waitUs = 0)
        val cur = raw(comm = "MysteryThread", pid = 77, tid = 502, state = 'S', cpuUs = 1000, waitUs = 500)
        val ev = FramePacerLogic.evidenceFor(cur, PidRole.FG, false, prev.cpuMs, prev.waitUs, 250L)
        assertTrue(ev.score < FramePacerLogic.ENTER_SCORE)
        assertFalse(FramePacerLogic.eligibleForBoost(ev, nowMs = 1_000L, cooldownUntil = emptyMap()))
    }

    @Test fun excludedThreadsNeverCandidateEvenWithCpuAndWait() {
        val prev = raw(comm = "dex2oat", pid = 88, tid = 600, cpuUs = 0, waitUs = 0)
        val cur = raw(comm = "dex2oat", pid = 88, tid = 600, state = 'R', cpuUs = 100_000, waitUs = 50_000)
        val ev = FramePacerLogic.evidenceFor(cur, PidRole.FG, true, prev.cpuMs, prev.waitUs, 250L)
        assertEquals(ThreadKind.EXCLUDED, ev.kind)
        assertEquals(0f, ev.score, 0f)
        assertFalse(ev.candidate)
        assertFalse(FramePacerLogic.eligibleForBoost(ev, nowMs = 1_000L, cooldownUntil = emptyMap()))
    }

    @Test fun fallbackEvidenceUsesNamesAndRunnableStateOnly() {
        val r = raw(comm = "RenderThread", pid = 10, tid = 11, state = 'R')
        val ev = FramePacerLogic.fallbackEvidenceFor(r, PidRole.FG, false)
        assertEquals(ThreadKind.RENDER, ev.kind)
        assertTrue(ev.candidate)
        assertFalse(ev.affinityEligible)
        assertEquals(46f, ev.score, 0.001f) // 36 hint + 10 runnable
        val unknown = FramePacerLogic.fallbackEvidenceFor(
            raw(comm = "Something", pid = 10, tid = 12, state = 'S'), PidRole.FG, false
        )
        assertFalse(unknown.candidate)
    }

    @Test fun procStatParserReadsCommWithParensNiceStartAndCpu() {
        val fields = MutableList(39) { "0" }
        fields[0] = "S"
        fields[16] = "-8"
        fields[19] = "987654"
        fields[36] = "7"
        val line = "4321 (Render (Thread)) " + fields.joinToString(" ")
        val st = FramePacerLogic.parseProcStatLine(line)
        assertNotNull(st)
        assertEquals("Render (Thread)", st!!.comm)
        assertEquals("S", st.state.toString())
        assertEquals(-8, st.nice)
        assertEquals(987654L, st.starttime)
        assertEquals(7, st.lastCpu)
        assertNull(FramePacerLogic.parseProcStatLine("garbage"))
    }

    // ---- missed-frame diagnosis ----

    @Test fun busyThreadWaitingOnRunQueueIsDiagnosedAsCpuRunnableWait() {
        val prev = raw(comm = "RenderThread", pid = 100, tid = 10, cpuUs = 0, waitUs = 0)
        val ev = FramePacerLogic.evidenceFor(
            raw(comm = "RenderThread", pid = 100, tid = 10, state = 'R', cpuUs = 20_000, waitUs = 5_000),
            PidRole.FG, true, prev.cpuMs, prev.waitUs, 250L
        )
        val d = FramePacerLogic.diagnoseMiss(ctx(frameMiss = true), listOf(ev))
        assertEquals(MissCause.CPU_RUNNABLE_WAIT, d.cause)
        assertEquals(10, d.lateThreadTid)
        assertEquals("RenderThread", d.lateThreadComm)
        assertTrue(d.actionUseful)
        assertTrue(d.summary().contains("RenderThread"))
    }

    @Test fun thermalAndPowerCapAreReportedAndNeverOverridden() {
        val prev = raw(comm = "RenderThread", pid = 100, tid = 10, cpuUs = 0, waitUs = 0)
        val ev = FramePacerLogic.evidenceFor(
            raw(comm = "RenderThread", pid = 100, tid = 10, state = 'R', cpuUs = 20_000, waitUs = 5_000),
            PidRole.FG, true, prev.cpuMs, prev.waitUs, 250L
        )
        val c = ctx(frameMiss = true, thermalOrPowerCapped = true, thermalCapPct = 60f, powerCapPct = 85f)
        val d = FramePacerLogic.diagnoseMiss(c, listOf(ev))
        assertEquals(MissCause.THERMAL_POWER_CAP, d.cause)
        assertFalse(d.actionUseful)
        assertFalse(FramePacerLogic.allowNewBoosts(c, d, budgetExceeded = false))
    }

    @Test fun gpuBoundAndBlockedIoDoNotRequestPriorityChanges() {
        val prevGpu = raw(comm = "RenderThread", pid = 100, tid = 10, state = 'R', cpuUs = 0, waitUs = 0)
        val evGpu = FramePacerLogic.evidenceFor(
            raw(comm = "RenderThread", pid = 100, tid = 10, state = 'R', cpuUs = 0, waitUs = 100),
            PidRole.FG, true, prevGpu.cpuMs, prevGpu.waitUs, 250L
        )
        val dGpu = FramePacerLogic.diagnoseMiss(ctx(frameMiss = true, gpuLoadPct = 95f), listOf(evGpu))
        assertEquals(MissCause.GPU_BOUND, dGpu.cause)
        assertFalse(dGpu.actionUseful)

        val prevIo = raw(comm = "RenderThread", pid = 100, tid = 10, state = 'D', cpuUs = 0, waitUs = 0)
        val evIo = FramePacerLogic.evidenceFor(
            raw(comm = "RenderThread", pid = 100, tid = 10, state = 'D', cpuUs = 20_000, waitUs = 0),
            PidRole.FG, true, prevIo.cpuMs, prevIo.waitUs, 250L
        )
        val dIo = FramePacerLogic.diagnoseMiss(ctx(frameMiss = true), listOf(evIo))
        assertEquals(MissCause.BLOCKED_IO, dIo.cause)
        assertFalse(dIo.actionUseful)
    }

    @Test fun slowCoreDiagnosisRequiresAffinityPreferredCores() {
        val prev = raw(comm = "RenderThread", pid = 100, tid = 10, state = 'R', cpuUs = 0, waitUs = 0, lastCpu = 0)
        val ev = FramePacerLogic.evidenceFor(
            raw(comm = "RenderThread", pid = 100, tid = 10, state = 'R', cpuUs = 0, waitUs = 0, lastCpu = 0),
            PidRole.FG, true, prev.cpuMs, prev.waitUs, 250L
        )
        val d = FramePacerLogic.diagnoseMiss(ctx(frameMiss = true, preferredCores = setOf(6, 7)), listOf(ev))
        assertEquals(MissCause.SLOW_CORE, d.cause)
        assertTrue(d.actionUseful)

        val fast = FramePacerLogic.evidenceFor(
            raw(comm = "RenderThread", pid = 100, tid = 10, state = 'R', cpuUs = 0, waitUs = 0, lastCpu = 7),
            PidRole.FG, true, prev.cpuMs, prev.waitUs, 250L
        )
        val unknown = FramePacerLogic.diagnoseMiss(ctx(frameMiss = true, preferredCores = setOf(6, 7)), listOf(fast))
        assertEquals(MissCause.UNKNOWN, unknown.cause)
        assertFalse(unknown.actionUseful)
        assertEquals(MissCause.NONE, FramePacerLogic.diagnoseMiss(ctx(frameMiss = false), listOf(ev)).cause)
    }

    @Test fun highCpuSleepingThreadIsNotActionableFromPriority() {
        val prev = raw(comm = "RenderThread", pid = 100, tid = 10, state = 'S', cpuUs = 0, waitUs = 0, lastCpu = 7)
        val ev = FramePacerLogic.evidenceFor(
            raw(comm = "RenderThread", pid = 100, tid = 10, state = 'S', cpuUs = 50_000, waitUs = 0, lastCpu = 7),
            PidRole.FG, true, prev.cpuMs, prev.waitUs, 250L
        )
        val d = FramePacerLogic.diagnoseMiss(ctx(frameMiss = true), listOf(ev))
        assertEquals(MissCause.UNKNOWN, d.cause)
        assertFalse(d.actionUseful)
    }

    @Test fun slowCoreNeedsAffinityAndAnEligibleThreadToBeActionable() {
        val prev = raw(comm = "RenderThread", pid = 100, tid = 10, state = 'R', cpuUs = 0, waitUs = 0, lastCpu = 0)
        val ev = FramePacerLogic.evidenceFor(
            raw(comm = "RenderThread", pid = 100, tid = 10, state = 'R', cpuUs = 0, waitUs = 0, lastCpu = 0),
            PidRole.FG, true, prev.cpuMs, prev.waitUs, 250L
        )
        val off = FramePacerLogic.diagnoseMiss(ctx(frameMiss = true, preferredCores = setOf(6, 7), affinityEnabled = false), listOf(ev))
        assertEquals(MissCause.SLOW_CORE, off.cause)
        assertFalse(off.actionUseful)

        val prevSys = raw(comm = "android.display", pid = 50, tid = 51, state = 'R', cpuUs = 0, waitUs = 0, lastCpu = 0)
        val evSys = FramePacerLogic.evidenceFor(
            raw(comm = "android.display", pid = 50, tid = 51, state = 'R', cpuUs = 0, waitUs = 0, lastCpu = 0),
            PidRole.SYSTEM_SERVER, false, prevSys.cpuMs, prevSys.waitUs, 250L
        )
        val sys = FramePacerLogic.diagnoseMiss(ctx(frameMiss = true, preferredCores = setOf(6, 7), affinityEnabled = true), listOf(evSys))
        assertEquals(MissCause.SLOW_CORE, sys.cause)
        assertFalse(sys.actionUseful)
    }

    // ---- boost gating, ranking, cooldown, hold ----

    @Test fun boostsOnlyStartForAnActiveEventOrAUsefulMiss() {
        val useful = FramePacerLogic.MissDiagnosis(MissCause.CPU_RUNNABLE_WAIT, lateThreadTid = 10, actionUseful = true)
        val useless = FramePacerLogic.MissDiagnosis(MissCause.GPU_BOUND, lateThreadTid = 10, actionUseful = false)
        // active touch and remaining budget: allowed
        assertTrue(FramePacerLogic.allowNewBoosts(ctx(touchAgeMs = 100L), FramePacerLogic.MissDiagnosis(MissCause.NONE), false))
        // over the duty budget: never starts new boosts
        assertFalse(FramePacerLogic.allowNewBoosts(ctx(touchAgeMs = 100L), FramePacerLogic.MissDiagnosis(MissCause.NONE), true))
        assertTrue(FramePacerLogic.allowNewBoosts(ctx(launchAgeMs = 500L), FramePacerLogic.MissDiagnosis(MissCause.NONE), false))
        assertTrue(FramePacerLogic.allowNewBoosts(ctx(fps = 60f), FramePacerLogic.MissDiagnosis(MissCause.NONE), false))
        assertFalse(FramePacerLogic.allowNewBoosts(ctx(fps = 0f), FramePacerLogic.MissDiagnosis(MissCause.NONE), false))
        assertTrue(FramePacerLogic.allowNewBoosts(ctx(frameMiss = true), useful, false))
        assertFalse(FramePacerLogic.allowNewBoosts(ctx(frameMiss = true), useless, false))
        assertFalse(
            FramePacerLogic.allowNewBoosts(
                ctx(touchAgeMs = 100L, thermalOrPowerCapped = true), FramePacerLogic.MissDiagnosis(MissCause.NONE), false
            )
        )
        assertFalse(
            FramePacerLogic.allowNewBoosts(
                ctx(touchAgeMs = 100L), FramePacerLogic.MissDiagnosis(MissCause.NONE), budgetExceeded = true
            )
        )
    }

    @Test fun rankingPrefersStrongerEvidenceAndCooldownBlocksReentry() {
        val strong = raw(comm = "RenderThread", pid = 100, tid = 20, cpuUs = 0, waitUs = 0)
        val evStrong = FramePacerLogic.evidenceFor(
            raw(comm = "RenderThread", pid = 100, tid = 20, state = 'R', cpuUs = 50_000, waitUs = 12_000),
            PidRole.FG, true, strong.cpuMs, strong.waitUs, 250L
        )
        val weakPrev = raw(comm = "MysteryThread", pid = 100, tid = 21, cpuUs = 0, waitUs = 0)
        val evWeak = FramePacerLogic.evidenceFor(
            raw(comm = "MysteryThread", pid = 100, tid = 21, state = 'R', cpuUs = 1000, waitUs = 10_000),
            PidRole.FG, false, weakPrev.cpuMs, weakPrev.waitUs, 250L
        )
        val ranked = FramePacerLogic.rankEvidence(listOf(evWeak, evStrong))
        assertEquals(20, ranked.first().thread.tid)
        assertFalse(FramePacerLogic.eligibleForBoost(evStrong, nowMs = 1_000L, cooldownUntil = mapOf(20 to 2_000L)))
        assertTrue(FramePacerLogic.eligibleForBoost(evStrong, nowMs = 2_000L, cooldownUntil = mapOf(20 to 2_000L)))
        assertTrue(FramePacerLogic.shouldKeepBoosted(evStrong, nowMs = 2_000L, lastActiveMs = 1_500L, holdMs = 650L, decayMs = 1200L))
        assertFalse(FramePacerLogic.shouldKeepBoosted(evStrong, nowMs = 5_000L, lastActiveMs = 1_500L, holdMs = 650L, decayMs = 1200L))
        assertFalse(FramePacerLogic.shouldKeepBoosted(null, nowMs = 0L, lastActiveMs = 0L, holdMs = 650L, decayMs = 1200L))
    }

    @Test fun dutyWindowCapsBoostTimeAndResetsPerWindow() {
        val start = 1_000L
        val (s1, over1) = FramePacerLogic.stepDutyWindow(DutyWindow(), start, 0L, boosted = false, maxDutyPct = 65)
        assertEquals(start, s1.windowStartMs)
        assertEquals(0L, s1.activeMs)
        assertFalse(over1)

        val (s2, _) = FramePacerLogic.stepDutyWindow(s1, start + 1_000L, 1_000L, boosted = true, maxDutyPct = 65)
        assertEquals(1_000L, s2.activeMs)
        val (s3, over3) = FramePacerLogic.stepDutyWindow(s2, start + 7_000L, 6_000L, boosted = true, maxDutyPct = 65)
        assertEquals(7_000L, s3.activeMs)
        assertTrue(over3)
        // not boosted: elapsed time is not counted
        val (s4, over4) = FramePacerLogic.stepDutyWindow(s3, start + 8_000L, 1_000L, boosted = false, maxDutyPct = 65)
        assertEquals(7_000L, s4.activeMs)
        assertTrue(over4)
        // new window resets the counter
        val (s5, over5) = FramePacerLogic.stepDutyWindow(s4, start + 10_000L, 2_000L, boosted = true, maxDutyPct = 65)
        assertEquals(start + 10_000L, s5.windowStartMs)
        assertEquals(0L, s5.activeMs)
        assertFalse(over5)
    }

    // ---- saved originals: boot identity, malformed records, comm encoding ----

    @Test fun savedRecordRoundTripsAndChecksBootAndIdentity() {
        val rec = SavedThread(
            bootId = "boot-1", pid = 123, tid = 456, starttime = 7890L, comm = "Render|Thread",
            origNice = 0, origUmin = 100, origMask = 0xFF, appliedNice = -2, appliedUmin = 512,
            appliedMask = 0xC0, appliedAtMs = 555L
        )
        val enc = FramePacerLogic.encodeSaved(rec)
        assertEquals(rec, FramePacerLogic.decodeSaved(enc))
        // comm survives arbitrary bytes/separators through hex encoding
        assertEquals("Render|Thread", FramePacerLogic.hexToComm(FramePacerLogic.commToHex("Render|Thread")))
        val decoded = FramePacerLogic.decodeSavedSet(
            setOf(enc, "garbage", FramePacerLogic.encodeSaved(rec.copy(bootId = "other-boot", tid = 999))),
            "boot-1"
        )
        assertEquals(1, decoded.entries.size)
        assertEquals(2, decoded.dropped)
        // unknown current boot keeps valid records for a later restore attempt
        val unknownBoot = FramePacerLogic.decodeSavedSet(setOf(enc), "")
        assertEquals(1, unknownBoot.entries.size)
        assertEquals(0, unknownBoot.dropped)
        // hostile/invalid identity rejected
        assertNull(FramePacerLogic.decodeSaved(enc.replace("\u001F123\u001F456\u001F", "\u001F0\u001F456\u001F")))
    }

    @Test fun visibleAppMainThreadStaysEligibleEvenWithExcludedWordInPackageName() {
        assertEquals(
            ThreadKind.UI_MAIN,
            FramePacerLogic.classifyThread(100, 100, "com.media.app", PidRole.FG, false)
        )
        // Non-main audio/media threads in the same app are still excluded.
        assertEquals(
            ThreadKind.EXCLUDED,
            FramePacerLogic.classifyThread(100, 101, "AudioTrack", PidRole.FG, true)
        )
        // system_server main thread itself is not a UI frame thread.
        assertEquals(
            ThreadKind.EXCLUDED,
            FramePacerLogic.classifyThread(50, 50, "system_server", PidRole.SYSTEM_SERVER, false)
        )
    }

    // ---- fallback guarded renice: validates requests and parses confirmations ----

    @Test fun guardedReniceDropsInvalidTargetsAndParsesConfirmations() {
        val script = FramePacerLogic.buildGuardedReniceScript(
            listOf(
                FramePacerLogic.GuardedRenice(101, 0, 1234L, -1),
                FramePacerLogic.GuardedRenice(102, 5, 1234L, -60),
                FramePacerLogic.GuardedRenice(103, 0, 0L, -1),
                FramePacerLogic.GuardedRenice(104, -10, 1234L, -1),
                FramePacerLogic.GuardedRenice(105, -10, 5678L, 2)
            )
        )
        assertTrue(script.contains("__fp_renice 101 0 1234 -1"))
        assertTrue(script.contains("__fp_renice 105 -10 5678 2"))
        assertFalse(script.contains("__fp_renice 102"))
        assertFalse(script.contains("__fp_renice 103"))
        assertFalse(script.contains("__fp_renice 104"))
        assertEquals("", FramePacerLogic.buildGuardedReniceScript(listOf(FramePacerLogic.GuardedRenice(0, 0, 1L, -1))))
        assertEquals(
            setOf(101, 105),
            FramePacerLogic.parseGuardedReniceOk("noise\n__FP_RENICE_OK_101\n__FP_RENICE_OK_105\n__FP_RENICE_OK_x\n")
        )
    }

    // ---- ownership conflicts with ForegroundPriority / HWC / GameThread / LauncherPinner / HogPinner ----

    @Test fun ownershipRegistryPreventsCompetingControllers() {
        FramePacerOwnership.clearPriorityOwner()
        FramePacerOwnership.clearAffinityOwner("game")
        FramePacerOwnership.clearAffinityOwner("other")
        FramePacerOwnership.clearPinnedPids("launcher")

        FramePacerOwnership.claimPriority(101)
        assertTrue(FramePacerOwnership.isPriorityOwned(101))
        assertTrue(FramePacerOwnership.isAnyPriorityOwned())
        FramePacerOwnership.releasePriority(101)
        assertFalse(FramePacerOwnership.isPriorityOwned(101))

        FramePacerOwnership.claimAffinity(201, "game")
        assertTrue(FramePacerOwnership.isAffinityOwnedByOther(500, 201))
        // another owner cannot release it
        FramePacerOwnership.releaseAffinity(201, "other")
        assertTrue(FramePacerOwnership.isAffinityOwnedByOther(500, 201))
        FramePacerOwnership.releaseAffinity(201, "game")
        assertFalse(FramePacerOwnership.isAffinityOwnedByOther(500, 201))

        FramePacerOwnership.setPinnedPids("launcher", setOf(700))
        assertTrue(FramePacerOwnership.isAffinityOwnedByOther(700, 701))
        assertFalse(FramePacerOwnership.isAffinityOwnedByOther(702, 703))
        FramePacerOwnership.setPinnedPids("launcher", emptySet())
        assertFalse(FramePacerOwnership.isAffinityOwnedByOther(700, 701))
        FramePacerOwnership.clearPinnedPids("launcher")
    }

    @Test fun settingsSnapshotMapsAllGovernorConfigFields() {
        val defaults = GovernorConfig()
        assertFalse(defaults.framePacerEnabled)
        assertEquals(-8, defaults.framePacerNice)
        assertEquals(1, defaults.framePacerNiceStep)
        assertEquals(-10, defaults.framePacerNiceFloor)
        assertFalse(defaults.framePacerUclamp)
        assertEquals(512, defaults.framePacerUclampMin)
        assertFalse(defaults.framePacerAffinity)
        assertEquals(8, defaults.framePacerMaxThreads)
        assertEquals(650L, defaults.framePacerHoldMs)
        assertEquals(1200L, defaults.framePacerDecayMs)
        assertEquals(350L, defaults.framePacerCooldownMs)
        assertEquals(65, defaults.framePacerDutyPct)
        assertFalse(defaults.framePacerVerboseLogging)

        val custom = defaults.copy(
            framePacerEnabled = true,
            framePacerNice = -6,
            framePacerNiceStep = 2,
            framePacerNiceFloor = -9,
            framePacerUclamp = true,
            framePacerUclampMin = 384,
            framePacerAffinity = true,
            framePacerMaxThreads = 4,
            framePacerHoldMs = 800L,
            framePacerDecayMs = 2000L,
            framePacerCooldownMs = 500L,
            framePacerDutyPct = 50,
            framePacerVerboseLogging = true
        )
        val settings = FramePacerLogic.settingsOf(custom)
        assertTrue(settings.enabled)
        assertEquals(-6, settings.nice)
        assertEquals(2, settings.niceStep)
        assertEquals(-9, settings.niceFloor)
        assertTrue(settings.uclamp)
        assertEquals(384, settings.uclampMin)
        assertTrue(settings.affinity)
        assertEquals(4, settings.maxThreads)
        assertEquals(800L, settings.holdMs)
        assertEquals(2000L, settings.decayMs)
        assertEquals(500L, settings.cooldownMs)
        assertEquals(50, settings.dutyPct)
        assertTrue(settings.verboseLogging)
    }
}
