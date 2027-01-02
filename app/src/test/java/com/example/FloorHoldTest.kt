package com.example

import com.example.governor.FloorHold
import org.junit.Assert.assertEquals
import org.junit.Test

class FloorHoldTest {
    @Test fun scalesWithMeasuredTemperature() {
        val h = FloorHold()
        assertEquals(1f, h.step(0L, 55f, 56f, 0f, 20f), 0.001f)
        assertEquals(0.5f, h.step(1000L, 57.5f, 56f, 0f, 20f), 0.001f)
        assertEquals(0f, h.step(2000L, 59f, 56f, 0f, 20f), 0.001f)
    }

    @Test fun predictionTakesAtMostHalfAndRecoveryIsSlow() {
        val h = FloorHold()
        assertEquals(0.5f, h.step(0L, 55f, 56f, 0.5f, 20f), 0.001f)
        assertEquals(0.55f, h.step(1000L, 50f, 56f, 0f, 20f), 0.001f)
    }

    @Test fun raiseNeverLowers() {
        assertEquals(80f, FloorHold.raise(80f, 60f, 1f), 0.001f)
        assertEquals(60f, FloorHold.raise(40f, 80f, 0.5f), 0.001f)
    }
}
