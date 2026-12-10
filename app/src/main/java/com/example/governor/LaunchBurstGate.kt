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

package com.example.governor

import com.example.model.ModeProfile

/**
 * v5.5.5: decides whether the Normal-mode launch burst is allowed right now.
 * Two independent gates (battery level, temperature); either one can veto the burst.
 * Both are off by default, so an untouched config behaves exactly as before.
 */
object LaunchBurstGate {

    /** The temperature gate releases this far below its cut-off so a reading hovering at the line cannot flicker. */
    const val TEMP_RELEASE_C = 2f

    data class Result(val allowed: Boolean, val tempLatched: Boolean, val reason: String?)

    /**
     * @param batteryPct   battery gauge percent, or a negative value when unknown (unknown never blocks)
     * @param charging     plugged in / charging: the battery gate only applies on battery
     * @param tempC        hottest known temperature (system / CPU / GPU), or a value <= 0 when unknown
     * @param tempLatched  previous tick's temperature-gate state (hysteresis)
     */
    fun evaluate(
        mode: ModeProfile,
        batteryPct: Int,
        charging: Boolean,
        tempC: Float,
        tempLatched: Boolean
    ): Result {
        var latched = false
        var reason: String? = null

        if (mode.launchBurstBatteryGateEnabled && !charging && batteryPct in 0..mode.launchBurstMinBatteryPct) {
            reason = "battery $batteryPct% <= ${mode.launchBurstMinBatteryPct}%"
        }

        if (mode.launchBurstTempGateEnabled && tempC > 0f) {
            val limit = mode.launchBurstMaxTempC
            latched = if (tempLatched) tempC > limit - TEMP_RELEASE_C else tempC >= limit
            if (latched && reason == null) {
                reason = "temperature ${"%.1f".format(java.util.Locale.US, tempC)}C >= ${limit.toInt()}C"
            }
        }
        return Result(allowed = reason == null, tempLatched = latched, reason = reason)
    }
}
