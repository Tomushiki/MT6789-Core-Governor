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

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.governor.AppControlLogic
import com.example.governor.AppControlSettings
import com.example.governor.AppControlStatus
import com.example.governor.AppRule
import com.example.governor.AppRuntime
import com.example.governor.BgMode
import com.example.model.InstalledAppInfo
import com.example.ui.components.EcuCard
import com.example.ui.components.SettingSwitchRow
import com.example.ui.components.StatusPill
import com.example.ui.theme.LocalExtendedColors
import kotlinx.coroutines.flow.StateFlow

/**
 * v4.6.0 App Control tab: per app, what may stay in the background (Keep / Freeze / Stop), how many wake-ups
 * it gets per window, and its priority (Normal / Preferred / Favorite).
 */
@Composable
fun AppControlScreen(
    installedApps: List<InstalledAppInfo>,
    isLoadingApps: Boolean,
    settings: AppControlSettings,
    statusFlow: StateFlow<AppControlStatus>,
    onSetEnabled: (Boolean) -> Unit,
    onUpdateSettings: ((AppControlSettings) -> AppControlSettings) -> Unit,
    onSetRule: (String, AppRule?) -> Unit,
    modifier: Modifier = Modifier
) {
    val status by statusFlow.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var onlySet by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }

    val filtered = remember(installedApps, query, onlySet, settings.rules) {
        installedApps
            .filter { app ->
                val matches = query.isBlank() ||
                    app.label.contains(query, ignoreCase = true) ||
                    app.packageName.contains(query, ignoreCase = true)
                matches && (!onlySet || settings.rules.containsKey(app.packageName))
            }
            .sortedWith(
                compareByDescending<InstalledAppInfo> { settings.rules[it.packageName]?.priority ?: -1 }
                    .thenByDescending { settings.rules.containsKey(it.packageName) }
                    .thenBy { it.label.lowercase() }
            )
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = "master") {
            MasterCard(settings.enabled, status, onSetEnabled)
        }
        if (settings.enabled) {
            item(key = "settings") {
                SettingsCard(settings, status, onUpdateSettings)
            }
        }
        item(key = "search") {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("app_control_search"),
                    placeholder = { Text(stringResource(R.string.ac_search_hint)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !onlySet,
                        onClick = { onlySet = false },
                        label = { Text(stringResource(R.string.ac_filter_all, installedApps.size)) }
                    )
                    FilterChip(
                        selected = onlySet,
                        onClick = { onlySet = true },
                        label = { Text(stringResource(R.string.ac_filter_set, settings.rules.size)) }
                    )
                }
            }
        }
        if (isLoadingApps) {
            item(key = "loading") {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    com.example.ui.components.PhoenixWavySpinner()
                }
            }
        } else if (filtered.isEmpty()) {
            item(key = "empty") {
                Text(
                    text = stringResource(R.string.ac_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp)
                )
            }
        } else {
            items(filtered, key = { it.packageName }) { app ->
                AppControlRow(
                    app = app,
                    rule = settings.rules[app.packageName],
                    runtime = status.runtime[app.packageName],
                    expanded = expanded == app.packageName,
                    onToggle = { expanded = if (expanded == app.packageName) null else app.packageName },
                    onSetRule = { onSetRule(app.packageName, it) }
                )
            }
        }
    }
}

@Composable
private fun MasterCard(
    enabled: Boolean,
    status: AppControlStatus,
    onSetEnabled: (Boolean) -> Unit
) {
    val ext = LocalExtendedColors.current
    EcuCard(accentBorder = if (enabled && status.error == null) ext.optimal else null) {
        SettingSwitchRow(
            title = stringResource(R.string.ac_master_title),
            explanation = stringResource(R.string.ac_master_desc),
            checked = enabled,
            onCheckedChange = onSetEnabled,
            testTag = "app_control_master"
        )
        if (enabled) {
            val line = when (status.error) {
                "root" -> stringResource(R.string.ac_needs_root)
                "scan" -> stringResource(R.string.ac_scan_failed)
                else -> statusLine(status)
            }
            if (line.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status.error != null) ext.warning else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun statusLine(status: AppControlStatus): String {
    if (status.freezeMethod.isEmpty()) return ""
    val method = stringResource(
        if (status.freezeMethod == "cgroup") R.string.ac_method_cgroup else R.string.ac_method_signal
    )
    val mem = if (status.memAvailPct >= 0) stringResource(R.string.ac_mem_free, status.memAvailPct) else ""
    val base = if (mem.isEmpty()) method else stringResource(R.string.ac_status_line, method, mem)
    return if (status.guardStopped > 0) {
        base + "\n" + stringResource(R.string.ac_guard_stopped, status.guardStopped)
    } else {
        base
    }
}

@Composable
private fun SettingsCard(
    settings: AppControlSettings,
    status: AppControlStatus,
    onUpdate: ((AppControlSettings) -> AppControlSettings) -> Unit
) {
    EcuCard {
        Text(
            text = stringResource(R.string.ac_settings_title),
            style = MaterialTheme.typography.titleSmall
        )
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.ac_window_label), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (m in AppControlLogic.WINDOW_CHOICES_MIN) {
                FilterChip(
                    selected = settings.windowMin == m,
                    onClick = { onUpdate { it.copy(windowMin = m) } },
                    label = { Text(stringResource(R.string.ac_window_value, m)) }
                )
            }
        }
        if (status.windowEndsMs > 0L) {
            val left = ((status.windowEndsMs - System.currentTimeMillis()) / 60_000L).toInt().coerceAtLeast(0)
            Text(
                text = stringResource(R.string.ac_window_ends, left),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.ac_thaw_label), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (t in AppControlLogic.THAW_CHOICES_SEC) {
                FilterChip(
                    selected = settings.thawSec == t,
                    onClick = { onUpdate { it.copy(thawSec = t) } },
                    label = { Text(stringResource(R.string.ac_thaw_value, t)) }
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.ac_freeze_screen_on_title),
            explanation = stringResource(R.string.ac_freeze_screen_on_desc),
            checked = settings.freezeScreenOn,
            onCheckedChange = { v -> onUpdate { it.copy(freezeScreenOn = v) } }
        )
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.ac_free_mem_title),
            explanation = stringResource(R.string.ac_free_mem_desc),
            checked = settings.freeMemFirst,
            onCheckedChange = { v -> onUpdate { it.copy(freeMemFirst = v) } }
        )
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.ac_force_proc_title),
            explanation = stringResource(R.string.ac_force_proc_desc),
            checked = settings.forceProc,
            onCheckedChange = { v -> onUpdate { it.copy(forceProc = v) } },
            testTag = "app_control_force_proc"
        )
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.ac_lmkd_title),
            explanation = stringResource(R.string.ac_lmkd_desc),
            checked = settings.lmkdProtect,
            onCheckedChange = { v -> onUpdate { it.copy(lmkdProtect = v) } },
            testTag = "app_control_lmkd"
        )
        if (settings.lmkdProtect && status.rankMode == "lmkd") {
            val ok = status.lmkdState.startsWith("ok")
            val fail = status.lmkdState.startsWith("fail")
            if (ok || fail) {
                Text(
                    text = if (ok) {
                        stringResource(R.string.ac_lmkd_link_ok)
                    } else {
                        stringResource(R.string.ac_lmkd_link_fail, status.lmkdState.removePrefix("fail").trim())
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ok) LocalExtendedColors.current.optimal else LocalExtendedColors.current.warning
                )
            }
        } else if (settings.lmkdProtect && status.rankMode == "proc") {
            Text(
                text = stringResource(R.string.ac_lmkd_fallback),
                style = MaterialTheme.typography.bodySmall,
                color = LocalExtendedColors.current.warning
            )
        }
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.ac_relax_title),
            explanation = stringResource(R.string.ac_relax_desc),
            checked = settings.relaxLmkd,
            onCheckedChange = { v -> onUpdate { it.copy(relaxLmkd = v) } },
            testTag = "app_control_relax"
        )
        if (settings.relaxLmkd) {
            val reload = when {
                status.reloadResult.startsWith("ok") -> stringResource(R.string.ac_relax_reloaded)
                status.reloadResult.startsWith("fail") -> stringResource(R.string.ac_relax_not_reloaded)
                else -> ""
            }
            val line = if (status.relaxApplied) {
                stringResource(R.string.ac_relax_on) + if (reload.isEmpty()) "" else "\n$reload"
            } else if (status.active) {
                stringResource(R.string.ac_relax_failed)
            } else {
                ""
            }
            if (line.isNotEmpty()) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status.relaxApplied) LocalExtendedColors.current.optimal else LocalExtendedColors.current.warning
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.ac_freeze_warning),
            style = MaterialTheme.typography.bodySmall,
            color = LocalExtendedColors.current.warning
        )
    }
}

@Composable
private fun AppControlRow(
    app: InstalledAppInfo,
    rule: AppRule?,
    runtime: AppRuntime?,
    expanded: Boolean,
    onToggle: () -> Unit,
    onSetRule: (AppRule?) -> Unit
) {
    val ext = LocalExtendedColors.current
    val cur = rule ?: AppRule(app.packageName)
    val accent = when {
        cur.priority > 0 -> ext.warning
        rule != null -> MaterialTheme.colorScheme.primary
        else -> null
    }
    EcuCard(
        accentBorder = accent,
        modifier = Modifier
            .clickable { onToggle() }
            .testTag("app_control_item_${app.packageName}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (cur.priority > 0) {
                        Icon(
                            imageVector = if (cur.priority >= AppControlLogic.PRIORITY_FAVORITE) Icons.Filled.Star else Icons.Outlined.StarBorder,
                            contentDescription = null,
                            tint = ext.warning,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        text = app.label,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
                Text(
                    text = ruleSummary(rule),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (rule != null && runtime != null) StatePill(runtime)
        }
        if (expanded) {
            Spacer(Modifier.height(8.dp))
            RuleEditor(
                pkg = app.packageName,
                cur = cur,
                hasRule = rule != null,
                runtime = runtime,
                onSetRule = onSetRule
            )
        }
    }
}

@Composable
private fun ruleSummary(rule: AppRule?): String {
    if (rule == null) return ""
    val parts = ArrayList<String>()
    when (rule.priority) {
        AppControlLogic.PRIORITY_FAVORITE -> parts.add(stringResource(R.string.ac_prio_favorite))
        AppControlLogic.PRIORITY_PREFERRED -> parts.add(stringResource(R.string.ac_prio_preferred))
    }
    if (rule.priority == 0 || rule.mode == BgMode.FREEZE) {
        parts.add(
            stringResource(
                when (rule.mode) {
                    BgMode.KEEP -> R.string.ac_row_summary_keep
                    BgMode.FREEZE -> R.string.ac_row_summary_freeze
                    BgMode.STOP -> R.string.ac_row_summary_stop
                }
            )
        )
        if (rule.mode != BgMode.STOP && rule.maxWakes > 0 && (rule.priority == 0 || rule.mode == BgMode.FREEZE)) {
            parts.add(stringResource(R.string.ac_wakes_value, rule.maxWakes))
        }
    }
    return parts.joinToString(" · ")
}

@Composable
private fun StatePill(rt: AppRuntime) {
    val ext = LocalExtendedColors.current
    when {
        rt.frozen -> StatusPill(
            label = stringResource(R.string.ac_state_frozen),
            color = MaterialTheme.colorScheme.primary,
            containerColor = MaterialTheme.colorScheme.primaryContainer
        )
        rt.held -> StatusPill(
            label = stringResource(R.string.ac_state_held),
            color = ext.warning,
            containerColor = ext.warningContainer
        )
        rt.running -> StatusPill(
            label = stringResource(R.string.ac_state_running),
            color = ext.optimal,
            containerColor = ext.optimalContainer
        )
        else -> StatusPill(
            label = stringResource(R.string.ac_state_stopped),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    }
}

@Composable
private fun RuleEditor(
    pkg: String,
    cur: AppRule,
    hasRule: Boolean,
    runtime: AppRuntime?,
    onSetRule: (AppRule?) -> Unit
) {
    // Priority
    Text(stringResource(R.string.ac_prio_label), style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val choices = listOf(
            AppControlLogic.PRIORITY_NONE to R.string.ac_prio_normal,
            AppControlLogic.PRIORITY_PREFERRED to R.string.ac_prio_preferred,
            AppControlLogic.PRIORITY_FAVORITE to R.string.ac_prio_favorite
        )
        for ((p, label) in choices) {
            FilterChip(
                selected = cur.priority == p,
                onClick = { onSetRule(cur.copy(priority = p)) },
                label = { Text(stringResource(label)) },
                modifier = Modifier.testTag("app_control_prio_${p}_$pkg")
            )
        }
    }
    Text(
        text = stringResource(R.string.ac_prio_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(8.dp))

    if (cur.priority > 0) {
        Text(
            text = stringResource(R.string.ac_prio_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        RankLine(cur, runtime)
        Spacer(Modifier.height(8.dp))
    }
    run {
        // Background behaviour (v5.0.1: Preferred/Favorite apps may be Keep or Freeze, not Stop)
        Text(stringResource(R.string.ac_bg_label), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val modes = if (cur.priority > 0) {
                listOf(
                    BgMode.KEEP to R.string.ac_bg_keep,
                    BgMode.FREEZE to R.string.ac_bg_freeze
                )
            } else {
                listOf(
                    BgMode.KEEP to R.string.ac_bg_keep,
                    BgMode.FREEZE to R.string.ac_bg_freeze,
                    BgMode.STOP to R.string.ac_bg_stop
                )
            }
            for ((m, label) in modes) {
                FilterChip(
                    selected = cur.mode == m,
                    onClick = { onSetRule(cur.copy(mode = m)) },
                    label = { Text(stringResource(label)) },
                    modifier = Modifier.testTag("app_control_mode_${m.name.lowercase()}_$pkg")
                )
            }
        }
        Text(
            text = stringResource(
                when (cur.mode) {
                    BgMode.KEEP -> R.string.ac_bg_keep_desc
                    BgMode.FREEZE -> R.string.ac_bg_freeze_desc
                    BgMode.STOP -> R.string.ac_bg_stop_desc
                }
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        // A wake-up limit on Keep only applies to normal apps; priority apps are never held.
        if (cur.mode == BgMode.FREEZE || (cur.mode == BgMode.KEEP && cur.priority == 0)) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.ac_wakes_label),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { onSetRule(cur.copy(maxWakes = (cur.maxWakes - 1).coerceAtLeast(0))) }) {
                    Icon(Icons.Filled.Remove, contentDescription = stringResource(R.string.ac_wakes_less_cd))
                }
                Text(text = cur.maxWakes.toString(), style = MaterialTheme.typography.titleMedium)
                IconButton(onClick = { onSetRule(cur.copy(maxWakes = (cur.maxWakes + 1).coerceAtMost(AppControlLogic.MAX_WAKES))) }) {
                    Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.ac_wakes_more_cd))
                }
            }
            Text(
                text = when {
                    cur.maxWakes > 0 -> stringResource(R.string.ac_wakes_value, cur.maxWakes)
                    cur.mode == BgMode.FREEZE -> stringResource(R.string.ac_wakes_never)
                    else -> stringResource(R.string.ac_wakes_unlimited)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (cur.mode == BgMode.KEEP && cur.maxWakes > 0 && runtime != null) {
                Text(
                    text = stringResource(R.string.ac_wakes_used, runtime.wakesUsed, cur.maxWakes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
    if (hasRule) {
        TextButton(onClick = { onSetRule(null) }) {
            Text(stringResource(R.string.ac_remove_rule))
        }
    }
}

/** What the kill rank of a priority app really is right now, read back from the system. */
@Composable
private fun RankLine(rule: AppRule, runtime: AppRuntime?) {
    val ext = LocalExtendedColors.current
    val target = AppControlLogic.adjFor(rule.priority)
    val seen = runtime?.rankMax
    val text: String
    val color: androidx.compose.ui.graphics.Color
    when {
        runtime == null || !runtime.running -> {
            text = stringResource(R.string.ac_rank_not_running)
            color = MaterialTheme.colorScheme.onSurfaceVariant
        }
        seen == null -> {
            text = stringResource(R.string.ac_rank_unknown, target)
            color = MaterialTheme.colorScheme.onSurfaceVariant
        }
        seen <= target -> {
            val how = stringResource(if (runtime?.rankViaLmkd == true) R.string.ac_rank_via_lmkd else R.string.ac_rank_via_proc)
            val base = stringResource(R.string.ac_rank_ok, seen, target, how)
            val reverts = runtime?.rankReverts ?: 0
            text = if (reverts > 0) base + " " + stringResource(R.string.ac_rank_reverts, reverts) else base
            color = ext.optimal
        }
        else -> {
            text = stringResource(R.string.ac_rank_low, seen, target)
            color = ext.warning
        }
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        modifier = Modifier.testTag("app_control_rank")
    )
}
