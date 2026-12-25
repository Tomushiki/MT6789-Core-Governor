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

package com.example.governor

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import com.example.model.LogLevel
import com.example.root.RootOneShot
import com.example.root.RootShell
import com.example.service.MemoryStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

private val SWAP_LINE_REGEX = Regex("""VmSwap:\s*(\d+)""")

/** Settings of the App Control tab, kept in their own file (they do not touch the main config). */
class AppControlStore(private val file: File) {

    fun load(): AppControlSettings {
        return try {
            if (!file.exists()) return AppControlSettings()
            val o = JSONObject(file.readText())
            val rules = LinkedHashMap<String, AppRule>()
            val arr = o.optJSONArray("rules") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val pkg = r.optString("pkg")
                if (pkg.isEmpty()) continue
                val mode = try {
                    BgMode.valueOf(r.optString("mode", BgMode.KEEP.name))
                } catch (_: IllegalArgumentException) {
                    BgMode.KEEP
                }
                rules[pkg] = AppRule(pkg, mode, r.optInt("prio", 0), r.optInt("wakes", 0))
            }
            AppControlLogic.normalize(
                AppControlSettings(
                    enabled = o.optBoolean("enabled", false),
                    rules = rules,
                    windowMin = o.optInt("windowMin", 60),
                    thawSec = o.optInt("thawSec", 20),
                    freezeScreenOn = o.optBoolean("freezeScreenOn", false),
                    freeMemFirst = o.optBoolean("freeMemFirst", false),
                    lmkdProtect = o.optBoolean("lmkdProtect", true),
                    relaxLmkd = o.optBoolean("relaxLmkd", false),
                    forceProc = o.optBoolean("forceProc", true)
                )
            )
        } catch (_: Exception) {
            AppControlSettings()
        }
    }

    @Synchronized
    fun save(s: AppControlSettings) {
        try {
            val arr = JSONArray()
            for (r in s.rules.values) {
                arr.put(
                    JSONObject()
                        .put("pkg", r.pkg)
                        .put("mode", r.mode.name)
                        .put("prio", r.priority)
                        .put("wakes", r.maxWakes)
                )
            }
            val o = JSONObject()
                .put("enabled", s.enabled)
                .put("windowMin", s.windowMin)
                .put("thawSec", s.thawSec)
                .put("freezeScreenOn", s.freezeScreenOn)
                .put("freeMemFirst", s.freeMemFirst)
                .put("lmkdProtect", s.lmkdProtect)
                .put("relaxLmkd", s.relaxLmkd)
                .put("forceProc", s.forceProc)
                .put("rules", arr)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(o.toString())
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        const val FILE_NAME = "app_control.json"

        private val priorityCacheLock = Any()
        private var priorityCacheStamp: String? = null
        private var priorityCachePackages: Set<String> = emptySet()

        /**
         * Apps with a priority. v9.1.0: cached and only re-parsed when app_control.json changes
         * (path, modified time or size), so the priority tick does not read and parse JSON every time.
         */
        fun priorityPackages(ctx: Context): Set<String> {
            val file = File(ctx.filesDir, FILE_NAME)
            val stamp = "${file.absolutePath}\u001F${file.lastModified()}\u001F${file.length()}\u001F${file.exists()}"
            synchronized(priorityCacheLock) {
                if (stamp == priorityCacheStamp) return priorityCachePackages
                val loaded = try {
                    AppControlStore(file).load()
                        .let { s ->
                            if (s.enabled) {
                                s.rules.values.filter { it.priority > 0 }.map { it.pkg }.toSet()
                            } else {
                                emptySet()
                            }
                        }
                } catch (_: Exception) {
                    emptySet()
                }
                priorityCacheStamp = stamp
                priorityCachePackages = loaded
                return loaded
            }
        }
    }
}

/**
 * v4.6.0 App Control.
 *  - Priority: Preferred / Favorite apps get a Doze whitelist, background rights, a low kill rank and are never
 *    stopped or held by this tab or by the memory guard. Since v5.0.1 they can also be set to Freeze: they keep the
 *    rank and rights, and are frozen in the background like any other frozen app.
 *  - Background: Keep (optional wake-up limit; over it the app is held until the window ends), Freeze (kept in
 *    memory with no CPU; a wake-up limit becomes short thaw slots) or Stop (not allowed to stay).
 *  - Memory guard: under real memory pressure, stops the biggest non-priority background apps first.
 *
 * v4.6.1: the kill rank is no longer only written to /proc (the system undoes that and lmkd ignores it). A root
 * helper ([LmkdDaemon]) registers each priority app's processes with lmkd and re-asserts the rank within a second
 * of the system taking it back; [LmkdTuner] can also make lmkd wait for a longer memory stall before it kills.
 *
 * All root work runs on the scan shell, never on the control loop's shell. Frozen apps are thawed when the
 * screen turns on, when the app comes to the front, when a rule changes, and when the governor stops.
 */
class AppControlManager(
    private val ctx: Context,
    private val shell: RootShell,
    private val scope: CoroutineScope,
    private val foregroundPkg: () -> String,
    private val isScreenOn: () -> Boolean,
    private val log: (LogLevel, String, String) -> Unit
) {
    private val store = AppControlStore(File(ctx.filesDir, AppControlStore.FILE_NAME))
    private val statePrefs = ctx.getSharedPreferences("app_control_state", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(store.load())
    val settings: StateFlow<AppControlSettings> = _settings.asStateFlow()

    private val _status = MutableStateFlow(AppControlStatus())
    val status: StateFlow<AppControlStatus> = _status.asStateFlow()

    private val mutex = Mutex()
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private var loopJob: Job? = null

    @Volatile private var screenOffSinceMs = 0L

    /**
     * v5.0.1: counts screen-on events. A pass that started before the screen came on sees the number change and
     * stops at its next step, so the thaw that [onScreenOn] queues does not wait behind a long pass (the whole
     * phone, System UI included, can stall on a frozen app until it is thawed).
     */
    private val wakeSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private var passWakeSeq = 0
    private fun wakeInterrupted() = wakeSeq.get() != passWakeSeq
    private var windowStartMs = System.currentTimeMillis()
    private var freezeMethod = ""
    private var guardStopped = 0
    private var lastGuardMs = 0L
    private var lastAlarmMs = 0L

    private val wakesUsed = HashMap<String, Int>()
    private val prevAlarm = HashMap<String, Int>()
    private val prevMainPids = HashMap<String, Set<Int>>()
    private val frozen = HashMap<String, Map<Int, Int>>() // pkg -> (pid -> uid) that this class froze

    /**
     * v5.1.1: a read-only copy of [frozen] that any thread may read without the pass lock. The emergency thaw
     * uses it, because the lock and the shared root shell are exactly what a stalled pass is holding.
     */
    @Volatile private var frozenView: Map<String, Map<Int, Int>> = emptyMap()
    @Volatile private var passStartedMs = 0L
    @Volatile private var freezePausedUntilMs = 0L
    @Volatile private var stallThawed = false
    private var lastStallMs = 0L
    private var watchdogJob: Job? = null
    private var binderGuardJob: Job? = null

    /**
     * v5.2.3: packages that a caller got stuck on while they were frozen (pkg -> thawed until). The pass leaves them
     * thawed until the time is up; each repeat makes the hold longer (see [AppControlLogic.binderHoldMs]).
     */
    private val binderHoldUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val binderStrikes = HashMap<String, Int>()
    private val binderLastStrikeMs = HashMap<String, Long>()
    private var binderLogMissingNoted = false

    /** v5.2.4: true once the root helper that freezes the binder side of a process is installed and starts. */
    @Volatile private var binderHelperReady = false
    private var binderFreezeMode = ""
    private val guardKick = Channel<Unit>(Channel.CONFLATED)
    private var probeFuture: Future<*>? = null
    private val probeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CoreGov-Liveness").apply { isDaemon = true }
    }
    private val appliedOps = HashMap<String, String>()   // pkg -> allow / ignore (absent = default)
    private val prioApplied = HashMap<String, Long>()    // pkg -> last whitelist time
    private val lastStopMs = HashMap<String, Long>()

    private val lmkd = LmkdDaemonClient(ctx.applicationInfo.sourceDir)
    private val tuner = LmkdTuner(ctx, shell, log)
    @Volatile private var pendingReload = false
    @Volatile private var reloadAskedMs = 0L
    private var rankMode = ""
    /** v5.2.0: last list written for the LSPosed keep-alive hook (null = never written this run). */
    private var keepConf: String? = null
    /** v5.2.6: pids seen per priority app on the last pass, and the largest resident size seen (KB). */
    private val lastPids = HashMap<String, Set<Int>>()
    private val peakRssKb = HashMap<String, Long>()
    private var tuneApplied = false
    private var daemonFailLogged = false

    init {
        lmkd.onUpdate = { refreshRankStatus() }
    }

    fun update(transform: (AppControlSettings) -> AppControlSettings) {
        val after = synchronized(this) {
            val before = _settings.value
            val next = AppControlLogic.normalize(transform(before))
            if (next == before) null else next.also { _settings.value = it }
        } ?: return
        store.save(after)
        kick.trySend(Unit)
    }

    @Synchronized
    fun start() {
        if (loopJob?.isActive == true) return
        if (!isScreenOn()) screenOffSinceMs = System.currentTimeMillis()
        watchdogJob?.cancel()
        watchdogJob = scope.launch(Dispatchers.IO) { watchdogLoop() }
        binderGuardJob?.cancel()
        binderGuardJob = scope.launch(Dispatchers.IO) { binderGuardLoop() }
        loopJob = scope.launch(Dispatchers.IO) {
            installBinderHelper()
            try {
                recoverFrozen()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
            while (isActive) {
                try {
                    runPass()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    log(LogLevel.WARN, TAG, "Pass failed: ${e.message}")
                }
                val wait = if (isScreenOn()) PASS_ON_MS else PASS_OFF_MS
                withTimeoutOrNull(wait) { kick.receive() }
            }
        }
    }

    /** Stops the loop and gives everything back: thawed apps, normal background rights, normal kill rank. */
    fun stop() {
        loopJob?.cancel()
        loopJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        binderGuardJob?.cancel()
        binderGuardJob = null
        binderHoldUntil.clear()
        // Thaw first on a path that cannot be stuck behind the shared shell.
        emergencyThaw("stopping")
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                try {
                    if (shell.ensureSession()) {
                        reconcileLocked(emptySet(), emptyMap(), emptyMap())
                        releaseRankAndTuningLocked()
                    } else {
                        lmkd.stop()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    lmkd.stop()
                }
                _status.value = AppControlStatus()
            }
        }
    }

    fun onScreenOff() {
        screenOffSinceMs = System.currentTimeMillis()
        if (lmkd.isAlive) lmkd.setInterval(LMKD_OFF_MS)
        scope.launch {
            kotlinx.coroutines.delay(SLEEP_GRACE_MS + 1_000L)
            kick.trySend(Unit)
        }
    }

    fun onScreenOn() {
        wakeSeq.incrementAndGet()
        guardKick.trySend(Unit)
        screenOffSinceMs = 0L
        if (loopJob?.isActive != true) return
        // v5.1.1: give frozen apps back at once, without waiting for a running pass or the shared root shell.
        if (!_settings.value.freezeScreenOn) {
            emergencyThaw("screen on")
        } else {
            // v5.2.2: with "always freeze on screen on" the apps stay frozen into the wake-up. Give back at once the
            // ones that must never be frozen with the screen on (system apps, status bar services), so the battery %
            // and other status updates do not stall until the next pass.
            emergencyThaw("screen on (system apps)") { AppControlLogic.screenOnFreezeBlocked(it, isSystemImageApp(it)) }
        }
        if (lmkd.isAlive) {
            lmkd.setInterval(LMKD_ON_MS)
            lmkd.nudge()
        }
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                // Open the screen to a phone where nothing is frozen; the pass freezes again if it should.
                if (!_settings.value.freezeScreenOn) thawAllLocked()
            }
            kick.trySend(Unit)
        }
    }

    /** The app on screen changed: it must never stay frozen. */
    fun onForeground(pkg: String) {
        if (pkg.isEmpty() || loopJob?.isActive != true) return
        // The system re-ranks processes around an app switch; have the helper look right away and often.
        if (lmkd.isAlive) lmkd.nudge()
        if (pkg !in frozenView) return
        emergencyThaw("app opened", pkg)
        scope.launch(Dispatchers.IO) {
            mutex.withLock { thawPkgLocked(pkg) }
        }
    }

    // ------------------------------------------------------------------ the pass

    private suspend fun runPass() {
        mutex.withLock {
            passStartedMs = System.currentTimeMillis()
            try {
                runPassLocked()
            } finally {
                passStartedMs = 0L
            }
        }
    }

    private suspend fun runPassLocked() {
        run {
            if (stallThawed) {
                // The watchdog already thawed everything (see stallRecover); drop the stale bookkeeping.
                stallThawed = false
                frozen.clear()
                publishFrozen()
            }
            val s = _settings.value
            if (!s.enabled || (s.rules.isEmpty() && !s.relaxLmkd)) {
                if (hasState()) {
                    if (shell.ensureSession()) {
                        reconcileLocked(emptySet(), emptyMap(), emptyMap())
                        releaseRankAndTuningLocked()
                    }
                }
                _status.value = AppControlStatus(active = false)
                return
            }
            if (!shell.ensureSession()) {
                _status.value = AppControlStatus(active = true, error = "root")
                return
            }
            passWakeSeq = wakeSeq.get()
            val now = System.currentTimeMillis()
            val screenOn = isScreenOn()
            val fg = foregroundPkg()

            if (freezeMethod.isEmpty()) {
                val probe = shell.exec(AppControlLogic.PROBE_COMMAND)
                freezeMethod = if (probe.stdout.trim() == "cg") "cgroup" else "signal"
            }

            val snap = shell.exec(AppControlLogic.SNAP_COMMAND)
            val procs = AppControlLogic.parseSnapshot(snap.stdout)
            if (procs.isEmpty()) {
                _status.value = _status.value.copy(active = true, error = "scan")
                return
            }
            if (wakeInterrupted()) return
            val mem = ProcessMonitor.parseMem(snap.stdout)
            val byPkg = AppControlLogic.groupByPackage(procs)
            val protectedPkgs = ProtectedPackages.resolve(ctx)
            // v5.0.2: the freeze check must not use the priority apps (they are in protectedPkgs), or a Preferred or
            // Favorite app set to Freeze was skipped before it could ever be frozen.
            val freezeProtected = ProtectedPackages.resolveSystem(ctx)

            if (AppControlLogic.windowExpired(now, windowStartMs, s.windowMin)) {
                windowStartMs = now
                wakesUsed.clear()
            }
            countWakes(s, byPkg, fg, now)
            if (wakeInterrupted()) return

            val sleeping = !screenOn && screenOffSinceMs > 0L && now - screenOffSinceMs >= SLEEP_GRACE_MS
            val freezeActive = (sleeping || (screenOn && s.freezeScreenOn)) && now >= freezePausedUntilMs

            val wantFrozen = LinkedHashSet<String>()
            val wantStop = ArrayList<String>()
            val wantOps = HashMap<String, String>()
            val wantPriority = HashMap<String, Int>()
            val held = HashSet<String>()

            for (rule in s.rules.values) {
                val pkg = rule.pkg
                if (rule.priority > 0) {
                    // Keeps the Doze whitelist, background rights and low kill rank whatever the background mode is.
                    wantPriority[pkg] = rule.priority
                    // v5.0.1: a Preferred/Favorite app set to Freeze is also frozen (same rules as any other app).
                    if (rule.mode != BgMode.FREEZE) continue
                }
                if (pkg in freezeProtected) continue
                // v5.2.3: something was waiting on this app while it was frozen; keep it thawed for now.
                if ((binderHoldUntil[pkg] ?: 0L) > now) continue
                // v4.6.2: with the screen on, never freeze system-critical packages (stalls System UI updates).
                if (screenOn && AppControlLogic.screenOnFreezeBlocked(pkg, isSystemImageApp(pkg))) continue
                val isFg = pkg == fg
                val over = rule.mode == BgMode.KEEP &&
                    AppControlLogic.budgetUsedUp(wakesUsed[pkg] ?: 0, rule.maxWakes)
                if (over) held.add(pkg)
                when (rule.mode) {
                    BgMode.KEEP -> if (over) {
                        wantOps[pkg] = "ignore"
                        if (freezeActive && !isFg) wantFrozen.add(pkg)
                    }
                    BgMode.FREEZE -> if (freezeActive && !isFg &&
                        !AppControlLogic.inThawSlot(pkg, now, windowStartMs, s.windowMin, rule.maxWakes, s.thawSec)
                    ) {
                        wantFrozen.add(pkg)
                    }
                    BgMode.STOP -> {
                        wantOps[pkg] = "ignore"
                        val last = lastStopMs[pkg] ?: 0L
                        if (sleeping && !isFg && byPkg.containsKey(pkg) && now - last >= STOP_REPEAT_MS) {
                            wantStop.add(pkg)
                        }
                    }
                }
            }

            // v5.0.1: the screen may have come on while this pass was running; never freeze or stop on the way in.
            val wokeMeanwhile = wakeInterrupted() || isScreenOn()
            if (wokeMeanwhile) wantStop.clear()
            if (wokeMeanwhile && !s.freezeScreenOn) wantFrozen.clear()
            // v5.2.2: a pass that decided while the screen was off must not re-freeze system apps after the wake-up.
            if (wokeMeanwhile && s.freezeScreenOn) {
                wantFrozen.removeAll { AppControlLogic.screenOnFreezeBlocked(it, isSystemImageApp(it)) }
            }
            reconcileLocked(wantFrozen, wantOps, wantPriority, byPkg)

            if (wantStop.isNotEmpty()) {
                shell.exec(AppControlLogic.buildForceStopScript(wantStop))
                for (p in wantStop) lastStopMs[p] = now
                log(LogLevel.INFO, TAG, "Screen off: stopped ${wantStop.size} app(s) set to Stop.")
            }

            if (wakeInterrupted()) return
            syncTuning(s)
            applyPriorityKillRank(s, wantPriority, byPkg, screenOn, now)
            runMemoryGuard(s, mem, byPkg, fg, protectedPkgs, now)

            publish(s, byPkg, held, mem, now)
        }
    }

    private suspend fun countWakes(s: AppControlSettings, byPkg: Map<String, AppControlLogic.PkgProcs>, fg: String, now: Long) {
        val limited = s.rules.values.filter { it.mode == BgMode.KEEP && it.maxWakes > 0 && it.priority == 0 }
        if (limited.isEmpty()) return
        var alarms: Map<String, Int>? = null
        if (now - lastAlarmMs >= ALARM_EVERY_MS) {
            lastAlarmMs = now
            alarms = AppControlLogic.parseAlarmWakeups(shell.exec(AppControlLogic.ALARM_COMMAND).stdout)
        }
        for (r in limited) {
            val pkg = r.pkg
            var alarmWakes = 0
            val cur = alarms?.get(pkg)
            if (cur != null) {
                alarmWakes = AppControlLogic.counterDelta(prevAlarm[pkg], cur)
                prevAlarm[pkg] = cur
            }
            val main = byPkg[pkg]?.mainPids ?: emptySet()
            val before = prevMainPids[pkg]
            val starts = if (before == null || pkg == fg) 0 else (main - before).size.coerceAtMost(1)
            prevMainPids[pkg] = main
            // A wake-up often shows both ways (alarm, then a fresh process), so count the larger one.
            val wakes = maxOf(alarmWakes, starts)
            if (wakes > 0) wakesUsed[pkg] = (wakesUsed[pkg] ?: 0) + wakes
        }
    }

    /**
     * Brings the phone to the wanted state and undoes whatever is no longer wanted:
     * freezes/thaws, background rights, and the priority whitelist.
     */
    private suspend fun reconcileLocked(
        wantFrozen: Set<String>,
        wantOps: Map<String, String>,
        wantPriority: Map<String, Int>,
        byPkg: Map<String, AppControlLogic.PkgProcs> = emptyMap()
    ) {
        // Thaw what is no longer wanted frozen.
        for (pkg in frozen.keys.toList()) if (pkg !in wantFrozen) thawPkgLocked(pkg)

        // Freeze (again) what is wanted frozen; re-issuing is harmless and covers new processes.
        val freezeTargets = ArrayList<AppControlLogic.FreezeTarget>()
        for (pkg in wantFrozen) {
            val p = byPkg[pkg] ?: continue
            val map = p.pids.associateWith { p.uid }
            if (pkg !in frozen) log(LogLevel.INFO, TAG, "Froze $pkg (${map.size} process(es), $freezeMethod).")
            frozen[pkg] = map
            for ((pid, uid) in map) freezeTargets.add(AppControlLogic.FreezeTarget(pid, uid))
        }
        if (freezeTargets.isNotEmpty()) {
            // v5.1.1: record the targets BEFORE freezing, so a thaw can always find them even if the freeze stalls.
            publishFrozen()
            val res = shell.exec(AppControlLogic.buildFreezeScript(freezeTargets, if (binderHelperReady) AppControlLogic.BINDER_HELPER_PATH else null))
            if (binderHelperReady) noteBinderFreeze(AppControlLogic.parseBinderFreezeResult(res.stdout))
        }

        // Background rights.
        for ((pkg, mode) in wantOps) {
            if (appliedOps[pkg] != mode) {
                shell.exec(AppControlLogic.buildBackgroundOpsScript(pkg, mode))
                appliedOps[pkg] = mode
            }
        }
        for (pkg in appliedOps.keys.toList()) {
            if (pkg !in wantOps && pkg !in wantPriority) {
                shell.exec(AppControlLogic.buildBackgroundOpsScript(pkg, "default"))
                appliedOps.remove(pkg)
            }
        }

        // Priority whitelist (Doze, background rights, active standby bucket).
        val now = System.currentTimeMillis()
        for (pkg in wantPriority.keys) {
            if (wakeInterrupted()) break
            val last = prioApplied[pkg] ?: 0L
            if (now - last >= PRIORITY_REAPPLY_MS) {
                shell.exec(ProtectionCommands.buildWhitelistAndStandbyCommand(pkg))
                prioApplied[pkg] = now
                appliedOps[pkg] = "allow"
            }
        }
        for (pkg in prioApplied.keys.toList()) {
            if (pkg !in wantPriority) {
                shell.exec(AppControlLogic.buildPriorityReleaseScript(pkg))
                prioApplied.remove(pkg)
                appliedOps.remove(pkg)
            }
        }
    }

    /** Keeps the relax-lmkd values in step with the switch, and asks lmkd to re-read them when they changed. */
    private suspend fun syncTuning(s: AppControlSettings) {
        // v5.6.1: the Memory tab's own lmkd tuning stays in place when it was applied there; the relax switch uses
        // its preset, and turning it off gives the phone's values back only when nothing else holds one.
        val saved = MemoryStore.lmk(ctx)
        val r = tuner.sync(
            s.relaxLmkd || saved.active,
            if (s.relaxLmkd) LmkSettings.RELAXED else saved.settings
        )
        tuneApplied = r.applied
        if (r.changed) pendingReload = true
    }

    /**
     * Priority apps: hand the wanted ranks to the root helper, which registers them with lmkd and re-asserts them
     * every second. When the helper is off or cannot start, fall back to writing /proc once per pass.
     */
    private suspend fun applyPriorityKillRank(
        s: AppControlSettings,
        wantPriority: Map<String, Int>,
        byPkg: Map<String, AppControlLogic.PkgProcs>,
        screenOn: Boolean,
        now: Long
    ) {
        val wanted = HashMap<String, Int>()
        for ((pkg, prio) in wantPriority) {
            val adj = AppControlLogic.adjFor(prio)
            if (adj != 0) wanted[pkg] = adj
        }
        syncKeepAliveList(wanted)
        diagnosePriorityApps(wanted.keys, byPkg)
        // With the helper switched off nothing is held by it; it may still run once to ask lmkd for a reload.
        val daemonWanted: Map<String, Int> = if (s.lmkdProtect) wanted else emptyMap()
        if (daemonWanted.isNotEmpty() || pendingReload) {
            val up = lmkd.isAlive || lmkd.start()
            if (up) {
                daemonFailLogged = false
                lmkd.setInterval(if (screenOn) LMKD_ON_MS else LMKD_OFF_MS)
                lmkd.setProcOnly(s.forceProc)
                lmkd.setWanted(daemonWanted)
                if (pendingReload) {
                    pendingReload = false
                    reloadAskedMs = now
                    lmkd.requestReload()
                }
                if (daemonWanted.isNotEmpty()) {
                    rankMode = "lmkd"
                    return
                }
            } else if (!daemonFailLogged) {
                daemonFailLogged = true
                log(LogLevel.WARN, TAG, "lmkd helper did not start (${lmkd.lastError}); writing kill ranks directly.")
            }
        }
        if (lmkd.isAlive) {
            // Nothing left to hold: keep the helper only long enough to hear lmkd's answer to a reload.
            if (now - reloadAskedMs >= RELOAD_GRACE_MS) lmkd.stop() else lmkd.setWanted(emptyMap())
        }
        rankMode = if (wanted.isEmpty()) "" else "proc"
        if (wanted.isEmpty()) return
        val pairs = ArrayList<Pair<Int, Int>>()
        for ((pkg, adj) in wanted) {
            for (pid in byPkg[pkg]?.pids ?: emptyList()) pairs.add(pid to adj)
        }
        if (pairs.isNotEmpty()) shell.exec(AppControlLogic.buildOomScript(pairs))
    }

    /**
     * v5.2.6: tells you why a priority app lost its process (asks the system's exit record) and when its memory was
     * pushed out to ZRAM while the process is still alive (resident size collapses but VmSwap holds it).
     */
    private suspend fun diagnosePriorityApps(pkgs: Set<String>, byPkg: Map<String, AppControlLogic.PkgProcs>) {
        for (pkg in pkgs) {
            if (!AppControlLogic.isValidPackage(pkg)) continue
            val cur = byPkg[pkg]?.pids?.toSet() ?: emptySet()
            val before = lastPids[pkg] ?: emptySet()
            if (before.isNotEmpty() && cur.isEmpty()) {
                val q = ProtectionCommands.shellQuote(pkg)
                val r = shell.exec("dumpsys activity exit-info $q 2>/dev/null | head -n 12; true")
                val text = r.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" | ").take(600)
                log(LogLevel.WARN, TAG, "Priority app $pkg lost its process. System record: " +
                    (if (text.isEmpty()) "none available" else text))
                peakRssKb.remove(pkg)
            }
            lastPids[pkg] = cur
            val rss = byPkg[pkg]?.rssKb ?: 0L
            if (cur.isEmpty() || rss <= 0L) continue
            val peak = peakRssKb[pkg] ?: 0L
            if (rss > peak) {
                peakRssKb[pkg] = rss
            } else if (peak >= 400_000L && rss < peak / 3) {
                val pid = cur.first()
                val r = shell.exec("grep -E 'VmRSS|VmSwap' /proc/$pid/status 2>/dev/null; true")
                val swap = SWAP_LINE_REGEX.find(r.stdout)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                log(LogLevel.WARN, TAG, "Priority app $pkg is alive but its resident memory fell from " +
                    "${peak / 1024} MB to ${rss / 1024} MB; ${swap / 1024} MB of it sits in swap/ZRAM.")
                peakRssKb[pkg] = rss
            }
        }
    }

    /** Puts everything back: lmkd values, the helper. Called with the mutex held and a working root session. */
    private suspend fun releaseRankAndTuningLocked() {
        // v5.6.1: thresholds applied from the Memory tab stay; only what this tab holds is given back.
        val saved = MemoryStore.lmk(ctx)
        val r = tuner.sync(saved.active, saved.settings)
        // Let lmkd read the new values now instead of at the next reboot.
        if (r.changed) reloadLmkdPropsLocked()
        lmkd.stop()
        pendingReload = false
        rankMode = ""
        tuneApplied = false
        syncKeepAliveList(emptyMap())
    }

    /**
     * v5.6.1: asks lmkd to re-read its properties. The root helper is started for this and stopped again afterwards,
     * unless priority apps already keep it running.
     */
    private suspend fun reloadLmkdPropsLocked() {
        val wasAlive = lmkd.isAlive
        if (!lmkd.isAlive && !lmkd.start()) return
        lmkd.requestReload()
        var waited = 0L
        while (lmkd.reloadResult.isEmpty() && waited < RELOAD_WAIT_MS) {
            delay(100L)
            waited += 100L
        }
        if (!wasAlive) lmkd.stop()
    }

    /**
     * v5.6.1: applies lmkd thresholds chosen in the Memory tab, or puts the phone's own values back when [settings]
     * is null. Returns true when the phone now matches the request.
     */
    suspend fun applyLmkTuning(settings: LmkSettings?): Boolean = mutex.withLock {
        val saved = MemoryStore.lmk(ctx)
        val r = tuner.sync(settings != null, settings ?: saved.settings)
        if (r.changed) reloadLmkdPropsLocked()
        settings == null || r.applied
    }

    /**
     * v5.2.0: hands the priority apps to the LSPosed keep-alive hook (inert until that module is switched on in
     * LSPosed). Only writes when the list changed. Failure is harmless: the root helper above still does its job.
     */
    private suspend fun syncKeepAliveList(wanted: Map<String, Int>) {
        val body = KeepAliveLogic.format(wanted)
        if (body == keepConf) return
        keepConf = body
        try {
            shell.exec(KeepAliveLogic.buildWriteScript(wanted))
        } catch (_: Throwable) {
            keepConf = null
        }
    }

    /** Rank readings arrive between passes; fold them into the published status right away. */
    private fun refreshRankStatus() {
        _status.update { cur ->
            if (!cur.active) {
                cur
            } else {
                val st = lmkd.stats
                val rt = HashMap<String, AppRuntime>(cur.runtime.size)
                for ((pkg, r) in cur.runtime) rt[pkg] = withRank(r, st[pkg])
                cur.copy(
                    runtime = rt,
                    lmkdState = lmkd.lmkdState,
                    reloadResult = lmkd.reloadResult
                )
            }
        }
    }

    private fun withRank(r: AppRuntime, st: LmkdAppStat?): AppRuntime {
        val seen = st != null && st.pids > 0
        return r.copy(
            rankMax = if (seen) st!!.maxAdj else null,
            rankReverts = st?.reverts ?: 0,
            rankViaLmkd = st?.viaLmkd == true
        )
    }

    private suspend fun runMemoryGuard(
        s: AppControlSettings,
        mem: StutterLogic.MemInfo?,
        byPkg: Map<String, AppControlLogic.PkgProcs>,
        fg: String,
        protectedPkgs: Set<String>,
        now: Long
    ) {
        if (mem == null || !mem.underPressure || now - lastGuardMs < GUARD_COOLDOWN_MS) return
        val cands = ArrayList<AppControlLogic.Candidate>()
        for ((pkg, p) in byPkg) {
            if (pkg == fg || pkg in protectedPkgs || pkg in frozen) continue
            val rule = s.rules[pkg]
            if (rule != null && (rule.priority > 0 || rule.mode == BgMode.FREEZE)) continue
            val listed = rule != null
            if (!listed && !(s.freeMemFirst && !isSystemPackage(pkg))) continue
            if (ProcessMonitor.protectedReason(pkg, p.uid, protectedPkgs) != null) continue
            cands.add(AppControlLogic.Candidate(pkg, p.rssKb))
        }
        val need = AppControlLogic.memoryNeedMb(mem.totalMb, mem.availableMb)
        val victims = AppControlLogic.pickMemoryVictims(cands, need)
        if (victims.isEmpty()) return
        lastGuardMs = now
        shell.exec(AppControlLogic.buildForceStopScript(victims))
        guardStopped += victims.size
        log(
            LogLevel.INFO, TAG,
            "Memory pressure (${mem.availablePct.toInt()}% free): stopped ${victims.joinToString()}."
        )
    }

    /** v5.5.4: one PackageManager lookup per package feeds both system-app checks (cached for the process, as before). */
    private val appFlagsCache = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val FLAGS_UNKNOWN = Int.MIN_VALUE

    private fun appFlags(pkg: String): Int = appFlagsCache.getOrPut(pkg) {
        try {
            ctx.packageManager.getApplicationInfo(pkg, 0).flags
        } catch (_: Throwable) {
            FLAGS_UNKNOWN
        }
    }

    private fun isSystemPackage(pkg: String): Boolean {
        val f = appFlags(pkg)
        if (f == FLAGS_UNKNOWN) return true
        return (f and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
    }

    private fun publish(
        s: AppControlSettings,
        byPkg: Map<String, AppControlLogic.PkgProcs>,
        held: Set<String>,
        mem: StutterLogic.MemInfo?,
        now: Long
    ) {
        val rt = HashMap<String, AppRuntime>()
        val ranks = lmkd.stats
        for (pkg in s.rules.keys) {
            val p = byPkg[pkg]
            rt[pkg] = withRank(
                AppRuntime(
                    running = p != null,
                    frozen = pkg in frozen,
                    held = pkg in held,
                    wakesUsed = wakesUsed[pkg] ?: 0,
                    rssMb = ((p?.rssKb ?: 0L) / 1024L).toInt()
                ),
                ranks[pkg]
            )
        }
        _status.value = AppControlStatus(
            active = true,
            freezeMethod = freezeMethod,
            memAvailPct = mem?.availablePct?.toInt() ?: -1,
            windowEndsMs = windowStartMs + s.windowMin * 60_000L,
            guardStopped = guardStopped,
            lastPassMs = now,
            runtime = rt,
            rankMode = rankMode,
            lmkdState = lmkd.lmkdState,
            relaxApplied = tuneApplied,
            reloadResult = lmkd.reloadResult
        )
    }

    // ------------------------------------------------------------------ freezing bookkeeping

    private fun hasState() = frozen.isNotEmpty() || appliedOps.isNotEmpty() || prioApplied.isNotEmpty() ||
        lmkd.isAlive || tuner.hasSavedState()

    /**
     * True for an app that ships on the system image and was never updated (Settings, Clock, Camera and the like).
     * Updated system apps such as YouTube or Chrome are not counted, so they can still be frozen.
     */
    private fun isSystemImageApp(pkg: String): Boolean {
        val f = appFlags(pkg)
        if (f == FLAGS_UNKNOWN) return true
        return (f and ApplicationInfo.FLAG_SYSTEM) != 0 && (f and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
    }

    private suspend fun thawPkgLocked(pkg: String) {
        val map = frozen.remove(pkg) ?: return
        log(LogLevel.INFO, TAG, "Thawed $pkg.")
        shell.exec(AppControlLogic.buildThawScript(map.map { AppControlLogic.FreezeTarget(it.key, it.value) }))
        publishFrozen()
    }

    /** Copies [frozen] into [frozenView] and saves it (the saved list thaws apps left frozen by a crash). */
    private fun publishFrozen() {
        frozenView = frozen.mapValues { HashMap(it.value) }
        saveFrozenState()
    }

    /**
     * v5.1.1: thaws on its own `su` process with a time limit. It takes neither the pass lock nor the shared root
     * shell, so it works even when a stalled pass is holding both. Thawing twice does no harm.
     */
    private fun emergencyThaw(reason: String, onlyPkg: String? = null, filter: ((String) -> Boolean)? = null) {
        val view = frozenView
        val targets = ArrayList<AppControlLogic.FreezeTarget>()
        for ((pkg, map) in view) {
            if (onlyPkg != null && pkg != onlyPkg) continue
            if (filter != null && !filter(pkg)) continue
            for ((pid, uid) in map) targets.add(AppControlLogic.FreezeTarget(pid, uid))
        }
        if (targets.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val ok = RootOneShot.run(AppControlLogic.buildThawScript(targets))
            if (!ok) log(LogLevel.WARN, TAG, "Emergency thaw ($reason) did not finish in time.")
        }
    }

    /** Runs while something is frozen: looks for a stalled pass or a system that has stopped answering. */
    private suspend fun watchdogLoop() {
        while (currentCoroutineContext().isActive) {
            delay(if (frozenView.isEmpty()) WATCHDOG_IDLE_MS else WATCHDOG_MS)
            if (frozenView.isEmpty()) continue
            val now = System.currentTimeMillis()
            val started = passStartedMs
            if (started > 0L && now - started >= PASS_STUCK_MS) {
                stallRecover("a pass has been stuck for ${(now - started) / 1000}s", freeShell = true)
            } else if (!systemAnswers()) {
                stallRecover("the system stopped answering", freeShell = false)
            }
        }
    }

    /**
     * v5.2.3: the real cause of the frozen battery % (v4.6.2 and v5.2.2 only looked at WHO was calling).
     * A frozen app can still be called by the system. The call is synchronous, so the caller (System UI, system_server)
     * waits inside the kernel until the app runs again. Opening the app thaws it and the waiting call finally
     * returns, which is why the battery % suddenly jumped to the right value.
     * Every second while the screen is on (rarely while it is off) this reads the kernel's list of waiting binder
     * calls. If one is waiting on a frozen process, that app is thawed on the spot and kept thawed for a while.
     */
    private suspend fun binderGuardLoop() {
        while (currentCoroutineContext().isActive) {
            // The slow screen-off rhythm is cut short by a screen-on, so the first look comes right at the wake-up.
            withTimeoutOrNull(if (isScreenOn()) BINDER_GUARD_ON_MS else BINDER_GUARD_OFF_MS) { guardKick.receive() }
            val view = frozenView
            if (view.isEmpty()) continue
            try {
                guardOnce(view)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    private fun guardOnce(view: Map<String, Map<Int, Int>>) {
        val pidToPkg = HashMap<Int, String>()
        for ((pkg, map) in view) for (pid in map.keys) pidToPkg[pid] = pkg
        val out = RootOneShot.runForOutput(AppControlLogic.BINDER_TX_COMMAND) ?: return
        if (out.trim() == AppControlLogic.BINDER_NO_LOG) {
            if (!binderLogMissingNoted) {
                binderLogMissingNoted = true
                log(LogLevel.WARN, TAG, "Binder guard: the kernel binder log cannot be read here, so a stuck caller " +
                    "(frozen battery %) cannot be detected.")
            }
            return
        }
        val blocked = AppControlLogic.parseBinderBlocked(out, pidToPkg.keys)
        if (blocked.isEmpty()) return
        val now = System.currentTimeMillis()
        val pkgs = blocked.mapNotNull { pidToPkg[it] }.toSortedSet()
        for (pkg in pkgs) {
            val last = binderLastStrikeMs[pkg] ?: 0L
            val strikes = if (now - last > BINDER_STRIKE_RESET_MS) 1 else (binderStrikes[pkg] ?: 0) + 1
            binderStrikes[pkg] = strikes
            binderLastStrikeMs[pkg] = now
            val hold = AppControlLogic.binderHoldMs(strikes)
            binderHoldUntil[pkg] = now + hold
            log(LogLevel.WARN, TAG, "Binder guard: a system call was waiting on frozen $pkg. Thawed it for " +
                "${hold / 1000}s (strike $strikes).")
            emergencyThaw("binder call waiting", pkg)
        }
        // Let the pass drop the thawed apps from its bookkeeping now instead of at its next scheduled run.
        kick.trySend(Unit)
    }

    /** True when a small call into the system (made from this app) comes back quickly. */
    private fun systemAnswers(): Boolean {
        val pending = probeFuture
        if (pending != null && !pending.isDone) return false // the earlier probe is still waiting
        val f = try {
            probeExecutor.submit(Callable {
                ActivityManager.getMyMemoryState(ActivityManager.RunningAppProcessInfo())
            })
        } catch (_: Throwable) {
            return true
        }
        probeFuture = f
        return try {
            f.get(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            true
        } catch (_: java.util.concurrent.TimeoutException) {
            false
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * v5.2.4: installs the bundled `cgbinder` helper. It does what Android's own freezer does before it freezes an app:
     * it freezes the app's binder side, so calls into it fail at once instead of hanging System UI (battery %).
     * Without it (no root, helper cannot run) freezing works as before and the binder guard stays the safety net.
     */
    private fun installBinderHelper() {
        try {
            val src = File(ctx.filesDir, "cgbinder")
            val bytes = ctx.assets.open("cgbinder").use { it.readBytes() }
            if (!src.exists() || src.length() != bytes.size.toLong() || !src.readBytes().contentEquals(bytes)) {
                src.writeBytes(bytes)
            }
            binderHelperReady = RootOneShot.run(AppControlLogic.buildHelperInstallScript(src.absolutePath))
            log(LogLevel.INFO, TAG, if (binderHelperReady) "Binder freeze helper ready." else
                "Binder freeze helper could not be started; apps are frozen the plain way (binder guard stays on).")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            binderHelperReady = false
            log(LogLevel.WARN, TAG, "Binder freeze helper not installed: ${e.message}")
        }
    }

    /** Logs what the helper did, once per change: binder frozen, busy (retried next pass) or plain fallback. */
    private fun noteBinderFreeze(r: Triple<Int, Int, Int>) {
        val (ok, busy, raw) = r
        if (ok + busy + raw == 0) return
        val mode = if (ok > 0 && raw == 0) "binder" else if (ok == 0 && busy == 0) "plain" else "mixed"
        if (mode == binderFreezeMode) return
        binderFreezeMode = mode
        log(LogLevel.INFO, TAG, when (mode) {
            "binder" -> "Binder freeze works: calls into frozen apps now fail at once instead of hanging the caller."
            "plain" -> "Binder freeze is not supported by this kernel: apps are frozen the plain way (binder guard covers it)."
            else -> "Binder freeze: $ok frozen, $busy busy (retried next pass), $raw plain."
        })
    }

    /** Thaws everything now, pauses freezing for a while, frees a stuck shell, and names what was frozen. */
    private fun stallRecover(reason: String, freeShell: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastStallMs < STALL_REPEAT_MS) return
        lastStallMs = now
        freezePausedUntilMs = now + FREEZE_PAUSE_MS
        val names = frozenView.keys.sorted().joinToString(", ")
        log(LogLevel.WARN, TAG, "Stall while apps were frozen ($reason). Thawed everything and paused freezing for " +
            "${FREEZE_PAUSE_MS / 60_000L} min. Frozen then: $names")
        stallThawed = true
        emergencyThaw("stall")
        if (freeShell) shell.abortRunningCommand()
    }

    private suspend fun thawAllLocked() {
        for (pkg in frozen.keys.toList()) thawPkgLocked(pkg)
    }

    private fun saveFrozenState() {
        val set = HashSet<String>()
        for (m in frozen.values) for ((pid, uid) in m) set.add("$pid:$uid")
        statePrefs.edit().putStringSet("frozen", set).apply()
    }

    /** A previous run may have ended (crash, swipe-away) while apps were frozen: thaw them first. */
    private suspend fun recoverFrozen() {
        val saved = statePrefs.getStringSet("frozen", emptySet()) ?: emptySet()
        if (saved.isEmpty()) return
        val targets = saved.mapNotNull {
            val pid = it.substringBefore(':').toIntOrNull()
            val uid = it.substringAfter(':', "").toIntOrNull()
            if (pid != null && uid != null) AppControlLogic.FreezeTarget(pid, uid) else null
        }
        mutex.withLock {
            if (shell.ensureSession()) shell.exec(AppControlLogic.buildThawScript(targets))
            statePrefs.edit().remove("frozen").apply()
        }
        log(LogLevel.INFO, TAG, "Thawed ${targets.size} process(es) left frozen by an earlier run.")
    }

    private companion object {
        const val TAG = "AppControl"
        const val PASS_ON_MS = 60_000L
        const val PASS_OFF_MS = 30_000L
        const val SLEEP_GRACE_MS = 20_000L
        const val STOP_REPEAT_MS = 5 * 60_000L
        const val ALARM_EVERY_MS = 60_000L
        const val PRIORITY_REAPPLY_MS = 10 * 60_000L
        const val GUARD_COOLDOWN_MS = 60_000L
        const val LMKD_ON_MS = 1_000L
        const val LMKD_OFF_MS = 2_000L
        const val RELOAD_GRACE_MS = 10_000L
        const val RELOAD_WAIT_MS = 2_500L
        const val WATCHDOG_MS = 3_000L
        const val BINDER_GUARD_ON_MS = 1_000L
        const val BINDER_GUARD_OFF_MS = 15_000L
        const val BINDER_STRIKE_RESET_MS = 30 * 60_000L
        const val WATCHDOG_IDLE_MS = 10_000L
        const val PASS_STUCK_MS = 12_000L
        const val PROBE_TIMEOUT_MS = 4_000L
        const val STALL_REPEAT_MS = 5_000L
        const val FREEZE_PAUSE_MS = 10 * 60_000L
    }
}
