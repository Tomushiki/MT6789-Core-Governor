package com.example.governor

import com.example.model.EfficiencyMode
import kotlinx.coroutines.flow.MutableStateFlow

private val ORCH_WHITESPACE_REGEX = Regex("\\s+")

/** v5.8.0 Adaptive Resource Orchestration: find the bottleneck, intervene only there. */
enum class Bottleneck(val title: String, val action: String) {
    BALANCED("Balanced", "No intervention"),
    CPU_BOUND("CPU bottleneck", "Prioritizing CPU resources"),
    GPU_BOUND("GPU bottleneck", "Raising the GPU floor"),
    POWER_EXCESS("Excessive power", "Removing boosts, leaving the power limit to cut"),
    THERMAL_RISING("Thermal headroom falling", "Reducing unnecessary boosting"),
    BACKGROUND_CONTENTION("Background CPU contention", "Moving background work to little cores"),
    UNDERUTILIZED("CPU/GPU underused while frames drop", "Relaxing limits")
}

data class OrchestratorInput(
    val nowMs: Long,
    val isGame: Boolean,
    val busiestClusterLoadPct: Float,
    val gpuLoadPct: Float,
    val gpuAvailable: Boolean,
    val fps: Float,
    val tempC: Float,
    val throttleStartC: Float,
    val thermalEnabled: Boolean,
    val powerLimitActive: Boolean,
    /** CPU used by background-cpuset processes, percent of total capacity; negative = unknown. */
    val backgroundPct: Float,
    /** CPU used by everything else, percent of total capacity. */
    val foregroundPct: Float = 0f,
    val backgroundThresholdPct: Float = 12f
)

/** Floors and ceilings are percent of the user's own allowed range; 0 / 100 = leave alone. */
data class OrchestratorPlan(
    val verdict: Bottleneck = Bottleneck.BALANCED,
    val cpuFloorPct: Float = 0f,
    val cpuCeilPct: Float = 100f,
    val gpuFloorPct: Float = 0f,
    val gpuCeilPct: Float = 100f,
    /** Skip the learned efficiency downclock for this part. */
    val holdCpu: Boolean = false,
    val holdGpu: Boolean = false,
    val restrictBackground: Boolean = false
)

object OrchestratorStatus {
    val verdict = MutableStateFlow<Bottleneck?>(null)
    /** Last measured background CPU percent; negative = not measured. */
    val backgroundPct = MutableStateFlow(-1f)
    /** (policy id, label) for the pin-target chips. */
    val clusters = MutableStateFlow<List<Pair<Int, String>>>(emptyList())
}

class ResourceOrchestrator {
    /** One /proc/<pid>/stat sample: utime+stime jiffies and the last CPU it ran on (-1 if unknown). */
    data class ProcStatSample(val ticks: Long, val lastCpu: Int)

    private var current = Bottleneck.BALANCED
    private var candidate = Bottleneck.BALANCED
    private var candidateTicks = 0
    private var peakFps = 0f
    private val temps = ArrayDeque<Pair<Long, Float>>()
    private var contentionUntilMs = 0L

    fun reset() {
        current = Bottleneck.BALANCED
        candidate = Bottleneck.BALANCED
        candidateTicks = 0
        peakFps = 0f
        temps.clear()
        contentionUntilMs = 0L
    }

    fun step(i: OrchestratorInput, mode: EfficiencyMode): OrchestratorPlan {
        temps.addLast(i.nowMs to i.tempC)
        while (temps.size > 1 && i.nowMs - temps.first().first > 10_000L) temps.removeFirst()
        // Slowly forgetting peak: a game capped at 60 on a 144 Hz panel must not look "slow".
        peakFps = if (i.isGame) maxOf(i.fps, peakFps * 0.998f) else 0f

        val raw = classify(i)
        if (raw == candidate) candidateTicks++ else { candidate = raw; candidateTicks = 1 }
        val need = if (raw == Bottleneck.BALANCED) 5 else 3
        if (candidateTicks >= need) current = raw
        // Keep background work restricted for a while, otherwise the fix removes its own trigger and flaps.
        if (current == Bottleneck.BACKGROUND_CONTENTION) contentionUntilMs = i.nowMs + 20_000L
        return plan(current, mode, i.backgroundPct >= 0f && i.nowMs < contentionUntilMs)
    }

    private fun thermalRising(i: OrchestratorInput): Boolean {
        if (!i.thermalEnabled || temps.size < 2) return false
        val dt = (temps.last().first - temps.first().first) / 1000f
        if (dt < 3f) return false
        val slope = (temps.last().second - temps.first().second) / dt
        return slope >= 0.1f && i.tempC >= i.throttleStartC - 4f
    }

    private fun classify(i: OrchestratorInput): Bottleneck {
        if (thermalRising(i)) return Bottleneck.THERMAL_RISING
        // No FPS needed: busy cores, something in front wants CPU, and background work is taking a real slice.
        if (i.backgroundPct >= i.backgroundThresholdPct && i.foregroundPct >= 10f && i.busiestClusterLoadPct >= 70f) {
            return Bottleneck.BACKGROUND_CONTENTION
        }
        // After the background check: moving background work aside also helps a power-limited phone.
        if (i.powerLimitActive) return Bottleneck.POWER_EXCESS
        if (!i.isGame || i.fps <= 0f || peakFps < 20f || i.fps >= peakFps * 0.92f) return Bottleneck.BALANCED
        val gpu = if (i.gpuAvailable) i.gpuLoadPct else -1f
        return when {
            gpu >= 92f && i.busiestClusterLoadPct < 90f -> Bottleneck.GPU_BOUND
            i.busiestClusterLoadPct >= 85f && gpu < 80f -> Bottleneck.CPU_BOUND
            i.busiestClusterLoadPct < 60f && gpu in 0f..60f -> Bottleneck.UNDERUTILIZED
            else -> Bottleneck.BALANCED
        }
    }

    private fun plan(v: Bottleneck, mode: EfficiencyMode, restrictBg: Boolean): OrchestratorPlan {
        val saver = mode == EfficiencyMode.AGGRESSIVE_SAVER
        val perf = mode == EfficiencyMode.PERFORMANCE_FIRST
        fun trim(pct: Float) = if (perf) 100f else if (saver) pct - 10f else pct
        val floor = if (saver) 55f else if (perf) 85f else 70f
        val base = OrchestratorPlan(verdict = v, restrictBackground = restrictBg)
        return when (v) {
            Bottleneck.CPU_BOUND -> base.copy(cpuFloorPct = floor, gpuCeilPct = trim(90f), holdCpu = true)
            Bottleneck.GPU_BOUND -> base.copy(gpuFloorPct = floor, cpuCeilPct = trim(85f), holdGpu = true)
            Bottleneck.THERMAL_RISING -> base.copy(cpuCeilPct = trim(90f), gpuCeilPct = trim(95f))
            Bottleneck.BACKGROUND_CONTENTION -> base.copy(holdCpu = true)
            // Underused yet slow: stop downclocking, let load-based scaling run freely.
            Bottleneck.UNDERUTILIZED -> base.copy(holdCpu = true, holdGpu = true)
            Bottleneck.POWER_EXCESS, Bottleneck.BALANCED -> base
        }
    }

    companion object {
        /** (busy, total) jiffies of all CPUs from /proc/stat, or null. */
        fun cpuJiffies(procStat: String): Pair<Long, Long>? {
            val line = procStat.lineSequence().firstOrNull { it.startsWith("cpu ") } ?: return null
            val n = line.trim().split(ORCH_WHITESPACE_REGEX).drop(1).mapNotNull { it.toLongOrNull() }
            if (n.size < 5) return null
            val total = n.take(8).sum()
            return (total - n[3] - n[4]) to total
        }

        /** pid to utime+stime and last CPU, parsed from one /proc/<pid>/stat line each (no extra read). */
        fun processCpuSamples(stats: String): Map<Int, ProcStatSample> = stats.lineSequence().mapNotNull { line ->
            val pid = line.substringBefore(' ').toIntOrNull() ?: return@mapNotNull null
            val f = line.substringAfterLast(')', "").trim().split(ORCH_WHITESPACE_REGEX)
            val u = f.getOrNull(11)?.toLongOrNull() ?: return@mapNotNull null
            val s = f.getOrNull(12)?.toLongOrNull() ?: return@mapNotNull null
            // Field 39 (processor / last CPU) is index 36 after the comm field.
            val lastCpu = f.getOrNull(36)?.toIntOrNull() ?: -1
            pid to ProcStatSample(u + s, lastCpu)
        }.toMap()

        /** pid to utime + stime, one /proc/<pid>/stat line each. */
        fun processJiffies(stats: String): Map<Int, Long> =
            processCpuSamples(stats).mapValues { it.value.ticks }
    }
}
