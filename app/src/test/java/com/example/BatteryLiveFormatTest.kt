package com.example

import com.example.governor.BatteryLiveFormat
import com.example.model.BatteryState
import org.junit.Assert.assertEquals
import org.junit.Test

class BatteryLiveFormatTest {
    @Test fun chargingIsPositiveWhateverTheRawSign() {
        assertEquals("+1850 mA", BatteryLiveFormat.currentText(-1850f, BatteryState.CHARGING))
        assertEquals("+1850 mA", BatteryLiveFormat.currentText(1850f, BatteryState.CHARGING))
    }

    @Test fun dischargingIsNegativeWhateverTheRawSign() {
        assertEquals("-420 mA", BatteryLiveFormat.currentText(420f, BatteryState.DISCHARGING))
        assertEquals("-420 mA", BatteryLiveFormat.currentText(-420f, BatteryState.DISCHARGING))
    }

    @Test fun pluggedFullShowsMagnitudeOnly() {
        assertEquals("12 mA", BatteryLiveFormat.currentText(-12f, BatteryState.FULL_PLUGGED))
    }

    @Test fun noiseAndMissingReadings() {
        assertEquals("0 mA", BatteryLiveFormat.currentText(0.2f, BatteryState.DISCHARGING))
        assertEquals("--", BatteryLiveFormat.currentText(300f, BatteryState.UNKNOWN))
        assertEquals("--", BatteryLiveFormat.currentText(Float.NaN, BatteryState.CHARGING))
    }

    @Test fun voltage() {
        assertEquals("4.123 V", BatteryLiveFormat.voltageText(4123f))
        assertEquals("3.700 V", BatteryLiveFormat.voltageText(3700f))
        assertEquals("--", BatteryLiveFormat.voltageText(0f))
        assertEquals("--", BatteryLiveFormat.voltageText(Float.NaN))
    }
}
