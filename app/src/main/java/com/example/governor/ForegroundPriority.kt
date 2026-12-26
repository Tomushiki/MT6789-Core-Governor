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

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import com.example.root.RootShell
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val FP_WHITESPACE_REGEX = Regex("\\s+")

/**
 * Pure logic for nice priority management (Hardware Composer priority and background user app demotion).
 * Android's toybox `renice -n INCREMENT` adds an increment to the current nice, so every operation is
 * converted to a delta from the nice value the thread has right now (read from /proc/<pid>/task/<tid>/stat).
 *
 * v9.2.0: Foreground priority (foreground/launcher/hog nice tiers) was deprecated and removed.
 */
object ForegroundPriorityLogic {
    const val PREF_NAME = "foreground_priority"
    const val PREF_KEY = "saved"
    const val PREF_WATERMARK_KEY = "demote_watermarks"
    const val PREF_BOOT = "boot_id"

    /** v9.1.0: off-by-default background user app demote. */
    const val DEFAULT_BG_DEMOTE_NICE = 10
    const val MIN_BG_DEMOTE_NICE = 1
    const val MAX_BG_DEMOTE_NICE = 19
    const val BG_DEMOTE_MIN_OOM_ADJ = 200
    const val BG_RESCAN_MS = 6_000L
    /** Hardware Composer priority. v9.3.0: range widened to -20. */
    const val DEFAULT_HWC_NICE = -10
    const val MIN_HWC_NICE = -20
    const val MAX_HWC_NICE = -1
    /** v9.3.0: System UI priority (off by default). */
    const val DEFAULT_SYSUI_NICE = -10
    const val MIN_SYSUI_NICE = -20
    const val MAX_SYSUI_NICE = -1
    const val SYSUI_PROCESS = "com.android.systemui"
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

    enum class Role { HWC, BG_USER, SYSUI }

    data class LauncherTarget(val packageName: String, val processName: String)

    data class DesiredTarget(val pid: Int, val role: Role, val nice: Int)

    /** v9.1.0: per-thread saved priority (starttime/applied make restore identity-safe). */
    data class SavedNice(
        val pid: Int,
        val tid: Int,
        val starttime: Long = 0L,
        val original: Int = 0,
        val applied: Int = original,
        val comm: String = "",
        val legacy: Boolean = false
    )

    /**
     * v9.2.0: process-level demote watermark. Thread starttimes above [maxThreadStarttime] seen at the
     * first demotion are restored on release even if they were never individually recorded (they inherited
     * the demote nice). [processStarttime] identifies the process incarnation so a reused PID is never touched.
     */
    data class ProcessWatermark(
        val pid: Int,
        val comm: String,
        val processStarttime: Long,
        val maxThreadStarttime: Long,
        val appliedNice: Int,
        val originalNice: Int
    )

    data class WatermarkDecode(val entries: List<ProcessWatermark>, val dropped: Int)

    data class ThreadSnapshot(
        val pid: Int,
        val tid: Int,
        val nice: Int,
        val comm: String,
        val starttime: Long = 0L,
        val policy: Int = 0
    )

    data class ProcessSnapshot(val pid: Int, val comm: String)

    data class ProcScan(
        val procs: Map<Int, ProcessSnapshot>,
        val threads: Map<Int, List<ThreadSnapshot>>
    )

    data class BgProcInfo(val pid: Int, val uid: Int, val oomScoreAdj: Int)

    data class FullScan(
        val scan: ProcScan,
        val bgInfo: Map<Int, BgProcInfo>
    )

    data class ReniceRequest(
        val tid: Int,
        val starttime: Long,
        val expectedNice: Int,
        val targetNice: Int
    ) {
        val delta: Int get() = targetNice - expectedNice
    }

    data class SavedDecode(val entries: List<SavedNice>, val dropped: Int)

    fun clampBgDemoteNice(value: Int): Int = value.coerceIn(MIN_BG_DEMOTE_NICE, MAX_BG_DEMOTE_NICE)

    fun clampHwcNice(value: Int): Int = value.coerceIn(MIN_HWC_NICE, MAX_HWC_NICE)

    fun clampSysUiNice(value: Int): Int = value.coerceIn(MIN_SYSUI_NICE, MAX_SYSUI_NICE)

    /**
     * v9.3.0: System UI target for one thread. Null for a thread Android deliberately runs in the
     * background (positive baseline nice). A thread already stronger than the setting keeps its baseline.
     */
    fun sysUiTargetNice(baselineNice: Int, sysUiNice: Int): Int? =
        if (baselineNice > 0) null else minOf(clampSysUiNice(sysUiNice), baselineNice)

    /** v9.1.0: SCHED_FIFO / SCHED_RR threads are never reniced. */
    fun isSchedRealtime(policy: Int): Boolean = policy == 1 || policy == 2

    fun isDemoteRole(role: Role): Boolean = role == Role.BG_USER

    /** v9.2.0 per-thread target for the remaining roles (HWC and background user demotion). */
    fun targetNiceForThread(
        role: Role,
        bgNice: Int = DEFAULT_BG_DEMOTE_NICE,
        hwcNice: Int = DEFAULT_HWC_NICE,
        sysUiNice: Int = DEFAULT_SYSUI_NICE
    ): Int = when (role) {
        Role.BG_USER -> clampBgDemoteNice(bgNice)
        Role.HWC -> clampHwcNice(hwcNice)
        Role.SYSUI -> clampSysUiNice(sysUiNice)
    }

    /**
     * Safe write rules:
     * - Background user demotion: only raise nice when current nice is >= 0 and below target.
     * - HWC keeps its v6.1.2 behaviour (target whenever it differs).
     */
    fun shouldApplyNiceChange(role: Role, currentNice: Int, targetNice: Int): Boolean = when (role) {
        Role.BG_USER -> currentNice >= 0 && currentNice < targetNice
        Role.HWC, Role.SYSUI -> currentNice != targetNice
    }

    /** v9.1.0: baseline is original only when a new thread inherited the nice we applied to its process. */
    fun newThreadOriginalNice(currentNice: Int, processBaseline: Int?, processAppliedNice: Int?): Int =
        if (processBaseline != null && processAppliedNice != null && currentNice == processAppliedNice) {
            processBaseline
        } else {
            currentNice
        }

    /**
     * Returns the original nice to restore, or null to leave the thread untouched.
     * Never touches realtime threads, a reused tid (starttime mismatch), or externally changed nice.
     * Legacy 9.0.0 records have no starttime/applied value: they restore a saved original once if the
     * current nice differs, as 9.0.0 itself did.
     */
    fun restoreNiceIfUnchanged(
        saved: SavedNice,
        currentNice: Int,
        currentStarttime: Long,
        policy: Int
    ): Int? {
        if (isSchedRealtime(policy)) return null
        if (saved.legacy) {
            if (currentNice == saved.original) return null
            return saved.original
        }
        if (saved.starttime > 0L && currentStarttime > 0L && saved.starttime != currentStarttime) return null
        if (currentNice != saved.applied) return null
        if (currentNice == saved.original) return null
        return saved.original
    }

    /** Builds a process watermark from the threads seen when a process is first demoted. */
    fun buildProcessWatermark(
        pid: Int,
        comm: String,
        threads: List<ThreadSnapshot>,
        appliedNice: Int,
        originalNice: Int
    ): ProcessWatermark? {
        if (pid <= 0) return null
        val main = threads.firstOrNull { it.tid == pid } ?: return null
        if (main.starttime <= 0L) return null
        val maxStart = threads.maxOfOrNull { it.starttime } ?: main.starttime
        if (maxStart <= 0L) return null
        return ProcessWatermark(
            pid = pid,
            comm = comm,
            processStarttime = main.starttime,
            maxThreadStarttime = maxStart,
            appliedNice = appliedNice,
            originalNice = originalNice
        )
    }

    /** True only for the exact process incarnation that was first demoted (never a reused PID). */
    fun watermarkMatchesProcess(
        watermark: ProcessWatermark,
        procComm: String,
        mainThreadStarttime: Long
    ): Boolean {
        if (watermark.pid <= 0 || watermark.processStarttime <= 0L) return false
        if (mainThreadStarttime <= 0L || mainThreadStarttime != watermark.processStarttime) return false
        if (watermark.comm.isNotEmpty() && !commMatches(procComm, watermark.comm)) return false
        return true
    }

    /**
     * v9.2.0: for a thread never individually recorded, returns the main thread's original nice when
     * it was created after the demotion watermark and still carries the demote nice. Else null.
     */
    fun inheritedThreadRestoreNice(
        watermark: ProcessWatermark,
        pid: Int,
        starttime: Long,
        currentNice: Int,
        policy: Int,
        hasRecord: Boolean,
        framePacerOwned: Boolean
    ): Int? {
        if (pid != watermark.pid) return null
        if (hasRecord || framePacerOwned) return null
        if (isSchedRealtime(policy)) return null
        if (starttime <= watermark.maxThreadStarttime || starttime <= 0L) return null
        if (currentNice != watermark.appliedNice) return null
        if (watermark.originalNice >= watermark.appliedNice) return null
        return watermark.originalNice
    }

    /**
     * v9.2.0: baseline for a thread with no saved record. For a background app demote, an unrecorded
     * thread older than or at the process watermark is left with its own current nice (a pre-existing
     * +10 thread is not treated as an inherited thread); only one created after the watermark that still
     * carries the applied demote nice inherits the process baseline.
     */
    fun newThreadBaseline(
        pid: Int,
        tid: Int,
        starttime: Long,
        currentNice: Int,
        processBaseline: Int?,
        processAppliedNice: Int?,
        role: Role,
        watermark: ProcessWatermark?
    ): Int {
        if (tid == pid) return currentNice
        if (role == Role.BG_USER && watermark != null && starttime <= watermark.maxThreadStarttime) {
            return currentNice
        }
        if (processBaseline != null && processAppliedNice != null && currentNice == processAppliedNice) {
            return processBaseline
        }
        return currentNice
    }

    fun isIsolatedUid(uid: Int): Boolean {
        val appId = uid % 100000
        return appId in 90000..99999
    }

    fun isBgDemoteUidRange(uid: Int): Boolean {
        val appId = uid % 100000
        return appId in 10000..19999 && !isIsolatedUid(uid)
    }

    /**
     * v9.1.0 pure eligibility for background user app demotion. ALL conditions must hold:
     * ordinary app UID (not isolated/sandbox), no package sharing the UID is a system/updated-system
     * app, oom_score_adj > 200, and no package of the UID is in the excluded set (foreground,
     * launcher, keyboard, accessibility, CoreGovernor, games, App Control priority apps).
     */
    fun backgroundDemoteEligible(
        uid: Int,
        oomScoreAdj: Int,
        uidPackages: Set<String>,
        uidHasSystemPackage: Boolean,
        excludedPackages: Set<String>,
        uidLookupFailed: Boolean = false
    ): Boolean {
        if (uidLookupFailed) return false
        if (!isBgDemoteUidRange(uid)) return false
        if (uidHasSystemPackage) return false
        if (oomScoreAdj <= BG_DEMOTE_MIN_OOM_ADJ) return false
        if (uidPackages.isEmpty()) return false
        if (uidPackages.any { it.isBlank() || it in excludedPackages }) return false
        return true
    }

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

    private fun statPartsAfterComm(stat: String): List<String>? {
        val r = stat.lastIndexOf(')')
        if (r < 0) return null
        val rest = stat.substring(r + 1).trim()
        if (rest.isEmpty()) return null
        return rest.split(FP_WHITESPACE_REGEX)
    }

    /** Field 19 (nice) is index 16 of the whitespace fields after the ')'. */
    fun niceFromStat(stat: String): Int? = statPartsAfterComm(stat)?.getOrNull(16)?.toIntOrNull()

    /** Field 22 (starttime) is index 19 after the ')'. */
    fun starttimeFromStat(stat: String): Long? = statPartsAfterComm(stat)?.getOrNull(19)?.toLongOrNull()

    /** Field 41 (scheduling policy) is index 38 after the ')'; 1=FIFO, 2=RR. */
    fun policyFromStat(stat: String): Int = statPartsAfterComm(stat)?.getOrNull(38)?.toIntOrNull() ?: 0

    /**
     * Decides which pid gets which role. Background user-app demotion is the lowest tier and Hardware
     * Composer wins if the same pid is ever listed in both.
     */
    fun planTargets(
        hwcPids: Set<Int> = emptySet(),
        hwcNice: Int = DEFAULT_HWC_NICE,
        bgPids: Set<Int> = emptySet(),
        bgNice: Int = DEFAULT_BG_DEMOTE_NICE,
        sysUiPids: Set<Int> = emptySet(),
        sysUiNice: Int = DEFAULT_SYSUI_NICE
    ): Map<Int, DesiredTarget> {
        val x = clampHwcNice(hwcNice)
        val b = clampBgDemoteNice(bgNice)
        val out = LinkedHashMap<Int, DesiredTarget>()
        for (pid in bgPids) if (pid > 0) out[pid] = DesiredTarget(pid, Role.BG_USER, b)
        val u = clampSysUiNice(sysUiNice)
        for (pid in sysUiPids) if (pid > 0) out[pid] = DesiredTarget(pid, Role.SYSUI, u)
        // Hardware Composer is applied last so it wins over the background demote tier.
        for (pid in hwcPids) if (pid > 0) out[pid] = DesiredTarget(pid, Role.HWC, x)
        return out
    }

    /** Pids whose saved nice values must be restored because they are no longer desired. */
    fun pidsToRestore(trackedPids: Set<Int>, desired: Map<Int, DesiredTarget>): Set<Int> =
        trackedPids - desired.keys

    private const val SAVED_VERSION = "v2"
    private const val WATERMARK_VERSION = "w1"

    fun encodeSaved(value: SavedNice): String =
        "$SAVED_VERSION$ENTRY_SEP${value.pid}$ENTRY_SEP${value.tid}$ENTRY_SEP${value.starttime}" +
            "$ENTRY_SEP${value.original}$ENTRY_SEP${value.applied}$ENTRY_SEP${value.comm}"

    /**
     * Decodes v2 records and legacy 9.0.0 records (pid, tid, original, comm). Legacy records are flagged
     * so the startup restore can put their original nice back once, then drop them.
     */
    fun decodeSaved(encoded: String): SavedNice? {
        val parts = encoded.split(ENTRY_SEP, limit = 7)
        if (parts.size == 7 && parts[0] == SAVED_VERSION) {
            val pid = parts[1].toIntOrNull() ?: return null
            val tid = parts[2].toIntOrNull() ?: return null
            val start = parts[3].toLongOrNull() ?: return null
            val original = parts[4].toIntOrNull() ?: return null
            val applied = parts[5].toIntOrNull() ?: return null
            if (pid <= 0 || tid <= 0 || start < 0L) return null
            return SavedNice(pid, tid, start, original, applied, parts[6], legacy = false)
        }
        if (parts.size < 4) return null
        val pid = parts[0].toIntOrNull() ?: return null
        val tid = parts[1].toIntOrNull() ?: return null
        val original = parts[2].toIntOrNull() ?: return null
        if (pid <= 0 || tid <= 0) return null
        val comm = parts.drop(3).joinToString(ENTRY_SEP.toString())
        return SavedNice(pid, tid, 0L, original, original, comm, legacy = true)
    }

    fun encodeWatermark(value: ProcessWatermark): String =
        "$WATERMARK_VERSION$ENTRY_SEP${value.pid}$ENTRY_SEP${value.comm}$ENTRY_SEP" +
            "${value.processStarttime}$ENTRY_SEP${value.maxThreadStarttime}$ENTRY_SEP" +
            "${value.appliedNice}$ENTRY_SEP${value.originalNice}"

    fun decodeWatermark(encoded: String): ProcessWatermark? {
        val parts = encoded.split(ENTRY_SEP, limit = 7)
        if (parts.size != 7 || parts[0] != WATERMARK_VERSION) return null
        val pid = parts[1].toIntOrNull() ?: return null
        val comm = parts[2]
        val procStart = parts[3].toLongOrNull() ?: return null
        val maxStart = parts[4].toLongOrNull() ?: return null
        val applied = parts[5].toIntOrNull() ?: return null
        val original = parts[6].toIntOrNull() ?: return null
        if (pid <= 0 || procStart <= 0L || maxStart <= 0L || maxStart < procStart) return null
        if (applied !in -20..19 || original !in -20..19) return null
        return ProcessWatermark(pid, comm, procStart, maxStart, applied, original)
    }

    fun decodeWatermarkSet(
        values: Set<String>,
        storedBootId: String,
        currentBootId: String
    ): WatermarkDecode {
        if (storedBootId.isNotBlank() && currentBootId.isNotBlank() && storedBootId != currentBootId) {
            return WatermarkDecode(emptyList(), values.size)
        }
        val out = ArrayList<ProcessWatermark>(values.size)
        var dropped = 0
        for (v in values) {
            val e = decodeWatermark(v)
            if (e == null) dropped++ else out.add(e)
        }
        return WatermarkDecode(out, dropped)
    }

    /**
     * Discards all saved records when the stored boot ID differs from the current boot ID.
     * Blank IDs keep valid records (the boot ID could not be read yet). Malformed entries always drop.
     */
    fun decodeSavedSet(values: Set<String>, storedBootId: String, currentBootId: String): SavedDecode {
        if (storedBootId.isNotBlank() && currentBootId.isNotBlank() && storedBootId != currentBootId) {
            return SavedDecode(emptyList(), values.size)
        }
        val out = ArrayList<SavedNice>(values.size)
        var dropped = 0
        for (v in values) {
            val e = decodeSaved(v)
            if (e == null) dropped++ else out.add(e)
        }
        return SavedDecode(out, dropped)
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

    /** Groups requests by relative delta: one toybox `renice -n D -p ...` per distinct delta. */
    fun groupReniceRequests(requests: List<ReniceRequest>): Map<Int, List<ReniceRequest>> {
        val out = LinkedHashMap<Int, MutableList<ReniceRequest>>()
        for (r in requests) {
            if (r.tid <= 0 || r.starttime <= 0L) continue
            if (r.targetNice !in -20..19 || r.expectedNice !in -20..19) continue
            val d = r.delta
            if (d == 0 || d !in -39..39) continue
            out.getOrPut(d) { ArrayList() }.add(r)
        }
        return out
    }

    /**
     * v9.1.0 grouped guarded renice. For each distinct delta, every tid's /proc stat is re-checked for
     * the expected starttime and current nice immediately before one relative `renice -n D -p id...`.
     * Successful tids are marked with [OK_PREFIX]; actual results are verified on the next scan.
     */
    fun buildGroupedReniceScript(requests: List<ReniceRequest>): String {
        val groups = groupReniceRequests(requests)
        if (groups.isEmpty()) return ""
        val sb = StringBuilder(512)
        sb.append("__fp_ok() { __t=\${1}; __n=\${2}; __s=\${3}; __l=''; ")
            .append("IFS= read -r __l 2>/dev/null < \"/proc/\${__t}/stat\" || return 1; ")
            .append("__r=\${__l##*') '}; set -- \$__r; shift 16 || return 1; ")
            .append("[ \"\${1}\" = \"\$__n\" ] && [ \"\${4}\" = \"\$__s\" ]; }; ")
        for ((delta, list) in groups) {
            sb.append("__ids=''; ")
            for (r in list) {
                sb.append("__fp_ok ${r.tid} ${r.expectedNice} ${r.starttime} && __ids=\"\$__ids ${r.tid}\"; ")
            }
            sb.append("if [ -n \"\$__ids\" ]; then renice -n $delta -p \$__ids >/dev/null 2>&1 && ")
                .append("for __i in \$__ids; do printf '").append(OK_PREFIX).append("%s\\n' \"\$__i\"; done; fi; ")
        }
        return sb.toString()
    }

    fun parseGroupedReniceOk(stdout: String): Set<Int> = parseReniceBatchOk(stdout)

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
        launcherPackage: String? = null,
        includeSysUi: Boolean = false
    ): String? {
        val fg = fgPkg?.trim().orEmpty().takeIf { isValidToken(it) }
        val lp = launcherProcess?.trim().orEmpty().takeIf { isValidToken(it) }
        val lpkg = launcherPackage?.trim().orEmpty().takeIf { isValidToken(it) }
        if (fg == null && lp == null && lpkg == null && !includeHwc && !includeSysUi) return null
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
        if (includeSysUi) {
            if (sb.isNotEmpty()) sb.append("; ")
            sb.append("for p in ${'$'}(pidof $SYSUI_PROCESS 2>/dev/null); do printf 'U|%s\\n' \"${'$'}p\"; done")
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

    fun parseSysUiLookup(stdout: String): Set<Int> =
        stdout.lineSequence().map { it.trim() }.filter { it.startsWith("U|") }
            .mapNotNull { it.substring(2).toIntOrNull() }.filter { it > 0 }.toSet()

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
                    val stat = parts[3]
                    val nice = niceFromStat(stat)
                    val comm = processNameFromStat(stat)
                    val start = starttimeFromStat(stat) ?: 0L
                    val policy = policyFromStat(stat)
                    if (pid != null && tid != null && nice != null && pid > 0 && tid > 0) {
                        threads.getOrPut(pid) { ArrayList() }
                            .add(ThreadSnapshot(pid, tid, nice, comm.orEmpty(), start, policy))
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

    /**
     * v9.1.0 one-exchange scan for background user app demotion: reads uid, oom_score_adj, proc stat
     * and every thread stat with shell builtins only. Explicit pids (foreground/launcher/hog/HWC and
     * all tracked pids) are always included; when [includeUserApps] is set every /proc pid whose
     * uid % 100000 is 10000..19999 and whose oom_score_adj > 200 is added.
     */
    fun buildFullScanScript(explicitPids: Set<Int>, includeUserApps: Boolean = true): String? {
        val list = explicitPids.filter { it > 0 }.distinct().sorted().joinToString(" ")
        if (list.isEmpty() && !includeUserApps) return null
        val d = "\$"
        val sb = StringBuilder(2048)
        if (list.isNotEmpty()) {
            sb.append("for p in $list; do ")
                .append("[ -d \"/proc/${d}p\" ] || continue; ")
                .append("stat=''; IFS= read -r stat 2>/dev/null < \"/proc/${d}p/stat\"; ")
                .append("[ -n \"${d}stat\" ] || continue; ")
                .append("uid=''; while IFS= read -r ln; do case \"${d}ln\" in Uid:*) set -- ${d}ln; uid=${d}2; break;; esac; done < \"/proc/${d}p/status\" 2>/dev/null; ")
                .append("oom=''; IFS= read -r oom 2>/dev/null < \"/proc/${d}p/oom_score_adj\"; ")
                .append("case \"${d}uid\" in ''|*[!0-9]*) uid=-1;; esac; ")
                .append("case \"${d}oom\" in ''|*[!0-9-]*) oom=-9999;; esac; ")
                .append("printf 'B|%s|%s|%s\\n' \"${d}p\" \"${d}uid\" \"${d}oom\"; ")
                .append("printf 'P|%s|%s\\n' \"${d}p\" \"${d}stat\"; ")
                .append("for t in /proc/${d}p/task/*; do ")
                .append("tid=${d}{t##*/}; case \"${d}tid\" in ''|*[!0-9]*) continue;; esac; ")
                .append("ts=''; IFS= read -r ts 2>/dev/null < \"${d}t/stat\"; ")
                .append("[ -n \"${d}ts\" ] && printf 'T|%s|%s|%s\\n' \"${d}p\" \"${d}tid\" \"${d}ts\"; ")
                .append("done; done; ")
        }
        if (includeUserApps) {
            val spaceList = " $list "
            sb.append("for p in /proc/[0-9]*; do pid=${d}{p##*/}; ")
                .append("case \"$spaceList\" in *\" ${d}pid \"*) continue;; esac; ")
                .append("uid=''; while IFS= read -r ln; do case \"${d}ln\" in Uid:*) set -- ${d}ln; uid=${d}2; break;; esac; done < \"${d}p/status\" 2>/dev/null; ")
                .append("oom=''; IFS= read -r oom 2>/dev/null < \"${d}p/oom_score_adj\"; ")
                .append("case \"${d}uid\" in ''|*[!0-9]*) continue;; esac; ")
                .append("case \"${d}oom\" in ''|*[!0-9-]*) continue;; esac; ")
                .append("app=${d}((uid % 100000)); ")
                .append("if [ \"${d}app\" -lt 10000 ] || [ \"${d}app\" -gt 19999 ] || [ \"${d}oom\" -le 200 ]; then continue; fi; ")
                .append("stat=''; IFS= read -r stat 2>/dev/null < \"${d}p/stat\"; [ -n \"${d}stat\" ] || continue; ")
                .append("printf 'B|%s|%s|%s\\n' \"${d}pid\" \"${d}uid\" \"${d}oom\"; ")
                .append("printf 'P|%s|%s\\n' \"${d}pid\" \"${d}stat\"; ")
                .append("for t in \"${d}p\"/task/[0-9]*; do ")
                .append("tid=${d}{t##*/}; ")
                .append("ts=''; IFS= read -r ts 2>/dev/null < \"${d}t/stat\"; ")
                .append("[ -n \"${d}ts\" ] && printf 'T|%s|%s|%s\\n' \"${d}pid\" \"${d}tid\" \"${d}ts\"; ")
                .append("done; done")
        }
        return sb.toString()
    }

    fun parseFullScan(stdout: String): FullScan {
        val scan = parseThreadScan(stdout)
        val infos = HashMap<Int, BgProcInfo>()
        for (raw in stdout.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (!line.startsWith("B|")) continue
            val parts = line.split('|', limit = 4)
            if (parts.size != 4) continue
            val pid = parts[1].toIntOrNull() ?: continue
            val uid = parts[2].toIntOrNull() ?: continue
            val oom = parts[3].toIntOrNull() ?: continue
            if (pid > 0) infos[pid] = BgProcInfo(pid, uid, oom)
        }
        return FullScan(scan, infos)
    }
}

/**
 * Applies Hardware Composer and background-user demote nice values through one dedicated root shell.
 * Original nice values, the value last applied to each thread and its starttime are persisted before
 * anything changes, so a killed app can still restore safely on the next start. v9.1.0 adds directional
 * demote rules, starttime + applied checks, boot-ID validation and opt-in background user app demotion.
 * v9.2.0 removes Foreground priority and adds a per-process demote watermark for inherited threads.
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
    private val watermarks = LinkedHashMap<Int, ForegroundPriorityLogic.ProcessWatermark>()
    private var loaded = false
    private var storedBootId = ""
    @Volatile
    private var bootId = ""

    private var lastFgPkg = ""
    private var fgPids: Set<Int> = emptySet()
    private var hwcPids: Set<Int> = emptySet()
    private var bgPids: Set<Int> = emptySet()
    private var forceHwcLookup = true
    private var lastHwcLookupMs = 0L
    private var hwcLookupFailures = 0
    private var sysUiPids: Set<Int> = emptySet()
    private var forceSysUiLookup = true
    private var lastSysUiLookupMs = 0L
    @Volatile
    private var launcherTarget: ForegroundPriorityLogic.LauncherTarget? = null
    private var lastLauncherResolveMs = 0L
    private var lastLauncherResolveFg = ""
    private var lastLookupMs = 0L
    private var forceLookup = true
    private var lastScanMs = 0L
    private var lastFullScanMs = 0L
    private var lastTargetsSignature = ""
    private var inactiveRestored = false
    private var lastBgFgPkg = ""

    private data class Change(
        val key: Long,
        val pid: Int,
        val tid: Int,
        val starttime: Long,
        val expectedNice: Int,
        val targetNice: Int,
        val comm: String,
        val role: ForegroundPriorityLogic.Role?,
        val restore: Boolean,
        val previous: ForegroundPriorityLogic.SavedNice? = null
    )

    private data class RestoreOp(
        val key: Long,
        val pid: Int,
        val tid: Int,
        val saved: ForegroundPriorityLogic.SavedNice,
        val starttime: Long,
        val transition: Boolean
    )

    private data class UidPackageInfo(
        val packages: Set<String>,
        val hasSystemPackage: Boolean,
        val failed: Boolean = false
    )
    private val uidPackageCache = HashMap<Int, UidPackageInfo>()

    /** Process names to keep out of background contention / HogPinner / cpuset-narrowing decisions. */
    fun launcherExclusionNames(): Set<String> {
        val t = launcherTarget ?: return emptySet()
        val out = LinkedHashSet<String>()
        if (t.processName.isNotBlank()) out.add(t.processName)
        if (t.packageName.isNotBlank()) out.add(t.packageName)
        return out
    }

    /** Called when a priority toggle is switched on, so the launcher and foreground are looked up right away. */
    suspend fun onEnabled() = mutex.withLock {
        loadLocked()
        lastLauncherResolveMs = 0L
        lastLauncherResolveFg = ""
        lastScanMs = 0L
        lastFullScanMs = 0L
        lastTargetsSignature = ""
        forceLookup = true
        forceHwcLookup = true
        lastHwcLookupMs = 0L
        hwcLookupFailures = 0
        forceSysUiLookup = true
        lastSysUiLookupMs = 0L
        lastBgFgPkg = ""
        inactiveRestored = false
    }

    private suspend fun refreshLauncherLocked(nowMs: Long, fgPkg: String) {
        val fgChanged = fgPkg.isNotBlank() && fgPkg != lastLauncherResolveFg
        val due = lastLauncherResolveMs == 0L || fgChanged ||
            nowMs - lastLauncherResolveMs >= ForegroundPriorityLogic.LAUNCHER_RECHECK_MS
        if (!due) return
        lastLauncherResolveMs = nowMs
        if (fgPkg.isNotBlank()) lastLauncherResolveFg = fgPkg
        val found = ForegroundPriorityLogic.resolveDefaultLauncher(context) ?: return
        val old = launcherTarget
        if (found != old) {
            launcherTarget = found
            forceLookup = true
            lastScanMs = 0L
            lastFullScanMs = 0L
            if (old != null) {
                log("Default launcher changed: ${old.processName} -> ${found.processName}")
            }
        }
    }

    private suspend fun loadLocked() {
        if (!loaded) {
            loaded = true
            storedBootId = prefs.getString(ForegroundPriorityLogic.PREF_BOOT, "").orEmpty()
            for (s in prefs.getStringSet(ForegroundPriorityLogic.PREF_KEY, emptySet()).orEmpty()) {
                val e = ForegroundPriorityLogic.decodeSaved(s) ?: continue
                originals[keyOf(e.pid, e.tid)] = e
            }
            for (s in prefs.getStringSet(ForegroundPriorityLogic.PREF_WATERMARK_KEY, emptySet()).orEmpty()) {
                val e = ForegroundPriorityLogic.decodeWatermark(s) ?: continue
                watermarks[e.pid] = e
            }
        }
        ensureBootIdLocked()
    }

    private suspend fun ensureBootIdLocked() {
        if (bootId.isNotBlank()) return
        val current = try {
            shell.readFile("/proc/sys/kernel/random/boot_id")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }?.trim().orEmpty()
        if (current.isEmpty()) return
        bootId = current
        if (storedBootId.isNotBlank() && storedBootId != current) {
            if (originals.isNotEmpty() || watermarks.isNotEmpty()) {
                originals.clear()
                watermarks.clear()
                saveLocked()
                log("Boot changed: discarded saved priority records.")
            } else {
                storedBootId = current
                saveLocked()
            }
        } else if (storedBootId != current) {
            // First run after 9.0.0 (no stored boot ID): keep legacy records and stamp the current boot.
            storedBootId = current
            prefs.edit().putString(ForegroundPriorityLogic.PREF_BOOT, current).commit()
        }
    }

    private fun saveLocked() {
        val values = originals.values.map { ForegroundPriorityLogic.encodeSaved(it) }.toSet()
        val marks = watermarks.values.map { ForegroundPriorityLogic.encodeWatermark(it) }.toSet()
        val editor = prefs.edit()
        if (values.isEmpty()) {
            editor.remove(ForegroundPriorityLogic.PREF_KEY)
        } else {
            editor.putStringSet(ForegroundPriorityLogic.PREF_KEY, values)
        }
        if (marks.isEmpty()) {
            editor.remove(ForegroundPriorityLogic.PREF_WATERMARK_KEY)
        } else {
            editor.putStringSet(ForegroundPriorityLogic.PREF_WATERMARK_KEY, marks)
        }
        if (bootId.isNotBlank()) {
            storedBootId = bootId
            editor.putString(ForegroundPriorityLogic.PREF_BOOT, bootId)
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

    private fun removeWatermark(pid: Int): Boolean = watermarks.remove(pid) != null

    private fun trackedPidsLocked(): Set<Int> =
        originals.keys.map { pidOfKey(it) }.toSet() + watermarks.keys

    private fun mostCommonApplied(records: List<ForegroundPriorityLogic.SavedNice>): Int? {
        if (records.isEmpty()) return null
        val counts = HashMap<Int, Int>()
        for (r in records) counts[r.applied] = (counts[r.applied] ?: 0) + 1
        return counts.entries.maxWithOrNull(
            compareBy<Map.Entry<Int, Int>> { it.value }.thenBy { it.key }
        )?.key
    }

    private suspend fun executeGrouped(changes: List<Change>): Set<Int> {
        if (changes.isEmpty()) return emptySet()
        val reqs = ArrayList<ForegroundPriorityLogic.ReniceRequest>(changes.size)
        for (c in changes) {
            if (c.tid <= 0 || c.starttime <= 0L || c.expectedNice == c.targetNice) continue
            reqs.add(
                ForegroundPriorityLogic.ReniceRequest(
                    tid = c.tid,
                    starttime = c.starttime,
                    expectedNice = c.expectedNice,
                    targetNice = c.targetNice
                )
            )
        }
        if (reqs.isEmpty()) return emptySet()
        val script = ForegroundPriorityLogic.buildGroupedReniceScript(reqs)
        if (script.isBlank()) return emptySet()
        val res = try {
            shell.exec(script)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return emptySet()
        return ForegroundPriorityLogic.parseGroupedReniceOk(res.stdout)
    }

    private fun logRestoreSummary(ops: List<RestoreOp>) {
        if (ops.isEmpty()) return
        val procs = ops.map { it.pid }.distinct().size
        log("Restored $procs process(es), ${ops.size} thread(s).")
    }

    private fun logApplySummary(changes: List<Change>) {
        if (changes.isEmpty()) return
        val demoteProcs = HashSet<Int>()
        val hwcProcs = HashSet<Int>()
        var demoteThreads = 0
        var sysUiThreads = 0
        var hwcThreads = 0
        for (c in changes) {
            val role = c.role
            if (role != null && ForegroundPriorityLogic.isDemoteRole(role)) {
                demoteThreads++
                demoteProcs.add(c.pid)
            } else if (role == ForegroundPriorityLogic.Role.SYSUI) {
                sysUiThreads++
            } else {
                hwcThreads++
                hwcProcs.add(c.pid)
            }
        }
        val parts = ArrayList<String>(3)
        if (demoteThreads > 0) {
            parts.add("demoted ${demoteProcs.size} process(es), $demoteThreads thread(s)")
        }
        if (hwcThreads > 0) {
            parts.add("Hardware Composer ${hwcProcs.size} process(es), $hwcThreads thread(s)")
        }
        if (sysUiThreads > 0) parts.add("System UI $sysUiThreads thread(s)")
        if (parts.isNotEmpty()) log("Priority update: " + parts.joinToString("; "))
    }

    /** Builds a restore op for a recorded thread; null means the record is stale and should be dropped. */
    private fun restoreOpFromRecord(
        rec: ForegroundPriorityLogic.SavedNice,
        key: Long,
        t: ForegroundPriorityLogic.ThreadSnapshot,
        pid: Int,
        transition: Boolean
    ): RestoreOp? {
        val orig = ForegroundPriorityLogic.restoreNiceIfUnchanged(
            rec, t.nice, t.starttime, t.policy
        ) ?: return null
        val st = if (rec.starttime > 0L) rec.starttime else t.starttime
        if (st <= 0L) return null
        val saved = if (rec.legacy) rec.copy(original = orig, applied = t.nice) else rec
        return RestoreOp(key, pid, rec.tid, saved, st, transition)
    }

    /**
     * v9.2.0: plans restores for unrecorded threads created after the process demote watermark.
     * Returns an empty list when the watermark is stale/reused or no inherited thread needs a restore;
     * the caller then removes the watermark. Non-empty ops keep the watermark until all succeed.
     */
    private fun buildWatermarkOpsLocked(
        watermark: ForegroundPriorityLogic.ProcessWatermark,
        proc: ForegroundPriorityLogic.ProcessSnapshot,
        threads: List<ForegroundPriorityLogic.ThreadSnapshot>
    ): List<RestoreOp> {
        val pid = watermark.pid
        val mainStart = threads.firstOrNull { it.tid == pid }?.starttime ?: 0L
        if (!ForegroundPriorityLogic.watermarkMatchesProcess(watermark, proc.comm, mainStart)) {
            return emptyList()
        }
        val recordedTids = originals.keys.filter { pidOfKey(it) == pid }
            .map { tidOfKey(it) }.toSet()
        val out = ArrayList<RestoreOp>()
        for (t in threads) {
            val orig = ForegroundPriorityLogic.inheritedThreadRestoreNice(
                watermark = watermark,
                pid = pid,
                starttime = t.starttime,
                currentNice = t.nice,
                policy = t.policy,
                hasRecord = t.tid in recordedTids,
                framePacerOwned = FramePacerOwnership.isPriorityOwned(t.tid)
            ) ?: continue
            if (orig == t.nice) continue
            val saved = ForegroundPriorityLogic.SavedNice(
                pid = pid,
                tid = t.tid,
                starttime = t.starttime,
                original = orig,
                applied = watermark.appliedNice,
                comm = proc.comm
            )
            out.add(RestoreOp(keyOf(pid, t.tid), pid, t.tid, saved, t.starttime, transition = false))
        }
        return out
    }

    private suspend fun restoreAllLocked() {
        val pids = trackedPidsLocked().distinct()
        if (pids.isNotEmpty()) {
            val script = ForegroundPriorityLogic.buildThreadScanScript(pids.toSet())
            if (script != null) {
                val res = try {
                    shell.exec(script)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (res != null) {
                    val scan = ForegroundPriorityLogic.parseThreadScan(res.stdout)
                    var changed = false
                    val ops = ArrayList<RestoreOp>()
                    val watermarkOps = LinkedHashMap<Int, List<RestoreOp>>()
                    for (pid in pids) {
                        val proc = scan.procs[pid]
                        val keys = originals.keys.filter { pidOfKey(it) == pid }
                        if (proc == null) {
                            for (k in keys) if (originals.remove(k) != null) changed = true
                            if (removeWatermark(pid)) changed = true
                            continue
                        }
                        val savedComm = keys.firstOrNull()?.let { originals[it]?.comm }.orEmpty()
                        if (keys.isNotEmpty() && savedComm.isNotEmpty() &&
                            !ForegroundPriorityLogic.commMatches(proc.comm, savedComm)
                        ) {
                            for (k in keys) if (originals.remove(k) != null) changed = true
                        }
                        val threads = scan.threads[pid].orEmpty()
                        val threadMap = threads.associateBy { it.tid }
                        val activeKeys = originals.keys.filter { pidOfKey(it) == pid }
                        for (k in activeKeys) {
                            val rec = originals[k] ?: continue
                            val t = threadMap[rec.tid]
                            if (t == null) {
                                if (originals.remove(k) != null) changed = true
                                continue
                            }
                            if (FramePacerOwnership.isPriorityOwned(rec.tid)) continue
                            val op = restoreOpFromRecord(rec, k, t, pid, transition = false)
                            if (op == null) {
                                if (originals.remove(k) != null) changed = true
                                continue
                            }
                            ops.add(op)
                        }
                        val wm = watermarks[pid]
                        if (wm != null) {
                            val wops = buildWatermarkOpsLocked(wm, proc, threads)
                            watermarkOps[pid] = wops
                            ops.addAll(wops)
                        }
                    }
                    for ((pid, wops) in watermarkOps) {
                        if (wops.isEmpty() && removeWatermark(pid)) changed = true
                    }
                    if (changed) {
                        saveLocked()
                        changed = false
                    }
                    if (ops.isNotEmpty()) {
                        val changes = ops.map { op ->
                            Change(
                                key = op.key,
                                pid = op.pid,
                                tid = op.tid,
                                starttime = op.starttime,
                                expectedNice = op.saved.applied,
                                targetNice = op.saved.original,
                                comm = op.saved.comm,
                                role = null,
                                restore = true
                            )
                        }
                        val ok = executeGrouped(changes)
                        if (ok.isNotEmpty()) {
                            val okOps = ArrayList<RestoreOp>()
                            for (op in ops) {
                                if (op.tid in ok) {
                                    okOps.add(op)
                                    if (originals.remove(op.key) != null) changed = true
                                }
                            }
                            for ((pid, wops) in watermarkOps) {
                                if (wops.isNotEmpty() && wops.all { it.tid in ok }) {
                                    if (removeWatermark(pid)) changed = true
                                }
                            }
                            logRestoreSummary(okOps)
                            if (changed) saveLocked()
                        }
                    }
                }
            }
        }
        fgPids = emptySet()
        hwcPids = emptySet()
        sysUiPids = emptySet()
        forceSysUiLookup = true
        lastSysUiLookupMs = 0L
        bgPids = emptySet()
        lastFgPkg = ""
        lastBgFgPkg = ""
        lastScanMs = 0L
        lastFullScanMs = 0L
        lastTargetsSignature = ""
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

    private suspend fun restoreForegroundProcessesLocked(fgPkg: String, fgPids: Set<Int>) {
        if ((originals.isEmpty() && watermarks.isEmpty()) || fgPkg.isBlank()) return
        val candidates = HashSet<Int>()
        for ((k, rec) in originals) {
            val pid = pidOfKey(k)
            if (pid in fgPids || ForegroundPriorityLogic.commMatches(rec.comm, fgPkg) ||
                rec.comm.startsWith(fgPkg.take(15) + ":")
            ) {
                candidates.add(pid)
            }
        }
        for ((pid, wm) in watermarks) {
            if (pid in fgPids || ForegroundPriorityLogic.commMatches(wm.comm, fgPkg) ||
                wm.comm.startsWith(fgPkg.take(15) + ":")
            ) {
                candidates.add(pid)
            }
        }
        if (candidates.isEmpty()) return
        val script = ForegroundPriorityLogic.buildThreadScanScript(candidates) ?: return
        val res = try {
            shell.exec(script)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return
        val scan = ForegroundPriorityLogic.parseThreadScan(res.stdout)
        for ((pid, proc) in scan.procs) {
            if (ForegroundPriorityLogic.commMatches(proc.comm, fgPkg) ||
                proc.comm.startsWith(fgPkg.take(15) + ":")
            ) {
                candidates.add(pid)
            }
        }
        var changed = false
        val ops = ArrayList<RestoreOp>()
        val watermarkOps = LinkedHashMap<Int, List<RestoreOp>>()
        for (pid in candidates) {
            val proc = scan.procs[pid]
            val keys = originals.keys.filter { pidOfKey(it) == pid }
            if (proc == null) {
                for (k in keys) if (originals.remove(k) != null) changed = true
                if (removeWatermark(pid)) changed = true
                continue
            }
            val savedComm = keys.firstOrNull()?.let { originals[it]?.comm }.orEmpty()
            if (keys.isNotEmpty() && savedComm.isNotEmpty() &&
                !ForegroundPriorityLogic.commMatches(proc.comm, savedComm)
            ) {
                for (k in keys) if (originals.remove(k) != null) changed = true
            }
            val threads = scan.threads[pid].orEmpty()
            val threadMap = threads.associateBy { it.tid }
            val activeKeys = originals.keys.filter { pidOfKey(it) == pid }
            for (k in activeKeys) {
                val rec = originals[k] ?: continue
                val t = threadMap[rec.tid]
                if (t == null) {
                    if (originals.remove(k) != null) changed = true
                    continue
                }
                if (FramePacerOwnership.isPriorityOwned(rec.tid)) continue
                val op = restoreOpFromRecord(rec, k, t, pid, transition = true)
                if (op == null) {
                    if (originals.remove(k) != null) changed = true
                    continue
                }
                ops.add(op)
            }
            val wm = watermarks[pid]
            if (wm != null) {
                val wops = buildWatermarkOpsLocked(wm, proc, threads)
                watermarkOps[pid] = wops
                ops.addAll(wops)
            }
        }
        for ((pid, wops) in watermarkOps) {
            if (wops.isEmpty() && removeWatermark(pid)) changed = true
        }
        if (changed) {
            saveLocked()
            changed = false
        }
        if (ops.isEmpty()) return
        val changes = ops.map { op ->
            Change(
                key = op.key,
                pid = op.pid,
                tid = op.tid,
                starttime = op.starttime,
                expectedNice = op.saved.applied,
                targetNice = op.saved.original,
                comm = op.saved.comm,
                role = null,
                restore = true
            )
        }
        val ok = executeGrouped(changes)
        if (ok.isNotEmpty()) {
            val okOps = ArrayList<RestoreOp>()
            for (op in ops) {
                if (op.tid in ok) {
                    okOps.add(op)
                    val cur = originals[op.key]
                    if (cur != null) {
                        if (cur.legacy) {
                            originals.remove(op.key)
                        } else {
                            originals[op.key] = cur.copy(applied = cur.original)
                        }
                        changed = true
                    }
                }
            }
            for ((pid, wops) in watermarkOps) {
                if (wops.isNotEmpty() && wops.all { it.tid in ok }) {
                    if (removeWatermark(pid)) changed = true
                }
            }
            logRestoreSummary(okOps)
            if (changed) saveLocked()
        }
    }

    private fun uidPackageInfo(uid: Int): UidPackageInfo {
        synchronized(uidPackageCache) { uidPackageCache[uid]?.let { return it } }
        val pm = context.packageManager
        val pkgs = try {
            pm.getPackagesForUid(uid)?.filter { it.isNotBlank() }?.toSet().orEmpty()
        } catch (_: Throwable) {
            emptySet()
        }
        // v9.2.0 fail closed: an empty package list is never eligible and is retried later.
        if (pkgs.isEmpty()) {
            return UidPackageInfo(emptySet(), hasSystemPackage = false, failed = true)
        }
        var hasSystem = false
        for (pkg in pkgs) {
            try {
                val ai = pm.getApplicationInfo(pkg, 0)
                if ((ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) {
                    hasSystem = true
                }
            } catch (_: PackageManager.NameNotFoundException) {
                // v9.2.0: any lookup failure fails closed and is not cached, so it is retried later.
                return UidPackageInfo(emptySet(), hasSystemPackage = false, failed = true)
            } catch (_: Throwable) {
                return UidPackageInfo(emptySet(), hasSystemPackage = false, failed = true)
            }
        }
        val info = UidPackageInfo(pkgs, hasSystem, failed = false)
        synchronized(uidPackageCache) {
            if (uidPackageCache.size > 1024) uidPackageCache.clear()
            uidPackageCache[uid] = info
        }
        return info
    }

    private fun excludedBgPackages(
        fgPkg: String,
        priorityPackages: Set<String>,
        gamePackages: Set<String>
    ): Set<String> {
        val out = HashSet<String>()
        if (fgPkg.isNotBlank()) out.add(fgPkg)
        launcherTarget?.packageName?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        out.add(context.packageName)
        out.addAll(priorityPackages)
        out.addAll(gamePackages)
        try {
            val def = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            )
            val keyboard = def?.substringBefore('/')?.trim().orEmpty()
            if (keyboard.isNotEmpty()) out.add(keyboard)
        } catch (_: Throwable) {
        }
        try {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.forEach { info ->
                    val pkg = info.resolveInfo?.serviceInfo?.packageName
                    if (!pkg.isNullOrBlank()) out.add(pkg)
                }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun eligibleBgPidsLocked(
        scan: ForegroundPriorityLogic.ProcScan,
        bgInfo: Map<Int, ForegroundPriorityLogic.BgProcInfo>,
        fgPkg: String,
        ownPid: Int,
        priorityPackages: Set<String>,
        gamePackages: Set<String>
    ): Set<Int> {
        val excluded = excludedBgPackages(fgPkg, priorityPackages, gamePackages)
        val out = LinkedHashSet<Int>()
        for ((pid, info) in bgInfo) {
            if (pid == ownPid) continue
            if (!scan.procs.containsKey(pid)) continue
            if (!ForegroundPriorityLogic.isBgDemoteUidRange(info.uid)) continue
            val ui = uidPackageInfo(info.uid)
            if (ui.failed) continue
            if (!ForegroundPriorityLogic.backgroundDemoteEligible(
                    uid = info.uid,
                    oomScoreAdj = info.oomScoreAdj,
                    uidPackages = ui.packages,
                    uidHasSystemPackage = ui.hasSystemPackage,
                    excludedPackages = excluded
                )
            ) continue
            out.add(pid)
        }
        return out
    }

    suspend fun tick(
        nowMs: Long,
        hwcEnabled: Boolean,
        bgEnabled: Boolean = false,
        screenInteractive: Boolean,
        sleepSaving: Boolean,
        fgPkg: String,
        hwcNice: Int,
        bgNice: Int = ForegroundPriorityLogic.DEFAULT_BG_DEMOTE_NICE,
        ownPid: Int,
        priorityPackages: Set<String>,
        gamePackages: Set<String>,
        sysUiEnabled: Boolean = false,
        sysUiNice: Int = ForegroundPriorityLogic.DEFAULT_SYSUI_NICE
    ) = mutex.withLock {
        loadLocked()
        currentCoroutineContext().ensureActive()
        if ((!hwcEnabled && !bgEnabled && !sysUiEnabled) || !screenInteractive || sleepSaving) {
            if (!inactiveRestored) restoreAllLocked()
            return@withLock
        }
        inactiveRestored = false

        val hwcTarget = ForegroundPriorityLogic.clampHwcNice(hwcNice)
        val bgTarget = ForegroundPriorityLogic.clampBgDemoteNice(bgNice)
        val sysUiTarget = ForegroundPriorityLogic.clampSysUiNice(sysUiNice)

        val fgChanged = fgPkg != lastFgPkg
        if (fgChanged) {
            lastFgPkg = fgPkg
            fgPids = emptySet()
            forceLookup = true
            lastScanMs = 0L
        }
        val bgFgChanged = bgEnabled && fgPkg.isNotBlank() && fgPkg != lastBgFgPkg
        if (bgEnabled && fgPkg.isNotBlank()) lastBgFgPkg = fgPkg

        if (bgEnabled) refreshLauncherLocked(nowMs, fgPkg)
        if (!bgEnabled) bgPids = emptySet()
        if (!hwcEnabled) {
            hwcPids = emptySet()
            forceHwcLookup = false
            hwcLookupFailures = 0
        }
        if (!bgEnabled) fgPids = emptySet()
        if (!sysUiEnabled) sysUiPids = emptySet()
        val sysUiDue = sysUiEnabled && (forceSysUiLookup ||
            (sysUiPids.isEmpty() && nowMs - lastSysUiLookupMs >= ForegroundPriorityLogic.LOOKUP_RETRY_MS))

        val needFgLookup = bgEnabled
        val missingFg = needFgLookup && fgPkg.isNotBlank() && fgPids.isEmpty()
        val retryDue = nowMs - lastLookupMs >= ForegroundPriorityLogic.LOOKUP_RETRY_MS
        val hwcRetryDelayMs = minOf(
            ForegroundPriorityLogic.LOOKUP_RETRY_MS shl hwcLookupFailures.coerceAtMost(7),
            ForegroundPriorityLogic.HWC_RETRY_MAX_MS
        )
        val hwcDue = hwcEnabled &&
            (forceHwcLookup || (hwcPids.isEmpty() && nowMs - lastHwcLookupMs >= hwcRetryDelayMs))
        val fgLookupDue = needFgLookup && (forceLookup || (missingFg && retryDue))
        if (fgLookupDue || hwcDue || sysUiDue) {
            val script = ForegroundPriorityLogic.buildPidLookupScript(
                fgPkg.takeIf { needFgLookup && it.isNotBlank() },
                launcherProcess = null,
                includeHwc = hwcDue,
                includeSysUi = sysUiDue
            )
            if (script == null) {
                forceLookup = false
                forceHwcLookup = false
            } else {
                val res = try {
                    shell.exec(script)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                lastLookupMs = nowMs
                forceLookup = false
                if (res != null && (res.isSuccess || res.stdout.isNotBlank())) {
                    if (fgLookupDue) {
                        val (fgFound, _) = ForegroundPriorityLogic.parsePidLookup(res.stdout)
                        fgPids = fgFound
                        lastScanMs = 0L
                    }
                    if (sysUiDue) {
                        lastSysUiLookupMs = nowMs
                        forceSysUiLookup = false
                        val found = ForegroundPriorityLogic.parseSysUiLookup(res.stdout)
                        if (found != sysUiPids) {
                            sysUiPids = found
                            lastScanMs = 0L
                            lastFullScanMs = 0L
                        }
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

        // v9.1.0: when the foreground app changes, restore its (previously demoted) processes first,
        // before any other priority work runs in this tick.
        if (bgFgChanged && (originals.isNotEmpty() || watermarks.isNotEmpty())) {
            currentCoroutineContext().ensureActive()
            restoreForegroundProcessesLocked(fgPkg, fgPids)
        }

        val signature = buildString {
            append(hwcEnabled).append('|').append(bgEnabled).append('|')
            append(hwcTarget).append('|').append(bgTarget).append('|')
            append(fgPids.sorted().joinToString(",")).append('|')
            append(hwcPids.sorted().joinToString(",")).append('|')
            append(bgPids.sorted().joinToString(",")).append('|')
            append(sysUiEnabled).append('|').append(sysUiTarget).append('|')
            append(sysUiPids.sorted().joinToString(","))
        }
        val trackedPids = trackedPidsLocked()
        val seedDesiredPids = buildSet {
            if (hwcEnabled) addAll(hwcPids)
            if (sysUiEnabled) addAll(sysUiPids)
        }
        val includeFgPids = if (needFgLookup) fgPids else emptySet()

        val scan: ForegroundPriorityLogic.ProcScan
        if (bgEnabled) {
            val dueFull = lastFullScanMs == 0L || bgFgChanged ||
                nowMs - lastFullScanMs >= ForegroundPriorityLogic.BG_RESCAN_MS
            if (!dueFull) return@withLock
            lastFullScanMs = nowMs
            lastScanMs = nowMs
            lastTargetsSignature = signature
            val explicit = seedDesiredPids + trackedPids + bgPids + includeFgPids
            val fullScript = ForegroundPriorityLogic.buildFullScanScript(explicit, includeUserApps = true)
                ?: return@withLock
            val scanRes = try {
                shell.exec(fullScript)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: return@withLock
            val full = ForegroundPriorityLogic.parseFullScan(scanRes.stdout)
            scan = full.scan
            bgPids = eligibleBgPidsLocked(
                scan = scan,
                bgInfo = full.bgInfo,
                fgPkg = fgPkg,
                ownPid = ownPid,
                priorityPackages = priorityPackages,
                gamePackages = gamePackages
            )
        } else {
            val due = lastScanMs == 0L || nowMs - lastScanMs >= ForegroundPriorityLogic.REAPPLY_MS ||
                signature != lastTargetsSignature
            if (!due) return@withLock
            lastScanMs = nowMs
            lastTargetsSignature = signature
            val scanPids = seedDesiredPids + trackedPids + bgPids
            val scanScript = ForegroundPriorityLogic.buildThreadScanScript(scanPids) ?: return@withLock
            val scanRes = try {
                shell.exec(scanScript)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: return@withLock
            scan = ForegroundPriorityLogic.parseThreadScan(scanRes.stdout)
        }

        var persistChanged = false

        // Forget processes that are gone and force a fresh lookup if a desired process vanished/restarted.
        val goneCheckPids = seedDesiredPids + trackedPids + bgPids + includeFgPids
        val gonePids = goneCheckPids.filter { it !in scan.procs }.toSet()
        if (gonePids.isNotEmpty()) {
            for (pid in gonePids) {
                if (removeSavedPid(pid)) persistChanged = true
                if (removeWatermark(pid)) persistChanged = true
            }
            if (fgPids.any { it in gonePids }) {
                fgPids = fgPids - gonePids
                forceLookup = true
            }
            if (hwcPids.any { it in gonePids }) {
                hwcPids = hwcPids - gonePids
                forceHwcLookup = true
                lastHwcLookupMs = 0L
                hwcLookupFailures = 0
            }
            if (sysUiPids.any { it in gonePids }) {
                sysUiPids = sysUiPids - gonePids
                forceSysUiLookup = true
            }
            if (bgPids.any { it in gonePids }) bgPids = bgPids - gonePids
        }

        val desired = ForegroundPriorityLogic.planTargets(
            hwcPids = if (hwcEnabled) hwcPids else emptySet(),
            hwcNice = hwcTarget,
            bgPids = if (bgEnabled) bgPids else emptySet(),
            bgNice = bgTarget,
            sysUiPids = if (sysUiEnabled) sysUiPids else emptySet(),
            sysUiNice = sysUiTarget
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
            if (target.role != ForegroundPriorityLogic.Role.BG_USER && currentLauncher != null) {
                if (ForegroundPriorityLogic.commMatches(comm, currentLauncher.processName) ||
                    ForegroundPriorityLogic.commMatches(comm, currentLauncher.packageName)
                ) continue
            }
            validDesired[pid] = target
        }

        // ---- Restore planning: fully restore processes that are no longer desired, transition threads
        // whose previous direction is opposite to the role they now hold, and restore inherited threads
        // covered by a process demote watermark. ----
        val restoreOps = ArrayList<RestoreOp>()
        val transitionKeys = HashSet<Long>()
        val watermarkOps = LinkedHashMap<Int, List<RestoreOp>>()
        val validPids = validDesired.keys
        for (pid in validPids) {
            val target = validDesired[pid] ?: continue
            val proc = scan.procs[pid] ?: continue
            val keys = originals.keys.filter { pidOfKey(it) == pid }
            if (keys.isNotEmpty()) {
                val savedComm = originals[keys.first()]?.comm.orEmpty()
                if (savedComm.isNotEmpty() &&
                    !ForegroundPriorityLogic.commMatches(proc.comm, savedComm)
                ) {
                    for (k in keys) if (originals.remove(k) != null) persistChanged = true
                    if (removeWatermark(pid)) persistChanged = true
                }
            }
            val threads = scan.threads[pid].orEmpty()
            val threadMap = threads.associateBy { it.tid }
            val activeKeys = originals.keys.filter { pidOfKey(it) == pid }
            for (k in activeKeys) {
                val rec = originals[k] ?: continue
                val t = threadMap[rec.tid]
                if (t == null) {
                    if (originals.remove(k) != null) persistChanged = true
                    continue
                }
                if (rec.starttime > 0L && t.starttime > 0L && rec.starttime != t.starttime) {
                    if (originals.remove(k) != null) persistChanged = true
                    continue
                }
                if (FramePacerOwnership.isPriorityOwned(rec.tid)) continue
                if (ForegroundPriorityLogic.isSchedRealtime(t.policy)) {
                    if (originals.remove(k) != null) persistChanged = true
                    continue
                }
                if (rec.legacy) {
                    val op = restoreOpFromRecord(rec, k, t, pid, transition = true)
                    if (op == null) {
                        if (originals.remove(k) != null) persistChanged = true
                    } else {
                        restoreOps.add(op)
                        transitionKeys.add(k)
                    }
                    continue
                }
                if (rec.original == rec.applied) {
                    if (originals.remove(k) != null) persistChanged = true
                    continue
                }
                if (t.nice != rec.applied) {
                    // Externally changed / stale write: drop the record for an active target; the apply
                    // pass below may establish a fresh baseline from the current nice.
                    if (originals.remove(k) != null) persistChanged = true
                    continue
                }
                val savedBoosted = rec.applied < rec.original
                val invert = target.role == ForegroundPriorityLogic.Role.BG_USER && savedBoosted
                if (invert) {
                    val st = if (rec.starttime > 0L) rec.starttime else t.starttime
                    if (st <= 0L) {
                        if (originals.remove(k) != null) persistChanged = true
                        continue
                    }
                    restoreOps.add(RestoreOp(k, pid, rec.tid, rec, st, transition = true))
                    transitionKeys.add(k)
                }
            }
            val wm = watermarks[pid]
            if (wm != null && target.role != ForegroundPriorityLogic.Role.BG_USER) {
                val wops = buildWatermarkOpsLocked(wm, proc, threads)
                if (wops.isEmpty()) {
                    if (removeWatermark(pid)) persistChanged = true
                } else {
                    watermarkOps[pid] = wops
                    restoreOps.addAll(wops)
                    for (op in wops) transitionKeys.add(op.key)
                }
            }
        }
        val trackedNow = (originals.keys.map { pidOfKey(it) } + watermarks.keys).distinct()
        for (pid in trackedNow) {
            if (pid in validDesired) continue
            val proc = scan.procs[pid]
            val keys = originals.keys.filter { pidOfKey(it) == pid }
            if (proc == null) {
                for (k in keys) if (originals.remove(k) != null) persistChanged = true
                if (removeWatermark(pid)) persistChanged = true
                continue
            }
            if (keys.isNotEmpty()) {
                val savedComm = originals[keys.first()]?.comm.orEmpty()
                if (savedComm.isNotEmpty() &&
                    !ForegroundPriorityLogic.commMatches(proc.comm, savedComm)
                ) {
                    for (k in keys) if (originals.remove(k) != null) persistChanged = true
                }
            }
            val threads = scan.threads[pid].orEmpty()
            val threadMap = threads.associateBy { it.tid }
            val activeKeys = originals.keys.filter { pidOfKey(it) == pid }
            for (k in activeKeys) {
                val rec = originals[k] ?: continue
                val t = threadMap[rec.tid]
                if (t == null) {
                    if (originals.remove(k) != null) persistChanged = true
                    continue
                }
                if (FramePacerOwnership.isPriorityOwned(rec.tid)) continue
                val op = restoreOpFromRecord(rec, k, t, pid, transition = false)
                if (op == null) {
                    if (originals.remove(k) != null) persistChanged = true
                    continue
                }
                restoreOps.add(op)
            }
            val wm = watermarks[pid]
            if (wm != null) {
                val wops = buildWatermarkOpsLocked(wm, proc, threads)
                if (wops.isEmpty()) {
                    if (removeWatermark(pid)) persistChanged = true
                } else {
                    watermarkOps[pid] = wops
                    restoreOps.addAll(wops)
                }
            }
        }
        if (persistChanged) {
            saveLocked()
            persistChanged = false
        }

        val restoredCurrent = HashMap<Long, Int>()
        if (restoreOps.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val changes = restoreOps.map { op ->
                Change(
                    key = op.key,
                    pid = op.pid,
                    tid = op.tid,
                    starttime = op.starttime,
                    expectedNice = op.saved.applied,
                    targetNice = op.saved.original,
                    comm = op.saved.comm,
                    role = null,
                    restore = true
                )
            }
            val ok = executeGrouped(changes)
            var ch = false
            val okOps = ArrayList<RestoreOp>()
            for (op in restoreOps) {
                if (op.tid in ok) {
                    okOps.add(op)
                    val cur = originals[op.key]
                    if (cur != null) {
                        if (cur.legacy) {
                            originals.remove(op.key)
                        } else {
                            originals[op.key] = cur.copy(applied = cur.original)
                        }
                        ch = true
                    }
                    if (op.transition) restoredCurrent[op.key] = op.saved.original
                }
            }
            for ((pid, wops) in watermarkOps) {
                if (wops.isNotEmpty() && wops.all { it.tid in ok }) {
                    if (removeWatermark(pid)) ch = true
                }
            }
            logRestoreSummary(okOps)
            if (ch) saveLocked()
        }
        val blockedTransitionKeys = transitionKeys.filter { it !in restoredCurrent.keys }.toSet()

        currentCoroutineContext().ensureActive()

        // ---- Apply planning: per-thread baseline for newly seen threads. ----
        val applyChanges = ArrayList<Change>()
        for ((pid, target) in validDesired) {
            val proc = scan.procs[pid] ?: continue
            val comm = proc.comm
            val threads = scan.threads[pid].orEmpty()
            if (threads.isEmpty()) continue
            val keyMain = keyOf(pid, pid)
            val mainThreadNice = threads.firstOrNull { it.tid == pid }?.nice
            val processBaseline = originals[keyMain]?.original ?: mainThreadNice
            val processApplied = mostCommonApplied(originals.values.filter { it.pid == pid })
            val wm = watermarks[pid]
            for (t in threads) {
                if (FramePacerOwnership.isPriorityOwned(t.tid)) continue
                if (ForegroundPriorityLogic.isSchedRealtime(t.policy)) continue
                val k = keyOf(pid, t.tid)
                if (k in blockedTransitionKeys) continue
                val current = restoredCurrent[k] ?: t.nice
                val targetNice = if (target.role == ForegroundPriorityLogic.Role.SYSUI) {
                    val baseline = originals[k]?.takeIf { it.applied == current }?.original
                        ?: ForegroundPriorityLogic.newThreadBaseline(
                            pid, t.tid, t.starttime, current, processBaseline, processApplied,
                            target.role, wm
                        )
                    ForegroundPriorityLogic.sysUiTargetNice(baseline, sysUiTarget) ?: continue
                } else {
                    ForegroundPriorityLogic.targetNiceForThread(
                        role = target.role,
                        bgNice = bgTarget,
                        hwcNice = hwcTarget
                    )
                }
                var saved = originals[k]
                if (saved != null) {
                    if (saved.starttime > 0L && t.starttime > 0L && saved.starttime != t.starttime) {
                        originals.remove(k)
                        persistChanged = true
                        saved = null
                    } else if (saved.applied != current) {
                        originals.remove(k)
                        persistChanged = true
                        saved = null
                    }
                }
                if (saved != null) {
                    if (saved.original == saved.applied) {
                        // Fully restored (e.g. transition restore just completed): either apply the new
                        // role from this clean baseline or forget the now neutral record.
                        if (ForegroundPriorityLogic.shouldApplyNiceChange(target.role, current, targetNice)) {
                            val st = if (saved.starttime > 0L) saved.starttime else t.starttime
                            if (st <= 0L) continue
                            val updated = saved.copy(applied = targetNice, starttime = st)
                            originals[k] = updated
                            persistChanged = true
                            applyChanges.add(
                                Change(
                                    key = k, pid = pid, tid = t.tid, starttime = st,
                                    expectedNice = current, targetNice = targetNice,
                                    comm = comm, role = target.role, restore = false,
                                    previous = saved
                                )
                            )
                        } else {
                            originals.remove(k)
                            persistChanged = true
                        }
                    } else if (ForegroundPriorityLogic.shouldApplyNiceChange(
                            target.role, current, targetNice
                        )
                    ) {
                        val st = if (saved.starttime > 0L) saved.starttime else t.starttime
                        if (st <= 0L) continue
                        val updated = saved.copy(applied = targetNice, starttime = st)
                        originals[k] = updated
                        persistChanged = true
                        applyChanges.add(
                            Change(
                                key = k, pid = pid, tid = t.tid, starttime = st,
                                expectedNice = current, targetNice = targetNice,
                                comm = comm, role = target.role, restore = false,
                                previous = saved
                            )
                        )
                    }
                } else {
                    // A thread created after the demote watermark inherited the demote nice; an older
                    // unrecorded thread that already had that nice is left alone.
                    val original = ForegroundPriorityLogic.newThreadBaseline(
                        pid = pid,
                        tid = t.tid,
                        starttime = t.starttime,
                        currentNice = current,
                        processBaseline = processBaseline,
                        processAppliedNice = processApplied,
                        role = target.role,
                        watermark = wm
                    )
                    if (ForegroundPriorityLogic.shouldApplyNiceChange(
                            target.role, current, targetNice
                        )
                    ) {
                        val st = t.starttime
                        if (st <= 0L) continue
                        val rec = ForegroundPriorityLogic.SavedNice(
                            pid = pid,
                            tid = t.tid,
                            starttime = st,
                            original = original,
                            applied = targetNice,
                            comm = comm
                        )
                        originals[k] = rec
                        persistChanged = true
                        applyChanges.add(
                            Change(
                                key = k, pid = pid, tid = t.tid, starttime = st,
                                expectedNice = current, targetNice = targetNice,
                                comm = comm, role = target.role, restore = false,
                                previous = null
                            )
                        )
                    } else if (original != current) {
                        // New thread inherited the nice value applied to its process: remember its
                        // real baseline so it is restored when the process later leaves the role.
                        val rec = ForegroundPriorityLogic.SavedNice(
                            pid = pid,
                            tid = t.tid,
                            starttime = t.starttime,
                            original = original,
                            applied = current,
                            comm = comm
                        )
                        originals[k] = rec
                        persistChanged = true
                    }
                }
            }
        }

        // v9.2.0: on the first demotion of a process persist its watermark before changing anything.
        val demoteApplyPids = applyChanges
            .filter { it.role == ForegroundPriorityLogic.Role.BG_USER && !it.restore }
            .map { it.pid }
            .distinct()
        for (pid in demoteApplyPids) {
            val proc = scan.procs[pid] ?: continue
            val threads = scan.threads[pid].orEmpty()
            if (threads.isEmpty()) continue
            val main = threads.firstOrNull { it.tid == pid } ?: continue
            val existing = watermarks[pid]
            if (existing != null &&
                ForegroundPriorityLogic.watermarkMatchesProcess(existing, proc.comm, main.starttime)
            ) continue
            val applied = applyChanges.firstOrNull {
                it.pid == pid && it.role == ForegroundPriorityLogic.Role.BG_USER
            }?.targetNice ?: continue
            val mainOrig = originals[keyOf(pid, pid)]?.original ?: main.nice
            val wm = ForegroundPriorityLogic.buildProcessWatermark(
                pid = pid,
                comm = proc.comm,
                threads = threads,
                appliedNice = applied,
                originalNice = mainOrig
            ) ?: continue
            watermarks[pid] = wm
            persistChanged = true
        }
        if (persistChanged) {
            saveLocked()
            persistChanged = false
        }

        if (applyChanges.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val ok = executeGrouped(applyChanges)
            if (ok.isNotEmpty()) {
                logApplySummary(applyChanges.filter { it.tid in ok })
            }
            var rollbackNeeded = false
            for (c in applyChanges) {
                if (c.tid in ok) continue
                rollbackNeeded = true
                if (c.previous == null) {
                    originals.remove(c.key)
                } else {
                    originals[c.key] = c.previous
                }
            }
            if (rollbackNeeded) saveLocked()
        }
    }
}
