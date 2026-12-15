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

import com.example.model.TickPhaseCost
import com.example.model.TickProfilerSnapshot
import java.io.File

/**
 * v6.0.0 Self-profiler: what one control tick costs, phase by phase, and what the app itself uses.
 *
 * Everything here is measured, never estimated: the engine reports the real duration of every tick phase in
 * microseconds (System.nanoTime), the loop reports the real tick interval, and this process' CPU time comes from
 * our own /proc/self/stat. The Log tab shows the snapshot, so every later optimisation has a before/after number.
 *
 * The class is used from two threads (the control loop records, the profiler job snapshots), so all state is
 * guarded by one short lock; a phase record is a couple of array writes, which is far below one tick's noise.
 */
class GovernorProfiler(private val cpuCount: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)) {

    private val lock = Any()
    private val phaseIndex = TickPhase.ORDER.withIndex().associate { (i, name) -> name to i }

    private val lastUs = LongArray(TickPhase.ORDER.size)
    private val avgUs = FloatArray(TickPhase.ORDER.size)
    private val seen = BooleanArray(TickPhase.ORDER.size)

    private var tickAvgUs = 0f
    private var tickLastUs = 0L
    private var tickPeakUs = 0L
    private var tickCount = 0L
    private var lastTickAtMs = 0L
    private var loopHz = 0f

    private var appCpuPct = 0f
    private var appCpuSeen = false
    private var lastSelfJiffies = -1L
    private var lastSelfAtMs = 0L

    private var helperReads = 0L
    private var helperFailures = 0L
    private var shellReads = 0L
    private var helperReadAvgUs = 0f
    private var shellReadAvgUs = 0f
    private var bgScanSkipped = 0L

    /** One finished tick phase, in microseconds. Called by the engine when it moves to the next phase. */
    fun onPhase(phase: String, tookUs: Long) {
        if (tookUs < 0L) return
        val idx = phaseIndex[phase] ?: return
        synchronized(lock) {
            lastUs[idx] = tookUs
            avgUs[idx] = if (seen[idx]) {
                avgUs[idx] + (tookUs - avgUs[idx]) * ALPHA
            } else {
                seen[idx] = true
                tookUs.toFloat()
            }
        }
    }

    /** One finished control tick (start of the tick to the end of its last phase). */
    fun onTick(totalUs: Long, nowMs: Long) {
        if (totalUs < 0L) return
        synchronized(lock) {
            tickLastUs = totalUs
            if (totalUs > tickPeakUs) tickPeakUs = totalUs
            tickAvgUs = if (tickCount == 0L) totalUs.toFloat() else tickAvgUs + (totalUs - tickAvgUs) * ALPHA
            tickCount++
            val prev = lastTickAtMs
            lastTickAtMs = nowMs
            if (prev > 0L) {
                val gapMs = (nowMs - prev).coerceIn(1L, MAX_LOOP_GAP_MS)
                val hz = 1000f / gapMs
                loopHz = if (loopHz <= 0f) hz else loopHz + (hz - loopHz) * ALPHA
            }
        }
    }

    /**
     * Samples this process' CPU time. [clockTicksPerSec] is the kernel USER_HZ (100 on Android, read once with
     * Os.sysconf); the result is percent of one core, and percent of the whole device beside it.
     */
    fun pollAppCpu(nowMs: Long, clockTicksPerSec: Long) {
        val jiffies = readSelfCpuJiffies() ?: return
        synchronized(lock) {
            val prevJiffies = lastSelfJiffies
            val prevAtMs = lastSelfAtMs
            lastSelfJiffies = jiffies
            lastSelfAtMs = nowMs
            if (prevJiffies < 0L || prevAtMs <= 0L || nowMs <= prevAtMs || clockTicksPerSec <= 0L) return
            val dtSec = (nowMs - prevAtMs) / 1000f
            val pct = ((jiffies - prevJiffies).coerceAtLeast(0L) * 100f / (clockTicksPerSec * dtSec))
                .coerceIn(0f, 100f * cpuCount)
            appCpuPct = if (appCpuSeen) appCpuPct + (pct - appCpuPct) * ALPHA else pct
            appCpuSeen = true
        }
    }

    /** One tick's control-file read: through the root helper or through the shared shell. */
    fun onRead(viaHelper: Boolean, tookUs: Long, ok: Boolean) {
        synchronized(lock) {
            if (viaHelper) {
                if (!ok) helperFailures++
                helperReadAvgUs = if (helperReads == 0L) tookUs.toFloat()
                else helperReadAvgUs + (tookUs - helperReadAvgUs) * ALPHA
                helperReads++
            } else {
                shellReadAvgUs = if (shellReads == 0L) tookUs.toFloat()
                else shellReadAvgUs + (tookUs - shellReadAvgUs) * ALPHA
                shellReads++
            }
        }
    }

    /** v6.0.0: the background process scan was skipped because total CPU load was too low to contend with. */
    fun onBackgroundScanSkipped() {
        synchronized(lock) { bgScanSkipped++ }
    }

    fun reset() {
        synchronized(lock) {
            lastUs.fill(0L)
            avgUs.fill(0f)
            seen.fill(false)
            tickAvgUs = 0f
            tickLastUs = 0L
            tickPeakUs = 0L
            tickCount = 0L
            lastTickAtMs = 0L
            loopHz = 0f
            appCpuPct = 0f
            appCpuSeen = false
            lastSelfJiffies = -1L
            lastSelfAtMs = 0L
            helperReads = 0L
            helperFailures = 0L
            shellReads = 0L
            helperReadAvgUs = 0f
            shellReadAvgUs = 0f
            bgScanSkipped = 0L
        }
    }

    fun snapshot(): TickProfilerSnapshot = synchronized(lock) {
        val phases = ArrayList<TickPhaseCost>(TickPhase.ORDER.size)
        for (i in TickPhase.ORDER.indices) {
            if (!seen[i]) continue
            phases.add(TickPhaseCost(TickPhase.ORDER[i], avgUs[i].toLong(), lastUs[i]))
        }
        // Most expensive first: that is the phase worth looking at.
        phases.sortByDescending { it.avgUs }
        TickProfilerSnapshot(
            appCpuPct = appCpuPct,
            appCpuTotalPct = (appCpuPct / cpuCount).coerceAtLeast(0f),
            tickAvgUs = tickAvgUs.toLong(),
            tickLastUs = tickLastUs,
            tickPeakUs = tickPeakUs,
            loopHz = loopHz,
            phases = phases,
            helperReads = helperReads,
            helperReadFailures = helperFailures,
            shellReads = shellReads,
            helperReadAvgUs = helperReadAvgUs.toLong(),
            shellReadAvgUs = shellReadAvgUs.toLong(),
            backgroundScanSkipped = bgScanSkipped
        )
    }

    companion object {
        /** Weight of the newest sample in the averages (same feel as the engine's own filters). */
        private const val ALPHA = 0.2f

        /** A loop interval longer than this is a pause (screen off, sleep saving), not the tick rate. */
        private const val MAX_LOOP_GAP_MS = 5_000L

        private val WHITESPACE = Regex("\\s+")

        /** utime + stime of this process, in kernel jiffies, or null when /proc/self/stat cannot be read. */
        fun readSelfCpuJiffies(): Long? = try {
            val line = File("/proc/self/stat").readText()
            val fields = line.substringAfterLast(')', "").trim().split(WHITESPACE)
            val utime = fields.getOrNull(11)?.toLongOrNull()
            val stime = fields.getOrNull(12)?.toLongOrNull()
            if (utime != null && stime != null) utime + stime else null
        } catch (_: Throwable) {
            null
        }
    }
}
