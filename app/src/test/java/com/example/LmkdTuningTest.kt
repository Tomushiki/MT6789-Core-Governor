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

import com.example.governor.LmkdTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LmkdTuningTest {

    private val partial = LmkdTuning.RELAX[0]

    @Test
    fun relaxValuesStayInsideWhatLmkdAccepts() {
        val byKey = LmkdTuning.RELAX.associate { it.key to it.value.toInt() }
        // lmkd's pressure window is 1000 ms; a threshold above it would fail to register.
        assertTrue(byKey.getValue("psi_partial_stall_ms") in 71..999)
        assertTrue(byKey.getValue("psi_complete_stall_ms") in 701..1000)
        assertTrue(byKey.getValue("swap_free_low_percentage") in 1..19)
        assertTrue(LmkdTuning.RELAX.all { it.ns == LmkdTuning.NS })
    }

    @Test
    fun readCommandPrintsOneMarkerPerFlag() {
        val cmd = LmkdTuning.buildReadCommand(LmkdTuning.RELAX)
        for (f in LmkdTuning.RELAX) {
            assertTrue(cmd.contains("echo '__CG_FLAG__${f.id}'"))
            assertTrue(cmd.contains("device_config get ${f.ns} ${f.key}"))
        }
        assertTrue(cmd.endsWith("; true"))
    }

    @Test
    fun readOutputIsParsedPerFlag() {
        val out = """
            __CG_FLAG__lmkd_native/psi_partial_stall_ms
            70
            __CG_FLAG__lmkd_native/psi_complete_stall_ms
            null
            __CG_FLAG__lmkd_native/swap_free_low_percentage

        """.trimIndent()
        val read = LmkdTuning.parseRead(out)
        assertEquals("70", read["lmkd_native/psi_partial_stall_ms"])
        assertNull(read["lmkd_native/psi_complete_stall_ms"])
        assertTrue(read.containsKey("lmkd_native/swap_free_low_percentage"))
        assertNull(read["lmkd_native/swap_free_low_percentage"])
        assertFalse(LmkdTuning.allApplied(read, LmkdTuning.RELAX))
    }

    @Test
    fun allAppliedNeedsEveryValue() {
        val ok = LmkdTuning.RELAX.associate { it.id to (it.value as String?) }
        assertTrue(LmkdTuning.allApplied(ok, LmkdTuning.RELAX))
        val one = ok.toMutableMap().also { it[partial.id] = "70" }
        assertFalse(LmkdTuning.allApplied(one, LmkdTuning.RELAX))
    }

    @Test
    fun putWritesBothTheFlagAndTheProperty() {
        val cmd = LmkdTuning.buildPutCommand(partial)
        assertTrue(cmd.contains("device_config put lmkd_native psi_partial_stall_ms '250'"))
        assertTrue(cmd.contains("setprop persist.device_config.lmkd_native.psi_partial_stall_ms '250'"))
    }

    @Test
    fun restoreDeletesAnUnsetFlagAndPutsBackAKnownOne() {
        val del = LmkdTuning.buildRestoreCommand(partial, null)
        assertTrue(del.contains("device_config delete lmkd_native psi_partial_stall_ms"))
        assertTrue(del.contains("setprop persist.device_config.lmkd_native.psi_partial_stall_ms ''"))
        val put = LmkdTuning.buildRestoreCommand(partial, "70")
        assertTrue(put.contains("device_config put lmkd_native psi_partial_stall_ms '70'"))
        // A stored value is quoted, so odd text cannot break out of the command.
        val odd = LmkdTuning.buildRestoreCommand(partial, "a'b")
        assertTrue(odd.contains("'a'\"'\"'b'"))
    }
}
