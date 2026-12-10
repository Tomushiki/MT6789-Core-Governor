/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.example.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.governor.ProcRow
import com.example.ui.components.EcuCard
import com.example.ui.theme.LocalExtendedColors
import kotlin.math.roundToInt

/**
 * v5.5.1: the process monitor, moved out of the System tab into Apps > Process monitor, so the
 * device rating page stands alone.
 */
@Composable
fun ProcessMonitorScreen(
    rows: List<ProcRow>,
    error: String?,
    note: String?,
    thresholdPct: Float,
    appLabels: Map<String, String>,
    onThreshold: (Float) -> Unit,
    onKill: (ProcRow) -> Unit,
    onDismissNote: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    val ext = LocalExtendedColors.current
    var confirm by remember { mutableStateOf<ProcRow?>(null) }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            EcuCard {
                Text(stringResource(R.string.system_proc_header), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.system_proc_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.system_culprit_sensitivity), style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        stringResource(R.string.system_sens_high) to 8f,
                        stringResource(R.string.system_sens_medium) to 15f,
                        stringResource(R.string.system_sens_low) to 25f
                    ).forEach { (label, v) ->
                        FilterChip(selected = thresholdPct == v, onClick = { onThreshold(v) }, label = { Text(label) })
                    }
                }
                if (note != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(note, style = MaterialTheme.typography.bodySmall, color = ext.warning)
                    TextButton(onClick = onDismissNote) { Text(stringResource(R.string.common_ok)) }
                }
                if (error != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }

        items(rows.take(80), key = { it.key }) { r ->
            val label = appLabels[r.key] ?: r.key
            EcuCard(accentBorder = if (r.culprit) ext.warning else null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            stringResource(
                                R.string.system_proc_stats,
                                r.cpuPct.roundToInt(),
                                r.ramMb.roundToInt(),
                                r.procCount
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val tag = when {
                            r.culprit -> stringResource(R.string.system_proc_culprit)
                            r.foreground -> stringResource(R.string.system_proc_fg)
                            r.protectedReason != null -> stringResource(
                                R.string.system_proc_protected,
                                localizedProtectedReason(ctx, r.protectedReason)
                            )
                            else -> null
                        }
                        if (tag != null) {
                            Text(
                                tag,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (r.culprit) ext.warning else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (r.killable) {
                        IconButton(onClick = { confirm = r }) {
                            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.system_stop_proc_cd, r.key))
                        }
                    }
                }
            }
        }
    }

    confirm?.let { r ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.system_stop_dialog_title, appLabels[r.key] ?: r.key)) },
            text = { Text(stringResource(R.string.system_stop_dialog_body)) },
            confirmButton = {
                TextButton(onClick = { confirm = null; onKill(r) }) {
                    Text(stringResource(R.string.common_stop))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

private fun localizedProtectedReason(ctx: Context, raw: String): String = when (raw) {
    "In use by the system" -> ctx.getString(R.string.proc_prot_system_use)
    "Core system" -> ctx.getString(R.string.proc_prot_core_system)
    "Root process" -> ctx.getString(R.string.proc_prot_root)
    "System daemon" -> ctx.getString(R.string.proc_prot_daemon)
    "Hardware service" -> ctx.getString(R.string.proc_prot_hardware)
    else -> raw
}
