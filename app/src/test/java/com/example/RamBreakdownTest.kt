package com.example

import com.example.governor.RamBreakdown
import org.junit.Assert.assertEquals
import org.junit.Test

class RamBreakdownTest {
    @Test
    fun partsAddUpToTotal() {
        val r = RamBreakdown.parse(
            "MemTotal: 1000 kB\nMemFree: 100 kB\nMemAvailable: 400 kB\nAnonPages: 300 kB\nCached: 250 kB\n" +
                "Shmem: 50 kB\nSlab: 80 kB\n##PS\n 20 a\n 30 a\n 40 b\n",
            60
        )
        assertEquals(1000L, r.free + r.apps + r.cache + r.shared + r.compressed + r.kernel + r.other)
        assertEquals(600L, r.used)
        assertEquals("a" to 50L, r.top.first())
    }
}
