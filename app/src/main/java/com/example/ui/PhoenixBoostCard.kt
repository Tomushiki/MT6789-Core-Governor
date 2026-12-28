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
fun PhoenixBoostCard(config: GovernorConfig, onSet: (Boolean, Float) -> Unit) {
    val solution by PhoenixBoostStatus.solution.collectAsStateWithLifecycle()
    val drive by PhoenixBoostStatus.drive.collectAsStateWithLifecycle()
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
                val s = solution
                if (s == null) {
                    Text(stringResource(R.string.phoenix_boost_waiting), style = MaterialTheme.typography.bodySmall)
                } else {
                    s.baseKhz.forEach { (id, khz) ->
                        val name = if (id == "gpu") "GPU" else "CPU " + id.removePrefix("cpu_")
                        Text(
                            text = String.format(Locale.US, "%s  BASE %.2f GHz", name, khz / 1_000_000f),
                            style = MaterialTheme.typography.titleSmall
                        )
                    }
                    Text(
                        text = String.format(Locale.US, "%.1f W / %.1f W", s.estimatedW, s.budgetW),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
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
