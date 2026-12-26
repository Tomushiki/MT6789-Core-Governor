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

import android.os.Process
import android.os.SystemClock
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Worker threads of one test. Each stops by itself at its deadline even if sampling stalls. */
internal class Workers(val step: BenchStep) {
    val done = AtomicLong()
    val count = if (step.kind == BenchKind.GPU) 1 else step.cpus.size
    val tids = IntArray(count)
    private val ready = CountDownLatch(count)
    private val go = CountDownLatch(1)
    @Volatile var stop = false
    @Volatile var failed = false
    @Volatile var heartbeatMs = 0L
    @Volatile var deadlineMs = 0L

    private fun alive(): Boolean {
        val now = SystemClock.elapsedRealtime()
        return !stop && now < deadlineMs && now - heartbeatMs < 5_000L
    }

    /** [alive], plus an idle pause as long as each busy slice when the step asks for part load. */
    private fun pacedAlive(): () -> Boolean {
        val load = step.loadPct.coerceIn(10, 100)
        if (load >= 100) return ::alive
        var busySince = 0L
        return {
            val now = System.nanoTime()
            if (busySince == 0L) busySince = now
            val busy = now - busySince
            if (busy >= SLICE_NANOS) {
                Thread.sleep(busy * (100 - load) / load / 1_000_000L)
                busySince = System.nanoTime()
            }
            alive()
        }
    }

    private val threads = List(count) { i ->
        Thread({
            try {
                tids[i] = Process.myTid()
                ready.countDown()
                go.await()
                if (step.kind == BenchKind.GPU) GpuWorkload().run(done, pacedAlive())
                else CpuWorkload.run(i + 1L, done, pacedAlive())
            } catch (_: Throwable) {
                failed = true
            }
        }, "bench-$i").apply { isDaemon = true }
    }

    private companion object {
        const val SLICE_NANOS = 10_000_000L
    }

    fun launch(): Boolean {
        threads.forEach { it.start() }
        return ready.await(2, TimeUnit.SECONDS)
    }

    fun release(durationMs: Long) {
        heartbeatMs = SystemClock.elapsedRealtime()
        deadlineMs = heartbeatMs + durationMs
        go.countDown()
    }

    fun finish() {
        stop = true
        go.countDown()
        threads.forEach { it.join(3_000L) }
    }
}

/** Child of the top-app cpuset, so only the load threads move and the app's UI stays where it is. */
private const val BENCH_CPUSET = "/dev/cpuset/top-app/cg_bench"

internal suspend fun pinWorkers(host: BenchmarkHost, w: Workers): Boolean {
    // Best effort: kernels without this cpuset layout still get the taskset pin below.
    val moves = w.tids.joinToString("; ") { "echo $it > $BENCH_CPUSET/tasks" }
    host.exec(
        "mkdir -p $BENCH_CPUSET && cat /dev/cpuset/top-app/mems > $BENCH_CPUSET/mems && " +
            "echo ${w.step.cpus.joinToString(",")} > $BENCH_CPUSET/cpus && { $moves; }"
    )
    val mask = BenchmarkRules.affinityMask(w.step.cpus)
    val ok = host.exec(w.tids.joinToString(" && ") { "taskset -p $mask $it >/dev/null" })
    return ok && workersStayPinned(w)
}

/** Removes the benchmark cpuset. Call after the workers have finished. */
internal suspend fun removeBenchCpuset(host: BenchmarkHost) {
    host.exec("[ ! -d $BENCH_CPUSET ] || rmdir $BENCH_CPUSET")
}

internal fun workersStayPinned(w: Workers): Boolean = w.tids.all { tid ->
    val line = try {
        File("/proc/self/task/$tid/status").readLines().firstOrNull { it.startsWith("Cpus_allowed_list:") }
    } catch (_: Exception) {
        null
    }
    line != null && BenchmarkRules.parseCpuList(line.substringAfter(':')) == w.step.cpus.toSet()
}
