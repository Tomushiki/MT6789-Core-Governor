package com.example

import com.example.governor.ForegroundPriorityLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundPriorityTest {
    private fun fakeStat(pid: Int, comm: String, nice: Int): String {
        val fields = MutableList(50) { "0" }
        fields[0] = "S"
        fields[16] = nice.toString()
        return "$pid ($comm) " + fields.joinToString(" ")
    }

    @Test
    fun niceValuesAreClampedAndModerate() {
        assertEquals(-6, ForegroundPriorityLogic.DEFAULT_FG_NICE)
        assertEquals(10, ForegroundPriorityLogic.DEFAULT_HOG_NICE)
        assertEquals(-10, ForegroundPriorityLogic.clampFgNice(-20))
        assertEquals(-1, ForegroundPriorityLogic.clampFgNice(0))
        assertEquals(1, ForegroundPriorityLogic.clampHogNice(-5))
        assertEquals(19, ForegroundPriorityLogic.clampHogNice(50))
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
    fun launcherInBackgroundKeepsItsPriority() {
        val before = ForegroundPriorityLogic.planTargets(
            fgPids = setOf(200),
            launcherPids = setOf(100),
            hogPids = setOf(100, 300),
            fgNice = -6,
            hogNice = 10
        )
        assertEquals(ForegroundPriorityLogic.Role.LAUNCHER, before[100]!!.role)
        assertEquals(-6, before[100]!!.nice)
        assertEquals(ForegroundPriorityLogic.Role.HOG, before[300]!!.role)
        assertEquals(10, before[300]!!.nice)
        assertEquals(ForegroundPriorityLogic.Role.FOREGROUND, before[200]!!.role)

        // The foreground app goes away / changes to 400: the launcher (100) still keeps -6, never the hog +10.
        val after = ForegroundPriorityLogic.planTargets(
            fgPids = setOf(400),
            launcherPids = setOf(100),
            hogPids = setOf(100, 300),
            fgNice = -6,
            hogNice = 10
        )
        assertEquals(ForegroundPriorityLogic.Role.LAUNCHER, after[100]!!.role)
        assertEquals(-6, after[100]!!.nice)
        assertFalse(after.containsKey(200))

        // Launcher is also the foreground app: one pid entry, handled once with the foreground nice.
        val both = ForegroundPriorityLogic.planTargets(
            fgPids = setOf(100),
            launcherPids = setOf(100),
            hogPids = emptySet(),
            fgNice = -5,
            hogNice = 10
        )
        assertEquals(1, both.size)
        assertEquals(ForegroundPriorityLogic.Role.LAUNCHER, both[100]!!.role)
        assertEquals(-5, both[100]!!.nice)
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
    fun statParsingExtractsCommAndNice() {
        val stat = fakeStat(1234, "my (app)", -6)
        assertEquals("my (app)", ForegroundPriorityLogic.processNameFromStat(stat))
        assertEquals(-6, ForegroundPriorityLogic.niceFromStat(stat))

        val pStat = fakeStat(1234, "com.example.app", 0)
        val tStat = fakeStat(1234, "RenderThread", -6)
        val scan = ForegroundPriorityLogic.parseThreadScan(
            "P|1234|$pStat\nT|1234|1234|$pStat\nT|1234|1235|$tStat\r\n"
        )
        assertEquals("com.example.app", scan.procs[1234]?.comm)
        assertEquals(2, scan.threads[1234]?.size)
        assertEquals(-6, scan.threads[1234]?.first { it.tid == 1235 }?.nice)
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
        // /proc/<pid>/comm is 15 chars; both the head and the tail pattern must be in the pre-filter.
        assertTrue(script!!.contains(pkg.take(15) + "*"))
        assertTrue(script.contains("*" + pkg.takeLast(15)))
        // The candidate is confirmed against cmdline and returned as L|pid for the package and package:*
        assertTrue(script.contains("p/cmdline"))
        assertTrue(script.contains("printf 'L|%s"))
        assertTrue(script.contains(pkg + ":*"))

        val roles = ForegroundPriorityLogic.parsePidLookup("L|400\nFG|500\nL|600\n")
        assertTrue(400 in roles.second && 600 in roles.second)
        assertEquals(setOf(500), roles.first)
    }

    @Test
    fun savedNiceRoundTripsAndThreadScriptHandlesEmptyList() {
        val saved = ForegroundPriorityLogic.SavedNice(100, 101, 0, "com.foo:home")
        assertEquals(saved, ForegroundPriorityLogic.decodeSaved(ForegroundPriorityLogic.encodeSaved(saved)))
        assertNull(ForegroundPriorityLogic.decodeSaved("broken"))
        assertNull(ForegroundPriorityLogic.buildThreadScanScript(emptySet()))
        val scanScript = ForegroundPriorityLogic.buildThreadScanScript(setOf(123, 456))
        assertNotNull(scanScript)
        assertTrue(scanScript!!.contains("for p in 123 456"))
    }

    @Test
    fun hardwareComposerNiceIsClampedAndNeverUsesTheBottomValue() {
        assertEquals(-10, ForegroundPriorityLogic.DEFAULT_HWC_NICE)
        assertEquals(-15, ForegroundPriorityLogic.MIN_HWC_NICE)
        assertEquals(-1, ForegroundPriorityLogic.MAX_HWC_NICE)
        assertEquals(-15, ForegroundPriorityLogic.clampHwcNice(-20))
        assertEquals(-15, ForegroundPriorityLogic.clampHwcNice(-15))
        assertEquals(-10, ForegroundPriorityLogic.clampHwcNice(-10))
        assertEquals(-1, ForegroundPriorityLogic.clampHwcNice(0))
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
    fun hardwareComposerOutranksForegroundLauncherAndHogButStaysOutOfHogs() {
        val plan = ForegroundPriorityLogic.planTargets(
            fgPids = setOf(100),
            launcherPids = setOf(100, 150),
            hogPids = setOf(100, 200),
            fgNice = -6,
            hogNice = 10,
            hwcPids = setOf(100, 300),
            hwcNice = -12
        )
        assertEquals(ForegroundPriorityLogic.Role.HWC, plan[100]!!.role)
        assertEquals(-12, plan[100]!!.nice)
        assertEquals(ForegroundPriorityLogic.Role.HWC, plan[300]!!.role)
        assertEquals(-12, plan[300]!!.nice)
        assertEquals(ForegroundPriorityLogic.Role.LAUNCHER, plan[150]!!.role)
        assertEquals(ForegroundPriorityLogic.Role.HOG, plan[200]!!.role)

        // The same pid listed as a hog and as HWC is only ever planned once, as HWC.
        assertEquals(1, plan.keys.count { it == 100 })
        assertTrue(plan[100]!!.nice < plan[200]!!.nice)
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
            fgPids = emptySet(),
            launcherPids = emptySet(),
            hogPids = emptySet(),
            fgNice = -6,
            hogNice = 10,
            hwcPids = setOf(300),
            hwcNice = -10
        )
        assertEquals(emptySet<Int>(), ForegroundPriorityLogic.pidsToRestore(setOf(300), active))
        assertEquals(setOf(300), ForegroundPriorityLogic.pidsToRestore(setOf(300), emptyMap()))

        val mixed = ForegroundPriorityLogic.planTargets(
            fgPids = setOf(100),
            launcherPids = emptySet(),
            hogPids = emptySet(),
            fgNice = -6,
            hogNice = 10,
            hwcPids = setOf(300)
        )
        assertEquals(setOf(200), ForegroundPriorityLogic.pidsToRestore(setOf(100, 200, 300), mixed))
    }

    @Test
    fun hwcSavedNiceIsRevalidatedBeforeRestoringAReusedPid() {
        val saved = ForegroundPriorityLogic.SavedNice(300, 300, 0, "android.hardwar")
        assertEquals(saved, ForegroundPriorityLogic.decodeSaved(ForegroundPriorityLogic.encodeSaved(saved)))
        // Same process identity (15-byte comm or the full cmdline name): safe to restore.
        assertTrue(ForegroundPriorityLogic.commMatches("android.hardwar", saved.comm))
        // A 15-byte comm still matches the full Composer service name.
        assertTrue(
            ForegroundPriorityLogic.commMatches(
                "android.hardwar",
                "android.hardware.graphics.composer@2.4-service"
            )
        )
        // The pid was reused by an unrelated process: never renice it back.
        assertFalse(ForegroundPriorityLogic.commMatches("com.other.app", saved.comm))
        assertFalse(ForegroundPriorityLogic.commMatches("surfaceflinger", saved.comm))
    }
}
