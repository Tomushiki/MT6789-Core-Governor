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

package com.example.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.governor.PresetModeSummary
import com.example.governor.PresetRangeRow
import com.example.governor.PresetSummarizer
import com.example.model.GovernorConfig
import com.example.model.HardwareSpec
import com.example.model.PresetItem
import com.example.model.ThrottleCurveShape
import com.example.ui.components.EcuCard
import com.example.ui.components.FrequencyRangeBar
import com.example.ui.theme.LocalExtendedColors
import com.example.ui.theme.MonoMetricStyle
import kotlin.math.roundToInt

/**
 * Home tab (v5.4.5: Monitor + Metrics fused, same idea as Log + OPPs): a switch on top, only the chosen page fills the
 * screen. Page ids stay 0 = Live, 1 = Presets, 2 = HUD, 3 = Metrics (deep links use them); the chips show
 * Live, Metrics, Presets, HUD.
 */
@Composable
fun MonitorHomeScreen(
    liveContent: @Composable () -> Unit,
    presetsContent: @Composable () -> Unit,
    hudContent: @Composable () -> Unit,
    metricsContent: @Composable () -> Unit,
    onPageChanged: (Int) -> Unit = {},
    requestedPage: Int? = null,
    requestedPageNonce: Int = 0,
    modifier: Modifier = Modifier
) {
    var page by rememberSaveable { mutableStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(requestedPage, requestedPageNonce) {
        if (requestedPage != null && requestedPage in 0..3 && requestedPageNonce > 0) {
            page = requestedPage
        }
    }
    androidx.compose.runtime.LaunchedEffect(page) { onPageChanged(page) }
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = page == 0,
                onClick = { page = 0 },
                label = { Text(stringResource(R.string.home_sub_live), maxLines = 1) },
                modifier = Modifier.weight(1f).testTag("home_sub_live")
            )
            FilterChip(
                selected = page == 3,
                onClick = { page = 3 },
                label = { Text(stringResource(R.string.nav_metrics), maxLines = 1) },
                modifier = Modifier.weight(1f).testTag("home_sub_metrics")
            )
            FilterChip(
                selected = page == 1,
                onClick = { page = 1 },
                label = { Text(stringResource(R.string.home_sub_presets), maxLines = 1) },
                modifier = Modifier.weight(1f).testTag("home_sub_presets")
            )
            FilterChip(
                selected = page == 2,
                onClick = { page = 2 },
                label = { Text(stringResource(R.string.home_sub_hud), maxLines = 1) },
                modifier = Modifier.weight(1f).testTag("home_sub_hud")
            )
        }
        Box(modifier = Modifier.fillMaxSize()) {
            when (page) {
                1 -> presetsContent()
                2 -> hudContent()
                3 -> metricsContent()
                else -> liveContent()
            }
        }
    }
}

@Composable
fun PresetsScreen(
    presets: List<PresetItem>,
    currentConfig: GovernorConfig,
    hardwareSpec: HardwareSpec,
    onLoad: (PresetItem) -> Unit,
    onSave: (String) -> Unit,
    onDelete: (PresetItem) -> Unit,
    modifier: Modifier = Modifier
) {
    var nameInput by rememberSaveable { mutableStateOf("") }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "presets_save") {
            EcuCard {
                Text(
                    text = stringResource(R.string.presets_save_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.presets_save_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.tuning_preset_hint)) },
                        modifier = Modifier.weight(1f).testTag("home_preset_name_input")
                    )
                    IconButton(
                        onClick = {
                            if (nameInput.isNotBlank()) {
                                onSave(nameInput)
                                nameInput = ""
                            }
                        },
                        modifier = Modifier.testTag("home_save_preset_button")
                    ) {
                        Icon(Icons.Default.Save, contentDescription = stringResource(R.string.tuning_save_preset_cd))
                    }
                }
            }
        }
        if (presets.isEmpty()) {
            item(key = "presets_empty") {
                Text(
                    text = stringResource(R.string.presets_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        items(presets, key = { it.id }) { preset ->
            PresetCard(
                preset = preset,
                currentConfig = currentConfig,
                hardwareSpec = hardwareSpec,
                onLoad = onLoad,
                onDelete = onDelete
            )
        }
    }
}

@Composable
private fun PresetCard(
    preset: PresetItem,
    currentConfig: GovernorConfig,
    hardwareSpec: HardwareSpec,
    onLoad: (PresetItem) -> Unit,
    onDelete: (PresetItem) -> Unit
) {
    val context = LocalContext.current
    val ext = LocalExtendedColors.current
    var expanded by rememberSaveable(preset.id) { mutableStateOf(false) }
    var showGame by rememberSaveable(preset.id) { mutableStateOf(false) }
    val summary = remember(preset, hardwareSpec) {
        PresetSummarizer.summarize(preset.config, hardwareSpec)
    }
    val mode = if (showGame) summary.game else summary.normal
    val accent = if (showGame) ext.warning else MaterialTheme.colorScheme.primary

    EcuCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = preset.name, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = stringResource(
                        if (preset.builtIn) R.string.tuning_preset_builtin else R.string.tuning_preset_user
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.testTag("preset_expand_${preset.id}")
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.presets_expand_cd)
                )
            }
        }
        val headline = PresetSummarizer.headline(summary)
        if (headline.isNotBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = headline,
                style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                color = MaterialTheme.colorScheme.onSurface
            )
        }

        if (expanded) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !showGame,
                    onClick = { showGame = false },
                    label = { Text(stringResource(R.string.presets_mode_normal)) },
                    modifier = Modifier.testTag("preset_mode_normal_${preset.id}")
                )
                FilterChip(
                    selected = showGame,
                    onClick = { showGame = true },
                    label = { Text(stringResource(R.string.presets_mode_game)) },
                    modifier = Modifier.testTag("preset_mode_game_${preset.id}")
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            mode.cpu.forEach { row ->
                RangePreview(
                    label = stringResource(R.string.monitor_policy_header, row.policyId, row.name),
                    row = row,
                    accent = accent
                )
            }
            mode.gpu?.let { row ->
                RangePreview(label = stringResource(R.string.presets_gpu), row = row, accent = accent)
            }
            Spacer(modifier = Modifier.height(4.dp))
            ModeDetails(mode)
            DetailRow(
                stringResource(R.string.presets_poll),
                stringResource(R.string.presets_poll_value, summary.pollMs.toInt())
            )
            DetailRow(
                stringResource(R.string.presets_thermal),
                if (summary.throttleEnabled) {
                    stringResource(
                        R.string.presets_thermal_value,
                        summary.throttleStartC.roundToInt(),
                        summary.throttleFullC.roundToInt(),
                        stringResource(
                            when (summary.throttleCurve) {
                                ThrottleCurveShape.LINEAR -> R.string.thermal_curve_linear
                                ThrottleCurveShape.GENTLE -> R.string.thermal_curve_gentle
                                ThrottleCurveShape.AGGRESSIVE -> R.string.thermal_curve_aggressive
                            }
                        )
                    )
                } else stringResource(R.string.presets_off)
            )
            if (summary.throttleEnabled) {
                DetailRow(
                    stringResource(R.string.presets_reduction),
                    stringResource(
                        R.string.presets_reduction_value,
                        summary.cpuMaxReductionPct.roundToInt(),
                        summary.gpuMaxReductionPct.roundToInt()
                    )
                )
            }
            DetailRow(
                stringResource(R.string.presets_power),
                if (summary.powerLimitEnabled) {
                    stringResource(R.string.presets_power_value, summary.powerLimitWatts)
                } else stringResource(R.string.presets_off)
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    onLoad(preset)
                    Toast.makeText(
                        context,
                        context.getString(R.string.presets_loaded_toast, preset.name),
                        Toast.LENGTH_SHORT
                    ).show()
                },
                modifier = Modifier.weight(1f).testTag("home_load_preset_${preset.id}")
            ) {
                Text(stringResource(R.string.common_load))
            }
            if (!preset.builtIn) {
                IconButton(onClick = { onDelete(preset) }) {
                    Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.tuning_delete_preset_cd))
                }
            }
        }
    }
}

@Composable
private fun RangePreview(label: String, row: PresetRangeRow, accent: Color) {
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(
                    R.string.presets_range,
                    PresetSummarizer.formatKhz(row.allowedMinKhz),
                    PresetSummarizer.formatKhz(row.allowedMaxKhz)
                ),
                style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        FrequencyRangeBar(
            minAvailableKhz = row.availMinKhz,
            maxAvailableKhz = row.availMaxKhz,
            allowedMinKhz = row.allowedMinKhz,
            allowedMaxKhz = row.allowedMaxKhz,
            cappedMaxKhz = row.allowedMaxKhz,
            targetKhz = row.allowedMaxKhz,
            accentColor = accent
        )
    }
}

@Composable
private fun ModeDetails(mode: PresetModeSummary) {
    DetailRow(
        stringResource(R.string.presets_headroom),
        stringResource(R.string.presets_headroom_value, mode.headroomPct.roundToInt(), mode.gpuHeadroomPct.roundToInt())
    )
    DetailRow(
        stringResource(R.string.presets_launch_boost),
        if (mode.launchBurst) {
            stringResource(R.string.presets_launch_boost_value, mode.launchBurstMs.toInt())
        } else stringResource(R.string.presets_off)
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
