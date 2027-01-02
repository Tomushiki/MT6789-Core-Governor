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

package com.example.benchmark

import com.example.governor.CalPoint
import com.example.governor.CalibratedBase
import com.example.governor.CalibratedCurve
import com.example.governor.LoadState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One measured operating point. [mw] is whole-phone draw minus the idle average. */
data class OppSample(
    val requestedMhz: Int,
    val achievedMhz: Int,
    val mw: Float,
    val samples: Int,
    /** Work per second in benchmark score units: per core for CPU, whole GPU for "gpu". NaN = not measured. */
    val rate: Float = Float.NaN,
    /** Cores loaded for this point (1 for the GPU). 0 = unknown, saved by an older build. */
    val cores: Int = 0
) {
    /** Score of the whole cluster or GPU. */
    val score: Float get() = if (cores > 0) rate * cores else Float.NaN
    /** Score per watt above idle. */
    val perWatt: Float get() = if (mw > 0f) score * 1000f / mw else Float.NaN
    val perGhz: Float get() = if (achievedMhz > 0) rate * 1000f / achievedMhz else Float.NaN
    val clamped: Boolean get() = CalibrationRules.isClamped(requestedMhz, achievedMhz)
}

/** Every CPU core and the GPU loaded together. Power is whole-phone draw, idle included. */
data class CombinedSample(val clockPct: Int, val loadPct: Int, val predictedMw: Float, val measuredMw: Float,
    val gpuClockPct: Int = clockPct, val gpuLoadPct: Int = loadPct)

data class CalibrationProfile(
    val kernel: String,
    val device: String,
    val createdMs: Long,
    val appVersion: String,
    val ignoredSafety: Boolean,
    val idleMw: Float,
    /** Keyed like PowerModel components: "cpu_<policy>" and "gpu". */
    val components: Map<String, List<OppSample>>,
    /** How far the sum of the parts was from the measured CPU+GPU load, in percent. */
    val combinedErrorPct: Float,
    /** Power at 50% load as a share of full load, at the same clock, per component. */
    val halfShare: Map<String, Float> = emptyMap(),
    val combined: List<CombinedSample> = emptyList()
) {
    /** Measured over predicted draw above idle with CPU and GPU busy together. 1 = the parts simply add up. */
    val combinedFactor: Float get() {
        val stat = Stat()
        combined.filter { it.loadPct == 100 && it.gpuLoadPct == 100 }.forEach { if (it.predictedMw > idleMw) stat.add((it.measuredMw - idleMw) / (it.predictedMw - idleMw)) }
        return if (stat.count == 0) 1f else stat.mean().coerceIn(0.6f, 1.4f)
    }
    val pointCount: Int get() = components.values.sumOf { it.size }
    val clampedCount: Int get() = components.values.sumOf { list -> list.count { it.clamped } }

    /** Mean performance per GHz of one component over its measured clocks. */
    fun perGhz(id: String): Float {
        val stat = Stat()
        components[id].orEmpty().forEach { stat.add(it.perGhz) }
        return stat.mean()
    }

    fun toBase(): CalibratedBase = CalibratedBase(
        idleMw,
        components.mapValues { (_, list) -> CalibratedCurve(list.map { CalPoint(it.achievedMhz, it.mw) }) }
            .filterValues { it.isUsable },
        halfShare,
        combinedFactor,
        combined.filter { it.predictedMw > idleMw && it.measuredMw > idleMw }.map {
            LoadState(
                it.clockPct / 100f, it.gpuClockPct / 100f, it.loadPct / 100f, it.gpuLoadPct / 100f,
                ((it.measuredMw - idleMw) / (it.predictedMw - idleMw)).coerceIn(0.6f, 1.8f)
            )
        }
    )
}

enum class CalProblem { NO_POWER, NO_GPU_CONTROL, WRITE_FAILED, UNSTABLE_IDLE, TOO_FEW_POINTS, NOT_PINNED, BELOW_NOISE, COMBINED_MISMATCH }

object CalibrationRules {
    /** An extended run settles and measures one and a half times as long. */
    fun windowMs(baseMs: Long, extended: Boolean): Long = if (extended) baseMs * 3 / 2 else baseMs

    /**
     * Extended run timing. Every clock and mix is still measured; only the waiting adapts, so the whole run
     * lands near [EXTENDED_BUDGET_MS]. A reading ends once power holds steady, and a noisy one runs longer
     * while the run is on schedule. A warm phone still cools for as long as it did before.
     */
    const val EXTENDED_BUDGET_MS = 570_000L
    const val EXTENDED_COOL_MIN_MS = 1_000L
    const val EXTENDED_SETTLE_MS = 2_000L
    const val EXTENDED_MEASURE_MIN_MS = 3_000L
    const val EXTENDED_MEASURE_MAX_MS = 7_000L
    const val STEADY_SAMPLES = 5
    const val STEADY_TOLERANCE = 0.03f
    const val STEADY_FLOOR_MW = 40f
    /** Cool-down, settle and worker start-up around one reading, when the phone is already cool. */
    private const val STEP_OVERHEAD_MS = 4_000L

    /** Longest the next reading may run, sharing the time left over the steps left. */
    fun measureCapMs(remainingMs: Long, stepsLeft: Int): Long =
        (remainingMs / stepsLeft.coerceAtLeast(1) - STEP_OVERHEAD_MS)
            .coerceIn(EXTENDED_MEASURE_MIN_MS, EXTENDED_MEASURE_MAX_MS)

    /** True when the older and newer ends of the last [STEADY_SAMPLES] readings agree. */
    fun steady(mw: List<Float>): Boolean {
        if (mw.size < STEADY_SAMPLES) return false
        val last = mw.takeLast(STEADY_SAMPLES)
        val older = last.take(STEADY_SAMPLES / 2).average().toFloat()
        val newer = last.takeLast(STEADY_SAMPLES / 2).average().toFloat()
        return kotlin.math.abs(newer - older) <= maxOf(newer * STEADY_TOLERANCE, STEADY_FLOOR_MW)
    }

    const val OPPS_PER_COMPONENT = 4
    const val MIN_POINTS = 2
    const val MIN_TOP_MW = 50f
    const val MAX_COMBINED_ERROR_PCT = 100f
    const val IDLE_TOLERANCE = 0.25f
    const val MIN_SAMPLES = 4
    const val EXTENDED_OPPS = 16

    /** One CPU+GPU state to measure: clock positions (0..1 of the table) and load percents. */
    data class Mix(val cpuClock: Float, val gpuClock: Float, val cpuLoad: Int, val gpuLoad: Int)

    fun mixes(extended: Boolean): List<Mix> {
        if (!extended) {
            return listOf(0.5f to 100, 0.75f to 100, 1f to 50, 1f to 100).map { (c, l) -> Mix(c, c, l, l) } +
                listOf(Mix(1f, 1f, 100, 0), Mix(1f, 1f, 50, 100), Mix(1f, 1f, 100, 50))
        }
        val loads = listOf(100 to 0, 50 to 0, 100 to 100, 50 to 50, 100 to 50, 50 to 100, 25 to 100, 100 to 25)
        return listOf(0.5f, 0.75f, 1f).flatMap { c -> loads.map { (a, b) -> Mix(c, c, a, b) } } +
            listOf(Mix(1f, 0.5f, 100, 100), Mix(0.5f, 1f, 100, 100))
    }

    fun isClamped(requestedMhz: Int, achievedMhz: Int): Boolean =
        kotlin.math.abs(requestedMhz - achievedMhz) > requestedMhz * 0.03f

    /** Up to [n] entries spread over an ascending list, always including both ends. */
    fun <T> spread(sorted: List<T>, n: Int = OPPS_PER_COMPONENT): List<T> {
        if (sorted.size <= n || n < 2) return sorted
        return (0 until n).map { sorted[(it * (sorted.lastIndex) + (n - 1) / 2) / (n - 1)] }.distinct()
    }

    fun idleStable(previous: Float, next: Float): Boolean =
        previous > 0f && next > 0f && kotlin.math.abs(previous - next) <= next * IDLE_TOLERANCE

    /** [expected] lists every component that must be present, with how many distinct clocks it can offer. */
    fun validate(p: CalibrationProfile, expected: Map<String, Int>): CalProblem? {
        if (p.idleMw.isNaN() || p.idleMw <= 0f) return CalProblem.NO_POWER
        for ((id, offered) in expected) {
            val points = p.components[id].orEmpty().filter { it.samples >= MIN_SAMPLES }
            val need = minOf(MIN_POINTS, offered).coerceAtLeast(2)
            if (points.map { it.achievedMhz }.distinct().size < need) return CalProblem.TOO_FEW_POINTS
            val top = points.maxByOrNull { it.achievedMhz } ?: return CalProblem.TOO_FEW_POINTS
            if (top.mw < MIN_TOP_MW) return CalProblem.BELOW_NOISE
        }
        if (p.combinedErrorPct.isNaN() || p.combinedErrorPct > MAX_COMBINED_ERROR_PCT) return CalProblem.COMBINED_MISMATCH
        return null
    }
}

/** One profile per kernel and device, newest first, with hard limits on everything. */
class CalibrationStore(private val file: File) {
    companion object {
        const val MAX_PROFILES = 4
        const val MAX_COMPONENTS = 9
        const val MAX_POINTS = 16
        const val MAX_COMBINED = 40
        const val MAX_FILE_BYTES = 32 * 1024

        fun encode(list: List<CalibrationProfile>): String =
            JSONArray().apply { list.forEach { put(toJson(it)) } }.toString()

        /** Damaged entries are skipped, never repaired. */
        fun decode(text: String): List<CalibrationProfile> {
            val arr = try { JSONArray(text) } catch (_: Exception) { return emptyList() }
            val out = ArrayList<CalibrationProfile>()
            for (i in 0 until minOf(arr.length(), MAX_PROFILES)) {
                try { out.add(parse(arr.getJSONObject(i))) } catch (_: Exception) { }
            }
            return out
        }

        private fun toJson(p: CalibrationProfile) = JSONObject().apply {
            put("kernel", p.kernel.take(96)); put("device", p.device.take(96)); put("t", p.createdMs)
            put("app", p.appVersion.take(32)); put("unsafe", p.ignoredSafety)
            put("idle", p.idleMw.toDouble()); put("err", p.combinedErrorPct.toDouble())
            put("half", JSONObject().apply { p.halfShare.entries.take(MAX_COMPONENTS).forEach { put(it.key.take(16), it.value.toDouble()) } })
            put("both", JSONArray().apply {
                p.combined.take(MAX_COMBINED).forEach {
                    put(JSONArray().put(it.clockPct).put(it.loadPct).put(it.predictedMw.toDouble()).put(it.measuredMw.toDouble()).put(it.gpuClockPct).put(it.gpuLoadPct))
                }
            })
            put("comps", JSONObject().apply {
                p.components.entries.take(MAX_COMPONENTS).forEach { (id, points) ->
                    put(id.take(16), JSONArray().apply {
                        points.take(MAX_POINTS).forEach {
                            val rate = if (it.rate.isNaN() || it.rate.isInfinite()) -1.0 else it.rate.toDouble()
                            put(JSONArray().put(it.requestedMhz).put(it.achievedMhz).put(it.mw.toDouble()).put(it.samples).put(rate).put(it.cores))
                        }
                    })
                }
            })
        }

        private fun parse(o: JSONObject): CalibrationProfile {
            val comps = o.getJSONObject("comps")
            val map = LinkedHashMap<String, List<OppSample>>()
            comps.keys().asSequence().take(MAX_COMPONENTS).forEach { id ->
                val arr = comps.getJSONArray(id)
                map[id] = (0 until minOf(arr.length(), MAX_POINTS)).map {
                    val p = arr.getJSONArray(it)
                    val rate = p.optDouble(4, -1.0).toFloat()
                    OppSample(p.getInt(0), p.getInt(1), p.getDouble(2).toFloat(), p.getInt(3), if (rate < 0f) Float.NaN else rate, p.optInt(5, 0))
                }
            }
            val half = LinkedHashMap<String, Float>()
            o.optJSONObject("half")?.let { h -> h.keys().forEach { half[it] = h.getDouble(it).toFloat() } }
            val both = o.optJSONArray("both")
            val combined = (0 until minOf(both?.length() ?: 0, MAX_COMBINED)).map {
                val c = both!!.getJSONArray(it)
                CombinedSample(c.getInt(0), c.getInt(1), c.getDouble(2).toFloat(), c.getDouble(3).toFloat(),
                    c.optInt(4, c.getInt(0)), c.optInt(5, c.getInt(1)))
            }
            return CalibrationProfile(
                o.getString("kernel"), o.getString("device"), o.getLong("t"), o.optString("app"),
                o.getBoolean("unsafe"), o.getDouble("idle").toFloat(), map, o.getDouble("err").toFloat(),
                half, combined
            )
        }
    }

    private fun load(): List<CalibrationProfile> =
        if (file.isFile && file.length() <= MAX_FILE_BYTES) decode(file.readText()) else emptyList()

    fun find(kernel: String, device: String): CalibrationProfile? =
        load().firstOrNull { it.kernel == kernel.take(96) && it.device == device.take(96) }

    fun sizeBytes(): Long = if (file.isFile) file.length() else 0L

    fun save(p: CalibrationProfile) {
        val others = load().filterNot { it.kernel == p.kernel.take(96) && it.device == p.device.take(96) }
        write((listOf(p) + others).take(MAX_PROFILES))
    }

    fun remove(kernel: String, device: String) =
        write(load().filterNot { it.kernel == kernel.take(96) && it.device == device.take(96) })

    private fun write(list: List<CalibrationProfile>) {
        var kept = list
        while (kept.size > 1 && encode(kept).toByteArray().size > MAX_FILE_BYTES) kept = kept.dropLast(1)
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(encode(kept))
        if (!tmp.renameTo(file)) { file.writeText(tmp.readText()); tmp.delete() }
    }
}
