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

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.governor.PhoenixBoostStatus
import com.example.model.GovernorConfig
import com.example.ui.components.EcuCard
import com.example.ui.components.SettingSliderRow
import com.example.ui.components.SettingSwitchRow
import java.util.Locale
import kotlin.math.roundToInt

/** v12.0.0: the Phoenix Boost badge, switch, budget and the clocks it has worked out. */
@Composable
fun PhoenixBoostCard(config: GovernorConfig, onSet: (Boolean, Float) -> Unit, onSetAppFocus: (Boolean) -> Unit, onSetBurstOvershoot: (Int) -> Unit) {
    val solution by PhoenixBoostStatus.solution.collectAsStateWithLifecycle()
    val drive by PhoenixBoostStatus.drive.collectAsStateWithLifecycle()
    val rows by PhoenixBoostStatus.scenarios.collectAsStateWithLifecycle()
    val measured by PhoenixBoostStatus.measured.collectAsStateWithLifecycle()
    var showAll by rememberSaveable { mutableStateOf(false) }
    EcuCard(accentBorder = MaterialTheme.colorScheme.primary) {
        Column {
            Text(
                text = stringResource(R.string.phoenix_boost_badge),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Black,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))
            SettingSwitchRow(
                title = stringResource(R.string.phoenix_boost_title),
                explanation = stringResource(R.string.phoenix_boost_desc),
                checked = config.phoenixBoostEnabled,
                onCheckedChange = { onSet(it, config.phoenixBudgetW) },
                testTag = "phoenix_boost_switch"
            )
            if (config.phoenixBoostEnabled) {
                SettingSliderRow(
                    title = stringResource(R.string.phoenix_boost_budget),
                    valueText = if (config.phoenixBudgetW <= 0f) stringResource(R.string.common_auto)
                    else String.format(Locale.US, "%.1f W", config.phoenixBudgetW),
                    explanation = stringResource(R.string.phoenix_boost_budget_desc),
                    value = config.phoenixBudgetW,
                    valueRange = 0f..15f,
                    onValueChange = { onSet(true, (it * 2f).roundToInt() / 2f) },
                    testTag = "phoenix_boost_budget"
                )
                SettingSliderRow(
                    title = stringResource(R.string.phoenix_burst_over),
                    valueText = "+${config.burstOvershootPct}%",
                    explanation = stringResource(R.string.phoenix_burst_over_desc),
                    value = config.burstOvershootPct.toFloat(),
                    valueRange = 0f..50f,
                    onValueChange = { onSetBurstOvershoot(it.roundToInt()) },
                    testTag = "phoenix_burst_over"
                )
                SettingSwitchRow(
                    title = stringResource(R.string.phoenix_app_focus),
                    explanation = stringResource(R.string.phoenix_app_focus_desc),
                    checked = config.phoenixAppFocus,
                    onCheckedChange = onSetAppFocus,
                    testTag = "phoenix_app_focus"
                )
                val s = solution
                if (s == null) {
                    Text(stringResource(R.string.phoenix_boost_waiting), style = MaterialTheme.typography.bodySmall)
                } else {
                    (if (showAll) rows else rows.take(3)).forEach { row ->
                        val load = row.scenario
                        Text(
                            text = stringResource(
                                R.string.phoenix_row_title, stringResource(scenarioName(load.key)),
                                (load.cpuLoad * 100).roundToInt(), (load.gpuLoad * 100).roundToInt(),
                                String.format(Locale.US, "%.1f", row.solution.estimatedW),
                                String.format(Locale.US, "%.1f", row.solution.budgetW)
                            ),
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = row.solution.baseKhz.entries.joinToString("  ·  ") { (id, khz) ->
                                val name = if (id == "gpu") "GPU" else "CPU " + id.removePrefix("cpu_")
                                String.format(Locale.US, "%s %.2f", name, khz / 1_000_000f)
                            } + " GHz",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    if (rows.size > 3) {
                        TextButton(onClick = { showAll = !showAll }) {
                            Text(stringResource(if (showAll) R.string.phoenix_show_less else R.string.phoenix_show_more))
                        }
                    }
                    measured?.let { (watts, correction) ->
                        Text(
                            stringResource(
                                R.string.phoenix_measured, String.format(Locale.US, "%.1f", watts),
                                String.format(Locale.US, "%.2f", correction)
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    drive?.let { (predicted, limit) ->
                        Text(
                            text = stringResource(
                                R.string.phoenix_boost_driving,
                                String.format(Locale.US, "%.1f", predicted),
                                String.format(Locale.US, "%.1f", limit)
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (!s.fits) {
                        Text(
                            stringResource(R.string.phoenix_boost_over),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }
    }
}

private fun scenarioName(key: String): Int = when (key) {
    "full" -> R.string.phoenix_sc_full
    "game" -> R.string.phoenix_sc_game
    "cpu_heavy" -> R.string.phoenix_sc_cpu_heavy
    "balanced" -> R.string.phoenix_sc_balanced
    "cpu_only" -> R.string.phoenix_sc_cpu_only
    "gpu_only" -> R.string.phoenix_sc_gpu_only
    else -> R.string.phoenix_sc_light
}
