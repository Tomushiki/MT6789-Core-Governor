package com.example

import com.example.governor.DexFilter
import com.example.governor.DexGroup
import com.example.governor.DexOptLogic
import com.example.governor.DexOptLogic.DexLine
import com.example.governor.DexOptLogic.DexOptPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DexOptLogicTest {
    private val pkg = "com.example.game"

    private fun cmds(p: DexOptPrefs) = DexOptLogic.stepsFor(pkg, p).map { it.command }

    @Test
    fun providerIdsAreUniqueAndCatalogIsBig() {
        val ids = DexOptLogic.PROVIDERS.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.size >= 16)
        assertTrue(DexOptLogic.PROVIDERS.any { it.group == DexGroup.REASON })
    }

    @Test
    fun compileUsesFilterAndForce() {
        val p = DexOptPrefs(providerId = "compile", filterArg = "speed", force = true)
        assertEquals(listOf("cmd package compile -m speed -f $pkg"), cmds(p))
        assertEquals(listOf("cmd package compile -m speed $pkg"), cmds(p.copy(force = false)))
    }

    @Test
    fun secondaryDexAndReasonCommands() {
        assertEquals(
            listOf("cmd package compile --secondary-dex -m verify -f $pkg"),
            cmds(DexOptPrefs(providerId = "compile_secondary", filterArg = "verify"))
        )
        assertEquals(
            listOf("cmd package compile -r bg-dexopt -f $pkg"),
            cmds(DexOptPrefs(providerId = "reason_bg-dexopt"))
        )
        assertEquals(
            listOf("cmd package compile -r first-boot $pkg"),
            cmds(DexOptPrefs(providerId = "reason_first-boot", force = false))
        )
    }

    @Test
    fun everyProviderBuildsAtLeastOneFatalStep() {
        for (prov in DexOptLogic.PROVIDERS) {
            val steps = DexOptLogic.stepsFor(pkg, DexOptPrefs(providerId = prov.id))
            assertTrue(prov.id, steps.any { it.fatal })
            assertTrue(prov.id, steps.all { it.command.contains(pkg) })
        }
    }

    @Test
    fun profileGuidedDumpsThenCompiles() {
        val s = DexOptLogic.stepsFor(pkg, DexOptPrefs(providerId = "profile_guided"))
        assertEquals("cmd package dump-profiles $pkg", s[0].command)
        assertFalse(s[0].fatal)
        assertEquals("cmd package compile -m speed-profile -f $pkg", s[1].command)
        assertTrue(s[1].fatal)
    }

    @Test
    fun deleteFirstAndLayoutsOnlyWhereTheyApply() {
        val p = DexOptPrefs(providerId = "compile", deleteFirst = true, compileLayouts = true)
        val c = cmds(p)
        assertEquals("cmd package delete-dexopt $pkg", c.first())
        assertEquals("cmd package compile-layouts $pkg", c.last())
        assertFalse(DexOptLogic.stepsFor(pkg, p).first().fatal)
        assertFalse(DexOptLogic.stepsFor(pkg, p).last().fatal)
        // a reset must never get a delete in front of it
        assertEquals(
            listOf("cmd package compile --reset $pkg"),
            cmds(DexOptPrefs(providerId = "reset", deleteFirst = true, compileLayouts = true))
        )
    }

    @Test
    fun badPackageNamesNeverReachTheShell() {
        for (bad in listOf("", "a", "com.x; rm -rf /", "com.x y", "com.x\$(id)", "..", "com..x;", "1com.x", "com.x`id`")) {
            assertFalse(bad, DexOptLogic.isValidPackage(bad))
        }
        assertTrue(DexOptLogic.isValidPackage("com.google.android.apps.maps"))
        assertTrue(DexOptLogic.isValidPackage("com.tencent.ig_2"))
        var threw = false
        try { DexOptLogic.stepsFor("com.x; id", DexOptPrefs()) } catch (e: IllegalArgumentException) { threw = true }
        assertTrue(threw)
    }

    @Test
    fun availabilityFollowsSdkAndHelpText() {
        val a14 = DexOptLogic.availableProviders(34, null).map { it.id }
        assertTrue("bg_job" in a14)
        assertFalse("force_dex_opt" in a14)
        val a13 = DexOptLogic.availableProviders(33, null).map { it.id }
        assertFalse("bg_job" in a13)
        assertTrue("force_dex_opt" in a13)
        val help = "compile [-m MODE | -r REASON] [-f] [--secondary-dex] [--reset]\ndump-profiles\n"
        val ids = DexOptLogic.availableProviders(34, help).map { it.id }
        assertTrue("compile" in ids && "compile_secondary" in ids && "profile_guided" in ids && "reset" in ids)
        assertFalse("bg_job" in ids)       // help text does not mention bg-dexopt-job
        assertFalse("delete_only" in ids)  // nor delete-dexopt
        // a blank help text means "could not read it": fall back to the SDK only
        assertEquals(a14, DexOptLogic.availableProviders(34, "  ").map { it.id })
    }

    @Test
    fun filtersFollowSdk() {
        assertTrue(DexFilter.QUICKEN in DexOptLogic.filtersFor(30))
        assertFalse(DexFilter.QUICKEN in DexOptLogic.filtersFor(34))
        assertTrue(DexFilter.SPEED_PROFILE in DexOptLogic.filtersFor(24))
        assertEquals(DexFilter.SPEED, DexFilter.fromArg("speed"))
        assertNull(DexFilter.fromArg("nope"))
    }

    @Test
    fun sanitizeFixesGoneChoices() {
        val avail = setOf("compile", "reset")
        val p = DexOptPrefs(providerId = "bg_job", filterArg = "quicken")
        val s = DexOptLogic.sanitize(p, 34, avail)
        assertEquals("compile", s.providerId)
        assertEquals("speed-profile", s.filterArg)
        val keep = DexOptLogic.sanitize(DexOptPrefs(providerId = "reset", filterArg = "speed"), 34, avail)
        assertEquals("reset", keep.providerId)
        assertEquals("speed", keep.filterArg)
    }

    @Test
    fun scriptContainsStepsAndMarkers() {
        val steps = DexOptLogic.stepsFor(pkg, DexOptPrefs(providerId = "compile", filterArg = "speed"))
        val sc = DexOptLogic.scriptFor(pkg, steps)
        assertTrue(sc.contains("PKG=$pkg;"))
        assertTrue(sc.contains("cmd package compile -m speed -f $pkg; r=\$?"))
        for (m in listOf("@INFO", "@P ", "@END", "@OUT", "@DONE")) assertTrue(m, sc.contains(m))
        assertTrue(sc.contains("work > \"\$OUT\" 2>&1 & cpid=\$!"))
    }

    @Test
    fun cancelScriptKillsDex2oat() {
        assertTrue(DexOptLogic.cancelScript("compile").contains("pidof dex2oat64"))
        assertFalse(DexOptLogic.cancelScript("compile").contains("bg-dexopt-job"))
        assertTrue(DexOptLogic.cancelScript("bg_job").contains("bg-dexopt-job --cancel"))
    }

    @Test
    fun parsesMarkerLines() {
        assertEquals(DexLine.Info(1000, 400, 12), DexOptLogic.parseLine("@INFO 1000 400 12"))
        assertEquals(DexLine.Progress(55, 1234), DexOptLogic.parseLine("@P 55 1234"))
        assertEquals(DexLine.End(90), DexOptLogic.parseLine("@END 90"))
        assertEquals(DexLine.Done(1), DexOptLogic.parseLine("@DONE 1"))
        assertEquals(DexLine.Out("Success"), DexOptLogic.parseLine("@OUT Success"))
        assertEquals(DexLine.Out(""), DexOptLogic.parseLine("@OUT"))
        assertEquals(DexLine.Progress(0, 0), DexOptLogic.parseLine("@P x y"))
        assertNull(DexOptLogic.parseLine("Success"))
        assertNull(DexOptLogic.parseLine("@WHAT 1"))
    }

    @Test
    fun expectedSizeUsesDexThenApkThenLearnedRatio() {
        val dex = 10L * 1024 * 1024
        assertEquals((dex * 3.0).toLong(), DexOptLogic.expectedOutputBytes(dex, 0, DexFilter.SPEED, null))
        assertEquals((dex * 2.0).toLong(), DexOptLogic.expectedOutputBytes(dex, 0, DexFilter.SPEED, 2.0))
        // no dex size known: 30% of the APK is the guess
        assertEquals((100_000_000L * 0.3 * DexFilter.VERIFY.sizeFactor).toLong(),
            DexOptLogic.expectedOutputBytes(0, 100_000_000L, DexFilter.VERIFY, null))
        assertEquals(0L, DexOptLogic.expectedOutputBytes(0, 0, DexFilter.SPEED, null))
        // a silly learned ratio is ignored
        assertEquals((dex * 3.0).toLong(), DexOptLogic.expectedOutputBytes(dex, 0, DexFilter.SPEED, 0.0))
    }

    @Test
    fun progressNeverClaimsDoneEarly() {
        assertEquals(-1f, DexOptLogic.progressFraction(10, 0, false), 0f)
        assertEquals(0f, DexOptLogic.progressFraction(0, 100, false), 0f)
        assertEquals(0.485f, DexOptLogic.progressFraction(50, 100, false), 0.0001f)
        assertEquals(0.97f, DexOptLogic.progressFraction(500, 100, false), 0.0001f)
        assertEquals(0f, DexOptLogic.progressFraction(-5, 100, false), 0f)
        assertEquals(1f, DexOptLogic.progressFraction(0, 0, true), 0f)
    }

    @Test
    fun overallCountsFinishedAndCurrent() {
        assertEquals(0f, DexOptLogic.overallFraction(0, 0, 0.5f), 0f)
        assertEquals(0.5f, DexOptLogic.overallFraction(1, 4, 1f), 0.0001f)
        assertEquals(0.25f, DexOptLogic.overallFraction(1, 4, -1f), 0.0001f)
        assertEquals(1f, DexOptLogic.overallFraction(4, 4, 0f), 0f)
        assertEquals(1f, DexOptLogic.overallFraction(9, 4, 2f), 0f)
    }

    @Test
    fun learnedRatioBlendsAndRejectsNoise() {
        val dex = 8L * 1024 * 1024
        assertEquals(2.0, DexOptLogic.learnedRatio(16 * 1024, dex, null)!!, 0.0001)
        assertEquals(2.5, DexOptLogic.learnedRatio(24 * 1024, dex, 2.0)!!, 0.0001)
        assertEquals(2.0, DexOptLogic.learnedRatio(0, dex, 2.0)!!, 0.0)           // nothing written
        assertEquals(2.0, DexOptLogic.learnedRatio(16 * 1024, 1000, 2.0)!!, 0.0)   // tiny dex: not trusted
        assertNull(DexOptLogic.learnedRatio(16 * 1024, 1000, null))
        assertEquals(2.0, DexOptLogic.learnedRatio(10_000_000, dex, 2.0)!!, 0.0)   // absurd ratio
    }

    @Test
    fun formatsSmallValues() {
        assertEquals("512 B", DexOptLogic.fmtBytes(512))
        assertEquals("0:00", DexOptLogic.fmtDuration(-5))
        assertEquals("1:05", DexOptLogic.fmtDuration(65_000))
        assertEquals("12:00", DexOptLogic.fmtDuration(720_000))
    }

    @Test
    fun previewCommandNeverThrowsAndShowsPlaceholder() {
        // 7.6.0 crashed the card on expand: the preview passed "<package>" into stepsFor, which rejects it.
        for (p in DexOptLogic.PROVIDERS) {
            val prefs = DexOptPrefs(providerId = p.id, deleteFirst = true, compileLayouts = true)
            val line = DexOptLogic.previewCommand("<package>", prefs)
            assertTrue(p.id, line.contains("<package>"))
            assertFalse(p.id, line.contains("pkg.placeholder"))
        }
        assertEquals(
            "cmd package compile -m speed-profile -f <package>",
            DexOptLogic.previewCommand("<package>", DexOptPrefs())
        )
        // a real package name is shown as given; a bad label falls back to the placeholder
        assertTrue(DexOptLogic.previewCommand("com.example.app", DexOptPrefs()).endsWith("com.example.app"))
        assertTrue(DexOptLogic.previewCommand("a b; rm -rf /", DexOptPrefs()).endsWith("<package>"))
    }
}
