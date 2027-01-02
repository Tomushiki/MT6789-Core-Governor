package com.example.governor

/** Raw counters for the Resource monitor. Rates come from the difference of two samples. Pure. */
data class ResourceSample(
    val cpuTotal: Long, val cpuIdle: Long,
    val readBytes: Long, val writeBytes: Long,
    val rxBytes: Long, val txBytes: Long
)

data class ResourceRates(val cpuPct: Float, val readBps: Float, val writeBps: Float, val rxBps: Float, val txBps: Float)

/** One cpufreq policy/cluster: the cores that share a clock, plus its current and maximum frequency in kHz. */
data class CoreCluster(
    val policyId: Int,
    val coreIds: List<Int>,
    val curKhz: Long,
    val maxKhz: Long
)

/**
 * GPU load in percent, current clock in kHz and (when exposed) the devfreq maximum clock in kHz;
 * any value may be missing on a given kernel.
 */
data class GpuReading(val loadPct: Float?, val freqKhz: Long?, val maxFreqKhz: Long = 0L)

/** Swap usage in MB from /proc/meminfo; [totalMb] is 0 when no swap device is configured. */
data class SwapReading(val usedMb: Float, val totalMb: Float)

object ResourceStats {
    // v12.25: all cpu lines (per-core grid), cpufreq topology/frequencies and vendor GPU load nodes.
    const val COMMAND = "grep '^cpu' /proc/stat; cat /proc/diskstats /proc/net/dev 2>/dev/null; " +
        "echo ===TOPO===; " +
        "grep -H . /sys/devices/system/cpu/cpufreq/policy*/related_cpus " +
        "/sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq " +
        "/sys/devices/system/cpu/cpufreq/policy*/cpuinfo_max_freq 2>/dev/null; " +
        "echo ===GPU===; " +
        "grep -H . /sys/kernel/ged/hal/gpu_utilization " +
        "/sys/module/ged/parameters/gpu_loading " +
        "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage " +
        "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load " +
        "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq " +
        "/sys/class/kgsl/kgsl-3d0/devfreq/max_freq " +
        "/sys/class/devfreq/*mali*/load /sys/class/devfreq/*mali*/cur_freq " +
        "/sys/class/devfreq/*mali*/max_freq " +
        "/sys/class/devfreq/*gpu*/load /sys/class/devfreq/*gpu*/cur_freq " +
        "/sys/class/devfreq/*gpu*/max_freq 2>/dev/null; " +
        "echo ===GPUFREQ===; cat /proc/gpufreqv2/gpufreq_status 2>/dev/null || cat /proc/gpufreq/gpufreq_var_dump 2>/dev/null; " +
        "echo ===MEM===; head -n 3 /proc/meminfo; " +
        "grep -E '^(SwapTotal|SwapFree):' /proc/meminfo 2>/dev/null"

    // Whole disks only: partitions, dm, loop and zram would count the same bytes twice.
    private val DISK = Regex("^(sd[a-z]+|mmcblk\\d+)$")
    // Real links only: a VPN tunnel repeats the traffic of the link under it.
    private val NET = Regex("^(wlan|swlan|rmnet_data|ccmni|eth)\\d+$")
    private val WS = Regex("\\s+")

    fun parse(out: String): ResourceSample? {
        var total = 0L; var idle = 0L; var r = 0L; var w = 0L; var rx = 0L; var tx = 0L
        for (line in out.lineSequence()) {
            val f = line.trim().replace(":", " ").split(WS)
            if (f[0] == "cpu" && f.size > 8) {
                val v = f.subList(1, 9).map { it.toLongOrNull() ?: 0L }
                total = v.sum()
                idle = v[3] + v[4]
            } else if (f.size > 9 && DISK.matches(f[2])) {
                r += (f[5].toLongOrNull() ?: 0L) * 512L
                w += (f[9].toLongOrNull() ?: 0L) * 512L
            } else if (f.size > 9 && NET.matches(f[0])) {
                rx += f[1].toLongOrNull() ?: 0L
                tx += f[9].toLongOrNull() ?: 0L
            }
        }
        return if (total > 0L) ResourceSample(total, idle, r, w, rx, tx) else null
    }

    fun rates(a: ResourceSample, b: ResourceSample, dtMs: Long): ResourceRates {
        fun bps(x: Long, y: Long) = if (dtMs > 0L && y >= x) (y - x) * 1000f / dtMs else 0f
        val dt = b.cpuTotal - a.cpuTotal
        val cpu = if (dt > 0L) (100f * (dt - (b.cpuIdle - a.cpuIdle)) / dt).coerceIn(0f, 100f) else 0f
        return ResourceRates(cpu, bps(a.readBytes, b.readBytes), bps(a.writeBytes, b.writeBytes),
            bps(a.rxBytes, b.rxBytes), bps(a.txBytes, b.txBytes))
    }

    fun speed(bps: Float): String = when {
        bps >= 1_048_576f -> "%.1f MB/s".format(bps / 1_048_576f)
        bps >= 1024f -> "%.0f KB/s".format(bps / 1024f)
        else -> "%.0f B/s".format(bps)
    }

    /** Narrow column variant for the Processes table: "47K/s", "1.2M/s", "0". */
    fun speedCompact(bps: Float): String = when {
        bps >= 1_048_576f -> "%.1fM/s".format(bps / 1_048_576f)
        bps >= 1024f -> "%.0fK/s".format(bps / 1024f)
        bps > 0.5f -> "%.0fB/s".format(bps)
        else -> "0"
    }

    private val TOPO_LINE =
        Regex("^/sys/devices/system/cpu/cpufreq/policy(\\d+)/(related_cpus|scaling_cur_freq|cpuinfo_max_freq):\\s*(.*)$")

    /** Parses the ===TOPO=== grep dump into one [CoreCluster] per cpufreq policy. Pure. */
    fun parseTopology(out: String): List<CoreCluster> {
        val byPolicy = sortedMapOf<Int, HashMap<String, String>>()
        for (raw in out.lineSequence()) {
            val line = raw.trim()
            val m = TOPO_LINE.matchEntire(line) ?: continue
            val id = m.groupValues[1].toIntOrNull() ?: continue
            byPolicy.getOrPut(id) { HashMap() }[m.groupValues[2]] = m.groupValues[3].trim()
        }
        return byPolicy.map { (id, v) ->
            CoreCluster(
                policyId = id,
                coreIds = parseCpuList(v["related_cpus"].orEmpty()),
                curKhz = v["scaling_cur_freq"]?.toLongOrNull() ?: 0L,
                maxKhz = v["cpuinfo_max_freq"]?.toLongOrNull() ?: 0L
            )
        }.filter { it.coreIds.isNotEmpty() || it.curKhz > 0L }
    }

    /** "0 1 2-5" -> [0,1,2,3,4,5]. Accepts spaces, commas and dash ranges. */
    fun parseCpuList(text: String): List<Int> {
        val out = ArrayList<Int>()
        for (tok in text.split(Regex("[\\s,]+"))) {
            if (tok.isEmpty()) continue
            val dash = tok.indexOf('-')
            if (dash > 0) {
                val a = tok.substring(0, dash).toIntOrNull()
                val b = tok.substring(dash + 1).toIntOrNull()
                if (a != null && b != null && b >= a) for (i in a..b) out.add(i)
            } else {
                tok.toIntOrNull()?.let { out.add(it) }
            }
        }
        return out.distinct().sorted()
    }

    private fun section(out: String, marker: String, nextMarker: String): String {
        val start = out.indexOf(marker)
        if (start < 0) return ""
        val rest = out.substring(start + marker.length)
        val end = rest.indexOf(nextMarker)
        return if (end >= 0) rest.substring(0, end) else rest
    }

    /**
     * Parses the ===GPU=== grep dump and the MediaTek ===GPUFREQ=== status section. Load nodes use
     * the same tolerant parser as the governor; gpufreq_status is preferred for the real MTK GPU
     * clock, while devfreq cur_freq/max_freq (reported in Hz) cover other kernels. Pure.
     */
    fun parseGpu(out: String): GpuReading? {
        var load: Float? = null
        var freqKhz = 0L
        var maxKhz = 0L
        for (raw in out.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("/sys/")) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val path = line.substring(0, colon)
            val content = line.substring(colon + 1)
            val lowerPath = path.lowercase()
            val gpuish = lowerPath.contains("ged") || lowerPath.contains("kgsl") ||
                lowerPath.contains("mali") || lowerPath.contains("gpu")
            if (!gpuish) continue
            when (path.substringAfterLast('/').lowercase()) {
                "gpu_utilization", "gpu_loading", "gpu_busy_percentage", "gpu_load", "load" ->
                    if (load == null) load = SysfsParsers.parseGpuUtilPct(content)
                "cur_freq" -> if (freqKhz == 0L) {
                    val rawFreq = content.trim().split(WS).firstOrNull()?.toLongOrNull() ?: 0L
                    freqKhz = if (rawFreq > 10_000_000L) rawFreq / 1000L else rawFreq
                }
                "max_freq" -> if (maxKhz == 0L) {
                    val rawFreq = content.trim().split(WS).firstOrNull()?.toLongOrNull() ?: 0L
                    maxKhz = if (rawFreq > 10_000_000L) rawFreq / 1000L else rawFreq
                }
            }
        }
        val status = section(out, "===GPUFREQ===", "===MEM===")
        if (status.isNotBlank()) {
            val parsed = SysfsParsers.parseGpufreqStatus(status, emptyList())
            parsed.freqKhz?.takeIf { it > 0L }?.let { freqKhz = it }
            if (load == null) parsed.utilPct?.let { load = it }
        }
        return if (load != null || freqKhz > 0L) GpuReading(load, freqKhz, maxKhz) else null
    }

    /** Parses SwapTotal/SwapFree from the ===MEM=== section into used/total MB. Pure. */
    fun parseSwap(out: String): SwapReading? {
        val body = section(out, "===MEM===", "\u0000")
        if (body.isBlank()) return null
        var totalKb = -1L
        var freeKb = 0L
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            val kb = line.substringAfter(':', "").trim().substringBefore(' ').toLongOrNull() ?: continue
            when {
                line.startsWith("SwapTotal:") -> totalKb = kb
                line.startsWith("SwapFree:") -> freeKb = kb
            }
        }
        if (totalKb < 0L) return null
        val usedKb = (totalKb - freeKb).coerceAtLeast(0L)
        return SwapReading(usedKb / 1024f, totalKb / 1024f)
    }

    /** kHz -> "1.9 GHz" / "850 MHz" / "". */
    fun freqLabel(khz: Long): String = when {
        khz <= 0L -> ""
        khz >= 1_000_000L -> "%.2f GHz".format(khz / 1_000_000.0)
        khz >= 1_000L -> "%.0f MHz".format(khz / 1000.0)
        else -> "$khz kHz"
    }

    /** kHz -> "1.9G" / "850M" / "--" for the per-core tiles. */
    fun freqShort(khz: Long): String = when {
        khz <= 0L -> "--"
        khz >= 1_000_000L -> "%.1fG".format(khz / 1_000_000.0)
        khz >= 1_000L -> "%.0fM".format(khz / 1000.0)
        else -> "${khz}K"
    }
}
