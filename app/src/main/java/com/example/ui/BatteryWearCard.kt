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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatterySaver
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.governor.BatteryEstimatorUiSnapshot
import com.example.governor.BatteryWearMath
import com.example.governor.WearCause
import com.example.governor.WearConfidence
import com.example.governor.WearConstants
import com.example.governor.WearDailyBucket
import com.example.governor.WearGrade
import com.example.governor.WearReport
import com.example.governor.WhatIfInputs
import com.example.ui.components.EcuCard
import com.example.ui.components.SettingSwitchRow
import com.example.ui.components.StatusPill
import com.example.ui.theme.LocalExtendedColors
import com.example.ui.theme.MonoMetricStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Battery wear estimate card placed in the Energy screen's battery section right below
 * [BatteryOverview], so battery health, wear drivers, and the "What if" habit simulator
 * sit together on the same tab.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BatteryWearCard(
    buckets: List<WearDailyBucket>,
    batt: BatteryEstimatorUiSnapshot,
    nowMs: Long,
    onResetWearData: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val ext = LocalExtendedColors.current

    var selectedTab by rememberSaveable { mutableIntStateOf(0) } // 0 = Your wear, 1 = What if
    var windowDays by rememberSaveable { mutableIntStateOf(7) } // 1, 7, 30
    var showInfoDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }

    val report = remember(buckets, windowDays, nowMs / 60_000L, batt.sohPct, batt.cycleCount) {
        BatteryWearMath.buildReport(
            buckets = buckets,
            windowDays = windowDays,
            nowMs = nowMs,
            currentSohPct = batt.sohPct,
            cycleCount = batt.cycleCount
        )
    }

    if (showInfoDialog) {
        AlertDialog(
            onDismissRequest = { showInfoDialog = false },
            title = { Text(stringResource(R.string.bw_info_title)) },
            text = { Text(stringResource(R.string.bw_info_body)) },
            confirmButton = {
                TextButton(onClick = { showInfoDialog = false }) {
                    Text(stringResource(R.string.common_ok))
                }
            }
        )
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.bw_reset_title)) },
            text = { Text(stringResource(R.string.bw_reset_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        onResetWearData()
                        Toast.makeText(
                            context,
                            context.getString(R.string.bw_reset_toast),
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    modifier = Modifier.testTag("confirm_reset_wear_data")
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

    val accent = when {
        selectedTab == 0 && report.collecting -> MaterialTheme.colorScheme.outline
        selectedTab == 0 -> gradeColor(report.grade)
        else -> MaterialTheme.colorScheme.primary
    }

    EcuCard(modifier = modifier, accentBorder = accent) {
        // Header row with Estimate badge & info button
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(
                    imageVector = Icons.Filled.BatterySaver,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column {
                    Text(
                        text = stringResource(R.string.bw_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.bw_subtitle_estimate),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusPill(
                    label = stringResource(R.string.bw_estimate_badge),
                    color = MaterialTheme.colorScheme.primary,
                    containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                )
                IconButton(
                    onClick = { showInfoDialog = true },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = stringResource(R.string.bw_info_cd),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Top mode selector: Your wear | What if
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = selectedTab == 0,
                onClick = { selectedTab = 0 },
                label = { Text(stringResource(R.string.bw_tab_yours)) },
                modifier = Modifier.testTag("bw_tab_yours")
            )
            FilterChip(
                selected = selectedTab == 1,
                onClick = { selectedTab = 1 },
                label = { Text(stringResource(R.string.bw_tab_what_if)) },
                modifier = Modifier.testTag("bw_tab_what_if")
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (selectedTab == 0) {
            YourWearTab(
                report = report,
                windowDays = windowDays,
                onSelectWindow = { windowDays = it },
                onRequestReset = { showResetDialog = true }
            )
        } else {
            val capWh = when {
                batt.combinedCapacityWh > 1f -> batt.combinedCapacityWh
                batt.designCapacityMah > 0 -> batt.designCapacityMah * 3.85f / 1000f
                else -> WearConstants.DEFAULT_CAPACITY_WH
            }
            WhatIfTab(
                capacityWh = capWh,
                currentReport = report
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun YourWearTab(
    report: WearReport,
    windowDays: Int,
    onSelectWindow: (Int) -> Unit,
    onRequestReset: () -> Unit
) {
    val ext = LocalExtendedColors.current

    // Time window selector
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        val windows = listOf(
            1 to R.string.bw_range_24h,
            7 to R.string.bw_range_7d,
            30 to R.string.bw_range_30d
        )
        windows.forEach { (days, resId) ->
            FilterChip(
                selected = windowDays == days,
                onClick = { onSelectWindow(days) },
                label = { Text(stringResource(resId)) }
            )
        }
    }

    Spacer(modifier = Modifier.height(12.dp))

    if (report.collecting) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.bw_collecting_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(
                        R.string.bw_collecting_desc,
                        String.format(Locale.US, "%.1f", report.observedHours),
                        String.format(Locale.US, "%.0f", WearConstants.MIN_COLLECTING_HOURS)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    val gColor = gradeColor(report.grade)
    val showProjection = report.confidence != WearConfidence.LOW
    val confLabel = when (report.confidence) {
        WearConfidence.LOW -> stringResource(R.string.bw_conf_low)
        WearConfidence.MEDIUM -> stringResource(R.string.bw_conf_med)
        WearConfidence.HIGH -> stringResource(R.string.bw_conf_high)
    }
    val confColor = when (report.confidence) {
        WearConfidence.LOW -> ext.warning
        WearConfidence.MEDIUM -> MaterialTheme.colorScheme.primary
        WearConfidence.HIGH -> ext.optimal
    }

    // Grade & confidence strip
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.bw_monthly_pace, String.format(Locale.US, "%.2f", report.monthlyWearPct)),
                style = MonoMetricStyle.copy(
                    fontSize = MaterialTheme.typography.titleMedium.fontSize,
                    fontWeight = FontWeight.Bold
                ),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = if (showProjection) {
                    stringResource(
                        R.string.bw_observed_meta,
                        String.format(Locale.US, "%.1f", report.observedHours),
                        String.format(Locale.US, "%.1f", report.yearlyWearPct)
                    )
                } else {
                    stringResource(
                        R.string.bw_observed_meta_collecting,
                        String.format(Locale.US, "%.1f", report.observedHours)
                    )
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            StatusPill(
                label = stringResource(R.string.bw_grade_pill, report.grade.name),
                color = gColor,
                containerColor = gColor.copy(alpha = 0.16f)
            )
            Text(
                text = stringResource(R.string.bw_conf_line, confLabel),
                style = MaterialTheme.typography.labelSmall,
                color = confColor
            )
        }
    }

    if (report.gapCount > 0) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(
                R.string.bw_gaps_note,
                report.gapCount,
                String.format(Locale.US, "%.1f", report.gapHours)
            ),
            style = MaterialTheme.typography.labelSmall,
            color = ext.warning
        )
    }

    Spacer(modifier = Modifier.height(10.dp))

    // 3 Stat Tiles
    val monthsText = when {
        !showProjection -> stringResource(R.string.bw_collecting_value)
        report.monthsTo80Reached -> stringResource(R.string.bw_months_reached)
        report.monthsTo80Capped60Plus -> stringResource(R.string.bw_months_60_plus)
        else -> stringResource(R.string.bw_months_val, report.monthsTo80.roundToInt())
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        WearStatBox(
            label = stringResource(R.string.bw_stat_efc_day),
            value = String.format(Locale.US, "%.2f", report.efcPerDay),
            secondary = stringResource(
                R.string.bw_stat_efc_soc,
                String.format(Locale.US, "%.2f", report.socEfcPerDay)
            ),
            modifier = Modifier.weight(1f)
        )
        WearStatBox(
            label = stringResource(R.string.bw_stat_to_80),
            value = monthsText,
            modifier = Modifier.weight(1f)
        )
        WearStatBox(
            label = stringResource(R.string.bw_stat_avg_temp),
            value = if (report.avgTempC > 0f) "${"%.1f".format(Locale.US, report.avgTempC)}°C" else "--",
            modifier = Modifier.weight(1f)
        )
    }

    val maxEfc = maxOf(report.efcPerDay, report.socEfcPerDay)
    val efcDiffPct = if (maxEfc > 0.001f) {
        abs(report.efcPerDay - report.socEfcPerDay) / maxEfc * 100f
    } else {
        0f
    }
    if (efcDiffPct > (WearConstants.EFC_DIFF_NOTE_RATIO * 100f).toFloat()) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.bw_efc_diff_note, efcDiffPct.roundToInt()),
            style = MaterialTheme.typography.labelSmall,
            color = ext.warning
        )
    }

    if (showProjection) {
        Text(
            text = stringResource(
                if (report.sohKnown) R.string.bw_proj_from_soh else R.string.bw_proj_from_100
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp)
        )
    }

    Spacer(modifier = Modifier.height(12.dp))
    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
    Spacer(modifier = Modifier.height(12.dp))

    // Breakdown bar list
    Text(
        text = stringResource(R.string.bw_causes_title),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface
    )
    Spacer(modifier = Modifier.height(8.dp))

    val maxShare = (report.rankedCauses.maxOfOrNull { it.sharePct } ?: 100f).coerceAtLeast(1f)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        report.rankedCauses.forEach { item ->
            val barColor = if (item.cause == WearCause.BASELINE) {
                MaterialTheme.colorScheme.primary
            } else if (item.sharePct >= 20f) {
                ext.throttle
            } else {
                ext.warning
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = causeTitle(item.cause),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${item.sharePct.roundToInt()}%  (${String.format(Locale.US, "%.3f", item.wearPct)}%)",
                        style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = causeOneLiner(item.cause),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth((item.sharePct / maxShare).coerceIn(0.02f, 1f))
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(barColor)
                    )
                }
            }
        }
    }

    // Dynamic actionable tips
    if (report.tips.isNotEmpty()) {
        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.bw_tips_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            report.tips.forEach { tip ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = tipText(tip.cause),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(
                            R.string.bw_tip_save,
                            String.format(Locale.US, "%.2f", tip.estMonthlySavePct)
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = ext.optimal
                    )
                }
            }
        }
    }

    // Calibration sanity check when measured SoH and cycle count are both known
    report.calibration?.let { cal ->
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = stringResource(
                R.string.bw_cal_line,
                String.format(Locale.US, "%.1f", cal.measuredWearPct),
                cal.cycleCount,
                String.format(Locale.US, "%.1f", cal.expectedBaselineWearPct)
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Spacer(modifier = Modifier.height(10.dp))
    Text(
        text = stringResource(R.string.bw_disclaimer),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    TextButton(
        onClick = onRequestReset,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("btn_reset_wear_data")
    ) {
        Icon(
            Icons.Filled.DeleteForever,
            contentDescription = null,
            tint = ext.throttle,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(stringResource(R.string.bw_reset_btn), color = ext.throttle)
    }
}

@Composable
private fun WhatIfTab(
    capacityWh: Float,
    currentReport: WearReport
) {
    val ext = LocalExtendedColors.current

    var chargeLimitPct by rememberSaveable { mutableIntStateOf(85) }
    var chargeWatts by rememberSaveable { mutableFloatStateOf(18f) }
    var typicalTempC by rememberSaveable { mutableFloatStateOf(32f) }
    var dailyEfc by rememberSaveable { mutableFloatStateOf(1.0f) }
    var pluggedOvernight by rememberSaveable { mutableStateOf(false) }

    val sim = remember(chargeLimitPct, chargeWatts, typicalTempC, dailyEfc, pluggedOvernight, capacityWh, currentReport) {
        BatteryWearMath.simulateWhatIf(
            inputs = WhatIfInputs(
                chargeLimitPct = chargeLimitPct,
                chargeWatts = chargeWatts,
                typicalTempC = typicalTempC,
                dailyEfc = dailyEfc,
                pluggedOvernight = pluggedOvernight,
                capacityWh = capacityWh
            ),
            currentReport = currentReport
        )
    }

    val gColor = gradeColor(sim.grade)
    val simMonthsText = when {
        sim.monthsTo80Reached -> stringResource(R.string.bw_months_reached)
        sim.monthsTo80Capped60Plus -> stringResource(R.string.bw_months_60_plus)
        else -> stringResource(R.string.bw_months_val, sim.monthsTo80.roundToInt())
    }

    // Live simulation summary box
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.bw_monthly_pace, String.format(Locale.US, "%.2f", sim.monthlyWearPct)),
                        style = MonoMetricStyle.copy(
                            fontSize = MaterialTheme.typography.titleMedium.fontSize,
                            fontWeight = FontWeight.Bold
                        ),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(
                            R.string.bw_whatif_summary_sub,
                            String.format(Locale.US, "%.1f", sim.yearlyWearPct),
                            simMonthsText
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusPill(
                    label = stringResource(R.string.bw_grade_pill, sim.grade.name),
                    color = gColor,
                    containerColor = gColor.copy(alpha = 0.16f)
                )
            }

            val deltaM = sim.deltaMonthlyPctVsCurrent
            if (deltaM != null) {
                val saves = deltaM < -0.02f
                val worse = deltaM > 0.02f
                val deltaColor = when {
                    saves -> ext.optimal
                    worse -> ext.throttle
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                val diffText = when {
                    saves -> stringResource(
                        R.string.bw_whatif_better,
                        String.format(Locale.US, "%.2f", abs(deltaM))
                    )
                    worse -> stringResource(
                        R.string.bw_whatif_worse,
                        String.format(Locale.US, "%.2f", deltaM)
                    )
                    else -> stringResource(R.string.bw_whatif_same)
                }
                Text(
                    text = diffText,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = deltaColor
                )
            } else {
                Text(
                    text = stringResource(R.string.bw_whatif_no_baseline),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    Spacer(modifier = Modifier.height(12.dp))

    // Sliders
    WhatIfSlider(
        label = stringResource(R.string.bw_whatif_limit),
        valueText = "$chargeLimitPct%",
        value = chargeLimitPct.toFloat(),
        range = 60f..100f,
        steps = 7,
        onValueChange = { chargeLimitPct = ((it / 5f).roundToInt() * 5).coerceIn(60, 100) }
    )
    WhatIfSlider(
        label = stringResource(R.string.bw_whatif_speed),
        valueText = "${chargeWatts.roundToInt()} W",
        value = chargeWatts,
        range = 5f..45f,
        steps = 7,
        onValueChange = { chargeWatts = ((it / 5f).roundToInt() * 5f).coerceIn(5f, 45f) }
    )
    WhatIfSlider(
        label = stringResource(R.string.bw_whatif_temp),
        valueText = "${typicalTempC.roundToInt()} °C",
        value = typicalTempC,
        range = 20f..45f,
        steps = 24,
        onValueChange = { typicalTempC = it.roundToInt().toFloat().coerceIn(20f, 45f) }
    )
    WhatIfSlider(
        label = stringResource(R.string.bw_whatif_cycles),
        valueText = String.format(Locale.US, "%.2f / day", dailyEfc),
        value = dailyEfc,
        range = 0.25f..3.0f,
        steps = 10,
        onValueChange = { dailyEfc = ((it * 4f).roundToInt() / 4f).coerceIn(0.25f, 3.0f) }
    )

    Spacer(modifier = Modifier.height(6.dp))
    SettingSwitchRow(
        title = stringResource(R.string.bw_whatif_overnight),
        explanation = stringResource(R.string.bw_whatif_overnight_desc),
        checked = pluggedOvernight,
        onCheckedChange = { pluggedOvernight = it },
        testTag = "bw_whatif_overnight_switch"
    )
}

@Composable
private fun WhatIfSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = valueText,
                style = MonoMetricStyle.copy(
                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                    fontWeight = FontWeight.SemiBold
                ),
                color = MaterialTheme.colorScheme.primary
            )
        }
        com.example.ui.components.PhoenixExpressiveSlider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            steps = steps
        )
    }
}

@Composable
private fun WearStatBox(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    secondary: String? = null
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(
            text = value,
            style = MonoMetricStyle.copy(
                fontSize = MaterialTheme.typography.titleSmall.fontSize,
                fontWeight = FontWeight.Bold
            ),
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (secondary != null) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = secondary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun gradeColor(grade: WearGrade): Color {
    val ext = LocalExtendedColors.current
    return when (grade) {
        WearGrade.A, WearGrade.B -> ext.optimal
        WearGrade.C -> ext.warning
        WearGrade.D, WearGrade.E -> ext.throttle
    }
}

@Composable
private fun causeTitle(cause: WearCause): String = when (cause) {
    WearCause.BASELINE -> stringResource(R.string.bw_cause_baseline)
    WearCause.HEAT -> stringResource(R.string.bw_cause_heat)
    WearCause.HIGH_SOC -> stringResource(R.string.bw_cause_high_soc)
    WearCause.LOW_SOC -> stringResource(R.string.bw_cause_low_soc)
    WearCause.FAST_CHARGE -> stringResource(R.string.bw_cause_fast_charge)
    WearCause.HOT_CHARGE -> stringResource(R.string.bw_cause_hot_charge)
    WearCause.COLD_CHARGE -> stringResource(R.string.bw_cause_cold_charge)
    WearCause.HEAVY_DRAW -> stringResource(R.string.bw_cause_heavy_draw)
    WearCause.DEEP_CYCLES -> stringResource(R.string.bw_cause_deep_cycles)
}

@Composable
private fun causeOneLiner(cause: WearCause): String = when (cause) {
    WearCause.BASELINE -> stringResource(R.string.bw_cause_baseline_desc)
    WearCause.HEAT -> stringResource(R.string.bw_cause_heat_desc)
    WearCause.HIGH_SOC -> stringResource(R.string.bw_cause_high_soc_desc)
    WearCause.LOW_SOC -> stringResource(R.string.bw_cause_low_soc_desc)
    WearCause.FAST_CHARGE -> stringResource(R.string.bw_cause_fast_charge_desc)
    WearCause.HOT_CHARGE -> stringResource(R.string.bw_cause_hot_charge_desc)
    WearCause.COLD_CHARGE -> stringResource(R.string.bw_cause_cold_charge_desc)
    WearCause.HEAVY_DRAW -> stringResource(R.string.bw_cause_heavy_draw_desc)
    WearCause.DEEP_CYCLES -> stringResource(R.string.bw_cause_deep_cycles_desc)
}

@Composable
private fun tipText(cause: WearCause): String = when (cause) {
    WearCause.BASELINE -> stringResource(R.string.bw_tip_baseline)
    WearCause.HEAT -> stringResource(R.string.bw_tip_heat)
    WearCause.HIGH_SOC -> stringResource(R.string.bw_tip_high_soc)
    WearCause.LOW_SOC -> stringResource(R.string.bw_tip_low_soc)
    WearCause.FAST_CHARGE -> stringResource(R.string.bw_tip_fast_charge)
    WearCause.HOT_CHARGE -> stringResource(R.string.bw_tip_hot_charge)
    WearCause.COLD_CHARGE -> stringResource(R.string.bw_tip_cold_charge)
    WearCause.HEAVY_DRAW -> stringResource(R.string.bw_tip_heavy_draw)
    WearCause.DEEP_CYCLES -> stringResource(R.string.bw_tip_deep_cycles)
}
