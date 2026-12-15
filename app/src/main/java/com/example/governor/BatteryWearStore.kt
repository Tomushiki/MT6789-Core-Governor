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

import com.example.model.BatteryState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Persists up to 90 days of daily battery wear buckets (~1 row/day, compact CSV) and feeds the
 * "Battery wear" card on the Energy tab. Driven by the engine's existing minute hook — no extra
 * polling timers or sysfs reads.
 */
class BatteryWearStore(
    private val file: File,
    private val scope: CoroutineScope
) {
    private data class LastSample(
        val timeMs: Long,
        val pct: Int,
        val state: BatteryState,
        val signedWatts: Float,
        val tempC: Float
    )

    private val lock = Any()
    private val ioLock = Any()
    private val bucketList = ArrayList<WearDailyBucket>()
    private var lastSample: LastSample? = null
    private var lastSavedMs = 0L
    private var dirty = false
    private var saveGen = 0L

    // Running depth-of-discharge tracker for the current charge/discharge leg
    private var legMinPct = -1
    private var legMaxPct = -1
    private var activeDodPct = 50f

    private val _flow = MutableStateFlow<List<WearDailyBucket>>(emptyList())
    val buckets: StateFlow<List<WearDailyBucket>> = _flow

    fun load() {
        val loaded = ArrayList<WearDailyBucket>()
        try {
            if (file.exists()) {
                file.forEachLine { line ->
                    decodeBucket(line)?.let { loaded.add(it) }
                }
            }
        } catch (_: Throwable) {
        }
        synchronized(lock) {
            val byDay = LinkedHashMap<Long, WearDailyBucket>()
            loaded.sortedBy { it.dayIndex }.forEach { b -> byDay[b.dayIndex] = b }
            // Merge any buckets recorded before load completed.
            for (fresh in bucketList) {
                val prev = byDay[fresh.dayIndex]
                byDay[fresh.dayIndex] = if (prev == null) fresh else mergeBuckets(prev, fresh)
            }
            bucketList.clear()
            bucketList.addAll(pruneBuckets(byDay.values.toList()))
            _flow.value = bucketList.toList()
        }
    }

    fun record(
        timeMs: Long,
        pct: Int,
        state: BatteryState,
        signedWatts: Float,
        tempC: Float,
        capacityWh: Float
    ) {
        if (pct !in 0..100 || timeMs <= 0L) return
        var snapshot: List<WearDailyBucket>? = null
        var toSave: Pair<Long, String>? = null
        synchronized(lock) {
            val prev = lastSample
            if (prev != null) {
                if (timeMs < prev.timeMs) return
                val minGap = if (pct != prev.pct || state != prev.state) 5_000L else MIN_RECORD_GAP_MS
                if (timeMs - prev.timeMs < minGap) return
            }

            // Track depth of discharge across direction changes
            val prevPlugged = prev?.state?.isPluggedOrCharging
            val curPlugged = state.isPluggedOrCharging
            if (legMinPct < 0) {
                legMinPct = pct
                legMaxPct = pct
            } else {
                if (pct < legMinPct) legMinPct = pct
                if (pct > legMaxPct) legMaxPct = pct
            }
            if (prevPlugged != null && prevPlugged != curPlugged &&
                prev.state != BatteryState.UNKNOWN && state != BatteryState.UNKNOWN
            ) {
                val swing = (legMaxPct - legMinPct)
                if (swing >= 5) {
                    activeDodPct = (activeDodPct * 0.5f + swing.toFloat().coerceIn(10f, 100f) * 0.5f)
                }
                legMinPct = pct
                legMaxPct = pct
            }

            if (prev != null) {
                val dt = timeMs - prev.timeMs
                val dayIdx = timeMs / WearConstants.DAY_MS
                val existingIdx = bucketList.indexOfFirst { it.dayIndex == dayIdx }
                val current = if (existingIdx >= 0) bucketList[existingIdx] else WearDailyBucket(dayIndex = dayIdx)
                val updated = if (dt > WearConstants.SESSION_GAP_MS) {
                    legMinPct = pct
                    legMaxPct = pct
                    current.copy(
                        gapMs = current.gapMs + dt,
                        gapCount = current.gapCount + 1
                    )
                } else {
                    val powerDtMs = minOf(dt, WearConstants.MAX_POWER_HOLD_MS)
                    val sample = WearIntervalSample(
                        dtMs = powerDtMs,
                        pct = prev.pct,
                        isCharging = prev.state == BatteryState.CHARGING,
                        wattsAbs = abs(prev.signedWatts),
                        tempC = prev.tempC,
                        capacityWh = capacityWh,
                        dodPct = activeDodPct
                    )
                    val efcScale = computeEfcScale(bucketList, dayIdx)
                    val powerStep = BatteryWearMath.stepInterval(sample, efcScale = efcScale)
                    val step = if (dt > powerDtMs) {
                        val calendarOnly = BatteryWearMath.stepInterval(
                            sample.copy(
                                dtMs = dt - powerDtMs,
                                wattsAbs = 0f,
                                isCharging = false
                            )
                        )
                        WearStepResult(
                            efc = powerStep.efc,
                            whIn = powerStep.whIn,
                            whOut = powerStep.whOut,
                            breakdown = powerStep.breakdown + calendarOnly.breakdown
                        )
                    } else {
                        powerStep
                    }
                    current.withAccumulated(
                        dtMs = dt,
                        tempC = prev.tempC,
                        isCharging = prev.state == BatteryState.CHARGING,
                        wattsAbs = abs(prev.signedWatts),
                        pct = prev.pct,
                        step = step,
                        socEfcDelta = abs(pct - prev.pct) / 200.0
                    )
                }
                if (existingIdx >= 0) {
                    bucketList[existingIdx] = updated
                } else {
                    bucketList.add(updated)
                }
                val pruned = pruneBuckets(bucketList, dayIdx)
                if (pruned.size != bucketList.size) {
                    bucketList.clear()
                    bucketList.addAll(pruned)
                }
                dirty = true
                snapshot = bucketList.toList()
                if (timeMs - lastSavedMs >= SAVE_INTERVAL_MS) {
                    lastSavedMs = timeMs
                    toSave = saveGen to serializeLocked()
                    dirty = false
                }
            }
            lastSample = LastSample(
                timeMs = timeMs,
                pct = pct,
                state = state,
                signedWatts = signedWatts,
                tempC = tempC
            )
        }
        snapshot?.let { _flow.value = it }
        toSave?.let { (gen, text) ->
            scope.launch(Dispatchers.IO) { writeIfGen(gen, text) }
        }
    }

    fun flush() {
        val (gen, text) = synchronized(lock) {
            if (!dirty) return
            dirty = false
            saveGen to serializeLocked()
        }
        writeIfGen(gen, text)
    }

    fun clear() {
        synchronized(lock) {
            saveGen++
            bucketList.clear()
            lastSample = null
            lastSavedMs = 0L
            legMinPct = -1
            legMaxPct = -1
            activeDodPct = 50f
            dirty = false
        }
        _flow.value = emptyList()
        scope.launch(Dispatchers.IO) {
            synchronized(ioLock) {
                try { file.delete() } catch (_: Throwable) {}
            }
        }
    }

    private fun serializeLocked(): String =
        bucketList.joinToString("\n") { encodeBucket(it) }

    private fun writeIfGen(gen: Long, text: String) {
        synchronized(ioLock) {
            val currentGen = synchronized(lock) { saveGen }
            if (currentGen != gen) return
            try {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file)) {
                    file.writeText(text)
                    tmp.delete()
                }
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val MIN_RECORD_GAP_MS = 55_000L
        private const val SAVE_INTERVAL_MS = 5 * 60_000L

        fun pruneBuckets(
            list: List<WearDailyBucket>,
            latestDayIndex: Long = list.maxOfOrNull { it.dayIndex } ?: 0L
        ): List<WearDailyBucket> {
            if (list.isEmpty()) return list
            val cutoff = latestDayIndex - (WearConstants.MAX_RETENTION_DAYS - 1)
            return list.filter { it.dayIndex >= cutoff }.sortedBy { it.dayIndex }
        }

        private fun mergeBuckets(a: WearDailyBucket, b: WearDailyBucket): WearDailyBucket =
            WearDailyBucket(
                dayIndex = a.dayIndex,
                observedMs = a.observedMs + b.observedMs,
                gapMs = a.gapMs + b.gapMs,
                gapCount = a.gapCount + b.gapCount,
                efcSum = a.efcSum + b.efcSum,
                whInSum = a.whInSum + b.whInSum,
                whOutSum = a.whOutSum + b.whOutSum,
                tempWeightedMs = a.tempWeightedMs + b.tempWeightedMs,
                chargeMs = a.chargeMs + b.chargeMs,
                dischargeMs = a.dischargeMs + b.dischargeMs,
                hotChargeMs = a.hotChargeMs + b.hotChargeMs,
                highSocMs = a.highSocMs + b.highSocMs,
                lowSocMs = a.lowSocMs + b.lowSocMs,
                breakdown = a.breakdown + b.breakdown,
                socEfc = a.socEfc + b.socEfc
            )

        /**
         * Blends power-based EFC with battery-percent EFC over the last two calendar days.
         * Stays at 1.0 until at least 12 observed hours and 0.5 power-based EFC are available.
         */
        internal fun computeEfcScale(buckets: List<WearDailyBucket>, dayIdx: Long): Double {
            val minDay = dayIdx - (WearConstants.EFC_SCALE_WINDOW_DAYS - 1)
            var observedMs = 0L
            var powerEfc = 0.0
            var socEfc = 0.0
            for (b in buckets) {
                if (b.dayIndex in minDay..dayIdx) {
                    observedMs += b.observedMs
                    powerEfc += b.efcSum
                    socEfc += b.socEfc
                }
            }
            val observedHours = observedMs.toDouble() / 3_600_000.0
            if (observedHours < WearConstants.EFC_SCALE_MIN_HOURS ||
                powerEfc < WearConstants.EFC_SCALE_MIN_POWER_EFC
            ) {
                return 1.0
            }
            return ((1.0 + socEfc / powerEfc) / 2.0)
                .coerceIn(WearConstants.EFC_SCALE_MIN, WearConstants.EFC_SCALE_MAX)
        }

        private fun fmt6(v: Double): String = String.format(Locale.US, "%.6f", v)

        fun encodeBucket(b: WearDailyBucket): String {
            val bd = b.breakdown
            return listOf(
                b.dayIndex.toString(),
                b.observedMs.toString(),
                b.gapMs.toString(),
                b.gapCount.toString(),
                fmt6(b.efcSum),
                fmt6(b.whInSum),
                fmt6(b.whOutSum),
                String.format(Locale.US, "%.1f", b.tempWeightedMs),
                b.chargeMs.toString(),
                b.dischargeMs.toString(),
                b.hotChargeMs.toString(),
                b.highSocMs.toString(),
                b.lowSocMs.toString(),
                fmt6(bd.baselinePct),
                fmt6(bd.heatPct),
                fmt6(bd.highSocPct),
                fmt6(bd.lowSocPct),
                fmt6(bd.fastChargePct),
                fmt6(bd.hotChargePct),
                fmt6(bd.coldChargePct),
                fmt6(bd.heavyDrawPct),
                fmt6(bd.deepCyclesPct),
                fmt6(b.socEfc)
            ).joinToString(",")
        }

        fun decodeBucket(line: String): WearDailyBucket? {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return null
            val f = trimmed.split(',')
            if (f.size < 22) return null
            return try {
                val dayIndex = f[0].toLong()
                val observedMs = f[1].toLong().coerceAtLeast(0L)
                val gapMs = f[2].toLong().coerceAtLeast(0L)
                val gapCount = f[3].toInt().coerceAtLeast(0)
                WearDailyBucket(
                    dayIndex = dayIndex,
                    observedMs = observedMs,
                    gapMs = gapMs,
                    gapCount = gapCount,
                    efcSum = f[4].toDouble().coerceAtLeast(0.0),
                    whInSum = f[5].toDouble().coerceAtLeast(0.0),
                    whOutSum = f[6].toDouble().coerceAtLeast(0.0),
                    tempWeightedMs = f[7].toDouble().coerceAtLeast(0.0),
                    chargeMs = f[8].toLong().coerceAtLeast(0L),
                    dischargeMs = f[9].toLong().coerceAtLeast(0L),
                    hotChargeMs = f[10].toLong().coerceAtLeast(0L),
                    highSocMs = f[11].toLong().coerceAtLeast(0L),
                    lowSocMs = f[12].toLong().coerceAtLeast(0L),
                    breakdown = WearBreakdown(
                        baselinePct = f[13].toDouble().coerceAtLeast(0.0),
                        heatPct = f[14].toDouble().coerceAtLeast(0.0),
                        highSocPct = f[15].toDouble().coerceAtLeast(0.0),
                        lowSocPct = f[16].toDouble().coerceAtLeast(0.0),
                        fastChargePct = f[17].toDouble().coerceAtLeast(0.0),
                        hotChargePct = f[18].toDouble().coerceAtLeast(0.0),
                        coldChargePct = f[19].toDouble().coerceAtLeast(0.0),
                        heavyDrawPct = f[20].toDouble().coerceAtLeast(0.0),
                        deepCyclesPct = f[21].toDouble().coerceAtLeast(0.0)
                    ),
                    socEfc = f.getOrNull(22)?.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}
