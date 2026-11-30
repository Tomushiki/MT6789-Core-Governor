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

/** Snapshot of RAM / ZRAM / swap file / VM tunables, parsed from one root read. */
data class SwapDev(val name: String, val type: String, val sizeKb: Long, val usedKb: Long, val priority: Int)

/** Saved memory setup applied again after reboot. A null section is left alone. */
data class MemSetup(
    val zramMb: Int? = null,
    val zramAlg: String = "",
    val swapPath: String? = null,
    val swapMb: Int? = null,
    val mode: SwapPriorityMode = SwapPriorityMode.ZRAM_FIRST,
    val vm: IntArray? = null // swappiness, vfs, minFreeKb, dirty, dirtyBg
) {
    val isEmpty: Boolean get() = zramMb == null && swapMb == null && vm == null
}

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
    val zramCompactedPages: Long = 0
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

    /** One root command printing every section we need. Each read tolerates a missing node. */
    val READ_SCRIPT: String = """
        echo '##MEMINFO'; cat /proc/meminfo 2>/dev/null
        echo '##SWAPS'; cat /proc/swaps 2>/dev/null
        echo '##ZDISK'; cat $ZRAM_SYS/disksize 2>/dev/null
        echo '##ZALG'; cat $ZRAM_SYS/comp_algorithm 2>/dev/null
        echo '##ZSTAT'; cat $ZRAM_SYS/mm_stat 2>/dev/null
        echo '##VM'
        for f in swappiness vfs_cache_pressure min_free_kbytes dirty_ratio dirty_background_ratio; do
          echo "${'$'}f=${'$'}(cat /proc/sys/vm/${'$'}f 2>/dev/null)"
        done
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
        val stat = s["ZSTAT"].orEmpty().firstOrNull()?.trim()?.split(Regex("\\s+")).orEmpty()
        val vm = s["VM"].orEmpty().mapNotNull {
            val i = it.indexOf('='); if (i < 0) null else it.substring(0, i) to it.substring(i + 1).trim()
        }.toMap()
        // /proc/swaps: Filename Type Size Used Priority (size in KB)
        val fileSwap = s["SWAPS"].orEmpty().drop(1).map { it.trim().split(Regex("\\s+")) }
            .firstOrNull { it.size >= 3 && it[1] == "file" }
        val devs = s["SWAPS"].orEmpty().drop(1).mapNotNull {
            val f = it.trim().split(Regex("\\s+"))
            if (f.size < 5) null else SwapDev(f[0], f[1], f[2].toLongOrNull() ?: 0L, f[3].toLongOrNull() ?: 0L, f[4].toIntOrNull() ?: 0)
        }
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
            zramCompactedPages = stat.getOrNull(6)?.toLongOrNull() ?: 0L
        )
    }

    private val ALG_OK = Regex("^[a-z0-9_-]{1,16}$")
    private val PATH_OK = Regex("^/[A-Za-z0-9_./-]{1,120}$")

    fun validSwapPath(p: String): Boolean =
        PATH_OK.matches(p) && !p.contains("..") && !p.endsWith("/") &&
            (p.startsWith("/data/") || p.startsWith("/sdcard/") || p.startsWith("/storage/"))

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

    /** Boot-time version: the swap file is only created when missing, then always re-initialised and enabled. */
    fun bootScript(setup: MemSetup): String? {
        val sb = StringBuilder()
        setup.zramMb?.let { sb.append(zramScript(it, setup.zramAlg, setup.mode.zramPrio) ?: return null).append("\n") }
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
        return sb.toString()
    }
}
