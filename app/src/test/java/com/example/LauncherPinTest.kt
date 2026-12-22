package com.example

import com.example.governor.LauncherPinLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherPinTest {
    @Test
    fun maskBuildingUsesExistingCoresAndCpu0ToCpu7Only() {
        val all8 = (0..7).toList()
        assertEquals(setOf(0, 1, 4, 7), LauncherPinLogic.effectiveCores(setOf(0, 1, 4, 7, 8), all8))
        assertEquals(setOf(0, 1), LauncherPinLogic.effectiveCores(setOf(0, 1, 7), listOf(0, 1, 2, 3)))
        assertEquals(emptySet<Int>(), LauncherPinLogic.effectiveCores(emptySet(), all8))
        assertEquals("93", LauncherPinLogic.buildMaskHex(setOf(0, 1, 4, 7), all8))
        assertEquals("3", LauncherPinLogic.buildMaskHex(setOf(0, 1, 6), listOf(0, 1, 2, 3)))
        assertNull(LauncherPinLogic.buildMaskHex(emptySet(), all8))
        assertNull(LauncherPinLogic.buildMaskHex(setOf(7), listOf(0, 1, 2, 3)))
        assertEquals("3f", LauncherPinLogic.allCoresMaskHex((0..5).toList()))
        assertEquals("0-2,6-7", LauncherPinLogic.formatCpuList(setOf(7, 0, 1, 2, 6)))
        assertEquals(setOf(0, 1, 2, 6, 7), LauncherPinLogic.parseCpuList("0-2,6-7"))
        assertEquals("", LauncherPinLogic.formatCpuList(emptySet()))
    }

    @Test
    fun processMatchingCoversPackageAndSecondaryProcessesOnly() {
        val pkg = "com.sec.android.app.launcher"
        assertTrue(LauncherPinLogic.matchesLauncherCmdline(pkg, pkg))
        assertTrue(LauncherPinLogic.matchesLauncherCmdline("$pkg:home", pkg))
        assertFalse(LauncherPinLogic.matchesLauncherCmdline("${pkg}2", pkg))
        assertFalse(LauncherPinLogic.matchesLauncherCmdline("", pkg))
        assertTrue(LauncherPinLogic.matchesLauncherCmdline("com.other:proc", "com.other", "com.other:proc"))

        assertTrue(LauncherPinLogic.commMatchesLauncher("com.sec.android", pkg))
        assertTrue(LauncherPinLogic.commMatchesLauncher("id.app.launcher", pkg))
        assertTrue(LauncherPinLogic.commMatchesLauncher("com.foo:tool", "com.foo"))
        assertFalse(LauncherPinLogic.commMatchesLauncher("com.other", pkg))
        assertFalse(LauncherPinLogic.commMatchesLauncher("", pkg))
    }

    @Test
    fun applyScriptOnlyRunsTasksetWhenAffinityDiffersOrForced() {
        val lookup = LauncherPinLogic.buildApplyScript("com.foo", null, "93", "0,1,4,7", force = false)
        assertNotNull(lookup)
        assertTrue(lookup!!.contains("printf 'L|%s"))
        assertTrue(lookup.contains("taskset -ap 93"))
        assertTrue(lookup.contains("[ \"\$list\" = \"0,1,4,7\" ] || need=1"))
        assertTrue(lookup.contains("if [ \"\$need\" = 1 ]"))
        assertTrue(lookup.contains("printf 'A|%s|%s|%s"))

        val forced = LauncherPinLogic.buildApplyScript("com.foo", null, "93", "0,1,4,7", force = true)
        assertNotNull(forced)
        assertTrue(forced!!.contains("need=1;"))
        assertFalse(forced.contains("[ \"\$list\" = \"0,1,4,7\" ]"))

        assertNull(LauncherPinLogic.buildApplyScript("com.foo; rm -rf /", null, "93", "0,1", true))
        assertNull(LauncherPinLogic.buildApplyScript("com.foo", null, "not-hex", "0,1", true))
        assertNull(LauncherPinLogic.buildApplyScript("com.foo", null, "93", "", true))
    }

    @Test
    fun applyParsingAndEvaluationDetectSuccessRefusalAndKernelOverride() {
        val ok = LauncherPinLogic.parseApplyOutput(
            "P|100|com.foo\nS|100|0|\nA|100|100|0-1\nA|100|101|0-1\nP|200|com.foo:home\nA|200|200|0-1\n"
        )
        val okOut = LauncherPinLogic.evaluateApply(ok, setOf(0, 1), "com.foo")
        assertEquals(setOf(100, 200), okOut.goodPids)
        assertEquals("", okOut.failure)
        assertEquals(2, okOut.processes.size)
        assertEquals(3, okOut.threadCount)
        assertTrue(okOut.tasksetRan)
        assertEquals(listOf(setOf(0, 1)), okOut.actualCpuLists)

        val refused = LauncherPinLogic.evaluateApply(
            LauncherPinLogic.parseApplyOutput(
                "P|100|com.foo\nS|100|1|taskset: failed: Invalid argument\nA|100|100|0-7\n"
            ),
            setOf(0, 1),
            "com.foo"
        )
        assertTrue(refused.goodPids.isEmpty())
        assertTrue(refused.failure.contains("kernel refused CPUs 0-1 for pid 100"))
        assertTrue(refused.failure.contains("Invalid argument"))
        assertTrue(refused.tasksetRan)
        assertEquals(listOf(setOf(0, 1, 2, 3, 4, 5, 6, 7)), refused.actualCpuLists)

        val kept = LauncherPinLogic.evaluateApply(
            LauncherPinLogic.parseApplyOutput("P|200|com.foo:home\nS|200|0|\nA|200|200|0-7\n"),
            setOf(0, 1),
            "com.foo"
        )
        assertTrue(kept.goodPids.isEmpty())
        assertTrue(kept.failure.contains("kernel kept CPUs 0-7 for pid 200"))

        val none = LauncherPinLogic.evaluateApply(LauncherPinLogic.parseApplyOutput("noise\n"), setOf(0), "com.foo")
        assertTrue(none.failure.contains("No running process"))
        assertFalse(none.tasksetRan)
    }

    @Test
    fun releaseScriptReleasesOnlyPidsStillRunningTheSameProcess() {
        val script = LauncherPinLogic.buildReleaseScript(
            mapOf(123 to "com.foo", 7 to "com.foo:home", -1 to "com.foo", 9 to "bad;rm"),
            "ff"
        )
        assertNotNull(script)
        assertTrue(script!!.contains("/proc/123/cmdline"))
        assertTrue(script.contains("[ \"\$cur\" = 'com.foo' ]"))
        assertTrue(script.contains("taskset -ap ff 123"))
        assertTrue(script.contains("taskset -ap ff 7"))
        assertFalse(script.contains("/proc/-1"))
        assertFalse(script.contains("bad;rm"))
        assertNull(LauncherPinLogic.buildReleaseScript(emptyMap(), "ff"))
        assertNull(LauncherPinLogic.buildReleaseScript(mapOf(123 to "com.foo"), "zz"))
        assertNull(LauncherPinLogic.buildReleaseScript(mapOf(123 to "com.foo; rm"), "ff"))

        val current = LauncherPinLogic.buildReleaseCurrentScript("com.foo", null, "ff")
        assertNotNull(current)
        assertTrue(current!!.contains("printf 'L|%s"))
        assertTrue(current.contains("taskset -ap ff"))

        val parsed = LauncherPinLogic.parseReleaseOutput("R|10|0|\nR|11|1|denied\nR|x|0|\n")
        assertEquals(setOf(10), parsed.releasedPids)
        assertEquals(setOf(11), parsed.failedPids)
        assertEquals(123 to "com.foo:home", LauncherPinLogic.parsePinnedEntry("123:com.foo:home"))
        assertNull(LauncherPinLogic.parsePinnedEntry("0:com.foo"))
        assertNull(LauncherPinLogic.parsePinnedEntry("5:bad;rm"))
    }

    @Test
    fun schedulerAppliesOnWakeHomeAndLauncherChangeAndVerifiesSparingly() {
        val s = LauncherPinLogic.Scheduler()
        val mask = "3|0-1|0,1"
        assertNull(s.step(0L, enabled = false, screenOn = true, foregroundPackage = "com.foo", launcherPackage = "com.foo", maskKey = mask, failed = false))
        val wake = s.step(1000L, enabled = true, screenOn = true, foregroundPackage = "com.foo", launcherPackage = "com.foo", maskKey = mask, failed = false)
        assertEquals(LauncherPinLogic.Action(true, LauncherPinLogic.ActionReason.WAKE), wake)
        assertNull(s.step(1500L, true, true, "com.foo", "com.foo", mask, false))
        val delayed = s.step(2000L, true, true, "com.foo", "com.foo", mask, false)
        assertEquals(LauncherPinLogic.Action(true, LauncherPinLogic.ActionReason.REAPPLY_DELAY), delayed)
        assertNull(s.step(2001L, true, true, "com.foo", "com.foo", mask, false))
        val verify = s.step(7000L, true, true, "com.foo", "com.foo", mask, false)
        assertEquals(LauncherPinLogic.Action(false, LauncherPinLogic.ActionReason.VERIFY), verify)
        assertNull(s.step(7001L, true, true, "com.foo", "com.foo", mask, false))

        // Leave home, then return: immediate re-apply plus the ~1 s pass.
        assertNull(s.step(8000L, true, true, "com.other", "com.foo", mask, false))
        val home = s.step(8100L, true, true, "com.foo", "com.foo", mask, false)
        assertEquals(LauncherPinLogic.Action(true, LauncherPinLogic.ActionReason.HOME_TRANSITION), home)
        assertNull(s.step(9000L, true, true, "com.foo", "com.foo", mask, false))
        val homeAgain = s.step(9100L, true, true, "com.foo", "com.foo", mask, false)
        assertEquals(LauncherPinLogic.Action(true, LauncherPinLogic.ActionReason.REAPPLY_DELAY), homeAgain)

        // Chip changes apply immediately, and a launcher change releases/re-pins the new package.
        val chips = s.step(9200L, true, true, "com.foo", "com.foo", "f|0-3|0-3", false)
        assertEquals(LauncherPinLogic.Action(true, LauncherPinLogic.ActionReason.CONFIG_CHANGE), chips)
        val changed = s.step(9300L, true, true, "com.other", "com.bar", "f|0-3|0-3", false)
        assertEquals(LauncherPinLogic.Action(true, LauncherPinLogic.ActionReason.LAUNCHER_CHANGE), changed)

        // Failed kernel refusal is not retried on the verify tick or the delayed pass.
        val f = LauncherPinLogic.Scheduler()
        assertEquals(LauncherPinLogic.Action(true, LauncherPinLogic.ActionReason.WAKE), f.step(1000L, true, true, "com.foo", "com.foo", mask, false))
        assertNull(f.step(2000L, true, true, "com.foo", "com.foo", mask, failed = true))
        assertNull(f.step(7000L, true, true, "com.foo", "com.foo", mask, failed = true))
        assertNull(f.step(12000L, true, true, "com.foo", "com.foo", mask, failed = true))
        assertNull(f.step(13000L, true, false, "com.foo", "com.foo", mask, failed = true))
    }

    @Test
    fun schedulerResetsOnScreenOffAndNoMaskOrUnknownLauncherDoesNotPin() {
        val s = LauncherPinLogic.Scheduler()
        val mask = "3|0-1|0,1"
        assertEquals(LauncherPinLogic.Action(true, LauncherPinLogic.ActionReason.WAKE), s.step(1000L, true, true, "com.foo", "com.foo", mask, false))
        // Screen off: no action even if a re-apply/verify was due.
        assertNull(s.step(2000L, true, false, "com.foo", "com.foo", mask, false))
        // Wake again starts a fresh run.
        assertEquals(LauncherPinLogic.Action(true, LauncherPinLogic.ActionReason.WAKE), s.step(3000L, true, true, "com.foo", "com.foo", mask, false))

        val noMask = LauncherPinLogic.Scheduler()
        assertNull(noMask.step(1000L, true, true, "com.foo", "com.foo", "", false))
        assertNull(noMask.step(9000L, true, true, "com.foo", "com.foo", "", false))
        val unknown = LauncherPinLogic.Scheduler()
        assertNull(unknown.step(1000L, true, true, "com.foo", "", mask, false))
        assertNull(unknown.step(9000L, true, true, "com.foo", "", mask, false))
    }

    /** mksh reads `|` in a trim pattern as "or", so `#L|` left the prefix on the PID. */
    @org.junit.Test
    fun pidPrefixStripIsSafeForMksh() {
        val script = com.example.governor.LauncherPinLogic.buildApplyScript(
            "com.android.launcher3", "com.android.launcher3", "c0", "6-7", true
        )!!
        org.junit.Assert.assertFalse(script.contains("#L|"))
    }
}
