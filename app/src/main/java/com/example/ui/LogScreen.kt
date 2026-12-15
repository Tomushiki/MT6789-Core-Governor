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

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.LogEntry
import com.example.model.LogLevel
import com.example.model.TickProfilerSnapshot
import com.example.ui.components.EcuCard
import com.example.ui.theme.LocalExtendedColors
import com.example.ui.theme.MonoMetricStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogScreen(
    logs: List<LogEntry>,
    onClearLogs: () -> Unit,
    profiler: TickProfilerSnapshot,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val ext = LocalExtendedColors.current
    var errorsOnly by remember { mutableStateOf(false) }
    val dateFmt = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }

    val visibleLogs = remember(logs, errorsOnly) {
        if (errorsOnly) logs.filter { it.level == LogLevel.ERROR || it.level == LogLevel.WARN } else logs
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !errorsOnly,
                    onClick = { errorsOnly = false },
                    label = { Text(stringResource(R.string.log_filter_all, logs.size)) },
                    modifier = Modifier.testTag("log_filter_all")
                )
                FilterChip(
                    selected = errorsOnly,
                    onClick = { errorsOnly = true },
                    label = { Text(stringResource(R.string.log_filter_errors)) },
                    modifier = Modifier.testTag("log_filter_errors")
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onClearLogs,
                    modifier = Modifier.testTag("log_clear_button")
                ) {
                    Icon(Icons.Default.DeleteOutline, contentDescription = stringResource(R.string.log_clear_cd))
                }
                Button(
                    onClick = {
                        val text = visibleLogs.asReversed().joinToString("\n") { entry ->
                            "${dateFmt.format(Date(entry.timestampMs))} [${entry.level}] [${entry.tag}] ${entry.message}"
                        }
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("CoreGovernor Log", text))
                        Toast.makeText(
                            context,
                            context.resources.getQuantityString(
                                R.plurals.plural_log_copied,
                                visibleLogs.size,
                                visibleLogs.size
                            ),
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    modifier = Modifier.testTag("log_copy_button")
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.common_copy))
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (visibleLogs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.log_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // v6.0.0: what the app itself costs, above the log so it is always in view.
                item(key = "app_cost") { ProfilerCard(profiler) }
                items(visibleLogs, key = { it.id }) { entry ->
                    val levelColor = when (entry.level) {
                        LogLevel.ERROR -> ext.throttle
                        LogLevel.WARN -> ext.warning
                        LogLevel.INFO -> MaterialTheme.colorScheme.primary
                    }
                    EcuCard(accentBorder = if (entry.level == LogLevel.ERROR) ext.throttle else null) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "[${entry.level}] ${entry.tag}",
                                    style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                    color = levelColor
                                )
                                Text(
                                    text = dateFmt.format(Date(entry.timestampMs)),
                                    style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = entry.message,
                                style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * v6.0.0 Self-profiler card: the app's own CPU share, the measured control tick, the cost of each tick phase, and
 * where the control reads go (root helper vs the shared shell). This is the number that shows whether the v6.0.0
 * changes actually saved anything.
 */
@Composable
private fun ProfilerCard(snapshot: TickProfilerSnapshot) {
    val ext = LocalExtendedColors.current
    EcuCard {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                text = stringResource(R.string.log_profiler_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))
            if (snapshot.phases.isEmpty() && snapshot.tickAvgUs == 0L) {
                Text(
                    text = stringResource(R.string.log_profiler_waiting),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    text = stringResource(
                        R.string.log_profiler_cpu,
                        fmt1(snapshot.appCpuPct),
                        fmt1(snapshot.appCpuTotalPct)
                    ),
                    style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(
                        R.string.log_profiler_tick,
                        fmt1(snapshot.tickAvgUs / 1000f),
                        fmt1(snapshot.tickLastUs / 1000f),
                        fmt1(snapshot.tickPeakUs / 1000f),
                        fmt1(snapshot.loopHz)
                    ),
                    style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(
                        R.string.log_profiler_reads,
                        snapshot.helperReads,
                        fmt1(snapshot.helperReadAvgUs / 1000f),
                        snapshot.shellReads,
                        fmt1(snapshot.shellReadAvgUs / 1000f),
                        snapshot.helperReadFailures,
                        snapshot.backgroundScanSkipped
                    ),
                    style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = if (snapshot.helperReadFailures > 0L) ext.warning else MaterialTheme.colorScheme.onSurface
                )
                if (snapshot.phases.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.log_profiler_phases),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    for (phase in snapshot.phases) {
                        Text(
                            text = "${phase.phase}: ${phase.avgUs} / ${phase.lastUs} µs",
                            style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

private fun fmt1(v: Float): String = String.format(Locale.US, "%.1f", v)

/** Log + OPPs fused into one tab: a two-way switch on top, only the chosen page fills the screen. */
@Composable
fun LogOpsScreen(
    logs: List<LogEntry>,
    onClearLogs: () -> Unit,
    profiler: TickProfilerSnapshot,
    oppsContent: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    var showOpps by rememberSaveable { mutableStateOf(false) }
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = !showOpps,
                onClick = { showOpps = false },
                label = { Text(stringResource(R.string.log_sub_log)) },
                modifier = Modifier.weight(1f).testTag("log_sub_log")
            )
            FilterChip(
                selected = showOpps,
                onClick = { showOpps = true },
                label = { Text(stringResource(R.string.log_sub_opps)) },
                modifier = Modifier.weight(1f).testTag("log_sub_opps")
            )
        }
        Box(modifier = Modifier.fillMaxSize()) {
            if (showOpps) oppsContent() else LogScreen(logs = logs, onClearLogs = onClearLogs, profiler = profiler)
        }
    }
}
