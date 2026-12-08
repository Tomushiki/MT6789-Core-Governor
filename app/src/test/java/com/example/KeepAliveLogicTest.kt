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

import com.example.governor.KeepAliveLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAliveLogicTest {
    @Test
    fun formatAndParse_roundTrip_skipsBadAndUnprotectedEntries() {
        val text = KeepAliveLogic.format(
            mapOf("com.netease.newspike" to -800, "com.a.b" to -400, "bad pkg!" to -800, "com.x.y" to 0)
        )
        assertEquals("com.a.b -400\ncom.netease.newspike -800", text)
        assertEquals(mapOf("com.a.b" to -400, "com.netease.newspike" to -800), KeepAliveLogic.parse(text))
        assertEquals(emptyMap<String, Int>(), KeepAliveLogic.parse("# c\n\nnot a line\ncom.a.b notanumber\n"))
    }

    @Test
    fun clampAdj_neverRaisesTheRank() {
        assertEquals(-800, KeepAliveLogic.clampAdj(0, -800))
        assertEquals(-800, KeepAliveLogic.clampAdj(900, -800))
        assertEquals(-900, KeepAliveLogic.clampAdj(-900, -800))
    }

    @Test
    fun blockedKillReasons_onlyTheSystemsHousekeeping() {
        assertTrue(KeepAliveLogic.isBlockedKillReason("cached #21"))
        assertTrue(KeepAliveLogic.isBlockedKillReason("empty #9"))
        assertFalse(KeepAliveLogic.isBlockedKillReason("stop com.x"))
        assertFalse(KeepAliveLogic.isBlockedKillReason("crash"))
        assertFalse(KeepAliveLogic.isBlockedKillReason(null))
    }

    @Test
    fun writeScript_quotesAndClearsWhenEmpty() {
        assertTrue(KeepAliveLogic.buildWriteScript(mapOf("com.a.b" to -800)).contains("'com.a.b -800'"))
        assertTrue(KeepAliveLogic.buildWriteScript(emptyMap()).contains("printf '%s\\n'  > ${KeepAliveLogic.CONF_PATH}"))
    }

    @Test
    fun clampPacket_singleAndBatch() {
        val want = { uid: Int -> if (uid % 100000 == 10123) -800 else null }
        // LMK_PROCPRIO: cmd, pid, uid, adj
        val one = java.nio.ByteBuffer.allocate(16).putInt(1).putInt(500).putInt(10123).putInt(0)
        assertEquals(1, KeepAliveLogic.clampPacket(one, want))
        assertEquals(-800, one.getInt(12))
        // LMK_PROCS_PRIO: cmd + (pid, uid, adj, type) x3; only the middle one is wanted
        val b = java.nio.ByteBuffer.allocate(4 + 16 * 3).putInt(11)
        b.putInt(1).putInt(10001).putInt(900).putInt(0)
        b.putInt(2).putInt(1010123).putInt(950).putInt(0)
        b.putInt(3).putInt(10002).putInt(0).putInt(0)
        assertEquals(1, KeepAliveLogic.clampPacket(b, want))
        assertEquals(900, b.getInt(4 + 8))
        assertEquals(-800, b.getInt(4 + 16 + 8))
        assertEquals(0, b.getInt(4 + 32 + 8))
        // other commands and short buffers are untouched
        val other = java.nio.ByteBuffer.allocate(16).putInt(0).putInt(1).putInt(10123).putInt(5)
        assertEquals(0, KeepAliveLogic.clampPacket(other, want))
        assertEquals(0, KeepAliveLogic.clampPacket(java.nio.ByteBuffer.allocate(8).putInt(1).putInt(2), want))
    }

    @Test
    fun blockedSubReasons() {
        assertTrue(KeepAliveLogic.isBlockedSubReason(2))
        assertFalse(KeepAliveLogic.isBlockedSubReason(0))
        assertFalse(KeepAliveLogic.isBlockedSubReason(-1))
    }
}
