/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.example.governor

private val MEM_WHITESPACE_REGEX = Regex("\\s+")
private val MEM_CONFIG_POOL_REGEX = Regex("^CONFIG_([A-Z0-9]+)=[ym]")

/** Snapshot of RAM / ZRAM / swap file / VM tunables, parsed from one root read. */
data class SwapDev(val name: String, val type: String, val sizeKb: Long, val usedKb: Long, val priority: Int)

/** Saved memory setup applied again after reboot. A null section is left alone. */
data class MemSetup(
    val zramMb: Int? = null,
    val zramAlg: String = "",
    val swapPath: String? = null,
    val swapMb: Int? = null,
    val mode: SwapPriorityMode = SwapPriorityMode.ZRAM_FIRST,
    val vm: IntArray? = null, // swappiness, vfs, minFreeKb, dirty, dirtyBg
    val kswapdMask: Int? = null, // v5.4.0: CPU bit mask the memory daemons are pinned to (null = left alone)
    val pinKcompactd: Boolean = true,
    val zswap: ZswapSetup? = null, // v5.6.0: saved zswap settings (null = left alone)
    val zwb: ZramWbSetup? = null // v6.3: saved ZRAM writeback setup (null = left alone)
) {
    val isEmpty: Boolean get() = zramMb == null && swapMb == null && vm == null && kswapdMask == null && zswap == null && zwb == null
}

/** v6.3: ZRAM writeback to a backing file on disk (loop device). Threshold in percent, interval in minutes. */
data class ZramWbSetup(
    val enabled: Boolean = true,
    val path: String = MemoryTuning.DEFAULT_WB_FILE,
    val sizeMb: Int = 2048,
    val thresholdPct: Int = 85,
    val intervalMin: Int = 5,
    val passLimitMb: Int = 256
)

/** v6.3: one light live read of the ZRAM writeback counters (all fields defaulted; missing nodes give defaults). */
data class ZwbLive(
    val bdCount: Long = 0,
    val bdReads: Long = 0,
    val bdWrites: Long = 0,
    val mmOrigBytes: Long = 0,
    val mmComprBytes: Long = 0,
    val mmMemUsedBytes: Long = 0,
    val mmMemLimitBytes: Long = 0,
    val mmMemUsedMaxBytes: Long = 0,
    val mmSamePages: Long = 0,
    val mmCompactedPages: Long = 0,
    val mmHugePages: Long = 0,
    val mmHugePagesSince: Long = 0,
    val failedReads: Long = 0,
    val failedWrites: Long = 0,
    val invalidIo: Long = 0,
    val notifyFree: Long = 0,
    val limitEnable: Boolean = false,
    val limitBlocks: Long = 0,
    val pswpin: Long = 0,
    val pswpout: Long = 0,
    val pgmajfault: Long = 0,
    val pgscanKswapd: Long = 0,
    val pgscanDirect: Long = 0,
    val pgstealKswapd: Long = 0,
    val pgstealDirect: Long = 0,
    val allocStall: Long = 0,
    val workingsetRefaultAnon: Long = 0,
    val workingsetRefaultFile: Long = 0,
    val psiPresent: Boolean = false,
    val psiSome10: String = "",
    val psiSome60: String = "",
    val psiSome300: String = "",
    val psiFull10: String = "",
    val psiFull60: String = "",
    val psiFull300: String = "",
    val backingAllocatedBytes: Long = 0,
    val backingApparentBytes: Long = 0,
    val backingDev: String = "",
    val loopLine: String = "",
    val zramSizeKb: Long = 0,
    val zramUsedKb: Long = 0,
    val atMs: Long = 0
) {
    val zramFullnessPct: Int
        get() = if (zramSizeKb > 0L) ((zramUsedKb * 100L / zramSizeKb).coerceIn(0L, 100L)).toInt() else 0
    val backingUseFrac: Float
        get() = if (backingApparentBytes > 0L) (bdCount * 4096.0 / backingApparentBytes).coerceIn(0.0, 1.0).toFloat() else 0f
    /** Backing file path from the losetup -a line, e.g. "/dev/block/loop0: ... (/data/cg_zram_wb.img)". */
    val backingPath: String
        get() = loopLine.substringAfter('(', "").substringBeforeLast(')', "")
}

/** v6.3: per-second / per-minute rates between two live samples. Reset counters contribute 0. */
data class WbRates(
    val writebackMbPerMin: Double = 0.0,
    val swapInPagesPerSec: Double = 0.0,
    val swapOutPagesPerSec: Double = 0.0,
    val majorFaultsPerSec: Double = 0.0,
    val readBackMbPerMin: Double = 0.0,
    val directStallPerSec: Double = 0.0
) {
    companion object {
        fun between(prev: ZwbLive, cur: ZwbLive, elapsedMs: Long): WbRates {
            val seconds = elapsedMs.coerceAtLeast(0L) / 1000.0
            if (seconds <= 0.0) return WbRates()
            fun delta(old: Long, now: Long): Long = if (now >= old) now - old else 0L
            val wbMb = delta(prev.bdWrites, cur.bdWrites) * 4096.0 / (1024.0 * 1024.0)
            val rdMb = delta(prev.bdReads, cur.bdReads) * 4096.0 / (1024.0 * 1024.0)
            return WbRates(
                writebackMbPerMin = wbMb / seconds * 60.0,
                swapInPagesPerSec = delta(prev.pswpin, cur.pswpin) / seconds,
                swapOutPagesPerSec = delta(prev.pswpout, cur.pswpout) / seconds,
                majorFaultsPerSec = delta(prev.pgmajfault, cur.pgmajfault) / seconds,
                readBackMbPerMin = rdMb / seconds * 60.0,
                directStallPerSec = delta(prev.allocStall, cur.allocStall) / seconds
            )
        }
    }
}

/** v6.3: last 50 writeback passes (in memory only). Newest first. Thread-safe. */
object ZramWbHistory {
    data class Entry(
        val atMs: Long = 0L,
        val fullnessBeforePct: Int = 0,
        val fullnessAfterPct: Int = 0,
        val pagesWritten: Long = 0L,
        val durationMs: Long = 0L,
        val exitCode: Int = 0,
        val skippedBelowThreshold: Boolean = false
    )

    const val MAX_ENTRIES = 50
    private val items = ArrayDeque<Entry>()

    @Synchronized
    fun add(e: Entry) {
        items.addFirst(e)
        while (items.size > MAX_ENTRIES) items.removeLast()
    }

    @Synchronized
    fun entries(): List<Entry> = items.toList()

    @Synchronized
    fun clear() = items.clear()
}

/** v5.6.0: zswap settings the user chose (written to /sys/module/zswap/parameters). Blank compressor/zpool = leave as is. */
data class ZswapSetup(
    val enabled: Boolean = true,
    val compressor: String = "",
    val zpool: String = "",
    val maxPoolPercent: Int = 20,
    val acceptThresholdPercent: Int = 90,
    /** null = the kernel has no such knob, so nothing is written. */
    val sameFilled: Boolean? = null,
    val nonSameFilled: Boolean? = null,
    /** v5.7.2: write old pages to swap when the pool is full. Only kernels with the writeback patch have it. */
    val writeback: Boolean? = null
)

/** v5.6.0: quick zswap setups. Fast = least CPU, Balanced = default-like, Dense = most RAM saved. */
enum class ZswapPreset { FAST, BALANCED, DENSE }

/**
 * v5.6.0: zswap state read from /sys/module/zswap/parameters and, when debugfs is readable, /sys/kernel/debug/zswap.
 * [present] is false on kernels without zswap.
 */
data class ZswapInfo(
    val present: Boolean = false,
    val kernel: String = "",
    val enabled: Boolean = false,
    val compressor: String = "",
    val zpool: String = "",
    val maxPoolPercent: Int = 20,
    val acceptThresholdPercent: Int = 90,
    val sameFilled: Boolean? = null,
    val nonSameFilled: Boolean? = null,
    val writeback: Boolean? = null,
    val compressors: List<String> = emptyList(),
    val zpools: List<String> = emptyList(),
    val statsAvailable: Boolean = false,
    val poolBytes: Long = 0,
    val storedPages: Long = 0,
    val writtenBackPages: Long = 0,
    val sameFilledPages: Long = 0,
    val poolLimitHit: Long = 0,
    val rejectCompressPoor: Long = 0,
    val rejectAllocFail: Long = 0,
    val rejectReclaimFail: Long = 0,
    val rejectKmemcacheFail: Long = 0,
    val duplicateEntry: Long = 0
) {
    val storedBytes: Long get() = storedPages * PAGE_BYTES
    val savedBytes: Long get() = (storedBytes - poolBytes).coerceAtLeast(0L)
    /** Uncompressed : compressed, or null while nothing is stored in the pool. */
    val ratio: Double? get() = if (poolBytes > 0L && storedPages > 0L) storedBytes.toDouble() / poolBytes.toDouble() else null
    val rejects: Long get() = rejectCompressPoor + rejectAllocFail + rejectReclaimFail + rejectKmemcacheFail
    fun poolLimitBytes(totalKb: Long): Long = totalKb * 1024L * maxPoolPercent.toLong() / 100L

    companion object {
        const val PAGE_BYTES = 4096L
    }
}

/**
 * v5.4.3: saved choice for where ART compile processes (dex2oat, odrefresh) may run. Nothing is written to system
 * properties: a watcher moves each compile process onto [mask] while it runs. [keep] = watcher on.
 */
data class ArtPrefs(
    val mask: Int? = null,
    val keep: Boolean = true
)

/** v5.4.0: saved choice for where the kernel's memory daemons (kswapd, optionally kcompactd) may run. */
data class KswapdPrefs(
    val mask: Int? = null,
    val kcompactd: Boolean = true,
    val keep: Boolean = true,
    /** v5.4.1: percent of the throttle cut removed on the cluster(s) holding the pinned cores (0 = off). */
    val relief: Int = 50
)

/** One memory daemon thread (kswapd0, kcompactd0) with the CPU list the kernel currently allows it on. */
data class MemDaemon(val name: String, val pid: Int, val cpus: String)

/** One CPU core with its max frequency (0 when the core is offline or has no cpufreq node). */
data class CpuInfo(val id: Int, val maxKhz: Long)

data class MemSnapshot(
    val totalKb: Long = 0,
    val availKb: Long = 0,
    val cachedKb: Long = 0,
    val swapTotalKb: Long = 0,
    val swapFreeKb: Long = 0,
    val zramPresent: Boolean = false,
    val zramDiskBytes: Long = 0,
    val zramAlg: String = "",
    val zramAlgs: List<String> = emptyList(),
    val zramOrigBytes: Long = 0,
    val zramComprBytes: Long = 0,
    val swappiness: Int = 60,
    val vfsCachePressure: Int = 100,
    val minFreeKb: Int = 0,
    val dirtyRatio: Int = 20,
    val dirtyBgRatio: Int = 10,
    val swapFilePath: String? = null,
    val swapFileKb: Long = 0,
    val swapDevs: List<SwapDev> = emptyList(),
    val zramMemUsedBytes: Long = 0,
    val zramMemLimitBytes: Long = 0,
    val zramSamePages: Long = 0,
    val zramCompactedPages: Long = 0,
    val memDaemons: List<MemDaemon> = emptyList(),
    val cpus: List<CpuInfo> = emptyList(),
    val zswap: ZswapInfo = ZswapInfo(),
    /** v5.6.1: lmkd thresholds currently set (numbers only change when the Memory tab applies them). */
    val lmk: LmkInfo = LmkInfo(),
    /** v6.3: ZRAM writeback support and current backing device counters (all defaulted for older reads). */
    val zwbSupported: Boolean = false,
    val zwbBackingDev: String = "",
    val zwbLimitEnable: Boolean = false,
    val zwbLimitBlocks: Long = 0L,
    val zwbBdCount: Long = 0L,
    val zwbBdReads: Long = 0L,
    val zwbBdWrites: Long = 0L
)

enum class SwapPriorityMode(val zramPrio: Int, val filePrio: Int) {
    ZRAM_FIRST(100, 10),
    EQUAL(50, 50),
    FILE_FIRST(10, 100)
}

object MemoryTuning {
    const val ZRAM_DEV = "/dev/block/zram0"
    const val ZRAM_SYS = "/sys/block/zram0"
    const val DEFAULT_SWAPFILE = "/data/cg_swapfile"
    const val MAX_ZRAM_MB = 16384
    const val MAX_SWAPFILE_MB = 16384

    const val ZSWAP_SYS = "/sys/module/zswap/parameters"
    const val ZSWAP_DBG = "/sys/kernel/debug/zswap"
    /** v6.3: default backing file for ZRAM writeback (on /data, separate from the swap file). */
    const val DEFAULT_WB_FILE = "/data/cg_zram_wb.img"

    /**
     * v5.6.0: the zswap numbers that change (settings and debugfs counters). Small enough for a live view. debugfs is
     * mounted on demand when the kernel has it but nothing mounted it.
     */
    val ZSWAP_READ_SCRIPT: String = """
        echo '##ZSWAP'
        for f in $ZSWAP_SYS/*; do
          [ -f "${'$'}f" ] && echo "${'$'}{f##*/}=${'$'}(cat "${'$'}f" 2>/dev/null)"
        done
        echo '##ZSWAPSTAT'
        if [ ! -f $ZSWAP_SYS/stat_pool_bytes ]; then
          [ -d $ZSWAP_DBG ] || { grep -q debugfs /proc/mounts 2>/dev/null || mount -t debugfs debugfs /sys/kernel/debug 2>/dev/null; }
          for f in $ZSWAP_DBG/*; do
            [ -f "${'$'}f" ] && echo "${'$'}{f##*/}=${'$'}(cat "${'$'}f" 2>/dev/null)"
          done
        fi
    """.trimIndent()

    /** v5.6.0: things that do not change while the phone runs: kernel release, compressors, zpool types. */
    private val ZSWAP_STATIC_SCRIPT: String = """
        echo '##ZKERNEL'; uname -r 2>/dev/null
        echo '##ZCOMP'
        { while read -r k c v; do
            case "${'$'}k" in
              name) n="${'$'}v" ;;
              type) case "${'$'}v" in scomp|acomp|comp|compression) echo "${'$'}n" ;; esac ;;
            esac
          done < /proc/crypto; } 2>/dev/null | sort -u
        echo '##ZPOOLS'
        (zcat /proc/config.gz 2>/dev/null || gzip -dc /proc/config.gz 2>/dev/null) | grep -E '^CONFIG_(ZBUD|Z3FOLD|ZSMALLOC)=' 2>/dev/null
    """.trimIndent()

    /** One root command printing every section we need. Each read tolerates a missing node. */
    val READ_SCRIPT: String = """
        echo '##MEMINFO'; cat /proc/meminfo 2>/dev/null
        echo '##SWAPS'; cat /proc/swaps 2>/dev/null
        echo '##ZDISK'; cat $ZRAM_SYS/disksize 2>/dev/null
        echo '##ZALG'; cat $ZRAM_SYS/comp_algorithm 2>/dev/null
        echo '##ZSTAT'; cat $ZRAM_SYS/mm_stat 2>/dev/null
        echo '##ZWB'
        if [ -e $ZRAM_SYS/backing_dev ]; then
          echo "supported=1"
          echo "backing=${'$'}(cat $ZRAM_SYS/backing_dev 2>/dev/null)"
          echo "limit_enable=${'$'}(cat $ZRAM_SYS/writeback_limit_enable 2>/dev/null)"
          echo "limit=${'$'}(cat $ZRAM_SYS/writeback_limit 2>/dev/null)"
          echo "bd=${'$'}(cat $ZRAM_SYS/bd_stat 2>/dev/null)"
        else
          echo "supported=0"
        fi
        echo '##VM'
        for f in swappiness vfs_cache_pressure min_free_kbytes dirty_ratio dirty_background_ratio; do
          echo "${'$'}f=${'$'}(cat /proc/sys/vm/${'$'}f 2>/dev/null)"
        done
        echo '##MEMD'
        for c in /proc/[0-9]*/comm; do
          read nm 2>/dev/null < ${'$'}c || continue
          case "${'$'}nm" in
            kswapd*|kcompactd*|dex2oat*|odrefresh*)
              p=${'$'}{c#/proc/}; p=${'$'}{p%/comm}
              echo "${'$'}nm ${'$'}p ${'$'}(grep Cpus_allowed_list /proc/${'$'}p/status 2>/dev/null | cut -f2)"
              ;;
          esac
        done
        echo '##CPUS'
        for d in /sys/devices/system/cpu/cpu[0-9]*; do
          echo "${'$'}{d##*cpu} ${'$'}(cat ${'$'}d/cpufreq/cpuinfo_max_freq 2>/dev/null)"
        done
        echo '##LMK'
        if command -v device_config >/dev/null 2>&1; then
          for k in ${LmkdTuning.KEYS.joinToString(" ")}; do
            v=${'$'}(device_config get ${LmkdTuning.NS} ${'$'}k 2>/dev/null)
            if [ "${'$'}v" = "null" ] || [ -z "${'$'}v" ]; then v=${'$'}(getprop ro.lmk.${'$'}k 2>/dev/null); fi
            echo "${'$'}k=${'$'}v"
          done
        fi
    """.trimIndent() + "\n" + ZSWAP_READ_SCRIPT + "\n" + ZSWAP_STATIC_SCRIPT

    /** v6.3: light live read of ZRAM writeback counters, swap use, vmstat, PSI and backing file usage. */
    val ZWB_LIVE_SCRIPT: String = """
        echo '##ZWBSWAPS'
        cat /proc/swaps 2>/dev/null
        echo '##ZWBBD'
        cat $ZRAM_SYS/bd_stat 2>/dev/null
        echo '##ZWBMM'
        cat $ZRAM_SYS/mm_stat 2>/dev/null
        echo '##ZWBIO'
        cat $ZRAM_SYS/io_stat 2>/dev/null
        echo '##ZWBLIM'
        echo "en=${'$'}(cat $ZRAM_SYS/writeback_limit_enable 2>/dev/null)"
        echo "limit=${'$'}(cat $ZRAM_SYS/writeback_limit 2>/dev/null)"
        echo '##ZWBVM'
        for k in pswpin pswpout pgmajfault pgscan_kswapd pgscan_direct pgsteal_kswapd pgsteal_direct workingset_refault_anon workingset_refault_file; do
          echo "${'$'}k=${'$'}(grep "^${'$'}k " /proc/vmstat 2>/dev/null | head -n1 | cut -d' ' -f2)"
        done
        echo "allocstall=${'$'}(awk '/^allocstall/ {s+=${'$'}2} END {print s+0}' /proc/vmstat 2>/dev/null)"
        echo '##ZWBPSI'
        if [ -f /proc/pressure/memory ]; then cat /proc/pressure/memory 2>/dev/null; fi
        echo '##ZWBFILE'
        BD=${'$'}(cat $ZRAM_SYS/backing_dev 2>/dev/null | head -n1)
        LINE=""
        [ -n "${'$'}BD" ] && LINE=${'$'}(losetup -a 2>/dev/null | grep -F "${'$'}BD:" | head -n1)
        echo "dev=${'$'}BD"
        echo "line=${'$'}LINE"
        F=${'$'}(printf '%s' "${'$'}LINE" | sed -n 's/.*(\(.*\))/\1/p')
        if [ -n "${'$'}F" ]; then echo "stat=${'$'}(stat -c '%b %s' "${'$'}F" 2>/dev/null)"; fi
    """.trimIndent()

    private fun sections(text: String): Map<String, List<String>> {
        val out = LinkedHashMap<String, MutableList<String>>()
        var cur: MutableList<String>? = null
        for (raw in text.lines()) {
            val line = raw.trimEnd()
            if (line.startsWith("##")) {
                cur = out.getOrPut(line.removePrefix("##")) { mutableListOf() }
            } else if (cur != null && line.isNotBlank()) {
                cur.add(line)
            }
        }
        return out
    }

    private fun meminfoKb(lines: List<String>, key: String): Long =
        lines.firstOrNull { it.startsWith("$key:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull() ?: 0L

    fun parse(text: String): MemSnapshot {
        val s = sections(text)
        val mi = s["MEMINFO"].orEmpty()
        val algLine = s["ZALG"].orEmpty().firstOrNull().orEmpty()
        val algs = algLine.split(' ').filter { it.isNotBlank() }.map { it.trim('[', ']') }
        val cur = algLine.split(' ').firstOrNull { it.startsWith("[") && it.endsWith("]") }?.trim('[', ']') ?: ""
        val disk = s["ZDISK"].orEmpty().firstOrNull()?.trim()?.toLongOrNull() ?: 0L
        val stat = s["ZSTAT"].orEmpty().firstOrNull()?.trim()?.split(MEM_WHITESPACE_REGEX).orEmpty()
        val vm = s["VM"].orEmpty().mapNotNull {
            val i = it.indexOf('='); if (i < 0) null else it.substring(0, i) to it.substring(i + 1).trim()
        }.toMap()
        // /proc/swaps: Filename Type Size Used Priority (size in KB)
        val fileSwap = s["SWAPS"].orEmpty().drop(1).map { it.trim().split(MEM_WHITESPACE_REGEX) }
            .firstOrNull { it.size >= 3 && it[1] == "file" }
        val devs = s["SWAPS"].orEmpty().drop(1).mapNotNull {
            val f = it.trim().split(MEM_WHITESPACE_REGEX)
            if (f.size < 5) null else SwapDev(f[0], f[1], f[2].toLongOrNull() ?: 0L, f[3].toLongOrNull() ?: 0L, f[4].toIntOrNull() ?: 0)
        }
        val daemons = s["MEMD"].orEmpty().mapNotNull { l ->
            val f = l.trim().split(MEM_WHITESPACE_REGEX)
            val pid = f.getOrNull(1)?.toIntOrNull()
            if (f.size < 2 || pid == null) null else MemDaemon(f[0], pid, f.getOrElse(2) { "" })
        }.sortedBy { it.name }
        val cpuList = s["CPUS"].orEmpty().mapNotNull { l ->
            val f = l.trim().split(MEM_WHITESPACE_REGEX)
            val id = f.getOrNull(0)?.toIntOrNull()
            if (id == null) null else CpuInfo(id, f.getOrNull(1)?.toLongOrNull() ?: 0L)
        }.sortedBy { it.id }
        val zwb = keyValues(s["ZWB"].orEmpty())
        val bdStat = zwb["bd"].orEmpty().trim().split(MEM_WHITESPACE_REGEX)
        return MemSnapshot(
            totalKb = meminfoKb(mi, "MemTotal"),
            availKb = meminfoKb(mi, "MemAvailable"),
            cachedKb = meminfoKb(mi, "Cached"),
            swapTotalKb = meminfoKb(mi, "SwapTotal"),
            swapFreeKb = meminfoKb(mi, "SwapFree"),
            zramPresent = algs.isNotEmpty() || s["ZDISK"].orEmpty().isNotEmpty(),
            zramDiskBytes = disk,
            zramAlg = cur,
            zramAlgs = algs,
            zramOrigBytes = stat.getOrNull(0)?.toLongOrNull() ?: 0L,
            zramComprBytes = stat.getOrNull(1)?.toLongOrNull() ?: 0L,
            swappiness = vm["swappiness"]?.toIntOrNull() ?: 60,
            vfsCachePressure = vm["vfs_cache_pressure"]?.toIntOrNull() ?: 100,
            minFreeKb = vm["min_free_kbytes"]?.toIntOrNull() ?: 0,
            dirtyRatio = vm["dirty_ratio"]?.toIntOrNull() ?: 20,
            dirtyBgRatio = vm["dirty_background_ratio"]?.toIntOrNull() ?: 10,
            swapFilePath = fileSwap?.get(0),
            swapFileKb = fileSwap?.get(2)?.toLongOrNull() ?: 0L,
            swapDevs = devs,
            zramMemUsedBytes = stat.getOrNull(2)?.toLongOrNull() ?: 0L,
            zramMemLimitBytes = stat.getOrNull(3)?.toLongOrNull() ?: 0L,
            zramSamePages = stat.getOrNull(5)?.toLongOrNull() ?: 0L,
            zramCompactedPages = stat.getOrNull(6)?.toLongOrNull() ?: 0L,
            memDaemons = daemons,
            cpus = cpuList,
            zswap = zswapFrom(s, null),
            lmk = LmkdTuning.parseInfo(s["LMK"].orEmpty()),
            zwbSupported = zwb["supported"] == "1",
            zwbBackingDev = zwb["backing"].orEmpty().trim(),
            zwbLimitEnable = yesNo(zwb["limit_enable"]) ?: false,
            zwbLimitBlocks = zwb["limit"]?.trim()?.toLongOrNull() ?: 0L,
            zwbBdCount = bdStat.getOrNull(0)?.toLongOrNull() ?: 0L,
            zwbBdReads = bdStat.getOrNull(1)?.toLongOrNull() ?: 0L,
            zwbBdWrites = bdStat.getOrNull(2)?.toLongOrNull() ?: 0L
        )
    }

    // ---- v5.6.0: zswap ----

    private fun keyValues(lines: List<String>): Map<String, String> = lines.mapNotNull {
        val i = it.indexOf('=')
        if (i <= 0) null else it.substring(0, i).trim() to it.substring(i + 1).trim()
    }.toMap()

    private fun yesNo(v: String?): Boolean? = when (v?.trim()?.lowercase()) {
        "y", "1" -> true
        "n", "0" -> false
        else -> null
    }

    private fun counter(m: Map<String, String>, key: String): Long = m[key]?.toLongOrNull() ?: 0L

    /**
     * Parses zswap sections. [prev] (the last full read) supplies the lists that only a full read prints (kernel
     * release, compressors, zpool types) when a light read ([ZSWAP_READ_SCRIPT] alone) is parsed.
     */
    fun parseZswap(text: String, prev: ZswapInfo? = null): ZswapInfo = zswapFrom(sections(text), prev)

    private fun zswapFrom(s: Map<String, List<String>>, prev: ZswapInfo?): ZswapInfo {
        val kernel = s["ZKERNEL"].orEmpty().firstOrNull()?.trim() ?: prev?.kernel.orEmpty()
        val p = keyValues(s["ZSWAP"].orEmpty())
        if (p.isEmpty()) return ZswapInfo(kernel = kernel)
        // v5.7.2: patched kernels publish the counters as stat_* parameters; otherwise use debugfs.
        val st = if ("stat_pool_bytes" in p) {
            p.filterKeys { it.startsWith("stat_") }.mapKeys { (k, _) ->
                if (k == "stat_pool_bytes") "pool_total_size" else k.removePrefix("stat_")
            }
        } else keyValues(s["ZSWAPSTAT"].orEmpty())
        val cur = p["compressor"].orEmpty()
        val pool = p["zpool"].orEmpty()
        val comps = if (s.containsKey("ZCOMP")) {
            s["ZCOMP"].orEmpty().map { it.trim() }.filter { ALG_OK.matches(it) }
        } else prev?.compressors.orEmpty()
        val pools = if (s.containsKey("ZPOOLS")) {
            s["ZPOOLS"].orEmpty().mapNotNull { MEM_CONFIG_POOL_REGEX.find(it.trim())?.groupValues?.get(1)?.lowercase() }
        } else prev?.zpools.orEmpty()
        return ZswapInfo(
            present = true,
            kernel = kernel,
            enabled = yesNo(p["enabled"]) ?: false,
            compressor = cur,
            zpool = pool,
            maxPoolPercent = p["max_pool_percent"]?.toIntOrNull() ?: 20,
            acceptThresholdPercent = p["accept_threshold_percent"]?.toIntOrNull() ?: 90,
            sameFilled = yesNo(p["same_filled_pages_enabled"]),
            nonSameFilled = yesNo(p["non_same_filled_pages_enabled"]),
            writeback = yesNo(p["writeback"]),
            compressors = (comps + cur).filter { it.isNotBlank() }.distinct(),
            zpools = (pools + pool).filter { it.isNotBlank() }.distinct(),
            statsAvailable = st.containsKey("pool_total_size") || st.containsKey("stored_pages"),
            poolBytes = counter(st, "pool_total_size"),
            storedPages = counter(st, "stored_pages"),
            writtenBackPages = counter(st, "written_back_pages"),
            sameFilledPages = counter(st, "same_filled_pages"),
            poolLimitHit = counter(st, "pool_limit_hit"),
            rejectCompressPoor = counter(st, "reject_compress_poor"),
            rejectAllocFail = counter(st, "reject_alloc_fail"),
            rejectReclaimFail = counter(st, "reject_reclaim_fail"),
            rejectKmemcacheFail = counter(st, "reject_kmemcache_fail"),
            duplicateEntry = counter(st, "duplicate_entry")
        )
    }

    /** Exit codes of [zswapScript]: no zswap parameters on this kernel / at least one write was refused (names printed). */
    const val ZSWAP_MISSING_EXIT = 51
    const val ZSWAP_FAIL_EXIT = 52

    /**
     * Writes the zswap settings. Pool allocator and compressor first, the on/off switch last, so zswap never runs
     * half-configured. A refused write (for example a compressor this kernel does not have) is named on stdout and
     * makes the script end with [ZSWAP_FAIL_EXIT] after the other settings were still written.
     */
    fun zswapScript(z: ZswapSetup): String? {
        if (z.compressor.isNotEmpty() && !ALG_OK.matches(z.compressor)) return null
        if (z.zpool.isNotEmpty() && !ALG_OK.matches(z.zpool)) return null
        val pool = z.maxPoolPercent.coerceIn(1, 90)
        val accept = z.acceptThresholdPercent.coerceIn(1, 100)
        val sb = StringBuilder()
        sb.append("P=$ZSWAP_SYS\n")
        sb.append("[ -d \$P ] || exit $ZSWAP_MISSING_EXIT\n")
        sb.append("f=0\n")
        fun put(name: String, value: String) {
            sb.append("{ echo $value > \$P/$name; } 2>/dev/null || { echo \"$name\"; f=\$((f+1)); }\n")
        }
        if (z.zpool.isNotEmpty()) put("zpool", z.zpool)
        if (z.compressor.isNotEmpty()) put("compressor", z.compressor)
        put("max_pool_percent", pool.toString())
        put("accept_threshold_percent", accept.toString())
        z.sameFilled?.let { put("same_filled_pages_enabled", if (it) "Y" else "N") }
        z.nonSameFilled?.let { put("non_same_filled_pages_enabled", if (it) "Y" else "N") }
        // Skipped quietly on a kernel without the patch, so a saved choice never fails the boot apply.
        z.writeback?.let {
            sb.append("if [ -f \$P/writeback ]; then\n")
            put("writeback", if (it) "Y" else "N")
            sb.append("fi\n")
        }
        put("enabled", if (z.enabled) "Y" else "N")
        sb.append("[ \$f -eq 0 ] || exit $ZSWAP_FAIL_EXIT\n")
        return sb.toString()
    }

    private fun firstAvailable(available: List<String>, prefer: List<String>, fallback: String): String =
        prefer.firstOrNull { it in available } ?: fallback

    /**
     * Turns a preset into concrete settings using only what this kernel offers. Fast: lz4 (lightest on the CPU) and a
     * small pool. Balanced: lzo-rle and the default-sized pool. Dense: zstd and the best pool allocator available
     * (z3fold / zsmalloc beat zbud's 2:1 ceiling), the biggest pool. Anything missing falls back to the current value.
     */
    fun zswapPreset(p: ZswapPreset, info: ZswapInfo): ZswapSetup {
        val comps = info.compressors
        val pools = info.zpools
        return when (p) {
            ZswapPreset.FAST -> ZswapSetup(
                enabled = true,
                compressor = firstAvailable(comps, listOf("lz4", "lzo-rle", "lzo"), info.compressor),
                zpool = firstAvailable(pools, listOf("zbud"), info.zpool),
                maxPoolPercent = 12, acceptThresholdPercent = 95,
                sameFilled = info.sameFilled?.let { true }, nonSameFilled = info.nonSameFilled?.let { true }
            )
            ZswapPreset.BALANCED -> ZswapSetup(
                enabled = true,
                compressor = firstAvailable(comps, listOf("lzo-rle", "lz4", "lzo"), info.compressor),
                zpool = firstAvailable(pools, listOf("zbud"), info.zpool),
                maxPoolPercent = 20, acceptThresholdPercent = 90,
                sameFilled = info.sameFilled?.let { true }, nonSameFilled = info.nonSameFilled?.let { true }
            )
            ZswapPreset.DENSE -> ZswapSetup(
                enabled = true,
                compressor = firstAvailable(comps, listOf("zstd", "deflate", "lzo-rle", "lz4"), info.compressor),
                zpool = firstAvailable(pools, listOf("z3fold", "zsmalloc", "zbud"), info.zpool),
                maxPoolPercent = 30, acceptThresholdPercent = 85,
                sameFilled = info.sameFilled?.let { true }, nonSameFilled = info.nonSameFilled?.let { true }
            )
        }
    }

    private val ALG_OK = Regex("^[a-z0-9_-]{1,16}$")
    private val PATH_OK = Regex("^/[A-Za-z0-9_./-]{1,120}$")

    fun validSwapPath(p: String): Boolean =
        PATH_OK.matches(p) && !p.contains("..") && !p.endsWith("/") &&
            (p.startsWith("/data/") || p.startsWith("/sdcard/") || p.startsWith("/storage/"))

    /**
     * v5.8.0: the swap devices new Zswap writebacks land on. A written-back page goes to the swap slot it was
     * given at swap-out, and new slots come from the highest-priority device that still has room.
     */
    fun writebackTargets(devs: List<SwapDev>): List<SwapDev> {
        val free = devs.filter { it.sizeKb - it.usedKb > 1024L }
        val top = free.maxOfOrNull { it.priority } ?: return emptyList()
        return free.filter { it.priority == top }
    }

    /** Rebuild ZRAM. sizeMb 0 disables it. Exit codes 11..14 name the failing step. */
    fun zramScript(sizeMb: Int, alg: String, priority: Int = 5): String? {
        val mb = sizeMb.coerceIn(0, MAX_ZRAM_MB)
        if (alg.isNotEmpty() && !ALG_OK.matches(alg)) return null
        val sb = StringBuilder()
        sb.append("swapoff $ZRAM_DEV 2>/dev/null\n")
        sb.append("echo 1 > $ZRAM_SYS/reset || exit 11\n")
        if (mb == 0) return sb.toString()
        if (alg.isNotEmpty()) sb.append("echo $alg > $ZRAM_SYS/comp_algorithm 2>/dev/null\n")
        sb.append("echo ${mb.toLong() * 1024L * 1024L} > $ZRAM_SYS/disksize || exit 12\n")
        sb.append("mkswap $ZRAM_DEV >/dev/null 2>&1 || exit 13\n")
        sb.append("swapon $ZRAM_DEV -p ${priority.coerceIn(-1, 32767)} || exit 14\n")
        return sb.toString()
    }

    // ---- v6.3: ZRAM writeback (backing_dev + backing file on disk) ----

    private fun validZwbPath(p: String): Boolean = p.startsWith("/data/") && validSwapPath(p)

    /**
     * Rebuilds ZRAM with writeback enabled. backing_dev must be set after reset and before disksize.
     * Exit codes 61..64 name the failing backing step; on any of those the plain ZRAM rebuild runs first so
     * swap is still enabled, then the script exits with the 6x code.
     */
    fun zramWritebackScript(sizeMb: Int, alg: String, priority: Int = 5, wb: ZramWbSetup): String? {
        if (!validZwbPath(wb.path)) return null
        if (wb.sizeMb !in 16..MAX_ZRAM_MB) return null
        val mb = sizeMb.coerceIn(0, MAX_ZRAM_MB)
        if (alg.isNotEmpty() && !ALG_OK.matches(alg)) return null
        val prio = priority.coerceIn(-1, 32767)
        val bytes = mb.toLong() * 1024L * 1024L
        val sb = StringBuilder()
        sb.append("swapoff $ZRAM_DEV 2>/dev/null\n")
        sb.append("echo 1 > $ZRAM_SYS/reset || exit 11\n")
        if (mb == 0) return sb.toString()
        // Plain rebuild fallback: never leave zram reset with no swapon just because writeback failed.
        sb.append("fb() {\n")
        if (alg.isNotEmpty()) sb.append("  echo $alg > $ZRAM_SYS/comp_algorithm 2>/dev/null\n")
        sb.append("  echo $bytes > $ZRAM_SYS/disksize 2>/dev/null\n")
        sb.append("  mkswap $ZRAM_DEV >/dev/null 2>&1\n")
        sb.append("  swapon $ZRAM_DEV -p $prio 2>/dev/null\n")
        sb.append("  exit \$1\n")
        sb.append("}\n")
        sb.append("F=${wb.path}\n")
        sb.append("[ -f \$F ] || { dd if=/dev/zero of=\$F bs=1048576 count=${wb.sizeMb} 2>/dev/null || fb 61; }\n")
        sb.append("for X in \$(losetup -j \$F 2>/dev/null | cut -d: -f1); do losetup -d \$X 2>/dev/null; done\n")
        sb.append("for i in 1 2 3 4 5; do [ -e $ZRAM_SYS/backing_dev ] && break; sleep 0.2; done\n")
        sb.append("[ -e $ZRAM_SYS/backing_dev ] || { echo \"no backing_dev: \$(ls $ZRAM_SYS 2>&1 | tr '\\n' ' ' | cut -c1-100)\"; fb 63; }\n")
        sb.append("W=0; T=\"\"; n=0\n")
        sb.append("while [ \$n -lt 6 ] && [ \$W = 0 ]; do\n")
        sb.append("  n=\$((n+1)); L=\$(losetup -f 2>/dev/null); [ -n \"\$L\" ] || break\n")
        sb.append("  losetup \"\$L\" \"\$F\" 2>/dev/null || break\n")
        sb.append("  T=\"\$T \$L\"\n")
        sb.append("  echo \"\$L\" > $ZRAM_SYS/backing_dev 2>/dev/null && W=1\n")
        sb.append("  [ \$W = 1 ] || { B=\$(basename \"\$L\"); for D in /dev/block/\$B /dev/\$B; do [ -e \"\$D\" ] && echo \"\$D\" > $ZRAM_SYS/backing_dev 2>/dev/null && { W=1; break; }; done; }\n")
        sb.append("done\n")
        sb.append("[ -n \"\$T\" ] || fb 62\n")
        sb.append("[ \$W = 1 ] || { E=\$( (echo \"\$L\" | cat > $ZRAM_SYS/backing_dev) 2>&1 | head -n1 | cut -c1-60 ); [ -z \"\$E\" ] && W=1; }\n")
        sb.append("[ \$W = 1 ] || { R=/data/local/tmp/cg_zwb_diag.txt; { echo \"L=\$L tried=\$T err=\$E\"; ls -l \"\$L\" \$F; losetup -a; cat $ZRAM_SYS/disksize; getenforce; uname -r; dmesg | grep -i -E 'zram|loop' | tail -n 8; } > \$R 2>&1; echo \"bd err: \$E | diag in \$R\"; for X in \$T; do losetup -d \$X 2>/dev/null; done; fb 64; }\n")
        if (alg.isNotEmpty()) sb.append("echo $alg > $ZRAM_SYS/comp_algorithm 2>/dev/null\n")
        sb.append("echo $bytes > $ZRAM_SYS/disksize || exit 12\n")
        sb.append("mkswap $ZRAM_DEV >/dev/null 2>&1 || exit 13\n")
        sb.append("swapon $ZRAM_DEV -p $prio || exit 14\n")
        return sb.toString()
    }

    /** One writeback pass in a subshell: limit in 4 KiB blocks, then write idle pages, then re-mark all idle. */
    fun zramWritebackTickScript(passLimitMb: Int): String {
        val blocks = passLimitMb.coerceIn(1, MAX_ZRAM_MB).toLong() * 256L
        return buildString {
            append("(\n")
            append("echo 1 > $ZRAM_SYS/writeback_limit_enable 2>/dev/null\n")
            append("echo $blocks > $ZRAM_SYS/writeback_limit 2>/dev/null\n")
            append("echo idle > $ZRAM_SYS/writeback 2>/dev/null\n")
            append("echo all > $ZRAM_SYS/idle 2>/dev/null\n")
            append(")\n")
        }
    }

    /** True when the zram swap device's used share (from parsed /proc/swaps) reaches [thresholdPct]. */
    fun shouldWriteback(snap: MemSnapshot, thresholdPct: Int): Boolean {
        val dev = snap.swapDevs.firstOrNull { it.name.contains("zram") } ?: return false
        return shouldWriteback(dev.usedKb, dev.sizeKb, thresholdPct)
    }

    fun shouldWriteback(usedKb: Long, sizeKb: Long, thresholdPct: Int): Boolean {
        if (sizeKb <= 0L) return false
        val t = thresholdPct.coerceIn(1, 100)
        return usedKb * 100L >= sizeKb * t
    }

    /**
     * v6.3: parses one [ZWB_LIVE_SCRIPT] read. Missing sections inherit only static-ish live fields from [prev];
     * missing fields inside a present section default to 0/empty.
     */
    fun parseZwbLive(text: String, prev: ZwbLive? = null): ZwbLive {
        val s = sections(text)
        fun part(key: String): List<String>? = if (s.containsKey(key)) s[key].orEmpty() else null
        fun cell(parts: List<String>?, idx: Int, fallback: Long): Long =
            if (parts == null) fallback else parts.getOrNull(idx)?.toLongOrNull() ?: 0L

        val bd = part("ZWBBD")?.firstOrNull()?.trim()?.split(MEM_WHITESPACE_REGEX)
        val mm = part("ZWBMM")?.firstOrNull()?.trim()?.split(MEM_WHITESPACE_REGEX)
        val io = part("ZWBIO")?.firstOrNull()?.trim()?.split(MEM_WHITESPACE_REGEX)

        val lim = part("ZWBLIM")?.let { keyValues(it) }
        val vm = part("ZWBVM")?.let { keyValues(it) }
        fun vmVal(key: String, fallback: Long): Long =
            if (vm == null) fallback else vm[key]?.trim()?.toLongOrNull() ?: 0L

        var psiPresent = false
        var some10 = ""; var some60 = ""; var some300 = ""
        var full10 = ""; var full60 = ""; var full300 = ""
        for (line in part("ZWBPSI").orEmpty()) {
            val tokens = line.trim().split(MEM_WHITESPACE_REGEX)
            if (tokens.isEmpty()) continue
            val map = buildMap {
                for (t in tokens.drop(1)) {
                    val i = t.indexOf('=')
                    if (i > 0) put(t.substring(0, i), t.substring(i + 1))
                }
            }
            when (tokens[0]) {
                "some" -> {
                    psiPresent = true
                    some10 = map["avg10"].orEmpty(); some60 = map["avg60"].orEmpty(); some300 = map["avg300"].orEmpty()
                }
                "full" -> {
                    psiPresent = true
                    full10 = map["avg10"].orEmpty(); full60 = map["avg60"].orEmpty(); full300 = map["avg300"].orEmpty()
                }
            }
        }

        val file = part("ZWBFILE")?.let { keyValues(it) }
        val fileStat = file?.get("stat").orEmpty().trim().split(MEM_WHITESPACE_REGEX)
        val fileBlocks = fileStat.getOrNull(0)?.toLongOrNull() ?: 0L
        val fileBytes = fileStat.getOrNull(1)?.toLongOrNull() ?: 0L

        val swaps = part("ZWBSWAPS")
        var zSize = if (swaps == null) prev?.zramSizeKb ?: 0L else 0L
        var zUsed = if (swaps == null) prev?.zramUsedKb ?: 0L else 0L
        for (line in swaps.orEmpty()) {
            val f = line.trim().split(MEM_WHITESPACE_REGEX)
            if (f.size >= 5 && f[0].contains("zram")) {
                zSize = f[2].toLongOrNull() ?: 0L
                zUsed = f[3].toLongOrNull() ?: 0L
                break
            }
        }

        val dev = if (file == null) prev?.backingDev.orEmpty() else file["dev"].orEmpty().trim()
        val loopLine = if (file == null) prev?.loopLine.orEmpty() else file["line"].orEmpty().trim()
        val allocated = if (file == null) prev?.backingAllocatedBytes ?: 0L else fileBlocks * 512L
        val apparent = if (file == null) prev?.backingApparentBytes ?: 0L else fileBytes

        return ZwbLive(
            bdCount = cell(bd, 0, prev?.bdCount ?: 0L),
            bdReads = cell(bd, 1, prev?.bdReads ?: 0L),
            bdWrites = cell(bd, 2, prev?.bdWrites ?: 0L),
            mmOrigBytes = cell(mm, 0, prev?.mmOrigBytes ?: 0L),
            mmComprBytes = cell(mm, 1, prev?.mmComprBytes ?: 0L),
            mmMemUsedBytes = cell(mm, 2, prev?.mmMemUsedBytes ?: 0L),
            mmMemLimitBytes = cell(mm, 3, prev?.mmMemLimitBytes ?: 0L),
            mmMemUsedMaxBytes = cell(mm, 4, prev?.mmMemUsedMaxBytes ?: 0L),
            mmSamePages = cell(mm, 5, prev?.mmSamePages ?: 0L),
            mmCompactedPages = cell(mm, 6, prev?.mmCompactedPages ?: 0L),
            mmHugePages = cell(mm, 7, prev?.mmHugePages ?: 0L),
            mmHugePagesSince = cell(mm, 8, prev?.mmHugePagesSince ?: 0L),
            failedReads = cell(io, 0, prev?.failedReads ?: 0L),
            failedWrites = cell(io, 1, prev?.failedWrites ?: 0L),
            invalidIo = cell(io, 2, prev?.invalidIo ?: 0L),
            notifyFree = cell(io, 3, prev?.notifyFree ?: 0L),
            limitEnable = if (lim == null) prev?.limitEnable ?: false else yesNo(lim["en"]) ?: false,
            limitBlocks = if (lim == null) prev?.limitBlocks ?: 0L else lim["limit"]?.trim()?.toLongOrNull() ?: 0L,
            pswpin = vmVal("pswpin", prev?.pswpin ?: 0L),
            pswpout = vmVal("pswpout", prev?.pswpout ?: 0L),
            pgmajfault = vmVal("pgmajfault", prev?.pgmajfault ?: 0L),
            pgscanKswapd = vmVal("pgscan_kswapd", prev?.pgscanKswapd ?: 0L),
            pgscanDirect = vmVal("pgscan_direct", prev?.pgscanDirect ?: 0L),
            pgstealKswapd = vmVal("pgsteal_kswapd", prev?.pgstealKswapd ?: 0L),
            pgstealDirect = vmVal("pgsteal_direct", prev?.pgstealDirect ?: 0L),
            allocStall = vmVal("allocstall", prev?.allocStall ?: 0L),
            workingsetRefaultAnon = vmVal("workingset_refault_anon", prev?.workingsetRefaultAnon ?: 0L),
            workingsetRefaultFile = vmVal("workingset_refault_file", prev?.workingsetRefaultFile ?: 0L),
            psiPresent = psiPresent,
            psiSome10 = some10, psiSome60 = some60, psiSome300 = some300,
            psiFull10 = full10, psiFull60 = full60, psiFull300 = full300,
            backingAllocatedBytes = allocated,
            backingApparentBytes = apparent,
            backingDev = dev,
            loopLine = loopLine,
            zramSizeKb = zSize,
            zramUsedKb = zUsed
        )
    }

    /** Recreate the swap file. sizeMb 0 removes it. Exit codes 21..24 name the failing step. */
    fun swapFileScript(path: String, sizeMb: Int, priority: Int = 1): String? {
        if (!validSwapPath(path)) return null
        val mb = sizeMb.coerceIn(0, MAX_SWAPFILE_MB)
        val sb = StringBuilder()
        sb.append("swapoff $path 2>/dev/null\n")
        sb.append("rm -f $path\n")
        if (mb == 0) return sb.toString()
        sb.append("dd if=/dev/zero of=$path bs=1048576 count=$mb 2>/dev/null || { rm -f $path; exit 21; }\n")
        sb.append("chmod 600 $path\n")
        sb.append("mkswap $path >/dev/null 2>&1 || { rm -f $path; exit 22; }\n")
        sb.append("swapon $path -p ${priority.coerceIn(-1, 32767)} || { rm -f $path; exit 23; }\n")
        return sb.toString()
    }

    fun vmScript(swappiness: Int, vfs: Int, minFreeKb: Int, dirty: Int, dirtyBg: Int): String {
        val d = dirty.coerceIn(2, 90)
        val bg = dirtyBg.coerceIn(1, d)
        return buildString {
            append("echo ${swappiness.coerceIn(0, 200)} > /proc/sys/vm/swappiness\n")
            append("echo ${vfs.coerceIn(1, 500)} > /proc/sys/vm/vfs_cache_pressure\n")
            append("echo ${minFreeKb.coerceIn(1024, 131072)} > /proc/sys/vm/min_free_kbytes\n")
            append("echo $d > /proc/sys/vm/dirty_ratio\n")
            append("echo $bg > /proc/sys/vm/dirty_background_ratio\n")
        }
    }

    /** Re-enables each active swap device with the chosen priority (priority only applies at swapon). */
    fun priorityScript(mode: SwapPriorityMode, zramActive: Boolean, swapFilePath: String?): String {
        val sb = StringBuilder()
        if (zramActive) sb.append("swapoff $ZRAM_DEV && swapon $ZRAM_DEV -p ${mode.zramPrio} || exit 31\n")
        if (swapFilePath != null && validSwapPath(swapFilePath)) {
            sb.append("swapoff $swapFilePath && swapon $swapFilePath -p ${mode.filePrio} || exit 32\n")
        }
        return sb.toString()
    }

    // ---- v5.4.0: choose which CPU cores the memory daemons run on ----

    /** Largest CPU bit mask we accept (16 cores). */
    const val MAX_CPU_MASK = 0xFFFF

    fun maskOf(cpus: Collection<Int>): Int = cpus.filter { it in 0..15 }.fold(0) { m, c -> m or (1 shl c) }

    fun cpusOfMask(mask: Int): Set<Int> = (0..15).filter { mask and (1 shl it) != 0 }.toSet()

    /** Parses a kernel CPU list such as "0-5" or "0-2,6,7". Bad pieces are skipped. */
    fun parseCpuList(text: String): Set<Int> {
        val out = HashSet<Int>()
        for (part in text.trim().split(',')) {
            val p = part.trim()
            if (p.isEmpty()) continue
            val dash = p.indexOf('-')
            if (dash < 0) {
                p.toIntOrNull()?.let { if (it in 0..15) out.add(it) }
            } else {
                val a = p.substring(0, dash).toIntOrNull()
                val b = p.substring(dash + 1).toIntOrNull()
                if (a != null && b != null && a <= b) for (c in a..b) if (c in 0..15) out.add(c)
            }
        }
        return out
    }

    /** Formats a set of cores the way the kernel prints it: 0-5,7. */
    fun formatCpuList(cpus: Set<Int>): String {
        if (cpus.isEmpty()) return ""
        val sorted = cpus.sorted()
        val sb = StringBuilder()
        var i = 0
        while (i < sorted.size) {
            var j = i
            while (j + 1 < sorted.size && sorted[j + 1] == sorted[j] + 1) j++
            if (sb.isNotEmpty()) sb.append(',')
            if (j == i) sb.append(sorted[i]) else sb.append(sorted[i]).append('-').append(sorted[j])
            i = j + 1
        }
        return sb.toString()
    }

    /**
     * Cores grouped by max frequency, slowest group first. The slowest group is the "little" cluster, the
     * fastest the "big" one. Offline cores (max 0) join the group of their neighbour with the same index range
     * so they are never left out of a preset.
     */
    fun coreGroups(cpus: List<CpuInfo>): List<Set<Int>> {
        val known = cpus.filter { it.maxKhz > 0 }
        if (known.isEmpty()) return emptyList()
        val groups = known.groupBy { it.maxKhz }.toSortedMap().values.map { g -> g.map { it.id }.toMutableSet() }
        for (off in cpus.filter { it.maxKhz <= 0 }) {
            val near = groups.minByOrNull { g -> g.minOf { kotlin.math.abs(it - off.id) } }
            near?.add(off.id)
        }
        return groups.map { it.toSet() }
    }

    /**
     * Root script that moves every kswapd (and optionally kcompactd) thread onto the cores in [mask].
     * Exit 41 = no such thread found, 42 = taskset refused every one of them. Safe to run again at any time.
     */
    fun kswapdScript(mask: Int, includeKcompactd: Boolean): String? {
        if (mask !in 1..MAX_CPU_MASK) return null
        val hex = Integer.toHexString(mask)
        val pattern = if (includeKcompactd) "kswapd*|kcompactd*" else "kswapd*"
        return buildString {
            append("n=0; f=0\n")
            append("for c in /proc/[0-9]*/comm; do\n")
            append("  read nm 2>/dev/null < \$c || continue\n")
            append("  case \"\$nm\" in\n")
            append("    $pattern)\n")
            append("      p=\${c#/proc/}; p=\${p%/comm}\n")
            append("      n=\$((n+1))\n")
            append("      taskset -p $hex \$p >/dev/null 2>&1 || f=\$((f+1))\n")
            append("      ;;\n")
            append("  esac\n")
            append("done\n")
            append("[ \$n -gt 0 ] || exit 41\n")
            append("[ \$f -lt \$n ] || exit 42\n")
        }
    }

    // ---- v5.4.3: keep ART compile processes (dex2oat, odrefresh) on chosen cores. Process watcher only: no
    // system properties, nothing to set again after a reboot. ----

    /** Exit code of [artPinScript] when at least one compile process was found (and moved). 0 = none running. */
    const val ART_FOUND_EXIT = 7

    /**
     * Moves every running dex2oat / odrefresh process (all of its threads, `taskset -ap`) onto [mask]. Runs in a
     * subshell so it is safe in the shared root shell. Exit [ART_FOUND_EXIT] = found at least one, 0 = none.
     */
    fun artPinScript(mask: Int): String? {
        if (mask !in 1..MAX_CPU_MASK) return null
        val hex = Integer.toHexString(mask)
        return buildString {
            append("(\n")
            append("n=0\n")
            append("for c in /proc/[0-9]*/comm; do\n")
            append("  read nm 2>/dev/null < \$c || continue\n")
            append("  case \"\$nm\" in\n")
            append("    dex2oat*|odrefresh*)\n")
            append("      p=\${c#/proc/}; p=\${p%/comm}\n")
            append("      n=\$((n+1))\n")
            append("      taskset -ap $hex \$p >/dev/null 2>&1\n")
            append("      ;;\n")
            append("  esac\n")
            append("done\n")
            append("[ \$n -gt 0 ] && exit $ART_FOUND_EXIT\n")
            append("exit 0\n")
            append(")\n")
        }
    }

    /** Boot-time version: the swap file is only created when missing, then always re-initialised and enabled. */
    fun bootScript(setup: MemSetup): String? {
        val sb = StringBuilder()
        // v5.6.0: zswap first and in its own subshell, so a refused write (exit 51/52) cannot stop the swap setup below.
        setup.zswap?.let { z -> zswapScript(z)?.let { sb.append("(\n").append(it).append(")\n") } }
        setup.zramMb?.let { mb ->
            val zwb = setup.zwb
            val sc = if (zwb != null && zwb.enabled && mb > 0) {
                zramWritebackScript(mb, setup.zramAlg, setup.mode.zramPrio, zwb)
            } else {
                zramScript(mb, setup.zramAlg, setup.mode.zramPrio)
            }
            sb.append(sc ?: return null).append("\n")
        }
        val path = setup.swapPath
        val mb = setup.swapMb
        if (path != null && mb != null) {
            if (!validSwapPath(path)) return null
            if (mb == 0) {
                sb.append("swapoff $path 2>/dev/null; rm -f $path\n")
            } else {
                sb.append("swapoff $path 2>/dev/null\n")
                sb.append("[ -f $path ] || { dd if=/dev/zero of=$path bs=1048576 count=${mb.coerceIn(1, MAX_SWAPFILE_MB)} 2>/dev/null || { rm -f $path; exit 21; }; }\n")
                sb.append("chmod 600 $path; mkswap $path >/dev/null 2>&1 && swapon $path -p ${setup.mode.filePrio}\n")
            }
        }
        setup.vm?.takeIf { it.size == 5 }?.let { sb.append(vmScript(it[0], it[1], it[2], it[3], it[4])) }
        // Last on purpose, in its own subshell: a failed pin (exit 41/42) must not stop the swap setup above.
        setup.kswapdMask?.let { m -> kswapdScript(m, setup.pinKcompactd)?.let { sb.append("(\n").append(it).append(")\n") } }
        return sb.toString()
    }
}
