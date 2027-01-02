package com.example.ui

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.CoreGovernorApp
import com.example.R
import com.example.model.GovernorConfig
import com.example.model.fpsPillPosFor
import com.example.model.withFpsPillPos
import com.example.model.minimalSizeFor
import com.example.model.minimalXFor
import com.example.model.minimalYFor
import com.example.ui.components.EcuCard
import com.example.ui.components.PhoenixExpressiveSlider
import com.example.ui.components.SettingSwitchRow

@Composable
fun MinimalOverlayCard(config: GovernorConfig) {
    val app = LocalContext.current.applicationContext as? CoreGovernorApp ?: return
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    fun update(change: (GovernorConfig) -> GovernorConfig) =
        app.engine.updateConfig(markMidSession = false, transform = change)

    EcuCard {
        SettingSwitchRow(
            title = stringResource(R.string.minimal_enable),
            explanation = stringResource(R.string.minimal_enable_desc),
            checked = config.overlayMinimal && !config.overlayEnabled,
            onCheckedChange = { on -> update { it.copy(overlayMinimal = on, overlayEnabled = if (on) false else it.overlayEnabled) } },
            testTag = "overlay_minimal_switch"
        )
        SettingSwitchRow(
            title = stringResource(R.string.minimal_own_peak),
            explanation = stringResource(R.string.minimal_own_peak_desc),
            checked = config.minimalOwnPeak,
            onCheckedChange = { on -> update { it.copy(minimalOwnPeak = on) } },
            testTag = "overlay_minimal_own_peak"
        )
        SettingSwitchRow(
            title = stringResource(R.string.minimal_clocks),
            explanation = stringResource(R.string.minimal_clocks_desc),
            checked = config.minimalClocks,
            onCheckedChange = { on -> update { it.copy(minimalClocks = on) } },
            testTag = "overlay_minimal_clocks"
        )
        SettingSwitchRow(
            title = stringResource(R.string.minimal_power),
            explanation = stringResource(R.string.minimal_power_desc),
            checked = config.minimalPower,
            onCheckedChange = { on -> update { it.copy(minimalPower = on) } },
            testTag = "overlay_minimal_power"
        )
        SettingSwitchRow(
            title = stringResource(R.string.minimal_temps),
            explanation = stringResource(R.string.minimal_temps_desc),
            checked = config.minimalTemps,
            onCheckedChange = { on -> update { it.copy(minimalTemps = on) } },
            testTag = "overlay_minimal_temps"
        )
        if (config.minimalTemps) {
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(R.string.minimal_temp_chips, R.string.minimal_temp_battery, R.string.minimal_temp_all)
                    .forEachIndexed { mode, name ->
                        FilterChip(
                            selected = config.minimalTempMode == mode,
                            onClick = { update { it.copy(minimalTempMode = mode) } },
                            label = { Text(stringResource(name)) }
                        )
                    }
            }
        }
        // Size and position are kept per orientation; rotate the phone to edit the other one.
        Text(
            stringResource(
                R.string.minimal_orientation,
                stringResource(
                    if (landscape) R.string.tuning_overlay_orient_landscape
                    else R.string.tuning_overlay_orient_portrait
                )
            ),
            style = MaterialTheme.typography.titleSmall
        )
        MinimalSlider(R.string.minimal_size, config.minimalSizeFor(landscape), 50f..250f) { v ->
            update { if (landscape) it.copy(minimalSizePctL = v) else it.copy(minimalSizePct = v) }
        }
        MinimalSlider(R.string.minimal_x, config.minimalXFor(landscape) / 10, 0f..100f) { v ->
            update { if (landscape) it.copy(minimalXPmL = v * 10) else it.copy(minimalXPm = v * 10) }
        }
        MinimalSlider(R.string.minimal_y, config.minimalYFor(landscape) / 10, 0f..100f) { v ->
            update { if (landscape) it.copy(minimalYPmL = v * 10) else it.copy(minimalYPm = v * 10) }
        }
        MinimalSlider(R.string.minimal_bg, config.minimalBgPct, 0f..100f) { v -> update { it.copy(minimalBgPct = v) } }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FpsPillCard(config: GovernorConfig) {
    val app = LocalContext.current.applicationContext as? CoreGovernorApp ?: return
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    fun update(change: (GovernorConfig) -> GovernorConfig) =
        app.engine.updateConfig(markMidSession = false, transform = change)

    EcuCard {
        SettingSwitchRow(
            title = stringResource(R.string.fps_pill_enable),
            explanation = stringResource(R.string.fps_pill_enable_desc),
            checked = config.fpsPill,
            onCheckedChange = { on -> update { it.copy(fpsPill = on) } },
            testTag = "fps_pill_switch"
        )
        SettingSwitchRow(
            title = stringResource(R.string.fps_pill_game_only),
            explanation = stringResource(R.string.fps_pill_game_only_desc),
            checked = config.fpsPillGameOnly,
            onCheckedChange = { on -> update { it.copy(fpsPillGameOnly = on) } },
            testTag = "fps_pill_game_only"
        )
        SettingSwitchRow(
            title = stringResource(R.string.fps_pill_lock),
            explanation = stringResource(R.string.fps_pill_lock_desc),
            checked = config.fpsPillLocked,
            onCheckedChange = { on -> update { it.copy(fpsPillLocked = on) } },
            testTag = "fps_pill_lock"
        )
        SettingSwitchRow(
            title = stringResource(R.string.fps_pill_snap),
            explanation = stringResource(R.string.fps_pill_snap_desc),
            checked = config.fpsPillSnap,
            onCheckedChange = { on -> update { it.copy(fpsPillSnap = on) } },
            testTag = "fps_pill_snap"
        )
        Text(stringResource(R.string.fps_pill_fade), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0, 2, 3, 5, 10).forEach { sec ->
                FilterChip(
                    selected = config.fpsPillFadeSec == sec,
                    onClick = { update { it.copy(fpsPillFadeSec = sec) } },
                    label = { Text(if (sec == 0) stringResource(R.string.fps_pill_never) else "$sec s") }
                )
            }
        }
        if (config.fpsPillFadeSec > 0) {
            MinimalSlider(R.string.fps_pill_dim, config.fpsPillDimPct, 10f..90f) { v -> update { it.copy(fpsPillDimPct = v) } }
        }
        MinimalSlider(R.string.minimal_size, config.fpsPillSizePct, 60f..250f) { v -> update { it.copy(fpsPillSizePct = v) } }
        MinimalSlider(R.string.minimal_bg, config.fpsPillBgPct, 0f..100f) { v -> update { it.copy(fpsPillBgPct = v) } }
        val (x, y) = config.fpsPillPosFor(landscape)
        MinimalSlider(R.string.minimal_x, x / 10, 0f..100f) { v -> update { it.withFpsPillPos(landscape, v * 10, y) } }
        MinimalSlider(R.string.minimal_y, y / 10, 0f..100f) { v -> update { it.withFpsPillPos(landscape, x, v * 10) } }
    }
}

@Composable
private fun MinimalSlider(label: Int, value: Int, range: ClosedFloatingPointRange<Float>, onChange: (Int) -> Unit) {
    var local by remember(value) { mutableStateOf(value.toFloat()) }
    Text("${stringResource(label)}: ${local.toInt()}%", style = MaterialTheme.typography.bodyMedium)
    PhoenixExpressiveSlider(
        value = local,
        onValueChange = { local = it; onChange(it.toInt()) },
        valueRange = range
    )
}
