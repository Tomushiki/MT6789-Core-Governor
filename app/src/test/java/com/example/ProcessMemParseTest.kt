package com.example

import com.example.governor.ProcessMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcessMemParseTest {
    @Test
    fun readsTotalAndAvailableInMb() {
        val m = ProcessMonitor.parseMem("x\n===MEM===\nMemTotal: 8192000 kB\nMemFree: 1000 kB\nMemAvailable: 2048000 kB\n")!!
        assertEquals(8000f, m.totalMb, 0.01f)
        assertEquals(2000f, m.availableMb, 0.01f)
    }

    @Test
    fun missingMarkerGivesNull() {
        assertNull(ProcessMonitor.parseMem("MemTotal: 8192000 kB"))
    }
}
