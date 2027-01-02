package com.example.governor

/** v8.3.0: where the RAM is, from /proc/meminfo. All sizes in KB. The parts add up to [total]. */
data class RamBreakdown(
    val total: Long = 0, val available: Long = 0, val free: Long = 0,
    val apps: Long = 0, val cache: Long = 0, val shared: Long = 0,
    val compressed: Long = 0, val kernel: Long = 0, val other: Long = 0,
    val swapTotal: Long = 0, val swapFree: Long = 0
) {
    val used: Long get() = (total - available).coerceAtLeast(0L)
    val swapUsed: Long get() = (swapTotal - swapFree).coerceAtLeast(0L)

    companion object {
        const val SCRIPT = "cat /proc/meminfo"

        /** [compressedKb] is RAM held by the zswap pool and ZRAM. */
        fun parse(text: String, compressedKb: Long): RamBreakdown {
            val info = text.lineSequence().mapNotNull {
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
            return RamBreakdown(
                total = total,
                available = kb("MemAvailable"),
                free = free,
                apps = apps,
                cache = cache,
                shared = shared,
                compressed = compressed,
                kernel = kernel,
                other = other,
                swapTotal = kb("SwapTotal"),
                swapFree = kb("SwapFree")
            )
        }
    }
}
