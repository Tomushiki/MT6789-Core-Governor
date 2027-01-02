package com.example

import com.example.governor.RamBreakdown
import org.junit.Assert.assertEquals
import org.junit.Test

class RamBreakdownTest {
    @Test
    fun partsAddUpToTotal() {
        val r = RamBreakdown.parse(
            "MemTotal: 1000 kB\nMemFree: 100 kB\nMemAvailable: 400 kB\nAnonPages: 300 kB\nCached: 250 kB\n" +
                "Shmem: 50 kB\nSlab: 80 kB\nSwapTotal: 4000 kB\nSwapFree: 1500 kB\n",
            60
        )
        assertEquals(1000L, r.free + r.apps + r.cache + r.shared + r.compressed + r.kernel + r.other)
        assertEquals(600L, r.used)
        assertEquals(4000L, r.swapTotal)
        assertEquals(1500L, r.swapFree)
        assertEquals(2500L, r.swapUsed)
    }

    @Test
    fun missingSwapAndScriptOnlyReadsMeminfo() {
        val r = RamBreakdown.parse("MemTotal: 1000 kB\nMemFree: 1000 kB\n", 0)
        assertEquals(0L, r.swapTotal)
        assertEquals(0L, r.swapUsed)
        assertEquals("cat /proc/meminfo", RamBreakdown.SCRIPT)
    }
}
