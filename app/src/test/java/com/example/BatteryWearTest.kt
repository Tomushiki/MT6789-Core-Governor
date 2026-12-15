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

package com.example

import com.example.governor.BatteryWearMath
import com.example.governor.BatteryWearStore
import com.example.governor.WearBreakdown
import com.example.governor.WearCause
import com.example.governor.WearConfidence
import com.example.governor.WearConstants
import com.example.governor.WearDailyBucket
import com.example.governor.WearGrade
import com.example.governor.WearIntervalSample
import com.example.governor.WhatIfInputs
import com.example.model.BatteryState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BatteryWearTest {
    private val hourMs = 3_600_000L

    @Test
    fun arrheniusAndStressFactorsScaleAndClampCorrectly() {
        // Calendar keeps the strong Arrhenius curve: Ea ~0.5 eV, ~1.9x per +10 C, clamp 0.8..4.0.
        assertEquals(1.0, BatteryWearMath.arrheniusTempFactor(25f), 0.001)
        assertEquals(1.8805, BatteryWearMath.arrheniusTempFactor(35f), 0.02)
        assertEquals(3.3986, BatteryWearMath.arrheniusTempFactor(45f), 0.02)
        assertEquals(0.8, BatteryWearMath.arrheniusTempFactor(10f), 0.001)
        assertEquals(4.0, BatteryWearMath.arrheniusTempFactor(70f), 0.001)

        // Cycle aging uses the weaker curve: Ea ~0.25 eV, ~1.37x per +10 C, clamp 0.9..2.5.
        assertEquals(1.0, BatteryWearMath.cycleTempFactor(25f), 0.001)
        assertEquals(1.3713, BatteryWearMath.cycleTempFactor(35f), 0.02)
        assertEquals(1.8435, BatteryWearMath.cycleTempFactor(45f), 0.02)
        assertEquals(0.9, BatteryWearMath.cycleTempFactor(10f), 0.001)
        assertEquals(2.5, BatteryWearMath.cycleTempFactor(70f), 0.001)
        assertTrue(BatteryWearMath.arrheniusTempFactor(35f) > BatteryWearMath.cycleTempFactor(35f))

        val (neutralF, neutralCause) = BatteryWearMath.socCalendarStress(50)
        assertEquals(1.0, neutralF, 0.001)
        assertNull(neutralCause)

        val (highF, highCause) = BatteryWearMath.socCalendarStress(95)
        assertTrue(highF > 2.0)
        assertEquals(WearCause.HIGH_SOC, highCause)

        val (lowF, lowCause) = BatteryWearMath.socCalendarStress(4)
        assertTrue(lowF > 1.5)
        assertEquals(WearCause.LOW_SOC, lowCause)

        assertEquals(1.0, BatteryWearMath.cRateFactor(0.3, isCharging = true), 0.001)
        assertTrue(BatteryWearMath.cRateFactor(1.5, isCharging = true) > 1.5)
        assertEquals(1.15, BatteryWearMath.hotChargeFactor(isCharging = true, tempC = 40f), 0.001)
        assertEquals(1.35, BatteryWearMath.hotChargeFactor(isCharging = true, tempC = 45f), 0.001)
        assertEquals(1.0, BatteryWearMath.hotChargeFactor(isCharging = false, tempC = 45f), 0.001)
        assertTrue(BatteryWearMath.coldChargeFactor(isCharging = true, tempC = 5f) > 1.3)
        assertTrue(BatteryWearMath.dodFactor(90f) > BatteryWearMath.dodFactor(25f))
    }

    @Test
    fun breakdownAlwaysSumsExactlyToModeledTotalAcrossExtremeInputs() {
        val samples = listOf(
            WearIntervalSample(60_000L, pct = 98, isCharging = true, wattsAbs = 33f, tempC = 46f, capacityWh = 19.25f, dodPct = 90f),
            WearIntervalSample(60_000L, pct = 5, isCharging = true, wattsAbs = 18f, tempC = 2f, capacityWh = 19.25f, dodPct = 95f),
            WearIntervalSample(60_000L, pct = 50, isCharging = false, wattsAbs = 0f, tempC = 18f, capacityWh = 19.25f, dodPct = 20f),
            WearIntervalSample(60_000L, pct = 35, isCharging = false, wattsAbs = 12f, tempC = 39f, capacityWh = 19.25f, dodPct = 65f)
        )
        for (s in samples) {
            val step = BatteryWearMath.stepInterval(s)
            assertTrue(step.breakdown.totalPct > 0.0)
            for (c in WearCause.entries) {
                assertTrue(step.breakdown.valueFor(c) >= 0.0)
            }
            val directSum = WearCause.entries.sumOf { step.breakdown.valueFor(it) }
            assertEquals(step.breakdown.totalPct, directSum, 1e-12)
        }
    }

    @Test
    fun efcScaleDampensCycleWearButKeepsRawPowerEfc() {
        val sample = WearIntervalSample(
            dtMs = 60_000L,
            pct = 80,
            isCharging = true,
            wattsAbs = 18f,
            tempC = 32f,
            capacityWh = 19.25f,
            dodPct = 70f
        )
        val full = BatteryWearMath.stepInterval(sample)
        val scaled = BatteryWearMath.stepInterval(sample, efcScale = 0.75)

        assertEquals(full.efc, scaled.efc, 1e-12) // cross-check EFC stays power-based
        assertTrue(scaled.breakdown.totalPct < full.breakdown.totalPct)
        assertEquals(
            WearCause.entries.sumOf { scaled.breakdown.valueFor(it) },
            scaled.breakdown.totalPct,
            1e-12
        )

        val calendarOnlyFull = BatteryWearMath.stepInterval(sample.copy(wattsAbs = 0f))
        val calendarOnlyScaled = BatteryWearMath.stepInterval(sample.copy(wattsAbs = 0f), efcScale = 0.75)
        assertEquals(calendarOnlyFull.breakdown.totalPct, calendarOnlyScaled.breakdown.totalPct, 1e-12)
    }

    @Test
    fun attributeMultiplicativeSplitsExcessProportionallyToLogFactors() {
        val bd = BatteryWearMath.attributeMultiplicative(
            base = 1.0,
            total = 4.0, // 2.0 * 2.0
            factors = listOf(WearCause.HEAT to 2.0, WearCause.HIGH_SOC to 2.0)
        )
        assertEquals(4.0, bd.totalPct, 1e-9)
        assertEquals(1.0, bd.baselinePct, 1e-9)
        assertEquals(1.5, bd.heatPct, 1e-9)
        assertEquals(1.5, bd.highSocPct, 1e-9)

        val cool = BatteryWearMath.attributeMultiplicative(
            base = 1.0,
            total = 0.8,
            factors = listOf(WearCause.HEAT to 0.8)
        )
        assertEquals(0.8, cool.totalPct, 1e-9)
        assertEquals(0.8, cool.baselinePct, 1e-9)
    }

    @Test
    fun reportHandlesCollectingWindowGradesConfidenceProjectionAndCalibration() {
        val now = 10L * WearConstants.DAY_MS + 12 * hourMs
        val shortBucket = WearDailyBucket(
            dayIndex = 10L,
            observedMs = 3 * hourMs,
            efcSum = 0.2,
            tempWeightedMs = 30.0 * 3 * hourMs,
            breakdown = WearBreakdown(baselinePct = 0.005)
        )
        val shortReport = BatteryWearMath.buildReport(listOf(shortBucket), windowDays = 1, nowMs = now)
        assertTrue(shortReport.collecting)

        val fullBucket = WearDailyBucket(
            dayIndex = 10L,
            observedMs = 12 * hourMs,
            gapMs = 2 * hourMs,
            gapCount = 1,
            efcSum = 0.6,
            tempWeightedMs = 32.0 * 12 * hourMs,
            breakdown = WearBreakdown(baselinePct = 0.006, heatPct = 0.006, highSocPct = 0.003)
        )
        val report = BatteryWearMath.buildReport(
            buckets = listOf(fullBucket),
            windowDays = 1,
            nowMs = now,
            currentSohPct = 92f,
            cycleCount = 200
        )
        assertFalse(report.collecting)
        assertEquals(0.015f, report.wearPct, 0.0005f)
        assertEquals(WearGrade.C, report.grade) // shrunk toward the default What-if prior
        assertEquals(WearConfidence.LOW, report.confidence) // < 24h
        assertNotNull(report.calibration)
        assertEquals(8f, report.calibration!!.measuredWearPct, 0.01f)
        assertFalse(report.monthsTo80Reached)
        assertFalse(report.monthsTo80Capped60Plus)

        val (_, reached, _) = BatteryWearMath.monthsTo80Projection(1.0f, 79f)
        assertTrue(reached)
        val (cappedMonths, _, cappedFlag) = BatteryWearMath.monthsTo80Projection(0.1f, 100f)
        assertTrue(cappedFlag)
        assertEquals(WearConstants.MONTHS_CAP, cappedMonths, 0.01f)
    }

    @Test
    fun reportShrinksShortWindowsTowardDefaultWhatIfPrior() {
        val now = 10L * WearConstants.DAY_MS + 12 * hourMs
        val prior = BatteryWearMath.simulateWhatIf(WhatIfInputs()).monthlyWearPct

        // 60 observed hours -> w = 0.5
        val halfBucket = WearDailyBucket(
            dayIndex = 10L,
            observedMs = 60 * hourMs,
            efcSum = 3.0,
            socEfc = 1.5,
            tempWeightedMs = 30.0 * 60 * hourMs,
            breakdown = WearBreakdown(baselinePct = 0.02)
        )
        val halfReport = BatteryWearMath.buildReport(listOf(halfBucket), windowDays = 7, nowMs = now)
        val measured = (0.02 / 60.0 * 24.0 * WearConstants.DAYS_PER_MONTH).toFloat()
        val expected = 0.5f * measured + 0.5f * prior
        assertEquals(expected, halfReport.monthlyWearPct, 0.001f)
        assertEquals(expected * (365.25f / 30f), halfReport.yearlyWearPct, 0.001f)
        assertEquals(1.2f, halfReport.efcPerDay, 0.001f)
        assertEquals(0.6f, halfReport.socEfcPerDay, 0.001f)

        // 120+ observed hours -> w = 1.0, measured value is used unchanged
        val fullBucket = WearDailyBucket(
            dayIndex = 10L,
            observedMs = 120 * hourMs,
            efcSum = 6.0,
            socEfc = 3.0,
            tempWeightedMs = 30.0 * 120 * hourMs,
            breakdown = WearBreakdown(baselinePct = 0.04)
        )
        val fullReport = BatteryWearMath.buildReport(listOf(fullBucket), windowDays = 7, nowMs = now)
        val measuredFull = (0.04 / 120.0 * 24.0 * WearConstants.DAYS_PER_MONTH).toFloat()
        assertEquals(measuredFull, fullReport.monthlyWearPct, 0.001f)
        assertEquals(WearConfidence.HIGH, fullReport.confidence)
    }

    @Test
    fun whatIfShowsLowerWearWith80LimitAndCoolerSlowerCharging() {
        val gentle = BatteryWearMath.simulateWhatIf(
            WhatIfInputs(
                chargeLimitPct = 80,
                chargeWatts = 12f,
                typicalTempC = 28f,
                dailyEfc = 0.8f,
                pluggedOvernight = false
            )
        )
        val harsh = BatteryWearMath.simulateWhatIf(
            WhatIfInputs(
                chargeLimitPct = 100,
                chargeWatts = 45f,
                typicalTempC = 40f,
                dailyEfc = 1.5f,
                pluggedOvernight = true
            )
        )
        assertTrue(gentle.monthlyWearPct < harsh.monthlyWearPct)
        assertTrue(gentle.monthsTo80 >= harsh.monthsTo80)
    }

    @Test
    fun storeCapsPowerIntegrationAtThreeMinutesButKeepsCalendarForWholeInterval() {
        val dir = Files.createTempDirectory("bw_hold").toFile()
        val file = File(dir, "battery_wear.csv")
        try {
            val scope = CoroutineScope(Dispatchers.Unconfined)
            val store = BatteryWearStore(file, scope)
            val t0 = 50L * WearConstants.DAY_MS + hourMs
            val dt = 10 * 60_000L

            store.record(t0, 60, BatteryState.DISCHARGING, -10f, 30f, 19.25f)
            store.record(t0 + dt, 59, BatteryState.DISCHARGING, -10f, 30f, 19.25f)
            store.flush()

            val bucket = store.buckets.value.single()
            assertEquals(dt, bucket.observedMs)
            // Power was held only for MAX_POWER_HOLD_MS = 3 min, not the full 10 min interval.
            val expectedEfc = 10.0 * 0.05 / (2.0 * 19.25)
            assertEquals(expectedEfc, bucket.efcSum, 1e-9)
            assertEquals(0.5, bucket.whOutSum, 1e-9)
            assertEquals(0.005, bucket.socEfc, 1e-9)

            // Calendar aging still spans the whole 10-minute interval; only the 3-minute
            // power leg adds cycle wear on top of it.
            fun sampleFor(dtMs: Long, watts: Float) = WearIntervalSample(
                dtMs = dtMs,
                pct = 60,
                isCharging = false,
                wattsAbs = watts,
                tempC = 30f,
                capacityWh = 19.25f,
                dodPct = 50f
            )
            val calendarFull = BatteryWearMath.stepInterval(sampleFor(dt, 0f)).breakdown.totalPct
            val powerStep = BatteryWearMath.stepInterval(
                sampleFor(WearConstants.MAX_POWER_HOLD_MS, 10f)
            ).breakdown.totalPct
            val calendarShort = BatteryWearMath.stepInterval(
                sampleFor(WearConstants.MAX_POWER_HOLD_MS, 0f)
            ).breakdown.totalPct
            val expectedTotal = calendarFull + (powerStep - calendarShort)
            assertEquals(expectedTotal, bucket.breakdown.totalPct, 1e-9)
            assertTrue(bucket.breakdown.totalPct > calendarFull)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun efcScaleGateNeedsTwoDaysOfObservedTimeAndPowerEfc() {
        val hour = hourMs
        val day = 10L

        val enough = WearDailyBucket(
            dayIndex = day,
            observedMs = 12 * hour,
            efcSum = 1.0,
            socEfc = 0.5
        )
        assertEquals(0.75, BatteryWearStore.computeEfcScale(listOf(enough), day), 0.001)

        val lowHours = enough.copy(observedMs = 11 * hour, efcSum = 1.0)
        assertEquals(1.0, BatteryWearStore.computeEfcScale(listOf(lowHours), day), 0.001)

        val lowPower = enough.copy(efcSum = 0.4)
        assertEquals(1.0, BatteryWearStore.computeEfcScale(listOf(lowPower), day), 0.001)

        val staleOutsideWindow = WearDailyBucket(
            dayIndex = day - 2,
            observedMs = 100 * hour,
            efcSum = 100.0,
            socEfc = 100.0
        )
        assertEquals(0.75, BatteryWearStore.computeEfcScale(listOf(staleOutsideWindow, enough), day), 0.001)

        val highRatio = enough.copy(socEfc = 3.0)
        assertEquals(1.1, BatteryWearStore.computeEfcScale(listOf(highRatio), day), 0.001)
        val lowRatio = enough.copy(socEfc = 0.0)
        assertEquals(0.6, BatteryWearStore.computeEfcScale(listOf(lowRatio), day), 0.001)
    }

    @Test
    fun storeTracksGapsWithoutPhantomWearPrunes90DaysAndRoundTripsCsv() {
        val dir = Files.createTempDirectory("bw_test").toFile()
        val file = File(dir, "battery_wear.csv")
        try {
            val scope = CoroutineScope(Dispatchers.Unconfined)
            val store = BatteryWearStore(file, scope)
            val t0 = 100L * WearConstants.DAY_MS + hourMs

            store.record(t0, 60, BatteryState.DISCHARGING, -3.5f, 30f, 19.25f)
            store.record(t0 + 60_000L, 59, BatteryState.DISCHARGING, -3.5f, 30f, 19.25f)
            // 2-hour off-service gap (> SESSION_GAP_MS = 30 min) should record gap, not phantom wear
            val tGap = t0 + 60_000L + 2 * hourMs
            store.record(tGap, 45, BatteryState.DISCHARGING, -3.5f, 30f, 19.25f)
            store.flush()

            val buckets = store.buckets.value
            assertEquals(1, buckets.size)
            assertEquals(60_000L, buckets[0].observedMs)
            assertEquals(1, buckets[0].gapCount)
            assertEquals(2 * hourMs, buckets[0].gapMs)
            assertEquals(0.005, buckets[0].socEfc, 1e-9)

            // Reload from disk verifies CSV encode/decode round-trip
            val reloaded = BatteryWearStore(file, scope)
            reloaded.load()
            assertEquals(1, reloaded.buckets.value.size)
            assertEquals(buckets[0].breakdown.totalPct, reloaded.buckets.value[0].breakdown.totalPct, 1e-6)
            assertEquals(1, reloaded.buckets.value[0].gapCount)
            assertEquals(buckets[0].socEfc, reloaded.buckets.value[0].socEfc, 1e-9)

            // 23-field lines carry socEfc; old 22-field lines decode with 0.
            val encoded = BatteryWearStore.encodeBucket(buckets[0])
            val fields = encoded.split(',')
            assertEquals(23, fields.size)
            val oldLine = fields.subList(0, 22).joinToString(",")
            val oldDecoded = BatteryWearStore.decodeBucket(oldLine)
            assertNotNull(oldDecoded)
            assertEquals(0.0, oldDecoded!!.socEfc, 1e-9)
            assertEquals(buckets[0].efcSum, oldDecoded.efcSum, 1e-6) // CSV keeps 6 decimals
            val newDecoded = BatteryWearStore.decodeBucket(encoded)
            assertNotNull(newDecoded)
            assertEquals(buckets[0].socEfc, newDecoded!!.socEfc, 1e-9)

            // Pruning drops buckets older than 90 days
            val oldBucket = WearDailyBucket(dayIndex = 1L, observedMs = hourMs)
            val recentBucket = WearDailyBucket(dayIndex = 100L, observedMs = hourMs)
            val pruned = BatteryWearStore.pruneBuckets(listOf(oldBucket, recentBucket), latestDayIndex = 100L)
            assertEquals(1, pruned.size)
            assertEquals(100L, pruned[0].dayIndex)

            assertNull(BatteryWearStore.decodeBucket("bad,line"))
            store.clear()
            assertTrue(store.buckets.value.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
