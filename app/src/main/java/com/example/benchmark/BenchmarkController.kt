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
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.example.model.HardwareSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class BenchUiState(
    val running: Boolean = false,
    val step: Int = 0,
    val steps: Int = 0,
    val testKey: String = "",
    val coolingDown: Boolean = false,
    val env: BenchEnv = BenchEnv(),
    val watts: Float = Float.NaN,
    val ignoreThermal: Boolean = false,
    val blockers: List<Blocker> = emptyList(),
    val lastAbort: AbortReason? = null,
    val history: List<BenchRun> = emptyList(),
    val historyBytes: Long = 0L,
    val calibrating: Boolean = false,
    val calibration: CalibrationProfile? = null,
    val calProblem: CalProblem? = null,
    val restoreFailed: Boolean = false,
    val offerClear: Boolean = false,
    val model: ModelStorage = ModelStorage()
)

/** Size of the learned power model against its hard limits. */
data class ModelStorage(val samples: Long = 0L, val buckets: Int = 0, val scenarios: Int = 0, val bytes: Long = 0L)

/** A planned test: [cpus] is empty for the GPU test. */
data class BenchStep(val key: String, val kind: BenchKind, val cpus: List<Int>, val loadPct: Int = 100)

fun planSteps(hw: HardwareSpec): List<BenchStep> {
    val policies = hw.cpuPolicies.filter { it.relatedCpus.isNotEmpty() }.sortedBy { it.policyId }
    val out = ArrayList<BenchStep>()
    val biggest = policies.maxByOrNull { it.availableFreqsKhz.maxOrNull() ?: 0L }
    if (biggest != null) out.add(BenchStep("single", BenchKind.CPU_SINGLE, listOf(biggest.relatedCpus.last())))
    policies.take(8).forEach { out.add(BenchStep("cluster${it.policyId}", BenchKind.CPU_CLUSTER, it.relatedCpus)) }
    if (policies.isNotEmpty()) out.add(BenchStep("all", BenchKind.CPU_ALL, policies.flatMap { it.relatedCpus }.sorted()))
    out.add(BenchStep("gpu", BenchKind.GPU, emptyList()))
    if (policies.isNotEmpty()) out.add(BenchStep("combined50", BenchKind.CPU_GPU, policies.flatMap { it.relatedCpus }.sorted(), 50))
    // Last, so the heat it builds up cannot lower the other scores.
    if (policies.isNotEmpty()) out.add(BenchStep("combined", BenchKind.CPU_GPU, policies.flatMap { it.relatedCpus }.sorted()))
    return out
}

class BenchmarkController(context: Context, private val host: BenchmarkHost) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sensors = BenchmarkSensors(context, host)
    private val history = BenchmarkHistory(File(context.applicationContext.filesDir, "benchmark_history.json"))
    private val _state = MutableStateFlow(BenchUiState())
    val state: StateFlow<BenchUiState> = _state.asStateFlow()

    @Volatile private var abort: AbortReason? = null
    @Volatile private var busy = false

    fun refresh() {
        scope.launch(Dispatchers.IO) {
            val runs = history.load()
            _state.update { it.copy(history = runs, historyBytes = history.sizeBytes()) }
            host.hardware()
            refreshCalibration()
        }
    }

    private suspend fun refreshCalibration() {
        val profile = host.calibration()
        val storage = host.modelStorage()
        _state.update { it.copy(calibration = profile, model = storage) }
    }

    fun clearModelSamples() {
        if (busy) return
        scope.launch(Dispatchers.IO) {
            host.clearModelSamples()
            _state.update { it.copy(offerClear = false) }
            refreshCalibration()
        }
    }

    fun dismissClearOffer() {
        _state.update { it.copy(offerClear = false) }
    }

    fun removeCalibration() {
        if (busy) return
        scope.launch(Dispatchers.IO) {
            host.removeCalibration()
            refreshCalibration()
        }
    }

    @Synchronized
    fun startCalibration(extended: Boolean = false) {
        if (busy) return
        launchRun(calibrating = true) { calibrate(extended) }
    }

    /** One silent calibration point. Returns false when something else is running. */
    @Synchronized
    fun startIdleStep(store: IdleStore): Boolean {
        if (busy) return false
        launchRun(calibrating = true) { idleStep(store) }
        return true
    }

    val isBusy: Boolean get() = busy

    private suspend fun idleStep(store: IdleStore) {
        val hw = host.hardware()
        val first = sensors.sample(hw)
        if (BenchmarkRules.blockers(first.env, limits(false), BenchMode.UNTHROTTLED, host.governorRunning(), hw.rootGranted, calibrating = true).isNotEmpty()) return
        if (first.watts.isNaN() || hw.gpu.oppTable.isEmpty() || hw.gpu.gpufreqFixOppPath == null) return
        var missed = 0
        val pause = host.governorRunning()
        var held = false
        try {
            if (pause && !host.pauseGovernor()) return
            held = host.beginCalibrationHold(hw) { abort(AbortReason.GOVERNOR_CHANGED) }
            if (!held) return
            val runner = CalibrationRunner(host, sensors, hw, object : CalibrationRunner.Listener {
                override fun observe(sample: BenchSample): Boolean {
                    missed = check(sample, BenchMode.UNTHROTTLED, false, missed)
                    return abort == null
                }
                override fun progress(step: Int, steps: Int, label: String, cooling: Boolean) {}
                override fun isCool(sample: BenchSample) = BenchmarkRules.isCool(sample.env, limits(false), calibrating = true)
            }, true)
            val old = host.calibration()
            val keys = runner.idleKeys()
            val done = store.load(old)
            val next = keys.firstOrNull { it !in done } ?: return
            val point = runner.runOne(next) ?: return
            if (abort != null) return
            done[next] = point
            store.save(done)
            if (keys.all { it in done }) {
                val profile = store.assemble(done, host.kernel, host.device, host.appVersion, hw)
                if (CalibrationRules.validate(profile, runner.expected()) == null) host.saveCalibration(profile)
                else store.clear()
            }
        } finally {
            withContext(NonCancellable) {
                if (held) host.endCalibrationHold()
                if (pause) host.resumeGovernor()
                refreshCalibration()
            }
        }
    }

    private suspend fun calibrate(extended: Boolean) {
        val ignore = _state.value.ignoreThermal
        val hw = host.hardware()
        val first = sensors.sample(hw)
        val blockers = BenchmarkRules.blockers(first.env, limits(ignore), BenchMode.UNTHROTTLED, host.governorRunning(), hw.rootGranted, calibrating = true)
        _state.update { it.copy(env = first.env, blockers = blockers) }
        if (blockers.isNotEmpty()) return
        if (first.watts.isNaN()) return problem(CalProblem.NO_POWER)
        if (hw.gpu.oppTable.isEmpty() || hw.gpu.gpufreqFixOppPath == null) return problem(CalProblem.NO_GPU_CONTROL)
        var missed = 0
        var startRequested = false
        val pause = host.governorRunning()
        var held = false
        try {
            if (pause && !host.pauseGovernor()) {
                abort = AbortReason.ERROR
                return
            }
            held = host.beginCalibrationHold(hw) {
                startRequested = true
                abort(AbortReason.GOVERNOR_CHANGED)
            }
            if (!held) return problem(CalProblem.WRITE_FAILED)
            val runner = CalibrationRunner(host, sensors, hw, object : CalibrationRunner.Listener {
                override fun observe(sample: BenchSample): Boolean {
                    missed = check(sample, BenchMode.UNTHROTTLED, ignore, missed)
                    return abort == null
                }
                override fun progress(step: Int, steps: Int, label: String, cooling: Boolean) {
                    _state.update { it.copy(step = step, steps = steps, testKey = label, coolingDown = cooling) }
                }
                override fun isCool(sample: BenchSample) = BenchmarkRules.isCool(sample.env, limits(ignore), calibrating = true)
            }, extended)
            finish(runner.run(), runner.expected(), ignore)
        } finally {
            withContext(NonCancellable) {
                if (held && !host.endCalibrationHold()) _state.update { it.copy(restoreFailed = true) }
                if (pause || startRequested) host.resumeGovernor()
                refreshCalibration()
            }
        }
    }

    private fun problem(p: CalProblem) {
        _state.update { it.copy(calProblem = p) }
    }

    private suspend fun finish(outcome: CalibrationRunner.Outcome?, expected: Map<String, Int>, ignore: Boolean) {
        if (outcome == null || abort != null) return
        outcome.problem?.let { return problem(it) }
        val profile = CalibrationProfile(
            host.kernel, host.device, System.currentTimeMillis(), host.appVersion, ignore,
            outcome.idleMw, outcome.components, outcome.combinedErrorPct,
            outcome.halfShare, outcome.combined
        )
        CalibrationRules.validate(profile, expected)?.let { return problem(it) }
        val offer = host.saveCalibration(profile)
        _state.update { it.copy(offerClear = offer) }
    }

    fun setIgnoreThermal(on: Boolean) {
        if (!busy) _state.update { it.copy(ignoreThermal = on) }
    }

    fun cancel() = abort(AbortReason.CANCELLED)

    fun abort(reason: AbortReason) {
        if (!busy || abort != null) return
        abort = if (reason == AbortReason.APP_LEFT && !sensors.screenOn()) AbortReason.SCREEN_OFF else reason
    }

    fun clearHistory() {
        if (busy) return
        scope.launch(Dispatchers.IO) {
            history.clear()
            _state.update { it.copy(history = emptyList(), historyBytes = 0L) }
        }
    }

    @Synchronized
    fun start() {
        if (busy) return
        launchRun(calibrating = false) { execute() }
    }

    private fun launchRun(calibrating: Boolean, body: suspend () -> Unit) {
        busy = true
        abort = null
        _state.update { it.copy(
            running = true, calibrating = calibrating, blockers = emptyList(), lastAbort = null,
            calProblem = null, restoreFailed = false, step = 0, steps = 0, testKey = ""
        ) }
        scope.launch {
            try {
                body()
            } catch (_: Throwable) {
                abort = abort ?: AbortReason.ERROR
            } finally {
                busy = false
                // The safety override never carries over to another run.
                _state.update { it.copy(
                    running = false, ignoreThermal = it.ignoreThermal && it.blockers.isNotEmpty(),
                    coolingDown = false, lastAbort = abort
                ) }
            }
        }
    }

    private fun limits(ignore: Boolean): BenchLimits {
        val t = host.config().tempThrottle
        // Same 70..95 range the governor applies to these two settings.
        return BenchLimits(t.cpuCutoffC.coerceIn(70f, 95f), t.gpuCutoffC.coerceIn(70f, 95f), ignore)
    }

    /** Every run is made with the governor paused and each clock requested at its maximum. */
    private suspend fun execute() {
        val mode = BenchMode.UNTHROTTLED
        val ignore = _state.value.ignoreThermal
        val hw = host.hardware()
        val first = sensors.sample(hw)
        val blockers = BenchmarkRules.blockers(first.env, limits(ignore), mode, host.governorRunning(), hw.rootGranted)
        _state.update { it.copy(env = first.env, blockers = blockers) }
        if (blockers.isNotEmpty()) return
        val results = ArrayList<TestResult>()
        val started = System.currentTimeMillis()
        val pause = host.governorRunning()
        var startRequested = false
        var held = false
        try {
            if (pause && !host.pauseGovernor()) {
                abort = AbortReason.ERROR
                return
            }
            held = host.beginCalibrationHold(hw) {
                startRequested = true
                abort(AbortReason.GOVERNOR_CHANGED)
            }
            if (!held) {
                abort = AbortReason.ERROR
                return
            }
            runSteps(planSteps(hw), hw, mode, ignore, results)
        } finally {
            withContext(NonCancellable) {
                if (held && !host.endCalibrationHold()) _state.update { it.copy(restoreFailed = true) }
                if (pause || startRequested) host.resumeGovernor()
                if (results.isNotEmpty()) save(started, mode, ignore, results)
            }
        }
    }

    private suspend fun runSteps(steps: List<BenchStep>, hw: HardwareSpec, mode: BenchMode, ignore: Boolean, out: MutableList<TestResult>) {
        for ((i, step) in steps.withIndex()) {
            _state.update { it.copy(step = i + 1, steps = steps.size, testKey = step.key) }
            if (i > 0) coolDown(hw, mode, ignore)
            if (abort != null) return
            val result = atPeak(hw) { runTest(step, hw, mode, ignore) }
            if (abort != null || result == null) return
            out.add(result)
        }
    }

    /** Peak only while a test runs; the cool-down is left to the kernel. */
    private suspend fun atPeak(hw: HardwareSpec, test: suspend () -> TestResult?): TestResult? {
        try {
            if (!pinPeakCpu(hw)) return fail()
            val top = hw.gpu.oppTable.maxByOrNull { it.freqKhz }
            val path = hw.gpu.gpufreqFixOppPath
            // No GPU control is not a crash: the test still runs and is marked unverified.
            val written = if (path == null || top == null) null else host.writeSysfs(path, GpuNodes.pinValue(path, top))
            val result = test() ?: return null
            if (result.kind != BenchKind.GPU && result.kind != BenchKind.CPU_GPU) return result
            val target = ((top?.freqKhz ?: 0L) / 1000L).toInt()
            val state = BenchmarkRules.gpuPeak(written, target, result.clocksMhz["gpu"])
            return result.copy(gpuPeak = state, gpuTargetMhz = target)
        } finally {
            withContext(NonCancellable) { unpin(hw) }
        }
    }

    private suspend fun pinPeakCpu(hw: HardwareSpec): Boolean {
        for (p in hw.cpuPolicies) {
            val top = p.availableFreqsKhz.maxOrNull() ?: continue
            if (!host.writeSysfs("${p.path}/scaling_max_freq", top.toString())) return false
            // Some governors refuse a raised minimum; the score row shows the clock really reached.
            host.writeSysfs("${p.path}/scaling_min_freq", top.toString())
        }
        return true
    }

    private suspend fun unpin(hw: HardwareSpec) {
        for (p in hw.cpuPolicies) {
            val low = p.availableFreqsKhz.minOrNull() ?: continue
            host.writeSysfs("${p.path}/scaling_min_freq", low.toString())
        }
        hw.gpu.gpufreqFixOppPath?.let { host.writeSysfs(it, GpuNodes.releaseValue(it)) }
    }

    /** Waits at least 5 s, and up to 60 s until the phone is back to a cool start. */
    private suspend fun coolDown(hw: HardwareSpec, mode: BenchMode, ignore: Boolean) {
        _state.update { it.copy(coolingDown = true) }
        val start = SystemClock.elapsedRealtime()
        var missed = 0
        while (abort == null) {
            val s = sensors.sample(hw)
            missed = check(s, mode, ignore, missed)
            val waited = SystemClock.elapsedRealtime() - start
            if (waited >= 60_000L || (waited >= 5_000L && BenchmarkRules.isCool(s.env, limits(ignore)))) break
            delay(SAMPLE_MS)
        }
        _state.update { it.copy(coolingDown = false) }
    }

    /** Applies every safety rule to one sample and returns the new missed-temperature count. */
    private fun check(s: BenchSample, mode: BenchMode, ignore: Boolean, missed: Int): Int {
        val next = if (s.env.cpuC.isNaN() || s.env.gpuC.isNaN()) missed + 1 else 0
        host.calibrationHeartbeat()
        BenchmarkRules.abortReason(s.env, limits(ignore), next)?.let { abort(it) }
        val running = host.governorRunning()
        if (running != (mode == BenchMode.MY_SETTINGS)) abort(AbortReason.GOVERNOR_CHANGED)
        _state.update { it.copy(env = s.env, watts = s.watts) }
        return next
    }

    private suspend fun runTest(step: BenchStep, hw: HardwareSpec, mode: BenchMode, ignore: Boolean): TestResult? {
        val workers = Workers(step)
        // The combined test adds the GPU load next to the CPU load on every core.
        val gpu = if (step.kind == BenchKind.CPU_GPU) Workers(BenchStep(step.key, BenchKind.GPU, emptyList(), step.loadPct)) else null
        val all = listOfNotNull(workers, gpu)
        try {
            if (!all.all { it.launch() }) return fail()
            var pinned = step.cpus.isEmpty() || pinWorkers(host, workers)
            all.forEach { it.release(WARMUP_MS + MEASURE_MS + 2_000L) }
            // Only the clusters (and GPU) under test are reported.
            val tested = hw.cpuPolicies.filter { p -> p.relatedCpus.any { it in step.cpus } }.map { "cpu${it.policyId}" }.toMutableSet()
            if (step.kind == BenchKind.GPU || step.kind == BenchKind.CPU_GPU) tested.add("gpu")
            val meter = Meter(tested)
            measure(workers, gpu, hw, mode, ignore, meter)
            if (abort != null) return null
            if (all.any { it.failed } || meter.units <= 0L || (gpu != null && meter.gpuUnits <= 0L)) return fail()
            pinned = pinned && (step.cpus.isEmpty() || workersStayPinned(workers))
            return meter.result(step, pinned)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                all.forEach { it.finish() }
                removeBenchCpuset(host)
            }
        }
    }

    private fun fail(): TestResult? {
        abort = abort ?: AbortReason.ERROR
        return null
    }

    private suspend fun measure(w: Workers, gpu: Workers?, hw: HardwareSpec, mode: BenchMode, ignore: Boolean, meter: Meter) {
        val start = SystemClock.elapsedRealtime()
        var baseNanos = 0L
        var baseUnits = 0L
        var baseGpuUnits = 0L
        var missed = 0
        while (abort == null && !w.failed && gpu?.failed != true) {
            delay(SAMPLE_MS)
            val s = sensors.sample(hw)
            w.heartbeatMs = SystemClock.elapsedRealtime()
            gpu?.heartbeatMs = w.heartbeatMs
            missed = check(s, mode, ignore, missed)
            meter.peaks(s)
            if (baseNanos == 0L) {
                if (w.heartbeatMs - start < WARMUP_MS) continue
                baseNanos = System.nanoTime()
                baseUnits = w.done.get()
                baseGpuUnits = gpu?.done?.get() ?: 0L
                continue
            }
            meter.add(s)
            meter.units = w.done.get() - baseUnits
            meter.gpuUnits = (gpu?.done?.get() ?: 0L) - baseGpuUnits
            meter.seconds = (System.nanoTime() - baseNanos) / 1e9
            if (meter.seconds * 1000 >= MEASURE_MS) return
        }
    }

    private fun save(started: Long, mode: BenchMode, ignore: Boolean, results: List<TestResult>) {
        val run = BenchRun(
            started, mode, ignore, abort, System.getProperty("os.version").orEmpty(), Build.MODEL.orEmpty(),
            host.appVersion, BenchmarkRules.WORKLOAD_VERSION, results
        )
        try {
            val runs = history.add(run)
            _state.update { it.copy(history = runs, historyBytes = history.sizeBytes()) }
        } catch (_: Exception) {
            abort = abort ?: AbortReason.ERROR
        }
    }

    private companion object {
        const val SAMPLE_MS = 500L
        const val WARMUP_MS = 2_000L
        const val MEASURE_MS = 10_000L
    }
}

/** Collects one test's measurements. */
private class Meter(private val testedClocks: Set<String>) {
    var units = 0L
    var gpuUnits = 0L
    var seconds = 0.0
    private val watts = Stat()
    private var lastWatts = Float.NaN
    private var powerSamples = 0
    private var freshSamples = 0
    private val cpu = Stat()
    private val gpu = Stat()
    private val clocks = LinkedHashMap<String, Stat>()

    /** Peaks include the warm-up. */
    fun peaks(s: BenchSample) {
        cpu.add(s.env.cpuC)
        gpu.add(s.env.gpuC)
    }

    fun add(s: BenchSample) {
        watts.add(s.watts)
        if (!s.watts.isNaN()) {
            powerSamples++
            if (s.watts != lastWatts) freshSamples++
            lastWatts = s.watts
        }
        s.clocksMhz.forEach { (k, v) -> clocks.getOrPut(k) { Stat() }.add(v.toFloat()) }
    }

    /** CPU score = work chunks per second; GPU score = frames per second x 10. */
    fun result(step: BenchStep, pinned: Boolean): TestResult {
        val rate = (units / seconds).toFloat()
        val shown = clocks.filterKeys { it in testedClocks }
        return TestResult(
            step.key, step.kind, step.cpus.joinToString(","),
            if (step.kind == BenchKind.GPU) rate * 10f else rate,
            shown.mapValues { it.value.mean().toInt() }, watts.mean(), cpu.max, gpu.max, pinned,
            if (step.kind == BenchKind.CPU_GPU) (gpuUnits / seconds).toFloat() * 10f else Float.NaN,
            powerSamples = powerSamples, freshSamples = freshSamples
        )
    }
}
