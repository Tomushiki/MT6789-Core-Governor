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

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import com.example.R
import com.example.data.LocaleHelper
import com.example.governor.AppControlLogic
import com.example.governor.AppControlStore
import com.example.governor.GovernorEngine
import com.example.governor.ProtectedPackages
import com.example.model.GameHudConfig
import com.example.model.GameNotificationMode
import com.example.model.GovernorMode
import com.example.model.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Not tied to the service: restores on stop/crash/boot must finish even if serviceScope is cancelled. */
private val extrasIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Shared across instances and BootReceiver so stale restores and active transitions never race. */
private val extrasLock = Mutex()

/**
 * v5.1.0 Phase 1 Game-mode extras:
 * 1. Notification suppression (Off / Do Not Disturb / Block heads-up only via root).
 * 2. Brightness lock (manual mode + chosen % or keep-current level, WRITE_SETTINGS or root fallback).
 * 3. One-shot RAM clean on configured game launch (protects game, self, foreground, music, priority/system).
 *
 * Reuses the engine's existing config and telemetry flows (zero polling loops, zero per-frame work).
 * Every system modification persists its original value to SharedPreferences and is restored on game exit,
 * screen-off, governor stop, crash recovery, and reboot.
 */
class GameExtrasController(
    context: Context,
    private val engine: GovernorEngine,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenInteractive = MutableStateFlow(true)
    private var job: Job? = null

    private var activeLaunchPkg: String? = null
    private var cleanedLaunchPkg: String? = null

    private var brightnessObserverRegistered = false
    @Volatile private var lastBrightnessSelfWriteRt = 0L

    private val brightnessObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (!activeBrightnessWanted) return
            val nowRt = SystemClock.elapsedRealtime()
            if (nowRt - lastBrightnessSelfWriteRt < 250L) return
            extrasIoScope.launch {
                extrasLock.withLock {
                    enforceBrightnessLockIfEngagedLocked(appContext)
                }
            }
        }
    }

    @Volatile private var activeBrightnessWanted = false
    @Volatile private var lastWanted: DesiredExtrasState = DesiredExtrasState()
    private var loggedMissingDndAccess = false

    private data class ExtrasInput(
        val hud: GameHudConfig,
        val isRunning: Boolean,
        val activeMode: GovernorMode,
        val fgPkg: String,
        val gamePackages: Set<String>,
        val interactive: Boolean
    )

    private data class DesiredExtrasState(
        val activeGamePkg: String? = null,
        val wantDnd: Boolean = false,
        val wantHeadsUpBlock: Boolean = false,
        val wantBrightnessLock: Boolean = false,
        val keepCurrentBrightness: Boolean = false,
        val brightnessPct: Int = 70
    )

    fun start() {
        if (job?.isActive == true) return
        activeLaunchPkg = null
        cleanedLaunchPkg = null
        lastWanted = DesiredExtrasState()
        activeBrightnessWanted = false
        loggedMissingDndAccess = false

        // Restore any system settings left modified if the app/service crashed in a previous run.
        extrasIoScope.launch {
            extrasLock.withLock {
                if (!desiredAnyEngaged() && hasPendingRestore(appContext)) {
                    restoreStaleLocked(appContext) { lvl, tag, msg -> engine.log(lvl, tag, msg) }
                }
            }
        }

        job = scope.launch(Dispatchers.Main.immediate) {
            combine(
                engine.config.map { it.gameHud }.distinctUntilChanged(),
                engine.telemetry.map { Triple(it.isRunning, it.activeMode, it.foregroundPackage) }.distinctUntilChanged(),
                engine.config.map { it.gamePackages }.distinctUntilChanged(),
                screenInteractive
            ) { hud, tel, gamePkgs, interactive ->
                ExtrasInput(
                    hud = hud,
                    isRunning = tel.first,
                    activeMode = tel.second,
                    fgPkg = tel.third,
                    gamePackages = gamePkgs,
                    interactive = interactive
                )
            }
                .distinctUntilChanged()
                .collect { input ->
                    handleInput(input)
                }
        }
    }

    fun setScreenInteractive(interactive: Boolean) {
        screenInteractive.value = interactive
    }

    fun stop() {
        job?.cancel()
        job = null
        activeLaunchPkg = null
        cleanedLaunchPkg = null
        activeBrightnessWanted = false
        lastWanted = DesiredExtrasState()
        loggedMissingDndAccess = false
        setBrightnessObserver(false)
        extrasIoScope.launch {
            extrasLock.withLock {
                syncSystemExtrasLocked(DesiredExtrasState())
            }
        }
    }

    private fun desiredAnyEngaged(): Boolean {
        val w = lastWanted
        return w.wantDnd || w.wantHeadsUpBlock || w.wantBrightnessLock
    }

    private fun handleInput(input: ExtrasInput) {
        val activeGamePkg = GameExtrasLogic.selectActiveConfiguredGame(
            isRunning = input.isRunning,
            interactive = input.interactive,
            activeMode = input.activeMode,
            foregroundPkg = input.fgPkg,
            gamePackages = input.gamePackages
        )

        val desired = if (activeGamePkg != null) {
            DesiredExtrasState(
                activeGamePkg = activeGamePkg,
                wantDnd = input.hud.notifSuppressMode == GameNotificationMode.DND,
                wantHeadsUpBlock = input.hud.notifSuppressMode == GameNotificationMode.HEADS_UP_ONLY,
                wantBrightnessLock = input.hud.brightnessLockEnabled,
                keepCurrentBrightness = input.hud.brightnessKeepCurrent,
                brightnessPct = GameExtrasLogic.clampBrightnessPct(input.hud.brightnessLockPct)
            )
        } else {
            DesiredExtrasState()
        }

        if (!desired.wantDnd) loggedMissingDndAccess = false
        activeBrightnessWanted = desired.wantBrightnessLock
        setBrightnessObserver(desired.wantBrightnessLock)

        if (desired != lastWanted) {
            lastWanted = desired
            extrasIoScope.launch {
                extrasLock.withLock {
                    syncSystemExtrasLocked(desired)
                }
            }
        }

        val launchDecision = GameExtrasLogic.nextLaunchCleanState(
            cleanedForLaunchPkg = cleanedLaunchPkg,
            activeLaunchPkg = activeLaunchPkg,
            isRunning = input.isRunning,
            activeGamePkg = activeGamePkg,
            foregroundPkg = input.fgPkg,
            ramCleanEnabled = input.hud.ramCleanOnGameStart
        )
        cleanedLaunchPkg = launchDecision.nextCleanedLaunchPkg
        activeLaunchPkg = launchDecision.nextActiveLaunchPkg

        val cleanGamePkg = launchDecision.shouldCleanPkg
        if (cleanGamePkg != null) {
            val dropCaches = input.hud.ramCleanDropCaches
            val fgSnapshot = input.fgPkg.ifBlank { cleanGamePkg }
            extrasIoScope.launch {
                runOneShotRamClean(
                    gamePkg = cleanGamePkg,
                    fgPkg = fgSnapshot,
                    dropCaches = dropCaches
                )
            }
        }
    }

    fun triggerManualRamClean() {
        val snap = engine.telemetry.value
        val cfg = engine.config.value
        val activeGame = GameExtrasLogic.selectActiveConfiguredGame(
            isRunning = snap.isRunning,
            interactive = screenInteractive.value,
            activeMode = snap.activeMode,
            foregroundPkg = snap.foregroundPackage,
            gamePackages = cfg.gamePackages
        )
        val targetGamePkg = activeGame ?: snap.foregroundPackage
        val fgPkg = snap.foregroundPackage.ifBlank { targetGamePkg }
        val dropCaches = cfg.gameHud.ramCleanDropCaches
        extrasIoScope.launch {
            runOneShotRamClean(
                gamePkg = targetGamePkg,
                fgPkg = fgPkg,
                dropCaches = dropCaches
            )
        }
    }

    private fun setBrightnessObserver(enable: Boolean) {
        if (enable == brightnessObserverRegistered) return
        val cr = appContext.contentResolver
        if (enable) {
            try {
                cr.registerContentObserver(
                    Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS),
                    false,
                    brightnessObserver
                )
                cr.registerContentObserver(
                    Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE),
                    false,
                    brightnessObserver
                )
                brightnessObserverRegistered = true
            } catch (_: Throwable) {
                brightnessObserverRegistered = false
            }
        } else {
            try {
                cr.unregisterContentObserver(brightnessObserver)
            } catch (_: Throwable) {
            }
            brightnessObserverRegistered = false
        }
    }

    private suspend fun syncSystemExtrasLocked(desired: DesiredExtrasState) {
        syncDndLocked(desired.wantDnd)
        syncHeadsUpLocked(desired.wantHeadsUpBlock)
        syncBrightnessLocked(
            want = desired.wantBrightnessLock,
            keepCurrent = desired.keepCurrentBrightness,
            pct = desired.brightnessPct
        )
    }

    private fun syncDndLocked(want: Boolean) {
        val prefs = prefs(appContext)
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val hasSaved = prefs.contains(KEY_DND_ORIG_FILTER)

        if (!want) {
            if (hasSaved) {
                restoreDndLocked(appContext) { lvl, tag, msg -> engine.log(lvl, tag, msg) }
            }
            return
        }

        if (!nm.isNotificationPolicyAccessGranted) {
            if (!loggedMissingDndAccess) {
                loggedMissingDndAccess = true
                engine.log(
                    LogLevel.WARN,
                    TAG,
                    "Do Not Disturb suppression skipped: notification policy access not granted."
                )
            }
            return
        }

        if (!hasSaved) {
            val cur = nm.currentInterruptionFilter
            prefs.edit().putInt(KEY_DND_ORIG_FILTER, cur).apply()
            // Preserve stricter DND modes (ALARMS / NONE) if user already enabled one manually.
            if (cur == NotificationManager.INTERRUPTION_FILTER_ALL ||
                cur == NotificationManager.INTERRUPTION_FILTER_UNKNOWN
            ) {
                try {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                    engine.log(LogLevel.INFO, TAG, "Enabled Do Not Disturb for game session.")
                } catch (t: Throwable) {
                    prefs.edit().remove(KEY_DND_ORIG_FILTER).apply()
                    engine.log(LogLevel.WARN, TAG, "Could not enable Do Not Disturb: ${t.message}")
                }
            }
        }
    }

    private fun syncHeadsUpLocked(want: Boolean) {
        val prefs = prefs(appContext)
        val hasSaved = prefs.contains(KEY_HEADSUP_ORIG)

        if (!want) {
            if (hasSaved) {
                restoreHeadsUpLocked(appContext) { lvl, tag, msg -> engine.log(lvl, tag, msg) }
            }
            return
        }

        if (!hasSaved) {
            val curRaw = su("settings get global ${GameExtrasLogic.HEADS_UP_SETTING}")
            if (curRaw == null) {
                engine.log(LogLevel.WARN, TAG, "Heads-up suppression skipped: root unavailable.")
                return
            }
            val orig = GameExtrasLogic.parseSettingValue(curRaw) ?: NULL_SENTINEL
            prefs.edit().putString(KEY_HEADSUP_ORIG, orig).apply()
            su(GameExtrasLogic.buildHeadsUpDisableCommand())
            engine.log(LogLevel.INFO, TAG, "Blocked heads-up notifications for game session.")
        }
    }

    private fun syncBrightnessLocked(want: Boolean, keepCurrent: Boolean, pct: Int) {
        val prefs = prefs(appContext)
        val hasSaved = prefs.contains(KEY_BRIGHT_ORIG_MODE) || prefs.contains(KEY_BRIGHT_ORIG_VAL)

        if (!want) {
            if (hasSaved) {
                restoreBrightnessLocked(appContext) { lvl, tag, msg -> engine.log(lvl, tag, msg) }
            }
            return
        }

        var origCapturedBrightness = GameExtrasLogic.parseIntSetting(prefs.getString(KEY_BRIGHT_ORIG_VAL, null))
        if (!hasSaved) {
            val cr = appContext.contentResolver
            val modeFromCr = try {
                Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE)
            } catch (_: Throwable) {
                null
            }
            val valFromCr = try {
                Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS)
            } catch (_: Throwable) {
                null
            }
            val modeRaw = modeFromCr?.toString()
                ?: GameExtrasLogic.parseSettingValue(su("settings get system ${GameExtrasLogic.BRIGHTNESS_MODE_SETTING}"))
                ?: NULL_SENTINEL
            val valRaw = valFromCr?.toString()
                ?: GameExtrasLogic.parseSettingValue(su("settings get system ${GameExtrasLogic.BRIGHTNESS_VAL_SETTING}"))
                ?: NULL_SENTINEL

            prefs.edit()
                .putString(KEY_BRIGHT_ORIG_MODE, modeRaw)
                .putString(KEY_BRIGHT_ORIG_VAL, valRaw)
                .apply()

            origCapturedBrightness = GameExtrasLogic.parseIntSetting(valRaw)
        }

        val targetLevel = if (keepCurrent) {
            (origCapturedBrightness ?: 128).coerceIn(GameExtrasLogic.BRIGHTNESS_SYS_MIN, GameExtrasLogic.BRIGHTNESS_SYS_MAX)
        } else {
            GameExtrasLogic.brightnessPctToSystem(pct)
        }

        val prevApplied = prefs.getInt(KEY_BRIGHT_LOCKED_VAL, -1)
        prefs.edit().putInt(KEY_BRIGHT_LOCKED_VAL, targetLevel).apply()

        if (!hasSaved || prevApplied != targetLevel) {
            val ok = applyManualBrightness(appContext, targetLevel)
            if (ok) {
                lastBrightnessSelfWriteRt = SystemClock.elapsedRealtime()
                if (!hasSaved) {
                    engine.log(LogLevel.INFO, TAG, "Locked screen brightness at $targetLevel/255 (manual mode).")
                }
            } else {
                engine.log(LogLevel.WARN, TAG, "Could not lock brightness (no WRITE_SETTINGS and no root).")
                restoreBrightnessLocked(appContext) { _, _, _ -> }
            }
        }
    }

    private fun enforceBrightnessLockIfEngagedLocked(ctx: Context) {
        val prefs = prefs(ctx)
        if (!activeBrightnessWanted) return
        val target = prefs.getInt(KEY_BRIGHT_LOCKED_VAL, -1)
        if (target < GameExtrasLogic.BRIGHTNESS_SYS_MIN) return
        val cr = ctx.contentResolver
        val curMode = try { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE) } catch (_: Throwable) { -1 }
        val curVal = try { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS) } catch (_: Throwable) { -1 }
        if (curMode != Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL || curVal != target) {
            if (applyManualBrightness(ctx, target)) {
                lastBrightnessSelfWriteRt = SystemClock.elapsedRealtime()
            }
        }
    }

    private suspend fun runOneShotRamClean(
        gamePkg: String,
        fgPkg: String,
        dropCaches: Boolean
    ) {
        val probe = su(GameExtrasLogic.RAM_PROBE_COMMAND)
        if (probe == null) {
            engine.log(LogLevel.WARN, TAG, "RAM clean skipped: root unavailable.")
            return
        }

        val beforeAvailKb = GameExtrasLogic.parseMemAvailableKb(probe)
        val procs = AppControlLogic.groupByPackage(AppControlLogic.parseSnapshot(probe))

        val (staticMusicPkgs, persistentPkgs) = inspectInstalledPackages()
        val liveMediaPkgs = GameExtrasLogic.parseActiveMediaPackages(probe)
        val allMusicPkgs = HashSet<String>(staticMusicPkgs.size + liveMediaPkgs.size).apply {
            addAll(staticMusicPkgs)
            addAll(liveMediaPkgs)
        }

        val protectedPkgs = HashSet<String>().apply {
            addAll(ProtectedPackages.resolve(appContext))
            // Also protect Preferred/Favorite apps even when the App Control background loop is switched off.
            try {
                AppControlStore(File(appContext.filesDir, AppControlStore.FILE_NAME))
                    .load()
                    .rules
                    .values
                    .filter { it.priority > 0 }
                    .forEach { add(it.pkg) }
            } catch (_: Throwable) {
            }
            addAll(engine.config.value.stutterHunter.whitelist)
        }

        val targets = GameExtrasLogic.selectRamCleanTargets(
            pkgs = procs,
            protectedPkgs = protectedPkgs,
            musicPkgs = allMusicPkgs,
            persistentPkgs = persistentPkgs,
            gamePkg = gamePkg,
            foregroundPkg = fgPkg,
            selfPkg = appContext.packageName
        )

        val freedMb = if (targets.isEmpty() && !dropCaches) {
            0
        } else {
            val cleanOut = su(GameExtrasLogic.buildRamCleanKillCommand(targets, dropCaches))
            val afterAvailKb = cleanOut?.let { GameExtrasLogic.parseMemAvailableKb(it) }
            GameExtrasLogic.computeFreedMb(beforeAvailKb, afterAvailKb)
        }

        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val musicActive = am?.isMusicActive == true
        engine.log(
            LogLevel.INFO,
            TAG,
            "One-shot RAM clean ($gamePkg): killed ${targets.size} background app(s)" +
                (if (dropCaches) " + drop_caches" else "") +
                ", freed $freedMb MB" +
                (if (musicActive) " (music protected)" else "")
        )

        withContext(Dispatchers.Main) {
            try {
                val localized = LocaleHelper.wrap(appContext)
                Toast.makeText(
                    localized,
                    localized.getString(R.string.hud_extras_ram_cleaned_toast, freedMb),
                    Toast.LENGTH_SHORT
                ).show()
            } catch (_: Throwable) {
            }
        }
    }

    private fun inspectInstalledPackages(): Pair<Set<String>, Set<String>> {
        val music = HashSet<String>()
        val persistent = HashSet<String>()
        val pm = appContext.packageManager

        try {
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            for (info in apps) {
                if ((info.flags and ApplicationInfo.FLAG_PERSISTENT) != 0) {
                    persistent.add(info.packageName)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && info.category == ApplicationInfo.CATEGORY_AUDIO) {
                    music.add(info.packageName)
                }
            }
        } catch (_: Throwable) {
        }

        try {
            val mediaBrowserIntent = Intent("android.media.browse.MediaBrowserService")
            val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(mediaBrowserIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(mediaBrowserIntent, 0)
            }
            for (ri in services) {
                ri.serviceInfo?.packageName?.let { music.add(it) }
            }
        } catch (_: Throwable) {
        }

        try {
            val musicIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)
            val activities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(musicIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(musicIntent, 0)
            }
            for (ri in activities) {
                ri.activityInfo?.packageName?.let { music.add(it) }
            }
        } catch (_: Throwable) {
        }

        return music to persistent
    }

    companion object {
        private const val TAG = "GameExtras"
        private const val PREFS_NAME = "game_extras_state"
        private const val NULL_SENTINEL = "null"

        private const val KEY_DND_ORIG_FILTER = "dnd_orig_filter"
        private const val KEY_HEADSUP_ORIG = "headsup_orig"
        private const val KEY_BRIGHT_ORIG_MODE = "bright_orig_mode"
        private const val KEY_BRIGHT_ORIG_VAL = "bright_orig_val"
        private const val KEY_BRIGHT_LOCKED_VAL = "bright_locked_val"

        private fun prefs(ctx: Context) =
            ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun hasPendingRestore(ctx: Context): Boolean {
            val p = prefs(ctx)
            return p.contains(KEY_DND_ORIG_FILTER) ||
                p.contains(KEY_HEADSUP_ORIG) ||
                p.contains(KEY_BRIGHT_ORIG_MODE) ||
                p.contains(KEY_BRIGHT_ORIG_VAL)
        }

        /**
         * Restores any DND / heads-up / brightness settings left behind after a crash or reboot.
         * Runs on [extrasIoScope] under [extrasLock]; [onComplete] always runs in a finally block.
         */
        fun restoreStaleOnBoot(
            ctx: Context,
            logger: (LogLevel, String, String) -> Unit = { _, _, _ -> },
            onComplete: () -> Unit = {}
        ) {
            val appCtx = ctx.applicationContext
            if (!hasPendingRestore(appCtx)) {
                onComplete()
                return
            }
            extrasIoScope.launch {
                try {
                    extrasLock.withLock {
                        restoreStaleLocked(appCtx, logger)
                    }
                } finally {
                    onComplete()
                }
            }
        }

        private fun restoreStaleLocked(
            ctx: Context,
            logger: (LogLevel, String, String) -> Unit
        ) {
            restoreDndLocked(ctx, logger)
            restoreHeadsUpLocked(ctx, logger)
            restoreBrightnessLocked(ctx, logger)
        }

        private fun restoreDndLocked(
            ctx: Context,
            logger: (LogLevel, String, String) -> Unit
        ) {
            val p = prefs(ctx)
            if (!p.contains(KEY_DND_ORIG_FILTER)) return
            val orig = p.getInt(KEY_DND_ORIG_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL)
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null && nm.isNotificationPolicyAccessGranted) {
                try {
                    nm.setInterruptionFilter(orig)
                    logger(LogLevel.INFO, TAG, "Restored Do Not Disturb filter.")
                } catch (_: Throwable) {
                }
            }
            p.edit().remove(KEY_DND_ORIG_FILTER).apply()
        }

        private fun restoreHeadsUpLocked(
            ctx: Context,
            logger: (LogLevel, String, String) -> Unit
        ) {
            val p = prefs(ctx)
            val orig = p.getString(KEY_HEADSUP_ORIG, null) ?: return
            val res = su(GameExtrasLogic.buildHeadsUpRestoreCommand(orig))
            if (res != null) {
                logger(LogLevel.INFO, TAG, "Restored heads-up notifications setting.")
            }
            p.edit().remove(KEY_HEADSUP_ORIG).apply()
        }

        private fun restoreBrightnessLocked(
            ctx: Context,
            logger: (LogLevel, String, String) -> Unit
        ) {
            val p = prefs(ctx)
            val hasMode = p.contains(KEY_BRIGHT_ORIG_MODE)
            val hasVal = p.contains(KEY_BRIGHT_ORIG_VAL)
            if (!hasMode && !hasVal) {
                p.edit().remove(KEY_BRIGHT_LOCKED_VAL).apply()
                return
            }
            val origModeRaw = if (hasMode) p.getString(KEY_BRIGHT_ORIG_MODE, null) else null
            val origValRaw = if (hasVal) p.getString(KEY_BRIGHT_ORIG_VAL, null) else null

            var restored = false
            if (Settings.System.canWrite(ctx)) {
                try {
                    val cr = ctx.contentResolver
                    val v = GameExtrasLogic.parseIntSetting(origValRaw)
                    if (v != null && v >= 0) {
                        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, v)
                    }
                    val m = GameExtrasLogic.parseIntSetting(origModeRaw)
                    if (m == Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL ||
                        m == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                    ) {
                        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, m)
                    }
                    restored = true
                } catch (_: Throwable) {
                }
            }
            if (!restored) {
                val out = su(GameExtrasLogic.buildBrightnessRestoreCommand(origModeRaw, origValRaw))
                restored = out != null
            }
            if (restored) {
                logger(LogLevel.INFO, TAG, "Restored original screen brightness and auto-brightness mode.")
            }
            p.edit()
                .remove(KEY_BRIGHT_ORIG_MODE)
                .remove(KEY_BRIGHT_ORIG_VAL)
                .remove(KEY_BRIGHT_LOCKED_VAL)
                .apply()
        }

        private fun applyManualBrightness(ctx: Context, level: Int): Boolean {
            val safeLevel = level.coerceIn(GameExtrasLogic.BRIGHTNESS_SYS_MIN, GameExtrasLogic.BRIGHTNESS_SYS_MAX)
            if (Settings.System.canWrite(ctx)) {
                try {
                    val cr = ctx.contentResolver
                    Settings.System.putInt(
                        cr,
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                    )
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, safeLevel)
                    return true
                } catch (_: Throwable) {
                }
            }
            return su(GameExtrasLogic.buildBrightnessApplyCommand(safeLevel)) != null
        }

        private fun su(cmd: String): String? = try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out
        } catch (_: Throwable) {
            null
        }
    }
}
