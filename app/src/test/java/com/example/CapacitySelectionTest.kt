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

import com.example.governor.GovernorMath
import com.example.model.GpuOpp
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v5.4.8 capacity-based selection: load is placed in capacity (frequency) space and snapped to a
 * real OPP, instead of being mapped onto the OPP's index in the list.
 */
class CapacitySelectionTest {

    // Bottom-heavy ladder like a real kernel table: 100 MHz steps, then big jumps.
    private val ladder = listOf(300_000L, 400_000L, 500_000L, 1_000_000L, 2_000_000L)

    @Test
    fun capacityTargetSnapsToTheNearestRealOpp() {
        assertEquals(300_000L, GovernorMath.capacityTargetKhz(ladder, 0f))
        // 30 % of 2 GHz = 600 MHz: 500 is nearer than 1000.
        assertEquals(500_000L, GovernorMath.capacityTargetKhz(ladder, 30f))
        assertEquals(2_000_000L, GovernorMath.capacityTargetKhz(ladder, 100f))
    }

    @Test
    fun indexMappingWouldHavePickedTheWrongStep() {
        // The old index mapping: round(0.3 * 4) = 1 -> 400 MHz. Capacity says 500 MHz.
        val (target, cappedMax) = GovernorMath.selectFrequency(
            availableFreqsKhz = ladder,
            allowedMinKhz = 300_000L,
            allowedMaxKhz = 2_000_000L,
            capPct = 100f,
            loadPct = 30f
        )
        assertEquals(500_000L, target)
        assertEquals(2_000_000L, cappedMax)
    }

    @Test
    fun capStillLimitsTheLadderBeforeSelection() {
        val (target, cappedMax) = GovernorMath.selectFrequency(
            availableFreqsKhz = ladder,
            allowedMinKhz = 300_000L,
            allowedMaxKhz = 2_000_000L,
            capPct = 50f,
            loadPct = 100f
        )
        // 50 % of the 300..2000 span is 1150 MHz, so the highest step under the cap is 1000.
        assertEquals(1_000_000L, cappedMax)
        assertEquals(1_000_000L, target)
    }

    @Test
    fun burstAlwaysTakesTheCappedMax() {
        val (target, cappedMax) = GovernorMath.selectFrequency(
            availableFreqsKhz = ladder,
            allowedMinKhz = 300_000L,
            allowedMaxKhz = 2_000_000L,
            capPct = 100f,
            loadPct = 5f,
            forceMaxDuringBurst = true
        )
        assertEquals(cappedMax, target)
        assertEquals(2_000_000L, target)
    }

    @Test
    fun emptyLadderIsSafe() {
        assertEquals(0L to 0L, GovernorMath.selectFrequency(emptyList(), 0L, 0L, 100f, 50f))
    }

    private val opps = listOf(
        GpuOpp(oppIndex = 0, freqKhz = 400_000),
        GpuOpp(oppIndex = 1, freqKhz = 500_000),
        GpuOpp(oppIndex = 2, freqKhz = 600_000),
        GpuOpp(oppIndex = 3, freqKhz = 1_200_000),
        GpuOpp(oppIndex = 4, freqKhz = 1_500_000)
    )

    @Test
    fun gpuTargetIsCapacityBasedToo() {
        // 50 % of 400..1500 MHz = 950 MHz: 1200 is nearer than 600 (the old index mapping chose 600).
        val sel = GovernorMath.selectGpuOppPosition(opps, 400_000L, 1_500_000L, 100f, 50f)!!
        assertEquals(3, sel.targetPos)
        assertEquals(1_200_000L, sel.targetOpp.freqKhz)
    }

    @Test
    fun gpuEndsStayAtTheEnds() {
        assertEquals(0, GovernorMath.selectGpuOppPosition(opps, 400_000L, 1_500_000L, 100f, 0f)!!.targetPos)
        assertEquals(4, GovernorMath.selectGpuOppPosition(opps, 400_000L, 1_500_000L, 100f, 100f)!!.targetPos)
    }
}
