package com.example

import com.example.governor.PhoenixBoost
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoenixBaseWinsTest {
    @Test fun baseBeatsALowerProfileCeiling() =
        assertEquals(60f, PhoenixBoost.protectCap(30f, 100f, 60f, null), 0.001f)

    @Test fun powerLimitStillBeatsTheBase() =
        assertEquals(40f, PhoenixBoost.protectCap(20f, 40f, 60f, 40f), 0.001f)

    @Test fun nothingIsProtectedWithoutABase() =
        assertEquals(20f, PhoenixBoost.protectCap(20f, 100f, null, null), 0.001f)

    @Test fun neverRaisesAboveTheCurrentCap() =
        assertEquals(50f, PhoenixBoost.protectCap(10f, 50f, 60f, null), 0.001f)

    @Test fun unevenGpuLadderUsesPositions() {
        val opps = listOf(100L, 200L, 300L, 900L, 1000L)
        assertEquals(50f, PhoenixBoost.gpuCapPctFor(300L, opps, 100L, 1000L), 0.001f)
        assertEquals(50f, PhoenixBoost.gpuCapPctFor(899L, opps, 100L, 1000L), 0.001f)
        assertEquals(100f, PhoenixBoost.gpuCapPctFor(1000L, opps, 100L, 1000L), 0.001f)
    }

    @Test fun anOldWattLimitTurnsPhoenixOnOnce() {
        assertEquals(true, PhoenixBoost.enabledOnLoad(false, true, true))
        assertEquals(false, PhoenixBoost.enabledOnLoad(false, true, false))
        assertEquals(false, PhoenixBoost.enabledOnLoad(false, false, true))
        assertEquals(true, PhoenixBoost.enabledOnLoad(true, false, false))
    }
}
