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

package com.example

import com.example.governor.CulpritTracker
import com.example.governor.ProcRow
import com.example.governor.ProcessMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessMonitorTest {
    private val out = """
PID UID RSS ARGS
1 0 3000 /system/bin/init
812 1000 90000 system_server
4001 u0_a123 150000 com.example.game
4002 u0_a123 20000 com.example.game:remote
5000 u0_a77 60000 com.heavy.app
===STAT===
1 (init) S 0 1 1 0 -1 4194560 100 0 0 0 5 5 0 0 20 0 1 0 1 1 1 1 1 1 1 1 1 1 1
812 (system_server) S 1 1 1 0 -1 4194560 100 0 0 0 100 50 0 0 20 0 1 0 1 1 1 1 1 1 1 1 1 1 1
4001 (m.example.game) S 1 1 1 0 -1 4194560 100 0 0 0 200 100 0 0 20 0 1 0 1 1 1 1 1 1 1 1 1 1 1
4002 (xample.game:rem) S 1 1 1 0 -1 4194560 100 0 0 0 10 10 0 0 20 0 1 0 1 1 1 1 1 1 1 1 1 1 1
5000 (com.heavy.app) S 1 1 1 0 -1 4194560 100 0 0 0 40 10 0 0 20 0 1 0 1 1 1 1 1 1 1 1 1 1 1
"""

    @Test
    fun parsesPsAndStat() {
        val p = ProcessMonitor.parse(out)
        assertEquals(5, p.size)
        val game = p.first { it.pid == 4001 }
        assertEquals(10123, game.uid)
        assertEquals(300L, game.ticks)
        assertEquals("com.example.game", game.name)
    }

    @Test
    fun groupsSubprocessesAndComputesCpu() {
        val first = ProcessMonitor.parse(out)
        val prev = first.associate { it.pid to it.ticks }
        val later = first.map { if (it.pid == 5000) it.copy(ticks = it.ticks + 500) else it }
        val rows = ProcessMonitor.group(later, prev, 5_000L, "com.example.game", setOf("com.launcher"))
        val heavy = rows.first { it.key == "com.heavy.app" }
        assertEquals(100f, heavy.cpuPct, 0.01f)
        val game = rows.first { it.key == "com.example.game" }
        assertEquals(2, game.procCount)
        assertTrue(game.foreground)
        assertFalse(game.killable)
        assertTrue(heavy.killable)
        assertEquals("com.heavy.app", rows.first().key)
    }

    @Test
    fun protectionRules() {
        assertNotNull(ProcessMonitor.protectedReason("init", 0, emptySet()))
        assertNotNull(ProcessMonitor.protectedReason("system_server", 1000, emptySet()))
        assertNotNull(ProcessMonitor.protectedReason("com.android.systemui", 10050, emptySet()))
        assertNotNull(ProcessMonitor.protectedReason("com.my.launcher", 10060, setOf("com.my.launcher")))
        assertNull(ProcessMonitor.protectedReason("com.some.app", 10070, emptySet()))
    }

    @Test
    fun culpritNeedsSustainedBackgroundUse() {
        val t = CulpritTracker(window = 3)
        fun row(cpu: Float, fg: Boolean = false) = ProcRow("com.heavy.app", true, 1, cpu, 50f, fg, null)
        assertFalse(t.update(listOf(row(30f)), 15f)[0].culprit)
        assertFalse(t.update(listOf(row(30f)), 15f)[0].culprit)
        assertTrue(t.update(listOf(row(30f)), 15f)[0].culprit)
        assertFalse(t.update(listOf(row(30f, fg = true)), 15f)[0].culprit)
    }

    @Test
    fun defaultCulpritWindowCoversAboutThirtySeconds() {
        // v12.25: process samples are 2 s apart, so 15 samples cover the same ~30 s window the
        // old 4-sample / 8 s cadence used to. (The stale "4" assertion was fixed with the cadence.)
        assertEquals(15, CulpritTracker.DEFAULT_WINDOW)
        val t = CulpritTracker()
        fun row(cpu: Float) = ProcRow("com.heavy.app", true, 1, cpu, 50f, false, null)
        repeat(CulpritTracker.DEFAULT_WINDOW - 1) {
            assertFalse(t.update(listOf(row(30f)), 15f)[0].culprit)
        }
        // The window only fills on the DEFAULT_WINDOW-th sustained sample.
        assertTrue(t.update(listOf(row(30f)), 15f)[0].culprit)
    }

    @Test
    fun culpritWindowForgetsOldSamples() {
        // Explicit 4-sample window so eviction is actually exercised (the default is 15).
        val t = CulpritTracker(window = 4)
        fun row(cpu: Float) = ProcRow("com.heavy.app", true, 1, cpu, 50f, false, null)
        repeat(4) { t.update(listOf(row(30f)), 15f) }
        // Four quiet samples push the busy ones out of the window, so the flag clears.
        var last = t.update(listOf(row(0f)), 15f)[0]
        repeat(3) { last = t.update(listOf(row(0f)), 15f)[0] }
        assertFalse(last.culprit)
    }

    @Test
    fun badNamesAreNotKillable() {
        val r = ProcRow("com.x; reboot", true, 1, 50f, 1f, false, null)
        assertFalse(r.killable)
    }

    private fun ioNetDump(ioRead: Long, netRx: Long): String = """
PID UID RSS ARGS
4001 u0_a123 150000 com.example.game
812 1000 90000 system_server
===STAT===
4001 (com.example.game) S 1 1 1 0 -1 4194560 100 0 0 0 200 100 0 0 20 0 1 0 1 1 1 1 1 1 1 1 1 1 1
812 (system_server) S 1 1 1 0 -1 4194560 100 0 0 0 100 50 0 0 20 0 1 0 1 1 1 1 1 1 1 1 1 1 1
===MEM===
MemTotal: 8000000 kB
MemAvailable: 3000000 kB
===IO===
/proc/4001/io:read_bytes: $ioRead
/proc/4001/io:write_bytes: 0
/proc/812/io:read_bytes: 999
/proc/812/io:write_bytes: 888
===NET===
idx iface acct_tag_hex uid_tag_int cnt_set rx_bytes rx_packets tx_bytes tx_packets
2 wlan0 0x0 10123 0 $netRx 10 600 5
3 wlan0 0x0 10123 1 200 2 100 1
4 wlan0 0x0 1000 0 5000 50 2000 20
===UIDNET===
""".trimIndent()

    @Test
    fun parsesIoAndUidNetworkCounters() {
        val d = ioNetDump(4096, 1000)
        val io = ProcessMonitor.parseIo(d)
        assertEquals(4096L, io[4001]?.readBytes)
        assertEquals(0L, io[4001]?.writeBytes)
        val net = ProcessMonitor.parseUidNet(d)
        // Both qtaguid accounting sets for uid 10123 are summed.
        assertEquals(1200L, net[10123]?.rxBytes)
        assertEquals(700L, net[10123]?.txBytes)
    }

    @Test
    fun groupsDiskAndNetworkRates() {
        val d1 = ioNetDump(4096, 1000)
        val d2 = ioNetDump(4096 + 1_048_576, 1000 + 2048)
        val p1 = ProcessMonitor.parse(d1)
        val p2 = ProcessMonitor.parse(d2)
        val prevTicks = p1.associate { it.pid to it.ticks }
        val rows = ProcessMonitor.group(
            procs = p2,
            prevTicks = prevTicks,
            dtMs = 2000L,
            foreground = "com.example.game",
            extraProtected = emptySet(),
            prevIo = ProcessMonitor.parseIo(d1),
            currIo = ProcessMonitor.parseIo(d2),
            prevUidNet = ProcessMonitor.parseUidNet(d1),
            currUidNet = ProcessMonitor.parseUidNet(d2)
        )
        val game = rows.first { it.key == "com.example.game" }
        assertEquals(10123, game.uid)
        // 1 MiB over 2 s -> 524288 B/s.
        assertEquals(524288f, game.diskReadBps, 1f)
        assertEquals(524288f, game.diskBps, 1f)
        // 2048 B over 2 s -> 1024 B/s; tx unchanged -> 0.
        assertEquals(1024f, game.netRxBps, 1f)
        assertEquals(0f, game.netTxBps, 1f)
        assertEquals(1024f, game.netBps, 1f)
    }

    @Test
    fun uidStatFallbackWhenQtaguidMissing() {
        val d = "===NET===\n===UIDNET===\n/proc/uid_stat/10123/tcp_rcv: 4096\n/proc/uid_stat/10123/tcp_snd: 2048\n"
        val net = ProcessMonitor.parseUidNet(d)
        assertEquals(4096L, net[10123]?.rxBytes)
        assertEquals(2048L, net[10123]?.txBytes)
    }
}
