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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors

/**
 * v4.3 / v4.3.1 Client of the root helper ([FastWriterMain]). The helper starts once as root, keeps the frequency files
 * open and writes each value directly, so a write costs about one pipe round trip instead of a whole shell command.
 *
 * Supports isolated instances (fast switcher, control CPU, control GPU) via [label] and [niceName].
 * Never blocks the caller to start: until the helper says READY, [write] returns null and the caller uses its normal
 * shell path. Any trouble (helper cannot start, pipe breaks, a call hangs) also returns null, the helper is dropped and
 * restarted after a pause, and after [MAX_FAILURES] failures it stays off for the session.
 */
class FastWriter(
    private val apkPath: String,
    private val label: String = "Fast writer",
    private val niceName: String = "cg-fastwrite",
    private val onLog: (String) -> Unit
) : FastWriteTransport {
    private enum class State { IDLE, STARTING, READY, FAILED, DISABLED }

    @Volatile private var state = State.IDLE
    @Volatile private var retryAtMs = 0L
    @Volatile private var failures = 0
    @Volatile private var generation = 0L
    @Volatile private var closed = false

    private val mutex = Mutex()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CoreGov-$niceName").apply { isDaemon = true }
    }
    private val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    override val isReady: Boolean get() = state == State.READY
    override val isDisabled: Boolean get() = state == State.DISABLED

    /** Starts the helper in the background if it is not running and not waiting out a failure pause. */
    @Synchronized
    override fun startAsync() {
        if (closed) return
        if (apkPath.isBlank()) {
            if (state != State.DISABLED) {
                state = State.DISABLED
                onLog("$label off for this session (missing APK path); using the normal shell")
            }
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val canStart = state == State.IDLE || (state == State.FAILED && now >= retryAtMs)
        if (!canStart) return
        state = State.STARTING
        val launchGen = ++generation
        scope.launch { startHelper(launchGen) }
    }

    private suspend fun startHelper(launchGen: Long) {
        mutex.withLock {
            if (closed || generation != launchGen) return@withLock
            withContext(dispatcher) {
                if (closed || generation != launchGen) return@withContext
                val t0 = android.os.SystemClock.elapsedRealtime()
                try {
                    val p = ProcessBuilder("su").redirectErrorStream(true).start()
                    process = p
                    val w = BufferedWriter(OutputStreamWriter(p.outputStream))
                    val r = BufferedReader(InputStreamReader(p.inputStream))
                    writer = w
                    reader = r
                                        val apk = "'" + apkPath.replace("'", "'\"'\"'") + "'"
                    val safeNice = niceName.replace(Regex("[^A-Za-z0-9._-]"), "-")
                    w.write("CLASSPATH=$apk exec app_process /system/bin --nice-name=$safeNice ${FastWriterMain::class.java.name}")
                    w.newLine()
                    w.flush()
                    val wd = watchdog(START_TIMEOUT_MS, p)
                    var ready = false
                    try {
                        while (true) {
                            val line = r.readLine() ?: break
                            if (line.trim() == FastWriteProtocol.READY) {
                                ready = true
                                break
                            }
                        }
                    } finally {
                        wd.cancel()
                    }
                    if (closed || generation != launchGen) {
                        teardown()
                        return@withContext
                    }
                    if (ready) {
                        failures = 0
                        state = State.READY
                        onLog("$label ready in ${android.os.SystemClock.elapsedRealtime() - t0} ms (root helper running)")
                    } else {
                        fail("helper did not start")
                    }
                } catch (t: Throwable) {
                    if (closed || generation != launchGen) {
                        teardown()
                    } else {
                        fail("helper start error: ${t.message}")
                    }
                }
            }
        }
    }

    /**
     * Writes in order. Returns one code per write (0 = written), or null when the helper cannot be used right now
     * (the caller then writes through its shell). A non-zero code means only that this write failed.
     */
    override suspend fun write(writes: List<Pair<String, String>>): IntArray? {
        if (writes.isEmpty()) return IntArray(0)
        if (closed) return null
        if (state != State.READY) {
            startAsync()
            return null
        }
        if (writes.any { !FastWriteProtocol.isEncodable(it.first, it.second) }) return null
        return mutex.withLock {
            if (closed || state != State.READY) return@withLock null
            withContext(dispatcher) { exchange(writes) }
        }
    }

    private fun exchange(writes: List<Pair<String, String>>): IntArray? {
        val w = writer ?: return null
        val r = reader ?: return null
        val p = process ?: return null
        val wd = watchdog(CALL_TIMEOUT_MS, p)
        return try {
            val sb = StringBuilder()
            for ((path, value) in writes) sb.append(FastWriteProtocol.encodeRequest(path, value))
            w.write(sb.toString())
            w.flush()
            val codes = IntArray(writes.size)
            var n = 0
            while (n < writes.size) {
                val line = r.readLine() ?: throw java.io.EOFException("helper closed")
                val code = FastWriteProtocol.parseReply(line) ?: continue
                codes[n++] = code
            }
            codes
        } catch (t: Throwable) {
            fail("helper call failed: ${t.message}")
            null
        } finally {
            wd.cancel()
        }
    }

    /**
     * v6.0.0 Reads [paths] through the same root helper, all of them in one compact reply line.
     *
     * Returns one value per path ("" when the helper could not read that node), or null when the helper cannot be
     * used right now or its reply cannot be trusted. The caller then uses its normal shell read for this tick, so a
     * helper problem never stops the control loop. Any reply that does not match the request exactly (count, code)
     * is treated as a failure, and repeated failures switch the helper off for the session via [fail].
     */
    suspend fun read(paths: List<String>): List<String>? {
        if (paths.isEmpty()) return emptyList()
        if (closed || !FastWriteProtocol.canRead(paths)) return null
        if (state != State.READY) {
            startAsync()
            return null
        }
        return mutex.withLock {
            if (closed || state != State.READY) return@withLock null
            withContext(dispatcher) { exchangeRead(paths) }
        }
    }

    private fun exchangeRead(paths: List<String>): List<String>? {
        val w = writer ?: return null
        val r = reader ?: return null
        val p = process ?: return null
        val wd = watchdog(READ_TIMEOUT_MS, p)
        return try {
            w.write(FastWriteProtocol.encodeReadRequest(paths))
            w.flush()
            // One request, exactly one reply line. Anything else (or a reply with the wrong count) means the pipe
            // is out of step, so fail fast and let the caller use the shell; the watchdog covers a silent helper.
            val line = r.readLine() ?: throw java.io.EOFException("helper closed")
            val reply = FastWriteProtocol.parseReadReply(line)
                ?: throw IllegalStateException("unexpected helper line")
            if (reply.code != 0) throw IllegalStateException("read refused (code ${reply.code})")
            if (reply.values.size != paths.size) {
                throw IllegalStateException("read reply has ${reply.values.size}/${paths.size} values")
            }
            reply.values
        } catch (t: Throwable) {
            fail("helper read failed: ${t.message}")
            null
        } finally {
            wd.cancel()
        }
    }

    /** Kills the helper if a call takes longer than [ms]; that unblocks the pending read with an I/O error. */
    private fun watchdog(ms: Long, target: Process) = scope.launch {
        delay(ms)
        try { target.destroy() } catch (_: Throwable) {}
    }

    private fun fail(reason: String) {
        failures++
        teardown()
        if (failures >= MAX_FAILURES) {
            state = State.DISABLED
            onLog("$label off for this session ($reason); falling back to the normal shell")
        } else {
            retryAtMs = android.os.SystemClock.elapsedRealtime() + RETRY_PAUSE_MS * failures
            state = State.FAILED
            onLog("$label problem ($reason); using the normal shell, retrying later")
        }
    }

    private fun teardown() {
        try { writer?.apply { write("Q\n"); flush(); close() } } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { process?.destroy() } catch (_: Throwable) {}
        writer = null
        reader = null
        process = null
    }

    /** Stops the helper (the files it held are closed). A later [startAsync] can start it again. */
    @Synchronized
    override fun stop() {
        if (closed) return
        val stopGen = ++generation
        if (state != State.DISABLED) state = State.IDLE
        scope.launch {
            mutex.withLock {
                if (closed || generation != stopGen) return@withLock
                withContext(dispatcher) {
                    if (closed || generation != stopGen) return@withContext
                    val hadProcess = process != null
                    teardown()
                    if (state != State.DISABLED) state = State.IDLE
                    if (hadProcess) onLog("$label stopped")
                }
            }
        }
    }

    /** Permanently stops the helper and shuts down its executor and coroutine scope. */
    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        generation++
        state = State.DISABLED
        try { process?.destroy() } catch (_: Throwable) {}
        scope.cancel()
        try { executor.shutdownNow() } catch (_: Throwable) {}
    }

    private companion object {
        const val START_TIMEOUT_MS = 6_000L
        const val CALL_TIMEOUT_MS = 2_000L
        const val READ_TIMEOUT_MS = 1_500L
        const val RETRY_PAUSE_MS = 30_000L
        const val MAX_FAILURES = 3
    }
}
