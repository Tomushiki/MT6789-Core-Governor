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
import com.example.governor.ProcSnap
import com.example.model.GameHudConfig
import com.example.model.GameNotificationMode
import com.example.model.GovernorMode
import com.example.service.GameExtrasLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameExtrasLogicTest {

    @Test
    fun allPhase1ExtrasAreOffByDefault() {
        val d = GameHudConfig()
        assertEquals(GameNotificationMode.OFF, d.notifSuppressMode)
        assertFalse(d.brightnessLockEnabled)
        assertFalse(d.brightnessKeepCurrent)
        assertEquals(70, d.brightnessLockPct)
        assertFalse(d.ramCleanOnGameStart)
        assertFalse(d.ramCleanDropCaches)
    }

    @Test
    fun brightnessPctMapsAndClampsToSystemRange() {
        assertEquals(GameExtrasLogic.brightnessPctToSystem(5), GameExtrasLogic.brightnessPctToSystem(0))
        assertEquals(13, GameExtrasLogic.brightnessPctToSystem(5))
        assertEquals(128, GameExtrasLogic.brightnessPctToSystem(50))
        assertEquals(255, GameExtrasLogic.brightnessPctToSystem(100))
        assertEquals(255, GameExtrasLogic.brightnessPctToSystem(150))
    }

    @Test
    fun headsUpRestoreHandlesSetAndUnsetOriginals() {
        assertEquals(
            "settings put global heads_up_notifications_enabled 0",
            GameExtrasLogic.buildHeadsUpDisableCommand()
        )
        assertEquals(
            "settings put global heads_up_notifications_enabled '1'",
            GameExtrasLogic.buildHeadsUpRestoreCommand("1\n")
        )
        assertEquals(
            "settings delete global heads_up_notifications_enabled",
            GameExtrasLogic.buildHeadsUpRestoreCommand("null\n")
        )
        assertEquals(
            "settings delete global heads_up_notifications_enabled",
            GameExtrasLogic.buildHeadsUpRestoreCommand(null)
        )
    }

    @Test
    fun brightnessApplyAndRestoreCommandsHandleValuesAndSentinels() {
        assertEquals(
            "settings put system screen_brightness_mode 0; settings put system screen_brightness 180",
            GameExtrasLogic.buildBrightnessApplyCommand(180)
        )
        assertEquals(
            "settings put system screen_brightness '120'; settings put system screen_brightness_mode '1'",
            GameExtrasLogic.buildBrightnessRestoreCommand("1", "120")
        )
        assertEquals(
            "settings delete system screen_brightness; settings delete system screen_brightness_mode",
            GameExtrasLogic.buildBrightnessRestoreCommand("null", "None")
        )
    }

    @Test
    fun activeConfiguredGameRequiresRunningInteractiveGameModeAndConfiguredPackage() {
        val games = setOf("com.game.alpha")
        assertEquals(
            "com.game.alpha",
            GameExtrasLogic.selectActiveConfiguredGame(
                isRunning = true,
                interactive = true,
                activeMode = GovernorMode.GAME,
                foregroundPkg = "com.game.alpha",
                gamePackages = games
            )
        )
        assertNull(
            GameExtrasLogic.selectActiveConfiguredGame(
                isRunning = false,
                interactive = true,
                activeMode = GovernorMode.GAME,
                foregroundPkg = "com.game.alpha",
                gamePackages = games
            )
        )
        assertNull(
            GameExtrasLogic.selectActiveConfiguredGame(
                isRunning = true,
                interactive = false,
                activeMode = GovernorMode.GAME,
                foregroundPkg = "com.game.alpha",
                gamePackages = games
            )
        )
        assertNull(
            GameExtrasLogic.selectActiveConfiguredGame(
                isRunning = true,
                interactive = true,
                activeMode = GovernorMode.NORMAL,
                foregroundPkg = "com.game.alpha",
                gamePackages = games
            )
        )
        assertNull(
            GameExtrasLogic.selectActiveConfiguredGame(
                isRunning = true,
                interactive = true,
                activeMode = GovernorMode.GAME,
                foregroundPkg = "com.android.chrome",
                gamePackages = games
            )
        )
    }

    @Test
    fun oneShotRamCleanRunsOncePerLaunchAcrossScreenOffAndSystemDialogs() {
        val game = "com.game.alpha"
        // 1. Game launches -> trigger clean
        val d1 = GameExtrasLogic.nextLaunchCleanState(
            cleanedForLaunchPkg = null,
            activeLaunchPkg = null,
            isRunning = true,
            activeGamePkg = game,
            foregroundPkg = game,
            ramCleanEnabled = true
        )
        assertEquals(game, d1.shouldCleanPkg)
        assertEquals(game, d1.nextCleanedLaunchPkg)
        assertEquals(game, d1.nextActiveLaunchPkg)

        // 2. Subsequent tick in same game -> never runs again
        val d2 = GameExtrasLogic.nextLaunchCleanState(
            cleanedForLaunchPkg = d1.nextCleanedLaunchPkg,
            activeLaunchPkg = d1.nextActiveLaunchPkg,
            isRunning = true,
            activeGamePkg = game,
            foregroundPkg = game,
            ramCleanEnabled = true
        )
        assertNull(d2.shouldCleanPkg)

        // 3. Screen turns off while still in game -> keeps launch marker
        val d3 = GameExtrasLogic.nextLaunchCleanState(
            cleanedForLaunchPkg = d2.nextCleanedLaunchPkg,
            activeLaunchPkg = d2.nextActiveLaunchPkg,
            isRunning = true,
            activeGamePkg = null,
            foregroundPkg = game,
            ramCleanEnabled = true
        )
        assertNull(d3.shouldCleanPkg)
        assertEquals(game, d3.nextCleanedLaunchPkg)

        // 4. Brief SystemUI shade / permission dialog -> keeps launch marker
        val d4 = GameExtrasLogic.nextLaunchCleanState(
            cleanedForLaunchPkg = d3.nextCleanedLaunchPkg,
            activeLaunchPkg = d3.nextActiveLaunchPkg,
            isRunning = true,
            activeGamePkg = null,
            foregroundPkg = "com.android.systemui",
            ramCleanEnabled = true
        )
        assertEquals(game, d4.nextCleanedLaunchPkg)

        // 5. Screen back on in same game -> still does NOT re-clean
        val d5 = GameExtrasLogic.nextLaunchCleanState(
            cleanedForLaunchPkg = d4.nextCleanedLaunchPkg,
            activeLaunchPkg = d4.nextActiveLaunchPkg,
            isRunning = true,
            activeGamePkg = game,
            foregroundPkg = game,
            ramCleanEnabled = true
        )
        assertNull(d5.shouldCleanPkg)

        // 6. User switches away to launcher -> resets launch marker
        val d6 = GameExtrasLogic.nextLaunchCleanState(
            cleanedForLaunchPkg = d5.nextCleanedLaunchPkg,
            activeLaunchPkg = d5.nextActiveLaunchPkg,
            isRunning = true,
            activeGamePkg = null,
            foregroundPkg = "com.android.launcher3",
            ramCleanEnabled = true
        )
        assertNull(d6.nextCleanedLaunchPkg)
        assertNull(d6.nextActiveLaunchPkg)

        // 7. Re-launching the game cleans once again
        val d7 = GameExtrasLogic.nextLaunchCleanState(
            cleanedForLaunchPkg = d6.nextCleanedLaunchPkg,
            activeLaunchPkg = d6.nextActiveLaunchPkg,
            isRunning = true,
            activeGamePkg = game,
            foregroundPkg = game,
            ramCleanEnabled = true
        )
        assertEquals(game, d7.shouldCleanPkg)
    }

    @Test
    fun parsesMeminfoAndActiveMediaPackagesAndFiltersProtectedTargets() {
        val probe = """
            101 1000 45000 system_server
            202 10123 320000 com.game.alpha
            203 10124 85000 com.aistudio.coregovernor.mt6789
            204 10125 95000 com.spotify.music
            205 10126 110000 com.favorite.messenger
            206 10127 70000 com.android.systemui
            207 10128 140000 com.heavy.browser
            208 10129 60000 com.small.notes
            209 10130 50000 com.persistent.oem
            ${GameExtrasLogic.MEM_MARK}
            MemTotal:        8192000 kB
            MemFree:          300000 kB
            MemAvailable:    2048000 kB
            ${GameExtrasLogic.MEDIA_MARK}
              package=com.spotify.music active=true
            ${GameExtrasLogic.AUDIO_MARK}
              source:com.spotify.music pack:com.podcast.player callingPackage:com.spotify.music
        """.trimIndent()

        val afterMem = """
            ${GameExtrasLogic.MEM_MARK}
            MemTotal:        8192000 kB
            MemFree:          500000 kB
            MemAvailable:    2304000 kB
        """.trimIndent()

        val beforeKb = GameExtrasLogic.parseMemAvailableKb(probe)
        val afterKb = GameExtrasLogic.parseMemAvailableKb(afterMem)
        assertEquals(2048000L, beforeKb)
        assertEquals(250, GameExtrasLogic.computeFreedMb(beforeKb, afterKb))

        val mediaPkgs = GameExtrasLogic.parseActiveMediaPackages(probe)
        assertTrue("com.spotify.music" in mediaPkgs)
        assertTrue("com.podcast.player" in mediaPkgs)

        val grouped = AppControlLogic.groupByPackage(
            listOf(
                ProcSnap(101, 1000, "system_server", 45000, 0),
                ProcSnap(202, 10123, "com.game.alpha", 320000, 0),
                ProcSnap(203, 10124, "com.aistudio.coregovernor.mt6789", 85000, 0),
                ProcSnap(204, 10125, "com.spotify.music", 95000, 0),
                ProcSnap(205, 10126, "com.favorite.messenger", 110000, 0),
                ProcSnap(206, 10127, "com.android.systemui", 70000, 0),
                ProcSnap(207, 10128, "com.heavy.browser", 140000, 0),
                ProcSnap(208, 10129, "com.small.notes", 60000, 0),
                ProcSnap(209, 10130, "com.persistent.oem", 50000, 0)
            )
        )

        val targets = GameExtrasLogic.selectRamCleanTargets(
            pkgs = grouped,
            protectedPkgs = setOf("com.favorite.messenger"),
            musicPkgs = mediaPkgs,
            persistentPkgs = setOf("com.persistent.oem"),
            gamePkg = "com.game.alpha",
            foregroundPkg = "com.game.alpha",
            selfPkg = "com.aistudio.coregovernor.mt6789"
        )

        assertEquals(listOf("com.heavy.browser", "com.small.notes"), targets)

        val cmd = GameExtrasLogic.buildRamCleanKillCommand(targets, dropCaches = true)
        assertTrue(cmd.contains("am kill --user current 'com.heavy.browser'"))
        assertTrue(cmd.contains("am kill --user current 'com.small.notes'"))
        assertTrue(cmd.contains("drop_caches"))
        assertFalse(cmd.contains("com.spotify.music"))
        assertFalse(cmd.contains("com.game.alpha"))
        assertFalse(cmd.contains("com.favorite.messenger"))
    }
}
