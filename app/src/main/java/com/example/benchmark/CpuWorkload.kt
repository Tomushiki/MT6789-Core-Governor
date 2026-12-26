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

package com.example.benchmark

import java.util.concurrent.atomic.AtomicLong

/**
 * Fixed CPU work: integer mixing, double maths and L1-sized memory traffic. Every chunk feeds the
 * next one and the final state is published to a volatile field, so none of it can be removed.
 */
object CpuWorkload {
    const val ITERATIONS_PER_CHUNK = 20_000
    private const val SLOTS = 2048

    @Volatile
    var sink: Long = 0L

    fun newBuffer(): LongArray = LongArray(SLOTS) { it * -7046029254386353131L }

    fun chunk(seed: Long, buf: LongArray): Long {
        var x = seed or 1L
        var f = 1.0001
        for (i in 0 until ITERATIONS_PER_CHUNK) {
            x = x xor (x shl 13)
            x = x xor (x ushr 7)
            x = x xor (x shl 17)
            val idx = (x.toInt() ushr 3) and (SLOTS - 1)
            x += buf[idx] * 31L
            buf[idx] = x
            f = f * 1.0000001 + (x and 1023L) * 1e-9
            if (f > 2.0) f -= 1.0
        }
        return x + java.lang.Double.doubleToRawLongBits(f)
    }

    /** Runs chunks while [keepGoing]; every finished chunk is added to [done]. */
    fun run(seed: Long, done: AtomicLong, keepGoing: () -> Boolean) {
        val buf = newBuffer()
        var state = seed
        while (keepGoing()) {
            state = chunk(state, buf)
            done.incrementAndGet()
        }
        sink = state
    }
}
