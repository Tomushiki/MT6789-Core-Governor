package com.example.governor

import android.content.Context
import com.example.root.RootShell

/**
 * Measures how much CPU time goes to processes other than the game, and narrows the background cpusets
 * to the little cores while asked. Original masks are persisted so a killed app can still restore them.
 */
class BackgroundIsolator(context: Context, private val shell: RootShell) {
    private val prefs = context.getSharedPreferences("orchestrator_cpuset", Context.MODE_PRIVATE)
    private val groups = listOf("background", "system-background")
    private var dirty = prefs.all.isNotEmpty()
    private var narrowed = false
    private var lastSampleMs = 0L
    private var lastBusy = 0L
    private var lastTotal = 0L
    private var lastProcs: Map<Int, Long> = emptyMap()
    private var lastProcSamples: Map<Int, ResourceOrchestrator.ProcStatSample> = emptyMap()
    var backgroundPct = -1f
        private set
    var foregroundPct = 0f
        private set
    /** v7.0.0: estimated background CPU percent per CPU id, mapped by the process's last CPU. */
    var backgroundPctByCpu: Map<Int, Float> = emptyMap()
        private set
    /** Wall time of the last valid measurement (for attribution freshness). */
    var lastMeasuredAtMs = 0L
        private set
    /** pid to percent of one core, and pid to process name, from the last sample. */
    var usage: Map<Int, Float> = emptyMap()
        private set
    var names: Map<Int, String> = emptyMap()
        private set
    /** Increases once per new measurement. */
    var sequence = 0L
        private set

    fun resetSample() {
        usage = emptyMap()
        names = emptyMap()
        lastProcs = emptyMap()
        lastProcSamples = emptyMap()
        lastTotal = 0L
        backgroundPct = -1f
        foregroundPct = 0f
        backgroundPctByCpu = emptyMap()
        lastMeasuredAtMs = 0L
    }

    /** True while the last valid background attribution is recent enough for Smart power priority. */
    fun attributionFresh(nowMs: Long, maxAgeMs: Long = 8_000L): Boolean =
        sequence > 0L && lastMeasuredAtMs > 0L && backgroundPct >= 0f && nowMs - lastMeasuredAtMs in 0L..maxAgeMs

    /**
     * Reads the CPU time of every process in the background cpusets, whatever app is in front.
     * [excludedNames] (v6.1.0: the default launcher package/process) are left out of the background
     * measurement so they are never counted as background contention or cpuset-narrowing pressure.
     */
    suspend fun sample(
        nowMs: Long,
        procStat: String,
        cpuCount: Int,
        excludedNames: Set<String> = emptySet()
    ) {
        if (nowMs - lastSampleMs < 3000L) return
        if (nowMs - lastSampleMs > 15_000L) resetSample()
        lastSampleMs = nowMs
        val cmd = "for g in background system-background; do while read p; do " +
            "read -r l < /proc/\$p/stat && echo \"\$l\"; done < /dev/cpuset/\$g/cgroup.procs; done 2>/dev/null"
        val out = shell.exec(cmd).stdout
        val allSamples = ResourceOrchestrator.processCpuSamples(out)
        val allProcs = allSamples.mapValues { it.value.ticks }
        val allNames = out.lineSequence().mapNotNull { l ->
            val pid = l.substringBefore(' ').toIntOrNull() ?: return@mapNotNull null
            pid to l.substringAfter('(', "").substringBeforeLast(')')
        }.toMap()
        val filteredNames = if (excludedNames.isEmpty()) {
            allNames
        } else {
            allNames.filterValues { comm ->
                excludedNames.none { ForegroundPriorityLogic.commMatches(comm, it) }
            }
        }
        val filteredProcs = if (excludedNames.isEmpty()) {
            allProcs
        } else {
            allProcs.filterKeys { it in filteredNames }
        }
        val filteredSamples = if (excludedNames.isEmpty()) {
            allSamples
        } else {
            allSamples.filterKeys { it in filteredNames }
        }
        usage = emptyMap()
        val (busy, total) = ResourceOrchestrator.cpuJiffies(procStat) ?: return resetSample()
        val dTotal = total - lastTotal
        if (lastTotal > 0L && lastProcs.isNotEmpty() && filteredProcs.isNotEmpty() && dTotal > 0L) {
            // Only processes seen both times, so a newly moved app's lifetime CPU is not counted.
            val bg = filteredProcs.entries.sumOf { (pid, t) -> (t - (lastProcs[pid] ?: t)).coerceAtLeast(0L) }
            backgroundPct = (bg * 100f / dTotal).coerceIn(0f, 100f)
            foregroundPct = ((busy - lastBusy - bg) * 100f / dTotal).coerceIn(0f, 100f)
            val perCore = dTotal.toFloat() / cpuCount.coerceAtLeast(1)
            usage = filteredProcs.mapValues { (pid, t) ->
                (t - (lastProcs[pid] ?: t)).coerceAtLeast(0L) * 100f / perCore
            }
            // v7.0.0: reuse the already-read stat lines. Each process's CPU-time delta is assigned to the
            // CPU it was last seen on; this is an estimate (processes can migrate between samples), not
            // exact per-cluster accounting, and costs no extra scan.
            val bgTicksByCpu = HashMap<Int, Long>()
            for ((pid, sample) in filteredSamples) {
                val prevTicks = lastProcSamples[pid]?.ticks ?: sample.ticks
                val delta = (sample.ticks - prevTicks).coerceAtLeast(0L)
                val cpu = sample.lastCpu
                if (delta > 0L && cpu in 0 until cpuCount.coerceAtLeast(1)) {
                    bgTicksByCpu[cpu] = (bgTicksByCpu[cpu] ?: 0L) + delta
                }
            }
            backgroundPctByCpu = bgTicksByCpu.mapValues { (_, ticks) ->
                (ticks * 100f / perCore.coerceAtLeast(1f)).coerceIn(0f, 100f)
            }
            lastMeasuredAtMs = nowMs
            sequence++
        }
        lastBusy = busy
        lastTotal = total
        lastProcs = filteredProcs
        lastProcSamples = filteredSamples
        names = filteredNames
    }

    /** [littleCpus] is a cpulist such as "0-5". Writes only on a change of state. */
    suspend fun apply(restrict: Boolean, littleCpus: String) {
        if (restrict && !narrowed) {
            for (g in groups) {
                val path = "/dev/cpuset/$g/cpus"
                val orig = shell.readFile(path)?.trim().orEmpty()
                if (orig.isEmpty() || countCpus(orig) <= countCpus(littleCpus)) continue
                if (!prefs.contains(g)) prefs.edit().putString(g, orig).commit()
                shell.writeSysfs(path, littleCpus)
                dirty = true
            }
            narrowed = true
        } else if (!restrict && (narrowed || dirty)) {
            restore()
        }
    }

    suspend fun restore() {
        for (g in groups) {
            val orig = prefs.getString(g, null) ?: continue
            if (shell.writeSysfs("/dev/cpuset/$g/cpus", orig).isSuccess) prefs.edit().remove(g).commit()
        }
        narrowed = false
        dirty = false
    }

    private fun countCpus(list: String): Int = list.split(',').sumOf { part ->
        val ends = part.trim().split('-').mapNotNull { it.toIntOrNull() }
        if (ends.isEmpty()) 0 else ends.last() - ends.first() + 1
    }

    companion object {
        /**
         * v7.0.0 pure attribution helper: fraction of a cluster's measured load that is background CPU time.
         * Uses the per-CPU background estimate against the same tick's per-core load, clamped 0..1.
         */
        fun clusterBackgroundShare(
            perCpuBackgroundPct: Map<Int, Float>,
            clusterCpus: List<Int>,
            coreLoadPct: Map<Int, Float>,
            fallbackLoadPct: Float
        ): Float {
            if (clusterCpus.isEmpty()) return 0f
            var bgSum = 0f
            var loadSum = 0f
            for (cpu in clusterCpus) {
                bgSum += (perCpuBackgroundPct[cpu] ?: 0f).coerceIn(0f, 100f)
                loadSum += (coreLoadPct[cpu] ?: fallbackLoadPct).coerceIn(0f, 100f)
            }
            val denom = maxOf(loadSum, bgSum, 1f)
            return (bgSum / denom).coerceIn(0f, 1f)
        }
    }
}
