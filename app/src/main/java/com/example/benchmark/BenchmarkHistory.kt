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

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Whether the GPU really ran at its top clock during a test that loads it. */
enum class GpuPeak { NOT_APPLICABLE, VERIFIED, UNSUPPORTED, FAILED }

data class TestResult(
    val key: String,
    val kind: BenchKind,
    val cpus: String,
    val score: Float,
    /** Mean clock in MHz as reported by the kernel, per "cpu<policy>" or "gpu". */
    val clocksMhz: Map<String, Int>,
    val watts: Float,
    val peakCpuC: Float,
    val peakGpuC: Float,
    /** False when the threads could not be kept on the requested cores. */
    val pinned: Boolean,
    /** GPU score of the combined test ([score] is then the CPU score). NaN otherwise. */
    val gpuScore: Float = Float.NaN,
    val gpuPeak: GpuPeak = GpuPeak.NOT_APPLICABLE,
    val gpuTargetMhz: Int = 0,
    /** Power readings taken, and how many differed from the one before (gauges can repeat a value). */
    val powerSamples: Int = 0,
    val freshSamples: Int = 0
) {
    /** False when the test did not run as intended, so it must not count towards a total. */
    val verified: Boolean get() =
        (pinned || kind == BenchKind.GPU) && gpuPeak != GpuPeak.UNSUPPORTED && gpuPeak != GpuPeak.FAILED
    /** NaN for the combined test: CPU and GPU share one power reading. */
    val perWatt: Float get() = if (kind == BenchKind.CPU_GPU || watts.isNaN() || watts <= 0f) Float.NaN else score / watts
}

data class BenchRun(
    val startedMs: Long,
    val mode: BenchMode,
    val ignoredSafety: Boolean,
    val abort: AbortReason?,
    val kernel: String,
    val device: String,
    val appVersion: String,
    val workload: Int,
    val results: List<TestResult>
) {
    /**
     * Geometric mean of every score of a finished run, times 10. CPU and GPU scores use different units, so a
     * sum would let the biggest numbers dominate; here the same percentage change in any test counts equally.
     * NaN for a partial run or when any test could not be verified.
     */
    val totalScore: Float get() {
        if (abort != null || results.none { it.key == "combined" } || !results.all { it.verified }) return Float.NaN
        val scores = results.flatMap { listOf(it.score) + if (it.gpuScore.isNaN()) emptyList() else listOf(it.gpuScore) }
        if (scores.any { !(it > 0f) }) return Float.NaN
        return (kotlin.math.exp(scores.map { kotlin.math.ln(it.toDouble()) }.average()) * 10.0).toFloat()
    }
}

/** Newest-first store with hard limits on runs, results, text length and file size. */
class BenchmarkHistory(private val file: File) {
    companion object {
        const val MAX_RUNS = 50
        const val MAX_RESULTS = 12
        const val MAX_TEXT = 96
        const val MAX_FILE_BYTES = 256 * 1024

        fun encode(runs: List<BenchRun>): String = JSONArray().apply { runs.forEach { put(runJson(it)) } }.toString()

        /** Damaged entries are skipped, never guessed. */
        fun decode(text: String): List<BenchRun> {
            val arr = try { JSONArray(text) } catch (_: Exception) { return emptyList() }
            val out = ArrayList<BenchRun>()
            for (i in 0 until minOf(arr.length(), MAX_RUNS)) {
                try { out.add(parseRun(arr.getJSONObject(i))) } catch (_: Exception) { }
            }
            return out
        }

        fun limit(runs: List<BenchRun>): List<BenchRun> {
            var kept = runs.take(MAX_RUNS).map { it.copy(results = it.results.take(MAX_RESULTS)) }
            while (kept.size > 1 && encode(kept).toByteArray().size > MAX_FILE_BYTES) kept = kept.dropLast(1)
            return kept
        }

        private fun clip(s: String) = s.take(MAX_TEXT)
        private fun JSONObject.num(name: String, v: Float) { if (!v.isNaN() && !v.isInfinite()) put(name, v.toDouble()) }
        private fun JSONObject.readNum(name: String): Float = optDouble(name, Double.NaN).toFloat()

        private fun runJson(r: BenchRun) = JSONObject().apply {
            put("t", r.startedMs); put("mode", r.mode.name); put("unsafe", r.ignoredSafety)
            r.abort?.let { put("abort", it.name) }
            put("kernel", clip(r.kernel)); put("device", clip(r.device)); put("app", clip(r.appVersion)); put("wl", r.workload)
            put("results", JSONArray().apply { r.results.forEach { put(resultJson(it)) } })
        }

        private fun resultJson(t: TestResult) = JSONObject().apply {
            put("key", clip(t.key)); put("kind", t.kind.name); put("cpus", clip(t.cpus)); put("pinned", t.pinned)
            num("score", t.score); num("w", t.watts); num("cpuC", t.peakCpuC); num("gpuC", t.peakGpuC); num("gpuScore", t.gpuScore)
                put("gpuPeak", t.gpuPeak.name); put("gpuTarget", t.gpuTargetMhz)
                put("power", t.powerSamples); put("fresh", t.freshSamples)
            put("mhz", JSONObject().apply { t.clocksMhz.entries.take(9).forEach { put(it.key, it.value) } })
        }

        private fun parseRun(o: JSONObject): BenchRun {
            val arr = o.getJSONArray("results")
            return BenchRun(
                startedMs = o.getLong("t"),
                mode = BenchMode.valueOf(o.getString("mode")),
                ignoredSafety = o.getBoolean("unsafe"),
                abort = o.optString("abort").takeIf { it.isNotEmpty() }?.let { AbortReason.valueOf(it) },
                kernel = o.optString("kernel"),
                device = o.optString("device"),
                appVersion = o.optString("app"),
                workload = o.getInt("wl"),
                results = (0 until minOf(arr.length(), MAX_RESULTS)).map { parseResult(arr.getJSONObject(it)) }
            )
        }

        private fun parseResult(o: JSONObject): TestResult {
            val mhz = o.optJSONObject("mhz")
            val clocks = LinkedHashMap<String, Int>()
            mhz?.keys()?.forEach { clocks[it] = mhz.getInt(it) }
            return TestResult(
                o.getString("key"), BenchKind.valueOf(o.getString("kind")), o.optString("cpus"), o.getDouble("score").toFloat(),
                clocks, o.readNum("w"), o.readNum("cpuC"), o.readNum("gpuC"), o.getBoolean("pinned"), o.readNum("gpuScore"),
                GpuPeak.values().firstOrNull { it.name == o.optString("gpuPeak") } ?: GpuPeak.NOT_APPLICABLE,
                o.optInt("gpuTarget", 0), o.optInt("power", 0), o.optInt("fresh", 0)
            )
        }
    }

    fun load(): List<BenchRun> =
        if (file.isFile && file.length() <= MAX_FILE_BYTES) decode(file.readText()) else emptyList()

    fun sizeBytes(): Long = if (file.isFile) file.length() else 0L

    /** Returns the list as stored after adding [run]. */
    fun add(run: BenchRun): List<BenchRun> {
        val next = limit(listOf(run) + load())
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(encode(next))
        if (!tmp.renameTo(file)) { file.writeText(tmp.readText()); tmp.delete() }
        return next
    }

    fun clear() {
        file.delete()
    }
}
