package com.example

import com.example.governor.LaunchBurstGate
import com.example.model.ModeProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchBurstGateTest {
    private val off = ModeProfile()
    private val batt = ModeProfile(launchBurstBatteryGateEnabled = true, launchBurstMinBatteryPct = 20)
    private val temp = ModeProfile(launchBurstTempGateEnabled = true, launchBurstMaxTempC = 42f)

    @Test fun defaultsNeverBlock() {
        assertTrue(LaunchBurstGate.evaluate(off, 1, false, 70f, false).allowed)
    }

    @Test fun batteryGateBlocksAtAndBelowLevelOnly() {
        assertFalse(LaunchBurstGate.evaluate(batt, 20, false, 30f, false).allowed)
        assertFalse(LaunchBurstGate.evaluate(batt, 5, false, 30f, false).allowed)
        assertTrue(LaunchBurstGate.evaluate(batt, 21, false, 30f, false).allowed)
    }

    @Test fun batteryGateIgnoredWhileChargingOrUnknown() {
        assertTrue(LaunchBurstGate.evaluate(batt, 5, true, 30f, false).allowed)
        assertTrue(LaunchBurstGate.evaluate(batt, -1, false, 30f, false).allowed)
    }

    @Test fun tempGateHasHysteresis() {
        val hot = LaunchBurstGate.evaluate(temp, 80, false, 42f, false)
        assertFalse(hot.allowed); assertTrue(hot.tempLatched)
        val still = LaunchBurstGate.evaluate(temp, 80, false, 41f, true)
        assertFalse(still.allowed)
        val cool = LaunchBurstGate.evaluate(temp, 80, false, 40f, true)
        assertTrue(cool.allowed); assertFalse(cool.tempLatched)
    }

    @Test fun tempGateIgnoresUnknownReading() {
        assertTrue(LaunchBurstGate.evaluate(temp, 80, false, -1f, false).allowed)
    }

    @Test fun gatesAreIndependent() {
        val both = ModeProfile(
            launchBurstBatteryGateEnabled = true, launchBurstMinBatteryPct = 20,
            launchBurstTempGateEnabled = true, launchBurstMaxTempC = 42f
        )
        assertFalse(LaunchBurstGate.evaluate(both, 15, false, 30f, false).allowed)   // battery only
        assertFalse(LaunchBurstGate.evaluate(both, 80, false, 45f, false).allowed)   // temp only
        assertTrue(LaunchBurstGate.evaluate(both, 80, false, 30f, false).allowed)
        assertEquals(true, LaunchBurstGate.evaluate(both, 15, false, 45f, false).tempLatched)
    }
}
