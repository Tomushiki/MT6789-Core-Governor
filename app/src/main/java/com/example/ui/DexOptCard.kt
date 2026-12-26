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

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.governor.DexGroup
import com.example.governor.DexOptLogic
import com.example.governor.DexOptState
import com.example.governor.DexProvider
import com.example.model.InstalledAppInfo
import kotlinx.coroutines.flow.StateFlow

/**
 * v7.6.0: everything the dex opt card needs. The live [state] is collected inside the card, so only the card is
 * redrawn while a compile runs (about 3 times a second), never the whole Memory tab.
 */
class DexOptUi(
    val state: StateFlow<DexOptState>,
    val prefs: DexOptLogic.DexOptPrefs,
    val providers: List<DexProvider>,
    val apps: List<InstalledAppInfo>,
    val onPrefs: (DexOptLogic.DexOptPrefs) -> Unit,
    val onRefreshProviders: () -> Unit,
    val onStart: () -> Unit,
    val onCancel: () -> Unit,
    val onClear: () -> Unit
)

/** The card shown in Memory > Kernel, right under "ART compile cores (dex2oat)". */
@Composable
fun DexOptSection(ui: DexOptUi) {
    val st by ui.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { ui.onRefreshProviders() }
    val prefs = ui.prefs
    val sdk = Build.VERSION.SDK_INT
    val provider = DexOptLogic.provider(prefs.providerId)
    val installed = remember(ui.apps) { ui.apps.associateBy { it.packageName } }
    val chosen = prefs.selected.filter { it in installed }

    val summary = run {
        val cur = st.current
        if (st.running && cur != null) {
            val pct = if (cur.fraction >= 0f) "≈ ${(cur.fraction * 100f).toInt()}%" else "…"
            stringResource(R.string.dex_summary_running, st.done + 1, st.total, cur.label, pct)
        } else {
            stringResource(R.string.dex_summary_idle, chosen.size, provider.title)
        }
    }

    CollapsibleCard(
        title = stringResource(R.string.dex_title),
        summary = summary,
        defaultExpanded = st.running
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.dex_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.dex_exp), style = MaterialTheme.typography.bodySmall)

            // ---- provider
            Text(stringResource(R.string.dex_provider), style = MaterialTheme.typography.labelLarge)
            ProviderPicker(provider, ui.providers, enabled = !st.running) {
                ui.onPrefs(prefs.copy(providerId = it.id))
            }
            Text(provider.desc, style = MaterialTheme.typography.bodySmall)
            Text(
                stringResource(R.string.dex_providers_found, ui.providers.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // ---- filter (only for providers that take one)
            if (provider.usesFilter) {
                Text(stringResource(R.string.dex_filter), style = MaterialTheme.typography.labelLarge)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DexOptLogic.filtersFor(sdk).forEach { f ->
                        FilterChip(
                            selected = prefs.filter == f,
                            onClick = { ui.onPrefs(prefs.copy(filterArg = f.arg)) },
                            enabled = !st.running,
                            label = { Text(f.arg, maxLines = 1) }
                        )
                    }
                }
                Text(prefs.filter.hint, style = MaterialTheme.typography.bodySmall)
            }

            // ---- switches
            if (provider.allowsForce) {
                SwitchRow(
                    stringResource(R.string.dex_force), stringResource(R.string.dex_force_desc),
                    prefs.force, !st.running, "dex_force"
                ) { ui.onPrefs(prefs.copy(force = it)) }
            }
            if (provider.allowsDeleteFirst) {
                SwitchRow(
                    stringResource(R.string.dex_delete_first), stringResource(R.string.dex_delete_first_desc),
                    prefs.deleteFirst, !st.running, "dex_delete_first"
                ) { ui.onPrefs(prefs.copy(deleteFirst = it)) }
            }
            if (provider.group != DexGroup.MAINTENANCE && provider.group != DexGroup.JOB) {
                SwitchRow(
                    stringResource(R.string.dex_layouts), stringResource(R.string.dex_layouts_desc),
                    prefs.compileLayouts, !st.running, "dex_layouts"
                ) { ui.onPrefs(prefs.copy(compileLayouts = it)) }
            }

            // ---- the exact command, so nothing is hidden
            Text(stringResource(R.string.dex_cmd_preview), style = MaterialTheme.typography.labelLarge)
            Text(
                DexOptLogic.previewCommand("<package>", prefs),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )

            // ---- apps
            Text(stringResource(R.string.dex_apps), style = MaterialTheme.typography.labelLarge)
            var picker by remember { mutableStateOf(false) }
            OutlinedButton(
                onClick = { picker = true },
                enabled = !st.running,
                modifier = Modifier.fillMaxWidth().testTag("dex_choose_apps")
            ) { Text(stringResource(R.string.dex_choose_apps, chosen.size)) }
            if (chosen.isEmpty()) {
                Text(stringResource(R.string.dex_none_selected), style = MaterialTheme.typography.bodySmall)
            } else {
                val names = chosen.mapNotNull { installed[it]?.label }.sortedBy { it.lowercase() }
                val shown = names.take(5).joinToString(", ")
                Text(
                    if (names.size > 5) "$shown +${names.size - 5}" else shown,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (picker) {
                AppPickerDialog(ui, prefs, onClose = { picker = false })
            }

            // ---- start / stop
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = ui.onStart,
                    enabled = !st.running && chosen.isNotEmpty() && ui.providers.any { it.id == provider.id },
                    modifier = Modifier.testTag("dex_start")
                ) { Text(stringResource(R.string.dex_start, chosen.size)) }
                OutlinedButton(
                    onClick = ui.onCancel,
                    enabled = st.running && !st.cancelling,
                    modifier = Modifier.testTag("dex_stop")
                ) { Text(stringResource(if (st.cancelling) R.string.dex_stopping else R.string.dex_stop)) }
            }

            // ---- live progress and results
            if (st.running || st.results.isNotEmpty()) {
                ProgressPanel(st, onClear = ui.onClear)
            }
        }
    }
}

@Composable
private fun ProviderPicker(
    selected: DexProvider,
    providers: List<DexProvider>,
    enabled: Boolean,
    onPick: (DexProvider) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { open = true },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().testTag("dex_provider")
        ) { Text("${selected.title}  ▾", maxLines = 1) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val order = listOf(DexGroup.FILTER, DexGroup.REASON, DexGroup.JOB, DexGroup.MAINTENANCE)
            order.forEach { g ->
                val inGroup = providers.filter { it.group == g }
                if (inGroup.isNotEmpty()) {
                    Text(
                        stringResource(
                            when (g) {
                                DexGroup.FILTER -> R.string.dex_group_filter
                                DexGroup.REASON -> R.string.dex_group_reason
                                DexGroup.JOB -> R.string.dex_group_job
                                DexGroup.MAINTENANCE -> R.string.dex_group_maint
                            }
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                    inGroup.forEach { p ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    p.title,
                                    fontWeight = if (p.id == selected.id) FontWeight.Bold else FontWeight.Normal
                                )
                            },
                            onClick = { open = false; onPick(p) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    desc: String,
    checked: Boolean,
    enabled: Boolean,
    tag: String,
    onChange: (Boolean) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Switch(checked = checked, onCheckedChange = onChange, enabled = enabled, modifier = Modifier.testTag(tag))
        }
        Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ProgressPanel(st: DexOptState, onClear: () -> Unit) {
    val cur = st.current
    val curFrac = cur?.fraction ?: 0f
    val overall = DexOptLogic.overallFraction(st.done, st.total, if (st.running) curFrac else 0f)
    val elapsedAll = (if (st.running) System.currentTimeMillis() else st.finishedAtMs) - st.startedAtMs

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            when {
                st.running -> stringResource(R.string.dex_progress_running, (st.done + 1).coerceAtMost(st.total), st.total)
                st.cancelled -> stringResource(R.string.dex_progress_stopped, st.done, st.total)
                else -> stringResource(R.string.dex_progress_done, st.results.count { it.ok }, st.failed)
            },
            style = MaterialTheme.typography.titleSmall
        )

        // whole queue
        Text(stringResource(R.string.dex_overall), style = MaterialTheme.typography.labelLarge)
        com.example.ui.components.PhoenixWavyProgress(
            progress = overall,
            modifier = Modifier.testTag("dex_overall")
        )
        Text(
            stringResource(
                R.string.dex_overall_val, (overall * 100f).toInt(),
                DexOptLogic.fmtDuration(elapsedAll.coerceAtLeast(0L))
            ),
            style = MaterialTheme.typography.bodySmall
        )

        // the app being compiled right now
        if (st.running && cur != null) {
            Text(cur.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(cur.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (cur.fraction >= 0f) {
                com.example.ui.components.PhoenixWavyProgress(
                    progress = cur.fraction,
                    modifier = Modifier.testTag("dex_current")
                )
            } else {
                com.example.ui.components.PhoenixWavyProgress(
                    progress = null,
                    modifier = Modifier.testTag("dex_current")
                )
            }
            val pctText = if (cur.fraction >= 0f) {
                stringResource(R.string.dex_current_pct, (cur.fraction * 100f).toInt())
            } else {
                stringResource(R.string.dex_current_unknown)
            }
            val written = if (cur.expectedBytes > 0L) {
                stringResource(
                    R.string.dex_written, DexOptLogic.fmtBytes(cur.writtenBytes), DexOptLogic.fmtBytes(cur.expectedBytes)
                )
            } else {
                stringResource(R.string.dex_written_unknown, DexOptLogic.fmtBytes(cur.writtenBytes))
            }
            Text(
                "$pctText · $written · ${DexOptLogic.fmtDuration(cur.elapsedMs)}",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                if (cur.dex2oatPid > 0) stringResource(R.string.dex_state_dex2oat, cur.dex2oatPid)
                else stringResource(R.string.dex_state_preparing),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                stringResource(R.string.dex_estimate_note),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // finished apps, newest first
        st.results.asReversed().take(12).forEach { r ->
            val line = if (r.ok) {
                stringResource(R.string.dex_result_ok, r.label, DexOptLogic.fmtDuration(r.durationMs), DexOptLogic.fmtBytes(r.outputBytes))
            } else {
                stringResource(R.string.dex_result_fail, r.label, r.exitCode, r.message.take(80))
            }
            Text(
                (if (r.ok) "✓ " else "✗ ") + line,
                style = MaterialTheme.typography.bodySmall,
                color = if (r.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
            )
        }
        if (!st.running && st.results.isNotEmpty()) {
            TextButton(onClick = onClear) { Text(stringResource(R.string.dex_clear)) }
        }
    }
}

@Composable
private fun AppPickerDialog(ui: DexOptUi, prefs: DexOptLogic.DexOptPrefs, onClose: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val shown = remember(ui.apps, query, prefs.showSystemApps) {
        val q = query.trim().lowercase()
        ui.apps
            .filter { prefs.showSystemApps || !it.isSystemApp || it.packageName in prefs.selected }
            .filter { q.isEmpty() || it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
            .sortedBy { it.label.lowercase() }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxSize().padding(12.dp),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.dex_picker_title), style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.dex_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.dex_show_system), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(
                        checked = prefs.showSystemApps,
                        onCheckedChange = { ui.onPrefs(prefs.copy(showSystemApps = it)) }
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        ui.onPrefs(prefs.copy(selected = prefs.selected + shown.map { it.packageName }))
                    }) { Text(stringResource(R.string.dex_pick_all)) }
                    OutlinedButton(onClick = { ui.onPrefs(prefs.copy(selected = emptySet())) }) {
                        Text(stringResource(R.string.dex_pick_none))
                    }
                }
                Text(
                    stringResource(R.string.dex_picker_count, prefs.selected.count { sel -> ui.apps.any { it.packageName == sel } }),
                    style = MaterialTheme.typography.bodySmall
                )
                LazyColumn(Modifier.weight(1f)) {
                    items(shown, key = { it.packageName }) { app ->
                        val on = app.packageName in prefs.selected
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    ui.onPrefs(
                                        prefs.copy(
                                            selected = if (on) prefs.selected - app.packageName
                                            else prefs.selected + app.packageName
                                        )
                                    )
                                }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = on, onCheckedChange = null)
                            Column(Modifier.padding(start = 8.dp)) {
                                Text(app.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                Text(
                                    app.packageName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
                Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.dex_done)) }
            }
        }
    }
}
