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

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What the root helper saw for one priority app on its last pass. */
data class LmkdAppStat(
    /** Processes of the app that were found. 0 = not running. */
    val pids: Int = 0,
    /** Lowest and highest kill rank (oom_score_adj) read back from /proc after the pass. */
    val minAdj: Int = 0,
    val maxAdj: Int = 0,
    /** How many times the system pushed a process of this app back to a higher (more killable) rank. */
    val reverts: Int = 0,
    /** True when the rank was accepted from lmkd itself (the packet worked), not forced through /proc. */
    val viaLmkd: Boolean = false
)

/**
 * Pure helpers for the lmkd root helper: the packets the Android low-memory killer understands, and the
 * one-line text protocol between the app and the helper. No Android classes, so unit tests can cover it.
 *
 * lmkd control packets are arrays of big-endian 32-bit ints on the `lmkd` seqpacket socket:
 *  - LMK_PROCPRIO (1): pid, uid, oomadj   (an optional 4th argument, the process type, is not sent)
 *  - LMK_UPDATE_PROPS (7): no arguments; lmkd re-reads its properties and answers with [7, status]
 */
object LmkdProtocol {
    const val CMD_PROCPRIO = 1
    const val CMD_UPDATE_PROPS = 7
    const val SOCKET_NAME = "lmkd"

    /** Daemon class started by `app_process` (see [LmkdDaemonClient]). */
    const val DAEMON_CLASS = "com.example.governor.LmkdDaemon"

    private val BE = ByteOrder.BIG_ENDIAN

    fun packProcPrio(pid: Int, uid: Int, adj: Int): ByteArray =
        ByteBuffer.allocate(16).order(BE).putInt(CMD_PROCPRIO).putInt(pid).putInt(uid).putInt(adj).array()

    fun packUpdateProps(): ByteArray =
        ByteBuffer.allocate(4).order(BE).putInt(CMD_UPDATE_PROPS).array()

    /** Result of a props reload reply: "ok", or "fail ..." text. Null when [bytes] is not an update-props reply. */
    fun parseUpdatePropsReply(bytes: ByteArray, len: Int): String? {
        if (len < 4) return null
        val b = ByteBuffer.wrap(bytes, 0, len).order(BE)
        if (b.getInt() != CMD_UPDATE_PROPS) return null
        if (len < 8) return "ok"
        val status = b.getInt()
        return if (status == 0) "ok" else "fail status=$status"
    }

    // ------------------------------------------------------------------ process names

    /** First NUL-terminated string of a /proc/<pid>/cmdline read. */
    fun cmdlineName(raw: ByteArray, len: Int): String {
        var end = 0
        while (end < len && raw[end].toInt() != 0) end++
        return String(raw, 0, end, Charsets.UTF_8)
    }

    /** Package an app process belongs to ("com.x:service" -> "com.x"), or "" when it is not an app process name. */
    fun packageOfProcessName(name: String): String {
        val base = name.substringBefore(':')
        return if (ProcessMonitor.PACKAGE_RE.matches(base)) base else ""
    }

    /** Zygote children are renamed a moment after the fork, so their first name must not be remembered. */
    fun isUnsettledName(name: String): Boolean =
        name.startsWith("zygote") || name.startsWith("<pre-initialized>") || name.startsWith("main")

    // ------------------------------------------------------------------ text protocol

    /** App -> helper: the full wanted set. "W" alone clears it. */
    fun encodeWanted(wanted: Map<String, Int>): String {
        if (wanted.isEmpty()) return "W"
        return "W " + wanted.entries
            .filter { ProcessMonitor.PACKAGE_RE.matches(it.key) }
            .joinToString(",") { "${it.key}=${it.value}" }
    }

    /** Null when [line] is not a W line. Invalid entries are skipped. */
    fun parseWanted(line: String): Map<String, Int>? {
        val t = line.trim()
        if (t != "W" && !t.startsWith("W ")) return null
        val out = LinkedHashMap<String, Int>()
        for (part in t.removePrefix("W").trim().split(',')) {
            val i = part.indexOf('=')
            if (i <= 0) continue
            val pkg = part.substring(0, i).trim()
            val adj = part.substring(i + 1).trim().toIntOrNull() ?: continue
            if (!ProcessMonitor.PACKAGE_RE.matches(pkg)) continue
            if (adj !in -1000..1000) continue
            out[pkg] = adj
        }
        return out
    }

    /** Helper -> app: `S <pkg> <pids> <minAdj> <maxAdj> <reverts> <viaLmkd 0|1>`. */
    fun encodeStat(pkg: String, s: LmkdAppStat): String =
        "S $pkg ${s.pids} ${s.minAdj} ${s.maxAdj} ${s.reverts} ${if (s.viaLmkd) 1 else 0}"

    fun parseStat(line: String): Pair<String, LmkdAppStat>? {
        val p = line.trim().split(' ')
        if (p.size != 7 || p[0] != "S") return null
        val pids = p[2].toIntOrNull() ?: return null
        val min = p[3].toIntOrNull() ?: return null
        val max = p[4].toIntOrNull() ?: return null
        val rev = p[5].toIntOrNull() ?: return null
        return p[1] to LmkdAppStat(pids, min, max, rev, p[6] == "1")
    }
}
