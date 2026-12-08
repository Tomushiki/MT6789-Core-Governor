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

import com.example.governor.BatteryEnergyMath
import com.example.governor.SysfsParsers
import com.example.model.PowerPolarity
import com.example.model.PowerUnitScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryEnergyMathTest {
    @Test
    fun energyFractionEndsAreExact() {
        assertEquals(0f, BatteryEnergyMath.energyFraction(0f), 1e-6f)
        assertEquals(1f, BatteryEnergyMath.energyFraction(100f), 1e-6f)
    }

    @Test
    fun lowChargeHoldsLessEnergyThanItsPercent() {
        val f20 = BatteryEnergyMath.energyFraction(20f)
        val f10 = BatteryEnergyMath.energyFraction(10f)
        assertTrue(f20 < 0.20f)
        assertTrue(f20 > 0.17f)
        assertTrue(f10 < 0.10f)
    }

    @Test
    fun energyFractionGrowsWithPercent() {
        var prev = -1f
        for (p in 0..100) {
            val f = BatteryEnergyMath.energyFraction(p.toFloat())
            assertTrue(f > prev)
            prev = f
        }
    }

    @Test
    fun heavierLoadShortensRuntime() {
        val factor = BatteryEnergyMath.loadFactor(nowMa = 1500f, refMa = 400f, voltageMv = 3900f, resistanceMohm = 150f)
        assertTrue(factor < 1f)
        assertTrue(factor > 0.9f)
    }

    @Test
    fun lighterLoadLengthensRuntimeSlightly() {
        val factor = BatteryEnergyMath.loadFactor(nowMa = 100f, refMa = 800f, voltageMv = 3900f, resistanceMohm = 150f)
        assertTrue(factor > 1f)
        assertTrue(factor <= 1.15f)
    }

    @Test
    fun unknownResistanceOrCurrentChangesNothing() {
        assertEquals(1f, BatteryEnergyMath.loadFactor(1500f, 400f, 3900f, 0f), 1e-6f)
        assertEquals(1f, BatteryEnergyMath.loadFactor(0f, 400f, 3900f, 150f), 1e-6f)
        assertEquals(1f, BatteryEnergyMath.loadFactor(1500f, 0f, 3900f, 150f), 1e-6f)
    }

    @Test
    fun referenceCurrentIsAWeightedMean() {
        val ref = BatteryEnergyMath.weightedReferenceMa(listOf(200f, 1000f), listOf(10, 10))
        assertTrue(ref > 200f && ref < 600f)
        assertEquals(0f, BatteryEnergyMath.weightedReferenceMa(emptyList(), emptyList()), 1e-6f)
        assertEquals(300f, BatteryEnergyMath.weightedReferenceMa(listOf(300f), listOf(5)), 1e-3f)
    }

    @Test
    fun autoUnitsReadMicroampsWhenVoltageIsInMicrovolts() {
        val r = SysfsParsers.computePowerReading(
            rawCurrent = 20_000L,
            rawVoltage = 4_000_000L,
            unitScale = PowerUnitScale.AUTO,
            polarity = PowerPolarity.AUTO_ABS
        )
        assertEquals(20f, r.currentMa, 1e-3f)
        assertEquals(4000f, r.voltageMv, 1e-3f)
    }

    @Test
    fun autoUnitsKeepMilliampsWhenVoltageIsInMillivolts() {
        val r = SysfsParsers.computePowerReading(
            rawCurrent = 800L,
            rawVoltage = 3900L,
            unitScale = PowerUnitScale.AUTO,
            polarity = PowerPolarity.AUTO_ABS
        )
        assertEquals(800f, r.currentMa, 1e-3f)
    }
}
