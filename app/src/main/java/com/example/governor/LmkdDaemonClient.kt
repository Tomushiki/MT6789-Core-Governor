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
 * App-side handle of [LmkdDaemon]: starts it as root, sends it the wanted kill ranks and keeps the latest
 * status it reports. Safe to call from any thread.
 */
class LmkdDaemonClient(private val apkPath: String) {
    @Volatile var started: Boolean = false; private set

    /** "" before the first send, "ok", or "fail <reason>" for the link to lmkd. */
    @Volatile var lmkdState: String = ""; private set

    /** Answer to the last reload request: "", "ok" or "fail ...". */
    @Volatile var reloadResult: String = ""; private set
    @Volatile var lastError: String = ""; private set
    @Volatile private var statMap: Map<String, LmkdAppStat> = emptyMap()

    /** Called (from the reader thread) after every status block. */
    @Volatile var onUpdate: (() -> Unit)? = null

    private val building = HashMap<String, LmkdAppStat>()
    private val writeLock = Any()
    private var proc: Process? = null
    private var lastWanted: Map<String, Int> = emptyMap()
    private var lastIntervalMs: Long = 1000L
    private var lastProcOnly: Boolean = false

    val isAlive: Boolean get() = proc?.isAlive == true
    val stats: Map<String, LmkdAppStat> get() = statMap

    fun start(): Boolean {
        if (isAlive) return true
        return try {
            started = false
            lmkdState = ""
            reloadResult = ""
            statMap = emptyMap()
            building.clear()
            val q = "'" + apkPath.replace("'", "'\"'\"'") + "'"
            val cmd = "CLASSPATH=$q exec /system/bin/app_process /system/bin " +
                "--nice-name=cg_lmkd ${LmkdProtocol.DAEMON_CLASS}"
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            proc = p
            Thread {
                try {
                    p.inputStream.bufferedReader().forEachLine { line -> onLine(line) }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; name = "cg-lmkd-reader"; start() }
            synchronized(writeLock) {
                send("T $lastIntervalMs")
                send("P ${if (lastProcOnly) 1 else 0}")
                if (lastWanted.isNotEmpty()) send(LmkdProtocol.encodeWanted(lastWanted))
            }
            true
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            false
        }
    }

    private fun onLine(line: String) {
        when {
            line == "OK" -> started = true
            line == "B" -> {
                statMap = HashMap(building)
                building.clear()
                onUpdate?.invoke()
            }
            line.startsWith("S ") -> LmkdProtocol.parseStat(line)?.let { building[it.first] = it.second }
            line.startsWith("L ") -> {
                lmkdState = line.substring(2).trim()
                onUpdate?.invoke()
            }
            line.startsWith("U ") -> {
                reloadResult = line.substring(2).trim()
                onUpdate?.invoke()
            }
            line.startsWith("E ") -> lastError = line.substring(2)
        }
    }

    /** The full set of packages and kill ranks to hold. Empty clears it. */
    fun setWanted(wanted: Map<String, Int>) {
        synchronized(writeLock) {
            if (wanted == lastWanted && isAlive) return
            lastWanted = HashMap(wanted)
            send(LmkdProtocol.encodeWanted(wanted))
        }
    }

    /** true = the helper writes ranks straight into /proc and never sends lmkd a packet. */
    fun setProcOnly(on: Boolean) {
        synchronized(writeLock) {
            if (on == lastProcOnly) return
            lastProcOnly = on
            send("P ${if (on) 1 else 0}")
        }
    }

    /** Normal check interval; the helper checks faster for a few seconds after [nudge]. */
    fun setInterval(ms: Long) {
        synchronized(writeLock) {
            if (ms == lastIntervalMs) return
            lastIntervalMs = ms
            send("T $ms")
        }
    }

    /** An app switch happened: the system is about to re-rank processes, so look again soon and often. */
    fun nudge() {
        synchronized(writeLock) { send("N") }
    }

    /** Ask lmkd to re-read its properties. The answer arrives in [reloadResult]. */
    fun requestReload() {
        synchronized(writeLock) {
            reloadResult = ""
            send("U")
        }
    }

    private fun send(line: String) {
        val p = proc ?: return
        try {
            val out = p.outputStream
            out.write((line + "\n").toByteArray())
            out.flush()
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
        }
    }

    fun stop() {
        val p = proc ?: return
        proc = null
        try { p.outputStream.close() } catch (_: Throwable) { }   // the helper exits on stdin EOF
        try { p.destroy() } catch (_: Throwable) { }
        started = false
        lmkdState = ""
        statMap = emptyMap()
        building.clear()
    }
}
