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

/**
 * v5.2.0 keep-alive hook (LSPosed/Xposed module, see com.example.xposed.KeepAliveHook).
 *
 * Pure logic shared by the app (writes the list) and the hook (reads it, runs inside system_server), so it has no
 * Android or Xposed classes and unit tests can cover it.
 *
 * The app (root) writes [CONF_PATH]: one line per app, "package adj", for example "com.netease.newspike -800".
 * The hook then
 *  1. clamps the rank the system sends to lmkd for that app (ProcessList.setOomAdj) so it can never be higher than
 *     the wanted one. lmkd never kills a rank below 0, so there is no gap for the system to take the rank back, and
 *  2. refuses the system's own "too many cached/empty processes" kills of that app (ProcessRecord.killLocked).
 * Force stop, crash, ANR, uninstall and the user swiping the app away still work.
 */
object KeepAliveLogic {
    const val CONF_PATH = "/data/system/coregovernor_keep.conf"
    const val STATUS_PATH = "/data/system/coregovernor_keep.status"

    /** Create this file to switch the hook off without touching LSPosed (rm it to switch on again). */
    const val OFF_PATH = "/data/system/coregovernor_keep.off"

    const val MIN_ADJ = -1000
    const val MAX_ADJ = 900

    /** "package adj" lines. Packages that are not valid names are skipped. */
    fun format(wanted: Map<String, Int>): String =
        wanted.entries
            .filter { AppControlLogic.isValidPackage(it.key) && it.value < 0 }
            .sortedBy { it.key }
            .joinToString("\n") { "${it.key} ${it.value.coerceIn(MIN_ADJ, MAX_ADJ)}" }

    fun parse(text: String): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(' ', '\t').filter { it.isNotEmpty() }
            if (parts.size != 2) continue
            val adj = parts[1].toIntOrNull() ?: continue
            if (!AppControlLogic.isValidPackage(parts[0])) continue
            out[parts[0]] = adj.coerceIn(MIN_ADJ, MAX_ADJ)
        }
        return out
    }

    /** Rank to send to lmkd: never higher (more killable) than [wantedAdj]. */
    fun clampAdj(requested: Int, wantedAdj: Int): Int = if (requested > wantedAdj) wantedAdj else requested

    const val LMK_PROCPRIO = 1
    /** Android 14+: several processes in one packet (ProcessList.batchSetOomAdj). */
    const val LMK_PROCS_PRIO = 11
    private const val ENTRY_BYTES = 16

    /**
     * Rewrites a packet the system is about to send to lmkd, in place, so no app in the list is more killable than
     * wanted. Handles LMK_PROCPRIO (cmd,pid,uid,adj) and LMK_PROCS_PRIO (cmd + repeated pid,uid,adj,type), which
     * together cover Android 10-16 (one chokepoint, ProcessList.writeLmkd, instead of every caller).
     * Returns how many ranks were changed. Absolute reads/writes: position and limit are not touched.
     */
    fun clampPacket(buf: ByteBuffer, wantedForUid: (Int) -> Int?): Int {
        val end = if (buf.position() >= 4) buf.position() else buf.limit()
        if (end < 4 + ENTRY_BYTES - 4) return 0
        return when (buf.getInt(0)) {
            LMK_PROCPRIO -> if (end >= 16) clampEntry(buf, 4, wantedForUid) else 0
            LMK_PROCS_PRIO -> {
                var off = 4
                var n = 0
                while (off + ENTRY_BYTES <= end) {
                    n += clampEntry(buf, off, wantedForUid)
                    off += ENTRY_BYTES
                }
                n
            }
            else -> 0
        }
    }

    private fun clampEntry(buf: ByteBuffer, off: Int, wantedForUid: (Int) -> Int?): Int {
        val uid = buf.getInt(off + 4)
        val amt = buf.getInt(off + 8)
        val want = wantedForUid(uid) ?: return 0
        val next = clampAdj(amt, want)
        if (next == amt) return 0
        buf.putInt(off + 8, next)
        return 1
    }

    /** ApplicationExitInfo sub-reasons for the system's own cached/empty housekeeping (too many cached, too many empty, trim empty, large cached). */
    fun isBlockedSubReason(sub: Int): Boolean = sub in 2..5

    /** The system's own housekeeping kills the hook blocks. Everything else (force stop, crash, ANR...) goes through. */
    fun isBlockedKillReason(reason: String?): Boolean {
        if (reason == null) return false
        return reason.startsWith("empty #") || reason.startsWith("cached #")
    }

    /** Shell command (root) that writes the list for the hook. An empty map writes an empty file (hook idle). */
    fun buildWriteScript(wanted: Map<String, Int>): String {
        val body = format(wanted)
        val quoted = if (body.isEmpty()) "" else "'" + body.replace("'", "") + "'"
        return "printf '%s\\n' $quoted > $CONF_PATH && chmod 644 $CONF_PATH && " +
            "(restorecon $CONF_PATH 2>/dev/null; true)"
    }
}
