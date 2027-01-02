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

/** One process read from the phone. */
data class ProcSnap(
    val pid: Int,
    val uid: Int,
    val name: String,
    val rssKb: Long,
    val ticks: Long,
    val readBytes: Long = 0L,
    val writeBytes: Long = 0L
)

/** Per-process block I/O counters from /proc/<pid>/io (read_bytes / write_bytes). */
data class IoCounters(val readBytes: Long, val writeBytes: Long)

/** Per-UID network byte counters from xt_qtaguid or /proc/uid_stat. */
data class UidNetCounters(val rxBytes: Long, val txBytes: Long)

/** One row in the System tab: an app package (all its processes together) or a system process. */
data class ProcRow(
    val key: String,
    val isApp: Boolean,
    val procCount: Int,
    val cpuPct: Float,
    val ramMb: Float,
    val foreground: Boolean,
    val protectedReason: String?,
    val culprit: Boolean = false,
    val uid: Int = -1,
    val diskReadBps: Float = 0f,
    val diskWriteBps: Float = 0f,
    val netRxBps: Float = 0f,
    val netTxBps: Float = 0f
) {
    /** Combined disk throughput (read + write) for the Processes column. */
    val diskBps: Float get() = diskReadBps + diskWriteBps

    /** Combined network throughput (download + upload) for the Processes column. */
    val netBps: Float get() = netRxBps + netTxBps

    /** Only real package names can be stopped, and never protected or foreground ones. */
    val killable: Boolean
        get() = protectedReason == null && !foreground && ProcessMonitor.PACKAGE_RE.matches(key)
}

/** Parsing, grouping and protection rules for the System tab. Pure. */
object ProcessMonitor {
    const val STAT_MARK = "===STAT==="
    const val MEM_MARK = "===MEM==="
    const val IO_MARK = "===IO==="
    const val NET_MARK = "===NET==="
    const val UID_NET_MARK = "===UIDNET==="
    // v12.25: per-process block I/O (/proc/<pid>/io) and per-UID network (xt_qtaguid, uid_stat fallback).
    const val COMMAND = "ps -A -o PID,UID,RSS,ARGS 2>/dev/null; echo ===STAT===; cat /proc/[0-9]*/stat 2>/dev/null; " +
        "echo ===MEM===; head -n 3 /proc/meminfo 2>/dev/null; cat /proc/pressure/memory 2>/dev/null; " +
        "echo ===IO===; grep -H -E '^(read_bytes|write_bytes):' /proc/[0-9]*/io 2>/dev/null; " +
        "echo ===NET===; cat /proc/net/xt_qtaguid/stats 2>/dev/null; " +
        "echo ===UIDNET===; grep -H . /proc/uid_stat/[0-9]*/tcp_rcv /proc/uid_stat/[0-9]*/tcp_snd 2>/dev/null"

    val PACKAGE_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val PS_LINE = Regex("^\\s*(\\d+)\\s+(\\S+)\\s+(\\d+)\\s+(.+)$")
    private val WS_RE = Regex("\\s+")
    private val AVG10_RE = Regex("avg10=([0-9.]+)")
    private val USER_NAME = Regex("^u(\\d+)_a(\\d+)$")
    private val IGNORED = setOf("ps", "cat", "sh", "su", "toybox", "toolbox")

    private val PROTECTED_PREFIXES = listOf(
        "com.android.systemui", "com.android.phone", "com.android.server", "com.android.providers.",
        "com.android.networkstack", "com.android.bluetooth", "com.android.nfc", "com.android.se",
        "com.android.inputmethod.", "com.google.android.inputmethod", "com.android.cellbroadcast",
        "com.android.emergency", "com.android.shell", "com.mediatek.ims", "com.mediatek.telephony"
    )

    fun isAppUid(uid: Int): Boolean = uid % 100000 >= 10000

    fun parseUid(tok: String): Int {
        tok.toIntOrNull()?.let { return it }
        USER_NAME.matchEntire(tok)?.let {
            return it.groupValues[1].toInt() * 100000 + 10000 + it.groupValues[2].toInt()
        }
        return when (tok) {
            "root" -> 0
            "system" -> 1000
            "radio" -> 1001
            "shell" -> 2000
            else -> 1000
        }
    }

    /** Ticks (utime + stime) per pid from /proc/<pid>/stat lines. */
    fun parseStat(text: String): Map<Int, Long> {
        val out = HashMap<Int, Long>()
        for (line in text.lineSequence()) {
            val sp = line.indexOf(' ')
            val rp = line.lastIndexOf(')')
            if (sp <= 0 || rp < 0 || rp + 2 > line.length) continue
            val pid = line.substring(0, sp).toIntOrNull() ?: continue
            val f = line.substring(rp + 2).split(' ')
            if (f.size < 13) continue
            val ut = f[11].toLongOrNull() ?: continue
            val st = f[12].toLongOrNull() ?: continue
            out[pid] = ut + st
        }
        return out
    }

    /** Total/available RAM and the kernel's memory-stall figure, from the tail of [COMMAND]'s output. */
    fun parseMem(output: String): StutterLogic.MemInfo? {
        val i = output.indexOf(MEM_MARK)
        if (i < 0) return null
        var total = 0f
        var avail = 0f
        var psi = -1f
        for (line in output.substring(i + MEM_MARK.length).lineSequence()) {
            val l = line.trim()
            when {
                l.startsWith("MemTotal:") -> total = (l.split(WS_RE).getOrNull(1)?.toFloatOrNull() ?: 0f) / 1024f
                l.startsWith("MemAvailable:") -> avail = (l.split(WS_RE).getOrNull(1)?.toFloatOrNull() ?: 0f) / 1024f
                l.startsWith("some ") -> psi = AVG10_RE.find(l)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
            }
        }
        return if (total > 0f && avail > 0f) StutterLogic.MemInfo(total, avail, psi) else null
    }

    private val IO_LINE = Regex("^/proc/(\\d+)/io:(read_bytes|write_bytes):\\s*(\\d+)\\s*$")
    private val UID_STAT_LINE = Regex("^/proc/uid_stat/(\\d+)/(tcp_rcv|tcp_snd):\\s*(\\d+)\\s*$")

    /**
     * Per-pid block I/O counters from the ===IO=== grep dump:
     * `/proc/4001/io:read_bytes: 12345`. Pure; unknown lines are ignored.
     *
     * The regex only runs over the bounded ===IO=== section of the full command output (the stat
     * and ps sections are much larger); raw grep output without the marker is still scanned whole.
     */
    fun parseIo(output: String): Map<Int, IoCounters> {
        val body = section(output, IO_MARK, NET_MARK).ifBlank { output }
        val read = HashMap<Int, Long>()
        val write = HashMap<Int, Long>()
        for (line in body.lineSequence()) {
            val m = IO_LINE.matchEntire(line.trim()) ?: continue
            val pid = m.groupValues[1].toIntOrNull() ?: continue
            val bytes = m.groupValues[3].toLongOrNull() ?: 0L
            if (m.groupValues[2] == "read_bytes") read[pid] = bytes else write[pid] = bytes
        }
        val ids = (read.keys + write.keys)
        return ids.associateWith { IoCounters(read[it] ?: 0L, write[it] ?: 0L) }
    }

    /**
     * Per-UID network counters. Prefers xt_qtaguid (all interfaces, both accounting sets summed);
     * falls back to /proc/uid_stat tcp_rcv/tcp_snd when qtaguid is absent (newer eBPF kernels).
     * Pure.
     */
    fun parseUidNet(output: String): Map<Int, UidNetCounters> {
        val qtag = parseQtaguid(output)
        if (qtag.isNotEmpty()) return qtag
        return parseUidStat(output)
    }

    private fun section(output: String, startMark: String, endMark: String?): String {
        val s = output.indexOf(startMark)
        if (s < 0) return ""
        val from = s + startMark.length
        val e = endMark?.let { output.indexOf(it, from) } ?: -1
        return if (e >= 0) output.substring(from, e) else output.substring(from)
    }

    private fun parseQtaguid(output: String): Map<Int, UidNetCounters> {
        val sec = section(output, NET_MARK, UID_NET_MARK)
        if (sec.isBlank()) return emptyMap()
        val rx = HashMap<Int, Long>()
        val tx = HashMap<Int, Long>()
        for (line in sec.lineSequence()) {
            val f = line.trim().split(WS_RE)
            // idx iface tag uid cnt_set rx_bytes rx_packets tx_bytes ...
            if (f.size < 8) continue
            if (f[0] == "idx" || f[3] == "uid_tag_int") continue
            val uid = f[3].toIntOrNull() ?: continue
            val r = f[5].toLongOrNull() ?: continue
            val t = f[7].toLongOrNull() ?: continue
            rx[uid] = (rx[uid] ?: 0L) + r
            tx[uid] = (tx[uid] ?: 0L) + t
        }
        return (rx.keys + tx.keys).associateWith { UidNetCounters(rx[it] ?: 0L, tx[it] ?: 0L) }
    }

    private fun parseUidStat(output: String): Map<Int, UidNetCounters> {
        val sec = section(output, UID_NET_MARK, null)
        if (sec.isBlank()) return emptyMap()
        val rx = HashMap<Int, Long>()
        val tx = HashMap<Int, Long>()
        for (line in sec.lineSequence()) {
            val m = UID_STAT_LINE.matchEntire(line.trim()) ?: continue
            val uid = m.groupValues[1].toIntOrNull() ?: continue
            val bytes = m.groupValues[3].toLongOrNull() ?: 0L
            if (m.groupValues[2] == "tcp_rcv") rx[uid] = bytes else tx[uid] = bytes
        }
        return (rx.keys + tx.keys).associateWith { UidNetCounters(rx[it] ?: 0L, tx[it] ?: 0L) }
    }

    fun parse(output: String): List<ProcSnap> {
        val idx = output.indexOf(STAT_MARK)
        val psPart = if (idx >= 0) output.substring(0, idx) else output
        val memIdx = output.indexOf(MEM_MARK)
        val statEnd = if (memIdx >= 0 && memIdx > idx) memIdx else output.length
        val statPart = if (idx >= 0) output.substring(idx + STAT_MARK.length, statEnd) else ""
        val ticks = parseStat(statPart)
        val res = ArrayList<ProcSnap>()
        for (line in psPart.lineSequence()) {
            val m = PS_LINE.matchEntire(line) ?: continue
            val pid = m.groupValues[1].toInt()
            val name = m.groupValues[4].trim().substringBefore(' ')
            if (name.isEmpty() || name.startsWith("[") || name in IGNORED) continue
            val t = ticks[pid] ?: continue
            res += ProcSnap(pid, parseUid(m.groupValues[2]), name, m.groupValues[3].toLongOrNull() ?: 0L, t)
        }
        return res
    }

    fun keyOf(name: String, uid: Int): String {
        val base = name.substringBefore(':')
        return if (isAppUid(uid)) base else base.substringAfterLast('/')
    }

    /** Why a process may not be stopped, or null when it may. [extra] = launcher, keyboard, dialer, this app. */
    fun protectedReason(key: String, uid: Int, extra: Set<String>): String? {
        if (key in extra) return "In use by the system"
        for (p in PROTECTED_PREFIXES) if (key == p || key.startsWith(p)) return "Core system"
        if (isAppUid(uid)) return null
        if (uid == 0) return "Root process"
        if (!PACKAGE_RE.matches(key)) return "System daemon"
        if (key == "android") return "Core system"
        if (key.startsWith("android.hardware.") || key.startsWith("android.system.") || key.startsWith("vendor.")) {
            return "Hardware service"
        }
        return null
    }

    /** CPU is a percent of one core, from the tick change since the last sample. */
    fun group(
        procs: List<ProcSnap>,
        prevTicks: Map<Int, Long>?,
        dtMs: Long,
        foreground: String,
        extraProtected: Set<String>,
        prevIo: Map<Int, IoCounters>? = null,
        currIo: Map<Int, IoCounters>? = null,
        prevUidNet: Map<Int, UidNetCounters>? = null,
        currUidNet: Map<Int, UidNetCounters>? = null
    ): List<ProcRow> {
        class Acc(val uid: Int) {
            var cpu = 0f
            var rss = 0L
            var n = 0
            var diskRead = 0f
            var diskWrite = 0f
        }
        val map = LinkedHashMap<String, Acc>()
        for (p in procs) {
            val key = keyOf(p.name, p.uid)
            if (key.isEmpty()) continue
            val a = map.getOrPut(key) { Acc(p.uid) }
            a.n++
            a.rss += p.rssKb
            if (prevTicks != null && dtMs > 0L) {
                val prev = prevTicks[p.pid]
                if (prev != null && p.ticks >= prev) a.cpu += (p.ticks - prev) * 1000f / dtMs
            }
            // v12.25: per-process block I/O rate, summed across an app's processes.
            if (prevIo != null && currIo != null && dtMs > 0L) {
                val old = prevIo[p.pid]
                val now = currIo[p.pid]
                if (old != null && now != null &&
                    now.readBytes >= old.readBytes && now.writeBytes >= old.writeBytes
                ) {
                    a.diskRead += (now.readBytes - old.readBytes) * 1000f / dtMs
                    a.diskWrite += (now.writeBytes - old.writeBytes) * 1000f / dtMs
                }
            }
        }
        // Network is accounted per UID (not per pid); attribute the UID's rate to each grouped key once.
        val netRates: Map<Int, Pair<Float, Float>> =
            if (prevUidNet != null && currUidNet != null && dtMs > 0L) {
                currUidNet.mapNotNull { (uid, cur) ->
                    val old = prevUidNet[uid] ?: return@mapNotNull null
                    if (cur.rxBytes < old.rxBytes || cur.txBytes < old.txBytes) return@mapNotNull null
                    uid to Pair(
                        (cur.rxBytes - old.rxBytes) * 1000f / dtMs,
                        (cur.txBytes - old.txBytes) * 1000f / dtMs
                    )
                }.toMap()
            } else emptyMap()
        return map.map { (key, a) ->
            val net = netRates[a.uid]
            ProcRow(
                key = key,
                isApp = isAppUid(a.uid),
                procCount = a.n,
                cpuPct = a.cpu,
                ramMb = a.rss / 1024f,
                foreground = key == foreground,
                protectedReason = protectedReason(key, a.uid, extraProtected),
                uid = a.uid,
                diskReadBps = a.diskRead,
                diskWriteBps = a.diskWrite,
                netRxBps = net?.first ?: 0f,
                netTxBps = net?.second ?: 0f
            )
        }.sortedWith(compareByDescending<ProcRow> { it.cpuPct }.thenByDescending { it.ramMb })
    }
}

/**
 * Flags an app as a culprit when its average CPU over the last [window] samples stays above a limit.
 * v2.7.4: samples come every 8 s, so 4 samples keep the same window of about 30 s (was 6 samples at 4 s).
 */
class CulpritTracker(private val window: Int = DEFAULT_WINDOW) {
    companion object {
        const val DEFAULT_WINDOW = 15
    }

    private val hist = HashMap<String, ArrayDeque<Float>>()

    fun update(rows: List<ProcRow>, thresholdPct: Float): List<ProcRow> {
        val seen = HashSet<String>()
        val out = rows.map { r ->
            seen.add(r.key)
            val d = hist.getOrPut(r.key) { ArrayDeque() }
            d.addLast(r.cpuPct)
            while (d.size > window) d.removeFirst()
            val avg = d.sum() / d.size
            val culprit = d.size >= window && avg >= thresholdPct && r.protectedReason == null && !r.foreground
            r.copy(culprit = culprit)
        }
        hist.keys.retainAll(seen)
        return out
    }

    fun clear() = hist.clear()
}
