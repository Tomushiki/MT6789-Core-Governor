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

package com.example.service

import com.example.governor.AppControlLogic
import com.example.governor.ProcessMonitor
import com.example.governor.ProtectionCommands
import com.example.model.GovernorMode
import kotlin.math.roundToInt

/**
 * Pure logic, command builders, and parsers for Phase 1 Game-mode extras
 * (notification suppression, brightness lock, and one-shot RAM clean on game launch).
 * Kept free of Android framework and shell dependencies so unit tests can verify every branch.
 */
object GameExtrasLogic {
    const val BRIGHTNESS_MIN_PCT = 5
    const val BRIGHTNESS_MAX_PCT = 100
    const val BRIGHTNESS_SYS_MIN = 1
    const val BRIGHTNESS_SYS_MAX = 255
    const val MAX_RAM_KILL_TARGETS = 80

    const val HEADS_UP_SETTING = "heads_up_notifications_enabled"
    const val BRIGHTNESS_MODE_SETTING = "screen_brightness_mode"
    const val BRIGHTNESS_VAL_SETTING = "screen_brightness"

    const val MEM_MARK = ProcessMonitor.MEM_MARK
    const val MEDIA_MARK = "===MEDIA==="
    const val AUDIO_MARK = "===AUDIO==="

    const val RAM_PROBE_COMMAND =
        "ps -A -o PID,UID,RSS,ARGS 2>/dev/null; " +
            "echo '$MEM_MARK'; head -n 4 /proc/meminfo 2>/dev/null; " +
            "echo '$MEDIA_MARK'; dumpsys media_session 2>/dev/null | grep -E 'package=' | head -n 40; " +
            "echo '$AUDIO_MARK'; dumpsys audio 2>/dev/null | grep -E 'AudioFocus|callingPackage|pkg:|pack:' | head -n 40; true"

    private val MEM_AVAILABLE_RE = Regex("""^MemAvailable:\s*(\d+)\s*kB""", RegexOption.IGNORE_CASE)
    private val MEDIA_PKG_RE = Regex("""(?:package|callingPackage|pkg|pack)\s*[:=]\s*([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)""")

    /** System UI / permission dialogs shouldn't make a brief overlay count as closing the game. */
    private val TRANSIENT_SYSTEM_PKGS = setOf(
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller"
    )

    data class LaunchCleanDecision(
        val shouldCleanPkg: String?,
        val nextCleanedLaunchPkg: String?,
        val nextActiveLaunchPkg: String?
    )

    fun clampBrightnessPct(pct: Int): Int = pct.coerceIn(BRIGHTNESS_MIN_PCT, BRIGHTNESS_MAX_PCT)

    fun brightnessPctToSystem(pct: Int): Int {
        val clamped = clampBrightnessPct(pct)
        return ((clamped / 100f) * BRIGHTNESS_SYS_MAX).roundToInt().coerceIn(BRIGHTNESS_SYS_MIN, BRIGHTNESS_SYS_MAX)
    }

    /** Normalizes `settings get` output ("null", "None", blank -> Kotlin null). */
    fun parseSettingValue(raw: String?): String? = ProtectionCommands.parseOriginalSetting(raw)

    fun parseIntSetting(raw: String?): Int? = parseSettingValue(raw)?.toIntOrNull()

    fun buildHeadsUpDisableCommand(): String = "settings put global $HEADS_UP_SETTING 0"

    fun buildHeadsUpRestoreCommand(originalRaw: String?): String {
        val orig = parseSettingValue(originalRaw)
        return if (orig == null) {
            "settings delete global $HEADS_UP_SETTING"
        } else {
            "settings put global $HEADS_UP_SETTING ${ProtectionCommands.shellQuote(orig)}"
        }
    }

    fun buildBrightnessApplyCommand(level: Int): String {
        val safeLevel = level.coerceIn(BRIGHTNESS_SYS_MIN, BRIGHTNESS_SYS_MAX)
        return "settings put system $BRIGHTNESS_MODE_SETTING 0; settings put system $BRIGHTNESS_VAL_SETTING $safeLevel"
    }

    fun buildBrightnessRestoreCommand(origModeRaw: String?, origValRaw: String?): String {
        val parts = ArrayList<String>(2)
        if (origValRaw != null) {
            val v = parseSettingValue(origValRaw)
            parts += if (v == null) {
                "settings delete system $BRIGHTNESS_VAL_SETTING"
            } else {
                "settings put system $BRIGHTNESS_VAL_SETTING ${ProtectionCommands.shellQuote(v)}"
            }
        }
        if (origModeRaw != null) {
            val m = parseSettingValue(origModeRaw)
            parts += if (m == null) {
                "settings delete system $BRIGHTNESS_MODE_SETTING"
            } else {
                "settings put system $BRIGHTNESS_MODE_SETTING ${ProtectionCommands.shellQuote(m)}"
            }
        }
        return if (parts.isEmpty()) "true" else parts.joinToString("; ")
    }

    /**
     * Returns the configured game package when it is actively in the foreground in Game mode with screen on,
     * or null otherwise.
     */
    fun selectActiveConfiguredGame(
        isRunning: Boolean,
        interactive: Boolean,
        activeMode: GovernorMode,
        foregroundPkg: String,
        gamePackages: Set<String>
    ): String? {
        if (!isRunning || !interactive || activeMode != GovernorMode.GAME) return null
        val fg = foregroundPkg.trim()
        if (fg.isEmpty() || fg !in gamePackages) return null
        return fg
    }

    /**
     * Ensures one-shot RAM cleaning runs at most once per game launch:
     * - Screen off/on or transient system dialogs while in the same game keep the cleaned marker.
     * - Switching away to a different real app (or stopping the governor) clears the launch marker so
     *   a future launch of the game can clean once again.
     */
    fun nextLaunchCleanState(
        cleanedForLaunchPkg: String?,
        activeLaunchPkg: String?,
        isRunning: Boolean,
        activeGamePkg: String?,
        foregroundPkg: String,
        ramCleanEnabled: Boolean
    ): LaunchCleanDecision {
        if (!isRunning) {
            return LaunchCleanDecision(
                shouldCleanPkg = null,
                nextCleanedLaunchPkg = null,
                nextActiveLaunchPkg = null
            )
        }
        if (activeGamePkg != null) {
            val alreadyCleaned = cleanedForLaunchPkg == activeGamePkg
            val shouldClean = if (ramCleanEnabled && !alreadyCleaned) activeGamePkg else null
            val nextCleaned = if (shouldClean != null || alreadyCleaned) activeGamePkg else null
            return LaunchCleanDecision(
                shouldCleanPkg = shouldClean,
                nextCleanedLaunchPkg = nextCleaned,
                nextActiveLaunchPkg = activeGamePkg
            )
        }
        val fg = foregroundPkg.trim()
        val keepSession = fg.isEmpty() || fg in TRANSIENT_SYSTEM_PKGS || fg == activeLaunchPkg
        return if (keepSession) {
            LaunchCleanDecision(
                shouldCleanPkg = null,
                nextCleanedLaunchPkg = cleanedForLaunchPkg,
                nextActiveLaunchPkg = activeLaunchPkg
            )
        } else {
            LaunchCleanDecision(
                shouldCleanPkg = null,
                nextCleanedLaunchPkg = null,
                nextActiveLaunchPkg = null
            )
        }
    }

    fun parseMemAvailableKb(output: String): Long? {
        val memIdx = output.indexOf(MEM_MARK)
        val scan = if (memIdx >= 0) output.substring(memIdx + MEM_MARK.length) else output
        for (line in scan.lineSequence()) {
            val m = MEM_AVAILABLE_RE.find(line.trim()) ?: continue
            val kb = m.groupValues[1].toLongOrNull() ?: continue
            if (kb >= 0L) return kb
        }
        return null
    }

    fun computeFreedMb(beforeAvailKb: Long?, afterAvailKb: Long?): Int {
        if (beforeAvailKb == null || afterAvailKb == null || afterAvailKb <= beforeAvailKb) return 0
        return ((afterAvailKb - beforeAvailKb) / 1024f).roundToInt().coerceAtLeast(0)
    }

    fun parseActiveMediaPackages(probeOutput: String): Set<String> {
        val mediaIdx = probeOutput.indexOf(MEDIA_MARK)
        val audioIdx = probeOutput.indexOf(AUDIO_MARK)
        val slice = when {
            mediaIdx >= 0 -> probeOutput.substring(mediaIdx)
            audioIdx >= 0 -> probeOutput.substring(audioIdx)
            else -> probeOutput
        }
        val pkgs = HashSet<String>()
        for (line in slice.lineSequence()) {
            for (m in MEDIA_PKG_RE.findAll(line)) {
                val pkg = m.groupValues[1].trim()
                if (AppControlLogic.isValidPackage(pkg)) pkgs.add(pkg)
            }
        }
        return pkgs
    }

    fun selectRamCleanTargets(
        pkgs: Map<String, AppControlLogic.PkgProcs>,
        protectedPkgs: Set<String>,
        musicPkgs: Set<String>,
        persistentPkgs: Set<String>,
        gamePkg: String,
        foregroundPkg: String,
        selfPkg: String
    ): List<String> {
        return pkgs.values
            .asSequence()
            .filter { p ->
                val pkg = p.pkg
                ProcessMonitor.isAppUid(p.uid) &&
                    AppControlLogic.isValidPackage(pkg) &&
                    pkg != gamePkg &&
                    pkg != foregroundPkg &&
                    pkg != selfPkg &&
                    pkg !in protectedPkgs &&
                    pkg !in musicPkgs &&
                    pkg !in persistentPkgs &&
                    ProcessMonitor.protectedReason(pkg, p.uid, protectedPkgs) == null &&
                    AppControlLogic.isScreenOnSafeToFreeze(pkg)
            }
            .sortedByDescending { it.rssKb }
            .take(MAX_RAM_KILL_TARGETS)
            .map { it.pkg }
            .toList()
    }

    fun buildRamCleanKillCommand(targets: List<String>, dropCaches: Boolean): String {
        val sb = StringBuilder()
        for (pkg in targets) {
            if (!AppControlLogic.isValidPackage(pkg)) continue
            val q = ProtectionCommands.shellQuote(pkg)
            sb.append("(am kill --user current ").append(q)
                .append(" 2>/dev/null || am kill ").append(q)
                .append(" 2>/dev/null); ")
        }
        if (dropCaches) {
            sb.append("sync; echo 3 > /proc/sys/vm/drop_caches 2>/dev/null; ")
        }
        if (targets.isNotEmpty() || dropCaches) {
            sb.append("sleep 0.15; ")
        }
        sb.append("echo '").append(MEM_MARK).append("'; head -n 4 /proc/meminfo 2>/dev/null; true")
        return sb.toString()
    }
}
