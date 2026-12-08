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

import com.example.governor.AppControlLogic
import com.example.governor.AppControlSettings
import com.example.governor.LmkdAppStat
import com.example.governor.LmkdProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LmkdProtocolTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun procPrioPacketIsFourBigEndianInts() {
        // cmd 1, pid 1234 (0x4D2), uid 10225 (0x27F1), adj -800 (0xFFFFFCE0)
        assertArrayEquals(
            bytes(0, 0, 0, 1, 0, 0, 4, 0xD2, 0, 0, 0x27, 0xF1, 0xFF, 0xFF, 0xFC, 0xE0),
            LmkdProtocol.packProcPrio(1234, 10225, -800)
        )
    }

    @Test
    fun updatePropsPacketIsJustTheCommand() {
        assertArrayEquals(bytes(0, 0, 0, 7), LmkdProtocol.packUpdateProps())
    }

    @Test
    fun updatePropsReplyIsReadFromTheStatusInt() {
        assertEquals("ok", LmkdProtocol.parseUpdatePropsReply(bytes(0, 0, 0, 7, 0, 0, 0, 0), 8))
        assertEquals("fail status=-1", LmkdProtocol.parseUpdatePropsReply(bytes(0, 0, 0, 7, 0xFF, 0xFF, 0xFF, 0xFF), 8))
        // Some other command's answer is not ours.
        assertNull(LmkdProtocol.parseUpdatePropsReply(bytes(0, 0, 0, 1, 0, 0, 0, 0), 8))
        assertNull(LmkdProtocol.parseUpdatePropsReply(bytes(0, 0), 2))
    }

    @Test
    fun processNamesBecomePackages() {
        val raw = "com.whatsapp:service".toByteArray() + byteArrayOf(0) + "junk".toByteArray()
        assertEquals("com.whatsapp:service", LmkdProtocol.cmdlineName(raw, raw.size))
        assertEquals("com.whatsapp", LmkdProtocol.packageOfProcessName("com.whatsapp:service"))
        assertEquals("com.example.game", LmkdProtocol.packageOfProcessName("com.example.game"))
        assertEquals("", LmkdProtocol.packageOfProcessName("system_server"))
        assertEquals("", LmkdProtocol.packageOfProcessName(""))
    }

    @Test
    fun zygoteChildrenAreNotRemembered() {
        assertTrue(LmkdProtocol.isUnsettledName("zygote64"))
        assertTrue(LmkdProtocol.isUnsettledName("<pre-initialized>"))
        assertFalse(LmkdProtocol.isUnsettledName("com.whatsapp"))
    }

    @Test
    fun wantedSetRoundTrips() {
        val wanted = linkedMapOf("com.a.b" to -800, "com.c.d" to -400)
        val line = LmkdProtocol.encodeWanted(wanted)
        assertEquals("W com.a.b=-800,com.c.d=-400", line)
        assertEquals(wanted, LmkdProtocol.parseWanted(line))
        assertEquals("W", LmkdProtocol.encodeWanted(emptyMap()))
        assertEquals(emptyMap<String, Int>(), LmkdProtocol.parseWanted("W"))
    }

    @Test
    fun badWantedEntriesAreSkipped() {
        assertNull(LmkdProtocol.parseWanted("N"))
        val parsed = LmkdProtocol.parseWanted("W nodots=1,com.a.b=x,com.ok.app=-5,com.big.app=5000,=3")
        assertEquals(mapOf("com.ok.app" to -5), parsed)
    }

    @Test
    fun statLineRoundTrips() {
        val st = LmkdAppStat(pids = 2, minAdj = -800, maxAdj = -800, reverts = 3, viaLmkd = true)
        assertEquals("S com.a.b 2 -800 -800 3 1", LmkdProtocol.encodeStat("com.a.b", st))
        assertEquals("com.a.b" to st, LmkdProtocol.parseStat(LmkdProtocol.encodeStat("com.a.b", st)))
        assertNull(LmkdProtocol.parseStat("S com.a.b 1 2"))
        assertNull(LmkdProtocol.parseStat("S com.a.b x 0 0 0 0"))
        assertNull(LmkdProtocol.parseStat("L ok"))
    }

    @Test
    fun newSettingsDefaultToSafeValues() {
        val s = AppControlSettings()
        // The helper is on by default; the global lmkd change is opt-in.
        assertTrue(s.lmkdProtect)
        assertFalse(s.relaxLmkd)
        assertTrue(s.forceProc)
        // Normalizing keeps them.
        val n = AppControlLogic.normalize(s.copy(lmkdProtect = false, relaxLmkd = true))
        assertFalse(n.lmkdProtect)
        assertTrue(n.relaxLmkd)
    }
}
