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

import com.example.model.HeatZone
import com.example.model.TempThrottleConfig
import com.example.model.ThrottleCurveShape
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * v5.3.1 thermal arbiter (pure, no Android dependencies).
 *
 * Three jobs:
 *  1. Tell apart a hot CPU, a hot GPU and a hot whole system, and cut the hot part hardest. The neighbour only
 *     gets a share ([NEIGHBOR_SPILL]) of that cut, because the two share one die and one heat path.
 *  2. Hard safety cutoff per component: at or above the cutoff the component is forced to the safety floor
 *     and stays there until it has cooled [CUTOFF_RELEASE_C] below it.
 *  3. The agreement step ([merge]): the thermal cut and the power cut are combined, not "lowest wins". The
 *     stronger side sets the base and the weaker side still adds a share, so both are heard.
 */
object ThermalArbiter {
    const val NEIGHBOR_SPILL = 0.4f
    /** A part counts as "leading" when its heat is within this of the hottest. */
    const val LEAD_MARGIN = 0.10f
    const val CUTOFF_RELEASE_C = 5f
    const val MIN_CUTOFF_C = 70f
    const val MAX_CUTOFF_C = 95f
    private const val VALID_MAX_C = 150f
    private const val ZONE_MIN_HEAT = 0.02f

    /** v5.4.8: how long a temperature has to stay at/above the cutoff before the floor is slammed. */
    const val DEFAULT_CUTOFF_DWELL_MS = 1_500L

    data class State(
        val cpuCapPct: Float = 100f,
        val gpuCapPct: Float = 100f,
        val cpuPeakC: Float = 0f,
        val gpuPeakC: Float = 0f,
        val cpuCutoff: Boolean = false,
        val gpuCutoff: Boolean = false,
        /** v5.4.8: when the CPU/GPU first read at or above its cutoff (dwell timer), -1 when below. */
        val cpuHotSinceMs: Long = -1L,
        val gpuHotSinceMs: Long = -1L
    )

    data class Result(
        val state: State,
        /** Component-derived thermal caps (100 = no cut). The system-sensor cap is separate; the engine takes the lower. */
        val cpuCapPct: Float,
        val gpuCapPct: Float,
        val zone: HeatZone,
        val cpuHeat: Float,
        val gpuHeat: Float,
        val sysHeat: Float,
        /** 0..1: the hottest of the three, used to make the power side react earlier when things are warming up. */
        val pressure: Float
    ) {
        val cpuCutoffActive: Boolean get() = state.cpuCutoff
        val gpuCutoffActive: Boolean get() = state.gpuCutoff
    }

    fun shape(curve: ThrottleCurveShape, normalized: Float): Float = when (curve) {
        ThrottleCurveShape.LINEAR -> normalized
        ThrottleCurveShape.GENTLE -> normalized.pow(2f)
        ThrottleCurveShape.AGGRESSIVE -> sqrt(normalized)
    }

    private fun valid(tempC: Float) = tempC > 0f && tempC < VALID_MAX_C

    private fun cutoffOf(v: Float) = v.coerceIn(MIN_CUTOFF_C, MAX_CUTOFF_C)

    /** Same latch as the system curve: stay at the recent peak until the temperature has fallen by the hysteresis. */
    private fun latch(tempC: Float, peakC: Float, hysteresisC: Float): Pair<Float, Float> {
        val effective = when {
            tempC >= peakC -> tempC
            tempC <= peakC - hysteresisC -> tempC + hysteresisC * 0.1f
            else -> peakC
        }
        val nextPeak = when {
            tempC >= peakC -> tempC
            tempC <= peakC - hysteresisC -> tempC
            else -> peakC
        }
        return effective to nextPeak
    }

    fun step(
        prev: State,
        cpuTempC: Float,
        gpuTempC: Float,
        systemTempC: Float,
        cfg: TempThrottleConfig,
        safetyFloorPct: Float,
        isChargingOrPlugged: Boolean,
        /**
         * v5.4.8: false when the sample is a repeated, out-of-date value (see SensorFreshness). A stale sample
         * can never *start* a cutoff, and is never used to *release* one either.
         */
        cpuSampleFresh: Boolean = true,
        gpuSampleFresh: Boolean = true,
        /** v5.4.8: false when the sample is unchanged, so its cap is not integrated again. */
        cpuSampleChanged: Boolean = true,
        gpuSampleChanged: Boolean = true,
        /** v5.4.8: control ticks this CPU/GPU sample spans (see [GovernorMath.timeScaledAlpha]). */
        cpuSampleTicks: Float = 1f,
        gpuSampleTicks: Float = 1f,
        /** Timestamp of this tick, used for the dwell timer. */
        nowMs: Long = 0L,
        /** Time the temperature has to hold at/above the cutoff before the floor is slammed. 0 = immediate. */
        cutoffDwellMs: Long = 0L
    ): Result {
        // The hard safety cutoff stays on even when temperature throttling is switched off; only the cuts below need [enabled].
        val offset = if (isChargingOrPlugged && cfg.chargingAware) cfg.chargingStartOffsetC.coerceIn(0f, 5f) else 0f

        // System heat: same band as the main curve, no smoothing (only used to pick the zone and the pressure).
        val sysStart = (cfg.startTempC - offset).coerceAtLeast(20f)
        val sysFull = cfg.fullTempC.coerceAtLeast(sysStart + 1f)
        val sysHeat = if (cfg.enabled && valid(systemTempC)) ((systemTempC - sysStart) / (sysFull - sysStart)).coerceIn(0f, 1f) else 0f

        val cpuCutoffC = cutoffOf(cfg.cpuCutoffC)
        val gpuCutoffC = cutoffOf(cfg.gpuCutoffC)

        // Hard cutoffs (latched with a release band, started only by a fresh sample held for the dwell time).
        val cpuOk = valid(cpuTempC)
        val gpuOk = valid(gpuTempC)
        val dwellActive = nowMs > 0L && cutoffDwellMs > 0L
        val cpuHotSince = when {
            !cpuOk || cpuTempC < cpuCutoffC -> -1L
            // A stale sample may keep an already latched cutoff, but cannot start a dwell timer.
            prev.cpuHotSinceMs < 0L && !cpuSampleFresh -> -1L
            prev.cpuHotSinceMs < 0L -> nowMs
            else -> prev.cpuHotSinceMs
        }
        val gpuHotSince = when {
            !gpuOk || gpuTempC < gpuCutoffC -> -1L
            prev.gpuHotSinceMs < 0L && !gpuSampleFresh -> -1L
            prev.gpuHotSinceMs < 0L -> nowMs
            else -> prev.gpuHotSinceMs
        }
        val cpuCut = when {
            !cpuOk -> false
            cpuTempC >= cpuCutoffC ->
                prev.cpuCutoff || !cpuSampleFresh || !dwellActive ||
                    (cpuHotSince >= 0L && nowMs - cpuHotSince >= cutoffDwellMs)
            cpuTempC <= cpuCutoffC - CUTOFF_RELEASE_C -> !cpuSampleFresh && prev.cpuCutoff
            else -> prev.cpuCutoff
        }
        val gpuCut = when {
            !gpuOk -> false
            gpuTempC >= gpuCutoffC ->
                prev.gpuCutoff || !gpuSampleFresh || !dwellActive ||
                    (gpuHotSince >= 0L && nowMs - gpuHotSince >= cutoffDwellMs)
            gpuTempC <= gpuCutoffC - CUTOFF_RELEASE_C -> !gpuSampleFresh && prev.gpuCutoff
            else -> prev.gpuCutoff
        }

        // Component heat: from the component start up to its own cutoff.
        var cpuHeat = 0f
        var gpuHeat = 0f
        var cpuPeak = prev.cpuPeakC
        var gpuPeak = prev.gpuPeakC
        if (cfg.enabled && cfg.zoneAware) {
            val compStart = (cfg.componentStartC - offset).coerceAtLeast(20f)
            // v5.4.8: both parts share one temperature span, so their heats are comparable. Normalising
            // each over its own cutoff made the same temperature read hotter on the part with the lower
            // cutoff, which then won the zone and got cut hardest for no physical reason.
            val sharedSpan = (maxOf(cpuCutoffC, gpuCutoffC) - compStart).coerceAtLeast(5f)
            if (cpuOk) {
                val (eff, peak) = latch(cpuTempC, prev.cpuPeakC, cfg.hysteresisC)
                cpuPeak = peak
                cpuHeat = ((eff - compStart) / sharedSpan).coerceIn(0f, 1f)
            }
            if (gpuOk) {
                val (eff, peak) = latch(gpuTempC, prev.gpuPeakC, cfg.hysteresisC)
                gpuPeak = peak
                gpuHeat = ((eff - compStart) / sharedSpan).coerceIn(0f, 1f)
            }
        }
        // A latched cutoff always counts as fully hot, so the neighbour keeps its share of the cut while it holds.
        if (cfg.enabled && cpuCut) cpuHeat = 1f
        if (cfg.enabled && gpuCut) gpuHeat = 1f

        // Cuts: own heat in full, neighbour's heat as a share.
        val cpuRed = cfg.cpuMaxReductionPct
        val gpuRed = cfg.gpuMaxReductionPct
        val cpuOwn = cpuRed * shape(cfg.curveShape, cpuHeat)
        val gpuOwn = gpuRed * shape(cfg.curveShape, gpuHeat)
        val cpuFromGpu = cpuRed * shape(cfg.curveShape, gpuHeat) * NEIGHBOR_SPILL
        val gpuFromCpu = gpuRed * shape(cfg.curveShape, cpuHeat) * NEIGHBOR_SPILL
        val targetCpu = (100f - max(cpuOwn, cpuFromGpu)).coerceIn(safetyFloorPct, 100f)
        val targetGpu = (100f - max(gpuOwn, gpuFromCpu)).coerceIn(safetyFloorPct, 100f)

        // v5.4.8: each part is smoothed with its own sample's time span, so a slow sensor keeps the
        // filter's wall-time constant instead of reacting once per its cadence.
        val baseAlpha = cfg.reactionSpeed.coerceIn(0.05f, 1.0f)
        val alphaCpu = GovernorMath.timeScaledAlpha(baseAlpha, cpuSampleTicks)
        val alphaGpu = GovernorMath.timeScaledAlpha(baseAlpha, gpuSampleTicks)
        var nextCpu = if (cpuSampleChanged) {
            (prev.cpuCapPct + (targetCpu - prev.cpuCapPct) * alphaCpu).coerceIn(safetyFloorPct, 100f)
        } else {
            prev.cpuCapPct.coerceIn(safetyFloorPct, 100f)
        }
        var nextGpu = if (gpuSampleChanged) {
            (prev.gpuCapPct + (targetGpu - prev.gpuCapPct) * alphaGpu).coerceIn(safetyFloorPct, 100f)
        } else {
            prev.gpuCapPct.coerceIn(safetyFloorPct, 100f)
        }
        // The safety cutoff is instant: no smoothing.
        if (cpuCut) nextCpu = safetyFloorPct.coerceIn(0f, 100f)
        if (gpuCut) nextGpu = safetyFloorPct.coerceIn(0f, 100f)

        val pressure = max(sysHeat, max(cpuHeat, gpuHeat))
        return Result(
            state = State(
                cpuCapPct = nextCpu,
                gpuCapPct = nextGpu,
                cpuPeakC = cpuPeak,
                gpuPeakC = gpuPeak,
                cpuCutoff = cpuCut,
                gpuCutoff = gpuCut,
                cpuHotSinceMs = cpuHotSince,
                gpuHotSinceMs = gpuHotSince
            ),
            cpuCapPct = nextCpu,
            gpuCapPct = nextGpu,
            zone = classify(cpuHeat, gpuHeat, sysHeat),
            cpuHeat = cpuHeat,
            gpuHeat = gpuHeat,
            sysHeat = sysHeat,
            pressure = pressure
        )
    }

    /** Hot CPU, hot GPU, or the whole system (system sensor leading, or CPU and GPU both leading). */
    fun classify(cpuHeat: Float, gpuHeat: Float, sysHeat: Float): HeatZone {
        val top = max(cpuHeat, max(gpuHeat, sysHeat))
        if (top < ZONE_MIN_HEAT) return HeatZone.NONE
        val cpuLead = cpuHeat >= top - LEAD_MARGIN
        val gpuLead = gpuHeat >= top - LEAD_MARGIN
        val sysLead = sysHeat >= top - LEAD_MARGIN
        return when {
            sysLead || (cpuLead && gpuLead) -> HeatZone.SYSTEM
            cpuLead -> HeatZone.CPU
            else -> HeatZone.GPU
        }
    }

    /**
     * The agreement step. Both caps are turned into cuts (100 - cap). The stronger cut sets the base and the weaker
     * one adds [blend] of itself, fading out as the total nears the safety floor so it can never overshoot it.
     * blend = 0 gives the old behaviour (the lower cap wins alone).
     */
    fun merge(thermalCapPct: Float, powerCapPct: Float, floorPct: Float, blend: Float): Float {
        val tCut = (100f - thermalCapPct).coerceAtLeast(0f)
        val pCut = (100f - powerCapPct).coerceAtLeast(0f)
        val major = max(tCut, pCut)
        val minor = min(tCut, pCut)
        val room = (100f - floorPct).coerceAtLeast(1f)
        val fade = (1f - major / room).coerceIn(0f, 1f)
        val cut = major + blend.coerceIn(0f, 1f) * minor * fade
        return (100f - cut).coerceIn(floorPct, 100f)
    }

    /** True when the thermal side is the one holding the clocks down (the power controller should then not wind up or release). */
    fun thermalIsHolding(thermalCapPct: Float, powerCapPct: Float): Boolean {
        val tCut = 100f - thermalCapPct
        val pCut = 100f - powerCapPct
        return tCut > 0.5f && tCut >= pCut - 0.5f
    }
}
