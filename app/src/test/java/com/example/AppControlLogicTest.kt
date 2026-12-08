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

package com.example

import com.example.governor.AppControlLogic
import com.example.governor.AppControlSettings
import com.example.governor.AppRule
import com.example.governor.BgMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppControlLogicTest {

    private val psOutput = """
        PID   UID      RSS ARGS
        900   system   30000 system_server
        1234  u0_a225  150000 com.whatsapp
        1250  u0_a225  40000 com.whatsapp:service
        2000  u0_a300  80000 com.example.game
        2100  root     1200 [kworker/0:1]
        ===MEM===
        MemTotal:        5800000 kB
        MemFree:          200000 kB
        MemAvailable:    1500000 kB
    """.trimIndent()

    @Test
    fun snapshotGroupsProcessesPerAppPackage() {
        val procs = AppControlLogic.parseSnapshot(psOutput)
        // The header, the kernel thread and the memory lines are not processes.
        assertEquals(4, procs.size)
        val grouped = AppControlLogic.groupByPackage(procs)
        // System uids are not apps.
        assertEquals(setOf("com.whatsapp", "com.example.game"), grouped.keys)
        val wa = grouped.getValue("com.whatsapp")
        assertEquals(listOf(1234, 1250), wa.pids)
        assertEquals(setOf(1234), wa.mainPids)
        assertEquals(10225, wa.uid)
        assertEquals(190000L, wa.rssKb)
    }

    @Test
    fun alarmWakeupsAreParsedAndAddedAcrossUsers() {
        val out = """
              u0a225:com.whatsapp +1s61ms running, 3 wakeups:
              1000:android +5s running, 12 wakeups:
              u10a225:com.whatsapp +100ms running, 2 wakeups:
              u0a300:com.example.game +0ms running, 1 wakeup:
            random noise line
        """.trimIndent()
        val m = AppControlLogic.parseAlarmWakeups(out)
        assertEquals(5, m["com.whatsapp"])
        assertEquals(12, m["android"])
        assertEquals(1, m["com.example.game"])
        assertEquals(3, m.size)
    }

    @Test
    fun counterDeltaHandlesFirstReadingAndReset() {
        assertEquals(0, AppControlLogic.counterDelta(null, 40))
        assertEquals(3, AppControlLogic.counterDelta(10, 13))
        assertEquals(0, AppControlLogic.counterDelta(10, 10))
        // The counter went down (reboot): count from zero.
        assertEquals(4, AppControlLogic.counterDelta(10, 4))
    }

    @Test
    fun budgetIsUsedUpOnTheLastAllowedWakeup() {
        assertFalse(AppControlLogic.budgetUsedUp(5, 0)) // 0 = unlimited
        assertFalse(AppControlLogic.budgetUsedUp(2, 3))
        assertTrue(AppControlLogic.budgetUsedUp(3, 3))
        assertTrue(AppControlLogic.budgetUsedUp(9, 3))
    }

    @Test
    fun windowExpiresAfterItsLength() {
        val start = 1_000_000L
        assertFalse(AppControlLogic.windowExpired(start + 59 * 60_000L, start, 60))
        assertTrue(AppControlLogic.windowExpired(start + 60 * 60_000L, start, 60))
    }

    @Test
    fun thawSlotsMatchTheWakeLimit() {
        val start = 5_000_000L
        var secondsThawed = 0
        for (s in 0 until 3600) {
            if (AppControlLogic.inThawSlot("com.example.chat", start + s * 1000L, start, 60, 4, 20)) secondsThawed++
        }
        // 4 slots of 20 s each, give or take the offset rounding.
        assertTrue("thawed $secondsThawed s", secondsThawed in 76..84)
        // No limit means never thawed.
        for (s in 0 until 3600 step 7) {
            assertFalse(AppControlLogic.inThawSlot("com.example.chat", start + s * 1000L, start, 60, 0, 20))
        }
    }

    @Test
    fun differentAppsGetDifferentWakeOffsets() {
        val start = 0L
        fun firstThaw(pkg: String): Long {
            for (s in 0 until 900) {
                if (AppControlLogic.inThawSlot(pkg, s * 1000L, start, 60, 4, 20)) return s.toLong()
            }
            return -1L
        }
        val a = firstThaw("com.example.one")
        val b = firstThaw("com.example.two.longer.name")
        assertTrue(a >= 0 && b >= 0)
        assertTrue(a != b)
    }

    @Test
    fun memoryVictimsAreTheBiggestUntilEnoughIsFreed() {
        val cands = listOf(
            AppControlLogic.Candidate("small", 100 * 1024L),
            AppControlLogic.Candidate("big", 500 * 1024L),
            AppControlLogic.Candidate("mid", 300 * 1024L)
        )
        assertEquals(listOf("big", "mid"), AppControlLogic.pickMemoryVictims(cands, 700f))
        assertEquals(listOf("big"), AppControlLogic.pickMemoryVictims(cands, 100f))
        assertEquals(listOf("big", "mid"), AppControlLogic.pickMemoryVictims(cands, 5000f, maxKills = 2))
        assertTrue(AppControlLogic.pickMemoryVictims(cands, 0f).isEmpty())
    }

    @Test
    fun memoryNeedReachesTheTarget() {
        // 6000 MB total, target 15% = 900 MB, 400 MB available -> 500 MB needed.
        assertEquals(500f, AppControlLogic.memoryNeedMb(6000f, 400f), 0.01f)
        assertEquals(0f, AppControlLogic.memoryNeedMb(6000f, 1500f), 0.01f)
    }

    @Test
    fun freezeScriptUsesCgroupWithSignalFallback() {
        val s = AppControlLogic.buildFreezeScript(listOf(AppControlLogic.FreezeTarget(1234, 10225)))
        assertTrue(s.contains("/sys/fs/cgroup/uid_10225/pid_1234/cgroup.freeze"))
        assertTrue(s.contains("echo 1 >"))
        assertTrue(s.contains("kill -STOP 1234"))
        assertEquals("true", AppControlLogic.buildFreezeScript(emptyList()))
    }

    @Test
    fun freezeScriptFreezesBinderFirstAndSkipsBusyApps() {
        val s = AppControlLogic.buildFreezeScript(
            listOf(AppControlLogic.FreezeTarget(1234, 10225)), AppControlLogic.BINDER_HELPER_PATH
        )
        assertTrue(s.indexOf("cgbinder f 1234") in 0 until s.indexOf("echo 1 >"))
        assertTrue(s.contains("-ne ${AppControlLogic.BINDER_BUSY}"))
        assertTrue(s.contains("kill -STOP 1234")) // plain fallback when the helper cannot run
    }

    @Test
    fun binderFreezeResultIsCounted() {
        val t = AppControlLogic.parseBinderFreezeResult("cgb0\ncgb0\ncgb11\nnoise\ncgb1\n")
        assertEquals(Triple(2, 1, 1), t)
    }

    @Test
    fun thawScriptThawsProcessBeforeBinder() {
        val s = AppControlLogic.buildThawScript(listOf(AppControlLogic.FreezeTarget(77, 10001)))
        assertTrue(s.indexOf("kill -CONT 77") < s.indexOf("cgbinder t 77"))
    }

    @Test
    fun thawScriptUndoesBothMethods() {
        val s = AppControlLogic.buildThawScript(listOf(AppControlLogic.FreezeTarget(77, 10001)))
        assertTrue(s.contains("echo 0 >"))
        assertTrue(s.contains("kill -CONT 77"))
    }

    @Test
    fun oomScriptWritesOnlyWhereItDiffers() {
        val s = AppControlLogic.buildOomScript(listOf(10 to -800, 11 to -400))
        assertTrue(s.contains("/proc/10/oom_score_adj"))
        assertTrue(s.contains("-800"))
        assertTrue(s.contains("/proc/11/oom_score_adj"))
        assertTrue(s.contains("||")) // compare first, write only if different
    }

    @Test
    fun forceStopSkipsInvalidNames() {
        val s = AppControlLogic.buildForceStopScript(listOf("com.good.app", "bad name; rm -rf /", "nodots"))
        assertTrue(s.contains("am force-stop 'com.good.app'"))
        assertFalse(s.contains("rm -rf"))
        assertFalse(s.contains("nodots"))
    }

    @Test
    fun priorityMapsToKillRank() {
        assertEquals(-800, AppControlLogic.adjFor(AppControlLogic.PRIORITY_FAVORITE))
        assertEquals(-400, AppControlLogic.adjFor(AppControlLogic.PRIORITY_PREFERRED))
        assertEquals(0, AppControlLogic.adjFor(AppControlLogic.PRIORITY_NONE))
    }

    @Test
    fun normalizeDropsInertRulesAndClampsValues() {
        val s = AppControlSettings(
            enabled = true,
            rules = mapOf(
                "com.inert.app" to AppRule("com.inert.app"),
                "com.fav.app" to AppRule("com.fav.app", priority = 9, maxWakes = 500),
                "com.stop.app" to AppRule("com.stop.app", BgMode.STOP, maxWakes = 5),
                "not a package" to AppRule("not a package", BgMode.FREEZE)
            ),
            windowMin = 1,
            thawSec = 9999
        )
        val n = AppControlLogic.normalize(s)
        assertEquals(setOf("com.fav.app", "com.stop.app"), n.rules.keys)
        assertEquals(AppControlLogic.PRIORITY_FAVORITE, n.rules.getValue("com.fav.app").priority)
        assertEquals(AppControlLogic.MAX_WAKES, n.rules.getValue("com.fav.app").maxWakes)
        // Stop has no wake limit.
        assertEquals(0, n.rules.getValue("com.stop.app").maxWakes)
        assertEquals(10, n.windowMin)
        assertEquals(120, n.thawSec)
    }

    @Test
    fun providersTheShadeAndLauncherUseAreNeverFrozenWithScreenOn() {
        for (pkg in listOf(
            "com.android.systemui", "com.google.android.googlequicksearchbox", "com.google.android.as",
            "com.google.android.apps.turbo", "com.google.android.webview", "com.google.android.apps.nexuslauncher",
            "com.android.launcher3", "com.google.android.ext.services"
        )) {
            assertFalse(pkg, AppControlLogic.isScreenOnSafeToFreeze(pkg))
        }
        assertTrue(AppControlLogic.isScreenOnSafeToFreeze("com.netease.newspike"))
    }

    @Test
    fun screenOnFreezeBlocked_blocksSystemImageAppsAndListedPackages() {
        // a never-updated system image app is blocked even when it is not on the fixed list
        assertTrue(AppControlLogic.screenOnFreezeBlocked("com.example.somesystemthing", true))
        // a listed package is blocked even when it is not flagged as a system image app
        assertTrue(AppControlLogic.screenOnFreezeBlocked("com.android.systemui", false))
        // an ordinary app, or an updated system app such as YouTube, may still be frozen
        assertFalse(AppControlLogic.screenOnFreezeBlocked("com.netease.newspike", false))
    }

    @Test
    fun priorityAppsKeepFreezeButNeverStop() {
        val s = AppControlSettings(
            enabled = true,
            rules = mapOf(
                "com.fav.game" to AppRule("com.fav.game", BgMode.FREEZE, priority = AppControlLogic.PRIORITY_FAVORITE, maxWakes = 3),
                "com.pref.chat" to AppRule("com.pref.chat", BgMode.STOP, priority = AppControlLogic.PRIORITY_PREFERRED, maxWakes = 4)
            )
        )
        val n = AppControlLogic.normalize(s)
        val game = n.rules.getValue("com.fav.game")
        assertEquals(BgMode.FREEZE, game.mode)
        assertEquals(AppControlLogic.PRIORITY_FAVORITE, game.priority)
        assertEquals(3, game.maxWakes)
        // Stop would contradict "never stopped": a priority app set to Stop becomes Keep.
        val chat = n.rules.getValue("com.pref.chat")
        assertEquals(BgMode.KEEP, chat.mode)
        assertEquals(AppControlLogic.PRIORITY_PREFERRED, chat.priority)
    }

    // ---- v5.2.3 binder guard

    private val binderLog = """
        proc 4321
        context binder
          thread 4330: l 00 need_return 0 tr 0
            outgoing transaction 90001: 0000000000000000 from 4321:4330 to 7777:0 code 2 flags 10 pri 0:120 r1
          thread 4331: l 00 need_return 0 tr 0
            outgoing transaction 90002: 0000000000000000 from 4321:4331 to 8888:8890 code 5 flags 11 pri 0:120 r1
          thread 4332: l 00 need_return 0 tr 0
            outgoing transaction 90003: 0000000000000000 from 4321:4332 to 9999:0 code 1 flags 10 pri 0:120 r1
          pending async transaction 90004: 0000000000000000 from 1:2 to 7777:0 code 3 flags 11 pri 0:120 r1
    """.trimIndent()

    @Test
    fun binderBlockedFindsSyncCallsToFrozenProcesses() {
        assertEquals(setOf(7777), AppControlLogic.parseBinderBlocked(binderLog, setOf(7777, 8888)))
    }

    @Test
    fun binderBlockedIgnoresOneWayCallsAndOtherProcesses() {
        assertEquals(emptySet<Int>(), AppControlLogic.parseBinderBlocked(binderLog, setOf(8888)))
        assertEquals(emptySet<Int>(), AppControlLogic.parseBinderBlocked(binderLog, setOf(1234)))
        assertEquals(emptySet<Int>(), AppControlLogic.parseBinderBlocked(binderLog, emptySet()))
        assertEquals(emptySet<Int>(), AppControlLogic.parseBinderBlocked("", setOf(7777)))
    }

    @Test
    fun binderHoldGrowsWithEachRepeat() {
        assertTrue(AppControlLogic.binderHoldMs(1) < AppControlLogic.binderHoldMs(2))
        assertTrue(AppControlLogic.binderHoldMs(2) < AppControlLogic.binderHoldMs(3))
        assertEquals(AppControlLogic.binderHoldMs(3), AppControlLogic.binderHoldMs(9))
    }
}
