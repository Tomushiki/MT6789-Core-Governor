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

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.CoreGovernorApp
import com.example.R
import com.example.governor.AppUsageRow
import com.example.ui.components.EcuCard
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_APPS = 10

@Composable
fun AppUsageCard() {
    val app = LocalContext.current.applicationContext as? CoreGovernorApp ?: return
    var hours by rememberSaveable { mutableIntStateOf(24) }
    var reload by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf<List<Pair<String, AppUsageRow>>>(emptyList()) }

    LaunchedEffect(hours, reload) {
        rows = withContext(Dispatchers.Default) {
            val pm = app.packageManager
            app.engine.appUsage.query(System.currentTimeMillis(), hours).take(MAX_APPS).map { row ->
                val label = try {
                    pm.getApplicationLabel(pm.getApplicationInfo(row.pkg, 0)).toString()
                } catch (_: Throwable) {
                    row.pkg
                }
                label to row
            }
        }
    }

    EcuCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.usage_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.usage_hint), style = MaterialTheme.typography.bodySmall)
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(1, 6, 12, 24).forEach { h ->
                    FilterChip(
                        selected = hours == h,
                        onClick = { hours = h },
                        label = { Text(stringResource(R.string.usage_hours, h)) }
                    )
                }
            }
            if (rows.isEmpty()) {
                Text(stringResource(R.string.usage_empty), style = MaterialTheme.typography.bodySmall)
            }
            rows.forEach { (label, row) ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val minutes = (row.foregroundMs / 60_000L).toInt()
                    Text(
                        "$label • ${stringResource(R.string.usage_minutes, minutes)}",
                        style = MaterialTheme.typography.bodyLarge
                    )
                    row.cpuPct.forEach { (id, pct) -> UsageBar("CPU $id", pct) }
                    row.gpuPct?.let { UsageBar("GPU", it) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { reload++ }) { Text(stringResource(R.string.usage_refresh)) }
                TextButton(onClick = { app.engine.appUsage.clear(); reload++ }) {
                    Text(stringResource(R.string.common_reset))
                }
            }
        }
    }
}

@Composable
private fun UsageBar(name: String, pct: Float) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name, Modifier.width(48.dp), style = MaterialTheme.typography.bodySmall)
        LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.weight(1f))
        Text("${pct.roundToInt()}%", Modifier.width(40.dp), style = MaterialTheme.typography.bodySmall)
    }
}
