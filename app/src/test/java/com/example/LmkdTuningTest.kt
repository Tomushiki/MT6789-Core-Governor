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

import com.example.governor.LmkSettings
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
        val byKey = LmkdTuning.RELAX.filter { !LmkdTuning.isSwitch(it.key) }.associate { it.key to it.value.toInt() }
        // The Relaxed preset stays inside lmkd's one-second pressure window even though the sliders now span more.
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

    @Test
    fun settingsBecomeOneFlagPerKeyInOrder() {
        val flags = LmkdTuning.flagsFor(LmkSettings.STOCK)
        assertEquals(LmkdTuning.KEYS, flags.map { it.key })
        assertEquals(
            listOf("70", "700", "20", "98", "200", "250", "30000", "5001", "5000", "false"),
            flags.map { it.value }
        )
        assertEquals(LmkdTuning.KEYS.map { "lmkd_native/$it" }, flags.map { it.id })
        assertTrue(flags.all { it.ns == LmkdTuning.NS })
    }

    @Test
    fun everyKnobHasItsOwnFlagAndTheSwitchIsWrittenAsText() {
        val s = LmkSettings(killHeaviestTask = true)
        val byKey = LmkdTuning.flagsFor(s).associate { it.key to it.value }
        assertEquals(LmkdTuning.KEYS.size, byKey.size)
        assertEquals("true", byKey[LmkdTuning.KEY_KILL_HEAVIEST])
        assertTrue(LmkdTuning.isSwitch(LmkdTuning.KEY_KILL_HEAVIEST))
        assertFalse(LmkdTuning.isSwitch(LmkdTuning.KEY_PARTIAL))
    }

    @Test
    fun settingsAreClampedAndCompleteNeverLeadsPartial() {
        val n = LmkSettings(partialMs = 50000, completeMs = 100, swapLowPct = 250).normalized()
        assertEquals(LmkSettings.MAX_MS, n.partialMs)
        assertEquals(LmkSettings.MAX_MS, n.completeMs)
        assertEquals(100, n.swapLowPct)
        val low = LmkSettings(partialMs = 0, completeMs = 0, swapLowPct = -1).normalized()
        assertEquals(LmkSettings.MIN_MS, low.partialMs)
        assertEquals(LmkSettings.MIN_MS, low.completeMs)
        assertEquals(0, low.swapLowPct)
        // A complete stall shorter than the partial one is lifted to it.
        assertEquals(400, LmkSettings(partialMs = 400, completeMs = 100).normalized().completeMs)
        // v5.7.1: the extra knobs are clamped to their own ranges too.
        val high = LmkSettings(thrashingLimit = 99999, downgradePressure = 99999, killTimeoutMs = 999999,
            swapUtilMaxPct = 250, lowKb = 9999999, mediumKb = -5).normalized()
        assertEquals(LmkSettings.MAX_THRASHING, high.thrashingLimit)
        assertEquals(LmkSettings.MAX_DOWNGRADE, high.downgradePressure)
        assertEquals(LmkSettings.MAX_KILL_TIMEOUT_MS, high.killTimeoutMs)
        assertEquals(100, high.swapUtilMaxPct)
        assertEquals(LmkSettings.MAX_MIN_FREE_KB, high.lowKb)
        assertEquals(0, high.mediumKb)
    }

    @Test
    fun presetsStayInsideWhatLmkdAccepts() {
        listOf(LmkSettings.STOCK, LmkSettings.RELAXED, LmkSettings.AGGRESSIVE).forEach { p ->
            assertEquals(p, p.normalized())
            assertTrue(p.partialMs in LmkSettings.MIN_MS..LmkSettings.MAX_MS)
            assertTrue(p.completeMs >= p.partialMs)
            assertTrue(p.swapLowPct in 0..100)
            assertTrue(p.swapUtilMaxPct in 0..100)
            assertTrue(p.thrashingLimit in 0..LmkSettings.MAX_THRASHING)
            assertTrue(p.downgradePressure in 0..LmkSettings.MAX_DOWNGRADE)
            assertTrue(p.killTimeoutMs in 0..LmkSettings.MAX_KILL_TIMEOUT_MS)
            assertTrue(p.lowKb in 0..LmkSettings.MAX_MIN_FREE_KB)
            assertTrue(p.mediumKb in 0..LmkSettings.MAX_MIN_FREE_KB)
        }
        assertTrue(LmkSettings.RELAXED.partialMs > LmkSettings.STOCK.partialMs)
        assertTrue(LmkSettings.AGGRESSIVE.completeMs < LmkSettings.STOCK.completeMs)
    }

    @Test
    fun infoSectionParsesSetAndUnsetFlags() {
        val info = LmkdTuning.parseInfo(
            listOf(
                "psi_partial_stall_ms=250",
                "psi_complete_stall_ms=null",
                "swap_free_low_percentage=8"
            )
        )
        assertTrue(info.available)
        assertEquals(250, info.partialMs)
        assertNull(info.completeMs)
        assertEquals(8, info.swapLowPct)
    }

    @Test
    fun emptyInfoSectionMeansThisRomCannotTuneLmkd() {
        val info = LmkdTuning.parseInfo(emptyList())
        assertFalse(info.available)
        assertNull(info.partialMs)
        assertNull(info.completeMs)
        assertNull(info.swapLowPct)
    }
}
