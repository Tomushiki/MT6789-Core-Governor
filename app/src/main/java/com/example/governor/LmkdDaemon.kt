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

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import android.system.Os
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Root helper (v4.6.1) that keeps priority apps out of the Android low-memory killer's reach.
 *
 * Writing /proc/<pid>/oom_score_adj alone does not work: lmkd decides from its own table, which the system fills
 * through the `lmkd` socket, and the system overwrites the rank every time an app changes state (for example the
 * moment you press Home). So this helper does what the system does: it sends lmkd an LMK_PROCPRIO packet for every
 * process of a priority app (lmkd then records the rank AND writes /proc itself), and it re-checks the real
 * rank every second (every 250 ms for a few seconds after an app switch) and sends it again when the system took
 * it back. If lmkd does not answer, it falls back to writing /proc directly and says so in its status.
 *
 * It runs as root, started by [LmkdDaemonClient] through `su -c app_process`, and exits when its stdin closes.
 *
 * App -> helper (stdin, one line each):
 *   W pkg=adj,pkg=adj   the full wanted set ("W" alone clears it)
 *   N                   an app switch happened: check fast for a few seconds
 *   T <ms>              normal check interval (250..10000)
 *   P 0|1               1 = also force ranks through /proc and report them that way (lmkd is still told)
 *   U                   ask lmkd to re-read its properties (after device_config changes)
 *   Q                   quit
 * Helper -> app (stdout):
 *   OK                  started
 *   S ...  / B          one status line per wanted app, then B (end of block); see [LmkdProtocol.encodeStat]
 *   L ok|fail <text>    state of the link to lmkd
 *   U ok|fail <text>    answer to a U request
 *   E <text>            error
 */
object LmkdDaemon {
    private const val DEFAULT_INTERVAL_MS = 1000L
    private const val BURST_INTERVAL_MS = 250L
    private const val BURST_MS = 4000L
    private const val CONN_IDLE_MS = 3000L
    private const val HEARTBEAT_MS = 3000L
    private const val IDLE_WAIT_MS = 5000L
    private const val LMKD_SETTLE_MS = 30L

    @Volatile private var wanted: Map<String, Int> = emptyMap()
    @Volatile private var intervalMs = DEFAULT_INTERVAL_MS
    @Volatile private var procOnly = false
    @Volatile private var resetState = false
    @Volatile private var burstUntil = 0L
    private val wake = LinkedBlockingQueue<Int>()

    // Pass state (main thread only).
    private val nameOfPid = HashMap<Int, String>()
    private val setTo = HashMap<Int, Int>()
    private val reverts = HashMap<String, Int>()
    private val viaLmkd = HashSet<String>()
    private var lastBlock = ""
    private var lastEmitMs = 0L
    private var lastError = ""

    // lmkd connection (shared by the main thread and the reload thread).
    private val sockLock = Any()
    private var sock: LocalSocket? = null
    private var sockLastUseMs = 0L
    private var lmkdState = ""

    private class Todo(val pid: Int, val pkg: String, val adj: Int, val before: Int)

    private fun emit(line: String) {
        println(line)
        System.out.flush()
        if (System.out.checkError()) exitProcess(0)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        Thread { readCommands() }.apply { isDaemon = true; name = "cg-lmkd-cmd"; start() }
        emit("OK")
        while (true) {
            val t0 = SystemClock.elapsedRealtime()
            try {
                pass(t0)
            } catch (t: Throwable) {
                val msg = "pass failed: ${t.javaClass.simpleName}: ${t.message}"
                if (msg != lastError) {
                    lastError = msg
                    emit("E $msg")
                }
            }
            closeIdleConnection(t0)
            val wait = when {
                wanted.isEmpty() -> IDLE_WAIT_MS
                SystemClock.elapsedRealtime() < burstUntil -> BURST_INTERVAL_MS
                else -> intervalMs
            }
            wake.poll(wait, TimeUnit.MILLISECONDS)
            wake.clear()
        }
    }

    // ------------------------------------------------------------------ commands from the app

    private fun readCommands() {
        try {
            val reader = System.`in`.bufferedReader()
            while (true) {
                val line = reader.readLine() ?: break
                handle(line.trim())
            }
        } catch (_: Throwable) {
        }
        synchronized(sockLock) { closeConnectionLocked() }
        exitProcess(0)
    }

    private fun handle(line: String) {
        when {
            line.isEmpty() -> Unit
            line == "W" || line.startsWith("W ") -> {
                LmkdProtocol.parseWanted(line)?.let { wanted = it }
                burstUntil = SystemClock.elapsedRealtime() + BURST_MS
                wake.offer(1)
            }
            line == "N" -> {
                burstUntil = SystemClock.elapsedRealtime() + BURST_MS
                wake.offer(1)
            }
            line.startsWith("T ") -> {
                line.substring(2).trim().toLongOrNull()?.let { intervalMs = it.coerceIn(250L, 10_000L) }
            }
            line.startsWith("P ") -> {
                val on = line.substring(2).trim() == "1"
                if (on != procOnly) {
                    procOnly = on
                    resetState = true
                    wake.offer(1)
                }
            }
            line == "U" -> Thread { reloadProps() }.apply { isDaemon = true; name = "cg-lmkd-reload"; start() }
            line == "Q" -> exitProcess(0)
        }
    }

    // ------------------------------------------------------------------ one pass

    private fun pass(now: Long) {
        if (resetState) {
            resetState = false
            setTo.clear()
            viaLmkd.clear()
        }
        val want = wanted
        if (want.isEmpty()) {
            if (lastBlock.isNotEmpty()) {
                lastBlock = ""
                emit("B")
            }
            return
        }
        val dirs = File("/proc").list() ?: return
        val alive = HashSet<Int>(dirs.size * 2)
        val pidsOf = HashMap<String, MutableList<Int>>()
        for (d in dirs) {
            val pid = d.toIntOrNull() ?: continue
            alive.add(pid)
            var name = nameOfPid[pid]
            if (name == null) {
                name = readCmdline(pid)
                if (!LmkdProtocol.isUnsettledName(name)) nameOfPid[pid] = name
            }
            if (name.isEmpty()) continue
            val pkg = LmkdProtocol.packageOfProcessName(name)
            if (pkg.isNotEmpty() && want.containsKey(pkg)) pidsOf.getOrPut(pkg) { ArrayList() }.add(pid)
        }
        nameOfPid.keys.retainAll(alive)
        setTo.keys.retainAll(alive)

        // 1. Which processes are not at their wanted rank (or were never told to lmkd)?
        val todo = ArrayList<Todo>()
        for ((pkg, adj) in want) {
            for (pid in pidsOf[pkg] ?: continue) {
                val cur = readAdj(pid) ?: continue
                if (cur != adj) {
                    if (setTo[pid] == adj) reverts[pkg] = (reverts[pkg] ?: 0) + 1
                    todo.add(Todo(pid, pkg, adj, cur))
                } else if (setTo[pid] != adj) {
                    todo.add(Todo(pid, pkg, adj, cur))
                }
            }
        }

        // 2. Tell lmkd, give it a moment to write /proc, and force the value only where it did not take.
        if (todo.isNotEmpty()) applyTodo(todo)

        // 3. Report what is really there now.
        val block = StringBuilder()
        for ((pkg, _) in want) {
            var n = 0
            var lo = Int.MAX_VALUE
            var hi = Int.MIN_VALUE
            for (pid in pidsOf[pkg] ?: emptyList<Int>()) {
                val a = readAdj(pid) ?: continue
                n++
                if (a < lo) lo = a
                if (a > hi) hi = a
            }
            if (n == 0) { lo = 0; hi = 0 }
            block.append(
                LmkdProtocol.encodeStat(pkg, LmkdAppStat(n, lo, hi, reverts[pkg] ?: 0, pkg in viaLmkd))
            ).append('\n')
        }
        val text = block.toString()
        if (text != lastBlock || now - lastEmitMs >= HEARTBEAT_MS) {
            lastBlock = text
            lastEmitMs = now
            for (l in text.lineSequence()) if (l.isNotEmpty()) emit(l)
            emit("B")
        }
    }

    private fun applyTodo(todo: List<Todo>) {
        val packets = ArrayList<ByteArray>()
        // v5.2.6: lmkd keeps its own table and kills from it whatever /proc says, so lmkd is always told. In
        // /proc mode the value is then also forced into /proc and reported as "forced through /proc".
        for (t in todo) {
            val uid = uidOf(t.pid)
            if (uid >= 0) packets.add(LmkdProtocol.packProcPrio(t.pid, uid, t.adj))
        }
        val sent = packets.isNotEmpty() && sendPackets(packets)
        if (sent) SystemClock.sleep(LMKD_SETTLE_MS)
        for (t in todo) {
            var after = readAdj(t.pid) ?: continue
            // lmkd writes /proc itself when it accepts a packet, so a changed value proves it listened.
            val provedByLmkd = sent && t.before != t.adj && after == t.adj
            val needsForce = after != t.adj
            if (needsForce) {
                writeAdj(t.pid, t.adj)
                after = readAdj(t.pid) ?: continue
            }
            if (after == t.adj) setTo[t.pid] = t.adj
            if (procOnly) viaLmkd.remove(t.pkg)
            else if (provedByLmkd) viaLmkd.add(t.pkg) else if (needsForce) viaLmkd.remove(t.pkg)
        }
    }

    // ------------------------------------------------------------------ /proc helpers

    private fun readCmdline(pid: Int): String = try {
        FileInputStream("/proc/$pid/cmdline").use { s ->
            val buf = ByteArray(256)
            val n = s.read(buf)
            if (n <= 0) "" else LmkdProtocol.cmdlineName(buf, n)
        }
    } catch (_: Throwable) {
        ""
    }

    private fun readAdj(pid: Int): Int? = try {
        File("/proc/$pid/oom_score_adj").readText().trim().toIntOrNull()
    } catch (_: Throwable) {
        null
    }

    private fun writeAdj(pid: Int, adj: Int) {
        try {
            File("/proc/$pid/oom_score_adj").writeText(adj.toString())
        } catch (_: Throwable) {
        }
    }

    private fun uidOf(pid: Int): Int = try {
        Os.stat("/proc/$pid").st_uid
    } catch (_: Throwable) {
        -1
    }

    // ------------------------------------------------------------------ lmkd socket

    private fun openSocket(): LocalSocket {
        val s = LocalSocket(LocalSocket.SOCKET_SEQPACKET)
        try {
            s.connect(LocalSocketAddress(LmkdProtocol.SOCKET_NAME, LocalSocketAddress.Namespace.RESERVED))
        } catch (t: Throwable) {
            try { s.close() } catch (_: Throwable) { }
            throw t
        }
        return s
    }

    private fun closeConnectionLocked() {
        try { sock?.close() } catch (_: Throwable) { }
        sock = null
    }

    /**
     * The connection stays open for a few seconds after a send: lmkd drops packets that are still unread when
     * the peer closes, so closing right away could lose them. It is closed again when idle so the helper does
     * not hold one of lmkd's few connection slots.
     */
    private fun closeIdleConnection(now: Long) {
        synchronized(sockLock) {
            if (sock != null && now - sockLastUseMs >= CONN_IDLE_MS) closeConnectionLocked()
        }
    }

    private fun setLmkdState(state: String) {
        if (state == lmkdState) return
        lmkdState = state
        emit("L $state")
    }

    private fun sendPackets(packets: List<ByteArray>): Boolean = synchronized(sockLock) {
        var lastErr = ""
        for (attempt in 0..1) {
            try {
                val s = sock ?: openSocket().also { sock = it }
                val out = s.outputStream
                for (p in packets) out.write(p)
                out.flush()
                sockLastUseMs = SystemClock.elapsedRealtime()
                setLmkdState("ok")
                return@synchronized true
            } catch (t: Throwable) {
                lastErr = "${t.javaClass.simpleName}: ${t.message}".replace('\n', ' ')
                closeConnectionLocked()
            }
        }
        setLmkdState("fail $lastErr")
        false
    }

    private fun reloadProps() {
        val result = synchronized(sockLock) {
            try {
                val s = sock ?: openSocket().also { sock = it }
                s.soTimeout = 2000
                val out = s.outputStream
                out.write(LmkdProtocol.packUpdateProps())
                out.flush()
                val buf = ByteArray(64)
                val n = s.inputStream.read(buf)
                sockLastUseMs = SystemClock.elapsedRealtime()
                if (n <= 0) "fail no answer" else LmkdProtocol.parseUpdatePropsReply(buf, n) ?: "fail unexpected answer"
            } catch (t: Throwable) {
                closeConnectionLocked()
                "fail ${t.javaClass.simpleName}"
            }
        }
        emit("U $result")
    }
}
