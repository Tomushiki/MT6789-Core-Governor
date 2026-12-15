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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.governor.KswapdPrefs
import com.example.governor.LmkInfo
import com.example.governor.LmkPrefs
import com.example.governor.LmkSettings
import com.example.governor.LmkdTuning
import com.example.governor.MemSnapshot
import com.example.governor.MemoryTuning
import com.example.governor.SwapPriorityMode
import com.example.governor.ZswapInfo
import com.example.governor.ZswapPreset
import com.example.governor.ZswapSetup
import com.example.ui.components.EcuCard
import com.example.ui.components.SettingSliderRow
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private fun snap256(v: Float): Int = (v / 256f).roundToInt() * 256

private fun fmtKb(kb: Long): String = fmtBytes(kb * 1024L)

private fun fmtBytes(b: Long): String = when {
    b >= 1L shl 30 -> String.format("%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
    b >= 1L shl 20 -> String.format("%.0f MB", b / (1024.0 * 1024.0))
    else -> String.format("%.0f KB", b / 1024.0)
}

@Composable
fun MemoryScreen(
    snapshot: MemSnapshot?,
    busy: Boolean,
    note: String?,
    onRefresh: () -> Unit,
    onDismissNote: () -> Unit,
    onApplyZram: (sizeMb: Int, alg: String) -> Unit,
    onApplySwapFile: (path: String, sizeMb: Int) -> Unit,
    onApplyVm: (swappiness: Int, vfs: Int, minFreeKb: Int, dirty: Int, dirtyBg: Int) -> Unit,
    swapMode: SwapPriorityMode,
    bootApply: Boolean,
    onBootApply: (Boolean) -> Unit,
    onApplyPriority: (SwapPriorityMode) -> Unit,
    kswapdPrefs: KswapdPrefs,
    onApplyKswapd: (mask: Int, kcompactd: Boolean, keep: Boolean, relief: Int) -> Unit,
    onResetKswapd: () -> Unit,
    artPrefs: com.example.governor.ArtPrefs,
    onApplyArt: (mask: Int, keep: Boolean) -> Unit,
    onResetArt: () -> Unit,
    zswapSaved: ZswapSetup?,
    onApplyZswap: (ZswapSetup) -> Unit,
    onForgetZswap: () -> Unit,
    onRefreshZswap: () -> Unit,
    lmkPrefs: LmkPrefs,
    relaxInAppControl: Boolean,
    onApplyLmk: (LmkSettings) -> Unit,
    onResetLmk: () -> Unit,
    page: Int = 0,
    onPage: (Int) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val snap = snapshot ?: MemSnapshot()
    // v5.7.0: four pages so the tab opens on one short list instead of ten cards. The page is held by the caller,
    // so it survives switching to another tab and back.
    Column(modifier.fillMaxWidth()) {
        MemoryPageBar(page, onPage)
        when (page) {
            0 -> UsagePage(snap, busy, note, onRefresh, onDismissNote, bootApply, onBootApply)
            1 -> SwapPage(
                snap, busy, onApplyZram, onApplySwapFile,
                zswapSaved, onApplyZswap, onForgetZswap, onRefreshZswap,
                swapMode, onApplyPriority
            )
            2 -> KernelPage(snap, busy, onApplyVm, kswapdPrefs, onApplyKswapd, onResetKswapd, artPrefs, onApplyArt, onResetArt)
            else -> LmkPage(snap, lmkPrefs, busy, relaxInAppControl, onApplyLmk, onResetLmk)
        }
    }
}

@Composable
private fun MemoryPageBar(page: Int, onPage: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        listOf(
            R.string.mem_tab_usage to "mem_sub_usage",
            R.string.mem_tab_swap to "mem_sub_swap",
            R.string.mem_tab_kernel to "mem_sub_kernel",
            R.string.mem_tab_lmk to "mem_sub_lmk"
        ).forEachIndexed { i, (res, tag) ->
            FilterChip(
                selected = page == i,
                onClick = { onPage(i) },
                label = { Text(stringResource(res), maxLines = 1) },
                modifier = Modifier.weight(1f).testTag(tag)
            )
        }
    }
}

@Composable
private fun MemoryPage(
    modifier: Modifier = Modifier,
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content
    )
}

@Composable
private fun UsagePage(
    snap: MemSnapshot,
    busy: Boolean,
    note: String?,
    onRefresh: () -> Unit,
    onDismissNote: () -> Unit,
    bootApply: Boolean,
    onBootApply: (Boolean) -> Unit
) {
    MemoryPage {
        item {
            EcuCard {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.mem_title_ram), style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(onClick = onRefresh, enabled = !busy, modifier = Modifier.testTag("mem_refresh")) {
                            Text(stringResource(R.string.mem_refresh))
                        }
                    }
                    val usedFrac = if (snap.totalKb > 0) 1f - snap.availKb.toFloat() / snap.totalKb else 0f
                    LinearProgressIndicator(progress = { usedFrac.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.mem_ram_line, fmtKb(snap.availKb), fmtKb(snap.totalKb), fmtKb(snap.cachedKb)),
                        style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.mem_swap_line, fmtKb(snap.swapTotalKb - snap.swapFreeKb), fmtKb(snap.swapTotalKb)),
                        style = MaterialTheme.typography.bodySmall)
                    val zs = snap.zswap
                    if (zs.present && zs.enabled && zs.statsAvailable && zs.storedPages > 0L) {
                        Text(
                            stringResource(R.string.mem_zswap_line, fmtBytes(zs.savedBytes), zs.ratio?.let { String.format("%.2f : 1", it) } ?: "-"),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (busy) {
                        Text(stringResource(R.string.mem_working), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    if (note != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(note, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            TextButton(onClick = onDismissNote) { Text("OK") }
                        }
                    }
                }
            }
        }
        item { BootCard(bootApply, onBootApply) }
    }
}

@Composable
private fun SwapPage(
    snap: MemSnapshot,
    busy: Boolean,
    onApplyZram: (sizeMb: Int, alg: String) -> Unit,
    onApplySwapFile: (path: String, sizeMb: Int) -> Unit,
    zswapSaved: ZswapSetup?,
    onApplyZswap: (ZswapSetup) -> Unit,
    onForgetZswap: () -> Unit,
    onRefreshZswap: () -> Unit,
    swapMode: SwapPriorityMode,
    onApplyPriority: (SwapPriorityMode) -> Unit
) {
    MemoryPage {
        item { ZramCard(snap, busy, onApplyZram) }
        item { SwapFileCard(snap, busy, onApplySwapFile) }
        item {
            ZswapCard(
                snap, zswapSaved, busy, onApplyZswap, onForgetZswap, onRefreshZswap,
                onZramOff = { onApplyZram(0, snap.zramAlg) }
            )
        }
        item { PriorityCard(swapMode, busy, onApplyPriority) }
    }
}

@Composable
private fun KernelPage(
    snap: MemSnapshot,
    busy: Boolean,
    onApplyVm: (swappiness: Int, vfs: Int, minFreeKb: Int, dirty: Int, dirtyBg: Int) -> Unit,
    kswapdPrefs: KswapdPrefs,
    onApplyKswapd: (mask: Int, kcompactd: Boolean, keep: Boolean, relief: Int) -> Unit,
    onResetKswapd: () -> Unit,
    artPrefs: com.example.governor.ArtPrefs,
    onApplyArt: (mask: Int, keep: Boolean) -> Unit,
    onResetArt: () -> Unit
) {
    MemoryPage {
        item { VmCard(snap, busy, onApplyVm) }
        item { KswapdCard(snap, kswapdPrefs, busy, onApplyKswapd, onResetKswapd) }
        item { ArtCard(snap, artPrefs, busy, onApplyArt, onResetArt) }
    }
}

@Composable
private fun LmkPage(
    snap: MemSnapshot,
    prefs: LmkPrefs,
    busy: Boolean,
    relaxInAppControl: Boolean,
    onApply: (LmkSettings) -> Unit,
    onReset: () -> Unit
) {
    MemoryPage {
        item { LmkCard(snap, prefs, busy, relaxInAppControl, onApply, onReset) }
    }
}

@Composable
private fun ZramCard(snap: MemSnapshot, busy: Boolean, onApply: (Int, String) -> Unit) {
    val curMb = (snap.zramDiskBytes / (1024L * 1024L)).toInt()
    var sizeMb by remember(snap.zramDiskBytes) { mutableFloatStateOf(curMb.toFloat()) }
    var alg by remember(snap.zramAlg) { mutableStateOf(snap.zramAlg) }
    EcuCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.mem_title_zram), style = MaterialTheme.typography.titleMedium)
            if (!snap.zramPresent) {
                Text(stringResource(R.string.mem_zram_none), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(
                    stringResource(R.string.mem_zram_current, fmtBytes(snap.zramDiskBytes), snap.zramAlg.ifEmpty { "?" },
                        fmtBytes(snap.zramOrigBytes), fmtBytes(snap.zramComprBytes)),
                    style = MaterialTheme.typography.bodySmall
                )
                ZramDetails(snap)
                val label = if (snap256(sizeMb) == 0) stringResource(R.string.mem_unit_off) else "${snap256(sizeMb)} MB"
                SettingSliderRow(
                    title = stringResource(R.string.mem_zram_size), valueText = label,
                    explanation = stringResource(R.string.mem_zram_size_exp),
                    value = sizeMb, valueRange = 0f..8192f, steps = 31,
                    onValueChange = { sizeMb = it }, enabled = !busy, testTag = "mem_zram_size"
                )
                Text(stringResource(R.string.mem_algorithm), style = MaterialTheme.typography.labelLarge)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    snap.zramAlgs.forEach { a ->
                        FilterChip(selected = alg == a, onClick = { alg = a }, label = { Text(a) }, enabled = !busy)
                    }
                }
                Button(onClick = { onApply(snap256(sizeMb), alg) }, enabled = !busy, modifier = Modifier.testTag("mem_zram_apply")) {
                    Text(stringResource(R.string.mem_apply))
                }
            }
        }
    }
}

@Composable
private fun SwapFileCard(snap: MemSnapshot, busy: Boolean, onApply: (String, Int) -> Unit) {
    val path = snap.swapFilePath ?: MemoryTuning.DEFAULT_SWAPFILE
    val curMb = (snap.swapFileKb / 1024L).toInt()
    var sizeMb by remember(snap.swapFileKb) { mutableFloatStateOf(curMb.toFloat()) }
    EcuCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.mem_title_swapfile), style = MaterialTheme.typography.titleMedium)
            Text(
                if (snap.swapFilePath != null) stringResource(R.string.mem_swapfile_current, snap.swapFilePath, fmtKb(snap.swapFileKb))
                else stringResource(R.string.mem_swapfile_none),
                style = MaterialTheme.typography.bodySmall
            )
            SwapFileDetails(snap)
            val label = if (snap256(sizeMb) == 0) stringResource(R.string.mem_unit_off) else "${snap256(sizeMb)} MB"
            SettingSliderRow(
                title = stringResource(R.string.mem_swapfile_size), valueText = label,
                explanation = stringResource(R.string.mem_swapfile_size_exp),
                value = sizeMb, valueRange = 0f..8192f, steps = 31,
                onValueChange = { sizeMb = it }, enabled = !busy, testTag = "mem_swapfile_size"
            )
            Button(onClick = { onApply(path, snap256(sizeMb)) }, enabled = !busy, modifier = Modifier.testTag("mem_swapfile_apply")) {
                Text(stringResource(R.string.mem_apply))
            }
        }
    }
}

@Composable
private fun ZswapCard(
    snap: MemSnapshot,
    saved: ZswapSetup?,
    busy: Boolean,
    onApply: (ZswapSetup) -> Unit,
    onForget: () -> Unit,
    onRefreshStats: () -> Unit,
    onZramOff: () -> Unit
) {
    val z = snap.zswap
    var live by remember { mutableStateOf(false) }
    LaunchedEffect(live) {
        if (live) {
            while (true) {
                onRefreshStats()
                delay(2000L)
            }
        }
    }
    var enabled by remember(z.enabled) { mutableStateOf(z.enabled) }
    var comp by remember(z.compressor) { mutableStateOf(z.compressor) }
    var pool by remember(z.zpool) { mutableStateOf(z.zpool) }
    var maxPct by remember(z.maxPoolPercent) { mutableFloatStateOf(z.maxPoolPercent.toFloat().coerceIn(5f, 60f)) }
    var accPct by remember(z.acceptThresholdPercent) { mutableFloatStateOf(z.acceptThresholdPercent.toFloat().coerceIn(50f, 100f)) }
    var same by remember(z.sameFilled) { mutableStateOf(z.sameFilled ?: true) }
    var nonSame by remember(z.nonSameFilled) { mutableStateOf(z.nonSameFilled ?: true) }
    var writeback by remember(z.writeback) { mutableStateOf(z.writeback ?: true) }
    EcuCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.mem_title_zswap), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.mem_zswap_exp), style = MaterialTheme.typography.bodySmall)
            if (!z.present) {
                Text(stringResource(R.string.mem_zswap_none), style = MaterialTheme.typography.bodySmall)
            } else {
                val limit = z.poolLimitBytes(snap.totalKb)
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.mem_details), style = MaterialTheme.typography.labelLarge)
                    if (z.kernel.isNotEmpty()) DetailLine(stringResource(R.string.mem_zx_kernel), z.kernel)
                    DetailLine(
                        stringResource(R.string.mem_zx_state),
                        if (z.enabled) stringResource(R.string.mem_zx_on) else stringResource(R.string.mem_unit_off)
                    )
                    DetailLine(stringResource(R.string.mem_zx_method), "${z.compressor.ifEmpty { "?" }} · ${z.zpool.ifEmpty { "?" }}")
                    if (z.statsAvailable) {
                        LinearProgressIndicator(
                            progress = { if (limit > 0L) (z.poolBytes.toFloat() / limit.toFloat()).coerceIn(0f, 1f) else 0f },
                            modifier = Modifier.fillMaxWidth()
                        )
                        DetailLine(stringResource(R.string.mem_zx_pool), stringResource(R.string.mem_zx_pool_val, fmtBytes(z.poolBytes), fmtBytes(limit)))
                        DetailLine(stringResource(R.string.mem_zx_stored), fmtBytes(z.storedBytes))
                        DetailLine(stringResource(R.string.mem_zx_saved), fmtBytes(z.savedBytes))
                        z.ratio?.let { DetailLine(stringResource(R.string.mem_zx_ratio), String.format("%.2f : 1", it)) }
                        DetailLine(stringResource(R.string.mem_zx_same), "${z.sameFilledPages} pages")
                        DetailLine(
                            stringResource(R.string.mem_zx_written),
                            stringResource(R.string.mem_zx_written_val, z.writtenBackPages, fmtBytes(z.writtenBackPages * ZswapInfo.PAGE_BYTES))
                        )
                        DetailLine(stringResource(R.string.mem_zx_limit_hit), "${z.poolLimitHit}")
                        DetailLine(
                            stringResource(R.string.mem_zx_rejects),
                            stringResource(R.string.mem_zx_rejects_val, z.rejects, z.rejectCompressPoor, z.rejectAllocFail, z.rejectReclaimFail)
                        )
                    } else {
                        Text(stringResource(R.string.mem_zx_nostats), style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.mem_zx_live), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(checked = live, onCheckedChange = { live = it }, modifier = Modifier.testTag("mem_zswap_live"))
                }
                Text(stringResource(R.string.mem_zx_live_exp), style = MaterialTheme.typography.bodySmall)

                val zramActive = snap.zramDiskBytes > 0L
                val swapFileActive = snap.swapFilePath != null
                if (z.enabled && snap.swapTotalKb <= 0L) {
                    Text(stringResource(R.string.mem_zx_warn_noswap), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (z.enabled && zramActive) {
                    Text(
                        stringResource(if (swapFileActive) R.string.mem_zx_warn_double else R.string.mem_zx_warn_double_nofile),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                    )
                    if (swapFileActive) {
                        Button(onClick = onZramOff, enabled = !busy, modifier = Modifier.testTag("mem_zswap_zram_off")) {
                            Text(stringResource(R.string.mem_zx_zram_off))
                        }
                    }
                }
                if (z.zpool == "zbud" && (z.compressor == "zstd" || z.compressor == "deflate")) {
                    Text(stringResource(R.string.mem_zx_warn_zbud), style = MaterialTheme.typography.bodySmall)
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.mem_zx_enabled), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { enabled = it }, enabled = !busy, modifier = Modifier.testTag("mem_zswap_enabled"))
                }
                Text(stringResource(R.string.mem_zx_presets), style = MaterialTheme.typography.labelLarge)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        ZswapPreset.FAST to R.string.mem_zx_fast,
                        ZswapPreset.BALANCED to R.string.mem_zx_balanced,
                        ZswapPreset.DENSE to R.string.mem_zx_dense
                    ).forEach { (preset, res) ->
                        FilterChip(
                            selected = false,
                            onClick = {
                                val s = MemoryTuning.zswapPreset(preset, z)
                                comp = s.compressor
                                pool = s.zpool
                                maxPct = s.maxPoolPercent.toFloat().coerceIn(5f, 60f)
                                accPct = s.acceptThresholdPercent.toFloat().coerceIn(50f, 100f)
                            },
                            label = { Text(stringResource(res)) },
                            enabled = !busy
                        )
                    }
                }
                if (z.compressors.isNotEmpty()) {
                    Text(stringResource(R.string.mem_zx_comp), style = MaterialTheme.typography.labelLarge)
                    Text(stringResource(R.string.mem_zx_comp_exp), style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        z.compressors.forEach { c ->
                            FilterChip(selected = comp == c, onClick = { comp = c }, label = { Text(c) }, enabled = !busy)
                        }
                    }
                }
                if (z.zpools.isNotEmpty()) {
                    Text(stringResource(R.string.mem_zx_pool_alg), style = MaterialTheme.typography.labelLarge)
                    Text(stringResource(R.string.mem_zx_pool_alg_exp), style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        z.zpools.forEach { zp ->
                            FilterChip(selected = pool == zp, onClick = { pool = zp }, label = { Text(zp) }, enabled = !busy)
                        }
                    }
                }
                val maxN = maxPct.roundToInt()
                SettingSliderRow(
                    title = stringResource(R.string.mem_zx_max),
                    valueText = "$maxN% · ${fmtKb(snap.totalKb * maxN / 100L)}",
                    explanation = stringResource(R.string.mem_zx_max_exp),
                    value = maxPct, valueRange = 5f..60f,
                    onValueChange = { maxPct = it }, enabled = !busy, testTag = "mem_zswap_max"
                )
                SettingSliderRow(
                    title = stringResource(R.string.mem_zx_accept),
                    valueText = "${accPct.roundToInt()}%",
                    explanation = stringResource(R.string.mem_zx_accept_exp),
                    value = accPct, valueRange = 50f..100f,
                    onValueChange = { accPct = it }, enabled = !busy, testTag = "mem_zswap_accept"
                )
                if (z.sameFilled != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.mem_zx_same_sw), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Switch(checked = same, onCheckedChange = { same = it }, enabled = !busy, modifier = Modifier.testTag("mem_zswap_same"))
                    }
                    Text(stringResource(R.string.mem_zx_same_exp), style = MaterialTheme.typography.bodySmall)
                }
                if (z.nonSameFilled != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.mem_zx_nonsame_sw), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Switch(checked = nonSame, onCheckedChange = { nonSame = it }, enabled = !busy, modifier = Modifier.testTag("mem_zswap_nonsame"))
                    }
                }
                if (z.writeback != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.mem_zx_wb_sw), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Switch(checked = writeback, onCheckedChange = { writeback = it }, enabled = !busy, modifier = Modifier.testTag("mem_zswap_writeback"))
                    }
                    Text(stringResource(R.string.mem_zx_wb_exp), style = MaterialTheme.typography.bodySmall)
                    val targets = MemoryTuning.writebackTargets(snap.swapDevs)
                    val names = targets.joinToString { it.name.substringAfterLast('/') }
                    Text(
                        if (targets.isEmpty()) stringResource(R.string.mem_zx_wb_none)
                        else stringResource(R.string.mem_zx_wb_target, names),
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (writeback && targets.any { it.name.substringAfterLast('/').startsWith("zram") }) {
                        Text(
                            stringResource(R.string.mem_zx_wb_zram),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            onApply(
                                ZswapSetup(
                                    enabled = enabled, compressor = comp, zpool = pool,
                                    maxPoolPercent = maxPct.roundToInt(), acceptThresholdPercent = accPct.roundToInt(),
                                    sameFilled = if (z.sameFilled != null) same else null,
                                    nonSameFilled = if (z.nonSameFilled != null) nonSame else null,
                                    writeback = if (z.writeback != null) writeback else null
                                )
                            )
                        },
                        enabled = !busy, modifier = Modifier.testTag("mem_zswap_apply")
                    ) { Text(stringResource(R.string.mem_apply)) }
                    OutlinedButton(onClick = onForget, enabled = !busy && saved != null, modifier = Modifier.testTag("mem_zswap_forget")) {
                        Text(stringResource(R.string.mem_zx_forget))
                    }
                }
                if (saved != null) {
                    Text(stringResource(R.string.mem_zx_saved_note), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun VmCard(snap: MemSnapshot, busy: Boolean, onApply: (Int, Int, Int, Int, Int) -> Unit) {
    var swp by remember(snap.swappiness) { mutableFloatStateOf(snap.swappiness.toFloat()) }
    var vfs by remember(snap.vfsCachePressure) { mutableFloatStateOf(snap.vfsCachePressure.toFloat()) }
    var minFree by remember(snap.minFreeKb) { mutableFloatStateOf(snap.minFreeKb.toFloat().coerceIn(1024f, 65536f)) }
    var dirty by remember(snap.dirtyRatio) { mutableFloatStateOf(snap.dirtyRatio.toFloat().coerceIn(2f, 90f)) }
    var dirtyBg by remember(snap.dirtyBgRatio) { mutableFloatStateOf(snap.dirtyBgRatio.toFloat().coerceIn(1f, 90f)) }
    EcuCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.mem_title_vm), style = MaterialTheme.typography.titleMedium)
            SettingSliderRow(stringResource(R.string.mem_swappiness), "${swp.roundToInt()}", stringResource(R.string.mem_swappiness_exp),
                swp, 0f..200f, { swp = it }, enabled = !busy, testTag = "mem_swappiness")
            SettingSliderRow(stringResource(R.string.mem_vfs), "${vfs.roundToInt()}", stringResource(R.string.mem_vfs_exp),
                vfs, 1f..500f, { vfs = it }, enabled = !busy, testTag = "mem_vfs")
            SettingSliderRow(stringResource(R.string.mem_minfree), "${(minFree / 1024f).roundToInt()} MB", stringResource(R.string.mem_minfree_exp),
                minFree, 1024f..65536f, { minFree = it }, enabled = !busy, testTag = "mem_minfree")
            SettingSliderRow(stringResource(R.string.mem_dirty), "${dirty.roundToInt()}%", stringResource(R.string.mem_dirty_exp),
                dirty, 2f..90f, { dirty = it }, enabled = !busy, testTag = "mem_dirty")
            SettingSliderRow(stringResource(R.string.mem_dirty_bg), "${dirtyBg.roundToInt()}%", stringResource(R.string.mem_dirty_bg_exp),
                dirtyBg, 1f..90f, { dirtyBg = it }, enabled = !busy, testTag = "mem_dirty_bg")
            Spacer(Modifier.height(2.dp))
            Button(
                onClick = { onApply(swp.roundToInt(), vfs.roundToInt(), minFree.roundToInt(), dirty.roundToInt(), dirtyBg.roundToInt()) },
                enabled = !busy, modifier = Modifier.testTag("mem_vm_apply")
            ) { Text(stringResource(R.string.mem_apply)) }
        }
    }
}

@Composable
private fun KswapdCard(
    snap: MemSnapshot,
    prefs: KswapdPrefs,
    busy: Boolean,
    onApply: (Int, Boolean, Boolean, Int) -> Unit,
    onReset: () -> Unit
) {
    val cpus = snap.cpus
    // v5.5.3: derived lists reused across recompositions until the snapshot's daemon list actually changes.
    val memD = remember(snap.memDaemons) { snap.memDaemons.filter { it.name.startsWith("kswapd") || it.name.startsWith("kcompactd") } }
    val kswapd = remember(memD) { memD.firstOrNull { it.name.startsWith("kswapd") } }
    // Start from what the kernel reports right now; fall back to the saved choice, then to every core.
    val initial = remember(snap.memDaemons, snap.cpus, prefs.mask) {
        val live = kswapd?.let { MemoryTuning.parseCpuList(it.cpus) }.orEmpty()
        when {
            live.isNotEmpty() -> live
            prefs.mask != null -> MemoryTuning.cpusOfMask(prefs.mask)
            else -> cpus.map { it.id }.toSet()
        }
    }
    var selected by remember(initial) { mutableStateOf(initial) }
    var withCompactd by remember(prefs.kcompactd) { mutableStateOf(prefs.kcompactd) }
    var keep by remember(prefs.keep) { mutableStateOf(prefs.keep) }
    var relief by remember(prefs.relief) { mutableFloatStateOf(prefs.relief.toFloat()) }
    val groups = remember(cpus) { MemoryTuning.coreGroups(cpus) }
    EcuCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.mem_title_kswapd), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.mem_kswapd_exp), style = MaterialTheme.typography.bodySmall)
            if (memD.isEmpty()) {
                Text(stringResource(R.string.mem_kswapd_none), style = MaterialTheme.typography.bodySmall)
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.mem_details), style = MaterialTheme.typography.labelLarge)
                    memD.forEach { d ->
                        DetailLine("${d.name} (PID ${d.pid})", stringResource(R.string.mem_kswapd_on_cpus, d.cpus.ifEmpty { "?" }))
                    }
                }
            }
            CorePicker(cpus, groups, selected, busy) { selected = it }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.mem_kswapd_compactd), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Switch(checked = withCompactd, onCheckedChange = { withCompactd = it }, enabled = !busy,
                    modifier = Modifier.testTag("mem_kswapd_compactd"))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.mem_kswapd_keep), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Switch(checked = keep, onCheckedChange = { keep = it }, enabled = !busy,
                    modifier = Modifier.testTag("mem_kswapd_keep"))
            }
            Text(stringResource(R.string.mem_kswapd_keep_exp), style = MaterialTheme.typography.bodySmall)
            val reliefPct = ((relief / 5f).roundToInt() * 5).coerceIn(0, 80)
            SettingSliderRow(
                title = stringResource(R.string.mem_kswapd_relief),
                valueText = if (reliefPct == 0) stringResource(R.string.mem_unit_off) else stringResource(R.string.mem_kswapd_relief_val, reliefPct),
                explanation = stringResource(R.string.mem_kswapd_relief_exp),
                value = relief, valueRange = 0f..80f, steps = 15,
                onValueChange = { relief = it }, enabled = !busy, testTag = "mem_kswapd_relief"
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onApply(MemoryTuning.maskOf(selected), withCompactd, keep, reliefPct) },
                    enabled = !busy && selected.isNotEmpty() && cpus.isNotEmpty(),
                    modifier = Modifier.testTag("mem_kswapd_apply")
                ) { Text(stringResource(R.string.mem_apply)) }
                OutlinedButton(onClick = onReset, enabled = !busy, modifier = Modifier.testTag("mem_kswapd_reset")) {
                    Text(stringResource(R.string.mem_kswapd_reset))
                }
            }
        }
    }
}

@Composable
private fun CorePicker(
    cpus: List<com.example.governor.CpuInfo>,
    groups: List<Set<Int>>,
    selected: Set<Int>,
    busy: Boolean,
    onChange: (Set<Int>) -> Unit
) {
    if (cpus.isEmpty()) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.mem_kswapd_presets), style = MaterialTheme.typography.labelLarge)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val allIds = cpus.map { it.id }.toSet()
            FilterChip(selected = selected == allIds, onClick = { onChange(allIds) },
                label = { Text(stringResource(R.string.mem_kswapd_all)) }, enabled = !busy)
            if (groups.size >= 2) {
                groups.forEachIndexed { i, g ->
                    val name = when {
                        i == 0 -> stringResource(R.string.mem_kswapd_little)
                        i == groups.lastIndex -> stringResource(R.string.mem_kswapd_big)
                        else -> stringResource(R.string.mem_kswapd_mid)
                    }
                    FilterChip(selected = selected == g, onClick = { onChange(g) },
                        label = { Text("$name (${MemoryTuning.formatCpuList(g)})") }, enabled = !busy)
                }
            }
        }
        Text(stringResource(R.string.mem_kswapd_cores), style = MaterialTheme.typography.labelLarge)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            cpus.forEach { c ->
                val ghz = if (c.maxKhz > 0) String.format(" · %.1f GHz", c.maxKhz / 1_000_000.0) else ""
                FilterChip(
                    selected = c.id in selected,
                    onClick = { onChange(if (c.id in selected) selected - c.id else selected + c.id) },
                    label = { Text("CPU ${c.id}$ghz") },
                    enabled = !busy
                )
            }
        }
        if (selected.isEmpty()) {
            Text(stringResource(R.string.mem_kswapd_pick_one), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun ArtCard(
    snap: MemSnapshot,
    prefs: com.example.governor.ArtPrefs,
    busy: Boolean,
    onApply: (Int, Boolean) -> Unit,
    onReset: () -> Unit
) {
    val cpus = snap.cpus
    val procs = snap.memDaemons.filter { it.name.startsWith("dex2oat") || it.name.startsWith("odrefresh") }
    val initial = remember(snap.cpus, prefs.mask) {
        if (prefs.mask != null) MemoryTuning.cpusOfMask(prefs.mask) else cpus.map { it.id }.toSet()
    }
    var selected by remember(initial) { mutableStateOf(initial) }
    var keep by remember(prefs.keep) { mutableStateOf(prefs.keep) }
    val groups = remember(cpus) { MemoryTuning.coreGroups(cpus) }
    EcuCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.mem_title_art), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.mem_art_exp), style = MaterialTheme.typography.bodySmall)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.mem_details), style = MaterialTheme.typography.labelLarge)
                if (procs.isEmpty()) {
                    DetailLine(stringResource(R.string.mem_art_running), stringResource(R.string.mem_art_running_none))
                } else {
                    procs.forEach { d ->
                        DetailLine("${d.name} (PID ${d.pid})", stringResource(R.string.mem_kswapd_on_cpus, d.cpus.ifEmpty { "?" }))
                    }
                }
            }
            CorePicker(cpus, groups, selected, busy) { selected = it }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.mem_art_keep), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Switch(checked = keep, onCheckedChange = { keep = it }, enabled = !busy, modifier = Modifier.testTag("mem_art_keep"))
            }
            Text(stringResource(R.string.mem_art_keep_exp), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onApply(MemoryTuning.maskOf(selected), keep) },
                    enabled = !busy && selected.isNotEmpty() && cpus.isNotEmpty(),
                    modifier = Modifier.testTag("mem_art_apply")
                ) { Text(stringResource(R.string.mem_apply)) }
                OutlinedButton(onClick = onReset, enabled = !busy, modifier = Modifier.testTag("mem_art_reset")) {
                    Text(stringResource(R.string.mem_kswapd_reset))
                }
            }
        }
    }
}

@Composable
private fun LmkCard(
    snap: MemSnapshot,
    prefs: LmkPrefs,
    busy: Boolean,
    relaxInAppControl: Boolean,
    onApply: (LmkSettings) -> Unit,
    onReset: () -> Unit
) {
    val cur = prefs.settings
    var partial by remember(cur) { mutableFloatStateOf(cur.partialMs.toFloat()) }
    var complete by remember(cur) { mutableFloatStateOf(cur.completeMs.toFloat()) }
    var swapPct by remember(cur) { mutableFloatStateOf(cur.swapLowPct.toFloat()) }
    var swapUtil by remember(cur) { mutableFloatStateOf(cur.swapUtilMaxPct.toFloat()) }
    var thrashing by remember(cur) { mutableFloatStateOf(cur.thrashingLimit.toFloat()) }
    var downgrade by remember(cur) { mutableFloatStateOf(cur.downgradePressure.toFloat()) }
    var killTimeout by remember(cur) { mutableFloatStateOf(cur.killTimeoutMs.toFloat()) }
    var lowKb by remember(cur) { mutableFloatStateOf(cur.lowKb.toFloat()) }
    var mediumKb by remember(cur) { mutableFloatStateOf(cur.mediumKb.toFloat()) }
    var killHeaviest by remember(cur) { mutableStateOf(cur.killHeaviestTask) }
    // v5.7.1: each slider snaps to a step lmkd handles well (5 ms, 256 KB, 1 s) before it becomes a setting.
    val draft = LmkSettings(
        partialMs = (partial / 5f).roundToInt() * 5,
        completeMs = (complete / 5f).roundToInt() * 5,
        swapLowPct = swapPct.roundToInt(),
        swapUtilMaxPct = swapUtil.roundToInt(),
        thrashingLimit = thrashing.roundToInt(),
        downgradePressure = downgrade.roundToInt(),
        killTimeoutMs = (killTimeout / 1000f).roundToInt() * 1000,
        lowKb = (lowKb / 256f).roundToInt() * 256,
        mediumKb = (mediumKb / 256f).roundToInt() * 256,
        killHeaviestTask = killHeaviest
    ).normalized()
    val fill: (LmkSettings) -> Unit = { p ->
        partial = p.partialMs.toFloat()
        complete = p.completeMs.toFloat()
        swapPct = p.swapLowPct.toFloat()
        swapUtil = p.swapUtilMaxPct.toFloat()
        thrashing = p.thrashingLimit.toFloat()
        downgrade = p.downgradePressure.toFloat()
        killTimeout = p.killTimeoutMs.toFloat()
        lowKb = p.lowKb.toFloat()
        mediumKb = p.mediumKb.toFloat()
        killHeaviest = p.killHeaviestTask
    }
    EcuCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.mem_title_lmk), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.mem_lmk_exp), style = MaterialTheme.typography.bodySmall)

            val live = snap.lmk
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.mem_details), style = MaterialTheme.typography.labelLarge)
                if (!live.available) {
                    Text(stringResource(R.string.mem_lmk_unavailable), style = MaterialTheme.typography.bodySmall)
                } else {
                    LmkdTuning.KEYS.forEach { key ->
                        DetailLine(LmkLabel(key), LmkValueText(live, key))
                    }
                }
                DetailLine(
                    stringResource(R.string.mem_lmk_state),
                    stringResource(if (prefs.active) R.string.mem_lmk_state_on else R.string.mem_lmk_state_off)
                )
            }

            if (relaxInAppControl) {
                Text(
                    stringResource(R.string.mem_lmk_ac_warn),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Text(stringResource(R.string.mem_lmk_presets), style = MaterialTheme.typography.labelLarge)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    LmkSettings.STOCK to R.string.mem_lmk_stock,
                    LmkSettings.RELAXED to R.string.mem_lmk_relaxed,
                    LmkSettings.AGGRESSIVE to R.string.mem_lmk_aggressive
                ).forEach { (preset, res) ->
                    FilterChip(
                        selected = draft == preset.normalized(),
                        onClick = { fill(preset) },
                        label = { Text(stringResource(res)) },
                        enabled = !busy
                    )
                }
            }

            Text(stringResource(R.string.mem_lmk_group_pressure), style = MaterialTheme.typography.labelLarge)
            SettingSliderRow(
                title = stringResource(R.string.mem_lmk_partial),
                valueText = stringResource(R.string.mem_lmk_ms, draft.partialMs),
                explanation = stringResource(R.string.mem_lmk_partial_exp),
                value = partial, valueRange = LmkSettings.MIN_MS.toFloat()..LmkSettings.MAX_MS.toFloat(),
                onValueChange = { partial = it }, enabled = !busy, testTag = "mem_lmk_partial"
            )
            SettingSliderRow(
                title = stringResource(R.string.mem_lmk_complete),
                valueText = stringResource(R.string.mem_lmk_ms, draft.completeMs),
                explanation = stringResource(R.string.mem_lmk_complete_exp),
                value = complete, valueRange = LmkSettings.MIN_MS.toFloat()..LmkSettings.MAX_MS.toFloat(),
                onValueChange = { complete = it }, enabled = !busy, testTag = "mem_lmk_complete"
            )
            SettingSliderRow(
                title = stringResource(R.string.mem_lmk_swap),
                valueText = stringResource(R.string.mem_lmk_pct, draft.swapLowPct),
                explanation = stringResource(R.string.mem_lmk_swap_exp),
                value = swapPct, valueRange = 0f..100f,
                onValueChange = { swapPct = it }, enabled = !busy, testTag = "mem_lmk_swap"
            )
            SettingSliderRow(
                title = stringResource(R.string.mem_lmk_swap_util),
                valueText = stringResource(R.string.mem_lmk_pct, draft.swapUtilMaxPct),
                explanation = stringResource(R.string.mem_lmk_swap_util_exp),
                value = swapUtil, valueRange = 0f..100f,
                onValueChange = { swapUtil = it }, enabled = !busy, testTag = "mem_lmk_swap_util"
            )
            SettingSliderRow(
                title = stringResource(R.string.mem_lmk_thrashing),
                valueText = "${draft.thrashingLimit}",
                explanation = stringResource(R.string.mem_lmk_thrashing_exp),
                value = thrashing, valueRange = 0f..LmkSettings.MAX_THRASHING.toFloat(),
                onValueChange = { thrashing = it }, enabled = !busy, testTag = "mem_lmk_thrashing"
            )
            SettingSliderRow(
                title = stringResource(R.string.mem_lmk_downgrade),
                valueText = "${draft.downgradePressure}",
                explanation = stringResource(R.string.mem_lmk_downgrade_exp),
                value = downgrade, valueRange = 0f..LmkSettings.MAX_DOWNGRADE.toFloat(),
                onValueChange = { downgrade = it }, enabled = !busy, testTag = "mem_lmk_downgrade"
            )

            Text(stringResource(R.string.mem_lmk_group_kill), style = MaterialTheme.typography.labelLarge)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.mem_lmk_kill_heaviest), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Switch(checked = killHeaviest, onCheckedChange = { killHeaviest = it }, enabled = !busy,
                    modifier = Modifier.testTag("mem_lmk_kill_heaviest"))
            }
            Text(stringResource(R.string.mem_lmk_kill_heaviest_exp), style = MaterialTheme.typography.bodySmall)
            SettingSliderRow(
                title = stringResource(R.string.mem_lmk_kill_timeout),
                valueText = stringResource(R.string.mem_lmk_ms, draft.killTimeoutMs),
                explanation = stringResource(R.string.mem_lmk_kill_timeout_exp),
                value = killTimeout, valueRange = 0f..LmkSettings.MAX_KILL_TIMEOUT_MS.toFloat(),
                onValueChange = { killTimeout = it }, enabled = !busy, testTag = "mem_lmk_kill_timeout"
            )

            Text(stringResource(R.string.mem_lmk_group_minfree), style = MaterialTheme.typography.labelLarge)
            SettingSliderRow(
                title = stringResource(R.string.mem_lmk_low),
                valueText = stringResource(R.string.mem_lmk_mb, draft.lowKb / 1024),
                explanation = stringResource(R.string.mem_lmk_low_exp),
                value = lowKb, valueRange = 0f..LmkSettings.MAX_MIN_FREE_KB.toFloat(),
                onValueChange = { lowKb = it }, enabled = !busy, testTag = "mem_lmk_low"
            )
            SettingSliderRow(
                title = stringResource(R.string.mem_lmk_medium),
                valueText = stringResource(R.string.mem_lmk_mb, draft.mediumKb / 1024),
                explanation = stringResource(R.string.mem_lmk_medium_exp),
                value = mediumKb, valueRange = 0f..LmkSettings.MAX_MIN_FREE_KB.toFloat(),
                onValueChange = { mediumKb = it }, enabled = !busy, testTag = "mem_lmk_medium"
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onApply(draft) },
                    enabled = !busy,
                    modifier = Modifier.testTag("mem_lmk_apply")
                ) { Text(stringResource(R.string.mem_apply)) }
                OutlinedButton(
                    onClick = onReset,
                    enabled = !busy,
                    modifier = Modifier.testTag("mem_lmk_restore")
                ) { Text(stringResource(R.string.mem_lmk_restore)) }
            }
            if (prefs.active) {
                Text(stringResource(R.string.mem_lmk_saved_note), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun PriorityCard(current: SwapPriorityMode, busy: Boolean, onApply: (SwapPriorityMode) -> Unit) {
    var mode by remember(current) { mutableStateOf(current) }
    EcuCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.mem_title_priority), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.mem_priority_exp), style = MaterialTheme.typography.bodySmall)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = mode == SwapPriorityMode.ZRAM_FIRST, onClick = { mode = SwapPriorityMode.ZRAM_FIRST },
                    label = { Text(stringResource(R.string.mem_prio_zram)) }, enabled = !busy)
                FilterChip(selected = mode == SwapPriorityMode.EQUAL, onClick = { mode = SwapPriorityMode.EQUAL },
                    label = { Text(stringResource(R.string.mem_prio_equal)) }, enabled = !busy)
                FilterChip(selected = mode == SwapPriorityMode.FILE_FIRST, onClick = { mode = SwapPriorityMode.FILE_FIRST },
                    label = { Text(stringResource(R.string.mem_prio_file)) }, enabled = !busy)
            }
            Button(onClick = { onApply(mode) }, enabled = !busy, modifier = Modifier.testTag("mem_prio_apply")) {
                Text(stringResource(R.string.mem_apply))
            }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

/** v5.7.1: the display name of one lmkd key, shared by the live details and the sliders. */
@Composable
private fun LmkLabel(key: String): String = stringResource(
    when (key) {
        LmkdTuning.KEY_PARTIAL -> R.string.mem_lmk_partial
        LmkdTuning.KEY_COMPLETE -> R.string.mem_lmk_complete
        LmkdTuning.KEY_SWAP -> R.string.mem_lmk_swap
        LmkdTuning.KEY_SWAP_UTIL -> R.string.mem_lmk_swap_util
        LmkdTuning.KEY_THRASHING -> R.string.mem_lmk_thrashing
        LmkdTuning.KEY_DOWNGRADE -> R.string.mem_lmk_downgrade
        LmkdTuning.KEY_KILL_TIMEOUT -> R.string.mem_lmk_kill_timeout
        LmkdTuning.KEY_LOW -> R.string.mem_lmk_low
        LmkdTuning.KEY_MEDIUM -> R.string.mem_lmk_medium
        else -> R.string.mem_lmk_kill_heaviest
    }
)

/** v5.7.1: one current lmkd value, formatted like the matching slider (ms, %, MB or on/off). */
@Composable
private fun LmkValueText(info: LmkInfo, key: String): String {
    val raw = info.text(key) ?: return stringResource(R.string.mem_lmk_not_set_any)
    val n = raw.toIntOrNull()
    return when {
        LmkdTuning.isSwitch(key) -> stringResource(if (raw == "true" || raw == "1") R.string.mem_lmk_on else R.string.mem_lmk_off)
        key == LmkdTuning.KEY_LOW || key == LmkdTuning.KEY_MEDIUM -> stringResource(R.string.mem_lmk_mb, (n ?: 0) / 1024)
        key == LmkdTuning.KEY_SWAP || key == LmkdTuning.KEY_SWAP_UTIL -> stringResource(R.string.mem_lmk_pct, n ?: 0)
        key == LmkdTuning.KEY_PARTIAL || key == LmkdTuning.KEY_COMPLETE || key == LmkdTuning.KEY_KILL_TIMEOUT ->
            stringResource(R.string.mem_lmk_ms, n ?: 0)
        else -> raw
    }
}

@Composable
private fun ZramDetails(snap: MemSnapshot) {
    val dev = snap.swapDevs.firstOrNull { it.name.contains("zram") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.mem_details), style = MaterialTheme.typography.labelLarge)
        if (dev != null) {
            DetailLine(stringResource(R.string.mem_d_swap_used), "${fmtKb(dev.usedKb)} / ${fmtKb(dev.sizeKb)}")
            DetailLine(stringResource(R.string.mem_d_priority), "${dev.priority}")
        }
        DetailLine(stringResource(R.string.mem_d_stored), fmtBytes(snap.zramOrigBytes))
        DetailLine(stringResource(R.string.mem_d_compressed), fmtBytes(snap.zramComprBytes))
        if (snap.zramComprBytes > 0) {
            DetailLine(stringResource(R.string.mem_d_ratio), String.format("%.2f : 1", snap.zramOrigBytes.toDouble() / snap.zramComprBytes))
        }
        DetailLine(stringResource(R.string.mem_d_ram_used), fmtBytes(snap.zramMemUsedBytes))
        DetailLine(stringResource(R.string.mem_d_same), "${snap.zramSamePages} pages")
        DetailLine(stringResource(R.string.mem_d_compacted), "${snap.zramCompactedPages} pages")
        DetailLine(stringResource(R.string.mem_d_limit), if (snap.zramMemLimitBytes == 0L) stringResource(R.string.mem_unit_off) else fmtBytes(snap.zramMemLimitBytes))
    }
}

@Composable
private fun SwapFileDetails(snap: MemSnapshot) {
    val dev = snap.swapDevs.firstOrNull { it.type == "file" }
    if (dev == null) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.mem_details), style = MaterialTheme.typography.labelLarge)
        DetailLine(stringResource(R.string.mem_d_path), dev.name)
        DetailLine(stringResource(R.string.mem_d_swap_used), "${fmtKb(dev.usedKb)} / ${fmtKb(dev.sizeKb)}")
        DetailLine(stringResource(R.string.mem_d_priority), "${dev.priority}")
    }
}

@Composable
private fun BootCard(on: Boolean, onChange: (Boolean) -> Unit) {
    EcuCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.mem_boot_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Switch(checked = on, onCheckedChange = onChange, modifier = Modifier.testTag("mem_boot_switch"))
            }
            Text(stringResource(R.string.mem_boot_exp), style = MaterialTheme.typography.bodySmall)
        }
    }
}
