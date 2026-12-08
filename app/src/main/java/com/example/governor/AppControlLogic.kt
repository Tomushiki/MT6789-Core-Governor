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

/** What an app may do while it is in the background. */
enum class BgMode {
    /** Stays alive. If it has a wake-up limit and uses it up, it is held until the window ends. */
    KEEP,

    /** Stays in memory but frozen: no CPU. A wake-up limit turns into short thaw slots. */
    FREEZE,

    /** Not allowed to stay: stopped when the screen goes off and blocked from background work. */
    STOP
}

/** One app's rule on the App Control tab. */
data class AppRule(
    val pkg: String,
    val mode: BgMode = BgMode.KEEP,
    /** 0 = normal, 1 = preferred, 2 = favorite (see [AppControlLogic.adjFor]). */
    val priority: Int = 0,
    /** Wake-ups allowed per window. 0 = unlimited for KEEP, never (frozen until opened) for FREEZE. */
    val maxWakes: Int = 0
)

data class AppControlSettings(
    val enabled: Boolean = false,
    val rules: Map<String, AppRule> = emptyMap(),
    /** Length of the wake-up window in minutes. */
    val windowMin: Int = 60,
    /** How long a frozen app is thawed in each of its wake slots, seconds. */
    val thawSec: Int = 20,
    /** Also freeze while the screen is on (off: only while the screen is off). */
    val freezeScreenOn: Boolean = false,
    /** Under real memory pressure, stop the biggest other background apps first. */
    val freeMemFirst: Boolean = false,
    /**
     * v4.6.1: register priority apps with the low-memory killer itself (root helper) and re-assert the rank
     * within a second when the system takes it back. Off = the old way (a /proc write every pass).
     */
    val lmkdProtect: Boolean = true,
    /** v4.6.1: make lmkd wait for a much longer memory stall before it starts killing apps (global). */
    val relaxLmkd: Boolean = false,
    /** v5.2.5: write the kill rank straight into /proc and hold it there (re-checked every second); no lmkd packets. */
    val forceProc: Boolean = true
)

/** Live state of one app on the tab. */
data class AppRuntime(
    val running: Boolean = false,
    val frozen: Boolean = false,
    val held: Boolean = false,
    val wakesUsed: Int = 0,
    val rssMb: Int = 0,
    /** v4.6.1: highest kill rank read back from the app's processes; null = not measured (not running / no helper). */
    val rankMax: Int? = null,
    /** v4.6.1: how many times the system pushed the rank back up since the helper started. */
    val rankReverts: Int = 0,
    /** v4.6.1: the rank was accepted from lmkd itself (not forced through /proc). */
    val rankViaLmkd: Boolean = false
)

data class AppControlStatus(
    val active: Boolean = false,
    val error: String? = null,
    /** "cgroup", "signal" or "" before the first pass. */
    val freezeMethod: String = "",
    val memAvailPct: Int = -1,
    val windowEndsMs: Long = 0L,
    val guardStopped: Int = 0,
    val lastPassMs: Long = 0L,
    val runtime: Map<String, AppRuntime> = emptyMap(),
    /** v4.6.1: "lmkd" (root helper), "proc" (direct writes) or "" (no priority apps). */
    val rankMode: String = "",
    /** v4.6.1: link to lmkd: "", "ok" or "fail <reason>". */
    val lmkdState: String = "",
    /** v4.6.1: the relax-lmkd values are in place. */
    val relaxApplied: Boolean = false,
    /** v4.6.1: lmkd's answer to the last reload request: "", "ok" or "fail ...". */
    val reloadResult: String = ""
)

/** Pure helpers: parsers, command builders and decisions. No Android, no `su`, so tests can cover them. */
object AppControlLogic {
    const val PRIORITY_NONE = 0
    const val PRIORITY_PREFERRED = 1
    const val PRIORITY_FAVORITE = 2

    const val MAX_WAKES = 60
    val WINDOW_CHOICES_MIN = listOf(30, 60, 120)
    val THAW_CHOICES_SEC = listOf(10, 20, 40)

    /** Process list and memory state in one root call. The marker matches [ProcessMonitor.parseMem]. */
    const val SNAP_COMMAND = "ps -A -o PID,UID,RSS,ARGS 2>/dev/null; echo ===MEM===; " +
        "head -n 3 /proc/meminfo 2>/dev/null; cat /proc/pressure/memory 2>/dev/null; true"

    /** Alarm statistics per package; only the lines that carry a wake-up count. */
    const val ALARM_COMMAND = "dumpsys alarm 2>/dev/null | grep -E ' running, [0-9]+ wakeups?:'; true"

    /** Prints `cg` when the cgroup freezer layout exists, otherwise `sig`. */
    const val PROBE_COMMAND = "if ls -d /sys/fs/cgroup/uid_* >/dev/null 2>&1; then echo cg; else echo sig; fi"

    private val PS_LINE = Regex("^\\s*(\\d+)\\s+(\\S+)\\s+(\\d+)\\s+(.+)$")
    private val ALARM_LINE = Regex("^\\s*\\S+:([A-Za-z][A-Za-z0-9_.]*)\\s+\\+\\S+\\s+running,\\s+(\\d+)\\s+wakeups?:")

    /** Kill rank written to oom_score_adj. Lower is harder to kill; 0 means "leave it alone". */
    fun adjFor(priority: Int): Int = when (priority) {
        PRIORITY_FAVORITE -> -800
        PRIORITY_PREFERRED -> -400
        else -> 0
    }

    fun isValidPackage(pkg: String): Boolean = ProcessMonitor.PACKAGE_RE.matches(pkg)

    /**
     * v4.6.2: packages that must never be frozen while the screen is on. System UI and the services it
     * calls synchronously (settings, Play services, providers, OEM power/battery apps) stall when a
     * frozen process holds up a binder call, which froze the battery indicator and other status updates.
     */
    private val SCREEN_ON_NEVER_FREEZE = listOf(
        "com.android.systemui", "com.android.settings", "com.android.phone", "com.android.server",
        "com.android.providers.", "com.android.networkstack", "com.android.bluetooth", "com.android.nfc",
        "com.android.se", "com.android.inputmethod.", "com.google.android.inputmethod",
        "com.android.cellbroadcast", "com.android.emergency", "com.android.shell", "com.android.location",
        "com.android.keychain", "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.google.android.gms", "com.google.android.gsf", "com.android.vending",
        "com.mediatek.", "com.transsion.",
        // v5.0.1: providers the shade, lock screen, launcher and Settings call into while you use the phone.
        "com.google.android.googlequicksearchbox", "com.google.android.as", "com.google.android.apps.turbo",
        "com.google.android.ext.", "com.google.android.webview", "com.android.webview",
        "com.google.android.apps.nexuslauncher", "com.android.launcher", "com.google.android.apps.wellbeing",
        "com.google.android.documentsui", "com.android.documentsui", "com.android.carrierconfig",
        "com.google.android.packageinstaller", "com.android.packageinstaller", "com.google.android.setupwizard"
    )

    fun isScreenOnSafeToFreeze(pkg: String): Boolean = SCREEN_ON_NEVER_FREEZE.none { pkg == it.trimEnd('.') || pkg.startsWith(it) }

    /**
     * v5.2.2: with the screen on, a package is also never frozen when it is a system image app that was never
     * updated (Settings, Clock, Camera and the like). The fixed list above cannot name every system component the
     * status bar calls into (battery %, clock, signal), and one frozen process holding up a binder call stalls
     * them all. Updated system apps such as YouTube or Chrome can still be frozen.
     */
    fun screenOnFreezeBlocked(pkg: String, isSystemImageApp: Boolean): Boolean =
        isSystemImageApp || !isScreenOnSafeToFreeze(pkg)

    /**
     * v5.2.3: the kernel's list of binder calls that are still waiting. The first readable log is printed; when none
     * can be read the command prints [BINDER_NO_LOG] so the guard can say so once instead of failing silently.
     */
    const val BINDER_NO_LOG = "NOBINDERLOG"
    const val BINDER_TX_COMMAND =
        "for f in /dev/binderfs/binder_logs/transactions /sys/kernel/debug/binder/transactions " +
            "/dev/binderfs/binder_logs/state /sys/kernel/debug/binder/state; do " +
            "if [ -r \$f ]; then cat \$f; exit 0; fi; done; echo $BINDER_NO_LOG; true"

    private val BINDER_TX_LINE = Regex("""to (\d+):(\d+) code [0-9a-fA-F]+ flags ([0-9a-fA-F]+)""")

    /**
     * v5.2.3: pids in [frozenPids] that a caller is waiting on right now. A synchronous binder call into a frozen
     * process cannot finish until the process runs again, so the caller (System UI, system_server) hangs with it;
     * that is the frozen battery %. One-way calls (flag 0x1) are only queued and block nobody, so they are skipped.
     */
    fun parseBinderBlocked(output: String, frozenPids: Set<Int>): Set<Int> {
        if (frozenPids.isEmpty() || output.isEmpty()) return emptySet()
        val out = HashSet<Int>()
        for (line in output.lineSequence()) {
            if (!line.contains("transaction")) continue
            val m = BINDER_TX_LINE.find(line) ?: continue
            val pid = m.groupValues[1].toIntOrNull() ?: continue
            if (pid !in frozenPids) continue
            val flags = m.groupValues[3].toIntOrNull(16) ?: continue
            if (flags and 0x1 != 0) continue
            out += pid
        }
        return out
    }

    /** How long a package stays thawed after a caller got stuck on it: longer each time it happens again. */
    fun binderHoldMs(strikes: Int): Long = when {
        strikes <= 1 -> 20_000L
        strikes == 2 -> 120_000L
        else -> 15 * 60_000L
    }

    /** A rule that changes nothing (keep, no limit, normal priority) is dropped. */
    fun isInert(r: AppRule): Boolean = r.mode == BgMode.KEEP && r.priority == PRIORITY_NONE && r.maxWakes == 0

    fun clampRule(r: AppRule): AppRule {
        val prio = r.priority.coerceIn(PRIORITY_NONE, PRIORITY_FAVORITE)
        // v5.0.1: Preferred/Favorite apps may be Keep or Freeze. Stop contradicts "never stopped", so it becomes Keep.
        val mode = if (prio > PRIORITY_NONE && r.mode == BgMode.STOP) BgMode.KEEP else r.mode
        val wakes = if (mode == BgMode.STOP) 0 else r.maxWakes.coerceIn(0, MAX_WAKES)
        return r.copy(mode = mode, priority = prio, maxWakes = wakes)
    }

    fun normalize(s: AppControlSettings): AppControlSettings {
        val rules = LinkedHashMap<String, AppRule>()
        for ((k, v) in s.rules) {
            if (!isValidPackage(k)) continue
            val c = clampRule(v.copy(pkg = k))
            if (!isInert(c)) rules[k] = c
        }
        return s.copy(
            rules = rules,
            windowMin = s.windowMin.coerceIn(10, 240),
            thawSec = s.thawSec.coerceIn(5, 120)
        )
    }

    // ------------------------------------------------------------------ parsing

    fun parseSnapshot(output: String): List<ProcSnap> {
        val idx = output.indexOf(ProcessMonitor.MEM_MARK)
        val psPart = if (idx >= 0) output.substring(0, idx) else output
        val res = ArrayList<ProcSnap>()
        for (line in psPart.lineSequence()) {
            val m = PS_LINE.matchEntire(line) ?: continue
            val name = m.groupValues[4].trim().substringBefore(' ')
            if (name.isEmpty() || name.startsWith("[")) continue
            val pid = m.groupValues[1].toIntOrNull() ?: continue
            res += ProcSnap(
                pid = pid,
                uid = ProcessMonitor.parseUid(m.groupValues[2]),
                name = name,
                rssKb = m.groupValues[3].toLongOrNull() ?: 0L,
                ticks = 0L
            )
        }
        return res
    }

    /** All processes of one app package. [mainPids] are the ones named exactly like the package. */
    data class PkgProcs(
        val pkg: String,
        val uid: Int,
        val pids: List<Int>,
        val mainPids: Set<Int>,
        val rssKb: Long
    )

    fun groupByPackage(procs: List<ProcSnap>): Map<String, PkgProcs> {
        val acc = LinkedHashMap<String, MutableList<ProcSnap>>()
        for (p in procs) {
            if (!ProcessMonitor.isAppUid(p.uid)) continue
            val key = ProcessMonitor.keyOf(p.name, p.uid)
            if (!isValidPackage(key)) continue
            acc.getOrPut(key) { ArrayList() }.add(p)
        }
        val out = LinkedHashMap<String, PkgProcs>()
        for ((key, list) in acc) {
            out[key] = PkgProcs(
                pkg = key,
                uid = list.first().uid,
                pids = list.map { it.pid },
                mainPids = list.filter { it.name == key }.map { it.pid }.toSet(),
                rssKb = list.sumOf { it.rssKb }
            )
        }
        return out
    }

    /** Wake-up counts per package from `dumpsys alarm` (counted since boot; several users are added up). */
    fun parseAlarmWakeups(output: String): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (line in output.lineSequence()) {
            val m = ALARM_LINE.find(line) ?: continue
            val n = m.groupValues[2].toIntOrNull() ?: continue
            val pkg = m.groupValues[1]
            out[pkg] = (out[pkg] ?: 0) + n
        }
        return out
    }

    /** New wake-ups since the last reading. A counter that went down (reboot, stats reset) restarts from zero. */
    fun counterDelta(prev: Int?, now: Int): Int = when {
        prev == null -> 0
        now >= prev -> now - prev
        else -> now
    }

    // ------------------------------------------------------------------ decisions

    fun windowExpired(nowMs: Long, startMs: Long, windowMin: Int): Boolean =
        nowMs - startMs >= windowMin * 60_000L

    /** True once the app has used its wake-ups for this window (so the next one is blocked). */
    fun budgetUsedUp(used: Int, maxWakes: Int): Boolean = maxWakes > 0 && used >= maxWakes

    /**
     * Frozen apps with a wake limit are thawed for [thawSec] at [maxWakes] evenly spaced points per window.
     * Each app gets its own offset so they do not all wake together. No limit (0) means never.
     */
    fun inThawSlot(pkg: String, nowMs: Long, windowStartMs: Long, windowMin: Int, maxWakes: Int, thawSec: Int): Boolean {
        if (maxWakes <= 0) return false
        val slotMs = windowMin * 60_000L / maxWakes
        if (slotMs <= 0L) return false
        val offset = Math.floorMod(pkg.hashCode().toLong(), slotMs)
        val into = Math.floorMod(nowMs - windowStartMs + offset, slotMs)
        return into < thawSec * 1_000L
    }

    data class Candidate(val pkg: String, val rssKb: Long)

    /** How much RAM has to come back to reach [targetPct] available. */
    fun memoryNeedMb(totalMb: Float, availMb: Float, targetPct: Float = 15f): Float =
        (totalMb * targetPct / 100f - availMb).coerceAtLeast(0f)

    /** Biggest first, until enough is freed or [maxKills] is reached. */
    fun pickMemoryVictims(cands: List<Candidate>, needMb: Float, maxKills: Int = 3): List<String> {
        if (needMb <= 0f) return emptyList()
        val out = ArrayList<String>()
        var freed = 0f
        for (c in cands.sortedByDescending { it.rssKb }) {
            if (out.size >= maxKills || freed >= needMb) break
            out += c.pkg
            freed += c.rssKb / 1024f
        }
        return out
    }

    // ------------------------------------------------------------------ command builders

    data class FreezeTarget(val pid: Int, val uid: Int)

    private fun cgroupFile(t: FreezeTarget) = "/sys/fs/cgroup/uid_${t.uid}/pid_${t.pid}/cgroup.freeze"

    /** Where the root helper that freezes the binder side of a process is installed (see [buildHelperInstallScript]). */
    const val BINDER_HELPER_PATH = "/data/local/tmp/cgbinder"

    /** Exit code of the helper when a synchronous call into the process is still in flight (EAGAIN). */
    const val BINDER_BUSY = 11

    /**
     * v5.2.4: copies the bundled helper from the app's files to [BINDER_HELPER_PATH] when it is missing or different,
     * then checks it starts (a call with pid 0 must exit with 2). Exit code 0 means the helper is ready.
     */
    fun buildHelperInstallScript(src: String): String {
        val dst = BINDER_HELPER_PATH
        return "if [ ! -x $dst ] || ! cmp -s '$src' $dst; then cp '$src' $dst && chmod 755 $dst; fi; " +
            "$dst x 0 2>/dev/null; [ \$? = 2 ]"
    }

    /**
     * Freezes like Android's own freezer. With [binderHelper] the BINDER side is frozen first, so a caller that
     * calls the frozen app (System UI asking about a notification, for example) gets an error back at once instead
     * of waiting until the app runs again. Then the process is frozen with the cgroup freezer, or SIGSTOP.
     *  - helper ok: freeze the process.
     *  - helper says busy (a call into the app is still in flight): skip, the next pass tries again.
     *  - helper missing or the kernel has no binder freeze: raw freeze as before (the binder guard covers it).
     * Prints one `cgb<code>` line per process so the caller can log which of these happened.
     */
    fun buildFreezeScript(targets: List<FreezeTarget>, binderHelper: String? = null): String {
        if (targets.isEmpty()) return "true"
        return targets.joinToString("; ") {
            val raw = "f=${cgroupFile(it)}; if [ -w \$f ]; then echo 1 > \$f; else kill -STOP ${it.pid}; fi"
            if (binderHelper == null) raw
            else "$binderHelper f ${it.pid} 100 2>/dev/null; r=\$?; echo cgb\$r; if [ \$r -ne $BINDER_BUSY ]; then $raw; fi"
        } + "; true"
    }

    /** Counts the `cgb<code>` lines printed by [buildFreezeScript]: (binder frozen, busy, raw fallback). */
    fun parseBinderFreezeResult(output: String): Triple<Int, Int, Int> {
        var ok = 0; var busy = 0; var raw = 0
        for (line in output.lineSequence()) {
            val t = line.trim()
            if (!t.startsWith("cgb")) continue
            when (t.removePrefix("cgb").toIntOrNull() ?: continue) {
                0 -> ok++
                BINDER_BUSY -> busy++
                else -> raw++
            }
        }
        return Triple(ok, busy, raw)
    }

    /**
     * Undoes both methods, so it works whichever one froze the process. The process is thawed first and the binder
     * second: until the very end new calls into the app fail at once instead of waiting on a process that still sleeps.
     */
    fun buildThawScript(targets: List<FreezeTarget>): String {
        if (targets.isEmpty()) return "true"
        return targets.joinToString("; ") {
            "f=${cgroupFile(it)}; [ -w \$f ] && echo 0 > \$f; kill -CONT ${it.pid} 2>/dev/null; " +
                "[ -x $BINDER_HELPER_PATH ] && $BINDER_HELPER_PATH t ${it.pid} 100 2>/dev/null"
        } + "; true"
    }

    /** Writes the kill rank only where it differs. Pairs are (pid, adj). */
    fun buildOomScript(pairs: List<Pair<Int, Int>>): String {
        if (pairs.isEmpty()) return "true"
        return pairs.joinToString("; ") { (pid, adj) ->
            "f=/proc/$pid/oom_score_adj; [ \"\$(cat \$f 2>/dev/null)\" = \"$adj\" ] || echo $adj > \$f 2>/dev/null"
        } + "; true"
    }

    fun buildForceStopScript(pkgs: List<String>): String {
        val ok = pkgs.filter { isValidPackage(it) }
        if (ok.isEmpty()) return "true"
        return ok.joinToString("; ") { "am force-stop ${ProtectionCommands.shellQuote(it)}" } + "; true"
    }

    /** [mode] is allow, ignore or default. */
    fun buildBackgroundOpsScript(pkg: String, mode: String): String {
        if (!isValidPackage(pkg)) return "true"
        val q = ProtectionCommands.shellQuote(pkg)
        return "cmd appops set $q RUN_ANY_IN_BACKGROUND $mode >/dev/null 2>&1; " +
            "cmd appops set $q RUN_IN_BACKGROUND $mode >/dev/null 2>&1; true"
    }

    /** Takes back what the priority setup granted (Doze whitelist and background rights). */
    fun buildPriorityReleaseScript(pkg: String): String {
        if (!isValidPackage(pkg)) return "true"
        val q = ProtectionCommands.shellQuote(pkg)
        return "(dumpsys deviceidle whitelist -$q || cmd deviceidle whitelist -$q) >/dev/null 2>&1; " +
            "cmd deviceidle except-idle-whitelist -$q >/dev/null 2>&1; " +
            buildBackgroundOpsScript(pkg, "default")
    }
}
