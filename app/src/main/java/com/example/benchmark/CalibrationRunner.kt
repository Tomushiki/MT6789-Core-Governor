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

import com.example.governor.GpuNodes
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
    private val extended: Boolean = false
) {
    private val idleWindowMs = CalibrationRules.windowMs(IDLE_WINDOW_MS, extended)
    private val settleMs = if (extended) CalibrationRules.EXTENDED_SETTLE_MS else SETTLE_MS
    private val coolMinMs = if (extended) CalibrationRules.EXTENDED_COOL_MIN_MS else COOL_MIN_MS
    private var deadlineMs = 0L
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
        val opps = if (extended) CalibrationRules.EXTENDED_OPPS else CalibrationRules.OPPS_PER_COMPONENT
        val cpuPlan = policies.map { p -> p to CalibrationRules.spread(p.availableFreqsKhz.sorted().distinct(), opps) }
        val gpuPlan = CalibrationRules.spread(gpuOpps.indices.toList(), opps)
        steps = 1 + cpuPlan.sumOf { it.second.size } + gpuPlan.size + policies.size + 1 + CalibrationRules.mixes(extended).size
        deadlineMs = SystemClock.elapsedRealtime() + CalibrationRules.EXTENDED_BUDGET_MS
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

    /** Every point of an extended calibration, one key each, for the idle calibrator. */
    fun idleKeys(): List<String> =
        policies.flatMap { p -> CalibrationRules.spread(p.availableFreqsKhz.sorted().distinct(), CalibrationRules.EXTENDED_OPPS).map { "cpu_${p.policyId}@$it" } } +
            CalibrationRules.spread(gpuOpps.indices.toList(), CalibrationRules.EXTENDED_OPPS).map { "gpu@$it" } +
            policies.map { "half@cpu_${it.policyId}" } + "half@gpu" +
            CalibrationRules.mixes(true).indices.map { "mix@$it" }

    /** One key, against an idle reading taken just before it. Null when stopped. */
    suspend fun runOne(key: String): IdlePoint? {
        deadlineMs = SystemClock.elapsedRealtime() + CalibrationRules.EXTENDED_BUDGET_MS
        steps = 2
        val (kind, arg) = key.split("@")
        return try {
            lowestEverything()
            val idle = idle()
            fun policy(id: String) = policies.first { "cpu_${it.policyId}" == id }
            when {
                kind == "gpu" -> IdlePoint(idle, gpuPoint(arg.toInt(), idle))
                kind.startsWith("cpu") -> IdlePoint(idle, cpuPoint(policy(kind), arg.toLong(), idle))
                kind == "half" && arg == "gpu" -> IdlePoint(idle, gpuPoint(gpuOpps.lastIndex, idle, 50))
                kind == "half" -> policy(arg).let { IdlePoint(idle, cpuPoint(it, it.availableFreqsKhz.max(), idle, 50)) }
                else -> mixPoint(CalibrationRules.mixes(true)[arg.toInt()], idle)
            }
        } catch (_: Stop) {
            null
        }
    }

    private suspend fun mixPoint(mix: CalibrationRules.Mix, idle: Float): IdlePoint {
        coolDown("both")
        for (p in policies) {
            val f = p.availableFreqsKhz.sorted()
            setCpu(p, f[(f.lastIndex * mix.cpuClock).toInt()])
        }
        setGpu((gpuOpps.lastIndex * mix.gpuClock).toInt())
        val tests = listOfNotNull(
            if (mix.cpuLoad > 0) BenchStep("cal", BenchKind.CPU_ALL, policies.flatMap { it.relatedCpus }.sorted(), mix.cpuLoad) else null,
            if (mix.gpuLoad > 0) BenchStep("cal", BenchKind.GPU, emptyList(), mix.gpuLoad) else null
        )
        val r = try { loaded(tests) { settleAndMeasure(it) } } finally { withContext(NonCancellable) { lowestEverything() } }
        return IdlePoint(idle, OppSample(0, 0, r.mw - idle, r.samples), r.clocks)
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
        val path = hw.gpu.gpufreqFixOppPath!!
        write(path, GpuNodes.pinValue(path, gpuOpps[position]))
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

    /** With [adaptive], [ms] is the longest wait and the reading ends early once power is steady. */
    private suspend fun measure(ms: Long, workers: List<Workers>, adaptive: Boolean = false): Reading {
        val watts = Stat()
        val recent = ArrayList<Float>()
        val clocks = LinkedHashMap<String, Stat>()
        val start = SystemClock.elapsedRealtime()
        val end = start + ms
        val fromNanos = System.nanoTime()
        val fromUnits = workers.sumOf { it.done.get() }
        while (SystemClock.elapsedRealtime() < end) {
            delay(SAMPLE_MS)
            val s = sample()
            workers.forEach { it.heartbeatMs = SystemClock.elapsedRealtime() }
            if (workers.any { it.failed }) throw Stop(CalProblem.NOT_PINNED)
            watts.add(s.watts)
            if (!s.watts.isNaN()) recent.add(s.watts * 1000f)
            s.clocksMhz.forEach { (k, v) -> clocks.getOrPut(k) { Stat() }.add(v.toFloat()) }
            if (adaptive && SystemClock.elapsedRealtime() - start >= CalibrationRules.EXTENDED_MEASURE_MIN_MS &&
                CalibrationRules.steady(recent)) break
        }
        val seconds = (System.nanoTime() - fromNanos) / 1e9
        val perSec = ((workers.sumOf { it.done.get() } - fromUnits) / seconds).toFloat()
        if (watts.count < CalibrationRules.MIN_SAMPLES) throw Stop(CalProblem.NO_POWER)
        val mw = if (adaptive && recent.size >= CalibrationRules.STEADY_SAMPLES)
            recent.takeLast(CalibrationRules.STEADY_SAMPLES).average().toFloat() else watts.mean() * 1000f
        return Reading(mw, watts.count, clocks.mapValues { it.value.mean().toInt() }, perSec)
    }

    private suspend fun idle(): Float {
        listener.progress(++step, steps, "idle", false)
        hold(SETTLE_IDLE_MS, emptyList())
        var previous = measure(idleWindowMs, emptyList()).mw
        var lowest = previous
        repeat(3) {
            val next = measure(idleWindowMs, emptyList()).mw
            if (CalibrationRules.idleStable(previous, next)) return (previous + next) / 2f
            previous = next
            lowest = minOf(lowest, next)
        }
        // Never settled: take the quietest window. A low idle errs towards higher part power.
        return lowest
    }

    private suspend fun coolDown(label: String) {
        listener.progress(++step, steps, label, true)
        val start = SystemClock.elapsedRealtime()
        while (true) {
            delay(SAMPLE_MS)
            val s = sample()
            val waited = SystemClock.elapsedRealtime() - start
            if (waited >= COOL_MAX_MS || (waited >= coolMinMs && listener.isCool(s))) break
        }
        listener.progress(step, steps, label, false)
    }

    private suspend fun <T> loaded(tests: List<BenchStep>, block: suspend (List<Workers>) -> T): T {
        val workers = tests.map { Workers(it) }
        try {
            for (w in workers) {
                if (!w.launch()) throw Stop(CalProblem.NOT_PINNED)
                if (w.step.cpus.isNotEmpty() && !pinWorkers(host, w)) throw Stop(CalProblem.NOT_PINNED)
                w.release(settleMs + (if (extended) CalibrationRules.EXTENDED_MEASURE_MAX_MS else MEASURE_MS) + 3_000L)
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
        if (!extended) return measure(MEASURE_MS, workers)
        val cap = CalibrationRules.measureCapMs(deadlineMs - SystemClock.elapsedRealtime(), steps - step + 1)
        return measure(cap, workers, adaptive = true)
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

    /**
     * Loads each CPU/GPU mix, adding it to [out]. Returns the mean error of "idle + each part's curve"
     * over the runs with both fully loaded. A mix whose load cannot be pinned is skipped.
     */
    private suspend fun combinedError(
        idle: Float, points: Map<String, List<OppSample>>, half: Map<String, Float>, out: MutableList<CombinedSample>
    ): Float {
        val base = CalibrationProfile("", "", 0L, "", false, idle, points, 0f, half).toBase()
        if (base.curves.size < points.size) throw Stop(CalProblem.TOO_FEW_POINTS)
        val error = Stat()
        for (mix in CalibrationRules.mixes(extended)) {
            coolDown("both")
            for (p in policies) {
                val freqs = p.availableFreqsKhz.sorted()
                setCpu(p, freqs[(freqs.lastIndex * mix.cpuClock).toInt()])
            }
            setGpu((gpuOpps.lastIndex * mix.gpuClock).toInt())
            val tests = listOfNotNull(
                if (mix.cpuLoad > 0) BenchStep("cal", BenchKind.CPU_ALL, policies.flatMap { it.relatedCpus }.sorted(), mix.cpuLoad) else null,
                if (mix.gpuLoad > 0) BenchStep("cal", BenchKind.GPU, emptyList(), mix.gpuLoad) else null
            )
            val r = try {
                loaded(tests) { settleAndMeasure(it) }
            } catch (s: Stop) {
                if (s.problem != CalProblem.NOT_PINNED) throw s
                continue
            } finally {
                withContext(NonCancellable) { lowestEverything() }
            }
            var predicted = idle
            var cpuClock = 0f
            fun part(id: String, mhz: Int, load: Int) =
                base.curves.getValue(id).at(mhz).first * base.loadShare(id, load / 100f)
            for (p in policies) {
                val mhz = r.clocks["cpu${p.policyId}"] ?: 0
                predicted += part("cpu_${p.policyId}", mhz, mix.cpuLoad)
                cpuClock += mhz * 1000f / p.availableFreqsKhz.max()
            }
            val gpuMhz = r.clocks["gpu"] ?: 0
            predicted += part("gpu", gpuMhz, mix.gpuLoad)
            out.add(CombinedSample(
                (cpuClock * 100f / policies.size).toInt(), mix.cpuLoad, predicted, r.mw,
                (gpuMhz * 100_000f / gpuOpps.last().freqKhz).toInt(), mix.gpuLoad
            ))
            if (mix.cpuLoad == 100 && mix.gpuLoad == 100) error.add(kotlin.math.abs(predicted - r.mw) / r.mw * 100f)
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
