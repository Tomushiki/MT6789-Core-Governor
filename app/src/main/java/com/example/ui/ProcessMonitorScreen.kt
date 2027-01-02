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
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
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
import com.example.governor.ResourceStats
import com.example.ui.components.EcuCard
import com.example.ui.theme.LocalExtendedColors
import kotlin.math.roundToInt

/**
 * v5.5.1: the process monitor, moved out of the System tab into Apps > Process monitor, so the
 * device rating page stands alone.
 */
@Composable
fun ProcessMonitorScreen(
    onVisible: (Boolean) -> Unit,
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

    var sort by remember { mutableStateOf(ProcSort.CPU) }
    DisposableEffect(Unit) {
        onVisible(true)
        onDispose { onVisible(false) }
    }
    val cores = remember { Runtime.getRuntime().availableProcessors() }
    // v12.25: sortable CPU / memory / disk / network columns, Task Manager style.
    val sortedRows = when (sort) {
        ProcSort.CPU -> rows
        ProcSort.MEM -> rows.sortedByDescending { it.ramMb }
        ProcSort.DISK -> rows.sortedByDescending { it.diskBps }
        ProcSort.NET -> rows.sortedByDescending { it.netBps }
    }
    val shown = sortedRows.take(80)
    val accent = MaterialTheme.colorScheme.primary
    val dim = MaterialTheme.colorScheme.onSurfaceVariant

    LazyColumn(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.system_culprit_sensitivity), style = MaterialTheme.typography.labelSmall, color = dim)
                listOf(R.string.system_sens_high to 8f, R.string.system_sens_medium to 15f, R.string.system_sens_low to 25f)
                    .forEach { (label, v) ->
                        FilterChip(selected = thresholdPct == v, onClick = { onThreshold(v) }, label = { Text(stringResource(label)) })
                    }
            }
            if (note != null) {
                Text(note, style = MaterialTheme.typography.bodySmall, color = ext.warning)
                TextButton(onClick = onDismissNote) { Text(stringResource(R.string.common_ok)) }
            }
            if (error != null) Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                // Align the Name header with the labels after the 24 dp icon + 8 dp padding.
                Spacer(Modifier.width(32.dp))
                Text(stringResource(R.string.proc_name), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = dim)
                SortHeader("CPU", sort == ProcSort.CPU, { sort = ProcSort.CPU }, 50.dp)
                SortHeader(stringResource(R.string.res_col_mem), sort == ProcSort.MEM, { sort = ProcSort.MEM }, 62.dp)
                SortHeader(stringResource(R.string.res_col_disk), sort == ProcSort.DISK, { sort = ProcSort.DISK }, 58.dp)
                SortHeader(stringResource(R.string.res_col_net), sort == ProcSort.NET, { sort = ProcSort.NET }, 58.dp)
            }
        }

        items(shown, key = { it.key }) { r ->
            val icon = remember(r.key) {
                runCatching { ctx.packageManager.getApplicationIcon(r.key).toBitmap(48, 48).asImageBitmap() }.getOrNull()
            }
            val cpu = r.cpuPct / cores
            val tag = when {
                r.culprit -> stringResource(R.string.system_proc_culprit)
                r.foreground -> stringResource(R.string.system_proc_fg)
                r.protectedReason != null -> stringResource(R.string.system_proc_protected, localizedProtectedReason(ctx, r.protectedReason))
                else -> null
            }
            Row(
                Modifier.fillMaxWidth().height(44.dp).clickable(enabled = r.killable) { confirm = r },
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (icon != null) Image(icon, null, Modifier.size(24.dp)) else Spacer(Modifier.size(24.dp))
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text((appLabels[r.key] ?: r.key) + if (r.procCount > 1) " (${r.procCount})" else "",
                        style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (tag != null) Text(tag, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                        color = if (r.culprit) ext.warning else dim)
                }
                Heat("%.1f%%".format(cpu), cpu / 25f, 50.dp)
                Heat("${r.ramMb.roundToInt()} MB", r.ramMb / 800f, 62.dp)
                Heat(ResourceStats.speedCompact(r.diskBps), r.diskBps / DISK_FULL_BPS, 58.dp, compact = true)
                Heat(ResourceStats.speedCompact(r.netBps), r.netBps / NET_FULL_BPS, 58.dp, compact = true)
            }
            HorizontalDivider(color = dim.copy(alpha = 0.15f))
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

/** Full-scale throughput for the heat tint: 50 MB/s disk, 10 MB/s network. */
private const val DISK_FULL_BPS = 50_000_000f
private const val NET_FULL_BPS = 10_000_000f

private enum class ProcSort { CPU, MEM, DISK, NET }

/** Right-aligned clickable column header with the active sort arrow. */
@Composable
private fun SortHeader(label: String, active: Boolean, onClick: () -> Unit, width: Dp) {
    val accent = MaterialTheme.colorScheme.primary
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        if (active) "$label ▼" else label,
        Modifier.width(width).clickable(onClick = onClick),
        textAlign = TextAlign.End,
        style = MaterialTheme.typography.labelMedium,
        color = if (active) accent else dim,
        maxLines = 1
    )
}

/** A Task Manager style cell: the heavier the use, the stronger the tint. */
@Composable
private fun Heat(text: String, level: Float, width: Dp, compact: Boolean = false) {
    Box(
        Modifier.width(width).fillMaxHeight()
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.06f + 0.5f * level.coerceIn(0f, 1f)))
            .padding(end = 4.dp),
        contentAlignment = Alignment.CenterEnd
    ) {
        Text(
            text,
            style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall,
            maxLines = 1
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
