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

import android.os.SystemClock
import com.example.model.CpuPolicySpec
import com.example.model.HardwareSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Idle, then each CPU cluster alone, the GPU alone, then both together. Parts that are not under test stay
 * at their lowest clock, so (load - idle) belongs to the part under test. Returns null when aborted.
 */
internal class CalibrationRunner(
    private val host: BenchmarkHost,
    private val sensors: BenchmarkSensors,
    private val hw: HardwareSpec,
    private val listener: Listener,
    extended: Boolean = false
) {
    private val idleWindowMs = CalibrationRules.windowMs(IDLE_WINDOW_MS, extended)
    private val settleMs = CalibrationRules.windowMs(SETTLE_MS, extended)
    private val measureMs = CalibrationRules.windowMs(MEASURE_MS, extended)
    interface Listener {
        /** Applies the safety rules; false = stop now. */
        fun observe(sample: BenchSample): Boolean
        fun progress(step: Int, steps: Int, label: String, cooling: Boolean)
        fun isCool(sample: BenchSample): Boolean
    }

    class Outcome(
        val idleMw: Float,
        val components: Map<String, List<OppSample>>,
        val combinedErrorPct: Float,
        val problem: CalProblem? = null,
        val halfShare: Map<String, Float> = emptyMap(),
        val combined: List<CombinedSample> = emptyList()
    )

    private class Reading(val mw: Float, val samples: Int, val clocks: Map<String, Int>, val unitsPerSec: Float)

    private class Stop(val problem: CalProblem?) : RuntimeException()

    private val policies = hw.cpuPolicies.filter { it.relatedCpus.isNotEmpty() && it.availableFreqsKhz.isNotEmpty() }
        .sortedBy { it.policyId }
    private val gpuOpps = hw.gpu.oppTable.sortedBy { it.freqKhz }
    private var step = 0
    private var steps = 0

    fun expected(): Map<String, Int> =
        policies.associate { "cpu_${it.policyId}" to it.availableFreqsKhz.distinct().size } + ("gpu" to gpuOpps.size)

    suspend fun run(): Outcome? {
        val cpuPlan = policies.map { p -> p to CalibrationRules.spread(p.availableFreqsKhz.sorted().distinct()) }
        val gpuPlan = CalibrationRules.spread(gpuOpps.indices.toList())
        steps = 1 + cpuPlan.sumOf { it.second.size } + gpuPlan.size + 3 + policies.size + 2
        return try {
            lowestEverything()
            val idle = idle()
            val points = LinkedHashMap<String, List<OppSample>>()
            for ((policy, freqs) in cpuPlan) points["cpu_${policy.policyId}"] = freqs.map { cpuPoint(policy, it, idle) }
            points["gpu"] = gpuPlan.map { gpuPoint(it, idle) }
            val half = LinkedHashMap<String, Float>()
            for ((policy, freqs) in cpuPlan) {
                val id = "cpu_${policy.policyId}"
                half[id] = shareOf(cpuPoint(policy, freqs.last(), idle, 50), points.getValue(id).last())
            }
            half["gpu"] = shareOf(gpuPoint(gpuPlan.last(), idle, 50), points.getValue("gpu").last())
            val combined = ArrayList<CombinedSample>()
            val error = combinedError(idle, points, half, combined)
            Outcome(idle, points, error, null, half, combined)
        } catch (s: Stop) {
            s.problem?.let { Outcome(Float.NaN, emptyMap(), Float.NaN, it) }
        }
    }

    private suspend fun write(path: String, value: String) {
        if (!host.writeSysfs(path, value)) throw Stop(CalProblem.WRITE_FAILED)
    }

    private suspend fun setCpu(p: CpuPolicySpec, khz: Long) {
        write("${p.path}/scaling_min_freq", p.availableFreqsKhz.min().toString())
        write("${p.path}/scaling_max_freq", khz.toString())
        // Some governors refuse a raised minimum; the achieved clock is recorded either way.
        host.writeSysfs("${p.path}/scaling_min_freq", khz.toString())
    }

    private suspend fun setGpu(position: Int) {
        write(hw.gpu.gpufreqFixOppPath!!, gpuOpps[position].oppIndex.toString())
    }

    private suspend fun lowestEverything() {
        for (p in policies) setCpu(p, p.availableFreqsKhz.min())
        setGpu(0)
    }

    private suspend fun sample(): BenchSample {
        val s = sensors.sample(hw)
        host.calibrationHeartbeat()
        if (!listener.observe(s)) throw Stop(null)
        return s
    }

    private suspend fun hold(ms: Long, workers: List<Workers>) {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            delay(SAMPLE_MS)
            sample()
            workers.forEach { it.heartbeatMs = SystemClock.elapsedRealtime() }
            if (workers.any { it.failed }) throw Stop(CalProblem.NOT_PINNED)
        }
    }

    private suspend fun measure(ms: Long, workers: List<Workers>): Reading {
        val watts = Stat()
        val clocks = LinkedHashMap<String, Stat>()
        val end = SystemClock.elapsedRealtime() + ms
        val fromNanos = System.nanoTime()
        val fromUnits = workers.sumOf { it.done.get() }
        while (SystemClock.elapsedRealtime() < end) {
            delay(SAMPLE_MS)
            val s = sample()
            workers.forEach { it.heartbeatMs = SystemClock.elapsedRealtime() }
            if (workers.any { it.failed }) throw Stop(CalProblem.NOT_PINNED)
            watts.add(s.watts)
            s.clocksMhz.forEach { (k, v) -> clocks.getOrPut(k) { Stat() }.add(v.toFloat()) }
        }
        val seconds = (System.nanoTime() - fromNanos) / 1e9
        val perSec = ((workers.sumOf { it.done.get() } - fromUnits) / seconds).toFloat()
        if (watts.count < CalibrationRules.MIN_SAMPLES) throw Stop(CalProblem.NO_POWER)
        return Reading(watts.mean() * 1000f, watts.count, clocks.mapValues { it.value.mean().toInt() }, perSec)
    }

    private suspend fun idle(): Float {
        listener.progress(++step, steps, "idle", false)
        hold(SETTLE_IDLE_MS, emptyList())
        var previous = measure(idleWindowMs, emptyList()).mw
        repeat(3) {
            val next = measure(idleWindowMs, emptyList()).mw
            if (CalibrationRules.idleStable(previous, next)) return (previous + next) / 2f
            previous = next
        }
        throw Stop(CalProblem.UNSTABLE_IDLE)
    }

    private suspend fun coolDown(label: String) {
        listener.progress(++step, steps, label, true)
        val start = SystemClock.elapsedRealtime()
        while (true) {
            delay(SAMPLE_MS)
            val s = sample()
            val waited = SystemClock.elapsedRealtime() - start
            if (waited >= COOL_MAX_MS || (waited >= COOL_MIN_MS && listener.isCool(s))) break
        }
        listener.progress(step, steps, label, false)
    }

    private suspend fun <T> loaded(tests: List<BenchStep>, block: suspend (List<Workers>) -> T): T {
        val workers = tests.map { Workers(it) }
        try {
            for (w in workers) {
                if (!w.launch()) throw Stop(CalProblem.NOT_PINNED)
                if (w.step.cpus.isNotEmpty() && !pinWorkers(host, w)) throw Stop(CalProblem.NOT_PINNED)
                w.release(settleMs + measureMs + 3_000L)
            }
            val result = block(workers)
            if (workers.any { it.step.cpus.isNotEmpty() && !workersStayPinned(it) }) throw Stop(CalProblem.NOT_PINNED)
            return result
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                workers.forEach { it.finish() }
                removeBenchCpuset(host)
            }
        }
    }

    private suspend fun settleAndMeasure(workers: List<Workers>): Reading {
        hold(settleMs, workers)
        return measure(measureMs, workers)
    }

    private fun shareOf(half: OppSample, full: OppSample): Float =
        if (full.mw > 0f) (half.mw / full.mw).coerceIn(0.18f, 1f) else 1f

    private suspend fun cpuPoint(p: CpuPolicySpec, khz: Long, idle: Float, loadPct: Int = 100): OppSample {
        coolDown("cpu_${p.policyId}")
        setCpu(p, khz)
        val test = BenchStep("cal", BenchKind.CPU_CLUSTER, p.relatedCpus, loadPct)
        val r = loaded(listOf(test)) { settleAndMeasure(it) }
        setCpu(p, p.availableFreqsKhz.min())
        val achieved = r.clocks["cpu${p.policyId}"] ?: throw Stop(CalProblem.TOO_FEW_POINTS)
        return OppSample((khz / 1000L).toInt(), achieved, r.mw - idle, r.samples, r.unitsPerSec / p.relatedCpus.size, p.relatedCpus.size)
    }

    private suspend fun gpuPoint(position: Int, idle: Float, loadPct: Int = 100): OppSample {
        coolDown("gpu")
        setGpu(position)
        val r = loaded(listOf(BenchStep("cal", BenchKind.GPU, emptyList(), loadPct))) { settleAndMeasure(it) }
        setGpu(0)
        val achieved = r.clocks["gpu"] ?: throw Stop(CalProblem.TOO_FEW_POINTS)
        return OppSample((gpuOpps[position].freqKhz / 1000L).toInt(), achieved, r.mw - idle, r.samples, r.unitsPerSec * 10f, 1)
    }

    /** Mean error of "idle + each part's curve" against the real draw of everything loaded at once. */
    /**
     * Loads everything at once. Returns the mean error of "idle + each part's curve" over the full-load runs;
     * those and one 50% load run are added to [out].
     */
    private suspend fun combinedError(
        idle: Float, points: Map<String, List<OppSample>>, half: Map<String, Float>, out: MutableList<CombinedSample>
    ): Float {
        val base = CalibrationProfile("", "", 0L, "", false, idle, points, 0f).toBase()
        if (base.curves.size < points.size) throw Stop(CalProblem.TOO_FEW_POINTS)
        val error = Stat()
        // Clock share to load percent.
        for ((share, load) in listOf(0.5f to 100, 0.75f to 100, 1f to 50, 1f to 100)) {
            coolDown("both")
            for (p in policies) {
                val freqs = p.availableFreqsKhz.sorted()
                setCpu(p, freqs[(freqs.lastIndex * share).toInt()])
            }
            setGpu((gpuOpps.lastIndex * share).toInt())
            val tests = listOf(
                BenchStep("cal", BenchKind.CPU_ALL, policies.flatMap { it.relatedCpus }.sorted(), load),
                BenchStep("cal", BenchKind.GPU, emptyList(), load)
            )
            val r = loaded(tests) { settleAndMeasure(it) }
            lowestEverything()
            var predicted = idle
            fun part(id: String, mhz: Int) =
                base.curves.getValue(id).at(mhz).first * (if (load < 100) half.getValue(id) else 1f)
            for (p in policies) predicted += part("cpu_${p.policyId}", r.clocks["cpu${p.policyId}"] ?: 0)
            predicted += part("gpu", r.clocks["gpu"] ?: 0)
            out.add(CombinedSample((share * 100).toInt(), load, predicted, r.mw))
            if (load == 100) error.add(kotlin.math.abs(predicted - r.mw) / r.mw * 100f)
        }
        return error.mean()
    }

    private companion object {
        const val SAMPLE_MS = 500L
        const val SETTLE_IDLE_MS = 8_000L
        const val IDLE_WINDOW_MS = 8_000L
        const val SETTLE_MS = 3_000L
        const val MEASURE_MS = 6_000L
        const val COOL_MIN_MS = 4_000L
        const val COOL_MAX_MS = 10_000L
    }
}
