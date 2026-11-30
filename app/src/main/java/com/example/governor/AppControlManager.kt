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

import android.content.Context
import android.content.pm.ApplicationInfo
import com.example.model.LogLevel
import com.example.root.RootShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
                    relaxLmkd = o.optBoolean("relaxLmkd", false)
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

        /** Apps with a priority. Read straight from the file so other features can ask without the manager. */
        fun priorityPackages(ctx: Context): Set<String> = try {
            AppControlStore(File(ctx.filesDir, FILE_NAME)).load()
                .let { s -> if (s.enabled) s.rules.values.filter { it.priority > 0 }.map { it.pkg }.toSet() else emptySet() }
        } catch (_: Exception) {
            emptySet()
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
    private val appliedOps = HashMap<String, String>()   // pkg -> allow / ignore (absent = default)
    private val prioApplied = HashMap<String, Long>()    // pkg -> last whitelist time
    private val lastStopMs = HashMap<String, Long>()
    private val systemAppCache = HashMap<String, Boolean>()

    private val lmkd = LmkdDaemonClient(ctx.applicationInfo.sourceDir)
    private val tuner = LmkdTuner(ctx, shell, log)
    @Volatile private var pendingReload = false
    @Volatile private var reloadAskedMs = 0L
    private var rankMode = ""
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
        loopJob = scope.launch(Dispatchers.IO) {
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
        screenOffSinceMs = 0L
        if (loopJob?.isActive != true) return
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
        if (pkg !in frozen) return
        scope.launch(Dispatchers.IO) {
            mutex.withLock { thawPkgLocked(pkg) }
        }
    }

    // ------------------------------------------------------------------ the pass

    private suspend fun runPass() {
        mutex.withLock {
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
            val freezeActive = sleeping || (screenOn && s.freezeScreenOn)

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
                // v4.6.2: with the screen on, never freeze system-critical packages (stalls System UI updates).
                if (screenOn && !AppControlLogic.isScreenOnSafeToFreeze(pkg)) continue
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
            shell.exec(AppControlLogic.buildFreezeScript(freezeTargets))
            saveFrozenState()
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
        val r = tuner.sync(s.relaxLmkd)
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
        // With the helper switched off nothing is held by it; it may still run once to ask lmkd for a reload.
        val daemonWanted: Map<String, Int> = if (s.lmkdProtect) wanted else emptyMap()
        if (daemonWanted.isNotEmpty() || pendingReload) {
            val up = lmkd.isAlive || lmkd.start()
            if (up) {
                daemonFailLogged = false
                lmkd.setInterval(if (screenOn) LMKD_ON_MS else LMKD_OFF_MS)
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

    /** Puts everything back: lmkd values, the helper. Called with the mutex held and a working root session. */
    private suspend fun releaseRankAndTuningLocked() {
        val r = tuner.sync(false)
        if (r.changed) {
            // Let lmkd read the restored values now instead of at the next reboot.
            if (lmkd.isAlive || lmkd.start()) {
                lmkd.requestReload()
                var waited = 0L
                while (lmkd.reloadResult.isEmpty() && waited < RELOAD_WAIT_MS) {
                    delay(100L)
                    waited += 100L
                }
            }
        }
        lmkd.stop()
        pendingReload = false
        rankMode = ""
        tuneApplied = false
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

    private fun isSystemPackage(pkg: String): Boolean = systemAppCache.getOrPut(pkg) {
        try {
            val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
            (ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        } catch (_: Throwable) {
            true
        }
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

    private suspend fun thawPkgLocked(pkg: String) {
        val map = frozen.remove(pkg) ?: return
        log(LogLevel.INFO, TAG, "Thawed $pkg.")
        shell.exec(AppControlLogic.buildThawScript(map.map { AppControlLogic.FreezeTarget(it.key, it.value) }))
        saveFrozenState()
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
    }
}
