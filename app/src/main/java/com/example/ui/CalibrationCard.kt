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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.benchmark.BenchUiState
import com.example.benchmark.BenchmarkController
import com.example.benchmark.CalProblem
import com.example.benchmark.CalibrationProfile
import com.example.benchmark.CalibrationStore
import com.example.governor.PowerModel
import com.example.ui.components.EcuCard
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@Composable
fun CalibrationCard(controller: BenchmarkController, state: BenchUiState) {
    EcuCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cal_title), style = MaterialTheme.typography.titleSmall)
            Note(stringResource(R.string.cal_intro))
            state.calProblem?.let { Note(stringResource(R.string.cal_invalid, stringResource(problemText(it))), error = true) }
            if (state.restoreFailed) Note(stringResource(R.string.cal_restore_failed), error = true)
            if (state.calibrating) {
                state.blockers.forEach { Note(stringResource(blockerText(it)), error = true) }
                state.lastAbort?.let { Note(stringResource(R.string.bench_stopped, stringResource(abortText(it))), error = true) }
            }
            val profile = state.calibration
            if (profile == null) Note(stringResource(R.string.cal_none)) else ProfileSummary(profile)
            if (state.running && state.calibrating) CalibrationProgress(controller, state)
            else CalibrationActions(controller, state)
        }
    }
    if (state.offerClear) {
        ConfirmDialog(R.string.cal_clear, R.string.cal_offer_clear, controller::dismissClearOffer, controller::clearModelSamples)
    }
}

@Composable
private fun Note(text: String, error: Boolean = false) {
    val color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
private fun ProfileSummary(p: CalibrationProfile) {
    val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(p.createdMs))
    Note(stringResource(R.string.cal_status, date, p.idleMw.toInt(), p.pointCount, p.clampedCount, p.combinedErrorPct.toInt()))
    p.components.forEach { (id, points) ->
        Note(id)
        points.forEach {
            val score = if (it.score.isNaN()) "—" else String.format(Locale.getDefault(), "%.0f", it.score)
            val eff = if (it.perWatt.isNaN()) "—" else String.format(Locale.getDefault(), "%.0f", it.perWatt)
            Note(stringResource(R.string.cal_point, it.achievedMhz, score, it.mw.toInt(), eff) + if (it.clamped) " *" else "")
        }
        val perClock = p.perGhz(id).let { if (it.isNaN()) "—" else String.format(Locale.getDefault(), "%.1f", it) }
        if (id == "gpu") Note(stringResource(R.string.cal_perclock_gpu, perClock))
        else Note(stringResource(R.string.cal_perclock_cpu, id, perClock))
    }
    p.halfShare.forEach { (id, share) -> Note(stringResource(R.string.cal_half, id, (share * 100f).toInt())) }
    p.combined.forEach {
        Note(stringResource(R.string.cal_mix_row, it.clockPct, it.loadPct, it.gpuClockPct, it.gpuLoadPct, it.measuredMw.toInt(), it.predictedMw.toInt()))
    }
    if (p.clampedCount > 0) Note(stringResource(R.string.cal_clamped_note))
    if (p.ignoredSafety) Note(stringResource(R.string.bench_marked_unsafe), error = true)
}

@Composable
private fun CalibrationProgress(controller: BenchmarkController, state: BenchUiState) {
    // A still bar on purpose: an animation would add GPU load to the measurement.
    val fraction = if (state.steps > 0) (state.step - 1f) / state.steps else 0f
    LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
    val phase = when (state.testKey) {
        "idle" -> stringResource(R.string.cal_phase_idle)
        "gpu" -> stringResource(R.string.bench_gpu)
        "both" -> stringResource(R.string.cal_phase_both)
        else -> state.testKey
    }
    Note(stringResource(R.string.bench_progress, state.step, state.steps, phase))
    if (state.coolingDown) Note(stringResource(R.string.bench_cooling))
    OutlinedButton(onClick = controller::cancel, modifier = Modifier.fillMaxWidth().testTag("cal_cancel")) {
        Text(stringResource(R.string.bench_cancel))
    }
}

@Composable
private fun CalibrationActions(controller: BenchmarkController, state: BenchUiState) {
    var confirmClear by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    Button(onClick = { controller.startCalibration() }, enabled = !state.running, modifier = Modifier.fillMaxWidth().testTag("cal_start")) {
        Text(stringResource(R.string.cal_start))
    }
    OutlinedButton(onClick = { controller.startCalibration(extended = true) }, enabled = !state.running, modifier = Modifier.fillMaxWidth().testTag("cal_start_extended")) {
        Text(stringResource(R.string.cal_start_extended))
    }
    val m = state.model
    Note(
        stringResource(
            R.string.cal_limits, m.samples, PowerModel.MAX_COUNT, m.buckets,
            PowerModel.MAX_GLOBAL_BUCKETS + PowerModel.MAX_SCENARIOS * PowerModel.MAX_SCENARIO_BUCKETS,
            m.scenarios, PowerModel.MAX_SCENARIOS, ((m.bytes + 1023) / 1024).toInt(), PowerModel.MAX_FILE_BYTES / 1024,
            CalibrationStore.MAX_PROFILES, CalibrationStore.MAX_FILE_BYTES / 1024
        )
    )
    TextButton(onClick = { confirmClear = true }, enabled = !state.running) { Text(stringResource(R.string.cal_clear)) }
    if (state.calibration != null) {
        TextButton(onClick = { confirmRemove = true }, enabled = !state.running) { Text(stringResource(R.string.cal_remove)) }
    }
    if (confirmClear) ConfirmDialog(R.string.cal_clear, R.string.cal_clear_confirm, { confirmClear = false }, controller::clearModelSamples)
    if (confirmRemove) ConfirmDialog(R.string.cal_remove, R.string.cal_remove_confirm, { confirmRemove = false }, controller::removeCalibration)
}

@Composable
private fun ConfirmDialog(title: Int, body: Int, onClose: () -> Unit, onYes: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(body)) },
        confirmButton = { TextButton(onClick = { onYes(); onClose() }) { Text(stringResource(R.string.bench_confirm)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.bench_cancel)) } }
    )
}

private fun problemText(p: CalProblem): Int = when (p) {
    CalProblem.NO_POWER -> R.string.cal_bad_power
    CalProblem.NO_GPU_CONTROL -> R.string.cal_bad_gpu
    CalProblem.WRITE_FAILED -> R.string.cal_bad_write
    CalProblem.UNSTABLE_IDLE -> R.string.cal_bad_idle
    CalProblem.TOO_FEW_POINTS -> R.string.cal_bad_points
    CalProblem.NOT_PINNED -> R.string.cal_bad_pin
    CalProblem.BELOW_NOISE -> R.string.cal_bad_noise
    CalProblem.COMBINED_MISMATCH -> R.string.cal_bad_combined
}
