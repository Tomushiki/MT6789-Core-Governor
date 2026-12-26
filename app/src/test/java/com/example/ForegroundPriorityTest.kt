package com.example

import com.example.governor.ForegroundPriorityLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundPriorityTest {
    private fun fakeStat(
        pid: Int,
        comm: String,
        nice: Int,
        starttime: Long = 100L,
        policy: Int = 0
    ): String {
        val fields = MutableList(50) { "0" }
        fields[0] = "S"
        fields[16] = nice.toString()
        fields[19] = starttime.toString()
        fields[38] = policy.toString()
        return "$pid ($comm) " + fields.joinToString(" ")
    }

    @Test
    fun remainingNiceValuesAreClampedAndModerate() {
        assertEquals(10, ForegroundPriorityLogic.DEFAULT_BG_DEMOTE_NICE)
        assertEquals(1, ForegroundPriorityLogic.clampBgDemoteNice(0))
        assertEquals(19, ForegroundPriorityLogic.clampBgDemoteNice(50))
        assertEquals(-10, ForegroundPriorityLogic.DEFAULT_HWC_NICE)
        assertEquals(-20, ForegroundPriorityLogic.MIN_HWC_NICE)
        assertEquals(-1, ForegroundPriorityLogic.MAX_HWC_NICE)
        assertEquals(-20, ForegroundPriorityLogic.clampHwcNice(-25))
        assertEquals(-20, ForegroundPriorityLogic.sysUiTargetNice(0, -20))
        assertEquals(-10, ForegroundPriorityLogic.sysUiTargetNice(-4, -10))
        assertEquals(-16, ForegroundPriorityLogic.sysUiTargetNice(-16, -10))
        assertEquals(null, ForegroundPriorityLogic.sysUiTargetNice(10, -20))
        assertEquals(-15, ForegroundPriorityLogic.clampHwcNice(-15))
        assertEquals(-10, ForegroundPriorityLogic.clampHwcNice(-10))
        assertEquals(-1, ForegroundPriorityLogic.clampHwcNice(0))
    }

    @Test
    fun launcherResolutionTurnsProcessNameIntoPackageOrColonProcess() {
        val pkg = "com.sec.android.app.launcher"
        assertEquals(pkg, ForegroundPriorityLogic.launcherProcessName(pkg, null))
        assertEquals(pkg, ForegroundPriorityLogic.launcherProcessName(pkg, "  "))
        assertEquals(pkg, ForegroundPriorityLogic.launcherProcessName(pkg, pkg))
        assertEquals("com.miui.home:home", ForegroundPriorityLogic.launcherProcessName("com.miui.home", ":home"))
        assertEquals(
            "com.miui.home:home",
            ForegroundPriorityLogic.launcherProcessName("com.miui.home", "com.miui.home:home")
        )
        // A long package name is matched through its 15-byte comm prefix.
        assertTrue(ForegroundPriorityLogic.commMatches("com.sec.android", pkg))
        assertTrue(ForegroundPriorityLogic.isProtectedName("surfaceflinger"))
        // Secondary processes of a protected package (pkg:xxx) match through the prefix too.
        assertTrue(ForegroundPriorityLogic.matchesAnyPackage("com.example:wo", setOf("com.example")))
        assertFalse(ForegroundPriorityLogic.matchesAnyPackage("com.other:work", setOf("com.example")))
    }

    @Test
    fun reniceBatchKeepsOrderMarksEachTidAndParsesOutput() {
        val cmds = listOf(
            ForegroundPriorityLogic.buildReniceCommand(201, -6),
            ForegroundPriorityLogic.buildReniceCommand(202, 10)
        )
        assertEquals("renice -n -6 -p 201", cmds[0])
        assertEquals("renice -n 10 -p 202", cmds[1])
        val script = ForegroundPriorityLogic.buildReniceBatchScript(listOf(201, 202), cmds)
        val i1 = script.indexOf(cmds[0])
        val i2 = script.indexOf(cmds[1])
        assertTrue(i1 in 0 until i2 && i2 < i1 + 160)
        assertTrue(script.contains("echo __FP_OK_201"))
        assertTrue(script.contains("echo __FP_OK_202"))
        val ok = ForegroundPriorityLogic.parseReniceBatchOk(
            "__FP_OK_201\r\nnoise\n__FP_OK_202\n__FP_BAD\n"
        )
        assertEquals(setOf(201, 202), ok)
    }

    @Test
    fun statParsingExtractsCommNiceStarttimeAndPolicy() {
        val stat = fakeStat(1234, "my (app)", -6, starttime = 987654L, policy = 1)
        assertEquals("my (app)", ForegroundPriorityLogic.processNameFromStat(stat))
        assertEquals(-6, ForegroundPriorityLogic.niceFromStat(stat))
        assertEquals(987654L, ForegroundPriorityLogic.starttimeFromStat(stat))
        assertEquals(1, ForegroundPriorityLogic.policyFromStat(stat))
        assertTrue(ForegroundPriorityLogic.isSchedRealtime(1))
        assertTrue(ForegroundPriorityLogic.isSchedRealtime(2))
        assertFalse(ForegroundPriorityLogic.isSchedRealtime(0))

        val pStat = fakeStat(1234, "com.example.app", 0, starttime = 500L)
        val tStat = fakeStat(1234, "RenderThread", -6, starttime = 501L)
        val scan = ForegroundPriorityLogic.parseThreadScan(
            "P|1234|$pStat\nT|1234|1234|$pStat\nT|1234|1235|$tStat\r\n"
        )
        assertEquals("com.example.app", scan.procs[1234]?.comm)
        assertEquals(2, scan.threads[1234]?.size)
        val rt = scan.threads[1234]?.first { it.tid == 1235 }
        assertEquals(-6, rt?.nice)
        assertEquals(501L, rt?.starttime)
    }

    @Test
    fun pidLookupScriptValidatesTokensAndParsesRoles() {
        val script = ForegroundPriorityLogic.buildPidLookupScript(
            "com.example.app",
            "com.android.launcher3"
        )
        assertNotNull(script)
        assertTrue(script!!.contains("com.example.app"))
        assertTrue(script.contains("com.android.launcher3"))
        assertNull(ForegroundPriorityLogic.buildPidLookupScript("com.example.app; rm -rf /", null))
        assertNull(ForegroundPriorityLogic.buildPidLookupScript("", ""))

        val roles = ForegroundPriorityLogic.parsePidLookup("FG|100\nL|200\nFG|300\nnoise\n")
        assertEquals(setOf(100, 300), roles.first)
        assertEquals(setOf(200), roles.second)
    }

    @Test
    fun commPrefilterMatchesHeadAndTailAndConfirmsAgainstCmdline() {
        val pkg = "com.sec.android.app.launcher"
        val script = ForegroundPriorityLogic.buildPidLookupScript(
            fgPkg = null,
            launcherProcess = pkg,
            includeHwc = false,
            launcherPackage = pkg
        )
        assertNotNull(script)
        assertTrue(script!!.contains(pkg.take(15) + "*"))
        assertTrue(script.contains("*" + pkg.takeLast(15)))
        assertTrue(script.contains("p/cmdline"))
        assertTrue(script.contains("printf 'L|%s"))
        assertTrue(script.contains(pkg + ":*"))

        val roles = ForegroundPriorityLogic.parsePidLookup("L|400\nFG|500\nL|600\n")
        assertTrue(400 in roles.second && 600 in roles.second)
        assertEquals(setOf(500), roles.first)
    }

    @Test
    fun savedNiceV2RoundTripsAndLegacyNineZeroFormatStillLoads() {
        val saved = ForegroundPriorityLogic.SavedNice(
            pid = 100,
            tid = 101,
            starttime = 5555L,
            original = 0,
            applied = -6,
            comm = "com.foo:home"
        )
        assertEquals(saved, ForegroundPriorityLogic.decodeSaved(ForegroundPriorityLogic.encodeSaved(saved)))
        assertNull(ForegroundPriorityLogic.decodeSaved("broken"))

        // 9.0.0 legacy record: pid, tid, original, comm (no starttime / applied).
        val legacy = "100\u001F101\u001F0\u001Fcom.foo:home"
        val decoded = ForegroundPriorityLogic.decodeSaved(legacy)
        assertEquals(
            ForegroundPriorityLogic.SavedNice(100, 101, 0L, 0, 0, "com.foo:home", legacy = true),
            decoded
        )
        // Legacy strings never crash the decoder, even if malformed.
        assertNull(ForegroundPriorityLogic.decodeSaved("100\u001Fbad\u001F0\u001Fcomm"))
        assertNull(ForegroundPriorityLogic.decodeSaved(""))

        assertNull(ForegroundPriorityLogic.buildThreadScanScript(emptySet()))
        val scanScript = ForegroundPriorityLogic.buildThreadScanScript(setOf(123, 456))
        assertNotNull(scanScript)
        assertTrue(scanScript!!.contains("for p in 123 456"))
    }

    @Test
    fun bootIdMismatchDiscardsEverySavedRecordAndWatermark() {
        val rec = ForegroundPriorityLogic.SavedNice(100, 101, 5555L, 0, 10, "com.foo")
        val encoded = ForegroundPriorityLogic.encodeSaved(rec)

        val mismatch = ForegroundPriorityLogic.decodeSavedSet(setOf(encoded), "boot-old", "boot-new")
        assertTrue(mismatch.entries.isEmpty())
        assertEquals(1, mismatch.dropped)

        val same = ForegroundPriorityLogic.decodeSavedSet(setOf(encoded), "boot-1", "boot-1")
        assertEquals(listOf(rec), same.entries)
        assertEquals(0, same.dropped)

        // Unknown current boot ID does not discard records; legacy files without boot ID still load.
        val unknown = ForegroundPriorityLogic.decodeSavedSet(setOf(encoded), "boot-1", "")
        assertEquals(listOf(rec), unknown.entries)
        val legacy = "100\u001F101\u001F0\u001Fcom.foo"
        val legacySet = ForegroundPriorityLogic.decodeSavedSet(setOf(legacy), "", "boot-new")
        assertEquals(1, legacySet.entries.size)
        assertEquals(0L, legacySet.entries[0].starttime)
        assertEquals(legacySet.entries[0].original, legacySet.entries[0].applied)
        assertTrue(legacySet.entries[0].legacy)

        val wm = ForegroundPriorityLogic.ProcessWatermark(
            pid = 100,
            comm = "com.foo",
            processStarttime = 500L,
            maxThreadStarttime = 510L,
            appliedNice = 10,
            originalNice = 0
        )
        val encodedWm = ForegroundPriorityLogic.encodeWatermark(wm)
        val wmMismatch = ForegroundPriorityLogic.decodeWatermarkSet(
            setOf(encodedWm, "broken"), "boot-old", "boot-new"
        )
        assertTrue(wmMismatch.entries.isEmpty())
        assertEquals(2, wmMismatch.dropped)
        val wmSame = ForegroundPriorityLogic.decodeWatermarkSet(
            setOf(encodedWm, "broken"), "boot-1", "boot-1"
        )
        assertEquals(listOf(wm), wmSame.entries)
        assertEquals(1, wmSame.dropped)
    }

    @Test
    fun upgradeRestoreHandlesNineZeroAndNineOneRecords() {
        // 9.0.0 legacy record: restores its saved original once whenever the thread no longer has it.
        val legacy = ForegroundPriorityLogic.decodeSaved("100\u001F101\u001F0\u001Fcom.foo")!!
        assertTrue(legacy.legacy)
        assertEquals(0, ForegroundPriorityLogic.restoreNiceIfUnchanged(legacy, 10, 900L, policy = 0))
        assertEquals(0, ForegroundPriorityLogic.restoreNiceIfUnchanged(legacy, -6, 900L, policy = 0))
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(legacy, 0, 900L, policy = 0))
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(legacy, 10, 900L, policy = 1))

        // 9.1.0 v2 record: restores only when starttime and applied nice still match.
        val v2 = ForegroundPriorityLogic.SavedNice(
            pid = 100,
            tid = 101,
            starttime = 777L,
            original = 0,
            applied = -6,
            comm = "com.foo"
        )
        val decoded = ForegroundPriorityLogic.decodeSaved(ForegroundPriorityLogic.encodeSaved(v2))!!
        assertFalse(decoded.legacy)
        assertEquals(0, ForegroundPriorityLogic.restoreNiceIfUnchanged(decoded, -6, 777L, policy = 0))
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(decoded, -5, 777L, policy = 0))
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(decoded, -6, 778L, policy = 0))
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(decoded, -6, 777L, policy = 2))
    }

    @Test
    fun demoteRulesAreDirectionalAndNeverTouchNegativeNice() {
        assertTrue(ForegroundPriorityLogic.shouldApplyNiceChange(
            ForegroundPriorityLogic.Role.BG_USER, 0, 10
        ))
        assertTrue(ForegroundPriorityLogic.shouldApplyNiceChange(
            ForegroundPriorityLogic.Role.BG_USER, 5, 10
        ))
        assertFalse(ForegroundPriorityLogic.shouldApplyNiceChange(
            ForegroundPriorityLogic.Role.BG_USER, -16, 10
        ))
        assertFalse(ForegroundPriorityLogic.shouldApplyNiceChange(
            ForegroundPriorityLogic.Role.BG_USER, -1, 10
        ))
        assertFalse(ForegroundPriorityLogic.shouldApplyNiceChange(
            ForegroundPriorityLogic.Role.BG_USER, 10, 10
        ))
        assertFalse(ForegroundPriorityLogic.shouldApplyNiceChange(
            ForegroundPriorityLogic.Role.BG_USER, 15, 10
        ))
        // Hardware Composer still targets its configured value whenever it differs.
        assertTrue(ForegroundPriorityLogic.shouldApplyNiceChange(
            ForegroundPriorityLogic.Role.HWC, 0, -10
        ))
        assertFalse(ForegroundPriorityLogic.shouldApplyNiceChange(
            ForegroundPriorityLogic.Role.HWC, -10, -10
        ))
        assertTrue(ForegroundPriorityLogic.isDemoteRole(ForegroundPriorityLogic.Role.BG_USER))
        assertFalse(ForegroundPriorityLogic.isDemoteRole(ForegroundPriorityLogic.Role.HWC))
    }

    @Test
    fun restoreSkipsExternallyChangedReusedAndRealtimeThreads() {
        val saved = ForegroundPriorityLogic.SavedNice(
            pid = 100,
            tid = 101,
            starttime = 777L,
            original = 0,
            applied = 10,
            comm = "com.foo"
        )
        // Unchanged thread: restores to original.
        assertEquals(
            0,
            ForegroundPriorityLogic.restoreNiceIfUnchanged(saved, 10, 777L, policy = 0)
        )
        // Externally changed nice: record is skipped and the thread is left alone.
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(saved, 11, 777L, policy = 0))
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(saved, 0, 777L, policy = 0))
        // Reused TID (starttime differs): skipped.
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(saved, 10, 778L, policy = 0))
        // SCHED_FIFO / SCHED_RR: skipped.
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(saved, 10, 777L, policy = 1))
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(saved, 10, 777L, policy = 2))
    }

    @Test
    fun newThreadBaselineFollowsProcessAppliedValue() {
        // New thread inherited the -6 we applied to its process: restores to the process baseline.
        assertEquals(0, ForegroundPriorityLogic.newThreadOriginalNice(-6, 0, -6))
        // New thread has some other nice: its own current nice is the original.
        assertEquals(-4, ForegroundPriorityLogic.newThreadOriginalNice(-4, 0, -6))
        assertEquals(0, ForegroundPriorityLogic.newThreadOriginalNice(10, 0, 10))
        assertEquals(3, ForegroundPriorityLogic.newThreadOriginalNice(3, null, null))
    }

    @Test
    fun demoteWatermarkBuildsRoundTripsAndRejectsReusedPids() {
        val threads = listOf(
            ForegroundPriorityLogic.ThreadSnapshot(100, 100, 0, "com.foo", starttime = 500L),
            ForegroundPriorityLogic.ThreadSnapshot(100, 101, 0, "Worker", starttime = 510L)
        )
        val wm = ForegroundPriorityLogic.buildProcessWatermark(
            pid = 100,
            comm = "com.foo",
            threads = threads,
            appliedNice = 10,
            originalNice = 0
        )!!
        assertEquals(100, wm.pid)
        assertEquals(500L, wm.processStarttime)
        assertEquals(510L, wm.maxThreadStarttime)
        assertEquals(10, wm.appliedNice)
        assertEquals(0, wm.originalNice)
        assertEquals(wm, ForegroundPriorityLogic.decodeWatermark(ForegroundPriorityLogic.encodeWatermark(wm)))
        assertNull(ForegroundPriorityLogic.decodeWatermark("bad"))
        assertNull(
            ForegroundPriorityLogic.buildProcessWatermark(
                pid = 100,
                comm = "com.foo",
                threads = listOf(ForegroundPriorityLogic.ThreadSnapshot(100, 101, 0, "Worker", starttime = 510L)),
                appliedNice = 10,
                originalNice = 0
            )
        )
        assertTrue(ForegroundPriorityLogic.watermarkMatchesProcess(wm, "com.foo", 500L))
        assertFalse(ForegroundPriorityLogic.watermarkMatchesProcess(wm, "com.foo", 501L))
        assertFalse(ForegroundPriorityLogic.watermarkMatchesProcess(wm, "com.other", 500L))
    }

    @Test
    fun inheritedThreadRestoreOnlyTouchesNewerUnrecordedThreadsAtDemoteNice() {
        val wm = ForegroundPriorityLogic.ProcessWatermark(
            pid = 100,
            comm = "com.foo",
            processStarttime = 500L,
            maxThreadStarttime = 510L,
            appliedNice = 10,
            originalNice = 0
        )
        // Created after the first demotion, unrecorded, still carries the applied demote nice.
        assertEquals(
            0,
            ForegroundPriorityLogic.inheritedThreadRestoreNice(
                wm, pid = 100, starttime = 520L, currentNice = 10, policy = 0,
                hasRecord = false, framePacerOwned = false
            )
        )
        // At or below the watermark: never treated as inherited.
        assertNull(
            ForegroundPriorityLogic.inheritedThreadRestoreNice(
                wm, pid = 100, starttime = 510L, currentNice = 10, policy = 0,
                hasRecord = false, framePacerOwned = false
            )
        )
        assertNull(
            ForegroundPriorityLogic.inheritedThreadRestoreNice(
                wm, pid = 100, starttime = 505L, currentNice = 10, policy = 0,
                hasRecord = false, framePacerOwned = false
            )
        )
        // Individually recorded, FramePacer-owned, realtime, changed nice or another pid: left alone.
        assertNull(
            ForegroundPriorityLogic.inheritedThreadRestoreNice(
                wm, pid = 100, starttime = 520L, currentNice = 10, policy = 0,
                hasRecord = true, framePacerOwned = false
            )
        )
        assertNull(
            ForegroundPriorityLogic.inheritedThreadRestoreNice(
                wm, pid = 100, starttime = 520L, currentNice = 10, policy = 0,
                hasRecord = false, framePacerOwned = true
            )
        )
        assertNull(
            ForegroundPriorityLogic.inheritedThreadRestoreNice(
                wm, pid = 100, starttime = 520L, currentNice = 10, policy = 1,
                hasRecord = false, framePacerOwned = false
            )
        )
        assertNull(
            ForegroundPriorityLogic.inheritedThreadRestoreNice(
                wm, pid = 100, starttime = 520L, currentNice = 11, policy = 0,
                hasRecord = false, framePacerOwned = false
            )
        )
        assertNull(
            ForegroundPriorityLogic.inheritedThreadRestoreNice(
                wm, pid = 101, starttime = 520L, currentNice = 10, policy = 0,
                hasRecord = false, framePacerOwned = false
            )
        )
    }

    @Test
    fun preExistingPlusTenThreadIsLeftAloneButNewInheritedThreadGetsOriginalBaseline() {
        val wm = ForegroundPriorityLogic.ProcessWatermark(
            pid = 100,
            comm = "com.foo",
            processStarttime = 500L,
            maxThreadStarttime = 510L,
            appliedNice = 10,
            originalNice = 0
        )
        // Pre-existing +10 thread (seen at first demotion): its own nice is its baseline, so it is not
        // recorded and not restored later.
        assertEquals(
            10,
            ForegroundPriorityLogic.newThreadBaseline(
                pid = 100, tid = 101, starttime = 505L, currentNice = 10,
                processBaseline = 0, processAppliedNice = 10,
                role = ForegroundPriorityLogic.Role.BG_USER, watermark = wm
            )
        )
        assertEquals(
            10,
            ForegroundPriorityLogic.newThreadBaseline(
                pid = 100, tid = 101, starttime = 510L, currentNice = 10,
                processBaseline = 0, processAppliedNice = 10,
                role = ForegroundPriorityLogic.Role.BG_USER, watermark = wm
            )
        )
        // Thread created after the watermark inherited the demote nice: remembers the main baseline 0.
        assertEquals(
            0,
            ForegroundPriorityLogic.newThreadBaseline(
                pid = 100, tid = 102, starttime = 520L, currentNice = 10,
                processBaseline = 0, processAppliedNice = 10,
                role = ForegroundPriorityLogic.Role.BG_USER, watermark = wm
            )
        )
        // Main thread always uses its current nice as baseline.
        assertEquals(
            0,
            ForegroundPriorityLogic.newThreadBaseline(
                pid = 100, tid = 100, starttime = 500L, currentNice = 0,
                processBaseline = 0, processAppliedNice = 10,
                role = ForegroundPriorityLogic.Role.BG_USER, watermark = wm
            )
        )
    }

    @Test
    fun backgroundUserDemoteEligibilityRequiresEveryCondition() {
        val uid = 10123
        assertTrue(ForegroundPriorityLogic.isBgDemoteUidRange(uid))
        assertFalse(ForegroundPriorityLogic.isBgDemoteUidRange(1000))
        assertFalse(ForegroundPriorityLogic.isBgDemoteUidRange(9999))
        assertFalse(ForegroundPriorityLogic.isBgDemoteUidRange(20000))
        assertTrue(ForegroundPriorityLogic.isIsolatedUid(99000))
        assertFalse(ForegroundPriorityLogic.isBgDemoteUidRange(99000))

        val mapped = setOf("com.music")
        assertTrue(
            ForegroundPriorityLogic.backgroundDemoteEligible(
                uid, oomScoreAdj = 201, uidPackages = mapped,
                uidHasSystemPackage = false, excludedPackages = emptySet()
            )
        )
        // oom_score_adj must be strictly above 200.
        assertFalse(
            ForegroundPriorityLogic.backgroundDemoteEligible(
                uid, oomScoreAdj = 200, uidPackages = mapped,
                uidHasSystemPackage = false, excludedPackages = emptySet()
            )
        )
        assertFalse(
            ForegroundPriorityLogic.backgroundDemoteEligible(
                uid, oomScoreAdj = -900, uidPackages = mapped,
                uidHasSystemPackage = false, excludedPackages = emptySet()
            )
        )
        // System app or shared UID with a system/updated-system app: excluded.
        assertFalse(
            ForegroundPriorityLogic.backgroundDemoteEligible(
                uid, oomScoreAdj = 500, uidPackages = mapped,
                uidHasSystemPackage = true, excludedPackages = emptySet()
            )
        )
        assertFalse(
            ForegroundPriorityLogic.backgroundDemoteEligible(
                uid, oomScoreAdj = 500, uidPackages = setOf("com.music", "com.system"),
                uidHasSystemPackage = true, excludedPackages = emptySet()
            )
        )
        // Current keyboard / accessibility / priority app: any package of the UID is excluded.
        assertFalse(
            ForegroundPriorityLogic.backgroundDemoteEligible(
                uid, oomScoreAdj = 500, uidPackages = setOf("com.music", "com.keyboard"),
                uidHasSystemPackage = false, excludedPackages = setOf("com.keyboard")
            )
        )
        assertFalse(
            ForegroundPriorityLogic.backgroundDemoteEligible(
                uid, oomScoreAdj = 500, uidPackages = setOf("com.priority.app"),
                uidHasSystemPackage = false, excludedPackages = setOf("com.priority.app")
            )
        )
        // No package for the UID or failed package lookup: never eligible.
        assertFalse(
            ForegroundPriorityLogic.backgroundDemoteEligible(
                uid, oomScoreAdj = 500, uidPackages = emptySet(),
                uidHasSystemPackage = false, excludedPackages = emptySet()
            )
        )
        assertFalse(
            ForegroundPriorityLogic.backgroundDemoteEligible(
                uid, oomScoreAdj = 500, uidPackages = mapped,
                uidHasSystemPackage = false, excludedPackages = emptySet(),
                uidLookupFailed = true
            )
        )
    }

    @Test
    fun relativeReniceIsGroupedByDeltaAndGuardedBeforeEachCommand() {
        val requests = listOf(
            ForegroundPriorityLogic.ReniceRequest(201, 10L, expectedNice = 0, targetNice = -6),
            ForegroundPriorityLogic.ReniceRequest(202, 20L, expectedNice = 0, targetNice = -6),
            ForegroundPriorityLogic.ReniceRequest(203, 30L, expectedNice = 0, targetNice = 10),
            ForegroundPriorityLogic.ReniceRequest(204, 40L, expectedNice = 5, targetNice = 10),
            // Invalid entries are ignored.
            ForegroundPriorityLogic.ReniceRequest(205, 0L, expectedNice = 0, targetNice = 5),
            ForegroundPriorityLogic.ReniceRequest(206, 50L, expectedNice = 5, targetNice = 5)
        )
        val groups = ForegroundPriorityLogic.groupReniceRequests(requests)
        assertEquals(setOf(-6, 10, 5), groups.keys)
        assertEquals(listOf(201, 202), groups[-6]!!.map { it.tid })
        assertEquals(listOf(203), groups[10]!!.map { it.tid })
        assertEquals(listOf(204), groups[5]!!.map { it.tid })

        val script = ForegroundPriorityLogic.buildGroupedReniceScript(requests)
        assertTrue(script.contains("__fp_ok()"))
        assertTrue(script.contains("/stat"))
        assertTrue(script.contains("shift 16"))
        // Exactly one renice command per distinct delta.
        assertEquals(3, Regex("renice -n ").findAll(script).count())
        assertTrue(script.contains("renice -n -6 -p \$__ids"))
        assertTrue(script.contains("renice -n 10 -p \$__ids"))
        assertTrue(script.contains("renice -n 5 -p \$__ids"))
        // Each request checks its scan-time nice and starttime immediately before renice.
        assertTrue(script.contains("__fp_ok 201 0 10"))
        assertTrue(script.contains("__fp_ok 202 0 20"))
        assertTrue(script.contains("__fp_ok 203 0 30"))
        assertTrue(script.contains("__fp_ok 204 5 40"))
        assertFalse(script.contains("__fp_ok 205"))
        assertFalse(script.contains("__fp_ok 206"))

        val ok = ForegroundPriorityLogic.parseGroupedReniceOk(
            "__FP_OK_201\nnoise\n__FP_OK_202\n__FP_OK_203\n"
        )
        assertEquals(setOf(201, 202, 203), ok)
    }

    @Test
    fun fullBackgroundScanScriptUsesOneExchangeAndParsesBgInfo() {
        val script = ForegroundPriorityLogic.buildFullScanScript(setOf(100, 200), includeUserApps = true)
        assertNotNull(script)
        assertTrue(script!!.contains("/proc/[0-9]*"))
        assertTrue(script.contains("oom_score_adj"))
        assertTrue(script.contains("Uid:"))
        assertTrue(script.contains("100000"))
        assertTrue(script.contains("printf 'B|%s|%s|%s"))
        assertNull(ForegroundPriorityLogic.buildFullScanScript(emptySet(), includeUserApps = false))

        val pStat = fakeStat(100, "com.foo", 0, starttime = 500L)
        val tStat = fakeStat(100, "RenderThread", 0, starttime = 501L)
        val full = ForegroundPriorityLogic.parseFullScan(
            "B|100|10123|450\nP|100|$pStat\nT|100|100|$pStat\nT|100|101|$tStat\n"
        )
        assertEquals(10123, full.bgInfo[100]?.uid)
        assertEquals(450, full.bgInfo[100]?.oomScoreAdj)
        assertEquals("com.foo", full.scan.procs[100]?.comm)
        assertEquals(2, full.scan.threads[100]?.size)
    }

    @Test
    fun hardwareComposerDetectionIsAnchoredAndVendorAware() {
        val hwc = listOf(
            "android.hardware.graphics.composer@2.1-service",
            "android.hardware.graphics.composer@2.4-service",
            "android.hardware.graphics.composer3-service",
            "/vendor/bin/hw/android.hardware.graphics.composer@2.4-service",
            "vendor.qti.hardware.display.composer-service",
            "vendor.mediatek.hardware.display.composer-service",
            "vendor.display.composer-service",
            "composer-service",
            "hwc",
            "hwcomposer"
        )
        for (name in hwc) {
            assertTrue("$name should be HWC", ForegroundPriorityLogic.isHwcProcessName(name))
        }
        val notHwc = listOf(
            "surfaceflinger",
            "android.hardware.audio.service",
            "android.hardware.sensors-service.multihal",
            "vendor.qti.hardware.display.allocator-service",
            "com.example.composer",
            "mycomposerapp",
            "composer.notes.app",
            ""
        )
        for (name in notHwc) {
            assertFalse("$name must not be HWC", ForegroundPriorityLogic.isHwcProcessName(name))
        }
    }

    @Test
    fun hardwareComposerOutranksBackgroundUserDemote() {
        val plan = ForegroundPriorityLogic.planTargets(
            hwcPids = setOf(300),
            hwcNice = -10,
            bgPids = setOf(300, 400),
            bgNice = 12
        )
        assertEquals(ForegroundPriorityLogic.Role.HWC, plan[300]!!.role)
        assertEquals(ForegroundPriorityLogic.Role.BG_USER, plan[400]!!.role)
        assertEquals(12, plan[400]!!.nice)
        assertEquals(-10, plan[300]!!.nice)

        val bgOnly = ForegroundPriorityLogic.planTargets(
            hwcPids = emptySet(),
            bgPids = setOf(400),
            bgNice = 50
        )
        assertEquals(19, bgOnly[400]!!.nice)
    }

    @Test
    fun hwcLookupScriptPrintsCandidatesAndParserKeepsOnlyStrictMatches() {
        assertNull(ForegroundPriorityLogic.buildPidLookupScript(null, null))
        val script = ForegroundPriorityLogic.buildPidLookupScript(null, null, includeHwc = true)
        assertNotNull(script)
        assertTrue(script!!.contains("/proc/[0-9]*"))
        assertTrue(script.contains("printf 'C|%s|%s"))

        val parsed = ForegroundPriorityLogic.parseHwcLookup(
            "C|100|android.hardware.graphics.composer@2.4-service\n" +
                "C|200|android.hardware.audio.service\n" +
                "C|300|vendor.qti.hardware.display.composer-service\n" +
                "C|bad|hwc\nnoise\n"
        )
        assertEquals(setOf(100, 300), parsed)
    }

    @Test
    fun hwcPidsAreRestoredOnlyWhenTheTierIsOffOrTheProcessIsGone() {
        val active = ForegroundPriorityLogic.planTargets(
            hwcPids = setOf(300),
            hwcNice = -10
        )
        assertEquals(emptySet<Int>(), ForegroundPriorityLogic.pidsToRestore(setOf(300), active))
        assertEquals(setOf(300), ForegroundPriorityLogic.pidsToRestore(setOf(300), emptyMap()))

        val mixed = ForegroundPriorityLogic.planTargets(
            hwcPids = setOf(300),
            bgPids = setOf(400)
        )
        assertEquals(setOf(100, 200), ForegroundPriorityLogic.pidsToRestore(setOf(100, 200, 300, 400), mixed))
    }

    @Test
    fun hwcSavedNiceIsRevalidatedBeforeRestoringAReusedPid() {
        val saved = ForegroundPriorityLogic.SavedNice(
            pid = 300,
            tid = 300,
            starttime = 123456L,
            original = 0,
            applied = -10,
            comm = "android.hardware.graphics.composer@2.4-service"
        )
        assertEquals(saved, ForegroundPriorityLogic.decodeSaved(ForegroundPriorityLogic.encodeSaved(saved)))
        // Same process identity (15-byte comm or the full cmdline name): safe to restore.
        assertTrue(ForegroundPriorityLogic.commMatches("android.hardwar", saved.comm))
        assertTrue(
            ForegroundPriorityLogic.commMatches(
                "android.hardwar",
                "android.hardware.graphics.composer@2.4-service"
            )
        )
        // The pid was reused by an unrelated process: never renice it back.
        assertFalse(ForegroundPriorityLogic.commMatches("com.other.app", saved.comm))
        assertFalse(ForegroundPriorityLogic.commMatches("surfaceflinger", saved.comm))
        // Restore only applies while the thread still has the value we wrote and the same starttime.
        assertEquals(0, ForegroundPriorityLogic.restoreNiceIfUnchanged(saved, -10, 123456L, 0))
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(saved, -8, 123456L, 0))
        assertNull(ForegroundPriorityLogic.restoreNiceIfUnchanged(saved, -10, 123457L, 0))
    }
}
