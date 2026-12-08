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

enum class BatteryChemistry(val label: String) {
    UNKNOWN("Detecting"),
    STANDARD("Standard Li-ion (4.2 V)"),
    HIGH_VOLTAGE("High-voltage Li-ion (4.4 V)")
}

/** Live result of the voltage/current based battery grading. */
data class BatteryTruthState(
    val valid: Boolean = false,
    /** Voltage-corrected state of charge estimate, 0..100. Only meaningful when valid. */
    val truePct: Float = -1f,
    /** truePct minus the gauge percentage. Positive = the gauge under-reports (real headroom). */
    val headroomPct: Float = 0f,
    val chemistry: BatteryChemistry = BatteryChemistry.UNKNOWN,
    val internalResistanceMohm: Float = 100f,
    /** Voltage lost to load right now (current x internal resistance), in mV. */
    val sagMv: Float = 0f,
    /** Voltage with the sag added back (the open-circuit voltage estimate), in mV. */
    val restingMv: Float = 0f,
    val confidencePct: Int = 0,
    val calChargeDone: Boolean = false,
    val calDischargeDone: Boolean = false,
    /** "" when idle, otherwise which calibration run is currently being recorded. */
    val calRunning: String = "",
    val fullChargeMv: Float = 0f,
    val fullChargeMah: Float = 0f,
    /** How many load steps the resistance was learned from (0 = still the default guess). */
    val resistanceSamples: Int = 0,
    /** Full capacity read from the last clean charge to 100% (normalised for the start level), 0 = none. */
    val calCapacityMah: Float = 0f,
    /** True when that charge was mostly slow (under 15 W), which the fuel gauge tracks most faithfully. */
    val calCapacitySlow: Boolean = false,
    /** True when truePct was graded while charging (voltage minus current x resistance). Less trustworthy: decisions such as Afterburn ignore it. */
    val charging: Boolean = false,
    /** v4.5.0: how many of the 16 needed discharge-curve steps are learned so far (kept between unplugs and restarts). */
    val calDischargeSteps: Int = 0,
    /** v4.5.0: gauge level of the charge calibration run in progress, -1 when none. */
    val calChargeRunPct: Int = -1,
    /** v4.5.0: 1.0 for a full taper charge, lower when the charge was stopped early or had gaps. */
    val calQuality: Float = 1f
)

/** v3.1.0 pure maths: open-circuit voltage curves and interpolation. */
object BatteryTruthMath {
    // Open-circuit voltage (V) to state of charge (%), highest first.
    private val STD_V = floatArrayOf(4.20f, 4.15f, 4.11f, 4.08f, 4.02f, 3.98f, 3.95f, 3.91f, 3.87f, 3.85f,
        3.84f, 3.82f, 3.80f, 3.79f, 3.77f, 3.75f, 3.73f, 3.71f, 3.69f, 3.61f, 3.27f)
    private val STD_P = floatArrayOf(100f, 95f, 90f, 85f, 80f, 75f, 70f, 65f, 60f, 55f,
        50f, 45f, 40f, 35f, 30f, 25f, 20f, 15f, 10f, 5f, 0f)
    private val HV_V = floatArrayOf(4.40f, 4.33f, 4.27f, 4.21f, 4.15f, 4.09f, 4.03f, 3.98f, 3.94f, 3.90f,
        3.87f, 3.84f, 3.82f, 3.80f, 3.78f, 3.76f, 3.74f, 3.71f, 3.68f, 3.60f, 3.30f)
    private val HV_P = STD_P

    /** Anything above this resting voltage cannot be a standard 4.2 V cell. */
    const val HV_CERTAIN_V = 4.26f

    /** Interpolates a learned curve: mv[i] is the resting voltage (mV) at i*5 %, 0 = not learned. */
    fun socFromLearned(ocvMv: Float, mv: FloatArray): Float {
        var loP = -1; var hiP = -1
        for (i in mv.indices) if (mv[i] > 0f) { if (loP < 0) loP = i; hiP = i }
        if (loP < 0) return -1f
        if (ocvMv <= mv[loP]) return loP * 5f
        if (ocvMv >= mv[hiP]) return hiP * 5f
        var prev = loP
        for (i in loP + 1..hiP) {
            if (mv[i] <= 0f) continue
            if (ocvMv <= mv[i]) {
                val span = mv[i] - mv[prev]
                val t = if (span > 0f) (ocvMv - mv[prev]) / span else 0f
                return prev * 5f + ((i - prev) * 5f) * t
            }
            prev = i
        }
        return hiP * 5f
    }

    /** v5.3.0: resting voltage (V) at a charge level, interpolated on the standard or the high-voltage curve. */
    fun ocvAtPct(pct: Float, hv: Boolean = false): Float {
        val v = if (hv) HV_V else STD_V
        val p = if (hv) HV_P else STD_P
        val x = pct.coerceIn(0f, 100f)
        for (i in 0 until p.size - 1) {
            if (x <= p[i] && x >= p[i + 1]) {
                val span = p[i] - p[i + 1]
                val t = if (span > 0f) (x - p[i + 1]) / span else 0f
                return v[i + 1] + (v[i] - v[i + 1]) * t
            }
        }
        return v[v.size - 1]
    }

    fun socFromOcv(ocvV: Float, hv: Boolean): Float {
        val v = if (hv) HV_V else STD_V
        val p = if (hv) HV_P else STD_P
        if (ocvV >= v[0]) return 100f
        if (ocvV <= v[v.size - 1]) return 0f
        for (i in 0 until v.size - 1) {
            if (ocvV <= v[i] && ocvV >= v[i + 1]) {
                val span = v[i] - v[i + 1]
                val t = if (span > 0f) (ocvV - v[i + 1]) / span else 0f
                return p[i + 1] + (p[i] - p[i + 1]) * t
            }
        }
        return 0f
    }
}

/**
 * Grades the real battery level from voltage and current behaviour:
 *  - learns the internal resistance from voltage drops when the load current jumps,
 *  - adds the sag back (open-circuit voltage = V + I x R) and reads the level from a curve,
 *  - tells a high-voltage (4.4 V) cell from a standard (4.2 V) cell by what the cell actually does.
 * Used from the governor loop thread only. Not persisted: it re-learns within a few minutes.
 */
class BatteryTruthModel {
    private var rOhm = 0.10f
    private var rSamples = 0
    private var prevV = 0f
    private var prevIdisA = 0f
    private var prevMs = 0L
    private var smoothedOcvV = 0f
    private var lastMs = 0L
    private var settledTicks = 0
    private var hvLatched = false
    private var evidence = 0f // positive favours high-voltage
    // v3.6.6 charge-side grading: smoothed (V - charge current x R) while charging
    private var chgOcvV = 0f
    private var chgSettledTicks = 0

    // v3.1.0 calibration profile (saved between runs; survives reset())
    private var fullChargeMv = 0f
    private var fullChargeMah = 0f
    private var chargeDone = false
    private var dischargeDone = false
    private var calCapMah = 0f
    private var calSlow = false
    private var chargeTotalMs = 0L
    private var chargeHighMs = 0L
    private val learnedMv = FloatArray(21)
    private var dirty = false
    private var calQuality = 1f
    private var calCount = 0

    // calibration run trackers
    private var lastCalMs = 0L
    private var chargeRun = false
    private var chargeStartPct = 0
    private var chargeMah = 0f
    private var taperMs = 0L
    private var taperVSum = 0f
    private var taperN = 0
    private var dischargeRun = false
    private val bucketSum = FloatArray(21)
    private val bucketN = IntArray(21)
    // v4.5.0: calibration keeps its progress through gaps, short unplugs and restarts
    private var runLastPct = 0
    private var runBridgedMs = 0L
    private var runLastMa = 0f
    private var runTopMa = 0f
    private var nearFullMs = 0L
    private var unplugSinceMs = 0L
    private var lastCalMa = 0f
    private var lastDisPct = -1

    fun reset() {
        rOhm = 0.10f; rSamples = 0; prevV = 0f; prevIdisA = 0f; prevMs = 0L
        smoothedOcvV = 0f; lastMs = 0L; settledTicks = 0; hvLatched = false; evidence = 0f
        chgOcvV = 0f; chgSettledTicks = 0
        // v4.5.0: a governor restart no longer throws away the charge run or the discharge samples.
        lastCalMs = 0L; unplugSinceMs = 0L
    }

    /** Drops only the charge run in progress. The discharge-curve samples are kept (they add up over many unplugs). */
    private fun abortRuns() {
        chargeRun = false; chargeMah = 0f; taperMs = 0L; taperVSum = 0f; taperN = 0
        chargeTotalMs = 0L; chargeHighMs = 0L
        runBridgedMs = 0L; runLastMa = 0f; runTopMa = 0f; nearFullMs = 0L; unplugSinceMs = 0L
        dischargeRun = false
    }

    /**
     * Text form of the calibration profile for saving (plain text, no Android classes).
     * v2 also keeps the charge run in progress and the discharge-curve samples, so nothing learned is lost
     * when the phone is unplugged, the screen goes off, or the app restarts.
     */
    fun serialize(): String =
        "v2;$fullChargeMv;$fullChargeMah;$chargeDone;$dischargeDone;" + learnedMv.joinToString(",") +
            ";$calCapMah;$calSlow;$calQuality;$calCount;$chargeRun;$chargeStartPct;$runLastPct;$chargeMah;$chargeTotalMs;$chargeHighMs;" +
            bucketSum.joinToString(",") + ";" + bucketN.joinToString(",")

    fun load(text: String?) {
        if (text.isNullOrBlank()) return
        try {
            val p = text.split(";")
            if (p.size < 6 || (p[0] != "v1" && p[0] != "v2")) return
            fullChargeMv = p[1].toFloat(); fullChargeMah = p[2].toFloat()
            chargeDone = p[3].toBoolean(); dischargeDone = p[4].toBoolean()
            val c = p[5].split(",")
            for (i in 0 until minOf(21, c.size)) learnedMv[i] = c[i].toFloat()
            if (p.size >= 8) { calCapMah = p[6].toFloat(); calSlow = p[7].toBoolean() }
            if (p[0] == "v2" && p.size >= 18) {
                calQuality = p[8].toFloat().coerceIn(0.2f, 1f); calCount = p[9].toInt()
                if (p[10].toBoolean()) {
                    // resume the charge run that was in progress when the app stopped
                    chargeRun = true; chargeStartPct = p[11].toInt(); runLastPct = p[12].toInt()
                    chargeMah = p[13].toFloat(); chargeTotalMs = p[14].toLong(); chargeHighMs = p[15].toLong()
                }
                val bs = p[16].split(","); val bn = p[17].split(",")
                for (i in 0 until minOf(21, bs.size, bn.size)) { bucketSum[i] = bs[i].toFloat(); bucketN[i] = bn[i].toInt() }
            }
        } catch (_: Exception) {
            fullChargeMv = 0f; fullChargeMah = 0f; chargeDone = false; dischargeDone = false; learnedMv.fill(0f)
            calCapMah = 0f; calSlow = false; calQuality = 1f; calCount = 0
            chargeRun = false; bucketSum.fill(0f); bucketN.fill(0)
        }
    }

    private fun filledSteps(): Int { var n = 0; for (i in 0..20) if (bucketN[i] >= MIN_BUCKET_N) n++; return n }

    /** Returns the text to save when the profile changed since the last call, else null. */
    fun takeDirtySerialized(): String? {
        if (!dirty) return null
        dirty = false
        return serialize()
    }

    fun clearCalibration() {
        fullChargeMv = 0f; fullChargeMah = 0f; chargeDone = false; dischargeDone = false
        calCapMah = 0f; calSlow = false; calQuality = 1f; calCount = 0
        learnedMv.fill(0f); bucketSum.fill(0f); bucketN.fill(0); abortRuns(); dirty = true
    }

    /**
     * Calibration (v4.5.0, robust): it is learned once and then kept.
     *  - Charge: one charge from 50% or lower up to 100% records the full-charge voltage (this alone settles
     *    4.2 V vs 4.4 V) and the charged capacity. It no longer has to be undisturbed: gaps in the readings
     *    (screen off, sleep) are bridged, a short unplug is forgiven, progress survives a restart, and it
     *    completes when the charge tapers, or at 100% when the charger is pulled (counted a little lower).
     *    A new calibration is blended into the earlier one instead of replacing it.
     *  - Discharge: voltage samples at every 5% level are collected whenever the battery is in use, over as
     *    many unplugs as it takes; the curve is learned once 16 of the 21 steps have enough samples, and
     *    keeps improving afterwards.
     */
    private fun calibrate(nowMs: Long, vMv: Float, absMa: Float, pct: Int, discharging: Boolean, plugged: Boolean, ocvV: Float) {
        val dt = if (lastCalMs > 0L) nowMs - lastCalMs else 0L
        lastCalMs = nowMs
        if (pct !in 0..100) return
        val bridged = dt > 5_000L && dt <= MAX_BRIDGE_MS
        val step = if (dt in 1..5_000L || bridged) dt else 0L
        if (dt > MAX_BRIDGE_MS && chargeRun) { abortRuns(); dirty = true } // too long to know what the charger did
        val stepMa = if (bridged) (lastCalMa + absMa) / 2f else absMa
        lastCalMa = absMa

        if (plugged) {
            unplugSinceMs = 0L
            if (chargeRun && pct < runLastPct - 3) {
                // the level fell while plugged (heavy load): this run can no longer be trusted
                abortRuns()
            }
            if (!chargeRun) {
                chargeRun = true; chargeStartPct = pct; chargeMah = 0f; taperMs = 0L; taperVSum = 0f; taperN = 0
                chargeTotalMs = 0L; chargeHighMs = 0L; runBridgedMs = 0L; nearFullMs = 0L; runTopMa = 0f
                runLastPct = pct; dirty = true
            }
            chargeMah += stepMa * step / 3_600_000f
            chargeTotalMs += step
            if (bridged) runBridgedMs += step
            if ((stepMa / 1000f) * (vMv / 1000f) >= 15f) chargeHighMs += step
            if (pct > runLastPct) { runLastPct = pct; dirty = true }
            if (pct >= 99) { runLastMa = absMa; if (absMa > runTopMa) runTopMa = absMa }
            if (pct >= 100 && absMa <= 150f && vMv >= 3900f) {
                taperMs += step; taperVSum += vMv; taperN++
                if (taperMs >= 60_000L && taperN > 0) finishChargeRun(taperVSum / taperN, 0f, 1f)
            } else if (pct >= 100) {
                taperMs = 0L; taperVSum = 0f; taperN = 0
                // Many phones keep the gauge at 100% with a few hundred mA still flowing and never reach the
                // strict taper: a long stretch at 100% under 400 mA is accepted as nearly full.
                if (absMa <= 400f && vMv >= 3900f) {
                    nearFullMs += step
                    if (nearFullMs >= 120_000L) finishChargeRun(vMv, absMa * 0.15f, 0.85f)
                } else nearFullMs = 0L
            }
        } else {
            if (chargeRun) {
                if (unplugSinceMs == 0L) unplugSinceMs = nowMs
                val away = nowMs - unplugSinceMs
                if (pct >= 99 && chargeMah > 0f && runLastPct >= 99) {
                    // Unplugged at 100%: the taper never finished. Keep the charge, add an estimate of what the
                    // taper would still have added, and count this calibration a bit lower.
                    finishChargeRun(vMv, minOf(runTopMa * 0.25f, 200f), 0.6f)
                } else if (away > 180_000L || pct < runLastPct - 2) {
                    abortRuns(); dirty = true
                }
            }
            if (discharging) {
                // collect resting-voltage samples at every 5% step, across any number of unplugs
                val b = ((pct + 2) / 5).coerceIn(0, 20)
                if (kotlin.math.abs(pct - b * 5) <= 1 && bucketN[b] < MAX_BUCKET_N) { bucketSum[b] += ocvV * 1000f; bucketN[b]++ }
                if (pct != lastDisPct) {
                    lastDisPct = pct
                    learnCurveIfReady()
                }
            }
        }
    }

    private fun learnCurveIfReady() {
        if (filledSteps() < 16) return
        val tmp = FloatArray(21)
        for (i in 0..20) if (bucketN[i] >= MIN_BUCKET_N) tmp[i] = bucketSum[i] / bucketN[i]
        var last = Float.MAX_VALUE // voltage must fall as the level falls
        for (i in 20 downTo 0) {
            if (tmp[i] <= 0f) continue
            if (tmp[i] > last) tmp[i] = last
            last = tmp[i]
        }
        var changed = !dischargeDone
        for (i in 0..20) if (kotlin.math.abs(learnedMv[i] - tmp[i]) > 3f) changed = true
        if (changed) {
            for (i in 0..20) learnedMv[i] = tmp[i]
            dischargeDone = true; dirty = true
        }
    }

    private fun finishChargeRun(fullMv: Float, tailMah: Float, runQuality: Float) {
        val startPct = chargeStartPct
        fullChargeMv = fullMv
        if (startPct <= 50) {
            val charged = chargeMah + tailMah // tailMah: what the end of the taper would still have added
            val cap = charged / ((100 - startPct) / 100f)
            if (cap in 1000f..15000f) {
                var q = runQuality
                if (chargeTotalMs > 0L && runBridgedMs.toFloat() / chargeTotalMs > 0.4f) q *= 0.7f
                if (startPct > 40) q *= 0.8f
                val slow = chargeTotalMs > 0L && chargeHighMs.toFloat() / chargeTotalMs <= 0.2f
                if (calCapMah > 0f && cap in calCapMah * 0.75f..calCapMah * 1.33f) {
                    // follow up: blend the new reading into the earlier one
                    val a = if (q >= 0.85f) 0.5f else 0.3f
                    calCapMah = calCapMah * (1f - a) + cap * a
                    calQuality = maxOf(calQuality, q)
                } else {
                    calCapMah = cap
                    calQuality = q
                }
                fullChargeMah = charged
                calSlow = slow
                calCount++
            }
        }
        chargeDone = true; dirty = true
        chargeRun = false; chargeMah = 0f; taperMs = 0L; taperVSum = 0f; taperN = 0
        chargeTotalMs = 0L; chargeHighMs = 0L; runBridgedMs = 0L; nearFullMs = 0L; runTopMa = 0f
    }

    /**
     * @param dischargeMa current out of the battery in mA (positive = discharging, negative = charging)
     */
    fun update(
        nowMs: Long,
        voltageMv: Float,
        dischargeMa: Float,
        gaugePct: Int,
        discharging: Boolean,
        plugged: Boolean = !discharging
    ): BatteryTruthState {
        if (voltageMv < 2500f || voltageMv > 5000f) return current(false, gaugePct, 0f)
        val vV = voltageMv / 1000f
        val iA = dischargeMa / 1000f

        // Learn internal resistance from a clear load step seen within 2 s.
        if (prevMs > 0L && nowMs - prevMs in 1..2000L) {
            val dI = iA - prevIdisA
            if (abs(dI) >= 0.4f) {
                val r = (prevV - vV) / dI
                if (r in 0.02f..0.30f) {
                    rOhm += (r - rOhm) * (if (rSamples < 8) 0.25f else 0.08f)
                    rSamples++
                }
            }
        }
        prevV = vV; prevIdisA = iA; prevMs = nowMs

        val sagV = (iA.coerceAtLeast(0f)) * rOhm
        val ocv = vV + sagV
        calibrate(nowMs, voltageMv, abs(dischargeMa), gaugePct, discharging, plugged, ocv)
        val dt = if (lastMs > 0L) (nowMs - lastMs).coerceIn(1L, 5000L) else 0L
        lastMs = nowMs

        if (!discharging) {
            // Charging voltage is pushed up by the charger: the discharge grade is off, the charge grade is separate (below).
            smoothedOcvV = 0f
            settledTicks = 0
            if (ocv > BatteryTruthMath.HV_CERTAIN_V + 0.04f) hvLatched = true
            // v3.6.6: while charging, take the charge current's voltage rise (I x R) back off instead.
            val chargeA = -iA
            if (chargeA >= CHG_MIN_A) {
                val cocv = vV - chargeA * rOhm
                val a = if (chgOcvV <= 0f) 1f else (1f - exp(-dt / 20_000f)).coerceIn(0.002f, 1f)
                chgOcvV = if (chgOcvV <= 0f) cocv else chgOcvV + (cocv - chgOcvV) * a
                if (chgSettledTicks < 100_000) chgSettledTicks++
            } else {
                chgOcvV = 0f; chgSettledTicks = 0
            }
            return currentCharging(gaugePct, sagV * 1000f)
        }

        val alpha = if (smoothedOcvV <= 0f) 1f else (1f - exp(-dt / 20_000f)).coerceIn(0.002f, 1f)
        smoothedOcvV = if (smoothedOcvV <= 0f) ocv else smoothedOcvV + (ocv - smoothedOcvV) * alpha
        if (settledTicks < 100_000) settledTicks++

        if (smoothedOcvV > BatteryTruthMath.HV_CERTAIN_V) hvLatched = true
        if (gaugePct in 5..95) {
            val std = BatteryTruthMath.socFromOcv(smoothedOcvV, false)
            val hv = BatteryTruthMath.socFromOcv(smoothedOcvV, true)
            val diff = (abs(std - gaugePct) - abs(hv - gaugePct)).coerceIn(-30f, 30f)
            evidence += (diff - evidence) * 0.01f
        }
        return current(true, gaugePct, sagV * 1000f)
    }

    /**
     * Real level while charging. The charger pushes the voltage up, so this is only trusted between 5% and 90%
     * (before the constant-voltage taper), after the voltage has settled, once the chemistry is known, and it may
     * never stray more than 10 points from the gauge. Flagged charging = true so the Afterburn decision ignores it.
     */
    private fun currentCharging(gaugePct: Int, sagMv: Float): BatteryTruthState {
        val chem = chemistry()
        if (chgOcvV <= 0f || chgSettledTicks < CHG_SETTLE_TICKS || chem == BatteryChemistry.UNKNOWN || gaugePct !in 5..90) {
            return current(false, gaugePct, sagMv)
        }
        val learned = if (dischargeDone) BatteryTruthMath.socFromLearned(chgOcvV * 1000f, learnedMv) else -1f
        val raw = if (learned >= 0f) learned else BatteryTruthMath.socFromOcv(chgOcvV, chem == BatteryChemistry.HIGH_VOLTAGE)
        val pct = raw.coerceIn((gaugePct - 10).coerceAtLeast(0).toFloat(), (gaugePct + 10).coerceAtMost(100).toFloat())
        val conf = (25 + rSamples.coerceAtMost(10) * 3 + (chgSettledTicks / 40).coerceAtMost(20) +
            (if (dischargeDone) 10 else 0)).coerceIn(0, 70)
        return BatteryTruthState(true, pct, pct - gaugePct, chem, rOhm * 1000f, sagMv, chgOcvV * 1000f, conf,
            chargeDone, dischargeDone, runLabel(), fullChargeMv, fullChargeMah, rSamples, calCapMah, calSlow, true,
            calDischargeSteps = filledSteps(), calChargeRunPct = if (chargeRun) runLastPct else -1, calQuality = calQuality)
    }

    private companion object {
        const val MAX_BRIDGE_MS = 30L * 60_000L
        const val MIN_BUCKET_N = 20
        const val MAX_BUCKET_N = 3000
        const val CHG_MIN_A = 0.15f
        const val CHG_SETTLE_TICKS = 60
    }

    private fun chemistry(): BatteryChemistry = when {
        fullChargeMv >= 4270f -> BatteryChemistry.HIGH_VOLTAGE
        fullChargeMv in 4000f..4269f -> BatteryChemistry.STANDARD
        hvLatched -> BatteryChemistry.HIGH_VOLTAGE
        evidence > 4f -> BatteryChemistry.HIGH_VOLTAGE
        evidence < -4f -> BatteryChemistry.STANDARD
        settledTicks > 400 && smoothedOcvV in 3.5f..4.18f && evidence <= 0f -> BatteryChemistry.STANDARD
        else -> BatteryChemistry.UNKNOWN
    }

    private fun current(valid: Boolean, gaugePct: Int, sagMv: Float): BatteryTruthState {
        val chem = chemistry()
        val resting = if (smoothedOcvV > 0f) smoothedOcvV * 1000f else 0f
        if (!valid || smoothedOcvV <= 0f || chem == BatteryChemistry.UNKNOWN || gaugePct !in 0..100) {
            return BatteryTruthState(false, -1f, 0f, chem, rOhm * 1000f, sagMv, resting, 0,
                chargeDone, dischargeDone, runLabel(), fullChargeMv, fullChargeMah, rSamples, calCapMah, calSlow,
                calDischargeSteps = filledSteps(), calChargeRunPct = if (chargeRun) runLastPct else -1, calQuality = calQuality)
        }
        val learned = if (dischargeDone) BatteryTruthMath.socFromLearned(smoothedOcvV * 1000f, learnedMv) else -1f
        val raw = if (learned >= 0f) learned else BatteryTruthMath.socFromOcv(smoothedOcvV, chem == BatteryChemistry.HIGH_VOLTAGE)
        // Safety: never stray far from the gauge, a curve is an estimate.
        val pct = raw.coerceIn((gaugePct - 20).coerceAtLeast(0).toFloat(), (gaugePct + 20).coerceAtMost(100).toFloat())
        val conf = (30 + (rSamples.coerceAtMost(10) * 4) + (settledTicks / 40).coerceAtMost(30) +
            (if (chargeDone) 10 else 0) + (if (dischargeDone) 15 else 0)).coerceIn(0, 100)
        return BatteryTruthState(true, pct, pct - gaugePct, chem, rOhm * 1000f, sagMv, resting, conf,
            chargeDone, dischargeDone, runLabel(), fullChargeMv, fullChargeMah, rSamples, calCapMah, calSlow,
                calDischargeSteps = filledSteps(), calChargeRunPct = if (chargeRun) runLastPct else -1, calQuality = calQuality)
    }

    private fun runLabel(): String = when {
        chargeRun && chargeStartPct <= 50 -> "charge"
        !dischargeDone && lastDisPct >= 0 && filledSteps() > 0 -> "discharge"
        else -> ""
    }
}
