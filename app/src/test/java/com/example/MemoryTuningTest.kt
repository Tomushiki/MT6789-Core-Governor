package com.example

import com.example.governor.MemSetup
import com.example.governor.MemoryTuning
import com.example.governor.SwapPriorityMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTuningTest {
    private val sample = """
        ##MEMINFO
        MemTotal:        7800000 kB
        MemAvailable:    3000000 kB
        Cached:          1500000 kB
        SwapTotal:       4194300 kB
        SwapFree:        4000000 kB
        ##SWAPS
        Filename                                Type            Size            Used            Priority
        /dev/block/zram0                        partition       4194300         194300          5
        /data/cg_swapfile                       file            1048576         0               1
        ##ZDISK
        4294967296
        ##ZALG
        lzo [lz4] zstd
        ##ZSTAT
        1000000 400000 420000 0 0 0 0 0
        ##VM
        swappiness=100
        vfs_cache_pressure=80
        min_free_kbytes=27386
        dirty_ratio=20
        dirty_background_ratio=5
    """.trimIndent()

    @Test fun parsesSnapshot() {
        val s = MemoryTuning.parse(sample)
        assertEquals(7800000L, s.totalKb)
        assertTrue(s.zramPresent)
        assertEquals("lz4", s.zramAlg)
        assertEquals(listOf("lzo", "lz4", "zstd"), s.zramAlgs)
        assertEquals(4294967296L, s.zramDiskBytes)
        assertEquals(400000L, s.zramComprBytes)
        assertEquals("/data/cg_swapfile", s.swapFilePath)
        assertEquals(1048576L, s.swapFileKb)
        assertEquals(100, s.swappiness)
        assertEquals(5, s.dirtyBgRatio)
    }

    @Test fun parsesMissingZram() {
        val s = MemoryTuning.parse("##MEMINFO\nMemTotal: 100 kB\n##ZDISK\n##VM\nswappiness=60")
        assertFalse(s.zramPresent)
        assertNull(s.swapFilePath)
    }

    @Test fun parsesLmkSection() {
        val s = MemoryTuning.parse(
            "##MEMINFO\nMemTotal: 100 kB\n##LMK\n" +
                "psi_partial_stall_ms=250\npsi_complete_stall_ms=null\nswap_free_low_percentage=8"
        )
        assertTrue(s.lmk.available)
        assertEquals(250, s.lmk.partialMs)
        assertNull(s.lmk.completeMs)
        assertEquals(8, s.lmk.swapLowPct)
    }

    @Test fun lmkSectionMissingMeansNoDeviceConfig() {
        val s = MemoryTuning.parse("##MEMINFO\nMemTotal: 100 kB")
        assertFalse(s.lmk.available)
        assertNull(s.lmk.partialMs)
    }

    @Test fun zramScriptRebuildsInOrderAndRejectsBadAlg() {
        val sc = MemoryTuning.zramScript(2048, "zstd")!!
        assertTrue(sc.indexOf("swapoff") < sc.indexOf("reset"))
        assertTrue(sc.indexOf("reset") < sc.indexOf("disksize"))
        assertTrue(sc.contains("${2048L * 1048576L}"))
        assertNull(MemoryTuning.zramScript(1024, "lz4; rm -rf /"))
        assertFalse(MemoryTuning.zramScript(0, "lz4")!!.contains("disksize"))
    }

    @Test fun swapFileScriptValidatesPath() {
        assertNotNull(MemoryTuning.swapFileScript("/data/cg_swapfile", 512))
        assertNull(MemoryTuning.swapFileScript("/data/x; reboot", 512))
        assertNull(MemoryTuning.swapFileScript("/system/../data/x", 512))
        assertNull(MemoryTuning.swapFileScript("/etc/swap", 512))
        assertFalse(MemoryTuning.swapFileScript("/data/cg_swapfile", 0)!!.contains("dd if"))
    }

    @Test fun vmScriptClampsAndKeepsBgBelowDirty() {
        val sc = MemoryTuning.vmScript(999, 0, 10, 10, 50)
        assertTrue(sc.contains("echo 200 > /proc/sys/vm/swappiness"))
        assertTrue(sc.contains("echo 1 > /proc/sys/vm/vfs_cache_pressure"))
        assertTrue(sc.contains("echo 1024 > /proc/sys/vm/min_free_kbytes"))
        assertTrue(sc.contains("echo 10 > /proc/sys/vm/dirty_background_ratio"))
    }

    @Test fun prioritySetsBothDevices() {
        val sc = MemoryTuning.priorityScript(SwapPriorityMode.FILE_FIRST, true, "/data/cg_swapfile")
        assertTrue(sc.contains("zram0 -p 10"))
        assertTrue(sc.contains("cg_swapfile -p 100"))
        assertFalse(MemoryTuning.priorityScript(SwapPriorityMode.EQUAL, false, null).contains("swapon"))
    }

    @Test fun parsesSwapDevicesAndZramDetails() {
        val s = MemoryTuning.parse(sample)
        assertEquals(2, s.swapDevs.size)
        assertEquals(194300L, s.swapDevs[0].usedKb)
        assertEquals(1, s.swapDevs[1].priority)
        assertEquals(420000L, s.zramMemUsedBytes)
    }

    @Test fun bootScriptRecreatesMissingSwapFileAndSkipsEmpty() {
        assertTrue(MemSetup().isEmpty)
        val sc = MemoryTuning.bootScript(MemSetup(zramMb = 2048, zramAlg = "lz4", swapPath = "/data/cg_swapfile", swapMb = 512, vm = intArrayOf(100, 80, 27386, 20, 5)))!!
        assertTrue(sc.contains("disksize"))
        assertTrue(sc.contains("[ -f /data/cg_swapfile ] || "))
        assertTrue(sc.contains("swappiness"))
        assertNull(MemoryTuning.bootScript(MemSetup(swapPath = "/etc/x", swapMb = 5)))
    }
}
