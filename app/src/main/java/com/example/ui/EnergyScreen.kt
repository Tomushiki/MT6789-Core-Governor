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

import androidx.compose.runtime.collectAsState
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Eco
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.governor.BatteryEstimatorUiSnapshot
import com.example.governor.ComponentFreqCurvePoint
import com.example.governor.ComponentPowerSummary
import com.example.governor.FramePacerLogic
import com.example.governor.FramePacerStatus
import com.example.governor.LauncherPinLogic
import com.example.governor.LauncherPinStatus
import com.example.governor.PowerModelUiSnapshot
import com.example.model.BatteryState
import com.example.model.EfficiencyMode
import com.example.model.ExplorationRate
import com.example.model.GovernorConfig
import com.example.ui.components.EcuCard
import com.example.ui.components.SettingSliderRow
import com.example.ui.components.SettingSwitchRow
import com.example.ui.components.StatusPill
import com.example.ui.theme.LocalExtendedColors
import com.example.ui.theme.MonoMetricStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EnergyScreen(
    snapshot: PowerModelUiSnapshot,
    batterySnapshot: BatteryEstimatorUiSnapshot,
    config: GovernorConfig,
    isRunning: Boolean,
    onUpdateBackground: (Int, Int) -> Unit = { _, _ -> },
    onUpdatePinning: (Boolean, Int, Int) -> Unit = { _, _, _ -> },
    onUpdateBgUserDemote: (Boolean, Int) -> Unit = { _, _ -> },
    onUpdateHwcPriority: (Boolean, Int) -> Unit = { _, _ -> },
    onUpdateSystemUiPriority: (Boolean, Int) -> Unit = { _, _ -> },
    onUpdateSettings: (
        learningEnabled: Boolean?,
        efficiencyEnabled: Boolean?,
        efficiencyMode: EfficiencyMode?,
        minConfidencePct: Int?,
        explorationRate: ExplorationRate?
    ) -> Unit,
    onResetModel: () -> Unit,
    onExportJson: () -> String,
    onUpdateBatterySettings: (
        estimationEnabled: Boolean?,
        designCapacityOverrideMah: Int?
    ) -> Unit,
    onResetBatteryEstimate: () -> Unit,
    modifier: Modifier = Modifier,
    telemetryFlow: kotlinx.coroutines.flow.StateFlow<com.example.model.TelemetryState>? = null,
    batteryHistory: List<com.example.governor.BatteryHistoryPoint> = emptyList(),
    onClearBatteryHistory: () -> Unit = {},
    batteryWearBuckets: List<com.example.governor.WearDailyBucket> = emptyList(),
    onClearBatteryWear: () -> Unit = {},
    /** v8.1.0: launcher core pin status and existing CPU cores (CPU0-CPU7). */
    launcherPinStatus: LauncherPinStatus = LauncherPinStatus(),
    availableCpus: List<Int> = emptyList(),
    onUpdateLauncherPin: (Boolean, Set<Int>) -> Unit = { _, _ -> },
    /** v9.0.0: experimental event-driven frame pacing priority (off by default). */
    framePacerStatus: FramePacerStatus = FramePacerStatus(),
    onUpdateFramePacer: (FramePacerLogic.Settings) -> Unit = {},
    onRestoreFramePacerNow: () -> Unit = {},
    extraContent: (LazyListScope.() -> Unit)? = null
) {
    val context = LocalContext.current
    val ext = LocalExtendedColors.current
    val timeFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    var showResetDialog by remember { mutableStateOf(false) }
    var showResetBatteryDialog by remember { mutableStateOf(false) }
    var showDesignOverrideDialog by remember { mutableStateOf(false) }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.energy_reset_model_title)) },
            text = { Text(stringResource(R.string.energy_reset_model_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        onResetModel()
                        Toast.makeText(
                            context,
                            context.getString(R.string.energy_reset_model_toast),
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    modifier = Modifier.testTag("confirm_reset_power_model")
                ) {
                    Text(stringResource(R.string.common_reset), color = ext.throttle)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showResetBatteryDialog) {
        AlertDialog(
            onDismissRequest = { showResetBatteryDialog = false },
            title = { Text(stringResource(R.string.energy_reset_batt_title)) },
            text = { Text(stringResource(R.string.energy_reset_batt_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetBatteryDialog = false
                        onResetBatteryEstimate()
                        Toast.makeText(
                            context,
                            context.getString(R.string.energy_reset_batt_toast),
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    modifier = Modifier.testTag("confirm_reset_battery_estimate")
                ) {
                    Text(stringResource(R.string.common_reset), color = ext.throttle)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetBatteryDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showDesignOverrideDialog) {
        var overrideInput by remember(config.batteryDesignCapacityOverrideMah) {
            mutableStateOf(
                if (config.batteryDesignCapacityOverrideMah > 0) {
                    config.batteryDesignCapacityOverrideMah.toString()
                } else {
                    ""
                }
            )
        }
        AlertDialog(
            onDismissRequest = { showDesignOverrideDialog = false },
            title = { Text(stringResource(R.string.energy_design_override_title)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.energy_design_override_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = overrideInput,
                        onValueChange = { raw ->
                            overrideInput = raw.filter { it.isDigit() }.take(6)
                        },
                        label = { Text(stringResource(R.string.energy_design_override_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("input_design_capacity_mah")
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val parsed = overrideInput.trim().toIntOrNull()?.coerceIn(0, 30_000) ?: 0
                        onUpdateBatterySettings(null, parsed)
                        showDesignOverrideDialog = false
                    },
                    modifier = Modifier.testTag("confirm_design_capacity_override")
                ) {
                    Text(stringResource(R.string.common_save))
                }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = {
                            onUpdateBatterySettings(null, 0)
                            showDesignOverrideDialog = false
                        }
                    ) {
                        Text(stringResource(R.string.energy_design_auto_btn))
                    }
                    TextButton(onClick = { showDesignOverrideDialog = false }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            }
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 0. Battery overview: plain-language status, history graphs, health, sessions (v4.2.0)
        val batteryNowMs = batteryHistory.lastOrNull()?.timeMs ?: System.currentTimeMillis()
        val wearNowMs = maxOf(System.currentTimeMillis(), batteryNowMs)
        item {
            BatteryOverview(
                batt = batterySnapshot,
                history = batteryHistory,
                nowMs = batteryNowMs,
                wearBuckets = batteryWearBuckets,
                telemetryFlow = telemetryFlow
            )
        }
        // 0a. Battery wear calculator & estimate breakdown (v4.4.0)
        item(key = "battery_wear") {
            BatteryWearCard(
                buckets = batteryWearBuckets,
                batt = batterySnapshot,
                nowMs = wearNowMs,
                onResetWearData = onClearBatteryWear
            )
        }
        // 0b. The old detailed battery numbers, tucked away for people who want them
        item {
            var showTech by remember { mutableStateOf(false) }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = { showTech = !showTech },
                    modifier = Modifier.fillMaxWidth().testTag("toggle_battery_technical")
                ) {
                    Text(
                        if (showTech) stringResource(R.string.bo_tech_hide) else stringResource(R.string.bo_tech_show)
                    )
                }
                if (showTech) {
                    BatteryCard(
                        batt = batterySnapshot,
                        config = config,
                        telemetryFlow = telemetryFlow,
                        onToggleEstimation = { onUpdateBatterySettings(it, null) },
                        onEditDesignOverride = { showDesignOverrideDialog = true },
                        onResetBatteryEstimate = { showResetBatteryDialog = true }
                    )
                    TextButton(onClick = onClearBatteryHistory, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.bo_clear_history), color = ext.throttle)
                    }
                }
            }
        }
        // 1. Model Status & Live Comparison Card
        item {
            val activeAccent = when {
                snapshot.backoffActive -> ext.warning
                config.efficiencyLearningEnabled -> ext.optimal
                config.powerModelLearningEnabled -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.outline
            }
            EcuCard(accentBorder = activeAccent) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.Eco,
                            contentDescription = stringResource(R.string.energy_model_cd),
                            tint = activeAccent,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.energy_model_header),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    StatusPill(
                        label = when {
                            snapshot.learningPausedCharging && isRunning -> stringResource(R.string.energy_pill_paused_chg)
                            snapshot.backoffActive -> stringResource(R.string.energy_pill_backoff, snapshot.backoffRemainingSec)
                            config.efficiencyLearningEnabled && isRunning -> stringResource(R.string.energy_pill_eff_on)
                            config.efficiencyLearningEnabled -> stringResource(R.string.energy_pill_eff_armed)
                            config.powerModelLearningEnabled && isRunning -> stringResource(R.string.energy_pill_learning)
                            config.powerModelLearningEnabled -> stringResource(R.string.energy_pill_learn_ready)
                            else -> stringResource(R.string.energy_pill_paused)
                        },
                        color = if (snapshot.learningPausedCharging) ext.warning else activeAccent,
                        containerColor = (if (snapshot.learningPausedCharging) ext.warning else activeAccent).copy(alpha = 0.16f)
                    )
                }

                if (snapshot.learningPausedCharging) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.energy_paused_chg_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.warning
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MetricStatBlock(
                        label = stringResource(R.string.energy_stat_samples),
                        value = "${snapshot.totalSamples}",
                        modifier = Modifier.weight(1f)
                    )
                    MetricStatBlock(
                        label = stringResource(R.string.energy_stat_confidence),
                        value = "${snapshot.overallConfidencePct.roundToInt()}%",
                        valueColor = if (snapshot.overallConfidencePct >= config.minConfidencePct) ext.optimal else ext.warning,
                        modifier = Modifier.weight(1f)
                    )
                    MetricStatBlock(
                        label = stringResource(R.string.energy_stat_scenarios),
                        value = "${snapshot.scenariosLearned}/24",
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.energy_est_vs_meas),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val measText = if (snapshot.batteryState.isPluggedOrCharging) {
                            stringResource(R.string.energy_meas_chg)
                        } else {
                            "${"%.2f".format(Locale.US, snapshot.liveMeasuredMw / 1000f)} W"
                        }
                        val estText = "%.2f".format(Locale.US, snapshot.liveEstimatedMw / 1000f)
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Text(
                                text = stringResource(R.string.energy_est_vs_meas_val, estText, measText),
                                style = MonoMetricStyle.copy(
                                    fontSize = MaterialTheme.typography.titleMedium.fontSize,
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        val errText = if (!snapshot.batteryState.isPluggedOrCharging && snapshot.liveMeasuredMw > 50f) {
                            stringResource(R.string.energy_err_pct, snapshot.liveErrorPct.roundToInt())
                        } else "--"
                        Text(
                            text = errText,
                            style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelMedium.fontSize),
                            color = if (snapshot.liveErrorPct <= 15f) ext.optimal else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (config.efficiencyLearningEnabled && snapshot.efficiencySavingsPct >= 0.5f) {
                            Text(
                                text = stringResource(R.string.energy_est_saved, snapshot.efficiencySavingsPct.roundToInt()),
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = ext.optimal
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                val savedLabel = if (snapshot.lastSavedMs > 0L) {
                    timeFormatter.format(Date(snapshot.lastSavedMs))
                } else stringResource(R.string.energy_not_yet)
                val skipNote = if (snapshot.samplesSkippedCharging > 0L) {
                    stringResource(R.string.energy_skipped_chg, snapshot.samplesSkippedCharging)
                } else ""
                Text(
                    text = stringResource(
                        R.string.energy_scenario_line,
                        snapshot.activeScenario,
                        snapshot.baselineMw.roundToInt(),
                        savedLabel,
                        skipNote
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // 2. Controls Card
        item {
            EcuCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Bolt,
                        contentDescription = stringResource(R.string.energy_eff_cd),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.energy_eff_header),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                SettingSwitchRow(
                    title = stringResource(R.string.energy_learn_title),
                    explanation = stringResource(R.string.energy_learn_desc),
                    checked = config.powerModelLearningEnabled,
                    onCheckedChange = { onUpdateSettings(it, null, null, null, null) },
                    testTag = "switch_learn_power_model"
                )

                Spacer(modifier = Modifier.height(12.dp))

                SettingSwitchRow(
                    title = stringResource(R.string.energy_eff_title),
                    explanation = stringResource(R.string.energy_eff_desc),
                    checked = config.efficiencyLearningEnabled,
                    onCheckedChange = { onUpdateSettings(null, it, null, null, null) },
                    testTag = "switch_efficiency_governor"
                )
                val orchVerdict by com.example.governor.OrchestratorStatus.verdict.collectAsState()
                orchVerdict?.takeIf { config.efficiencyLearningEnabled && isRunning }?.let { v ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "${v.title}: ${v.action}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                if (config.efficiencyLearningEnabled) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(stringResource(R.string.energy_bg_title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.energy_bg_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(R.string.energy_bg_off, R.string.energy_bg_games, R.string.energy_bg_all).forEachIndexed { i, res ->
                            FilterChip(
                                selected = config.orchBgScope == i,
                                onClick = { onUpdateBackground(i, config.orchBgThresholdPct) },
                                label = { Text(stringResource(res)) },
                                modifier = Modifier.testTag("chip_bg_scope_$i")
                            )
                        }
                    }
                    val bgNow by com.example.governor.OrchestratorStatus.backgroundPct.collectAsState()
                    if (config.orchBgScope > 0) {
                        SettingSliderRow(
                            title = stringResource(R.string.energy_bg_threshold),
                            valueText = "${config.orchBgThresholdPct}%" +
                                if (isRunning && bgNow >= 0f) " (now ${bgNow.roundToInt()}%)" else "",
                            explanation = stringResource(R.string.energy_bg_threshold_desc),
                            value = config.orchBgThresholdPct.toFloat(),
                            valueRange = 5f..40f,
                            steps = 34,
                            onValueChange = { onUpdateBackground(config.orchBgScope, it.roundToInt()) },
                            testTag = "slider_bg_threshold"
                        )
                        SettingSwitchRow(
                            title = stringResource(R.string.energy_pin_title),
                            explanation = stringResource(R.string.energy_pin_desc),
                            checked = config.orchPinHogs,
                            onCheckedChange = { onUpdatePinning(it, config.orchPinPolicy, config.orchHogPct) },
                            testTag = "switch_pin_hogs"
                        )
                        if (config.orchPinHogs) {
                            val clusters by com.example.governor.OrchestratorStatus.clusters.collectAsState()
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = config.orchPinPolicy == -1,
                                    onClick = { onUpdatePinning(true, -1, config.orchHogPct) },
                                    label = { Text(stringResource(R.string.energy_pin_auto)) }
                                )
                                clusters.forEach { (id, label) ->
                                    FilterChip(
                                        selected = config.orchPinPolicy == id,
                                        onClick = { onUpdatePinning(true, id, config.orchHogPct) },
                                        label = { Text(label) }
                                    )
                                }
                            }
                            SettingSliderRow(
                                title = stringResource(R.string.energy_pin_level),
                                valueText = "${config.orchHogPct}%",
                                explanation = stringResource(R.string.energy_pin_level_desc),
                                value = config.orchHogPct.toFloat(),
                                valueRange = 20f..100f,
                                steps = 15,
                                onValueChange = { onUpdatePinning(true, config.orchPinPolicy, (it / 5f).roundToInt() * 5) },
                                testTag = "slider_hog_pct"
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                SettingSwitchRow(
                    title = stringResource(R.string.energy_bgdemote_title),
                    explanation = stringResource(R.string.energy_bgdemote_desc),
                    checked = config.bgUserDemoteEnabled,
                    onCheckedChange = {
                        onUpdateBgUserDemote(it, config.bgUserDemoteNice)
                    },
                    testTag = "switch_bg_user_demote"
                )
                if (config.bgUserDemoteEnabled) {
                    SettingSliderRow(
                        title = stringResource(R.string.energy_bgdemote_nice),
                        valueText = if (config.bgUserDemoteNice > 0) "+${config.bgUserDemoteNice}" else "${config.bgUserDemoteNice}",
                        explanation = stringResource(R.string.energy_bgdemote_nice_desc),
                        value = config.bgUserDemoteNice.toFloat(),
                        valueRange = 1f..19f,
                        steps = 17,
                        onValueChange = {
                            onUpdateBgUserDemote(
                                true,
                                it.roundToInt().coerceIn(1, 19)
                            )
                        },
                        testTag = "slider_bg_user_demote_nice"
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                SettingSwitchRow(
                    title = stringResource(R.string.energy_hwcprio_title),
                    explanation = stringResource(R.string.energy_hwcprio_desc),
                    checked = config.hwcPriorityEnabled,
                    onCheckedChange = {
                        onUpdateHwcPriority(it, config.hwcPriorityNice)
                    },
                    testTag = "switch_hwc_priority"
                )
                if (config.hwcPriorityEnabled) {
                    SettingSliderRow(
                        title = stringResource(R.string.energy_hwcprio_nice),
                        valueText = "${config.hwcPriorityNice}",
                        explanation = stringResource(R.string.energy_hwcprio_nice_desc),
                        value = config.hwcPriorityNice.toFloat(),
                        valueRange = -20f..-1f,
                        steps = 18,
                        onValueChange = {
                            onUpdateHwcPriority(true, it.roundToInt().coerceIn(-20, -1))
                        },
                        testTag = "slider_hwc_priority_nice"
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                SettingSwitchRow(
                    title = stringResource(R.string.energy_sysuiprio_title),
                    explanation = stringResource(R.string.energy_sysuiprio_desc),
                    checked = config.systemUiPriorityEnabled,
                    onCheckedChange = {
                        onUpdateSystemUiPriority(it, config.systemUiPriorityNice)
                    },
                    testTag = "switch_sysui_priority"
                )
                if (config.systemUiPriorityEnabled) {
                    SettingSliderRow(
                        title = stringResource(R.string.energy_sysuiprio_nice),
                        valueText = "${config.systemUiPriorityNice}",
                        explanation = stringResource(R.string.energy_sysuiprio_nice_desc),
                        value = config.systemUiPriorityNice.toFloat(),
                        valueRange = -20f..-1f,
                        steps = 18,
                        onValueChange = {
                            onUpdateSystemUiPriority(true, it.roundToInt().coerceIn(-20, -1))
                        },
                        testTag = "slider_sysui_priority_nice"
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = stringResource(R.string.energy_opt_mode),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    EfficiencyMode.entries.forEach { mode ->
                        val label = when (mode) {
                            EfficiencyMode.BALANCED -> stringResource(R.string.energy_mode_balanced)
                            EfficiencyMode.AGGRESSIVE_SAVER -> stringResource(R.string.energy_mode_saver)
                            EfficiencyMode.PERFORMANCE_FIRST -> stringResource(R.string.energy_mode_perf)
                        }
                        FilterChip(
                            selected = config.efficiencyMode == mode,
                            onClick = { onUpdateSettings(null, null, mode, null, null) },
                            label = { Text(label) },
                            modifier = Modifier.testTag("chip_eff_mode_${mode.name.lowercase()}")
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                SettingSliderRow(
                    title = stringResource(R.string.energy_min_conf),
                    valueText = "${config.minConfidencePct}%",
                    explanation = stringResource(R.string.energy_min_conf_desc),
                    value = config.minConfidencePct.toFloat(),
                    valueRange = 20f..95f,
                    steps = 14,
                    onValueChange = { raw ->
                        val snapped = (raw / 5f).roundToInt() * 5
                        onUpdateSettings(null, null, null, snapped, null)
                    },
                    testTag = "slider_min_confidence"
                )

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = stringResource(R.string.energy_explore_rate),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.energy_explore_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ExplorationRate.entries.forEach { rate ->
                        val label = when (rate) {
                            ExplorationRate.LOW -> stringResource(R.string.energy_explore_low)
                            ExplorationRate.MEDIUM -> stringResource(R.string.energy_explore_med)
                            ExplorationRate.HIGH -> stringResource(R.string.energy_explore_high)
                        }
                        FilterChip(
                            selected = config.explorationRate == rate,
                            onClick = { onUpdateSettings(null, null, null, null, rate) },
                            label = { Text(label) },
                            enabled = config.efficiencyLearningEnabled,
                            modifier = Modifier.testTag("chip_explore_${rate.name.lowercase()}")
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val json = onExportJson()
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("CoreGovernor Power Model JSON", json))
                            Toast.makeText(
                                context,
                                context.getString(R.string.energy_model_copied),
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("btn_export_power_model")
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.energy_export_json))
                    }
                    OutlinedButton(
                        onClick = { showResetDialog = true },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = ext.throttle),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("btn_reset_power_model")
                    ) {
                        Icon(Icons.Filled.DeleteForever, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.energy_reset_model_btn))
                    }
                }
            }
        }

        // 2b. v8.1.0 Launcher core pinning card
        item(key = "launcher_pin") {
            LauncherPinCard(
                config = config,
                status = launcherPinStatus,
                isRunning = isRunning,
                availableCpus = availableCpus,
                onUpdate = onUpdateLauncherPin
            )
        }

        // 2c. v9.0.0 FramePacer card (experimental, off by default)
        item(key = "frame_pacer") {
            FramePacerCard(
                config = config,
                status = framePacerStatus,
                isRunning = isRunning,
                onUpdate = onUpdateFramePacer,
                onRestoreNow = onRestoreFramePacerNow
            )
        }

        // 3. Per-Component Power vs Frequency Curves
        if (snapshot.components.isEmpty()) {
            item {
                EcuCard {
                    Text(
                        text = stringResource(R.string.energy_no_hw),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(snapshot.components, key = { it.componentId }) { comp ->
                ComponentPowerCard(
                    comp = comp,
                    minConfidencePct = config.minConfidencePct
                )
            }
        }

        extraContent?.invoke(this)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LauncherPinCard(
    config: GovernorConfig,
    status: LauncherPinStatus,
    isRunning: Boolean,
    availableCpus: List<Int>,
    onUpdate: (Boolean, Set<Int>) -> Unit
) {
    val ext = LocalExtendedColors.current
    val cpus = availableCpus.filter { it in 0..7 }.distinct().sorted()
    val selectedEffective = config.launcherPinCores.filter { it in cpus && it in 0..7 }.toSet()
    EcuCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Bolt,
                contentDescription = stringResource(R.string.launcher_pin_title),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.launcher_pin_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        SettingSwitchRow(
            title = stringResource(R.string.launcher_pin_title),
            explanation = stringResource(R.string.launcher_pin_desc),
            checked = config.launcherPinEnabled,
            onCheckedChange = { enabled -> onUpdate(enabled, config.launcherPinCores) },
            testTag = "switch_launcher_pin"
        )
        if (config.launcherPinEnabled) {
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                cpus.forEach { cpu ->
                    val selected = cpu in config.launcherPinCores
                    FilterChip(
                        selected = selected,
                        onClick = {
                            val next = if (selected) config.launcherPinCores - cpu else config.launcherPinCores + cpu
                            onUpdate(true, next)
                        },
                        label = { Text(stringResource(R.string.launcher_pin_chip_cpu, cpu)) },
                        modifier = Modifier.testTag("chip_launcher_pin_cpu_$cpu")
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            if (isRunning && selectedEffective.isNotEmpty() && status.launcherPackage.isNotBlank()) {
                Text(
                    text = stringResource(R.string.launcher_pin_status_package, status.launcherPackage),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(2.dp))
            }
            val (statusText, statusColor) = when {
                !isRunning -> stringResource(R.string.launcher_pin_status_stopped) to
                    MaterialTheme.colorScheme.onSurfaceVariant
                selectedEffective.isEmpty() -> stringResource(R.string.launcher_pin_status_no_cores) to
                    MaterialTheme.colorScheme.onSurfaceVariant
                status.failure.isNotBlank() -> stringResource(R.string.launcher_pin_status_failed, status.failure) to
                    ext.throttle
                status.active && status.requestedCpus == selectedEffective -> {
                    val actual = status.actualCpuLists
                        .joinToString(" / ") { LauncherPinLogic.formatCpuList(it).ifEmpty { "--" } }
                        .ifEmpty { "--" }
                    stringResource(R.string.launcher_pin_status_active, actual, status.threadCount) to ext.optimal
                }
                else -> stringResource(R.string.launcher_pin_status_waiting) to
                    MaterialTheme.colorScheme.onSurfaceVariant
            }
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = statusColor
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FramePacerCard(
    config: GovernorConfig,
    status: FramePacerStatus,
    isRunning: Boolean,
    onUpdate: (FramePacerLogic.Settings) -> Unit,
    onRestoreNow: () -> Unit
) {
    val ext = LocalExtendedColors.current
    val settings = FramePacerLogic.settingsOf(config)
    var showEnableConfirm by remember { mutableStateOf(false) }

    if (showEnableConfirm) {
        AlertDialog(
            onDismissRequest = { showEnableConfirm = false },
            title = { Text(stringResource(R.string.frame_pacer_confirm_title)) },
            text = { Text(stringResource(R.string.frame_pacer_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showEnableConfirm = false
                        onUpdate(settings.copy(enabled = true))
                    },
                    modifier = Modifier.testTag("confirm_frame_pacer_enable")
                ) {
                    Text(stringResource(R.string.frame_pacer_confirm_enable), color = ext.throttle)
                }
            },
            dismissButton = {
                TextButton(onClick = { showEnableConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    EcuCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Bolt,
                contentDescription = stringResource(R.string.frame_pacer_title),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.frame_pacer_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.frame_pacer_warning),
            style = MaterialTheme.typography.bodySmall,
            color = ext.throttle
        )
        Spacer(modifier = Modifier.height(10.dp))
        SettingSwitchRow(
            title = stringResource(R.string.frame_pacer_enable_title),
            explanation = stringResource(R.string.frame_pacer_enable_desc),
            checked = settings.enabled,
            onCheckedChange = { checked ->
                if (checked && !settings.enabled) showEnableConfirm = true
                else onUpdate(settings.copy(enabled = checked))
            },
            testTag = "switch_frame_pacer"
        )
        if (settings.enabled) {
            Spacer(modifier = Modifier.height(10.dp))
            val helperMode = when {
                !isRunning -> stringResource(R.string.frame_pacer_status_stopped)
                status.helperAvailable -> stringResource(R.string.frame_pacer_mode_helper)
                status.fallbackReason.isNotBlank() -> stringResource(R.string.frame_pacer_mode_fallback)
                else -> stringResource(R.string.frame_pacer_mode_unchecked)
            }
            Text(
                text = stringResource(R.string.frame_pacer_status_mode, helperMode),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (isRunning && !status.helperAvailable && status.fallbackReason.isNotBlank()) {
                Text(
                    text = stringResource(R.string.frame_pacer_status_fallback, status.fallbackReason),
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.throttle
                )
            }
            if (isRunning) {
                Spacer(modifier = Modifier.height(4.dp))
                if (status.activeThreads > 0) {
                    Text(
                        text = stringResource(
                            R.string.frame_pacer_status_active,
                            status.activeThreads,
                            status.activeNames.joinToString(", ")
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.optimal
                    )
                } else {
                    Text(
                        text = stringResource(R.string.frame_pacer_status_active_none),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (status.preferredCores.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            R.string.frame_pacer_status_preferred,
                            status.preferredCores.sorted().joinToString(", ")
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (status.lastAction.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.frame_pacer_status_last_action, status.lastAction),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (status.lastDiagnosis.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.frame_pacer_status_last_diagnosis, status.lastDiagnosis),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (status.lastCause == "NONE") MaterialTheme.colorScheme.onSurfaceVariant else ext.throttle
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onRestoreNow,
                enabled = isRunning,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("btn_frame_pacer_restore_all")
            ) {
                Text(stringResource(R.string.frame_pacer_restore_now))
            }
            Text(
                text = stringResource(R.string.frame_pacer_restore_now_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            Spacer(modifier = Modifier.height(10.dp))

            SettingSwitchRow(
                title = stringResource(R.string.frame_pacer_uclamp_title),
                explanation = stringResource(R.string.frame_pacer_uclamp_desc),
                checked = settings.uclamp,
                onCheckedChange = { onUpdate(settings.copy(uclamp = it)) },
                testTag = "switch_frame_pacer_uclamp"
            )
            if (settings.uclamp) {
                Spacer(modifier = Modifier.height(6.dp))
                SettingSliderRow(
                    title = stringResource(R.string.frame_pacer_uclamp_min_title),
                    valueText = settings.uclampMin.toString(),
                    explanation = stringResource(R.string.frame_pacer_uclamp_min_desc),
                    value = settings.uclampMin.toFloat(),
                    valueRange = 0f..1024f,
                    steps = 15,
                    onValueChange = { raw ->
                        val v = ((raw / 64f).roundToInt() * 64).coerceIn(0, 1024)
                        if (v != settings.uclampMin) onUpdate(settings.copy(uclampMin = v))
                    },
                    testTag = "slider_frame_pacer_uclamp_min"
                )
            }

            SettingSwitchRow(
                title = stringResource(R.string.frame_pacer_affinity_title),
                explanation = stringResource(R.string.frame_pacer_affinity_desc),
                checked = settings.affinity,
                onCheckedChange = { onUpdate(settings.copy(affinity = it)) },
                testTag = "switch_frame_pacer_affinity"
            )

            SettingSwitchRow(
                title = stringResource(R.string.frame_pacer_verbose_title),
                explanation = stringResource(R.string.frame_pacer_verbose_desc),
                checked = settings.verboseLogging,
                onCheckedChange = { onUpdate(settings.copy(verboseLogging = it)) },
                testTag = "switch_frame_pacer_verbose"
            )

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            Spacer(modifier = Modifier.height(10.dp))

            SettingSliderRow(
                title = stringResource(R.string.frame_pacer_nice_title),
                valueText = settings.nice.toString(),
                explanation = stringResource(R.string.frame_pacer_nice_desc),
                value = settings.nice.toFloat(),
                valueRange = -10f..-1f,
                steps = 8,
                onValueChange = { raw ->
                    val floor = FramePacerLogic.clampNiceFloor(settings.niceFloor)
                    val v = raw.roundToInt().coerceIn(floor, -1)
                    if (v != settings.nice) onUpdate(settings.copy(nice = v))
                },
                testTag = "slider_frame_pacer_nice"
            )
            SettingSliderRow(
                title = stringResource(R.string.frame_pacer_nice_floor_title),
                valueText = settings.niceFloor.toString(),
                explanation = stringResource(R.string.frame_pacer_nice_floor_desc),
                value = settings.niceFloor.toFloat(),
                valueRange = -10f..-1f,
                steps = 8,
                onValueChange = { raw ->
                    val floor = raw.roundToInt().coerceIn(-10, -1)
                    val nice = maxOf(settings.nice, floor)
                    if (floor != settings.niceFloor) onUpdate(settings.copy(niceFloor = floor, nice = nice))
                },
                testTag = "slider_frame_pacer_nice_floor"
            )
            SettingSliderRow(
                title = stringResource(R.string.frame_pacer_step_title),
                valueText = settings.niceStep.toString(),
                explanation = stringResource(R.string.frame_pacer_step_desc),
                value = settings.niceStep.toFloat(),
                valueRange = 1f..4f,
                steps = 2,
                onValueChange = { raw ->
                    val v = raw.roundToInt().coerceIn(1, 4)
                    if (v != settings.niceStep) onUpdate(settings.copy(niceStep = v))
                },
                testTag = "slider_frame_pacer_step"
            )
            SettingSliderRow(
                title = stringResource(R.string.frame_pacer_max_threads_title),
                valueText = settings.maxThreads.toString(),
                explanation = stringResource(R.string.frame_pacer_max_threads_desc),
                value = settings.maxThreads.toFloat(),
                valueRange = 1f..16f,
                steps = 14,
                onValueChange = { raw ->
                    val v = raw.roundToInt().coerceIn(1, 16)
                    if (v != settings.maxThreads) onUpdate(settings.copy(maxThreads = v))
                },
                testTag = "slider_frame_pacer_max_threads"
            )
            SettingSliderRow(
                title = stringResource(R.string.frame_pacer_hold_title),
                valueText = "${settings.holdMs} ms",
                explanation = stringResource(R.string.frame_pacer_hold_desc),
                value = settings.holdMs.toFloat().coerceIn(100f, 3000f),
                valueRange = 100f..3000f,
                steps = 28,
                onValueChange = { raw ->
                    val v = ((raw / 100f).roundToInt() * 100).coerceIn(100, 3000).toLong()
                    if (v != settings.holdMs) onUpdate(settings.copy(holdMs = v))
                },
                testTag = "slider_frame_pacer_hold"
            )
            SettingSliderRow(
                title = stringResource(R.string.frame_pacer_decay_title),
                valueText = "${settings.decayMs} ms",
                explanation = stringResource(R.string.frame_pacer_decay_desc),
                value = settings.decayMs.toFloat().coerceIn(100f, 5000f),
                valueRange = 100f..5000f,
                steps = 48,
                onValueChange = { raw ->
                    val v = ((raw / 100f).roundToInt() * 100).coerceIn(100, 5000).toLong()
                    if (v != settings.decayMs) onUpdate(settings.copy(decayMs = v))
                },
                testTag = "slider_frame_pacer_decay"
            )
            SettingSliderRow(
                title = stringResource(R.string.frame_pacer_cooldown_title),
                valueText = "${settings.cooldownMs} ms",
                explanation = stringResource(R.string.frame_pacer_cooldown_desc),
                value = settings.cooldownMs.toFloat().coerceIn(0f, 2000f),
                valueRange = 0f..2000f,
                steps = 19,
                onValueChange = { raw ->
                    val v = ((raw / 100f).roundToInt() * 100).coerceIn(0, 2000).toLong()
                    if (v != settings.cooldownMs) onUpdate(settings.copy(cooldownMs = v))
                },
                testTag = "slider_frame_pacer_cooldown"
            )
            SettingSliderRow(
                title = stringResource(R.string.frame_pacer_duty_title),
                valueText = "${settings.dutyPct}%",
                explanation = stringResource(R.string.frame_pacer_duty_desc),
                value = settings.dutyPct.toFloat(),
                valueRange = 10f..100f,
                steps = 8,
                onValueChange = { raw ->
                    val v = ((raw / 10f).roundToInt() * 10).coerceIn(10, 100)
                    if (v != settings.dutyPct) onUpdate(settings.copy(dutyPct = v))
                },
                testTag = "slider_frame_pacer_duty"
            )
        }
    }
}

private fun formatMinutesEta(totalMin: Int): String {
    if (totalMin < 0) return "--"
    val h = totalMin / 60
    val m = totalMin % 60
    return if (h > 0) "${h}h ${m}m" else "${m}m"
}

@Composable
private fun BatteryCard(
    batt: BatteryEstimatorUiSnapshot,
    config: GovernorConfig,
    telemetryFlow: kotlinx.coroutines.flow.StateFlow<com.example.model.TelemetryState>? = null,
    onToggleEstimation: (Boolean) -> Unit,
    onEditDesignOverride: () -> Unit,
    onResetBatteryEstimate: () -> Unit
) {
    val ext = LocalExtendedColors.current
    val stateAccent = when (batt.batteryState) {
        BatteryState.CHARGING, BatteryState.FULL_PLUGGED -> ext.optimal
        BatteryState.DISCHARGING -> MaterialTheme.colorScheme.primary
        BatteryState.UNKNOWN -> MaterialTheme.colorScheme.outline
    }
    val stateLabel = when (batt.batteryState) {
        BatteryState.CHARGING -> stringResource(R.string.batt_state_charging)
        BatteryState.FULL_PLUGGED -> stringResource(R.string.batt_state_plugged_full)
        BatteryState.DISCHARGING -> stringResource(R.string.batt_state_discharging)
        BatteryState.UNKNOWN -> stringResource(R.string.batt_state_idle)
    }
    val pctLabel = if (batt.batteryPct in 0..100) "${batt.batteryPct}%" else "--%"

    EcuCard(accentBorder = stateAccent) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.BatteryChargingFull,
                    contentDescription = stringResource(R.string.batt_estimator_cd),
                    tint = stateAccent,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.batt_header),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            StatusPill(
                label = "$pctLabel • $stateLabel",
                color = stateAccent,
                containerColor = stateAccent.copy(alpha = 0.16f)
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        val capText = if (batt.combinedCapacityMah > 0f) {
            "${batt.combinedCapacityMah.roundToInt()} mAh"
        } else "--"
        val whText = if (batt.combinedCapacityWh > 0f) {
            "${"%.1f".format(Locale.US, batt.combinedCapacityWh)} Wh"
        } else "--"
        val sohText = if (batt.sohPct > 0f) {
            "${"%.1f".format(Locale.US, batt.sohPct)}%"
        } else "--"
        val sohColor = when {
            batt.sohPct <= 0f -> MaterialTheme.colorScheme.onSurfaceVariant
            batt.sohPct >= 85f -> ext.optimal
            batt.sohPct >= 75f -> ext.warning
            else -> ext.throttle
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            MetricStatBlock(
                label = stringResource(R.string.batt_stat_est_cap),
                value = capText,
                modifier = Modifier.weight(1.1f)
            )
            MetricStatBlock(
                label = stringResource(R.string.batt_stat_energy),
                value = whText,
                modifier = Modifier.weight(0.8f)
            )
            MetricStatBlock(
                label = stringResource(R.string.energy_stat_confidence),
                value = if (batt.totalValidSegments > 0) "${batt.confidencePct}%" else "--",
                valueColor = if (batt.confidencePct >= 50) ext.optimal else ext.warning,
                modifier = Modifier.weight(0.8f)
            )
            MetricStatBlock(
                label = stringResource(R.string.batt_stat_soh),
                value = sohText,
                valueColor = sohColor,
                modifier = Modifier.weight(0.75f)
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (batt.totalValidSegments == 0) {
            val dirWord = if (batt.activeSegmentState == BatteryState.CHARGING || batt.batteryState == BatteryState.CHARGING) {
                stringResource(R.string.batt_dir_charge)
            } else {
                stringResource(R.string.batt_dir_discharge)
            }
            val progressNote = if (batt.activeSegmentDeltaPct > 0) {
                stringResource(R.string.batt_collecting_progress, batt.activeSegmentDeltaPct, batt.neededPctToEstimate)
            } else {
                ""
            }
            Text(
                text = stringResource(R.string.batt_collecting_info, batt.neededPctToEstimate, dirWord, progressNote),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            val disText = if (batt.dischargeSegmentCount > 0) {
                stringResource(R.string.batt_seg_item, batt.dischargeCapacityMah.roundToInt(), batt.dischargeSegmentCount)
            } else "--"
            val chgText = if (batt.chargeSegmentCount > 0) {
                stringResource(R.string.batt_seg_item, batt.chargeCapacityMah.roundToInt(), batt.chargeSegmentCount)
            } else "--"
            Text(
                text = stringResource(R.string.batt_est_summary, disText, chgText),
                style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = MaterialTheme.colorScheme.onSurface
            )
            if (batt.hasDirectionDisagreement) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.batt_disagree_note, batt.directionDisagreementPct.roundToInt()),
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.warning
                )
            }
            Text(
                text = stringResource(R.string.batt_net_current_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (batt.chargeCounterEstimateMah > 0f) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(
                    R.string.batt_gauge_opinion,
                    batt.chargeCounterEstimateMah.roundToInt(),
                    batt.chargeCounterMah.roundToInt(),
                    pctLabel
                ),
                style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
        Spacer(modifier = Modifier.height(10.dp))

        val livePwrText = when (batt.batteryState) {
            BatteryState.CHARGING -> stringResource(R.string.batt_live_in, "%.2f".format(Locale.US, batt.livePowerInWatts))
            BatteryState.FULL_PLUGGED -> stringResource(R.string.monitor_plug_val)
            BatteryState.DISCHARGING -> stringResource(R.string.batt_live_out, "%.2f".format(Locale.US, batt.livePowerOutWatts))
            BatteryState.UNKNOWN -> "--"
        }
        val remWhText = if (batt.remainingWh > 0f) "${"%.1f".format(Locale.US, batt.remainingWh)} Wh" else "--"
        val etaText = when {
            batt.batteryState == BatteryState.CHARGING && batt.timeToFullMin >= 0 ->
                stringResource(R.string.batt_eta_full, formatMinutesEta(batt.timeToFullMin))
            batt.batteryState == BatteryState.DISCHARGING && batt.timeRemainingMin >= 0 ->
                stringResource(R.string.batt_eta_left, formatMinutesEta(batt.timeRemainingMin))
            else -> "--"
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            MetricStatBlock(label = stringResource(R.string.batt_stat_live_power), value = livePwrText, modifier = Modifier.weight(1f))
            MetricStatBlock(label = stringResource(R.string.batt_stat_remaining), value = remWhText, modifier = Modifier.weight(0.8f))
            MetricStatBlock(label = stringResource(R.string.batt_stat_est_time), value = etaText, modifier = Modifier.weight(0.95f))
        }

        Spacer(modifier = Modifier.height(8.dp))
        val designStr = when {
            config.batteryDesignCapacityOverrideMah > 0 ->
                stringResource(R.string.batt_design_manual, config.batteryDesignCapacityOverrideMah)
            batt.designCapacityMah > 0 -> "${batt.designCapacityMah} mAh"
            batt.sysfsDesignCapacityMah > 0 ->
                stringResource(R.string.batt_design_wrong, batt.sysfsDesignCapacityMah)
            else -> "--"
        }
        val cyclesStr = if (batt.cycleCount >= 0) "${batt.cycleCount}" else "--"
        val tempStr = if (batt.batteryTempC != 0f) "${"%.1f".format(Locale.US, batt.batteryTempC)}°C" else "--"
        val voltStr = if (batt.batteryVoltageMv > 0f) "${"%.2f".format(Locale.US, batt.batteryVoltageMv / 1000f)}V" else "--"
        val kernelFullNote = if (batt.sysfsFullCapacityMah > 0) stringResource(R.string.batt_kernel_full, batt.sysfsFullCapacityMah) else ""
        val healthLabel = if (batt.batteryHealthLabel == "n/a") stringResource(R.string.common_na) else batt.batteryHealthLabel
        Text(
            text = stringResource(R.string.batt_design_cycles, designStr, kernelFullNote, cyclesStr),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = stringResource(R.string.batt_temp_volt_health, tempStr, voltStr, healthLabel),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (telemetryFlow != null) {
            BatteryTruthLine(telemetryFlow)
        }

        Spacer(modifier = Modifier.height(6.dp))
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                text = stringResource(
                    R.string.batt_session_line,
                    String.format(Locale.US, "%.2f", batt.sessionWhOut),
                    String.format(Locale.US, "%.0f", batt.sessionMahOut),
                    String.format(Locale.US, "%.2f", batt.sessionWhIn),
                    String.format(Locale.US, "%.0f", batt.sessionMahIn)
                ),
                style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(
                    R.string.batt_lifetime_line,
                    String.format(Locale.US, "%.1f", batt.lifetimeWhOut),
                    String.format(Locale.US, "%.0f", batt.lifetimeMahOut),
                    String.format(Locale.US, "%.1f", batt.lifetimeWhIn),
                    String.format(Locale.US, "%.0f", batt.lifetimeMahIn)
                ),
                style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (batt.chargeBandLifetimeSec.any { it >= 1f }) {
            Spacer(modifier = Modifier.height(8.dp))
            val bandLabels = listOf("<5 W", "5-10 W", "10-15 W", "15-20 W", "20-25 W", "25+ W")
            fun bandText(secs: List<Float>): String =
                secs.indices.filter { secs[it] >= 1f && it < bandLabels.size }
                    .joinToString("  •  ") { "${bandLabels[it]} ${formatChargeBandTime(secs[it])}" }
                    .ifEmpty { "--" }
            Text(
                text = stringResource(R.string.batt_chg_bands_title),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text(
                    text = stringResource(R.string.batt_chg_bands_session, bandText(batt.chargeBandSessionSec)),
                    style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.batt_chg_bands_lifetime, bandText(batt.chargeBandLifetimeSec)),
                    style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            val peakVoltText = if (batt.peakChargeVoltageMv > 0f) {
                String.format(Locale.US, "%.2f V", batt.peakChargeVoltageMv / 1000f)
            } else "--"
            val trustText = if (batt.chargeTrustPct >= 0) "${batt.chargeTrustPct}%" else "--"
            Text(
                text = stringResource(R.string.batt_chg_peak_trust, peakVoltText, trustText),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (batt.recentSegments.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.batt_recent_segments, batt.recentSegments.size),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                batt.recentSegments.take(4).forEach { seg ->
                    val dirTag = if (seg.direction == BatteryState.DISCHARGING) {
                        stringResource(R.string.batt_seg_dir_disch)
                    } else {
                        stringResource(R.string.batt_seg_dir_chg)
                    }
                    val durMin = (seg.durationMs / 60_000L).coerceAtLeast(1L).toInt()
                    Text(
                        text = stringResource(
                            R.string.batt_seg_line,
                            dirTag,
                            seg.startPct,
                            seg.endPct,
                            durMin,
                            String.format(Locale.US, "%.0f", seg.estCapacityMah),
                            String.format(Locale.US, "%.1f", seg.estCapacityWh)
                        ),
                        style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (seg.direction == BatteryState.CHARGING && seg.avgWatts > 0f) {
                        Text(
                            text = stringResource(
                                R.string.batt_seg_chg_extra,
                                String.format(Locale.US, "%.1f", seg.avgWatts),
                                String.format(Locale.US, "%.2f", seg.peakVoltageMv / 1000f)
                            ),
                            style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
        Spacer(modifier = Modifier.height(10.dp))

        SettingSwitchRow(
            title = stringResource(R.string.batt_est_switch_title),
            explanation = stringResource(R.string.batt_est_switch_desc),
            checked = config.batteryEstimationEnabled,
            onCheckedChange = onToggleEstimation,
            testTag = "switch_battery_estimation"
        )

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = onEditDesignOverride,
                modifier = Modifier
                    .weight(1f)
                    .testTag("btn_edit_design_capacity")
            ) {
                Text(
                    text = if (config.batteryDesignCapacityOverrideMah > 0) {
                        stringResource(R.string.batt_design_btn_set, config.batteryDesignCapacityOverrideMah)
                    } else {
                        stringResource(R.string.batt_design_btn_auto)
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            OutlinedButton(
                onClick = onResetBatteryEstimate,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = ext.throttle),
                modifier = Modifier
                    .weight(1f)
                    .testTag("btn_reset_battery_estimate")
            ) {
                Icon(Icons.Filled.DeleteForever, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(stringResource(R.string.batt_reset_est_btn), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun MetricStatBlock(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                text = value,
                style = MonoMetricStyle.copy(
                    fontSize = MaterialTheme.typography.titleMedium.fontSize,
                    fontWeight = FontWeight.Bold
                ),
                color = valueColor
            )
        }
    }
}

@Composable
private fun ComponentPowerCard(
    comp: ComponentPowerSummary,
    minConfidencePct: Int
) {
    val ext = LocalExtendedColors.current
    val primary = MaterialTheme.colorScheme.primary
    val accent = if (comp.componentId == "gpu") ext.gpuAccent else primary
    val confident = comp.liveConfidencePct >= minConfidencePct

    EcuCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = comp.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                val liveLine = if (comp.liveFreqMhz > 0) {
                    stringResource(
                        R.string.comp_live_line,
                        comp.liveFreqMhz,
                        comp.liveUtilPct.roundToInt(),
                        comp.livePredictedMw.roundToInt()
                    )
                } else {
                    stringResource(R.string.comp_idle_sampling)
                }
                Text(
                    text = liveLine,
                    style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelMedium.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            StatusPill(
                label = stringResource(R.string.comp_conf_pill, comp.liveConfidencePct.roundToInt()),
                color = if (confident) ext.optimal else MaterialTheme.colorScheme.onSurfaceVariant,
                containerColor = if (confident) ext.optimalContainer else MaterialTheme.colorScheme.surfaceVariant
            )
        }

        if (comp.curvePoints.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                PowerCurveChart(
                    points = comp.curvePoints,
                    minConfidencePct = minConfidencePct,
                    accentColor = accent,
                    gridColor = ext.chartGrid
                )
                Spacer(modifier = Modifier.height(8.dp))
                comp.curvePoints.forEach { pt ->
                    val rowAlpha = if (pt.confidencePct >= minConfidencePct) 1f else 0.52f
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(rowAlpha)
                            .padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${pt.freqMhz} MHz",
                            style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "${pt.predictedMw.roundToInt()} mW",
                            style = MonoMetricStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = accent
                        )
                        Text(
                            text = "${pt.confidencePct.roundToInt()}% (${pluralStringResource(R.plurals.plural_samples, pt.samples.toInt(), pt.samples.toInt())})",
                            style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PowerCurveChart(
    points: List<ComponentFreqCurvePoint>,
    minConfidencePct: Int,
    accentColor: Color,
    gridColor: Color
) {
    if (points.size < 2) return
    val maxMw = (points.maxOfOrNull { it.predictedMw } ?: 1000f).coerceAtLeast(300f)

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(92.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 10.dp, vertical = 10.dp)
    ) {
        for (frac in listOf(0.25f, 0.5f, 0.75f)) {
            val y = size.height * frac
            drawLine(
                color = gridColor.copy(alpha = 0.55f),
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 1f
            )
        }
        val stepX = size.width / (points.size - 1).coerceAtLeast(1)
        val path = Path()
        points.forEachIndexed { idx, pt ->
            val x = idx * stepX
            val y = size.height * (1f - (pt.predictedMw / maxMw).coerceIn(0f, 1f))
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path = path,
            color = accentColor.copy(alpha = 0.7f),
            style = Stroke(width = 3f, cap = StrokeCap.Round)
        )
        points.forEachIndexed { idx, pt ->
            val x = idx * stepX
            val y = size.height * (1f - (pt.predictedMw / maxMw).coerceIn(0f, 1f))
            val dotAlpha = if (pt.confidencePct >= minConfidencePct) 1f else 0.35f
            drawCircle(
                color = accentColor.copy(alpha = dotAlpha),
                radius = if (pt.confidencePct >= minConfidencePct) 5.5f else 4f,
                center = Offset(x, y)
            )
        }
    }
}



// v6.1.8: narrow battery-truth projection so unrelated telemetry ticks skip this block.
private data class BatteryTruthLive(
    val truePctNonNeg: Boolean,
    val truePctInt: Int,
    val headMode: Int,
    val headInt: Int,
    val chemistry: String,
    val resistanceInt: Int,
    val sagInt: Int,
    val confidencePct: Int,
    val calChargeDone: Boolean,
    val calDischargeDone: Boolean,
    val fullChargeMvInt: Int,
    val hasFullChargeMah: Boolean,
    val fullChargeMahInt: Int,
    val calRunningCharge: Boolean,
    val calChargeRunPct: Int,
    val calDischargeSteps: Int
)

private fun com.example.model.TelemetryState.toBatteryTruthLive(): BatteryTruthLive {
    val head = trueHeadroomPct
    return BatteryTruthLive(
        truePctNonNeg = truePct >= 0f,
        truePctInt = truePct.roundToInt(),
        headMode = when {
            head >= 3f -> 1
            head <= -3f -> -1
            else -> 0
        },
        headInt = head.roundToInt(),
        chemistry = batteryChemistry,
        resistanceInt = batteryResistanceMohm.roundToInt(),
        sagInt = batterySagMv.roundToInt(),
        confidencePct = truthConfidencePct,
        calChargeDone = calChargeDone,
        calDischargeDone = calDischargeDone,
        fullChargeMvInt = fullChargeMv.roundToInt(),
        hasFullChargeMah = fullChargeMah > 0f,
        fullChargeMahInt = fullChargeMah.roundToInt(),
        calRunningCharge = calRunning == "charge",
        calChargeRunPct = calChargeRunPct.coerceAtLeast(0),
        calDischargeSteps = calDischargeSteps
    )
}

/** v3.1.0: real battery level graded from voltage and current behaviour (own composable so only this line redraws). */
@Composable
private fun BatteryTruthLine(telemetryFlow: kotlinx.coroutines.flow.StateFlow<com.example.model.TelemetryState>) {
    val live by remember(telemetryFlow) {
        telemetryFlow.map { it.toBatteryTruthLive() }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = telemetryFlow.value.toBatteryTruthLive())
    val ext = LocalExtendedColors.current
    val line1 = if (live.truePctNonNeg) {
        val tag = when (live.headMode) {
            1 -> stringResource(R.string.batt_truth_headroom, live.headInt)
            -1 -> stringResource(R.string.batt_truth_below, live.headInt)
            else -> stringResource(R.string.batt_truth_matches)
        }
        stringResource(R.string.batt_truth_real_level, live.truePctInt, tag)
    } else {
        stringResource(R.string.batt_truth_grading)
    }
    Text(
        text = line1,
        style = MaterialTheme.typography.bodySmall,
        color = if (live.truePctNonNeg && live.headMode == 1) ext.optimal else MaterialTheme.colorScheme.onSurfaceVariant
    )
    Text(
        text = stringResource(
            R.string.batt_truth_diag,
            live.chemistry,
            live.resistanceInt,
            live.sagInt,
            live.confidencePct
        ),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    val calText = when {
        live.calChargeDone && live.calDischargeDone -> {
            val mahSuffix = if (live.hasFullChargeMah) {
                stringResource(R.string.batt_truth_cal_charged_mah, live.fullChargeMahInt)
            } else ""
            stringResource(R.string.batt_truth_cal_both, live.fullChargeMvInt, mahSuffix)
        }
        live.calRunningCharge -> stringResource(R.string.batt_truth_cal_running_chg, live.calChargeRunPct)
        live.calChargeDone -> stringResource(R.string.batt_truth_cal_chg_done, live.fullChargeMvInt, live.calDischargeSteps)
        live.calDischargeDone -> stringResource(R.string.batt_truth_cal_disch_done)
        live.calDischargeSteps > 0 -> stringResource(R.string.batt_truth_cal_running_disch, live.calDischargeSteps)
        else -> stringResource(R.string.batt_truth_cal_none)
    }
    Text(
        text = calText,
        style = MaterialTheme.typography.labelSmall,
        color = if (live.calChargeDone && live.calDischargeDone) ext.optimal else MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/** Compact duration for the charge-power-band lines: 45s, 12m, 1h 05m. */
private fun formatChargeBandTime(sec: Float): String {
    val total = sec.toInt().coerceAtLeast(0)
    return when {
        total < 60 -> "${total}s"
        total < 3600 -> "${total / 60}m"
        else -> String.format(Locale.US, "%dh %02dm", total / 3600, (total % 3600) / 60)
    }
}
