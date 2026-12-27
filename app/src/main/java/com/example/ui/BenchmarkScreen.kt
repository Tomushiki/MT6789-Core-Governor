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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.benchmark.AbortReason
import com.example.benchmark.BenchKind
import com.example.benchmark.GpuPeak
import com.example.benchmark.BenchMode
import com.example.benchmark.BenchRun
import com.example.benchmark.BenchUiState
import com.example.benchmark.BenchmarkController
import com.example.benchmark.BenchmarkHistory
import com.example.benchmark.BenchmarkRules
import com.example.benchmark.Blocker
import com.example.benchmark.TestResult
import com.example.ui.components.EcuCard
import com.example.ui.components.PhoenixWavyProgress
import com.example.ui.components.SettingSwitchRow
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BenchmarkScreen(
    controller: BenchmarkController,
    cpuMaxC: Float,
    gpuMaxC: Float,
    modifier: Modifier = Modifier
) {
    val state by controller.state.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableStateOf<List<Long>>(emptyList()) }
    LaunchedEffect(controller) { controller.refresh() }
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        RunCard(controller, state, cpuMaxC.coerceIn(70f, 95f), gpuMaxC.coerceIn(70f, 95f))
        CalibrationCard(controller, state)
        CompareCard(state.history, selected)
        HistoryHeader(controller, state)
        state.history.forEach { run ->
            ResultCard(run, run.startedMs in selected) {
                selected = if (run.startedMs in selected) selected - run.startedMs
                else (selected + run.startedMs).takeLast(2)
            }
        }
        Spacer(Modifier.height(72.dp))
    }
}

@Composable
private fun Body(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Warning(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun Title(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun RunCard(controller: BenchmarkController, state: BenchUiState, cpuMaxC: Float, gpuMaxC: Float) {
    EcuCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Title(stringResource(R.string.bench_title))
            Body(stringResource(R.string.bench_intro))
            if (state.running && !state.calibrating) Progress(controller, state)
            else Setup(controller, state, cpuMaxC, gpuMaxC)
        }
    }
}

@Composable
private fun Setup(controller: BenchmarkController, state: BenchUiState, cpuMaxC: Float, gpuMaxC: Float) {
    Body(stringResource(R.string.bench_peak_desc))
    if (!state.ignoreThermal) Body(stringResource(R.string.bench_limits, cpuMaxC, gpuMaxC, BenchmarkRules.BATTERY_ABORT_C))
    Body(
        stringResource(
            R.string.bench_needs, BenchmarkRules.MIN_BATTERY_PCT, cpuMaxC - BenchmarkRules.COOL_MARGIN_C,
            gpuMaxC - BenchmarkRules.COOL_MARGIN_C, BenchmarkRules.BATTERY_START_C
        )
    )
    IgnoreThermalSwitch(controller, state.ignoreThermal)
    if (!state.calibrating) {
        state.blockers.forEach { Warning(stringResource(blockerText(it))) }
        state.lastAbort?.let { Warning(stringResource(R.string.bench_stopped, stringResource(abortText(it)))) }
    }
    Button(onClick = { controller.start() }, enabled = !state.running, modifier = Modifier.fillMaxWidth().testTag("bench_start")) {
        Text(stringResource(R.string.bench_start))
    }
}

@Composable
private fun IgnoreThermalSwitch(controller: BenchmarkController, checked: Boolean) {
    var confirm by remember { mutableStateOf(false) }
    SettingSwitchRow(
        title = stringResource(R.string.bench_ignore),
        explanation = stringResource(R.string.bench_ignore_desc),
        checked = checked,
        onCheckedChange = { on -> if (on) confirm = true else controller.setIgnoreThermal(false) },
        testTag = "bench_ignore"
    )
    if (confirm) {
        Confirm(stringResource(R.string.bench_ignore), stringResource(R.string.bench_ignore_confirm), { confirm = false }) {
            controller.setIgnoreThermal(true)
        }
    }
}

@Composable
private fun Confirm(title: String, body: String, onClose: () -> Unit, onYes: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { TextButton(onClick = { onYes(); onClose() }) { Text(stringResource(R.string.bench_confirm)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.bench_cancel)) } }
    )
}

@Composable
private fun Progress(controller: BenchmarkController, state: BenchUiState) {
    if (state.steps > 0) {
        Title(stringResource(R.string.bench_progress, state.step, state.steps, testName(state.testKey)))
    }
    PhoenixWavyProgress(progress = if (state.steps > 0) (state.step - 1f) / state.steps else null)
    if (state.coolingDown) Body(stringResource(R.string.bench_cooling))
    Body(
        stringResource(
            R.string.bench_live, number(state.env.cpuC, "%.0f"), number(state.env.gpuC, "%.0f"),
            number(state.env.batteryC, "%.1f"), number(state.watts, "%.2f")
        )
    )
    OutlinedButton(onClick = controller::cancel, modifier = Modifier.fillMaxWidth().testTag("bench_cancel")) {
        Text(stringResource(R.string.bench_cancel))
    }
}

@Composable
private fun HistoryHeader(controller: BenchmarkController, state: BenchUiState) {
    var confirm by remember { mutableStateOf(false) }
    Title(stringResource(R.string.bench_history))
    Body(
        stringResource(
            R.string.bench_history_limits, state.history.size, BenchmarkHistory.MAX_RUNS,
            ((state.historyBytes + 1023) / 1024).toInt(), BenchmarkHistory.MAX_FILE_BYTES / 1024
        )
    )
    if (state.history.isEmpty()) {
        Body(stringResource(R.string.bench_empty))
    } else {
        TextButton(onClick = { confirm = true }, enabled = !state.running) { Text(stringResource(R.string.bench_clear)) }
    }
    if (confirm) {
        Confirm(stringResource(R.string.bench_clear), stringResource(R.string.bench_clear_confirm), { confirm = false }) {
            controller.clearHistory()
        }
    }
}

private fun runDate(ms: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))

private fun number(v: Float, format: String): String = if (v.isNaN()) "—" else String.format(Locale.getDefault(), format, v)

@Composable
private fun testName(key: String): String = when {
    key == "single" -> stringResource(R.string.bench_single)
    key == "all" -> stringResource(R.string.bench_all)
    key == "gpu" -> stringResource(R.string.bench_gpu)
    key == "combined" -> stringResource(R.string.bench_combined)
    key == "combined50" -> stringResource(R.string.bench_combined) + " · 50%"
    else -> stringResource(R.string.bench_cluster, key.removePrefix("cluster"))
}

@Composable
private fun ResultCard(run: BenchRun, selected: Boolean, onClick: () -> Unit) {
    EcuCard(accentBorder = if (selected) MaterialTheme.colorScheme.primary else null) {
        Column(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Title(runDate(run.startedMs))
            Body(stringResource(if (run.mode == BenchMode.MY_SETTINGS) R.string.bench_mode_mine else R.string.bench_mode_free))
            Body("${run.appVersion} · ${run.kernel}")
            if (run.ignoredSafety) Warning(stringResource(R.string.bench_marked_unsafe))
            run.abort?.let { Warning(stringResource(R.string.bench_stopped, stringResource(abortText(it)))) }
            run.results.forEach { ResultRow(it) }
            if (run.abort == null && run.results.any { !it.verified }) Warning(stringResource(R.string.bench_no_total))
            if (!run.totalScore.isNaN()) Title(stringResource(R.string.bench_total, number(run.totalScore, "%.0f")))
        }
    }
}

@Composable
private fun ResultRow(r: TestResult) {
    Title("${testName(r.key)}: ${number(r.score, "%.0f")}")
    if (r.kind == BenchKind.CPU_GPU) Body(stringResource(R.string.bench_gpu_score, number(r.gpuScore, "%.0f")))
    val clocks = r.clocksMhz.entries.joinToString(" · ") { "${it.key} ${it.value} MHz" }
    Body(
        stringResource(
            R.string.bench_row, clocks.ifEmpty { "—" }, number(r.watts, "%.2f"),
            number(r.perWatt, "%.1f"), number(r.peakCpuC, "%.0f"), number(r.peakGpuC, "%.0f")
        )
    )
    if (!r.pinned && r.kind != BenchKind.GPU) Warning(stringResource(R.string.bench_not_pinned))
    if (r.gpuPeak == GpuPeak.UNSUPPORTED) Warning(stringResource(R.string.bench_gpu_unsupported))
    if (r.gpuPeak == GpuPeak.FAILED) {
        Warning(stringResource(R.string.bench_gpu_failed, r.gpuTargetMhz, r.clocksMhz["gpu"] ?: 0))
    }
    if (r.powerSamples > 0) Body(stringResource(R.string.bench_power_samples, r.powerSamples, r.freshSamples))
}

/** Change from the older selected run to the newer one, test by test. */
@Composable
private fun CompareCard(history: List<BenchRun>, selected: List<Long>) {
    if (history.isEmpty()) return
    val runs = history.filter { it.startedMs in selected }.sortedBy { it.startedMs }
    if (runs.size < 2) {
        Body(stringResource(R.string.bench_compare_hint))
        return
    }
    val (old, new) = runs
    EcuCard {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Title(stringResource(R.string.bench_compare, runDate(old.startedMs), runDate(new.startedMs)))
            if (old.workload != new.workload) {
                Warning(stringResource(R.string.bench_compare_workload))
            } else {
                if (old.ignoredSafety != new.ignoredSafety) Warning(stringResource(R.string.bench_marked_unsafe))
                new.results.forEach { n ->
                    old.results.firstOrNull { it.key == n.key }?.let { o -> CompareRow(o, n) }
                }
                if (!old.totalScore.isNaN() && !new.totalScore.isNaN()) {
                    val change = (new.totalScore - old.totalScore) / old.totalScore * 100f
                    val totals = number(old.totalScore, "%.0f") + " → " + number(new.totalScore, "%.0f") + " (" + number(change, "%+.1f") + "%)"
                    Title(stringResource(R.string.bench_total, totals))
                }
            }
        }
    }
}

@Composable
private fun CompareRow(old: TestResult, new: TestResult) {
    val change = if (old.score > 0f) (new.score - old.score) / old.score * 100f else Float.NaN
    Title("${testName(new.key)}: ${number(old.score, "%.0f")} → ${number(new.score, "%.0f")} (${number(change, "%+.1f")}%)")
    if (new.kind == BenchKind.CPU_GPU) {
        Body(stringResource(R.string.bench_gpu_score, number(old.gpuScore, "%.0f") + " → " + number(new.gpuScore, "%.0f")))
    }
    Body(
        stringResource(
            R.string.bench_compare_row, number(old.watts, "%.2f"), number(new.watts, "%.2f"),
            number(old.perWatt, "%.1f"), number(new.perWatt, "%.1f")
        )
    )
}

internal fun blockerText(b: Blocker): Int = when (b) {
    Blocker.NO_ROOT -> R.string.bench_block_root
    Blocker.LOW_BATTERY -> R.string.bench_block_low
    Blocker.PLUGGED -> R.string.bench_block_plugged
    Blocker.SCREEN_OFF -> R.string.bench_abort_screen
    Blocker.CALL -> R.string.bench_abort_call
    Blocker.BATTERY_WARM -> R.string.bench_block_batt_warm
    Blocker.NOT_COOL -> R.string.bench_block_hot
    Blocker.NO_TEMP_SENSOR -> R.string.bench_abort_sensor
    Blocker.GOVERNOR_OFF -> R.string.bench_block_governor
}

internal fun abortText(a: AbortReason): Int = when (a) {
    AbortReason.CANCELLED -> R.string.bench_abort_cancel
    AbortReason.CPU_TEMP -> R.string.bench_abort_cpu
    AbortReason.GPU_TEMP -> R.string.bench_abort_gpu
    AbortReason.BATTERY_TEMP -> R.string.bench_abort_batt
    AbortReason.SENSOR_LOST -> R.string.bench_abort_sensor
    AbortReason.CHARGING -> R.string.bench_block_plugged
    AbortReason.SCREEN_OFF -> R.string.bench_abort_screen
    AbortReason.CALL -> R.string.bench_abort_call
    AbortReason.APP_LEFT -> R.string.bench_abort_left
    AbortReason.GOVERNOR_CHANGED -> R.string.bench_abort_governor
    AbortReason.ERROR -> R.string.bench_abort_error
}
