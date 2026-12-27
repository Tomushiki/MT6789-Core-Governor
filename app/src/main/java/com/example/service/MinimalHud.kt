package com.example.service

import kotlin.math.ceil
import kotlin.math.roundToInt

/** Pure maths for the power bar and temperature strip above the Minimal bars. */
object MinimalHud {
    const val BASE_SCALE_W = 8f

    /** Full width of the power bar: at least 8 W, and always wide enough for the highest reading. */
    fun scaleW(peakW: Float): Float = maxOf(BASE_SCALE_W, ceil(peakW))

    /** Watt markers: 3, 5, 7 ... spaced out further once the scale gets long. */
    fun markers(scaleW: Float): List<Int> {
        val step = if (scaleW <= 11f) 2 else if (scaleW <= 19f) 4 else 8
        return (3 until ceil(scaleW).toInt() step step).toList()
    }

    /** 0 (green) at 2 W and below, 1 (red) at 8 W and above. */
    fun heat(watts: Float): Float = ((watts - 2f) / 6f).coerceIn(0f, 1f)

    /** 0 at 40 C and below, 1 at 80 C and above. */
    fun tempHeat(c: Float): Float = ((c - 40f) / 40f).coerceIn(0f, 1f)

    /** How much of a temperature cell is filled: 30 C to 90 C. */
    fun tempFill(c: Float): Float = ((c - 30f) / 60f).coerceIn(0f, 1f)

    /** Batteries run cooler than chips: 0 at 35 C and below, 1 at 45 C and above. */
    fun batteryHeat(c: Float): Float = ((c - 35f) / 10f).coerceIn(0f, 1f)

    /** How much of the battery cell is filled: 20 C to 50 C. */
    fun batteryFill(c: Float): Float = ((c - 20f) / 30f).coerceIn(0f, 1f)

    /** One decimal, as tenths, so the view only redraws when the shown number changes. */
    fun tenths(watts: Float): Int = (watts * 10f).roundToInt()
}
