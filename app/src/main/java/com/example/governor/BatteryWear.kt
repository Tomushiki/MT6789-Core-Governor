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

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * Pure lithium-ion aging & wear attribution constants.
 *
 * All numbers are estimates derived from empirical Arrhenius + C-rate + voltage/SoC stress models.
 * No Android framework imports so all wear math runs under pure JVM unit tests.
 */
object WearConstants {
    /** Baseline cycling capacity fade per Equivalent Full Cycle (EFC) at 25 °C, moderate C-rate & DoD. */
    const val CYCLE_WEAR_PCT_PER_EFC = 0.025

    /** Baseline calendar fade per year at 25 °C and neutral state of charge. */
    const val CALENDAR_WEAR_PCT_PER_YEAR = 2.0

    const val HOURS_PER_YEAR = 365.25 * 24.0
    const val DAYS_PER_MONTH = 30.0
    const val DAY_MS = 86_400_000L
    const val MAX_RETENTION_DAYS = 90
    const val SESSION_GAP_MS = 30 * 60_000L // matches BatteryHistoryMath.SESSION_GAP_MS
    const val MAX_POWER_HOLD_MS = 3 * 60_000L // one stale power reading never drives cycle wear beyond 3 min
    const val MIN_COLLECTING_HOURS = 6.0
    const val SHRINK_PRIOR_HOURS = 120.0
    const val EFC_SCALE_WINDOW_DAYS = 2
    const val EFC_SCALE_MIN_HOURS = 12.0
    const val EFC_SCALE_MIN_POWER_EFC = 0.5
    const val EFC_SCALE_MIN = 0.6
    const val EFC_SCALE_MAX = 1.1
    const val EFC_DIFF_NOTE_RATIO = 0.30
    const val SOH_TARGET_PCT = 80f
    const val MONTHS_CAP = 60f
    const val DEFAULT_CAPACITY_WH = 19.25f // ~5000 mAh @ 3.85 V fallback when capacity is unknown

    /** Calendar aging Arrhenius activation energy (eV) and clamp (~2x per +10 C around 25 C). */
    const val CALENDAR_TEMP_EA_EV = 0.50
    const val CALENDAR_TEMP_MIN_FACTOR = 0.8
    const val CALENDAR_TEMP_MAX_FACTOR = 4.0

    /** Cycle aging uses a weaker temperature sensitivity (Ea ~0.25 eV, ~1.4x per +10 C). */
    const val CYCLE_TEMP_EA_EV = 0.25
    const val CYCLE_TEMP_MIN_FACTOR = 0.9
    const val CYCLE_TEMP_MAX_FACTOR = 2.5

    const val TEMP_REF_K = 298.15 // 25 C
    const val BOLTZMANN_EV_PER_K = 8.617333262e-5
}

enum class WearCause {
    BASELINE,
    HEAT,
    HIGH_SOC,
    LOW_SOC,
    FAST_CHARGE,
    HOT_CHARGE,
    COLD_CHARGE,
    HEAVY_DRAW,
    DEEP_CYCLES
}

enum class WearGrade { A, B, C, D, E }

enum class WearConfidence { LOW, MEDIUM, HIGH }

data class WearIntervalSample(
    val dtMs: Long,
    val pct: Int,
    val isCharging: Boolean,
    val wattsAbs: Float,
    val tempC: Float,
    val capacityWh: Float,
    val dodPct: Float = 50f
)

data class WearBreakdown(
    val baselinePct: Double = 0.0,
    val heatPct: Double = 0.0,
    val highSocPct: Double = 0.0,
    val lowSocPct: Double = 0.0,
    val fastChargePct: Double = 0.0,
    val hotChargePct: Double = 0.0,
    val coldChargePct: Double = 0.0,
    val heavyDrawPct: Double = 0.0,
    val deepCyclesPct: Double = 0.0
) {
    val totalPct: Double
        get() = baselinePct + heatPct + highSocPct + lowSocPct +
            fastChargePct + hotChargePct + coldChargePct + heavyDrawPct + deepCyclesPct

    operator fun plus(o: WearBreakdown): WearBreakdown = WearBreakdown(
        baselinePct = baselinePct + o.baselinePct,
        heatPct = heatPct + o.heatPct,
        highSocPct = highSocPct + o.highSocPct,
        lowSocPct = lowSocPct + o.lowSocPct,
        fastChargePct = fastChargePct + o.fastChargePct,
        hotChargePct = hotChargePct + o.hotChargePct,
        coldChargePct = coldChargePct + o.coldChargePct,
        heavyDrawPct = heavyDrawPct + o.heavyDrawPct,
        deepCyclesPct = deepCyclesPct + o.deepCyclesPct
    )

    fun valueFor(cause: WearCause): Double = when (cause) {
        WearCause.BASELINE -> baselinePct
        WearCause.HEAT -> heatPct
        WearCause.HIGH_SOC -> highSocPct
        WearCause.LOW_SOC -> lowSocPct
        WearCause.FAST_CHARGE -> fastChargePct
        WearCause.HOT_CHARGE -> hotChargePct
        WearCause.COLD_CHARGE -> coldChargePct
        WearCause.HEAVY_DRAW -> heavyDrawPct
        WearCause.DEEP_CYCLES -> deepCyclesPct
    }
}

data class WearStepResult(
    val efc: Double,
    val whIn: Double,
    val whOut: Double,
    val breakdown: WearBreakdown
)

data class WearDailyBucket(
    val dayIndex: Long,
    val observedMs: Long = 0L,
    val gapMs: Long = 0L,
    val gapCount: Int = 0,
    val efcSum: Double = 0.0,
    val whInSum: Double = 0.0,
    val whOutSum: Double = 0.0,
    val tempWeightedMs: Double = 0.0,
    val chargeMs: Long = 0L,
    val dischargeMs: Long = 0L,
    val hotChargeMs: Long = 0L,
    val highSocMs: Long = 0L,
    val lowSocMs: Long = 0L,
    val breakdown: WearBreakdown = WearBreakdown(),
    val socEfc: Double = 0.0
) {
    fun withAccumulated(
        dtMs: Long,
        tempC: Float,
        isCharging: Boolean,
        wattsAbs: Float,
        pct: Int,
        step: WearStepResult,
        socEfcDelta: Double = 0.0
    ): WearDailyBucket {
        val validTemp = tempC in -20f..85f
        return copy(
            observedMs = observedMs + dtMs,
            efcSum = efcSum + step.efc,
            whInSum = whInSum + step.whIn,
            whOutSum = whOutSum + step.whOut,
            tempWeightedMs = tempWeightedMs + if (validTemp) tempC.toDouble() * dtMs else 0.0,
            chargeMs = chargeMs + if (isCharging) dtMs else 0L,
            dischargeMs = dischargeMs + if (!isCharging && wattsAbs > 0.1f) dtMs else 0L,
            hotChargeMs = hotChargeMs + if (isCharging && tempC >= 40f) dtMs else 0L,
            highSocMs = highSocMs + if (pct >= 80) dtMs else 0L,
            lowSocMs = lowSocMs + if (pct < 10) dtMs else 0L,
            breakdown = breakdown + step.breakdown,
            socEfc = socEfc + socEfcDelta.coerceAtLeast(0.0)
        )
    }
}

data class WearCauseShare(
    val cause: WearCause,
    val wearPct: Float,
    val sharePct: Float
)

data class WearTip(
    val cause: WearCause,
    val estMonthlySavePct: Float
)

data class CalibrationComparison(
    val measuredWearPct: Float,
    val expectedBaselineWearPct: Float,
    val cycleCount: Int,
    val ratioVsBaseline: Float
)

data class WearReport(
    val windowDays: Int,
    val observedHours: Double,
    val gapHours: Double,
    val gapCount: Int,
    val collecting: Boolean,
    val efc: Float,
    val efcPerDay: Float,
    val socEfc: Float,
    val socEfcPerDay: Float,
    val wearPct: Float,
    val monthlyWearPct: Float,
    val yearlyWearPct: Float,
    val currentSohPct: Float,
    val sohKnown: Boolean,
    val monthsTo80: Float,
    val monthsTo80Reached: Boolean,
    val monthsTo80Capped60Plus: Boolean,
    val avgTempC: Float,
    val grade: WearGrade,
    val confidence: WearConfidence,
    val breakdown: WearBreakdown,
    val rankedCauses: List<WearCauseShare>,
    val tips: List<WearTip>,
    val calibration: CalibrationComparison?
)

data class WhatIfInputs(
    val chargeLimitPct: Int = 85,
    val chargeWatts: Float = 18f,
    val typicalTempC: Float = 32f,
    val dailyEfc: Float = 1.0f,
    val pluggedOvernight: Boolean = false,
    val capacityWh: Float = WearConstants.DEFAULT_CAPACITY_WH
)

data class WhatIfResult(
    val monthlyWearPct: Float,
    val yearlyWearPct: Float,
    val monthsTo80: Float,
    val monthsTo80Reached: Boolean,
    val monthsTo80Capped60Plus: Boolean,
    val grade: WearGrade,
    val deltaMonthlyPctVsCurrent: Float?,
    val deltaMonthsVsCurrent: Float?,
    val breakdown: WearBreakdown
)

object BatteryWearMath {

    private fun tempFactor(tempC: Float, eaEv: Double, minFactor: Double, maxFactor: Double): Double {
        if (!tempC.isFinite()) return 1.0
        val tempK = tempC.coerceIn(-20f, 80f).toDouble() + 273.15
        val exponent = (eaEv / WearConstants.BOLTZMANN_EV_PER_K) *
            (1.0 / WearConstants.TEMP_REF_K - 1.0 / tempK)
        return exp(exponent).coerceIn(minFactor, maxFactor)
    }

    /**
     * Calendar-aging Arrhenius factor centered at 25 °C (Ea ~0.5 eV, ~1.9x per +10 °C),
     * clamped 0.8..4.0. Kept under the original name for compatibility.
     */
    fun arrheniusTempFactor(tempC: Float): Double = tempFactor(
        tempC,
        WearConstants.CALENDAR_TEMP_EA_EV,
        WearConstants.CALENDAR_TEMP_MIN_FACTOR,
        WearConstants.CALENDAR_TEMP_MAX_FACTOR
    )

    /**
     * Cycle-aging temperature factor: weaker than calendar aging (Ea ~0.25 eV, ~1.4x per +10 °C),
     * clamped 0.9..2.5 so a warm discharge/charge is not double-counted as full Arrhenius heat.
     */
    fun cycleTempFactor(tempC: Float): Double = tempFactor(
        tempC,
        WearConstants.CYCLE_TEMP_EA_EV,
        WearConstants.CYCLE_TEMP_MIN_FACTOR,
        WearConstants.CYCLE_TEMP_MAX_FACTOR
    )

    /** Calendar SoC voltage stress multiplier. Returns (factor, primaryCauseOrNull). */
    fun socCalendarStress(pct: Int): Pair<Double, WearCause?> = when {
        pct >= 90 -> 2.20 to WearCause.HIGH_SOC
        pct >= 80 -> 1.55 to WearCause.HIGH_SOC
        pct >= 60 -> 1.15 to WearCause.HIGH_SOC
        pct in 10..59 -> 1.00 to null
        pct in 5..9 -> 1.35 to WearCause.LOW_SOC
        else -> 1.80 to WearCause.LOW_SOC
    }

    /** C-rate stress multiplier for charging or discharging. */
    fun cRateFactor(cRate: Double, isCharging: Boolean): Double {
        val c = cRate.coerceAtLeast(0.0)
        return if (isCharging) {
            when {
                c <= 0.5 -> 1.0
                c <= 1.0 -> 1.0 + (c - 0.5) * 0.70
                else -> (1.35 + (c - 1.0) * 0.65).coerceAtMost(2.5)
            }
        } else {
            when {
                c <= 0.5 -> 1.0
                else -> (1.0 + (c - 0.5) * 0.45).coerceAtMost(2.2)
            }
        }
    }

    fun hotChargeFactor(isCharging: Boolean, tempC: Float): Double = when {
        !isCharging -> 1.0
        tempC >= 45f -> 1.35
        tempC >= 40f -> 1.15
        else -> 1.0
    }

    fun coldChargeFactor(isCharging: Boolean, tempC: Float): Double = when {
        !isCharging -> 1.0
        tempC < 0f -> 2.80
        tempC < 10f -> 1.55
        else -> 1.0
    }

    fun highSocCycleFactor(pct: Int): Double = when {
        pct >= 90 -> 1.25
        pct >= 80 -> 1.10
        else -> 1.0
    }

    fun lowSocCycleFactor(pct: Int): Double = when {
        pct < 5 -> 1.50
        pct < 10 -> 1.25
        else -> 1.0
    }

    /** Depth-of-discharge multiplier; shallow cycling spares the electrodes while deep swings add stress. */
    fun dodFactor(dodPct: Float): Double {
        val d = dodPct.coerceIn(5f, 100f).toDouble()
        return when {
            d <= 30.0 -> 0.80
            d <= 50.0 -> 0.80 + (d - 30.0) / 20.0 * 0.15
            d <= 80.0 -> 0.95 + (d - 50.0) / 30.0 * 0.20
            else -> (1.15 + (d - 80.0) / 20.0 * 0.15).coerceAtMost(1.35)
        }
    }

    /**
     * Evaluates one time step `[sample.dtMs]` and attributes both calendar and cycle aging cleanly
     * so `breakdown.totalPct` equals the exact modeled wear.
     *
     * [efcScale] multiplies only the cycle-wear portion; the returned [WearStepResult.efc] stays the
     * raw power-based EFC so the bucket can still cross-check it against battery-percent EFC.
     */
    fun stepInterval(sample: WearIntervalSample, efcScale: Double = 1.0): WearStepResult {
        if (sample.dtMs <= 0L || sample.pct !in 0..100) {
            return WearStepResult(0.0, 0.0, 0.0, WearBreakdown())
        }
        val capWh = sample.capacityWh.takeIf { it.isFinite() && it > 1f }?.toDouble()
            ?: WearConstants.DEFAULT_CAPACITY_WH.toDouble()
        val dtHours = sample.dtMs.toDouble() / 3_600_000.0
        val tempC = if (sample.tempC.isFinite() && sample.tempC in -30f..90f) sample.tempC else 25f
        val wattsAbs = sample.wattsAbs.takeIf { it.isFinite() && it >= 0f }?.toDouble() ?: 0.0
        val safeScale = if (efcScale.isFinite() && efcScale >= 0.0) efcScale else 1.0

        val calTempF = arrheniusTempFactor(tempC)
        val cycTempF = cycleTempFactor(tempC)

        // 1) Calendar component
        val baseCal = dtHours * (WearConstants.CALENDAR_WEAR_PCT_PER_YEAR / WearConstants.HOURS_PER_YEAR)
        val (socCalF, socCalCause) = socCalendarStress(sample.pct)
        val totalCal = baseCal * calTempF * socCalF
        var calBreakdown = attributeMultiplicative(
            base = baseCal,
            total = totalCal,
            factors = listOf(
                WearCause.HEAT to calTempF,
                (socCalCause ?: WearCause.HIGH_SOC) to socCalF
            )
        )

        // 2) Cycle component: EFC = Wh moved / (2 * capacityWh)
        val whMoved = wattsAbs * dtHours
        val efc = whMoved / (2.0 * capWh)
        val whIn = if (sample.isCharging) whMoved else 0.0
        val whOut = if (!sample.isCharging) whMoved else 0.0

        val cycleEfc = efc * safeScale
        if (cycleEfc > 0.0) {
            val baseCycle = cycleEfc * WearConstants.CYCLE_WEAR_PCT_PER_EFC
            val cRate = wattsAbs / capWh
            val cRateF = cRateFactor(cRate, sample.isCharging)
            val cRateCause = if (sample.isCharging) WearCause.FAST_CHARGE else WearCause.HEAVY_DRAW
            val hotChgF = hotChargeFactor(sample.isCharging, tempC)
            val coldChgF = coldChargeFactor(sample.isCharging, tempC)
            val hiSocCycF = highSocCycleFactor(sample.pct)
            val loSocCycF = lowSocCycleFactor(sample.pct)
            val dodF = dodFactor(sample.dodPct)

            val totalCycle = baseCycle * cycTempF * cRateF * hotChgF * coldChgF * hiSocCycF * loSocCycF * dodF
            val cycBreakdown = attributeMultiplicative(
                base = baseCycle,
                total = totalCycle,
                factors = listOf(
                    WearCause.HEAT to cycTempF,
                    cRateCause to cRateF,
                    WearCause.HOT_CHARGE to hotChgF,
                    WearCause.COLD_CHARGE to coldChgF,
                    WearCause.HIGH_SOC to hiSocCycF,
                    WearCause.LOW_SOC to loSocCycF,
                    WearCause.DEEP_CYCLES to dodF
                )
            )
            calBreakdown += cycBreakdown
        }

        return WearStepResult(efc = efc, whIn = whIn, whOut = whOut, breakdown = calBreakdown)
    }

    /**
     * Conserves exact total wear across non-negative causes:
     * - When net multiplier <= 1.0 (favorable cooling / shallow cycles), total <= base goes entirely to BASELINE.
     * - When net multiplier > 1.0, BASELINE gets `base`, and `total - base` is distributed across all
     *   factors > 1.0 in proportion to `ln(factor_i)`, which sums identically to `ln(net)`.
     */
    internal fun attributeMultiplicative(
        base: Double,
        total: Double,
        factors: List<Pair<WearCause, Double>>
    ): WearBreakdown {
        if (total <= 0.0) return WearBreakdown()
        if (total <= base) {
            return WearBreakdown(baselinePct = total)
        }
        val excess = total - base
        val positiveWeights = factors.mapNotNull { (cause, factor) ->
            if (factor > 1.0001) cause to ln(factor) else null
        }
        val wSum = positiveWeights.sumOf { it.second }
        if (wSum <= 0.0) {
            return WearBreakdown(baselinePct = total)
        }
        var heat = 0.0
        var highSoc = 0.0
        var lowSoc = 0.0
        var fastCharge = 0.0
        var hotCharge = 0.0
        var coldCharge = 0.0
        var heavyDraw = 0.0
        var deepCycles = 0.0
        for ((cause, w) in positiveWeights) {
            val share = excess * (w / wSum)
            when (cause) {
                WearCause.BASELINE -> Unit
                WearCause.HEAT -> heat += share
                WearCause.HIGH_SOC -> highSoc += share
                WearCause.LOW_SOC -> lowSoc += share
                WearCause.FAST_CHARGE -> fastCharge += share
                WearCause.HOT_CHARGE -> hotCharge += share
                WearCause.COLD_CHARGE -> coldCharge += share
                WearCause.HEAVY_DRAW -> heavyDraw += share
                WearCause.DEEP_CYCLES -> deepCycles += share
            }
        }
        return WearBreakdown(
            baselinePct = base,
            heatPct = heat,
            highSocPct = highSoc,
            lowSocPct = lowSoc,
            fastChargePct = fastCharge,
            hotChargePct = hotCharge,
            coldChargePct = coldCharge,
            heavyDrawPct = heavyDraw,
            deepCyclesPct = deepCycles
        )
    }

    fun gradeForMonthlyWear(monthlyWearPct: Float): WearGrade = when {
        monthlyWearPct <= 0.60f -> WearGrade.A
        monthlyWearPct <= 1.00f -> WearGrade.B
        monthlyWearPct <= 1.55f -> WearGrade.C
        monthlyWearPct <= 2.30f -> WearGrade.D
        else -> WearGrade.E
    }

    fun monthsTo80Projection(
        monthlyWearPct: Float,
        currentSohPct: Float
    ): Triple<Float, Boolean, Boolean> {
        val sohKnown = currentSohPct > 0f && currentSohPct.isFinite()
        if (sohKnown && currentSohPct <= WearConstants.SOH_TARGET_PCT) {
            return Triple(0f, true, false)
        }
        val startSoh = if (sohKnown) currentSohPct.coerceIn(80f, 110f) else 100f
        val headroom = (startSoh - WearConstants.SOH_TARGET_PCT).coerceAtLeast(0f)
        if (monthlyWearPct <= 0.0005f) {
            return Triple(WearConstants.MONTHS_CAP, false, true)
        }
        val rawMonths = headroom / monthlyWearPct
        return if (rawMonths >= WearConstants.MONTHS_CAP) {
            Triple(WearConstants.MONTHS_CAP, false, true)
        } else {
            Triple(rawMonths.coerceAtLeast(0f), false, false)
        }
    }

    fun buildReport(
        buckets: List<WearDailyBucket>,
        windowDays: Int,
        nowMs: Long,
        currentSohPct: Float = -1f,
        cycleCount: Int = -1
    ): WearReport {
        val clampedDays = windowDays.coerceIn(1, WearConstants.MAX_RETENTION_DAYS)
        val todayIdx = nowMs / WearConstants.DAY_MS
        val selected = selectWindowBuckets(buckets, todayIdx, clampedDays, nowMs)

        var obsMs = 0L
        var gapMs = 0L
        var gapCnt = 0
        var efc = 0.0
        var socEfc = 0.0
        var tempWMs = 0.0
        var bd = WearBreakdown()
        for (b in selected) {
            obsMs += b.observedMs
            gapMs += b.gapMs
            gapCnt += b.gapCount
            efc += b.efcSum
            socEfc += b.socEfc
            tempWMs += b.tempWeightedMs
            bd += b.breakdown
        }

        val obsHours = obsMs.toDouble() / 3_600_000.0
        val gapHours = gapMs.toDouble() / 3_600_000.0
        val collecting = obsHours < WearConstants.MIN_COLLECTING_HOURS
        val wearTotal = bd.totalPct
        val measuredMonthly = if (obsHours > 0.01) {
            ((wearTotal / obsHours) * 24.0 * WearConstants.DAYS_PER_MONTH).toFloat()
        } else 0f
        val priorMonthly = simulateWhatIf(WhatIfInputs()).monthlyWearPct
        val weight = (obsHours / WearConstants.SHRINK_PRIOR_HOURS).coerceIn(0.0, 1.0).toFloat()
        val monthlyRate = weight * measuredMonthly + (1f - weight) * priorMonthly
        val yearlyRate = monthlyRate * (365.25f / 30f)
        val efcPerDay = if (obsHours > 0.01) ((efc / obsHours) * 24.0).toFloat() else 0f
        val socEfcPerDay = if (obsHours > 0.01) ((socEfc / obsHours) * 24.0).toFloat() else 0f
        val avgTemp = if (obsMs > 0L) (tempWMs / obsMs).toFloat() else 0f

        val totalSpanMs = (obsMs + gapMs).coerceAtLeast(1L)
        val coverage = obsMs.toDouble() / totalSpanMs.toDouble()
        val confidence = when {
            obsHours < 24.0 || coverage < 0.45 -> WearConfidence.LOW
            obsHours < 120.0 || coverage < 0.75 -> WearConfidence.MEDIUM
            else -> WearConfidence.HIGH
        }

        val sohKnown = currentSohPct > 0f && currentSohPct.isFinite()
        val (months, reached, capped) = monthsTo80Projection(monthlyRate, currentSohPct)

        val ranked = WearCause.entries.map { cause ->
            val v = bd.valueFor(cause)
            val share = if (wearTotal > 1e-9) ((v / wearTotal) * 100.0).toFloat() else 0f
            WearCauseShare(cause = cause, wearPct = v.toFloat(), sharePct = share)
        }.filter { it.cause == WearCause.BASELINE || it.sharePct >= 0.5f }
            .sortedByDescending { it.wearPct }

        val tips = ranked
            .filter { it.cause != WearCause.BASELINE && it.sharePct >= 3f }
            .take(3)
            .map { share ->
                val saveMonthly = (monthlyRate * (share.sharePct / 100f) * 0.70f).coerceAtLeast(0.01f)
                WearTip(cause = share.cause, estMonthlySavePct = saveMonthly)
            }

        val calibration = if (sohKnown && cycleCount > 0) {
            val measuredWear = (100f - currentSohPct).coerceAtLeast(0f)
            val expectedBase = (cycleCount * WearConstants.CYCLE_WEAR_PCT_PER_EFC).toFloat().coerceAtLeast(0.1f)
            CalibrationComparison(
                measuredWearPct = measuredWear,
                expectedBaselineWearPct = expectedBase,
                cycleCount = cycleCount,
                ratioVsBaseline = measuredWear / expectedBase
            )
        } else null

        return WearReport(
            windowDays = clampedDays,
            observedHours = obsHours,
            gapHours = gapHours,
            gapCount = gapCnt,
            collecting = collecting,
            efc = efc.toFloat(),
            efcPerDay = efcPerDay,
            socEfc = socEfc.toFloat(),
            socEfcPerDay = socEfcPerDay,
            wearPct = wearTotal.toFloat(),
            monthlyWearPct = monthlyRate,
            yearlyWearPct = yearlyRate,
            currentSohPct = currentSohPct,
            sohKnown = sohKnown,
            monthsTo80 = months,
            monthsTo80Reached = reached,
            monthsTo80Capped60Plus = capped,
            avgTempC = avgTemp,
            grade = gradeForMonthlyWear(monthlyRate),
            confidence = confidence,
            breakdown = bd,
            rankedCauses = ranked,
            tips = tips,
            calibration = calibration
        )
    }

    /**
     * For a 24h window (`days == 1`), blends today's bucket with the remaining fraction of yesterday's
     * bucket so there is no midnight cliff; for `days > 1`, takes the last `days` calendar buckets.
     */
    internal fun selectWindowBuckets(
        buckets: List<WearDailyBucket>,
        todayIdx: Long,
        days: Int,
        nowMs: Long
    ): List<WearDailyBucket> {
        if (buckets.isEmpty()) return emptyList()
        if (days > 1) {
            val minDay = todayIdx - (days - 1)
            return buckets.filter { it.dayIndex in minDay..todayIdx }
        }
        val today = buckets.firstOrNull { it.dayIndex == todayIdx }
        val yesterday = buckets.firstOrNull { it.dayIndex == todayIdx - 1 }
        val elapsedTodayMs = (nowMs % WearConstants.DAY_MS).coerceIn(0L, WearConstants.DAY_MS)
        val yesterdayShare = ((WearConstants.DAY_MS - elapsedTodayMs).toDouble() / WearConstants.DAY_MS.toDouble())
            .coerceIn(0.0, 1.0)
        val out = ArrayList<WearDailyBucket>(2)
        if (today != null) out.add(today)
        if (yesterday != null && yesterdayShare > 0.01) {
            out.add(scaleBucket(yesterday, yesterdayShare))
        }
        return out
    }

    private fun scaleBucket(b: WearDailyBucket, f: Double): WearDailyBucket = WearDailyBucket(
        dayIndex = b.dayIndex,
        observedMs = (b.observedMs * f).toLong(),
        gapMs = (b.gapMs * f).toLong(),
        gapCount = if (f >= 0.5) b.gapCount else 0,
        efcSum = b.efcSum * f,
        whInSum = b.whInSum * f,
        whOutSum = b.whOutSum * f,
        tempWeightedMs = b.tempWeightedMs * f,
        chargeMs = (b.chargeMs * f).toLong(),
        dischargeMs = (b.dischargeMs * f).toLong(),
        hotChargeMs = (b.hotChargeMs * f).toLong(),
        highSocMs = (b.highSocMs * f).toLong(),
        lowSocMs = (b.lowSocMs * f).toLong(),
        socEfc = b.socEfc * f,
        breakdown = WearBreakdown(
            baselinePct = b.breakdown.baselinePct * f,
            heatPct = b.breakdown.heatPct * f,
            highSocPct = b.breakdown.highSocPct * f,
            lowSocPct = b.breakdown.lowSocPct * f,
            fastChargePct = b.breakdown.fastChargePct * f,
            hotChargePct = b.breakdown.hotChargePct * f,
            coldChargePct = b.breakdown.coldChargePct * f,
            heavyDrawPct = b.breakdown.heavyDrawPct * f,
            deepCyclesPct = b.breakdown.deepCyclesPct * f
        )
    )

    /** Pure 24-hour simulation for the interactive "What if" calculator. */
    fun simulateWhatIf(
        inputs: WhatIfInputs,
        currentReport: WearReport? = null
    ): WhatIfResult {
        val capWh = inputs.capacityWh.takeIf { it.isFinite() && it > 1f }
            ?: WearConstants.DEFAULT_CAPACITY_WH
        val limitPct = inputs.chargeLimitPct.coerceIn(60, 100)
        val chargeW = inputs.chargeWatts.coerceIn(3f, 60f)
        val tempC = inputs.typicalTempC.coerceIn(15f, 50f)
        val dailyEfc = inputs.dailyEfc.coerceIn(0.1f, 4.0f)

        val whPerDirection = dailyEfc * capWh
        val chargeHours = (whPerDirection / chargeW).coerceIn(0.05f, 16f).toDouble()
        val overnightHours = if (inputs.pluggedOvernight) 7.5 else 0.0
        val remainingHours = (24.0 - chargeHours - overnightHours).coerceAtLeast(0.5)
        val dischargeW = (whPerDirection / remainingHours).toFloat().coerceIn(0.2f, 25f)

        val dodEst = (limitPct - 20).coerceIn(20, 95).toFloat()
        val chgTemp = if (chargeW >= 20f) (tempC + 4f).coerceAtMost(48f) else (tempC + 1.5f).coerceAtMost(46f)
        val chgLowPct = (limitPct - 35).coerceIn(15, limitPct)
        val chgMidPct = ((chgLowPct + limitPct) / 2f).toInt()
        val disMidPct = ((limitPct + 20) / 2f).toInt().coerceIn(20, 95)

        val chargeStep = stepInterval(
            WearIntervalSample(
                dtMs = (chargeHours * 3_600_000.0).toLong(),
                pct = chgMidPct,
                isCharging = true,
                wattsAbs = chargeW,
                tempC = chgTemp,
                capacityWh = capWh,
                dodPct = dodEst
            )
        )
        val overnightStep = if (overnightHours > 0.0) {
            stepInterval(
                WearIntervalSample(
                    dtMs = (overnightHours * 3_600_000.0).toLong(),
                    pct = limitPct,
                    isCharging = false,
                    wattsAbs = 0f,
                    tempC = (tempC - 2f).coerceAtLeast(20f),
                    capacityWh = capWh,
                    dodPct = dodEst
                )
            )
        } else WearStepResult(0.0, 0.0, 0.0, WearBreakdown())

        val dischargeStep = stepInterval(
            WearIntervalSample(
                dtMs = (remainingHours * 3_600_000.0).toLong(),
                pct = disMidPct,
                isCharging = false,
                wattsAbs = dischargeW,
                tempC = tempC,
                capacityWh = capWh,
                dodPct = dodEst
            )
        )

        val totalBd = chargeStep.breakdown + overnightStep.breakdown + dischargeStep.breakdown
        val monthly = (totalBd.totalPct * WearConstants.DAYS_PER_MONTH).toFloat()
        val yearly = (totalBd.totalPct * 365.25).toFloat()
        val curSoh = currentReport?.takeIf { it.sohKnown }?.currentSohPct ?: -1f
        val (months, reached, capped) = monthsTo80Projection(monthly, curSoh)

        val hasBaseline = currentReport != null && !currentReport.collecting
        val deltaMonthly = if (hasBaseline) monthly - currentReport!!.monthlyWearPct else null
        val deltaMonths = if (hasBaseline && !currentReport!!.monthsTo80Reached && !reached) {
            months - currentReport.monthsTo80
        } else null

        return WhatIfResult(
            monthlyWearPct = monthly,
            yearlyWearPct = yearly,
            monthsTo80 = months,
            monthsTo80Reached = reached,
            monthsTo80Capped60Plus = capped,
            grade = gradeForMonthlyWear(monthly),
            deltaMonthlyPctVsCurrent = deltaMonthly,
            deltaMonthsVsCurrent = deltaMonths,
            breakdown = totalBd
        )
    }
}
