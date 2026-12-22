package com.example.governor

/** v8.3.0: where the RAM is, from /proc/meminfo. All sizes in KB. The parts add up to [total]. */
data class RamBreakdown(
    val total: Long = 0, val available: Long = 0, val free: Long = 0,
    val apps: Long = 0, val cache: Long = 0, val shared: Long = 0,
    val compressed: Long = 0, val kernel: Long = 0, val other: Long = 0,
    val top: List<Pair<String, Long>> = emptyList()
) {
    val used: Long get() = (total - available).coerceAtLeast(0L)

    companion object {
        const val SCRIPT = "cat /proc/meminfo; echo '##PS'; ps -A -o RSS=,NAME= 2>/dev/null"

        /** [compressedKb] is RAM held by the zswap pool and ZRAM. */
        fun parse(text: String, compressedKb: Long): RamBreakdown {
            val info = text.substringBefore("##PS").lineSequence().mapNotNull {
                val v = it.substringAfter(':', "").trim().substringBefore(' ').toLongOrNull()
                if (v == null) null else it.substringBefore(':') to v
            }.toMap()
            fun kb(k: String) = info[k] ?: 0L
            val total = kb("MemTotal")
            val free = kb("MemFree")
            val apps = kb("AnonPages")
            val shared = kb("Shmem")
            val cache = (kb("Cached") + kb("Buffers") - shared).coerceAtLeast(0L)
            val kernel = kb("Slab") + kb("KernelStack") + kb("PageTables")
            val compressed = compressedKb.coerceAtLeast(0L)
            val other = (total - free - apps - cache - shared - kernel - compressed).coerceAtLeast(0L)
            val top = text.substringAfter("##PS", "").lineSequence().mapNotNull {
                val f = it.trim().split(Regex("\\s+"), limit = 2)
                val rss = f[0].toLongOrNull()
                if (rss == null || rss <= 0L || f.size < 2) null else f[1] to rss
            }.groupBy({ it.first }, { it.second }).map { it.key to it.value.sum() }
                .sortedByDescending { it.second }.take(8)
            return RamBreakdown(total, kb("MemAvailable"), free, apps, cache, shared, compressed, kernel, other, top)
        }
    }
}
