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
import com.example.model.LogLevel
import com.example.root.RootShell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the launcher pin card shows. [actualCpuLists] comes from /proc/<tid>/status, never from the request. */
data class LauncherPinStatus(
    val enabled: Boolean = false,
    val launcherPackage: String = "",
    val requestedCpus: Set<Int> = emptySet(),
    val actualCpuLists: List<Set<Int>> = emptyList(),
    val pidCount: Int = 0,
    val threadCount: Int = 0,
    val active: Boolean = false,
    val failure: String = ""
)

/** Pure launcher-pin logic: masks, process matching, shell scripts, outcome parsing and re-apply scheduling. */
object LauncherPinLogic {
    const val PREF_NAME = "launcher_pin"
    const val PREF_PINNED = "pinned"
    const val PREF_ALL = "all"
    const val TAG = "LauncherPin"

    /** Second pass about a second after returning home, because Android may move cpusets after the tick. */
    const val REAPPLY_DELAY_MS = 1_000L
    /** While home, verify thread affinity at most this often. */
    const val VERIFY_INTERVAL_MS = 5_000L
    /** Re-resolve the default launcher at least this often, besides on foreground changes. */
    const val LAUNCHER_RECHECK_MS = 180_000L
    /** v8.1.0 chips are CPU0-CPU7 for existing cores only. */
    const val MAX_PIN_CORE = 7

    private val HEX_MASK_RE = Regex("^[0-9a-fA-F]{1,16}$")

    enum class ActionReason {
        HOME_TRANSITION,
        REAPPLY_DELAY,
        VERIFY,
        WAKE,
        CONFIG_CHANGE,
        LAUNCHER_CHANGE
    }

    data class Action(val force: Boolean, val reason: ActionReason)

    /** Pure scheduler: decides when to release nothing / apply / verify. One instance lives in LauncherPinner. */
    class Scheduler {
        private var active = false
        private var home = false
        private var launcherKey = ""
        private var maskKey = ""
        private var reapplyAtMs = -1L
        private var lastCheckMs = 0L

        fun step(
            nowMs: Long,
            enabled: Boolean,
            screenOn: Boolean,
            foregroundPackage: String,
            launcherPackage: String,
            maskKey: String,
            failed: Boolean
        ): Action? {
            if (!enabled || !screenOn) {
                active = false
                home = false
                reapplyAtMs = -1L
                return null
            }
            val isHome = launcherPackage.isNotBlank() && foregroundPackage == launcherPackage
            if (!active) {
                active = true
                launcherKey = launcherPackage
                this.maskKey = maskKey
                home = isHome
                lastCheckMs = nowMs
                if (launcherPackage.isBlank() || maskKey.isBlank()) {
                    reapplyAtMs = -1L
                    return null
                }
                reapplyAtMs = if (isHome) nowMs + REAPPLY_DELAY_MS else -1L
                return Action(true, ActionReason.WAKE)
            }
            if (launcherPackage != launcherKey) {
                launcherKey = launcherPackage
                home = isHome
                lastCheckMs = nowMs
                if (launcherPackage.isBlank() || maskKey.isBlank()) {
                    reapplyAtMs = -1L
                    return null
                }
                reapplyAtMs = if (isHome) nowMs + REAPPLY_DELAY_MS else -1L
                return Action(true, ActionReason.LAUNCHER_CHANGE)
            }
            if (maskKey != this.maskKey) {
                this.maskKey = maskKey
                home = isHome
                lastCheckMs = nowMs
                if (maskKey.isBlank() || launcherPackage.isBlank()) {
                    reapplyAtMs = -1L
                    return null
                }
                reapplyAtMs = if (isHome) nowMs + REAPPLY_DELAY_MS else -1L
                return Action(true, ActionReason.CONFIG_CHANGE)
            }
            if (launcherPackage.isNotBlank() && maskKey.isNotBlank() && !home && isHome) {
                home = true
                lastCheckMs = nowMs
                reapplyAtMs = nowMs + REAPPLY_DELAY_MS
                return Action(true, ActionReason.HOME_TRANSITION)
            }
            home = isHome
            if (launcherPackage.isBlank() || maskKey.isBlank()) {
                reapplyAtMs = -1L
                return null
            }
            if (reapplyAtMs >= 0L && nowMs >= reapplyAtMs) {
                reapplyAtMs = -1L
                lastCheckMs = nowMs
                if (failed) return null
                return Action(true, ActionReason.REAPPLY_DELAY)
            }
            if (isHome && nowMs - lastCheckMs >= VERIFY_INTERVAL_MS) {
                lastCheckMs = nowMs
                if (failed) return null
                return Action(false, ActionReason.VERIFY)
            }
            return null
        }

        /** Screen off, stop or feature off: forget the run so the next tick after wake treats itself as fresh. */
        fun reset() {
            active = false
            home = false
            launcherKey = ""
            maskKey = ""
            reapplyAtMs = -1L
            lastCheckMs = 0L
        }
    }

    data class TasksetAttempt(val pid: Int, val exitCode: Int, val message: String)
    data class ThreadAffinity(val pid: Int, val tid: Int, val cpus: Set<Int>)
    data class ApplyParse(
        val processes: Map<Int, String>,
        val attempts: List<TasksetAttempt>,
        val threads: List<ThreadAffinity>
    )

    data class Outcome(
        val processes: Map<Int, String>,
        val threadCount: Int,
        val actualCpuLists: List<Set<Int>>,
        val goodPids: Set<Int>,
        val tasksetRan: Boolean,
        val failure: String
    )

    data class ReleaseParse(val releasedPids: Set<Int>, val failedPids: Set<Int>)

    fun formatCpuList(cpus: Collection<Int>): String {
        val sorted = cpus.filter { it >= 0 }.distinct().sorted()
        if (sorted.isEmpty()) return ""
        val parts = ArrayList<String>()
        var start = sorted[0]
        var end = sorted[0]
        for (i in 1 until sorted.size) {
            val c = sorted[i]
            if (c == end + 1) {
                end = c
            } else {
                parts.add(if (start == end) "$start" else "$start-$end")
                start = c
                end = c
            }
        }
        parts.add(if (start == end) "$start" else "$start-$end")
        return parts.joinToString(",")
    }

    fun parseCpuList(raw: String): Set<Int> {
        val out = linkedSetOf<Int>()
        for (part in raw.trim().split(',')) {
            val p = part.trim()
            if (p.isEmpty()) continue
            val dash = p.indexOf('-')
            if (dash > 0) {
                val a = p.substring(0, dash).trim().toIntOrNull() ?: continue
                val b = p.substring(dash + 1).trim().toIntOrNull() ?: continue
                if (a >= 0 && b >= a && b < 1024) {
                    for (i in a..b) out.add(i)
                }
            } else {
                val v = p.toIntOrNull() ?: continue
                if (v >= 0) out.add(v)
            }
        }
        return out
    }

    /** Effective selected cores filtered to the phone's real cores. Empty means no pinning. */
    fun effectiveCores(selected: Set<Int>, availableCpus: List<Int>): Set<Int> {
        if (selected.isEmpty() || availableCpus.isEmpty()) return emptySet()
        val allowed = availableCpus.toSet()
        return selected.filter { it in allowed && it in 0..MAX_PIN_CORE }.toSet()
    }

    fun buildMaskHex(selected: Set<Int>, availableCpus: List<Int>): String? {
        val effective = effectiveCores(selected, availableCpus)
        if (effective.isEmpty()) return null
        val limit = ((availableCpus.maxOrNull() ?: 7) + 1).coerceIn(1, GameThreadLogic.MAX_SUPPORTED_CORES)
        return GameThreadLogic.coresToHexMask(effective, limit)
    }

    fun allCoresMaskHex(availableCpus: List<Int>): String? =
        buildMaskHex(availableCpus.filter { it >= 0 }.toSet(), availableCpus)

    /** Full argv0 match used to confirm a /proc cmdline belongs to the launcher package (main or package:*). */
    fun matchesLauncherCmdline(cmdlineFirstArg: String, packageName: String, processName: String? = null): Boolean {
        val n = cmdlineFirstArg.trim()
        val pkg = packageName.trim()
        if (n.isEmpty() || pkg.isEmpty()) return false
        if (n == pkg || n.startsWith(pkg + ":")) return true
        val proc = processName?.trim().orEmpty()
        return proc.isNotEmpty() && n == proc
    }

    /** /proc comm match for a package and all its package:* processes (head or tail, like ForegroundPriority). */
    fun commMatchesLauncher(comm: String, packageName: String, processName: String? = null): Boolean {
        if (comm.isEmpty()) return false
        if (packageName.isNotEmpty() && ForegroundPriorityLogic.commMatches(comm, packageName)) return true
        val proc = processName?.trim().orEmpty()
        if (proc.isNotEmpty() && ForegroundPriorityLogic.commMatches(comm, proc)) return true
        return packageName.isNotEmpty() && comm.startsWith(packageName.take(15) + ":")
    }

    /**
     * One root-shell exchange that finds every process of the launcher package, reads every thread's
     * Cpus_allowed_list, runs taskset -ap only for processes whose threads differ (or always when [force]),
     * and prints the actual masks read back from /proc afterwards.
     */
    fun buildApplyScript(
        launcherPackage: String,
        launcherProcess: String?,
        targetMaskHex: String,
        targetCpuList: String,
        force: Boolean
    ): String? {
        if (!ForegroundPriorityLogic.isValidToken(launcherPackage)) return null
        if (!HEX_MASK_RE.matches(targetMaskHex)) return null
        if (targetCpuList.isEmpty()) return null
        val lookup = ForegroundPriorityLogic.buildPidLookupScript(
            fgPkg = null,
            launcherProcess = launcherProcess,
            includeHwc = false,
            launcherPackage = launcherPackage
        ) ?: return null
        val sb = StringBuilder(1800)
        sb.append("__lp_res=\$(").append(lookup).append("); ")
        sb.append("for __lp_l in \$__lp_res; do ")
        sb.append("case \"\$__lp_l\" in L\\|*) ;; *) continue;; esac; ")
        sb.append("pid=\${__lp_l##*[!0-9]}; ")
        sb.append("case \"\$pid\" in ''|*[!0-9]*) continue;; esac; ")
        sb.append("[ -d \"/proc/\$pid/task\" ] || continue; ")
        sb.append("name=\$(tr '\\0' '\\n' < \"/proc/\$pid/cmdline\" 2>/dev/null | head -n 1); ")
        sb.append("[ -n \"\$name\" ] || name=\"\$pid\"; ")
        sb.append("printf 'P|%s|%s\\n' \"\$pid\" \"\$name\"; ")
        if (force) {
            sb.append("need=1; ")
        } else {
            sb.append("need=0; ")
            sb.append("for t in \"/proc/\$pid/task\"/*; do ")
            sb.append("tid=\${t##*/}; ")
            sb.append("case \"\$tid\" in ''|*[!0-9]*) continue;; esac; ")
            sb.append("list=''; while read -r k v || [ -n \"\$k\" ]; do ")
            sb.append("case \"\$k\" in Cpus_allowed_list:) list=\$v; break;; esac; ")
            sb.append("done < \"\$t/status\" 2>/dev/null; ")
            sb.append("[ \"\$list\" = \"$targetCpuList\" ] || need=1; ")
            sb.append("done; ")
        }
        sb.append("if [ \"\$need\" = 1 ]; then ")
        sb.append("msg=\$(taskset -ap $targetMaskHex \"\$pid\" 2>&1 >/dev/null); rc=\$?; ")
        sb.append("msg=\$(printf '%s' \"\$msg\" | tr '\\n' ' '); ")
        sb.append("printf 'S|%s|%s|%s\\n' \"\$pid\" \"\$rc\" \"\$msg\"; ")
        sb.append("fi; ")
        sb.append("for t in \"/proc/\$pid/task\"/*; do ")
        sb.append("tid=\${t##*/}; ")
        sb.append("case \"\$tid\" in ''|*[!0-9]*) continue;; esac; ")
        sb.append("list=''; while read -r k v || [ -n \"\$k\" ]; do ")
        sb.append("case \"\$k\" in Cpus_allowed_list:) list=\$v; break;; esac; ")
        sb.append("done < \"\$t/status\" 2>/dev/null; ")
        sb.append("printf 'A|%s|%s|%s\\n' \"\$pid\" \"\$tid\" \"\$list\"; ")
        sb.append("done; ")
        sb.append("done")
        return sb.toString()
    }

    fun parseApplyOutput(stdout: String): ApplyParse {
        val processes = LinkedHashMap<Int, String>()
        val attempts = ArrayList<TasksetAttempt>()
        val threads = ArrayList<ThreadAffinity>()
        for (raw in stdout.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (line.startsWith("P|")) {
                val parts = line.split('|', limit = 3)
                if (parts.size < 3) continue
                val pid = parts[1].toIntOrNull() ?: continue
                if (pid <= 0) continue
                processes[pid] = parts[2].trim()
            } else if (line.startsWith("S|")) {
                val parts = line.split('|', limit = 4)
                if (parts.size < 3) continue
                val pid = parts[1].toIntOrNull() ?: continue
                val rc = parts[2].toIntOrNull() ?: continue
                if (pid <= 0) continue
                attempts.add(TasksetAttempt(pid, rc, parts.getOrElse(3) { "" }.trim()))
            } else if (line.startsWith("A|")) {
                val parts = line.split('|', limit = 4)
                if (parts.size < 4) continue
                val pid = parts[1].toIntOrNull() ?: continue
                val tid = parts[2].toIntOrNull() ?: continue
                if (pid <= 0 || tid <= 0) continue
                threads.add(ThreadAffinity(pid, tid, parseCpuList(parts[3])))
            }
        }
        return ApplyParse(processes, attempts, threads)
    }

    fun evaluateApply(parsed: ApplyParse, targetCpus: Set<Int>, launcherPackage: String): Outcome {
        val threadsByPid = parsed.threads.groupBy { it.pid }
        val attemptsByPid = parsed.attempts.groupBy { it.pid }
        val actualDistinct = ArrayList<Set<Int>>()
        for (t in parsed.threads) {
            if (t.cpus !in actualDistinct) actualDistinct.add(t.cpus)
        }
        if (parsed.processes.isEmpty()) {
            return Outcome(
                processes = parsed.processes,
                threadCount = parsed.threads.size,
                actualCpuLists = actualDistinct,
                goodPids = emptySet(),
                tasksetRan = parsed.attempts.isNotEmpty(),
                failure = "No running process found for $launcherPackage"
            )
        }
        var failure = ""
        val good = linkedSetOf<Int>()
        for ((pid, _) in parsed.processes) {
            val badAttempt = attemptsByPid[pid].orEmpty().firstOrNull { it.exitCode != 0 }
            if (badAttempt != null) {
                if (failure.isEmpty()) {
                    val msg = badAttempt.message.trim().ifEmpty { "taskset exited ${badAttempt.exitCode}" }
                    failure = "kernel refused CPUs ${formatCpuList(targetCpus)} for pid $pid: $msg"
                }
                continue
            }
            val pidThreads = threadsByPid[pid].orEmpty()
            if (pidThreads.isEmpty()) {
                if (failure.isEmpty()) failure = "No threads found for pid $pid"
                continue
            }
            if (pidThreads.all { it.cpus == targetCpus }) {
                good.add(pid)
            } else if (failure.isEmpty()) {
                val actual = pidThreads.map { formatCpuList(it.cpus) }.distinct().joinToString(" / ")
                failure = "kernel kept CPUs $actual for pid $pid"
            }
        }
        return Outcome(
            processes = parsed.processes,
            threadCount = parsed.threads.size,
            actualCpuLists = actualDistinct,
            goodPids = good,
            tasksetRan = parsed.attempts.isNotEmpty(),
            failure = failure
        )
    }

    fun encodePinnedEntry(pid: Int, name: String): String = "$pid:$name"

    fun parsePinnedEntry(entry: String): Pair<Int, String>? {
        val pid = entry.substringBefore(':').toIntOrNull() ?: return null
        val name = entry.substringAfter(':', "").trim()
        if (pid <= 0 || !ForegroundPriorityLogic.isValidToken(name)) return null
        return pid to name
    }

    /**
     * Release saved pins only when /proc/<pid>/cmdline still starts with the saved process name, so a
     * reused PID belonging to another app is never touched.
     */
    fun buildReleaseScript(pinned: Map<Int, String>, allMaskHex: String): String? {
        if (!HEX_MASK_RE.matches(allMaskHex)) return null
        val entries = pinned.filter { (pid, name) ->
            pid > 0 && ForegroundPriorityLogic.isValidToken(name)
        }
        if (entries.isEmpty()) return null
        val sb = StringBuilder(entries.size * 190 + 16)
        for ((pid, name) in entries) {
            sb.append("if [ -r /proc/$pid/cmdline ]; then ")
            sb.append("cur=\$(tr '\\0' '\\n' < /proc/$pid/cmdline 2>/dev/null | head -n 1); ")
            sb.append("if [ \"\$cur\" = '$name' ]; then ")
            sb.append("msg=\$(taskset -ap $allMaskHex $pid 2>&1 >/dev/null); rc=\$?; ")
            sb.append("printf 'R|%s|%s|%s\\n' \"$pid\" \"\$rc\" \"\$msg\"; ")
            sb.append("fi; fi; ")
        }
        sb.append("true")
        return sb.toString()
    }

    /** Releases every current process of the launcher package to the all-cores mask (used when no chip is selected). */
    fun buildReleaseCurrentScript(
        launcherPackage: String,
        launcherProcess: String?,
        allMaskHex: String
    ): String? {
        if (!HEX_MASK_RE.matches(allMaskHex)) return null
        val lookup = ForegroundPriorityLogic.buildPidLookupScript(
            fgPkg = null,
            launcherProcess = launcherProcess,
            includeHwc = false,
            launcherPackage = launcherPackage
        ) ?: return null
        return "($lookup) | while IFS= read -r __lp_l; do " +
            "case \"\$__lp_l\" in L\\|*) ;; *) continue;; esac; " +
            "pid=\${__lp_l##*[!0-9]}; " +
            "case \"\$pid\" in ''|*[!0-9]*) continue;; esac; " +
            "msg=\$(taskset -ap $allMaskHex \"\$pid\" 2>&1 >/dev/null); rc=\$?; " +
            "printf 'R|%s|%s|%s\\n' \"\$pid\" \"\$rc\" \"\$msg\"; " +
            "done; true"
    }

    fun parseReleaseOutput(stdout: String): ReleaseParse {
        val released = linkedSetOf<Int>()
        val failed = linkedSetOf<Int>()
        for (raw in stdout.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (!line.startsWith("R|")) continue
            val parts = line.split('|', limit = 4)
            if (parts.size < 3) continue
            val pid = parts[1].toIntOrNull() ?: continue
            if (pid <= 0) continue
            val rc = parts[2].toIntOrNull() ?: 1
            if (rc == 0) released.add(pid) else failed.add(pid)
        }
        return ReleaseParse(released, failed)
    }
}

/**
 * v8.1.0 Pins every thread of the default launcher package (main process and package:*) to the chosen cores.
 * Follows the HogPinner pattern: pins are saved in SharedPreferences before/after applying, releases check that
 * the PID still belongs to the same process, and one compact root-shell exchange does all per-thread checks.
 */
class LauncherPinner(
    context: Context,
    private val shell: RootShell,
    private val log: (LogLevel, String, String) -> Unit
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(LauncherPinLogic.PREF_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val scheduler = LauncherPinLogic.Scheduler()
    private val pinned = LinkedHashMap<Int, String>()
    private val PIN_OWNER = "LauncherPinner"
    private val _status = MutableStateFlow(LauncherPinStatus())
    val status: StateFlow<LauncherPinStatus> = _status.asStateFlow()

    private var loaded = false
    private var allMask = prefs.getString(LauncherPinLogic.PREF_ALL, null) ?: "ff"
    @Volatile private var target: ForegroundPriorityLogic.LauncherTarget? = null
    @Volatile private var lastKnownTarget: ForegroundPriorityLogic.LauncherTarget? = null
    private var lastResolveMs = 0L
    private var lastResolveFg = ""
    private var failure = ""
    private var lastLoggedFailureKey = ""
    private var everPinned = false
    private var lastPinnedMask = emptySet<Int>()

    fun launcherExclusionNames(): Set<String> {
        val t = target ?: lastKnownTarget ?: return emptySet()
        val out = LinkedHashSet<String>()
        if (t.processName.isNotBlank()) out.add(t.processName)
        if (t.packageName.isNotBlank()) out.add(t.packageName)
        return out
    }

    /** v9.0.0: last resolved launcher target for FramePacer candidate discovery. */
    fun currentLauncherTarget(): ForegroundPriorityLogic.LauncherTarget? = target ?: lastKnownTarget

    private fun syncAffinityOwnership() {
        FramePacerOwnership.setPinnedPids(PIN_OWNER, pinned.keys.toSet())
    }

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        for (e in prefs.getStringSet(LauncherPinLogic.PREF_PINNED, emptySet()).orEmpty()) {
            val (pid, name) = LauncherPinLogic.parsePinnedEntry(e) ?: continue
            pinned[pid] = name
        }
        syncAffinityOwnership()
    }

    private fun saveLocked() {
        val entries = pinned.map { LauncherPinLogic.encodePinnedEntry(it.key, it.value) }.toSet()
        prefs.edit()
            .putString(LauncherPinLogic.PREF_ALL, allMask)
            .putStringSet(LauncherPinLogic.PREF_PINNED, entries)
            .commit()
        syncAffinityOwnership()
    }

    /** Screen off: no shell work, just forget the active run so the first tick after wake re-applies. */
    @Synchronized
    fun onScreenOff() {
        scheduler.reset()
    }

    /** App start: clean up pins left behind if the app was killed while pinned (only while the PID is still the same process). */
    suspend fun cleanupOnStart() = mutex.withLock {
        loadLocked()
        if (pinned.isNotEmpty()) {
            val script = LauncherPinLogic.buildReleaseScript(pinned, allMask)
            val res = if (script != null) {
                try {
                    shell.exec(script)
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
            val parsed = LauncherPinLogic.parseReleaseOutput(res?.stdout.orEmpty())
            if (res != null) {
                pinned.clear()
                saveLocked()
                if (parsed.releasedPids.isNotEmpty()) {
                    log(
                        LogLevel.INFO,
                        LauncherPinLogic.TAG,
                        "Released launcher from previous session (${parsed.releasedPids.size} process(es)) back to all cores."
                    )
                }
            }
        }
    }

    /** Releases saved launcher pins to all cores (switch off, governor stop, or app shutdown cleanup). */
    suspend fun releaseAll() = mutex.withLock {
        loadLocked()
        scheduler.reset()
        val wasPinned = pinned.isNotEmpty() || everPinned
        val savedReleased = if (pinned.isNotEmpty()) releaseSavedPinsLocked(logReleased = true) else 0
        if (wasPinned) {
            val t = target ?: lastKnownTarget ?: ForegroundPriorityLogic.resolveDefaultLauncher(appContext)
            if (t != null) {
                releaseCurrentLauncherLocked(t, logReleased = savedReleased == 0)
            }
        }
        failure = ""
        lastLoggedFailureKey = ""
        lastPinnedMask = emptySet()
        everPinned = false
        publishDisabledStatus()
    }

    private suspend fun releaseSavedPinsLocked(logReleased: Boolean): Int {
        if (pinned.isEmpty()) return 0
        val script = LauncherPinLogic.buildReleaseScript(pinned, allMask)
        val res = if (script != null) {
            try {
                shell.exec(script)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        if (res == null) return 0
        val parsed = LauncherPinLogic.parseReleaseOutput(res.stdout)
        pinned.clear()
        saveLocked()
        if (logReleased && parsed.releasedPids.isNotEmpty()) {
            log(
                LogLevel.INFO,
                LauncherPinLogic.TAG,
                "Released launcher (${parsed.releasedPids.size} process(es)) back to all cores."
            )
        }
        return parsed.releasedPids.size
    }

    private suspend fun releaseCurrentLauncherLocked(t: ForegroundPriorityLogic.LauncherTarget, logReleased: Boolean): Int {
        val script = LauncherPinLogic.buildReleaseCurrentScript(t.packageName, t.processName, allMask) ?: return 0
        val res = try {
            shell.exec(script)
        } catch (_: Throwable) {
            null
        } ?: return 0
        val parsed = LauncherPinLogic.parseReleaseOutput(res.stdout)
        if (logReleased && parsed.releasedPids.isNotEmpty()) {
            log(
                LogLevel.INFO,
                LauncherPinLogic.TAG,
                "Released launcher (${parsed.releasedPids.size} process(es)) back to all cores."
            )
        }
        return parsed.releasedPids.size
    }

    private fun publishDisabledStatus() {
        val pkg = target?.packageName ?: _status.value.launcherPackage
        _status.value = LauncherPinStatus(
            enabled = false,
            launcherPackage = pkg,
            requestedCpus = emptySet(),
            actualCpuLists = emptyList(),
            pidCount = 0,
            threadCount = 0,
            active = false,
            failure = ""
        )
    }

    private suspend fun refreshLauncherLocked(nowMs: Long, fgPkg: String): ForegroundPriorityLogic.LauncherTarget? {
        val fgChanged = fgPkg.isNotBlank() && fgPkg != lastResolveFg
        val due = target == null || lastResolveMs == 0L || fgChanged ||
            nowMs - lastResolveMs >= LauncherPinLogic.LAUNCHER_RECHECK_MS
        if (!due) return target
        lastResolveMs = nowMs
        if (fgPkg.isNotBlank()) lastResolveFg = fgPkg
        val found = ForegroundPriorityLogic.resolveDefaultLauncher(appContext) ?: return target
        val old = target
        if (found != old) {
            target = found
            lastKnownTarget = found
            if (old != null) {
                releaseSavedPinsLocked(logReleased = true)
                failure = ""
                lastLoggedFailureKey = ""
                everPinned = false
                lastPinnedMask = emptySet()
                log(
                    LogLevel.WARN,
                    LauncherPinLogic.TAG,
                    "Default launcher changed: ${old.packageName} -> ${found.packageName}"
                )
                // Forget the old scheduler run so the new launcher is pinned right away.
                scheduler.reset()
            }
        }
        return target
    }

    /**
     * Called from every control tick. While screen is off or the switch is off it does no shell work.
     * When enabled it resolves the launcher, decides whether a check is due and runs one compact script.
     */
    suspend fun tick(
        nowMs: Long,
        enabled: Boolean,
        screenInteractive: Boolean,
        sleepSaving: Boolean,
        foregroundPackage: String,
        selectedCores: Set<Int>,
        availableCpus: List<Int>
    ) = mutex.withLock {
        loadLocked()
        val screenOn = screenInteractive && !sleepSaving
        if (!enabled) {
            scheduler.reset()
            val wasPinned = pinned.isNotEmpty() || everPinned
            val savedReleased = if (pinned.isNotEmpty()) releaseSavedPinsLocked(logReleased = true) else 0
            if (wasPinned) {
                val t = target ?: lastKnownTarget ?: ForegroundPriorityLogic.resolveDefaultLauncher(appContext)
                if (t != null) releaseCurrentLauncherLocked(t, logReleased = savedReleased == 0)
            }
            failure = ""
            lastLoggedFailureKey = ""
            everPinned = false
            lastPinnedMask = emptySet()
            publishDisabledStatus()
            return@withLock
        }
        if (!screenOn) {
            scheduler.reset()
            return@withLock
        }
        val t = refreshLauncherLocked(nowMs, foregroundPackage)
        if (t == null) {
            scheduler.step(
                nowMs = nowMs,
                enabled = true,
                screenOn = true,
                foregroundPackage = foregroundPackage,
                launcherPackage = "",
                maskKey = "",
                failed = false
            )
            _status.value = LauncherPinStatus(
                enabled = true,
                launcherPackage = _status.value.launcherPackage,
                failure = "Default launcher not resolved"
            )
            return@withLock
        }
        val available = availableCpus.filter { it >= 0 }.distinct().sorted()
        val effective = LauncherPinLogic.effectiveCores(selectedCores, available)
        val maskHex = if (effective.isNotEmpty()) LauncherPinLogic.buildMaskHex(effective, available) else null
        val allMaskNow = LauncherPinLogic.allCoresMaskHex(available)
        if (allMaskNow != null) allMask = allMaskNow

        if (maskHex == null) {
            // No chip selected means no pinning; only release processes this feature actually pinned.
            if (pinned.isNotEmpty()) releaseSavedPinsLocked(logReleased = true)
            failure = ""
            lastLoggedFailureKey = ""
            everPinned = false
            lastPinnedMask = emptySet()
            scheduler.step(
                nowMs = nowMs,
                enabled = true,
                screenOn = true,
                foregroundPackage = foregroundPackage,
                launcherPackage = t.packageName,
                maskKey = "",
                failed = false
            )
            _status.value = LauncherPinStatus(
                enabled = true,
                launcherPackage = t.packageName,
                requestedCpus = emptySet(),
                actualCpuLists = emptyList(),
                pidCount = 0,
                threadCount = 0,
                active = false,
                failure = ""
            )
            return@withLock
        }
        val targetList = LauncherPinLogic.formatCpuList(effective)
        val maskKey = "$maskHex|$targetList|${available.joinToString(",")}"
        val action = scheduler.step(
            nowMs = nowMs,
            enabled = true,
            screenOn = true,
            foregroundPackage = foregroundPackage,
            launcherPackage = t.packageName,
            maskKey = maskKey,
            failed = failure.isNotEmpty()
        )
        if (action == null) return@withLock
        if (action.force && action.reason != LauncherPinLogic.ActionReason.REAPPLY_DELAY &&
            action.reason != LauncherPinLogic.ActionReason.VERIFY
        ) {
            failure = ""
        }
        applyLocked(t, effective, maskHex, targetList, allMask, action)
    }

    private suspend fun applyLocked(
        t: ForegroundPriorityLogic.LauncherTarget,
        targetCpus: Set<Int>,
        maskHex: String,
        targetList: String,
        allMaskHex: String,
        action: LauncherPinLogic.Action
    ) {
        val script = LauncherPinLogic.buildApplyScript(
            launcherPackage = t.packageName,
            launcherProcess = t.processName,
            targetMaskHex = maskHex,
            targetCpuList = targetList,
            force = action.force
        )
        if (script == null) {
            failure = "Invalid launcher package name ${t.packageName}"
            publishApplyFailure(t, targetCpus)
            return
        }
        val res = try {
            shell.exec(script)
        } catch (_: Throwable) {
            null
        }
        if (res == null) {
            failure = "Root shell unavailable"
            publishApplyFailure(t, targetCpus)
            return
        }
        val parsed = LauncherPinLogic.parseApplyOutput(res.stdout)
        val outcome = LauncherPinLogic.evaluateApply(parsed, targetCpus, t.packageName)
        val previousPids = pinned.keys.toSet()
        val currentPids = outcome.processes.keys
        val it = pinned.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key !in currentPids) it.remove()
        }
        for ((pid, name) in outcome.processes) {
            if (pid in outcome.goodPids) {
                pinned[pid] = name
            }
        }
        saveLocked()

        if (outcome.failure.isNotEmpty()) {
            failure = outcome.failure
            if (outcome.tasksetRan) everPinned = true
            _status.value = LauncherPinStatus(
                enabled = true,
                launcherPackage = t.packageName,
                requestedCpus = targetCpus,
                actualCpuLists = outcome.actualCpuLists,
                pidCount = outcome.processes.size,
                threadCount = outcome.threadCount,
                active = false,
                failure = failure
            )
            val key = "${t.packageName}|$maskHex|$failure"
            if (key != lastLoggedFailureKey) {
                lastLoggedFailureKey = key
                log(LogLevel.ERROR, LauncherPinLogic.TAG, "Failed: $failure")
            }
            return
        }

        failure = ""
        lastLoggedFailureKey = ""
        _status.value = LauncherPinStatus(
            enabled = true,
            launcherPackage = t.packageName,
            requestedCpus = targetCpus,
            actualCpuLists = outcome.actualCpuLists,
            pidCount = outcome.processes.size,
            threadCount = outcome.threadCount,
            active = true,
            failure = ""
        )
        val maskChanged = lastPinnedMask != targetCpus
        val firstPin = !everPinned || maskChanged || previousPids.none { it in outcome.goodPids }
        if (outcome.tasksetRan) {
            val cpuText = LauncherPinLogic.formatCpuList(targetCpus)
            if (firstPin) {
                log(
                    LogLevel.INFO,
                    LauncherPinLogic.TAG,
                    "Pinned launcher ${t.packageName} to CPUs $cpuText (${outcome.processes.size} process(es), ${outcome.threadCount} threads)."
                )
            } else {
                val why = when (action.reason) {
                    LauncherPinLogic.ActionReason.HOME_TRANSITION -> "returned home"
                    LauncherPinLogic.ActionReason.REAPPLY_DELAY -> "post-home re-apply"
                    LauncherPinLogic.ActionReason.VERIFY -> "affinity reset or new thread"
                    LauncherPinLogic.ActionReason.WAKE -> "screen on"
                    LauncherPinLogic.ActionReason.CONFIG_CHANGE -> "chips changed"
                    LauncherPinLogic.ActionReason.LAUNCHER_CHANGE -> "launcher changed"
                }
                log(
                    LogLevel.INFO,
                    LauncherPinLogic.TAG,
                    "Re-applied after reset ($why): ${t.packageName} -> CPUs $cpuText (${outcome.processes.size} process(es), ${outcome.threadCount} threads)."
                )
            }
        }
        everPinned = true
        lastPinnedMask = targetCpus
    }

    private fun publishApplyFailure(t: ForegroundPriorityLogic.LauncherTarget, targetCpus: Set<Int>) {
        val key = "${t.packageName}|${LauncherPinLogic.formatCpuList(targetCpus)}|$failure"
        _status.value = LauncherPinStatus(
            enabled = true,
            launcherPackage = t.packageName,
            requestedCpus = targetCpus,
            active = false,
            failure = failure
        )
        if (key != lastLoggedFailureKey) {
            lastLoggedFailureKey = key
            log(LogLevel.ERROR, LauncherPinLogic.TAG, "Failed: $failure")
        }
    }
}
