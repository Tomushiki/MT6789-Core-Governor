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
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.governor.ChannelScores
import com.example.governor.ChannelState
import com.example.governor.RatingResult
import com.example.ui.components.EcuCard
import com.example.ui.theme.LocalExtendedColors
import java.util.Locale

private fun localizedRatingLabel(ctx: Context, raw: String): String = when (raw) {
    "Performance" -> ctx.getString(R.string.rating_part_perf)
    "Efficiency" -> ctx.getString(R.string.rating_part_eff)
    "Power draw" -> ctx.getString(R.string.rating_part_power)
    "Thermals" -> ctx.getString(R.string.rating_part_thermals)
    "Idle load" -> ctx.getString(R.string.rating_part_idle)
    "Standby" -> ctx.getString(R.string.rating_part_standby)
    else -> raw
}

private fun localizedConfidence(ctx: Context, raw: String): String = when (raw) {
    "none" -> ctx.getString(R.string.rating_conf_none)
    "Low" -> ctx.getString(R.string.rating_conf_low)
    "Medium" -> ctx.getString(R.string.rating_conf_medium)
    "High" -> ctx.getString(R.string.rating_conf_high)
    else -> raw
}

private fun localizedRatingDetail(ctx: Context, raw: String): String = when {
    raw == "needs game play" -> ctx.getString(R.string.rating_detail_needs_game)
    raw == "collecting" -> ctx.getString(R.string.rating_detail_collecting)
    raw == "needs screen-off analysis" -> ctx.getString(R.string.rating_detail_needs_screen_off)
    raw.startsWith("5% low ") && raw.endsWith(" fps") -> {
        val v = raw.removePrefix("5% low ").removeSuffix(" fps").trim().toIntOrNull()
        if (v != null) ctx.getString(R.string.rating_detail_p5, v) else raw
    }
    raw.endsWith(" FPS/W") -> {
        val v = raw.removeSuffix(" FPS/W").trim()
        ctx.getString(R.string.rating_detail_eff, v)
    }
    raw.endsWith(" W average") -> {
        val v = raw.removeSuffix(" W average").trim()
        ctx.getString(R.string.rating_detail_watts, v)
    }
    raw.endsWith(" C average") -> {
        val v = raw.removeSuffix(" C average").trim()
        ctx.getString(R.string.rating_detail_temp, v)
    }
    raw.endsWith("% CPU outside games") -> {
        val v = raw.removeSuffix("% CPU outside games").trim().toIntOrNull()
        if (v != null) ctx.getString(R.string.rating_detail_idle, v) else raw
    }
    raw.endsWith(" %/h screen off") -> {
        val v = raw.removeSuffix(" %/h screen off").trim()
        ctx.getString(R.string.rating_detail_standby, v)
    }
    else -> raw
}

private fun buildShareRatingText(
    ctx: Context,
    r: RatingResult,
    device: String,
    appVersion: String
): String {
    val lines = mutableListOf<String>()
    val ver = if (appVersion.isNotBlank()) " v$appVersion" else ""
    lines += "$device • CoreGovernor$ver"
    lines += if (r.score != null) {
        ctx.getString(R.string.system_share_rating_header, r.score, localizedConfidence(ctx, r.confidence))
    } else {
        ctx.getString(R.string.system_rating_not_enough)
    }
    r.parts.forEach { p ->
        val label = localizedRatingLabel(ctx, p.label)
        val detail = localizedRatingDetail(ctx, p.detail)
        if (p.score != null) {
            lines += ctx.getString(R.string.system_share_rating_part, label, p.score, detail)
        }
    }
    lines += ctx.getString(R.string.system_share_rating_usage, String.format(Locale.US, "%.1f", r.seconds / 3600f))
    return lines.joinToString("\n")
}

@Composable
private fun ScoreHistoryCard(points: List<com.example.governor.ScorePoint>) {
    val line = MaterialTheme.colorScheme.primary
    val mark = LocalExtendedColors.current.throttle
    EcuCard {
        Text(stringResource(R.string.history_header), style = MaterialTheme.typography.labelMedium, color = line)
        Spacer(Modifier.height(6.dp))
        if (points.isEmpty()) {
            Text(stringResource(R.string.history_empty), style = MaterialTheme.typography.bodySmall)
            return@EcuCard
        }
        val lo = (points.minOf { it.score } - 5).coerceAtLeast(0)
        val hi = (points.maxOf { it.score } + 5).coerceAtMost(100)
        Text("$hi", style = MaterialTheme.typography.bodySmall)
        androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(110.dp)) {
            val pad = 6.dp.toPx()
            fun at(i: Int) = androidx.compose.ui.geometry.Offset(
                pad + (size.width - 2 * pad) * (if (points.size == 1) 0.5f else i / (points.size - 1f)),
                size.height - pad - (size.height - 2 * pad) * (points[i].score - lo) / (hi - lo).coerceAtLeast(1)
            )
            for (i in 1 until points.size) drawLine(line, at(i - 1), at(i), strokeWidth = 2.dp.toPx())
            points.forEachIndexed { i, p ->
                if (p.changed) {
                    drawLine(mark, androidx.compose.ui.geometry.Offset(at(i).x, 0f), androidx.compose.ui.geometry.Offset(at(i).x, size.height), strokeWidth = 1.dp.toPx())
                }
                drawCircle(if (p.changed) mark else line, radius = 3.dp.toPx(), center = at(i))
            }
        }
        Text("$lo", style = MaterialTheme.typography.bodySmall)
        val last = points.last()
        val delta = if (points.size > 1) last.score - points[points.size - 2].score else 0
        Text(stringResource(R.string.history_latest, last.score, if (delta > 0) "+$delta" else "$delta"), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.history_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** System tab: the device rating, its history and the score leaderboard. Process monitoring lives in Apps. */
@Composable
fun SystemScreen(
    rating: RatingResult,
    channel: ChannelState,
    onRefreshChannel: () -> Unit,
    deviceInfo: () -> ChannelScores.DeviceInfo,
    onResetRating: () -> Unit,
    modifier: Modifier = Modifier,
    history: List<com.example.governor.ScorePoint> = emptyList()
) {
    val ctx = LocalContext.current
    var confirmReset by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            com.example.ui.components.PhoenixAboutCard(
                versionName = com.example.BuildConfig.VERSION_NAME,
                versionCode = com.example.BuildConfig.VERSION_CODE
            )
        }
        item {
            EcuCard {
                Text(stringResource(R.string.system_rating_header), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(6.dp))
                if (rating.score == null) {
                    Text(stringResource(R.string.system_rating_not_enough), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(progress = { rating.progress }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(4.dp))
                    val mins = (rating.seconds / 60).toInt()
                    val minsText = pluralStringResource(R.plurals.plural_minutes, mins, mins)
                    Text(
                        stringResource(R.string.system_rating_progress, minsText),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text("${rating.score} / 100", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        stringResource(R.string.system_rating_confidence, localizedConfidence(ctx, rating.confidence)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(8.dp))
                rating.parts.forEach { p ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(localizedRatingLabel(ctx, p.label), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text(
                            if (p.score != null) "${p.score}  " else "-  ",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            localizedRatingDetail(ctx, p.detail),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1.4f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.system_rating_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = rating.score != null,
                        onClick = {
                            val ver = try {
                                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
                            } catch (_: Exception) { "" }
                            val text = buildShareRatingText(ctx, rating, android.os.Build.MODEL ?: "Android", ver)
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, text)
                            }
                            ctx.startActivity(Intent.createChooser(send, ctx.getString(R.string.system_share_rating_chooser)))
                        }
                    ) { Text(stringResource(R.string.system_share_rating)) }
                    TextButton(onClick = { confirmReset = true }) { Text(stringResource(R.string.common_reset)) }
                }
            }
        }

        item {
            ScoreHistoryCard(history)
        }

        item {
            ChannelCompareCard(rating, channel, onRefreshChannel, deviceInfo)
        }

        item { AppUsageCard() }

        item { SchedulerCard() }

        item { AppearanceCard() }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.system_reset_rating_title)) },
            text = { Text(stringResource(R.string.system_reset_rating_body)) },
            confirmButton = {
                TextButton(onClick = { confirmReset = false; onResetRating() }) {
                    Text(stringResource(R.string.common_reset))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

/** Leaderboard from the public channel t.me/coregovernorscores: rank, top, median, same-chip average. */
@Composable
private fun ChannelCompareCard(
    rating: RatingResult,
    channel: ChannelState,
    onRefresh: () -> Unit,
    deviceInfo: () -> ChannelScores.DeviceInfo
) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { if (channel is ChannelState.Idle) onRefresh() }
    val info = remember { deviceInfo() }
    val myDevId = remember(info) { ChannelScores.deviceId(ctx, info) }
    EcuCard {
        Text(stringResource(R.string.scores_header), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(6.dp))
        when (channel) {
            is ChannelState.Idle, is ChannelState.Loading -> {
                Text(stringResource(R.string.scores_loading), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                com.example.ui.components.PhoenixWavyProgress(progress = null)
            }
            is ChannelState.Failed -> Text(
                stringResource(R.string.scores_failed, channel.reason),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
            is ChannelState.Loaded -> {
                val entries = channel.entries
                val mine = rating.score
                val cmp = if (mine != null) ChannelScores.compare(mine, entries, info, myDevId) else null
                if (entries.isEmpty()) {
                    Text(stringResource(R.string.scores_empty), style = MaterialTheme.typography.bodyMedium)
                } else if (cmp != null) {
                    Text(stringResource(R.string.scores_rank, cmp.rank, cmp.total), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.scores_summary, mine ?: 0, cmp.top, cmp.median),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    cmp.sameSocAvg?.let {
                        Text(
                            stringResource(R.string.scores_same_soc, info.soc, it),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Text(stringResource(R.string.scores_need_rating), style = MaterialTheme.typography.bodySmall)
                }
                // v5.5.0: this device's upload timeline (newest first, the first is the listed one).
                val uploads = ChannelScores.myUploads(channel.allEntries, info, myDevId)
                if (uploads.size > 1) {
                    Text(
                        stringResource(R.string.scores_my_uploads, uploads.joinToString(" · ") { it.score.toString() }),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(8.dp))
                var showAll by remember { mutableStateOf(false) }
                val shown = if (showAll) entries else entries.take(10)
                shown.forEachIndexed { i, e ->
                    val isMe = mine != null && ChannelScores.isMine(e, info, myDevId)
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${i + 1}.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(end = 6.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                e.device.ifBlank { "?" } + if (isMe) "  •" else "",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isMe) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            val hw = listOfNotNull(
                                e.soc.takeIf { it.isNotBlank() },
                                e.cpuMhz?.let { "CPU $it" },
                                e.gpuMhz?.let { "GPU $it" },
                                e.ramGb?.let { "${it} GB" },
                                e.rom.takeIf { it.isNotBlank() }
                            ).joinToString(" · ")
                            if (hw.isNotEmpty()) Text(
                                hw, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text("${e.score}", style = MaterialTheme.typography.titleMedium)
                    }
                }
                if (entries.size > 10) {
                    TextButton(onClick = { showAll = !showAll }) {
                        Text(stringResource(if (showAll) R.string.scores_show_less else R.string.scores_show_all, entries.size))
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = rating.score != null,
                onClick = {
                    val ver = try {
                        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
                    } catch (_: Exception) { "" }
                    val post = ChannelScores.buildPost(rating, info, ver, myDevId) ?: return@OutlinedButton
                    // v5.4.9: no share-sheet decision. Put the post on the clipboard and open the
                    // score channel, where it is pasted and sent.
                    val clip = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clip?.setPrimaryClip(ClipData.newPlainText(ChannelScores.CLIP_LABEL, post))
                    Toast.makeText(ctx, R.string.scores_copied, Toast.LENGTH_SHORT).show()
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(ChannelScores.submitUrl())))
                    } catch (_: Exception) { }
                }
            ) { Text(stringResource(R.string.scores_submit)) }
            TextButton(enabled = channel !is ChannelState.Loading, onClick = onRefresh) {
                Text(stringResource(R.string.scores_refresh))
            }
            TextButton(onClick = {
                try {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(ChannelScores.CHANNEL_URL)))
                } catch (_: Exception) { }
            }) { Text(stringResource(R.string.scores_open)) }
        }
        Text(
            stringResource(R.string.scores_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
