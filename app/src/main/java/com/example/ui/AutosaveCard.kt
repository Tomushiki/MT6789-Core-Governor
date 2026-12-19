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

import android.text.format.DateUtils
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.CoreGovernorApp
import com.example.R
import com.example.data.AutoBackup
import com.example.ui.components.EcuCard
import com.example.ui.components.SettingSliderRow
import com.example.ui.components.SettingSwitchRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * v7.5.0 Autosave: switch, interval (default 12 h), "Back up now" and "Restore". The snapshot holds all settings
 * and learned calibrations; see [AutoBackup].
 */
@Composable
fun AutosaveCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(AutoBackup.isEnabled(context)) }
    var hours by remember { mutableIntStateOf(AutoBackup.intervalHours(context)) }
    var sliderIndex by remember { mutableStateOf(AutoBackup.nearestChoiceIndex(hours).toFloat()) }
    var showList by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<AutoBackup.BackupEntry>>(emptyList()) }
    var confirm by remember { mutableStateOf<AutoBackup.BackupEntry?>(null) }

    val status = remember(tick) { AutoBackup.status(context) }
    // The background shell: slow, occasional jobs must never queue in front of the control loop's reads.
    val shell = remember { (context.applicationContext as? CoreGovernorApp)?.engine?.bgShell }

    EcuCard {
        Text(
            text = stringResource(R.string.autosave_header),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.height(10.dp))
        SettingSwitchRow(
            title = stringResource(R.string.autosave_switch),
            explanation = stringResource(R.string.autosave_switch_desc),
            checked = enabled,
            onCheckedChange = {
                enabled = it
                AutoBackup.setEnabled(context, it)
                tick++
            },
            testTag = "autosave_switch"
        )
        Spacer(modifier = Modifier.height(10.dp))
        val shown = AutoBackup.INTERVAL_CHOICES_HOURS[sliderIndex.roundToInt().coerceIn(0, AutoBackup.INTERVAL_CHOICES_HOURS.size - 1)]
        SettingSliderRow(
            title = stringResource(R.string.autosave_interval),
            valueText = if (shown >= 48) stringResource(R.string.autosave_days, shown / 24) else stringResource(R.string.autosave_hours, shown),
            explanation = stringResource(R.string.autosave_interval_desc),
            value = sliderIndex,
            valueRange = 0f..(AutoBackup.INTERVAL_CHOICES_HOURS.size - 1).toFloat(),
            steps = AutoBackup.INTERVAL_CHOICES_HOURS.size - 2,
            enabled = enabled,
            onValueChange = {
                sliderIndex = it
                val h = AutoBackup.INTERVAL_CHOICES_HOURS[it.roundToInt().coerceIn(0, AutoBackup.INTERVAL_CHOICES_HOURS.size - 1)]
                if (h != hours) {
                    hours = h
                    AutoBackup.setIntervalHours(context, h)
                    tick++
                }
            },
            testTag = "autosave_interval_slider"
        )
        Spacer(modifier = Modifier.height(8.dp))

        val last = if (status.lastRunMs > 0L) {
            DateUtils.getRelativeTimeSpanString(status.lastRunMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
        } else null
        Text(
            text = when {
                last == null -> stringResource(R.string.autosave_never)
                status.lastOk -> stringResource(R.string.autosave_last_ok, last)
                else -> stringResource(R.string.autosave_last_failed, last, status.lastNote)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (last != null && !status.lastOk) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = stringResource(
                when (status.lastMirror) {
                    AutoBackup.MIRROR_OK -> R.string.autosave_where_both
                    AutoBackup.MIRROR_NO_ROOT, AutoBackup.MIRROR_FAILED -> R.string.autosave_where_app_only
                    else -> R.string.autosave_where_app
                },
                AutoBackup.EXTERNAL_DIR
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                enabled = !busy,
                modifier = Modifier.testTag("autosave_now_button"),
                onClick = {
                    busy = true
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { AutoBackup.runNow(context, "manual", shell) }
                        busy = false
                        tick++
                        Toast.makeText(
                            context,
                            if (r.ok) context.getString(R.string.autosave_done) else context.getString(R.string.autosave_failed, r.note),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            ) { Text(stringResource(R.string.autosave_now)) }
            OutlinedButton(
                enabled = !busy,
                modifier = Modifier.testTag("autosave_restore_button"),
                onClick = {
                    busy = true
                    scope.launch {
                        entries = withContext(Dispatchers.IO) { AutoBackup.listBackups(context, shell) }
                        busy = false
                        showList = true
                    }
                }
            ) { Text(stringResource(R.string.autosave_restore)) }
        }
    }

    if (showList) {
        AlertDialog(
            onDismissRequest = { showList = false },
            title = { Text(stringResource(R.string.autosave_pick_title)) },
            text = {
                if (entries.isEmpty()) {
                    Text(stringResource(R.string.autosave_none))
                } else {
                    Column(
                        modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())
                    ) {
                        entries.forEach { e ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { showList = false; confirm = e }
                                    .padding(vertical = 8.dp)
                            ) {
                                Text(prettyStamp(e.timestamp), style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = e.name.removePrefix("CoreGovernor-").removeSuffix(".zip").substringBefore("-20") +
                                        if (e.externalOnly) "  \u00B7  /sdcard" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showList = false }) { Text(stringResource(R.string.autosave_cancel)) } }
        )
    }

    confirm?.let { pick ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.autosave_confirm_title)) },
            text = { Text(stringResource(R.string.autosave_confirm_body, prettyStamp(pick.timestamp))) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    busy = true
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { AutoBackup.stageRestore(context, pick.name, shell) }
                        busy = false
                        if (ok) {
                            Toast.makeText(context, context.getString(R.string.autosave_restart), Toast.LENGTH_LONG).show()
                            delay(1500)
                            AutoBackup.killSelf()
                        } else {
                            Toast.makeText(context, context.getString(R.string.autosave_restore_failed), Toast.LENGTH_LONG).show()
                        }
                    }
                }) { Text(stringResource(R.string.autosave_restore_go)) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.autosave_cancel)) } }
        )
    }
}

/** `20261219-134500` -> `2026-12-19 13:45`. */
private fun prettyStamp(ts: String): String =
    if (ts.length == 15) "${ts.substring(0, 4)}-${ts.substring(4, 6)}-${ts.substring(6, 8)} ${ts.substring(9, 11)}:${ts.substring(11, 13)}" else ts
