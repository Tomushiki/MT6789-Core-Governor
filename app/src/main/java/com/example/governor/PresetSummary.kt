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

package com.example.governor

import com.example.model.GovernorConfig
import com.example.model.HardwareSpec
import com.example.model.ModeProfile
import com.example.model.ThrottleCurveShape
import java.util.Locale

/** One CPU cluster or the GPU: the range a preset allows, and the full range the hardware offers. */
data class PresetRangeRow(
    val policyId: Int,
    val name: String,
    val allowedMinKhz: Long,
    val allowedMaxKhz: Long,
    val availMinKhz: Long,
    val availMaxKhz: Long
)

data class PresetModeSummary(
    val cpu: List<PresetRangeRow>,
    val gpu: PresetRangeRow?,
    val headroomPct: Float,
    val gpuHeadroomPct: Float,
    val launchBurst: Boolean,
    val launchBurstMs: Long
)

data class PresetSummary(
    val pollMs: Long,
    val normal: PresetModeSummary,
    val game: PresetModeSummary,
    val throttleEnabled: Boolean,
    val throttleStartC: Float,
    val throttleFullC: Float,
    val throttleCurve: ThrottleCurveShape,
    val cpuMaxReductionPct: Float,
    val gpuMaxReductionPct: Float,
    val powerLimitEnabled: Boolean,
    val powerLimitWatts: Float
)

/** Pure helpers that turn a preset's config into what the Presets page shows. No Android, no I/O. */
object PresetSummarizer {

    fun summarize(config: GovernorConfig, hw: HardwareSpec): PresetSummary =
        PresetSummary(
            pollMs = config.pollIntervalMs,
            normal = modeSummary(config.normalMode, hw),
            game = modeSummary(config.gameMode, hw),
            throttleEnabled = config.tempThrottle.enabled,
            throttleStartC = config.tempThrottle.startTempC,
            throttleFullC = config.tempThrottle.fullTempC,
            throttleCurve = config.tempThrottle.curveShape,
            cpuMaxReductionPct = config.tempThrottle.cpuMaxReductionPct,
            gpuMaxReductionPct = config.tempThrottle.gpuMaxReductionPct,
            powerLimitEnabled = config.powerThrottle.enabled && config.phoenixBoostEnabled,
            powerLimitWatts = config.powerThrottle.limitWatts
        )

    private fun modeSummary(mode: ModeProfile, hw: HardwareSpec): PresetModeSummary {
        val cpuRows = hw.cpuPolicies
            .sortedBy { it.policyId }
            .mapNotNull { p ->
                val freqs = p.availableFreqsKhz
                if (freqs.isEmpty()) return@mapNotNull null
                val availMin = freqs.minOrNull() ?: return@mapNotNull null
                val availMax = freqs.maxOrNull() ?: return@mapNotNull null
                val range = mode.cpuRangesKhz[p.policyId]
                val lo = (range?.minKhz ?: availMin).coerceIn(availMin, availMax)
                val hi = (range?.maxKhz ?: availMax).coerceIn(lo, availMax)
                PresetRangeRow(p.policyId, p.name, lo, hi, availMin, availMax)
            }
        val gpuFreqs = hw.gpu.availableFreqsKhz
        val gpuRow = if (gpuFreqs.isEmpty()) null else {
            val availMin = gpuFreqs.minOrNull() ?: 0L
            val availMax = gpuFreqs.maxOrNull() ?: 0L
            val lo = (mode.gpuRangeKhz?.minKhz ?: availMin).coerceIn(availMin, availMax)
            val hi = (mode.gpuRangeKhz?.maxKhz ?: availMax).coerceIn(lo, availMax)
            PresetRangeRow(-1, "GPU", lo, hi, availMin, availMax)
        }
        return PresetModeSummary(
            cpu = cpuRows,
            gpu = gpuRow,
            headroomPct = mode.headroomPct,
            gpuHeadroomPct = mode.gpuHeadroomPct,
            launchBurst = mode.launchBurstEnabled && mode.launchBurstDurationMs > 0L,
            launchBurstMs = mode.launchBurstDurationMs
        )
    }

    /** "2.40 GHz" from 1 GHz up, otherwise "850 MHz". */
    fun formatKhz(khz: Long): String =
        if (khz >= 1_000_000L) String.format(Locale.US, "%.2f GHz", khz / 1_000_000.0)
        else String.format(Locale.US, "%d MHz", khz / 1000L)

    /** One-line headline for the collapsed card: the highest allowed clocks and the main limits. */
    fun headline(summary: PresetSummary): String {
        val parts = mutableListOf<String>()
        val bigCpu = summary.normal.cpu.maxByOrNull { it.allowedMaxKhz }
        if (bigCpu != null) parts += "CPU ${formatKhz(bigCpu.allowedMaxKhz)}"
        summary.normal.gpu?.let { parts += "GPU ${formatKhz(it.allowedMaxKhz)}" }
        if (summary.powerLimitEnabled) parts += String.format(Locale.US, "%.1f W", summary.powerLimitWatts)
        if (summary.throttleEnabled) {
            parts += String.format(Locale.US, "%d-%d\u00B0C", summary.throttleStartC.toInt(), summary.throttleFullC.toInt())
        }
        return parts.joinToString(" \u00B7 ")
    }
}
