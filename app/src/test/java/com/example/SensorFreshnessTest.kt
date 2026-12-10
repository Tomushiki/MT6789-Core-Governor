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

import com.example.governor.SensorFreshness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorFreshnessTest {

    @Test
    fun divisorFollowsTheMagnitudeOfTheValue() {
        assertEquals(1f, SensorFreshness.resolveDivisor(45.0, 1f)!!, 0.001f)
        assertEquals(10f, SensorFreshness.resolveDivisor(452.0, 1f)!!, 0.001f)
        assertEquals(1000f, SensorFreshness.resolveDivisor(45_000.0, 1f)!!, 0.001f)
    }

    @Test
    fun aPlausibleHintIsKeptSoTheScaleNeverFlips() {
        // 350 under a tenths hint is 35 C: plausible, so the hint stays.
        assertEquals(10f, SensorFreshness.resolveDivisor(350.0, 10f)!!, 0.001f)
        // A boot-time 0 no longer locks the divisor: the first real value re-derives it.
        assertEquals(1000f, SensorFreshness.resolveDivisor(45_000.0, 1f)!!, 0.001f)
    }

    @Test
    fun aFractionalValueIsCelsiusAlready() {
        // Some drivers publish Celsius as a float ("45.2"): no scaling is needed.
        assertEquals(1f, SensorFreshness.resolveDivisor(45.2, 1f)!!, 0.001f)
    }

    @Test
    fun implausibleValuesResolveToNull() {
        assertNull(SensorFreshness.resolveDivisor(0.0, 1f))
        assertNull(SensorFreshness.resolveDivisor(-5.0, 1f))
        assertNull(SensorFreshness.resolveDivisor(1_000_000_000.0, 1f))
        assertNull(SensorFreshness.plausibleC(45_000.0, 1f))
    }

    @Test
    fun gateCountsOneMeasurementOnce() {
        val gate = SensorFreshness.Gate()
        val first = gate.observe("/tz0/temp", "45000", 1f, 1_000)!!
        assertEquals(45f, first.tempC, 0.01f)
        assertEquals(1000f, first.divisor, 0.01f)
        assertTrue(first.changed)
        assertTrue(first.fresh)

        // Same value 400 ms later: not a new measurement, but still fresh.
        val repeat = gate.observe("/tz0/temp", "45000", 1f, 1_400)!!
        assertFalse(repeat.changed)
        assertTrue(repeat.fresh)
        assertEquals(400L, repeat.ageMs)
        assertEquals(45f, repeat.tempC, 0.01f)

        // Same value after the node's stale window: no longer fresh.
        val stale = gate.observe("/tz0/temp", "45000", 1f, 7_000)!!
        assertFalse(stale.changed)
        assertFalse(stale.fresh)

        // A new value is fresh again.
        val changed = gate.observe("/tz0/temp", "46000", 1f, 7_400)!!
        assertTrue(changed.changed)
        assertTrue(changed.fresh)
        assertEquals(46f, changed.tempC, 0.01f)
    }

    @Test
    fun gateKeepsTheLastGoodValueAcrossAnUnreadableSample() {
        val gate = SensorFreshness.Gate()
        gate.observe("/tz1/temp", "45000", 1000f, 1_000)
        val zero = gate.observe("/tz1/temp", "0", 1000f, 1_400)!!
        assertEquals(45f, zero.tempC, 0.01f)
        assertFalse(zero.fresh)
        assertFalse(zero.changed)
    }

    @Test
    fun gateForgetsEverythingOnReset() {
        val gate = SensorFreshness.Gate()
        gate.observe("/tz0/temp", "45000", 1f, 1_000)
        gate.reset()
        assertEquals(0, gate.nodeCount)
        val again = gate.observe("/tz0/temp", "45000", 1f, 2_000)!!
        assertTrue(again.changed)
    }

    @Test
    fun ticksSpannedIsClamped() {
        assertEquals(1f, SensorFreshness.ticksSpanned(100, 400), 0.001f)
        assertEquals(4f, SensorFreshness.ticksSpanned(2_000, 500), 0.001f)
        assertEquals(16f, SensorFreshness.ticksSpanned(100_000, 100), 0.001f)
        assertEquals(1f, SensorFreshness.ticksSpanned(2_000, 0), 0.001f)
    }
}
