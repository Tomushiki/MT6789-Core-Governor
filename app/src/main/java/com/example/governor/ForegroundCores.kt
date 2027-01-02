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

/**
 * v12.9.0: which CPU clusters the on-screen app's threads are using (pure). Each scan reads the
 * /proc/<pid>/task stat lines; the CPU time every thread gained is credited to the core it last ran on.
 */
class ForegroundCores {
    private var pkg = ""
    private var ticks = HashMap<Int, Long>()
    private var shares: Map<Int, Float> = emptyMap()
    private var updatedMs = 0L
    private var scannedMs = 0L

    /** Root command for [app], or null when it is not yet time or the name is not a package. */
    @Synchronized
    fun scanCommand(app: String, nowMs: Long): String? {
        if (nowMs - scannedMs < SCAN_MS || !PACKAGE.matches(app)) return null
        scannedMs = nowMs
        return "for p in \$(pidof $app); do cat /proc/\$p/task/[0-9]*/stat 2>/dev/null; done"
    }

    /** [policyOf] maps a CPU number to its cluster's policy id. */
    @Synchronized
    fun update(app: String, output: String, policyOf: Map<Int, Int>, nowMs: Long) {
        if (app != pkg) {
            pkg = app
            ticks = HashMap()
            shares = emptyMap()
        }
        val next = HashMap<Int, Long>()
        val gained = HashMap<Int, Long>()
        var total = 0L
        for (line in output.lineSequence()) {
            val tid = line.substringBefore(' ').toIntOrNull() ?: continue
            // The thread name may hold spaces or brackets, so fields are counted from the last ')'.
            val f = line.substringAfterLast(')').trim().split(' ')
            val used = (f.getOrNull(11)?.toLongOrNull() ?: continue) + (f.getOrNull(12)?.toLongOrNull() ?: continue)
            next[tid] = used
            val delta = used - (ticks[tid] ?: continue)
            val policy = policyOf[f.getOrNull(36)?.toIntOrNull() ?: continue] ?: continue
            if (delta > 0L) {
                gained[policy] = (gained[policy] ?: 0L) + delta
                total += delta
            }
        }
        ticks = next
        if (total < MIN_TICKS) return
        shares = policyOf.values.toSet().associateWith { id ->
            val now = (gained[id] ?: 0L).toFloat() / total
            val before = shares[id] ?: now
            before + (now - before) * 0.5f
        }
        updatedMs = nowMs
    }

    /** Share (0..1) of [app]'s CPU time per cluster; empty when unknown or out of date. */
    @Synchronized
    fun sharesFor(app: String, nowMs: Long): Map<Int, Float> =
        if (app == pkg && nowMs - updatedMs <= STALE_MS) shares else emptyMap()

    private companion object {
        const val SCAN_MS = 2_000L
        const val STALE_MS = 6_000L
        const val MIN_TICKS = 5L
        val PACKAGE = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
    }
}
