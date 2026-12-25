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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 */

package com.example.governor

import com.example.model.GovernorConfig
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Pure, unit-testable logic for CoreGovernor 9.0.0 FramePacer.
 *
 * FramePacer is an event-driven, off-by-default frame pacing priority controller. It only ever
 * improves priority (lower nice, higher uclamp.min, narrower affinity) and never touches
 * uclamp.max, scheduling policy, global sysctls, cgroups or cpufreq limits.
 */
object FramePacerLogic {
    const val TAG = "FramePacer"
    const val PREF_NAME = "frame_pacer"
    const val PREF_SAVED = "saved"
    const val HELPER_ASSET = "framepacer_helper"
    const val HELPER_PATH = "/data/local/tmp/framepacer_helper"

    const val DEFAULT_MAX_THREADS = 8
    const val MAX_THREADS_LIMIT = 16
    const val MAX_NICE_FLOOR = -10
    const val DEFAULT_HOLD_MS = 650L
    const val DEFAULT_DECAY_MS = 1_200L
    const val DEFAULT_COOLDOWN_MS = 350L
    const val DEFAULT_DUTY_PCT = 65
    const val DUTY_WINDOW_MS = 10_000L
    const val RENICE_OK_PREFIX = "__FP_RENICE_OK_"

    const val ENTER_SCORE = 30f
    const val KEEP_SCORE = 18f
    const val SCAN_WINDOW_MS = 250L

    /** Editable FramePacer settings (the UI and the view model exchange this snapshot). */
    data class Settings(
        val enabled: Boolean = false,
        val nice: Int = -8,
        val niceStep: Int = 1,
        val niceFloor: Int = -10,
        val uclamp: Boolean = false,
        val uclampMin: Int = 512,
        val affinity: Boolean = false,
        val maxThreads: Int = DEFAULT_MAX_THREADS,
        val holdMs: Long = DEFAULT_HOLD_MS,
        val decayMs: Long = DEFAULT_DECAY_MS,
        val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
        val dutyPct: Int = DEFAULT_DUTY_PCT,
        val verboseLogging: Boolean = false
    )

    fun settingsOf(cfg: GovernorConfig): Settings = Settings(
        enabled = cfg.framePacerEnabled,
        nice = cfg.framePacerNice,
        niceStep = cfg.framePacerNiceStep,
        niceFloor = cfg.framePacerNiceFloor,
        uclamp = cfg.framePacerUclamp,
        uclampMin = cfg.framePacerUclampMin,
        affinity = cfg.framePacerAffinity,
        maxThreads = cfg.framePacerMaxThreads,
        holdMs = cfg.framePacerHoldMs,
        decayMs = cfg.framePacerDecayMs,
        cooldownMs = cfg.framePacerCooldownMs,
        dutyPct = cfg.framePacerDutyPct,
        verboseLogging = cfg.framePacerVerboseLogging
    )

    /** A thread is never boosted below -10, regardless of what the user sets. */
    fun clampNiceFloor(value: Int): Int = value.coerceIn(MAX_NICE_FLOOR, -1)

    fun clampDesiredNice(value: Int, floor: Int): Int {
        val f = clampNiceFloor(floor)
        return value.coerceIn(f, -1)
    }

    fun clampNiceStep(value: Int): Int = value.coerceIn(1, 4)

    /** 0 means uclamp.min boosting is off for this thread; never above 1024. */
    fun clampUclampMin(value: Int): Int = value.coerceIn(0, 1024)

    fun clampMaxThreads(value: Int): Int = value.coerceIn(1, MAX_THREADS_LIMIT)

    fun clampHoldMs(value: Long): Long = value.coerceIn(100L, 5_000L)

    fun clampDecayMs(value: Long): Long = value.coerceIn(100L, 10_000L)

    fun clampCooldownMs(value: Long): Long = value.coerceIn(0L, 5_000L)

    fun clampDutyPct(value: Int): Int = value.coerceIn(10, 100)

    /**
     * Nice value for one boost step. Ramps from the current nice toward [desiredNice] by at most
     * [step], never below the effective floor (capped at -10), and never makes the current value worse.
     */
    fun nextBoostNice(currentNice: Int, desiredNice: Int, step: Int, floor: Int): Int {
        val f = clampNiceFloor(floor)
        val aim = maxOf(desiredNice.coerceIn(f, -1), f)
        val stepped = currentNice - clampNiceStep(step)
        val next = maxOf(aim, stepped)
        return minOf(currentNice, next)
    }

    /** uclamp.min can only rise toward [desiredMin], capped by the thread's current uclamp.max. */
    fun nextBoostUclampMin(currentMin: Int, currentMax: Int, desiredMin: Int): Int {
        val want = clampUclampMin(desiredMin)
        if (want <= 0 || want <= currentMin) return currentMin
        val cap = if (currentMax > 0) currentMax else want
        return maxOf(currentMin, minOf(want, cap))
    }

    /** Affinity can only narrow the current mask inside [allowedMask]; never adds a core. */
    fun nextAffinityMask(currentMask: Long, allowedMask: Long): Long {
        if (allowedMask == 0L) return currentMask
        val next = currentMask and allowedMask
        return if (next == 0L) currentMask else next
    }

    fun maskBit(cpu: Int): Long = if (cpu in 0..63) (1L shl cpu) else 0L

    fun coresToMask(cores: Set<Int>): Long {
        var m = 0L
        for (c in cores) if (c in 0..63) m = m or (1L shl c)
        return m
    }

    fun maskToCores(mask: Long): Set<Int> {
        val out = LinkedHashSet<Int>()
        for (c in 0..7) if ((mask and (1L shl c)) != 0L) out.add(c)
        return out
    }

    fun formatMaskHex(mask: Long): String = java.lang.Long.toHexString(mask)

    fun parseMaskHex(text: String): Long? {
        val s = text.trim()
        if (s.isEmpty() || s.length > 16 || s.any { it !in "0123456789abcdefABCDEF" }) return null
        return try {
            java.lang.Long.parseUnsignedLong(s, 16)
        } catch (_: Throwable) {
            null
        }
    }

    /** Parses a /proc status Cpus_allowed_list value such as "0-2,6-7". */
    fun parseCpuList(text: String): Long {
        var mask = 0L
        for (part in text.trim().split(',')) {
            if (part.isEmpty()) continue
            val dash = part.indexOf('-')
            if (dash > 0) {
                val lo = part.substring(0, dash).trim().toIntOrNull() ?: continue
                val hi = part.substring(dash + 1).trim().toIntOrNull() ?: continue
                if (lo <= hi) for (c in lo..minOf(hi, 63)) if (c >= 0) mask = mask or (1L shl c)
            } else {
                val c = part.trim().toIntOrNull() ?: continue
                if (c in 0..63) mask = mask or (1L shl c)
            }
        }
        return mask
    }

    enum class PidRole { FG, LAUNCHER, IME, SYSTEMUI, SYSTEM_SERVER, SURFACE_FLINGER, COMPOSER }

    enum class ThreadKind {
        UI_MAIN, RENDER, HWUI_WORKER, GPU_SUBMIT, DISPLAY, INPUT_ANIM,
        GAME_BUSY, FOREGROUND_ACTIVE, EXCLUDED
    }

    enum class MissCause { NONE, CPU_RUNNABLE_WAIT, SLOW_CORE, THERMAL_POWER_CAP, GPU_BOUND, BLOCKED_IO, UNKNOWN }

    data class ProcRef(val pid: Int, val role: PidRole)

    data class RawThread(
        val pid: Int,
        val tid: Int,
        val comm: String,
        val starttime: Long,
        val nice: Int,
        val state: Char,
        val policy: Int,
        val uclampMin: Int,
        val uclampMax: Int,
        val affinityMask: Long,
        val cpuMs: Long,
        /** Run-queue wait accumulated in /proc/<tid>/schedstat, microseconds. */
        val waitUs: Long,
        val lastCpu: Int
    )

    data class ThreadEvidence(
        val thread: RawThread,
        val role: PidRole,
        val kind: ThreadKind,
        val cpuDeltaMs: Long,
        val waitDeltaMs: Float,
        val cpuPct: Float,
        val score: Float,
        val candidate: Boolean,
        val affinityEligible: Boolean
    )

    data class FrameContext(
        val nowMs: Long,
        val foregroundPackage: String,
        val isGame: Boolean,
        val touchAgeMs: Long,
        val launchAgeMs: Long,
        val fps: Float,
        val targetFps: Float,
        val frameMiss: Boolean,
        val thermalOrPowerCapped: Boolean,
        val gpuLoadPct: Float,
        val thermalCapPct: Float,
        val powerCapPct: Float,
        val screenInteractive: Boolean,
        val sleepSaving: Boolean,
        val preferredCores: Set<Int> = emptySet(),
        val affinityEnabled: Boolean = false
    ) {
        val touchActive: Boolean get() = touchAgeMs in 0..1_000L
        val launchActive: Boolean get() = launchAgeMs in 0..1_500L
        val frameActive: Boolean get() = fps > 1f
    }

    data class MissDiagnosis(
        val cause: MissCause,
        val lateThreadTid: Int = -1,
        val lateThreadComm: String = "",
        val lateThreadPid: Int = -1,
        val detail: String = "",
        val actionUseful: Boolean = false
    ) {
        fun summary(): String = when (cause) {
            MissCause.NONE -> detail.ifBlank { "No missed frame detected" }
            MissCause.CPU_RUNNABLE_WAIT -> "CPU runnable wait on ${lateThreadComm.ifBlank { "thread $lateThreadTid" }} (tid $lateThreadTid): $detail"
            MissCause.SLOW_CORE -> "Slow/low-frequency core for ${lateThreadComm.ifBlank { "thread $lateThreadTid" }} (tid $lateThreadTid): $detail"
            MissCause.THERMAL_POWER_CAP -> "Thermal/power cap: $detail"
            MissCause.GPU_BOUND -> "GPU-bound frame: $detail"
            MissCause.BLOCKED_IO -> "Blocked I/O on ${lateThreadComm.ifBlank { "thread $lateThreadTid" }} (tid $lateThreadTid): $detail"
            MissCause.UNKNOWN -> "Missed frame, cause not yet isolated: $detail"
        }
    }

    data class SavedThread(
        val bootId: String,
        val pid: Int,
        val tid: Int,
        val starttime: Long,
        val comm: String,
        val origNice: Int,
        val origUmin: Int,
        val origMask: Long,
        val appliedNice: Int,
        val appliedUmin: Int,
        val appliedMask: Long,
        val appliedAtMs: Long
    )

    data class DutyWindow(val windowStartMs: Long = 0L, val activeMs: Long = 0L)

    data class SavedDecode(val entries: List<SavedThread>, val dropped: Int)

    data class StatIdentity(
        val comm: String,
        val starttime: Long,
        val nice: Int,
        val state: Char,
        val policy: Int,
        val lastCpu: Int
    )

    /** Parses one /proc/<pid>/task/<tid>/stat line (used by the nice-only shell fallback). */
    fun parseProcStatLine(line: String): StatIdentity? {
        val l = line.lastIndexOf(')')
        val o = line.indexOf('(')
        if (o < 0 || l <= o + 1) return null
        val comm = line.substring(o + 1, l)
        val rest = line.substring(l + 1).trim().split(Regex("\\s+"))
        if (rest.size <= 38) return null
        val state = rest.getOrNull(0)?.firstOrNull() ?: return null
        val nice = rest.getOrNull(16)?.toIntOrNull() ?: return null
        val start = rest.getOrNull(19)?.toLongOrNull() ?: return null
        val lastCpu = rest.getOrNull(36)?.toIntOrNull() ?: -1
        val policy = rest.getOrNull(38)?.toIntOrNull() ?: 0
        return StatIdentity(comm, start, nice, state, policy, lastCpu)
    }

    private const val SAVED_SEP = '\u001F'

    fun commToHex(comm: String): String {
        val bytes = comm.toByteArray(StandardCharsets.UTF_8)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0xF])
        }
        return sb.toString()
    }

    fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        var i = 0
        while (i < out.size) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
            i++
        }
        return out
    }

    fun hexToComm(hex: String): String? {
        val b = hexToBytes(hex) ?: return null
        return String(b, StandardCharsets.UTF_8)
    }

    fun encodeSaved(s: SavedThread): String = listOf(
        s.bootId, s.pid.toString(), s.tid.toString(), s.starttime.toString(), commToHex(s.comm),
        s.origNice.toString(), s.origUmin.toString(), formatMaskHex(s.origMask),
        s.appliedNice.toString(), s.appliedUmin.toString(), formatMaskHex(s.appliedMask),
        s.appliedAtMs.toString()
    ).joinToString(SAVED_SEP.toString())

    fun decodeSaved(raw: String): SavedThread? {
        val p = raw.split(SAVED_SEP)
        if (p.size < 12) return null
        val boot = p[0].trim()
        val pid = p[1].toIntOrNull() ?: return null
        val tid = p[2].toIntOrNull() ?: return null
        val start = p[3].toLongOrNull() ?: return null
        val comm = hexToComm(p[4]) ?: return null
        val origNice = p[5].toIntOrNull() ?: return null
        val origUmin = p[6].toIntOrNull() ?: return null
        val origMask = parseMaskHex(p[7]) ?: return null
        val appNice = p[8].toIntOrNull() ?: return null
        val appUmin = p[9].toIntOrNull() ?: return null
        val appMask = parseMaskHex(p[10]) ?: return null
        val appliedAt = p[11].toLongOrNull() ?: return null
        if (boot.isEmpty() || pid <= 0 || tid <= 0 || start <= 0L) return null
        return SavedThread(boot, pid, tid, start, comm, origNice, origUmin, origMask, appNice, appUmin, appMask, appliedAt)
    }

    /**
     * Drops malformed records and records from another boot; boot identity cannot be reused safely.
     * When [currentBootId] is blank (not read yet), valid records are kept so a later restore can check them.
     */
    fun decodeSavedSet(values: Set<String>, currentBootId: String): SavedDecode {
        val out = ArrayList<SavedThread>()
        var dropped = 0
        for (v in values) {
            val s = decodeSaved(v)
            if (s == null) {
                dropped++
            } else if (currentBootId.isNotBlank() && s.bootId != currentBootId) {
                dropped++
            } else {
                out.add(s)
            }
        }
        return SavedDecode(out, dropped)
    }

    private val EXCLUDED_HINTS = listOf(
        "audio", "sound", "oboe", "aaudio", "camera", "watchdog", "lmk", "kswapd", "kworker",
        "thermal", "charger", "battery", "gnss", "gps", "radio", "telephony", "phone", "call",
        "rild", "logd", "logcat", "traced", "perfetto", "dex2oat", "installd", "otapreopt", "artd",
        "background", "sync", "cloud", "scan", "media", "download", "okhttp", "wifi", "bluetooth",
        "nfc", "sensor", "binder:", "hwbinder", "vndbinder", "crash", "dumpstate", "bugreport"
    )

    private val FRAME_HINTS = listOf(
        "renderthread", "hwuitask", "hwui", "unitygfxdevice", "unitymain", "gamethread", "rhi",
        "vulkan", "glthread", "egl", "gpu", "mali", "submit", "swapchain", "present", "raster",
        "compositor", "main", "uithread", "game", "rasterizer", "frame", "animation", "choreographer"
    )

    private val DISPLAY_HINTS = listOf(
        "renderengine", "composition", "composer", "allocator", "display", "refresh", "vsync",
        "gpu", "mali", "commit", "drm", "hwc", "surface", "flinger", "main", "gpu completion"
    )

    private val INPUT_ANIM_HINTS = listOf(
        "inputreader", "inputdispatcher", "android.display", "android.anim", "android.anim.lf",
        "android.ui", "android.io"
    )

    private fun lower(comm: String): String = comm.lowercase(Locale.US)

    fun isExcludedName(comm: String): Boolean {
        val l = lower(comm)
        if (l.isEmpty()) return true
        return EXCLUDED_HINTS.any { l.contains(it) }
    }

    fun classifyThread(pid: Int, tid: Int, comm: String, role: PidRole, isGame: Boolean): ThreadKind {
        if (pid <= 0 || tid <= 0 || comm.isBlank()) return ThreadKind.EXCLUDED
        val l = lower(comm)
        // A visible app's main thread is UI_MAIN even when the package name itself contains an
        // excluded word (for example "media", "sync" or "camera"); other threads still filter hints.
        val appRole = role == PidRole.FG || role == PidRole.LAUNCHER || role == PidRole.IME || role == PidRole.SYSTEMUI
        val isMain = appRole && (tid == pid || l == "main" || l.contains("uithread"))
        if (!isMain && isExcludedName(comm)) return ThreadKind.EXCLUDED
        return when (role) {
            PidRole.SYSTEM_SERVER -> {
                if (INPUT_ANIM_HINTS.any { l.contains(it) }) ThreadKind.INPUT_ANIM else ThreadKind.EXCLUDED
            }
            PidRole.SURFACE_FLINGER, PidRole.COMPOSER -> {
                if (tid == pid || DISPLAY_HINTS.any { l.contains(it) }) ThreadKind.DISPLAY else ThreadKind.EXCLUDED
            }
            PidRole.FG, PidRole.LAUNCHER, PidRole.IME, PidRole.SYSTEMUI -> {
                if (isMain) return ThreadKind.UI_MAIN
                if (l.contains("renderthread") || l == "renderthread" || l.contains("render")) return ThreadKind.RENDER
                if (l.contains("hwuitask")) return ThreadKind.HWUI_WORKER
                if (l.contains("mali") || l.contains("gpu") || l.contains("vulkan") ||
                    l.contains("glthread") || l.contains("rhi") || l.contains("egl") ||
                    l.contains("submit") || l.contains("swapchain") || l.contains("unitygfxdevice")
                ) return ThreadKind.GPU_SUBMIT
                if (isGame) return ThreadKind.GAME_BUSY
                // Any non-excluded foreground thread can still be selected on strong evidence; the
                // name is only a hint, never a whitelist.
                if (FRAME_HINTS.any { l.contains(it) }) return ThreadKind.GAME_BUSY else ThreadKind.FOREGROUND_ACTIVE
            }
        }
    }

    fun hintScore(kind: ThreadKind): Float = when (kind) {
        ThreadKind.UI_MAIN -> 33f
        ThreadKind.RENDER -> 36f
        ThreadKind.HWUI_WORKER -> 32f
        ThreadKind.GPU_SUBMIT -> 34f
        ThreadKind.DISPLAY -> 36f
        ThreadKind.INPUT_ANIM -> 34f
        ThreadKind.GAME_BUSY -> 22f
        ThreadKind.FOREGROUND_ACTIVE -> 12f
        ThreadKind.EXCLUDED -> 0f
    }

    /**
     * Scores a thread from activity deltas. A known frame-thread name only gives a head start;
     * CPU time and run-queue wait carry most of the decision, so any app or game works without a whitelist.
     */
    fun evidenceFor(
        raw: RawThread,
        role: PidRole,
        isGame: Boolean,
        prevCpuMs: Long?,
        prevWaitUs: Long?,
        windowMs: Long
    ): ThreadEvidence {
        val kind = classifyThread(raw.pid, raw.tid, raw.comm, role, isGame)
        val win = windowMs.coerceAtLeast(50L).toFloat()
        val cpuDelta = if (prevCpuMs != null) (raw.cpuMs - prevCpuMs).coerceAtLeast(0L) else 0L
        val waitDeltaUs = if (prevWaitUs != null) (raw.waitUs - prevWaitUs).coerceAtLeast(0L) else 0L
        val waitMs = waitDeltaUs / 1000f
        val cpuPct = (cpuDelta * 100f / win).coerceIn(0f, 100f)
        val waitPct = (waitMs * 100f / win).coerceIn(0f, 100f)
        val score = if (kind == ThreadKind.EXCLUDED) 0f else {
            val hint = hintScore(kind)
            val cpuScore = minOf(30f, cpuPct * 2.0f)
            val waitScore = minOf(34f, waitMs * 2.2f + waitPct * 0.5f)
            val runBonus = if (raw.state == 'R') 4f else 0f
            hint + cpuScore + waitScore + runBonus
        }
        val knownKind = kind == ThreadKind.UI_MAIN || kind == ThreadKind.RENDER ||
            kind == ThreadKind.HWUI_WORKER || kind == ThreadKind.GPU_SUBMIT ||
            kind == ThreadKind.DISPLAY || kind == ThreadKind.INPUT_ANIM || kind == ThreadKind.GAME_BUSY
        val candidate = kind != ThreadKind.EXCLUDED &&
            (knownKind || cpuPct >= 1.5f || waitMs >= 0.3f) &&
            (cpuDelta > 0L || waitMs >= 0.3f || (knownKind && raw.state == 'R'))
        val affinityEligible = role != PidRole.SYSTEM_SERVER && role != PidRole.SURFACE_FLINGER &&
            role != PidRole.COMPOSER && kind != ThreadKind.DISPLAY && kind != ThreadKind.INPUT_ANIM &&
            kind != ThreadKind.EXCLUDED
        return ThreadEvidence(raw, role, kind, cpuDelta, waitMs, cpuPct, score, candidate, affinityEligible)
    }

    /** Degraded evidence for the nice-only shell fallback (no CPU/wait counters): names + runnable state only. */
    fun fallbackEvidenceFor(raw: RawThread, role: PidRole, isGame: Boolean): ThreadEvidence {
        val kind = classifyThread(raw.pid, raw.tid, raw.comm, role, isGame)
        val knownKind = kind == ThreadKind.UI_MAIN || kind == ThreadKind.RENDER ||
            kind == ThreadKind.HWUI_WORKER || kind == ThreadKind.GPU_SUBMIT ||
            kind == ThreadKind.DISPLAY || kind == ThreadKind.INPUT_ANIM || kind == ThreadKind.GAME_BUSY
        val runnable = raw.state == 'R'
        val score = if (kind == ThreadKind.EXCLUDED) 0f else hintScore(kind) + (if (runnable) 10f else 0f)
        val candidate = kind != ThreadKind.EXCLUDED && (knownKind || runnable)
        val affinityEligible = false
        return ThreadEvidence(raw, role, kind, 0L, 0f, 0f, score, candidate, affinityEligible)
    }

    private fun isSlowCore(cpu: Int, preferred: Set<Int>): Boolean =
        cpu >= 0 && preferred.isNotEmpty() && cpu !in preferred

    /**
     * Isolates the likely cause of a missed frame from runtime evidence. Only claims priority can help
     * when the top candidate is waiting on a run queue (or sitting on a slower core with affinity enabled).
     */
    fun diagnoseMiss(ctx: FrameContext, evidence: List<ThreadEvidence>): MissDiagnosis {
        if (!ctx.frameMiss) return MissDiagnosis(MissCause.NONE, detail = "No missed frame detected")
        val ranked = evidence.filter { it.candidate && it.kind != ThreadKind.EXCLUDED }.sortedWith(
            compareByDescending<ThreadEvidence> { it.waitDeltaMs * 2.5f + it.score }
                .thenByDescending { it.cpuPct }
                .thenBy { it.thread.tid }
        )
        val top = ranked.firstOrNull()
            ?: return MissDiagnosis(MissCause.UNKNOWN, detail = "no active frame-producing thread found")
        if (ctx.thermalOrPowerCapped) {
            return MissDiagnosis(
                MissCause.THERMAL_POWER_CAP, top.thread.tid, top.thread.comm, top.thread.pid,
                detail = "thermal cap ${ctx.thermalCapPct.toInt()}% / power cap ${ctx.powerCapPct.toInt()}% is holding clocks; priority cannot override it",
                actionUseful = false
            )
        }
        if (top.thread.state == 'D') {
            return MissDiagnosis(
                MissCause.BLOCKED_IO, top.thread.tid, top.thread.comm, top.thread.pid,
                detail = "thread is in uninterruptible sleep (I/O or driver wait); priority cannot help",
                actionUseful = false
            )
        }
        val waitMs = top.waitDeltaMs
        if (ctx.gpuLoadPct >= 85f && waitMs < 0.3f) {
            return MissDiagnosis(
                MissCause.GPU_BOUND, top.thread.tid, top.thread.comm, top.thread.pid,
                detail = "GPU load ${ctx.gpuLoadPct.toInt()}%, CPU run-queue wait ${"%.2f".format(Locale.US, waitMs)}ms; priority cannot help",
                actionUseful = false
            )
        }
        if (waitMs >= 0.3f) {
            return MissDiagnosis(
                MissCause.CPU_RUNNABLE_WAIT, top.thread.tid, top.thread.comm, top.thread.pid,
                detail = "waited ${"%.2f".format(Locale.US, waitMs)}ms on run queue, CPU ${"%.1f".format(Locale.US, top.cpuPct)}% in window",
                actionUseful = true
            )
        }
        if (isSlowCore(top.thread.lastCpu, ctx.preferredCores)) {
            val canMove = ctx.affinityEnabled && top.affinityEligible
            return MissDiagnosis(
                MissCause.SLOW_CORE, top.thread.tid, top.thread.comm, top.thread.pid,
                detail = "ran on CPU ${top.thread.lastCpu}, outside preferred cores ${ctx.preferredCores.sorted().joinToString(",")}" +
                    if (canMove) "; affinity can move it" else "; placement cannot be changed for this thread or affinity is off",
                actionUseful = canMove
            )
        }
        return MissDiagnosis(
            MissCause.UNKNOWN, top.thread.tid, top.thread.comm, top.thread.pid,
            detail = "late candidate ${top.thread.comm} has little run-queue wait (${"%.2f".format(Locale.US, waitMs)}ms), state ${top.thread.state}, CPU ${"%.1f".format(Locale.US, top.cpuPct)}%; priority cannot help",
            actionUseful = false
        )
    }

    /** Whether the current event justifies touching priorities at all. */
    fun allowNewBoosts(ctx: FrameContext, diagnosis: MissDiagnosis, budgetExceeded: Boolean): Boolean {
        if (!ctx.screenInteractive || ctx.sleepSaving) return false
        if (ctx.thermalOrPowerCapped) return false
        if (budgetExceeded) return false
        if (ctx.frameMiss) return diagnosis.actionUseful
        return ctx.touchActive || ctx.launchActive || ctx.frameActive
    }

    /** Sorted, stable order for filling the capped boost set. */
    fun rankEvidence(evidence: List<ThreadEvidence>): List<ThreadEvidence> =
        evidence.filter { it.candidate && it.kind != ThreadKind.EXCLUDED }
            .sortedWith(
                compareByDescending<ThreadEvidence> { it.score }
                    .thenByDescending { it.waitDeltaMs }
                    .thenByDescending { it.cpuPct }
                    .thenBy { it.thread.tid }
            )

    fun eligibleForBoost(
        e: ThreadEvidence,
        nowMs: Long,
        cooldownUntil: Map<Int, Long>,
        enterScore: Float = ENTER_SCORE
    ): Boolean {
        if (!e.candidate || e.kind == ThreadKind.EXCLUDED) return false
        if (e.score < enterScore) return false
        val until = cooldownUntil[e.thread.tid] ?: 0L
        return nowMs >= until
    }

    fun shouldKeepBoosted(e: ThreadEvidence?, nowMs: Long, lastActiveMs: Long, holdMs: Long, decayMs: Long, keepScore: Float = KEEP_SCORE): Boolean {
        if (e == null || !e.candidate || e.kind == ThreadKind.EXCLUDED || e.score < keepScore) return false
        return nowMs - lastActiveMs <= clampHoldMs(holdMs) + clampDecayMs(decayMs)
    }

    /** Full duty-window step with explicit elapsed time since the previous sample. */
    fun stepDutyWindow(
        state: DutyWindow,
        nowMs: Long,
        deltaMs: Long,
        boosted: Boolean,
        maxDutyPct: Int,
        windowMs: Long = DUTY_WINDOW_MS
    ): Pair<DutyWindow, Boolean> {
        val win = windowMs.coerceAtLeast(1_000L)
        var start = state.windowStartMs
        var active = state.activeMs
        if (start <= 0L || nowMs < start || nowMs - start >= win) {
            start = nowMs
            active = 0L
        } else if (boosted) {
            active = (active + deltaMs.coerceIn(0L, win)).coerceAtMost(win)
        }
        val over = active > win * clampDutyPct(maxDutyPct) / 100L
        return DutyWindow(start, active) to over
    }

    /** One guarded shell renice request for the nice-only fallback path. */
    data class GuardedRenice(
        val tid: Int,
        val expectedNice: Int,
        val expectedStart: Long,
        val delta: Int
    )

    /**
     * Shell fallback for applying nice without the native helper. Before calling `renice`, the script
     * re-reads /proc/<tid>/stat and only proceeds when both the expected starttime and current nice
     * still match the scanned identity. That prevents a stale scan or an external nice change from
     * being worsened by a relative renice.
     */
    fun buildGuardedReniceScript(ops: List<GuardedRenice>): String {
        val valid = ops.filter {
            it.tid > 0 && it.expectedNice in -10..19 && it.expectedStart > 0L && it.delta != 0 &&
                it.delta in -29..29 && (it.expectedNice + it.delta) in -10..19
        }
        if (valid.isEmpty()) return ""
        val sb = StringBuilder(256 + valid.size * 40)
        sb.append("__fp_renice() { ")
        sb.append("t=${'$'}1; n=${'$'}2; s=${'$'}3; d=${'$'}4; ")
        sb.append("l=${'$'}(cat /proc/${'$'}t/stat 2>/dev/null) || return 0; ")
        sb.append("r=${'$'}{l##*') '}; set -- ${'$'}r; shift 16 || return 0; ")
        sb.append("[ \"${'$'}1\" = \"${'$'}n\" ] && [ \"${'$'}4\" = \"${'$'}s\" ] || return 0; ")
        sb.append("renice -n \"${'$'}d\" -p \"${'$'}t\" >/dev/null 2>&1 && echo '")
        sb.append(RENICE_OK_PREFIX).append("'${'$'}t; }; ")
        for (op in valid) {
            sb.append("__fp_renice ${op.tid} ${op.expectedNice} ${op.expectedStart} ${op.delta}; ")
        }
        return sb.toString()
    }

    fun parseGuardedReniceOk(stdout: String): Set<Int> {
        val ok = HashSet<Int>()
        for (raw in stdout.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith(RENICE_OK_PREFIX)) continue
            line.substring(RENICE_OK_PREFIX.length).toIntOrNull()?.let { ok.add(it) }
        }
        return ok
    }

    fun effectivePreferredCores(availableCores: Set<Int>, affinityMask: Long): Set<Int> {
        val out = LinkedHashSet<Int>()
        for (c in availableCores.sorted()) if (c in 0..7 && (affinityMask and (1L shl c)) != 0L) out.add(c)
        return out
    }
}
