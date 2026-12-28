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

/** Smooth limiter slice length (pure). */
object SmoothSlice {
    const val DEFAULT_MS = 50
    const val HARD_MIN_MS = 30
    const val HARD_MAX_MS = 400

    fun clampMs(ms: Int): Int = ms.coerceIn(HARD_MIN_MS, HARD_MAX_MS)

    /** Slice length: ten typical write times, inside the safe range. Unknown write time = [DEFAULT_MS]. */
    fun fromWriteMs(typicalMs: Float): Int =
        if (!(typicalMs > 0f)) DEFAULT_MS else clampMs(kotlin.math.round(typicalMs * 10f).toInt())

    /** Shortest time between two forced re-writes of one cluster after the kernel overrode the fast switcher. */
    const val FIX_MIN_INTERVAL_MS = 400L

    /**
     * v4.1.0: should the fast switcher be told to write its value again? Only when the option is on, the kernel
     * really overrode the last write, no thermal cap is active (a thermal limit must win), and the last fix was
     * at least [FIX_MIN_INTERVAL_MS] ago (no write war).
     */
    fun shouldFixDrift(enabled: Boolean, thermalCapActive: Boolean, mismatch: Boolean, nowMs: Long, lastFixMs: Long): Boolean =
        enabled && mismatch && !thermalCapActive && nowMs - lastFixMs >= FIX_MIN_INTERVAL_MS
}

/** How long writes really take. Thread-safe (the control loop and the fast switcher both write). */
class WriteLatencyTracker(private val capacity: Int = 256) {
    data class Summary(val count: Int, val avgMs: Float, val p50Ms: Float, val p90Ms: Float, val maxMs: Float)

    private val buf = FloatArray(capacity)
    private var size = 0
    private var next = 0
    private var total = 0L

    @Synchronized
    fun add(ms: Float) {
        if (!(ms >= 0f)) return
        buf[next] = ms
        next = (next + 1) % capacity
        if (size < capacity) size++
        total++
    }

    @Synchronized
    fun clear() {
        size = 0; next = 0
    }

    @Synchronized
    fun summary(): Summary? {
        if (size == 0) return null
        val a = buf.copyOf(size)
        a.sort()
        var sum = 0.0
        for (v in a) sum += v
        return Summary(size, (sum / size).toFloat(), pct(a, 0.5f), pct(a, 0.9f), a[size - 1])
    }

    private fun pct(sorted: FloatArray, p: Float): Float {
        val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }
}
