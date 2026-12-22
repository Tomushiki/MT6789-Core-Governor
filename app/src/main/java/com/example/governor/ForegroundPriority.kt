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
import android.content.Intent
import android.content.pm.PackageManager
import com.example.root.RootShell
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val FP_WHITESPACE_REGEX = Regex("\\s+")

/**
 * Pure logic for v6.1.0 foreground / launcher / background-hog nice priority.
 * Android's toybox `renice -n INCREMENT` adds an increment to the current nice, so every operation is
 * converted to a delta from the nice value the thread has right now (read from /proc/<pid>/task/<tid>/stat).
 */
object ForegroundPriorityLogic {
    const val PREF_NAME = "foreground_priority"
    const val PREF_KEY = "saved"

    const val DEFAULT_FG_NICE = -6
    const val DEFAULT_HOG_NICE = 10
    const val MIN_FG_NICE = -10
    const val MAX_FG_NICE = -1
    const val MIN_HOG_NICE = 1
    const val MAX_HOG_NICE = 19
    /** v6.1.2: Hardware Composer gets its own tier above foreground/launcher/hogs, never -20. */
    const val DEFAULT_HWC_NICE = -10
    const val MIN_HWC_NICE = -15
    const val MAX_HWC_NICE = -1
    /** Cap for the Hardware Composer lookup retry backoff (2 s doubling up to 3 min). */
    const val HWC_RETRY_MAX_MS = 180_000L

    /** How often the applied values are checked and re-applied if Android changed them (5-10 s). */
    const val REAPPLY_MS = 6_000L
    /** The default launcher is re-resolved every few minutes and whenever the foreground package changes. */
    const val LAUNCHER_RECHECK_MS = 180_000L
    /** Retry interval while a newly launched / restarted process has not appeared yet. */
    const val LOOKUP_RETRY_MS = 2_000L
    /** At most this many renice commands per root shell exchange. */
    const val RENICE_BATCH_MAX = 64

    const val ENTRY_SEP = '\u001F'
    const val OK_PREFIX = "__FP_OK_"

    val PROTECTED = setOf(
        "surfaceflinger", "system_server", "audioserver", "init", "lmkd", "zygote", "zygote64"
    )

    private val TOKEN_RE = Regex("^[A-Za-z0-9_][A-Za-z0-9_.:]*$")

    enum class Role { FOREGROUND, LAUNCHER, HOG, HWC }

    data class LauncherTarget(val packageName: String, val processName: String)

    data class DesiredTarget(val pid: Int, val role: Role, val nice: Int)

    data class SavedNice(val pid: Int, val tid: Int, val original: Int, val comm: String)

    data class ThreadSnapshot(val pid: Int, val tid: Int, val nice: Int, val comm: String)

    data class ProcessSnapshot(val pid: Int, val comm: String)

    data class ProcScan(
        val procs: Map<Int, ProcessSnapshot>,
        val threads: Map<Int, List<ThreadSnapshot>>
    )

    fun clampFgNice(value: Int): Int = value.coerceIn(MIN_FG_NICE, MAX_FG_NICE)

    fun clampHogNice(value: Int): Int = value.coerceIn(MIN_HOG_NICE, MAX_HOG_NICE)

    fun clampHwcNice(value: Int): Int = value.coerceIn(MIN_HWC_NICE, MAX_HWC_NICE)

    fun isValidToken(value: String): Boolean = TOKEN_RE.matches(value)

    /**
     * Android's ApplicationInfo.processName is usually the package name, or starts with ':' for a secondary
     * process. Turn it into the full process name as it appears in /proc/<pid>/cmdline.
     */
    fun launcherProcessName(packageName: String, processName: String?): String {
        val pkg = packageName.trim()
        val proc = processName?.trim().orEmpty()
        if (pkg.isEmpty()) return proc
        if (proc.isEmpty() || proc == pkg) return pkg
        if (proc.startsWith(":")) return pkg + proc
        if (proc.startsWith("$pkg:")) return proc
        if (proc.contains('.')) return proc
        return pkg
    }

    /** /proc comm is limited to 15 bytes, so compare both the head and the tail like HogPinner does. */
    fun commMatches(comm: String, name: String): Boolean {
        if (comm.isEmpty() || name.isEmpty()) return false
        return comm == name || name.take(15) == comm || name.takeLast(15) == comm
    }

    fun matchesAnyPackage(comm: String, packages: Set<String>): Boolean =
        packages.any { pkg ->
            pkg.isNotBlank() && (commMatches(comm, pkg) || comm.startsWith(pkg.take(15) + ":"))
        }

    fun isProtectedName(comm: String): Boolean = PROTECTED.any { it == comm }

    /**
     * Strong, exact Hardware Composer names. "composer" alone is only accepted as the whole
     * executable name, never as a substring, so unrelated processes are not pulled in.
     */
    private val HWC_EXACT_NAMES = setOf(
        "hwc", "hwcomposer", "hwc-service", "composer", "composer-service", "composer3-service"
    )
    private val HWC_PREFIXES = listOf("android.hardware.graphics.composer")
    private val HWC_SUFFIXES = listOf(
        ".display.composer-service",
        ".display.composer3-service",
        ".graphics.composer-service",
        ".graphics.composer3-service"
    )

    /**
     * True for the Android Composer HAL and vendor display composer services, e.g.
     * `android.hardware.graphics.composer@2.4-service`, `android.hardware.graphics.composer3-service`,
     * `vendor.qti.hardware.display.composer-service`, `vendor.mediatek.hardware.display.composer-service`.
     * Takes a /proc cmdline first token (a path is allowed) or a bare comm.
     */
    fun isHwcProcessName(rawName: String): Boolean {
        val name = rawName.substringBefore('\u0000').substringAfterLast('/').trim()
        if (name.isEmpty() || name.length > 128) return false
        if (name in HWC_EXACT_NAMES) return true
        if (HWC_PREFIXES.any { name.startsWith(it) }) return true
        if (HWC_SUFFIXES.any { name.endsWith(it) }) return true
        if (!name.endsWith("-service")) return false
        // Vendor-specific composer services keep "composer" plus a display/graphics/hwc hint.
        return name.contains("composer") &&
            (name.contains(".display.") || name.contains(".graphics.") || name.contains("hwc"))
    }

    fun processNameFromStat(stat: String): String? {
        val l = stat.indexOf('(')
        val r = stat.lastIndexOf(')')
        if (l < 0 || r <= l) return null
        return stat.substring(l + 1, r)
    }

    /** Field 19 (nice) is index 16 of the whitespace fields after the ')'. */
    fun niceFromStat(stat: String): Int? {
        val r = stat.lastIndexOf(')')
        if (r < 0) return null
        val rest = stat.substring(r + 1).trim()
        if (rest.isEmpty()) return null
        val parts = rest.split(FP_WHITESPACE_REGEX)
        if (parts.size <= 16) return null
        return parts[16].toIntOrNull()
    }

    /**
     * Decides which pid gets which role. The launcher wins over everything (and is never a hog), then the
     * foreground app, then background hogs. A pid only appears once, so a launcher that is also the current
     * foreground app is reniced once, not twice.
     */
    fun planTargets(
        fgPids: Set<Int>,
        launcherPids: Set<Int>,
        hogPids: Set<Int>,
        fgNice: Int,
        hogNice: Int,
        hwcPids: Set<Int> = emptySet(),
        hwcNice: Int = DEFAULT_HWC_NICE
    ): Map<Int, DesiredTarget> {
        val f = clampFgNice(fgNice)
        val h = clampHogNice(hogNice)
        val x = clampHwcNice(hwcNice)
        val out = LinkedHashMap<Int, DesiredTarget>()
        for (pid in hogPids) if (pid > 0) out[pid] = DesiredTarget(pid, Role.HOG, h)
        for (pid in fgPids) if (pid > 0) out[pid] = DesiredTarget(pid, Role.FOREGROUND, f)
        for (pid in launcherPids) if (pid > 0) out[pid] = DesiredTarget(pid, Role.LAUNCHER, f)
        // Hardware Composer is applied last so it wins over foreground, launcher and hog roles.
        for (pid in hwcPids) if (pid > 0) out[pid] = DesiredTarget(pid, Role.HWC, x)
        return out
    }

    /** Pids whose saved nice values must be restored because they are no longer desired. */
    fun pidsToRestore(trackedPids: Set<Int>, desired: Map<Int, DesiredTarget>): Set<Int> =
        trackedPids - desired.keys

    fun encodeSaved(value: SavedNice): String =
        "${value.pid}$ENTRY_SEP${value.tid}$ENTRY_SEP${value.original}$ENTRY_SEP${value.comm}"

    fun decodeSaved(encoded: String): SavedNice? {
        val parts = encoded.split(ENTRY_SEP, limit = 4)
        if (parts.size < 4) return null
        val pid = parts[0].toIntOrNull() ?: return null
        val tid = parts[1].toIntOrNull() ?: return null
        val original = parts[2].toIntOrNull() ?: return null
        if (pid <= 0 || tid <= 0) return null
        return SavedNice(pid, tid, original, parts[3])
    }

    fun buildReniceCommand(tid: Int, delta: Int): String = "renice -n $delta -p $tid"

    fun buildReniceBatchScript(tids: List<Int>, commands: List<String>): String {
        val sb = StringBuilder(commands.size * 56)
        val count = minOf(tids.size, commands.size)
        for (i in 0 until count) {
            sb.append(commands[i]).append(" >/dev/null 2>&1 && echo ")
                .append(OK_PREFIX).append(tids[i]).append("; ")
        }
        return sb.toString()
    }

    fun parseReniceBatchOk(stdout: String): Set<Int> {
        val ok = HashSet<Int>()
        for (line in stdout.lineSequence()) {
            val l = line.trim()
            if (!l.startsWith(OK_PREFIX)) continue
            l.substring(OK_PREFIX.length).toIntOrNull()?.let { ok.add(it) }
        }
        return ok
    }

    /**
     * Resolves the system default HOME launcher. Shared by foreground priority and launcher core pinning so
     * the launcher can be followed even when foreground priority is switched off.
     */
    fun resolveDefaultLauncher(context: Context): LauncherTarget? {
        return try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            @Suppress("DEPRECATION")
            val resolved = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) ?: return null
            val info = resolved.activityInfo ?: return null
            val pkg = info.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg == "android") return null
            val proc = info.applicationInfo?.processName ?: info.processName
            val processName = launcherProcessName(pkg, proc)
            if (processName.isEmpty()) return null
            LauncherTarget(pkg, processName)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * One shell exchange that finds all processes of the foreground package (package itself and
     * package:xxx), the resolved default launcher process and, when [includeHwc] is set, Hardware
     * Composer candidates. HWC candidates are printed as `C|pid|cmdline` and filtered in Kotlin by
     * [isHwcProcessName], so the shell only pre-filters on plausible comm prefixes.
     *
     * v8.1.0: /proc/<pid>/comm is at most 15 chars and Android may keep the head or the tail of a long
     * process name. The comm pre-filter therefore matches both the 15-char head and the 15-char tail, and
     * the candidate is always confirmed against /proc/<pid>/cmdline. When [launcherPackage] is given,
     * every process of that package (package itself and package:*) is returned as `L|pid`.
     */
    fun buildPidLookupScript(
        fgPkg: String?,
        launcherProcess: String?,
        includeHwc: Boolean = false,
        launcherPackage: String? = null
    ): String? {
        val fg = fgPkg?.trim().orEmpty().takeIf { isValidToken(it) }
        val lp = launcherProcess?.trim().orEmpty().takeIf { isValidToken(it) }
        val lpkg = launcherPackage?.trim().orEmpty().takeIf { isValidToken(it) }
        if (fg == null && lp == null && lpkg == null && !includeHwc) return null
        val sb = StringBuilder(512)
        if (fg != null || lp != null || lpkg != null) {
            val patterns = LinkedHashSet<String>()
            fun addCommPatterns(name: String) {
                patterns.add(name.take(15) + "*")
                patterns.add("*" + name.takeLast(15))
            }
            if (fg != null) addCommPatterns(fg)
            if (lp != null) addCommPatterns(lp)
            if (lpkg != null) addCommPatterns(lpkg)
            sb.append("for p in /proc/[0-9]*; do ")
                .append("pid=${'$'}{p##*/}; ")
                .append("c=''; IFS= read -r c 2>/dev/null < \"${'$'}p/comm\" || continue; ")
                .append("case \"${'$'}c\" in ").append(patterns.joinToString("|")).append(") ;; *) continue ;; esac; ")
                .append("name=${'$'}(tr '\\0' '\\n' < \"${'$'}p/cmdline\" 2>/dev/null | head -n 1); ")
                .append("[ -n \"${'$'}name\" ] || name=\"${'$'}c\"; ")
            if (fg != null) {
                sb.append("case \"${'$'}name\" in ").append(fg).append('|').append(fg).append(":*) ")
                    .append("printf 'FG|%s\\n' \"${'$'}pid\";; esac; ")
            }
            if (lp != null || lpkg != null) {
                val alts = LinkedHashSet<String>()
                if (lpkg != null) {
                    alts.add(lpkg)
                    alts.add(lpkg + ":*")
                }
                if (lp != null) alts.add(lp)
                sb.append("case \"${'$'}name\" in ").append(alts.joinToString("|")).append(") ")
                    .append("printf 'L|%s\\n' \"${'$'}pid\";; esac; ")
            }
            sb.append("done")
        }
        if (includeHwc) {
            if (sb.isNotEmpty()) sb.append("; ")
            sb.append("for p in /proc/[0-9]*; do ")
                .append("pid=${'$'}{p##*/}; ")
                .append("c=''; IFS= read -r c 2>/dev/null < \"${'$'}p/comm\" || continue; ")
                .append("case \"${'$'}c\" in android.hardware*|composer*|hwc*|vendor.*) ;; *) continue ;; esac; ")
                .append("name=${'$'}(tr '\\0' '\\n' < \"${'$'}p/cmdline\" 2>/dev/null | head -n 1); ")
                .append("[ -n \"${'$'}name\" ] || name=\"${'$'}c\"; ")
                .append("case \"${'$'}name\" in *composer*|*hwc*|*HWC*) ")
                .append("printf 'C|%s|%s\\n' \"${'$'}pid\" \"${'$'}name\";; esac; ")
                .append("done")
        }
        return sb.toString()
    }

    fun parsePidLookup(stdout: String): Pair<Set<Int>, Set<Int>> {
        val fg = HashSet<Int>()
        val launcher = HashSet<Int>()
        for (line in stdout.lineSequence()) {
            val l = line.trim()
            if (l.startsWith("FG|")) {
                l.substring(3).toIntOrNull()?.let { if (it > 0) fg.add(it) }
            } else if (l.startsWith("L|")) {
                l.substring(2).toIntOrNull()?.let { if (it > 0) launcher.add(it) }
            }
        }
        return fg to launcher
    }

    /** Reads the `C|pid|cmdline` lines and keeps only strict Hardware Composer matches. */
    fun parseHwcLookup(stdout: String): Set<Int> {
        val out = HashSet<Int>()
        for (line in stdout.lineSequence()) {
            val l = line.trim()
            if (!l.startsWith("C|")) continue
            val parts = l.split('|', limit = 3)
            if (parts.size < 3) continue
            val pid = parts[1].toIntOrNull() ?: continue
            if (pid <= 0) continue
            if (isHwcProcessName(parts[2])) out.add(pid)
        }
        return out
    }

    /** One shell exchange that prints every thread's /proc stat and nice for the given pids. */
    fun buildThreadScanScript(pids: Set<Int>): String? {
        val list = pids.filter { it > 0 }.distinct().sorted().joinToString(" ")
        if (list.isEmpty()) return null
        return "for p in $list; do " +
            "[ -d \"/proc/${'$'}p/task\" ] || continue; " +
            "stat=''; IFS= read -r stat 2>/dev/null < \"/proc/${'$'}p/stat\"; " +
            "[ -n \"${'$'}stat\" ] && printf 'P|%s|%s\\n' \"${'$'}p\" \"${'$'}stat\"; " +
            "for t in /proc/${'$'}p/task/*; do " +
            "tid=${'$'}{t##*/}; " +
            "case \"${'$'}tid\" in ''|*[!0-9]*) continue ;; esac; " +
            "ts=''; IFS= read -r ts 2>/dev/null < \"${'$'}t/stat\"; " +
            "[ -n \"${'$'}ts\" ] && printf 'T|%s|%s|%s\\n' \"${'$'}p\" \"${'$'}tid\" \"${'$'}ts\"; " +
            "done; done"
    }

    fun parseThreadScan(stdout: String): ProcScan {
        val procs = HashMap<Int, ProcessSnapshot>()
        val threads = HashMap<Int, MutableList<ThreadSnapshot>>()
        val fallbackComm = HashMap<Int, String>()
        for (raw in stdout.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (line.startsWith("P|")) {
                val parts = line.split('|', limit = 3)
                if (parts.size == 3) {
                    val pid = parts[1].toIntOrNull()
                    val comm = processNameFromStat(parts[2])
                    if (pid != null && pid > 0 && comm != null) {
                        procs[pid] = ProcessSnapshot(pid, comm)
                    }
                }
            } else if (line.startsWith("T|")) {
                val parts = line.split('|', limit = 4)
                if (parts.size == 4) {
                    val pid = parts[1].toIntOrNull()
                    val tid = parts[2].toIntOrNull()
                    val nice = niceFromStat(parts[3])
                    val comm = processNameFromStat(parts[3])
                    if (pid != null && tid != null && nice != null && pid > 0 && tid > 0) {
                        threads.getOrPut(pid) { ArrayList() }
                            .add(ThreadSnapshot(pid, tid, nice, comm.orEmpty()))
                        if (!comm.isNullOrEmpty()) fallbackComm[pid] = comm
                    }
                }
            }
        }
        for ((pid, _) in threads) {
            if (procs.containsKey(pid)) continue
            val comm = fallbackComm[pid] ?: continue
            procs[pid] = ProcessSnapshot(pid, comm)
        }
        return ProcScan(procs, threads)
    }
}

/**
 * Applies foreground / launcher / background-hog nice values through one shared root shell.
 * Original nice values are persisted in SharedPreferences (like orchestrator_pins) before anything is changed,
 * so a killed app can still restore them on the next start.
 */
class ForegroundPriorityController(
    private val context: Context,
    private val shell: RootShell,
    private val log: (String) -> Unit = {}
) {
    private val prefs = context.getSharedPreferences(
        ForegroundPriorityLogic.PREF_NAME,
        Context.MODE_PRIVATE
    )
    private val mutex = Mutex()
    private val originals = LinkedHashMap<Long, ForegroundPriorityLogic.SavedNice>()
    private var loaded = false

    private var lastFgPkg = ""
    private var fgPids: Set<Int> = emptySet()
    private var launcherPids: Set<Int> = emptySet()
    private var hwcPids: Set<Int> = emptySet()
    private var forceHwcLookup = true
    private var lastHwcLookupMs = 0L
    private var hwcLookupFailures = 0
    @Volatile
    private var launcherTarget: ForegroundPriorityLogic.LauncherTarget? = null
    private var lastLauncherResolveMs = 0L
    private var lastLauncherResolveFg = ""
    private var lastLookupMs = 0L
    private var forceLookup = true
    private var lastScanMs = 0L
    private var lastTargetsSignature = ""
    private var lastHogSeq = -1L
    private var hogs: Set<Int> = emptySet()
    private var inactiveRestored = false
    private val tracker = HogTracker()

    private data class ReniceAction(
        val tid: Int,
        val delta: Int,
        val pid: Int,
        val comm: String,
        val targetNice: Int,
        val role: ForegroundPriorityLogic.Role?
    )

    private data class RestorePlan(
        val actions: List<ReniceAction>,
        val removeKeys: Set<Long>,
        val actionKeys: Map<Int, Long>
    )

    /** Process names to keep out of background contention / HogPinner / cpuset-narrowing decisions. */
    fun launcherExclusionNames(): Set<String> {
        val t = launcherTarget ?: return emptySet()
        val out = LinkedHashSet<String>()
        if (t.processName.isNotBlank()) out.add(t.processName)
        if (t.packageName.isNotBlank()) out.add(t.packageName)
        return out
    }

    /** Called when the toggle is switched on, so the launcher and foreground are looked up right away. */
    suspend fun onEnabled() = mutex.withLock {
        loadLocked()
        lastLauncherResolveMs = 0L
        lastScanMs = 0L
        lastTargetsSignature = ""
        forceLookup = true
        forceHwcLookup = true
        lastHwcLookupMs = 0L
        hwcLookupFailures = 0
        inactiveRestored = false
    }

    /** Resolves the default HOME launcher when due (foreground change or every 3 minutes). */
    suspend fun refreshLauncherIfDue(nowMs: Long, fgPkg: String) = mutex.withLock {
        loadLocked()
        refreshLauncherLocked(nowMs, fgPkg)
    }

    private fun refreshLauncherLocked(nowMs: Long, fgPkg: String) {
        val fgChanged = fgPkg.isNotBlank() && fgPkg != lastLauncherResolveFg
        val due = lastLauncherResolveMs == 0L || fgChanged ||
            nowMs - lastLauncherResolveMs >= ForegroundPriorityLogic.LAUNCHER_RECHECK_MS
        if (!due) return
        lastLauncherResolveMs = nowMs
        if (fgPkg.isNotBlank()) lastLauncherResolveFg = fgPkg
        val found = resolveDefaultLauncher() ?: return
        val old = launcherTarget
        if (found != old) {
            launcherTarget = found
            launcherPids = emptySet()
            forceLookup = true
            lastScanMs = 0L
            if (old != null) {
                log("Default launcher changed: ${old.processName} -> ${found.processName}")
            }
        }
    }

    private fun resolveDefaultLauncher(): ForegroundPriorityLogic.LauncherTarget? =
        ForegroundPriorityLogic.resolveDefaultLauncher(context)

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        for (s in prefs.getStringSet(ForegroundPriorityLogic.PREF_KEY, emptySet()).orEmpty()) {
            val e = ForegroundPriorityLogic.decodeSaved(s) ?: continue
            originals[keyOf(e.pid, e.tid)] = e
        }
    }

    private fun saveLocked() {
        val values = originals.values.map { ForegroundPriorityLogic.encodeSaved(it) }.toSet()
        val editor = prefs.edit()
        if (values.isEmpty()) {
            editor.remove(ForegroundPriorityLogic.PREF_KEY)
        } else {
            editor.putStringSet(ForegroundPriorityLogic.PREF_KEY, values)
        }
        editor.commit()
    }

    private fun keyOf(pid: Int, tid: Int): Long =
        (pid.toLong() shl 32) or (tid.toLong() and 0xFFFFFFFFL)

    private fun pidOfKey(key: Long): Int = (key ushr 32).toInt()

    private fun tidOfKey(key: Long): Int = key.toInt()

    private fun removeSavedPid(pid: Int): Boolean {
        var changed = false
        val it = originals.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (pidOfKey(e.key) == pid) {
                it.remove()
                changed = true
            }
        }
        return changed
    }

    private fun signedNice(value: Int): String = if (value > 0) "+$value" else "$value"

    private fun logChanges(actions: List<ReniceAction>, ok: Set<Int>, restored: Boolean) {
        if (ok.isEmpty() || actions.isEmpty()) return
        val counts = LinkedHashMap<Int, Int>()
        val first = HashMap<Int, ReniceAction>()
        for (a in actions) {
            if (a.tid !in ok) continue
            counts[a.pid] = (counts[a.pid] ?: 0) + 1
            if (!first.containsKey(a.pid)) first[a.pid] = a
        }
        for ((pid, count) in counts) {
            val a = first[pid] ?: continue
            val niceText = signedNice(a.targetNice)
            val message = if (restored) {
                "Restored ${a.comm} (pid $pid, $count thread(s), nice $niceText)"
            } else {
                val prefix = when (a.role) {
                    ForegroundPriorityLogic.Role.LAUNCHER -> "Launcher priority"
                    ForegroundPriorityLogic.Role.FOREGROUND -> "Foreground priority"
                    ForegroundPriorityLogic.Role.HOG -> "Background hog"
                    ForegroundPriorityLogic.Role.HWC -> "Hardware Composer priority"
                    null -> "Priority"
                }
                "$prefix: ${a.comm} (pid $pid, $count thread(s), nice $niceText)"
            }
            log(message)
        }
    }

    private suspend fun executeActions(actions: List<ReniceAction>): Set<Int> {
        if (actions.isEmpty()) return emptySet()
        val ok = HashSet<Int>()
        var from = 0
        while (from < actions.size) {
            val to = minOf(from + ForegroundPriorityLogic.RENICE_BATCH_MAX, actions.size)
            val chunk = actions.subList(from, to)
            val tids = chunk.map { it.tid }
            val commands = chunk.map {
                ForegroundPriorityLogic.buildReniceCommand(it.tid, it.delta)
            }
            val script = ForegroundPriorityLogic.buildReniceBatchScript(tids, commands)
            val res = try {
                shell.exec(script)
            } catch (_: Throwable) {
                null
            }
            if (res != null) {
                ok.addAll(ForegroundPriorityLogic.parseReniceBatchOk(res.stdout))
            }
            from = to
        }
        return ok
    }

    private fun planRestoreForPid(
        pid: Int,
        scan: ForegroundPriorityLogic.ProcScan
    ): RestorePlan {
        val keysForPid = originals.keys.filter { pidOfKey(it) == pid }
        if (keysForPid.isEmpty()) {
            return RestorePlan(emptyList(), emptySet(), emptyMap())
        }
        val proc = scan.procs[pid]
        if (proc == null) {
            return RestorePlan(emptyList(), keysForPid.toSet(), emptyMap())
        }
        val savedComm = originals.values.firstOrNull { it.pid == pid }?.comm.orEmpty()
        if (savedComm.isNotEmpty() && proc.comm != savedComm &&
            !ForegroundPriorityLogic.commMatches(proc.comm, savedComm)
        ) {
            // The pid now belongs to another process: never touch it, just forget the old record.
            return RestorePlan(emptyList(), keysForPid.toSet(), emptyMap())
        }
        val threads = scan.threads[pid].orEmpty()
        val baseline = originals[keyOf(pid, pid)]?.original
        val existingTids = threads.map { it.tid }.toSet()
        val remove = HashSet<Long>()
        for (k in keysForPid) {
            if (tidOfKey(k) !in existingTids) remove.add(k)
        }
        val actions = ArrayList<ReniceAction>()
        val actionKeys = HashMap<Int, Long>()
        for (t in threads) {
            val k = keyOf(pid, t.tid)
            val saved = originals[k]
            val orig = saved?.original ?: baseline ?: continue
            if (t.nice != orig) {
                actions.add(
                    ReniceAction(
                        tid = t.tid,
                        delta = orig - t.nice,
                        pid = pid,
                        comm = proc.comm,
                        targetNice = orig,
                        role = null
                    )
                )
                if (saved != null) actionKeys[t.tid] = k
            } else if (saved != null) {
                remove.add(k)
            }
        }
        return RestorePlan(actions, remove, actionKeys)
    }

    private suspend fun restoreAllLocked() {
        if (originals.isNotEmpty()) {
            val pids = originals.keys.map { pidOfKey(it) }.distinct()
            val script = ForegroundPriorityLogic.buildThreadScanScript(pids.toSet())
            if (script != null) {
                val res = try {
                    shell.exec(script)
                } catch (_: Throwable) {
                    null
                }
                if (res != null) {
                    val scan = ForegroundPriorityLogic.parseThreadScan(res.stdout)
                    var changed = false
                    val actions = ArrayList<ReniceAction>()
                    val actionKeys = HashMap<Int, Long>()
                    for (pid in pids) {
                        val plan = planRestoreForPid(pid, scan)
                        for (k in plan.removeKeys) {
                            if (originals.remove(k) != null) changed = true
                        }
                        actions.addAll(plan.actions)
                        actionKeys.putAll(plan.actionKeys)
                    }
                    val ok = executeActions(actions)
                    if (ok.isNotEmpty()) {
                        logChanges(actions, ok, restored = true)
                        for ((tid, key) in actionKeys) {
                            if (tid in ok && originals.remove(key) != null) changed = true
                        }
                    }
                    if (changed) saveLocked()
                }
            }
        }
        tracker.reset()
        hogs = emptySet()
        fgPids = emptySet()
        launcherPids = emptySet()
        hwcPids = emptySet()
        lastFgPkg = ""
        lastScanMs = 0L
        lastTargetsSignature = ""
        lastHogSeq = -1L
        lastLauncherResolveMs = 0L
        lastLauncherResolveFg = ""
        forceLookup = true
        forceHwcLookup = true
        lastHwcLookupMs = 0L
        hwcLookupFailures = 0
        inactiveRestored = true
    }

    /** Restores every saved original nice and clears runtime state (toggle off, screen off, service stop). */
    suspend fun restoreAll() = mutex.withLock {
        loadLocked()
        restoreAllLocked()
    }

    private fun hogExcludedName(
        name: String?,
        target: ForegroundPriorityLogic.LauncherTarget?,
        priorityPackages: Set<String>,
        gamePackages: Set<String>
    ): Boolean {
        if (name.isNullOrBlank()) return false
        if (ForegroundPriorityLogic.isProtectedName(name)) return true
        if (ForegroundPriorityLogic.matchesAnyPackage(name, priorityPackages)) return true
        if (ForegroundPriorityLogic.matchesAnyPackage(name, gamePackages)) return true
        if (target != null) {
            if (ForegroundPriorityLogic.commMatches(name, target.processName) ||
                ForegroundPriorityLogic.commMatches(name, target.packageName)
            ) return true
        }
        return false
    }

    suspend fun tick(
        nowMs: Long,
        fgEnabled: Boolean,
        hwcEnabled: Boolean,
        screenInteractive: Boolean,
        sleepSaving: Boolean,
        fgPkg: String,
        fgNice: Int,
        hogNice: Int,
        hwcNice: Int,
        hogPct: Float,
        usage: Map<Int, Float>,
        names: Map<Int, String>,
        sampleSeq: Long,
        ownPid: Int,
        priorityPackages: Set<String>,
        gamePackages: Set<String>
    ) = mutex.withLock {
        loadLocked()
        if ((!fgEnabled && !hwcEnabled) || !screenInteractive || sleepSaving) {
            if (!inactiveRestored) restoreAllLocked()
            return@withLock
        }
        inactiveRestored = false

        if (fgEnabled) {
            refreshLauncherLocked(nowMs, fgPkg)
        } else {
            // The foreground/launcher/hog side is off: let the restore path put its pids back.
            fgPids = emptySet()
            launcherPids = emptySet()
            hogs = emptySet()
            tracker.reset()
        }
        if (!hwcEnabled) {
            hwcPids = emptySet()
            forceHwcLookup = false
            hwcLookupFailures = 0
        }

        val fgTarget = ForegroundPriorityLogic.clampFgNice(fgNice)
        val hogTarget = ForegroundPriorityLogic.clampHogNice(hogNice)
        val hwcTarget = ForegroundPriorityLogic.clampHwcNice(hwcNice)

        if (fgEnabled && fgPkg.isNotBlank() && fgPkg != lastFgPkg) {
            lastFgPkg = fgPkg
            fgPids = emptySet()
            forceLookup = true
            lastScanMs = 0L
        }

        val missingFg = fgEnabled && fgPkg.isNotBlank() && fgPids.isEmpty()
        val missingLauncher = fgEnabled && launcherTarget != null && launcherPids.isEmpty()
        val retryDue = nowMs - lastLookupMs >= ForegroundPriorityLogic.LOOKUP_RETRY_MS
        // A missing HWC process backs off (2 s doubling, capped at 3 min) instead of probing forever.
        val hwcRetryDelayMs = minOf(
            ForegroundPriorityLogic.LOOKUP_RETRY_MS shl hwcLookupFailures.coerceAtMost(7),
            ForegroundPriorityLogic.HWC_RETRY_MAX_MS
        )
        val hwcDue = hwcEnabled &&
            (forceHwcLookup || (hwcPids.isEmpty() && nowMs - lastHwcLookupMs >= hwcRetryDelayMs))
        val fgLookupDue = fgEnabled && (forceLookup || ((missingFg || missingLauncher) && retryDue))
        if (fgLookupDue || hwcDue) {
            val script = ForegroundPriorityLogic.buildPidLookupScript(
                fgPkg.takeIf { fgEnabled && it.isNotBlank() },
                launcherTarget?.processName?.takeIf { fgEnabled },
                includeHwc = hwcDue
            )
            if (script == null) {
                forceLookup = false
                forceHwcLookup = false
            } else {
                val res = try {
                    shell.exec(script)
                } catch (_: Throwable) {
                    null
                }
                lastLookupMs = nowMs
                forceLookup = false
                if (res != null && (res.isSuccess || res.stdout.isNotBlank())) {
                    if (fgLookupDue) {
                        val (fgFound, launcherFound) = ForegroundPriorityLogic.parsePidLookup(res.stdout)
                        fgPids = fgFound
                        launcherPids = launcherFound
                        lastScanMs = 0L
                    }
                    if (hwcDue) {
                        lastHwcLookupMs = nowMs
                        forceHwcLookup = false
                        val found = ForegroundPriorityLogic.parseHwcLookup(res.stdout)
                        if (found.isEmpty()) {
                            hwcLookupFailures++
                        } else {
                            hwcLookupFailures = 0
                            if (found != hwcPids) {
                                hwcPids = found
                                lastScanMs = 0L
                            }
                        }
                    }
                } else if (hwcDue) {
                    lastHwcLookupMs = nowMs
                    forceHwcLookup = false
                    hwcLookupFailures++
                }
            }
        }

        // Background hogs follow the same HogTracker lifecycle as HogPinner, on each fresh sample.
        if (usage.isEmpty()) {
            hogs = tracker.step(emptyMap(), hogPct)
            lastHogSeq = sampleSeq
        } else if (sampleSeq != lastHogSeq) {
            lastHogSeq = sampleSeq
            val currentLauncher = launcherTarget
            val filtered = usage.filterKeys { pid ->
                pid != ownPid && pid !in fgPids && pid !in launcherPids && pid !in hwcPids &&
                    !hogExcludedName(names[pid], currentLauncher, priorityPackages, gamePackages)
            }
            hogs = tracker.step(filtered, hogPct)
        }

        val signature = buildString {
            append(fgEnabled).append('|').append(hwcEnabled).append('|')
            append(fgTarget).append('|').append(hogTarget).append('|').append(hwcTarget).append('|')
            append(fgPids.sorted().joinToString(",")).append('|')
            append(launcherPids.sorted().joinToString(",")).append('|')
            append(hwcPids.sorted().joinToString(",")).append('|')
            append(hogs.sorted().joinToString(","))
        }
        val trackedPids = originals.keys.map { pidOfKey(it) }.toSet()
        val desiredPids = fgPids + launcherPids + hogs + hwcPids
        val scanPids = desiredPids + trackedPids
        val due = lastScanMs == 0L || nowMs - lastScanMs >= ForegroundPriorityLogic.REAPPLY_MS ||
            signature != lastTargetsSignature
        if (!due) return@withLock
        lastScanMs = nowMs
        lastTargetsSignature = signature

        val scanScript = ForegroundPriorityLogic.buildThreadScanScript(scanPids) ?: return@withLock
        val scanRes = try {
            shell.exec(scanScript)
        } catch (_: Throwable) {
            null
        }
        if (scanRes == null) return@withLock
        val scan = ForegroundPriorityLogic.parseThreadScan(scanRes.stdout)
        var prefsChanged = false

        // Forget processes that are gone and force a fresh lookup if a desired process vanished/restarted.
        val gonePids = scanPids.filter { it !in scan.procs }.toSet()
        if (gonePids.isNotEmpty()) {
            for (pid in gonePids) {
                if (removeSavedPid(pid)) prefsChanged = true
            }
            if (fgPids.any { it in gonePids }) {
                fgPids = fgPids - gonePids
                forceLookup = true
            }
            if (launcherPids.any { it in gonePids }) {
                launcherPids = launcherPids - gonePids
                forceLookup = true
            }
            if (hwcPids.any { it in gonePids }) {
                // Hardware Composer restarted (or died): look its new pid up right away.
                hwcPids = hwcPids - gonePids
                forceHwcLookup = true
                lastHwcLookupMs = 0L
                hwcLookupFailures = 0
            }
            if (hogs.any { it in gonePids }) hogs = hogs - gonePids
        }

        val desired = ForegroundPriorityLogic.planTargets(
            fgPids = fgPids,
            launcherPids = launcherPids,
            hogPids = hogs,
            fgNice = fgTarget,
            hogNice = hogTarget,
            hwcPids = hwcPids,
            hwcNice = hwcTarget
        )
        val validDesired = HashMap<Int, ForegroundPriorityLogic.DesiredTarget>()
        val currentLauncher = launcherTarget
        for ((pid, target) in desired) {
            if (pid == ownPid) continue
            val proc = scan.procs[pid] ?: continue
            val comm = proc.comm
            if (ForegroundPriorityLogic.isProtectedName(comm)) continue
            if (ForegroundPriorityLogic.matchesAnyPackage(comm, priorityPackages)) continue
            if (ForegroundPriorityLogic.matchesAnyPackage(comm, gamePackages)) continue
            if (target.role != ForegroundPriorityLogic.Role.LAUNCHER && currentLauncher != null) {
                if (ForegroundPriorityLogic.commMatches(comm, currentLauncher.processName) ||
                    ForegroundPriorityLogic.commMatches(comm, currentLauncher.packageName)
                ) continue
            }
            validDesired[pid] = target
        }

        // Remember original nice values for every thread we are about to touch (persist before changing anything).
        for (pid in validDesired.keys) {
            val threads = scan.threads[pid].orEmpty()
            if (threads.isEmpty()) continue
            val comm = scan.procs[pid]?.comm ?: threads.first().comm
            // If the pid was reused by another process, forget the old process' saved nice values first.
            val staleKeys = originals.keys.filter { key ->
                if (pidOfKey(key) != pid) return@filter false
                val savedComm = originals[key]?.comm.orEmpty()
                savedComm.isNotEmpty() && !ForegroundPriorityLogic.commMatches(comm, savedComm)
            }
            for (key in staleKeys) {
                if (originals.remove(key) != null) prefsChanged = true
            }
            val alreadySaved = originals.keys.any { pidOfKey(it) == pid }
            val mainThread = threads.firstOrNull { it.tid == pid }
            val baseline = originals[keyOf(pid, pid)]?.original ?: mainThread?.nice ?: threads.first().nice
            for (t in threads) {
                val k = keyOf(pid, t.tid)
                if (!originals.containsKey(k)) {
                    // On the first touch every thread keeps its own original nice. A thread created later already
                    // inherited the process nice we applied, so it restores to the process' saved baseline.
                    val orig = if (alreadySaved && t.tid != pid) baseline else t.nice
                    originals[k] = ForegroundPriorityLogic.SavedNice(pid, t.tid, orig, comm)
                    prefsChanged = true
                }
            }
        }
        if (prefsChanged) {
            saveLocked()
            prefsChanged = false
        }

        val applyActions = ArrayList<ReniceAction>()
        for ((pid, target) in validDesired) {
            val comm = scan.procs[pid]?.comm ?: continue
            for (t in scan.threads[pid].orEmpty()) {
                if (t.nice != target.nice) {
                    applyActions.add(
                        ReniceAction(
                            tid = t.tid,
                            delta = target.nice - t.nice,
                            pid = pid,
                            comm = comm,
                            targetNice = target.nice,
                            role = target.role
                        )
                    )
                }
            }
        }

        val trackedNow = originals.keys.map { pidOfKey(it) }.toSet()
        val restorePids = ForegroundPriorityLogic.pidsToRestore(trackedNow, validDesired)
        val restoreActions = ArrayList<ReniceAction>()
        val restoreKeys = HashMap<Int, Long>()
        for (pid in restorePids) {
            val plan = planRestoreForPid(pid, scan)
            for (k in plan.removeKeys) {
                if (originals.remove(k) != null) prefsChanged = true
            }
            restoreActions.addAll(plan.actions)
            restoreKeys.putAll(plan.actionKeys)
        }

        val allActions = ArrayList<ReniceAction>(applyActions.size + restoreActions.size)
        allActions.addAll(applyActions)
        allActions.addAll(restoreActions)
        val ok = executeActions(allActions)
        if (ok.isNotEmpty()) {
            logChanges(applyActions, ok, restored = false)
            logChanges(restoreActions, ok, restored = true)
            for ((tid, key) in restoreKeys) {
                if (tid in ok && originals.remove(key) != null) prefsChanged = true
            }
        }
        if (prefsChanged) saveLocked()
    }
}
