package com.example.governor

import com.example.model.BatteryState
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** v4.5.1: pure text formatting for the live battery voltage and current shown on the Battery hero card. */
object BatteryLiveFormat {
    /** Below this the reading is noise, shown as a plain 0 mA with no sign. */
    private const val ZERO_BAND_MA = 0.5f

    /**
     * Battery current with a direction sign: + while charging (into the battery), - while discharging (out of it).
     * The raw sysfs sign differs between phones, so the sign comes from the resolved [state], never from the raw value.
     * Plugged-and-full or unknown shows the magnitude only. Returns "--" when there is no reading.
     */
    fun currentText(rawMa: Float, state: BatteryState): String {
        if (!rawMa.isFinite() || state == BatteryState.UNKNOWN) return "--"
        val mag = abs(rawMa)
        if (mag < ZERO_BAND_MA) return "0 mA"
        val n = mag.roundToInt()
        return when (state) {
            BatteryState.CHARGING -> "+$n mA"
            BatteryState.DISCHARGING -> "-$n mA"
            else -> "$n mA"
        }
    }

    /** Battery voltage in volts with three decimals (4.123 V), or "--" when there is no reading. */
    fun voltageText(mv: Float): String =
        if (mv.isFinite() && mv > 0f) String.format(Locale.US, "%.3f V", mv / 1000f) else "--"
}
