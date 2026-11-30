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

package com.example.root

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * v4.3.1 Asynchronous, bounded, coalescing write channel for normal GovernorEngine control-loop writes.
 *
 * Each channel (CPU or GPU) runs on its own single-thread worker and dedicated [FastWriteTransport], completely
 * isolated from both the smooth-limiter fast switcher and slow polling reads on RootShell.
 *
 * - Non-blocking from the control loop: [submit] enqueues under a short in-memory lock and returns immediately.
 * - Coalesces by target key: rapid updates to the same policy or GPU node replace the pending value in place so
 *   stale values never accumulate, while preserving atomic multi-write ordering (e.g. raising max->min, lowering min->max).
 * - Monotonic sequence numbers prevent an older queued write or fallback from executing after a newer submission.
 * - Automatically falls back to [fallbackWriteOrdered] when the fast helper is starting, unavailable, or fails.
 */
class ControlLoopWriter(
    val channelTag: String,
    private val fastWriter: FastWriteTransport,
    private val fallbackWriteOrdered: suspend (List<Pair<String, String>>) -> List<ShellResult>,
    private val maxPending: Int = 32,
    private val onLog: (isError: Boolean, tag: String, msg: String) -> Unit
) {
    data class WriteOutcome(
        val key: String,
        val writes: List<Pair<String, String>>,
        val seq: Long,
        val succeeded: Boolean,
        val usedFallback: Boolean,
        val elapsedMs: Float,
        val failedPaths: List<String>,
        val errorSummary: String?
    )

    data class StatsSnapshot(
        val coalesced: Long,
        val dropped: Long,
        val fallbacks: Long,
        val failures: Long
    )

    private class PendingEntry(
        val key: String,
        val writes: List<Pair<String, String>>,
        val seq: Long,
        val onOutcome: ((WriteOutcome) -> Unit)?
    )

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CoreGov-$channelTag").apply { isDaemon = true }
    }
    private val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var running = false
    @Volatile private var closed = false
    private var workerJob: Job? = null

    private var nextSeq = 0L
    private val pending = LinkedHashMap<String, PendingEntry>()
    private val latestSeqByKey = HashMap<String, Long>()
    private var inFlightKey: String? = null

    private val coalescedTotal = AtomicLong(0L)
    private val droppedTotal = AtomicLong(0L)
    private val fallbackTotal = AtomicLong(0L)
    private val failedTotal = AtomicLong(0L)
    @Volatile private var fallbackNoticeLogged = false
    @Volatile private var lastOverflowLogMs = 0L
    @Volatile private var lastFailureLogMs = 0L

    fun start() {
        synchronized(lock) {
            if (closed) return
            running = true
            if (workerJob?.isActive != true) {
                workerJob = scope.launch { drainLoop() }
            }
        }
        fastWriter.startAsync()
    }

    /**
     * Submits an ordered batch under [key] without blocking the caller.
     * Returns the assigned sequence number, or null if the writer is stopped/closed or [writes] is empty.
     */
    fun submit(
        key: String,
        writes: List<Pair<String, String>>,
        onOutcome: ((WriteOutcome) -> Unit)? = null
    ): Long? {
        if (writes.isEmpty()) return null
        var evicted: PendingEntry? = null
        val seq: Long = synchronized(lock) {
            if (!running || closed) {
                -1L
            } else {
                val assigned = ++nextSeq
                latestSeqByKey[key] = assigned
                if (pending.containsKey(key)) {
                    coalescedTotal.incrementAndGet()
                } else if (pending.size >= maxPending) {
                    val oldestKey = pending.keys.firstOrNull()
                    if (oldestKey != null) {
                        evicted = pending.remove(oldestKey)
                        droppedTotal.incrementAndGet()
                    }
                }
                pending[key] = PendingEntry(key, writes, assigned, onOutcome)
                assigned
            }
        }
        if (seq < 0L) return null
        evicted?.let { dropped ->
            val now = System.currentTimeMillis()
            if (now - lastOverflowLogMs >= 10_000L) {
                lastOverflowLogMs = now
                onLog(false, channelTag, "Write queue full ($maxPending); dropped oldest pending target [${dropped.key}]")
            }
            dropped.onOutcome?.invoke(
                WriteOutcome(
                    key = dropped.key,
                    writes = dropped.writes,
                    seq = dropped.seq,
                    succeeded = false,
                    usedFallback = false,
                    elapsedMs = 0f,
                    failedPaths = dropped.writes.map { it.first },
                    errorSummary = "queue overflow"
                )
            )
        }
        wakeSignal.trySend(Unit)
        return seq
    }

    /** Discards any queued write for [key] and invalidates earlier submissions for that key. */
    fun cancelKey(key: String) {
        synchronized(lock) {
            pending.remove(key)
            latestSeqByKey[key] = ++nextSeq
        }
    }

    /** Discards all queued writes (e.g. before sleep pinning or hardware restore). */
    fun clearPending() {
        synchronized(lock) {
            for (k in pending.keys) {
                latestSeqByKey[k] = ++nextSeq
            }
            pending.clear()
        }
    }

    fun isPendingOrInFlight(key: String): Boolean = synchronized(lock) {
        pending.containsKey(key) || inFlightKey == key
    }

    fun stats(): StatsSnapshot = StatsSnapshot(
        coalesced = coalescedTotal.get(),
        dropped = droppedTotal.get(),
        fallbacks = fallbackTotal.get(),
        failures = failedTotal.get()
    )

    fun stop() {
        val job: Job?
        synchronized(lock) {
            running = false
            for (k in pending.keys) {
                latestSeqByKey[k] = ++nextSeq
            }
            pending.clear()
            job = workerJob
            workerJob = null
            fallbackNoticeLogged = false
        }
        job?.cancel()
        fastWriter.stop()
    }

    fun shutdown() {
        val job: Job?
        synchronized(lock) {
            closed = true
            running = false
            pending.clear()
            latestSeqByKey.clear()
            job = workerJob
            workerJob = null
        }
        job?.cancel()
        wakeSignal.close()
        scope.cancel()
        try { executor.shutdownNow() } catch (_: Throwable) {}
        if (fastWriter is FastWriter) {
            fastWriter.close()
        } else {
            fastWriter.stop()
        }
    }

    private suspend fun drainLoop() {
        while (scope.isActive) {
            val next = synchronized(lock) {
                if (!running || closed) null
                else pending.entries.firstOrNull()?.also { pending.remove(it.key) }?.value
            }
            if (next == null) {
                try {
                    wakeSignal.receive()
                } catch (_: CancellationException) {
                    break
                } catch (_: Throwable) {
                    break
                }
                continue
            }
            try {
                processEntry(next)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                failedTotal.incrementAndGet()
                val now = System.currentTimeMillis()
                if (now - lastFailureLogMs >= 5_000L) {
                    lastFailureLogMs = now
                    onLog(true, channelTag, "Unexpected write error [${next.key}]: ${t.message}")
                }
            }
        }
    }

    private suspend fun processEntry(entry: PendingEntry) {
        val staleBeforeStart = synchronized(lock) {
            if (!running || closed || (latestSeqByKey[entry.key] ?: 0L) > entry.seq) {
                true
            } else {
                inFlightKey = entry.key
                false
            }
        }
        if (staleBeforeStart) return

        try {
            val t0 = System.nanoTime()
            val helperCodes = if (!fastWriter.isDisabled) fastWriter.write(entry.writes) else null

            val needFallback = ArrayList<Pair<String, String>>()
            if (helperCodes != null && helperCodes.size == entry.writes.size) {
                for (i in entry.writes.indices) {
                    if (helperCodes[i] != 0) needFallback.add(entry.writes[i])
                }
            } else {
                needFallback.addAll(entry.writes)
            }

            if (needFallback.isEmpty()) {
                fallbackNoticeLogged = false
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000f
                entry.onOutcome?.invoke(
                    WriteOutcome(
                        key = entry.key,
                        writes = entry.writes,
                        seq = entry.seq,
                        succeeded = true,
                        usedFallback = false,
                        elapsedMs = elapsedMs,
                        failedPaths = emptyList(),
                        errorSummary = null
                    )
                )
                return
            }

            // Never run slow fallback shell for an older value if a newer value was already submitted for this key.
            val supersededBeforeFallback = synchronized(lock) {
                !running || closed || (latestSeqByKey[entry.key] ?: 0L) > entry.seq
            }
            if (supersededBeforeFallback) return

            if (!fallbackNoticeLogged) {
                fallbackNoticeLogged = true
                val reason = when {
                    fastWriter.isDisabled -> "helper disabled"
                    !fastWriter.isReady -> "helper starting/unavailable"
                    else -> "helper write returned error"
                }
                onLog(false, channelTag, "$channelTag using normal-shell fallback ($reason)")
            }
            fallbackTotal.incrementAndGet()

            val shellResults = try {
                fallbackWriteOrdered(needFallback)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                needFallback.map { ShellResult(-1, "", t.message ?: "fallback shell error") }
            }

            val failedPaths = ArrayList<String>()
            var firstErr: String? = null
            for (i in needFallback.indices) {
                val res = shellResults.getOrNull(i)
                if (res == null || !res.isSuccess) {
                    failedPaths.add(needFallback[i].first)
                    if (firstErr == null) {
                        firstErr = res?.error?.takeIf { it.isNotBlank() }
                            ?: res?.stdout?.takeIf { it.isNotBlank() }
                            ?: "exit ${res?.exitCode ?: -1}"
                    }
                }
            }

            val allOk = failedPaths.isEmpty()
            if (!allOk) {
                failedTotal.incrementAndGet()
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000f
            entry.onOutcome?.invoke(
                WriteOutcome(
                    key = entry.key,
                    writes = entry.writes,
                    seq = entry.seq,
                    succeeded = allOk,
                    usedFallback = true,
                    elapsedMs = elapsedMs,
                    failedPaths = failedPaths,
                    errorSummary = firstErr
                )
            )
        } finally {
            synchronized(lock) {
                if (inFlightKey == entry.key) inFlightKey = null
            }
        }
    }
}
