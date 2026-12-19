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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.example.service

import android.view.View
import com.example.model.GovernorConfig
import com.example.model.PresetItem
import com.example.model.TelemetryState

/**
 * v7.4: the live-update contract shared by the in-game "flagship" HUDs (FlagshipHudView and
 * GtBoostHudView), so QuickPanelController can host either one without knowing which it is.
 */
interface QuickHudView {
    /** The window view that is added to the WindowManager. */
    val asView: View

    /** Called once the HUD has finished its first layout (the window stays transparent until then). */
    var onRevealed: (() -> Unit)?

    /** Forces the reveal if the layout-driven one never ran. */
    fun ensureVisible()

    fun setSupportedRefreshRates(rates: List<Int>)
    fun setInitialSliders(brightnessPct: Int, volumePct: Int)
    fun updateTelemetry(t: TelemetryState, timeRemainingMin: Int)
    fun updateDynamicStatus(
        clockText: String,
        netSpeedBytesPerSec: Long,
        pingSnap: PingSnapshot,
        showPing: Boolean,
        colorTrialPending: Boolean
    )
    fun updateConfig(cfg: GovernorConfig, currentPresets: List<PresetItem>)
}
