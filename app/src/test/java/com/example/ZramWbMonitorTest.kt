package com.example

import com.example.governor.MemoryTuning
import com.example.governor.WbRates
import com.example.governor.ZramWbHistory
import com.example.governor.ZwbLive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZramWbMonitorTest {
    private val sample = """
        ##ZWBSWAPS
        Filename                                Type            Size            Used            Priority
        /dev/block/zram0                        partition       1000            250             5
        ##ZWBBD
        10 2 20
        ##ZWBMM
        1000 400 500 0 0 6 7 8 9
        ##ZWBIO
        1 2 3 4
        ##ZWBLIM
        en=1
        limit=65536
        ##ZWBVM
        pswpin=100
        pswpout=200
        pgmajfault=5
        pgscan_kswapd=7
        pgscan_direct=8
        pgsteal_kswapd=9
        pgsteal_direct=10
        allocstall=11
        workingset_refault_anon=12
        workingset_refault_file=13
        ##ZWBPSI
        some avg10=1.00 avg60=2.00 avg300=3.00 total=100
        full avg10=0.10 avg60=0.20 avg300=0.30 total=10
        ##ZWBFILE
        dev=/dev/block/loop0
        line=/dev/block/loop0: [123]:456 (/data/cg_zram_wb.img)
        stat=100 1048576
    """.trimIndent()

    @Test fun parsesLiveFields() {
        val l = MemoryTuning.parseZwbLive(sample)
        assertEquals(10L, l.bdCount)
        assertEquals(2L, l.bdReads)
        assertEquals(20L, l.bdWrites)
        assertEquals(1000L, l.mmOrigBytes)
        assertEquals(400L, l.mmComprBytes)
        assertEquals(500L, l.mmMemUsedBytes)
        assertEquals(6L, l.mmSamePages)
        assertEquals(7L, l.mmCompactedPages)
        assertEquals(8L, l.mmHugePages)
        assertEquals(9L, l.mmHugePagesSince)
        assertEquals(1L, l.failedReads)
        assertEquals(2L, l.failedWrites)
        assertEquals(3L, l.invalidIo)
        assertEquals(4L, l.notifyFree)
        assertTrue(l.limitEnable)
        assertEquals(65536L, l.limitBlocks)
        assertEquals(100L, l.pswpin)
        assertEquals(200L, l.pswpout)
        assertEquals(5L, l.pgmajfault)
        assertEquals(7L, l.pgscanKswapd)
        assertEquals(8L, l.pgscanDirect)
        assertEquals(9L, l.pgstealKswapd)
        assertEquals(10L, l.pgstealDirect)
        assertEquals(11L, l.allocStall)
        assertEquals(12L, l.workingsetRefaultAnon)
        assertEquals(13L, l.workingsetRefaultFile)
        assertTrue(l.psiPresent)
        assertEquals("1.00", l.psiSome10)
        assertEquals("3.00", l.psiSome300)
        assertEquals("0.20", l.psiFull60)
        assertEquals("/dev/block/loop0", l.backingDev)
        assertEquals("/data/cg_zram_wb.img", l.backingPath)
        assertEquals(100L * 512L, l.backingAllocatedBytes)
        assertEquals(1048576L, l.backingApparentBytes)
        assertEquals(1000L, l.zramSizeKb)
        assertEquals(250L, l.zramUsedKb)
        assertEquals(25, l.zramFullnessPct)
        assertEquals(10L * 4096.0 / 1048576.0, l.backingUseFrac.toDouble(), 0.0001)
    }

    @Test fun missingSectionsAndFieldsDefaultSafely() {
        val empty = MemoryTuning.parseZwbLive("")
        assertEquals(0L, empty.bdCount)
        assertEquals(0L, empty.bdWrites)
        assertFalse(empty.limitEnable)
        assertFalse(empty.psiPresent)
        assertEquals("", empty.backingDev)
        assertEquals("", empty.backingPath)
        assertEquals(0, empty.zramFullnessPct)
        assertEquals(0f, empty.backingUseFrac, 0.0001f)

        val first = MemoryTuning.parseZwbLive(sample)
        val partial = MemoryTuning.parseZwbLive("##ZWBBD\n30 4 50", first)
        assertEquals(30L, partial.bdCount)
        assertEquals(4L, partial.bdReads)
        assertEquals(50L, partial.bdWrites)
        // Missing counter sections fall back to the previous live read.
        assertEquals(first.pswpin, partial.pswpin)
        assertEquals(first.backingDev, partial.backingDev)
        assertEquals(first.zramUsedKb, partial.zramUsedKb)
        // Pressure is live-only and is not inherited when its section is missing.
        assertFalse(partial.psiPresent)
        assertEquals("", partial.psiSome10)
        // Missing fields inside a present section default to zero, not the old value.
        val short = MemoryTuning.parseZwbLive("##ZWBBD\n7", first)
        assertEquals(7L, short.bdCount)
        assertEquals(0L, short.bdReads)
        assertEquals(0L, short.bdWrites)
        val noPsi = MemoryTuning.parseZwbLive("##ZWBBD\n1 2 3\n##ZWBPSI\n", first)
        assertFalse(noPsi.psiPresent)
        assertEquals("", noPsi.psiSome10)
        val noFile = MemoryTuning.parseZwbLive("##ZWBFILE\ndev=\nline=\n", first)
        assertEquals("", noFile.backingDev)
        assertEquals(0L, noFile.backingAllocatedBytes)
        assertEquals(0L, noFile.backingApparentBytes)
    }

    @Test fun liveScriptRequestsWritebackSections() {
        val sc = MemoryTuning.ZWB_LIVE_SCRIPT
        for (tag in listOf("ZWBSWAPS", "ZWBBD", "ZWBMM", "ZWBIO", "ZWBLIM", "ZWBVM", "ZWBPSI", "ZWBFILE")) {
            assertTrue(sc.contains("##$tag"))
        }
        assertTrue(sc.contains("bd_stat"))
        assertTrue(sc.contains("stat -c '%b %s'"))
        assertTrue(sc.contains("/proc/pressure/memory"))
    }

    @Test fun ratesAreComputedFromDeltas() {
        val prev = ZwbLive(
            bdWrites = 100, bdReads = 10, pswpin = 1000, pswpout = 2000,
            pgmajfault = 50, allocStall = 10
        )
        // 2560 pages = 10 MB written in 30 s; 256 pages = 1 MB read back.
        val cur = prev.copy(
            bdWrites = 2660, bdReads = 266, pswpin = 1060, pswpout = 2030,
            pgmajfault = 65, allocStall = 19
        )
        val r = WbRates.between(prev, cur, 30_000L)
        assertEquals(20.0, r.writebackMbPerMin, 0.0001)
        assertEquals(2.0, r.readBackMbPerMin, 0.0001)
        assertEquals(2.0, r.swapInPagesPerSec, 0.0001)
        assertEquals(1.0, r.swapOutPagesPerSec, 0.0001)
        assertEquals(0.5, r.majorFaultsPerSec, 0.0001)
        assertEquals(0.3, r.directStallPerSec, 0.0001)
    }

    @Test fun resetCountersGiveZeroDeltaAndZeroElapsedIsEmpty() {
        val prev = ZwbLive(bdWrites = 500, bdReads = 100, pswpin = 50, pswpout = 60, pgmajfault = 5, allocStall = 4)
        val reset = ZwbLive(bdWrites = 0, bdReads = 0, pswpin = 0, pswpout = 0, pgmajfault = 0, allocStall = 0)
        val r = WbRates.between(prev, reset, 10_000L)
        assertEquals(0.0, r.writebackMbPerMin, 0.0001)
        assertEquals(0.0, r.readBackMbPerMin, 0.0001)
        assertEquals(0.0, r.swapInPagesPerSec, 0.0001)
        assertEquals(0.0, r.swapOutPagesPerSec, 0.0001)
        assertEquals(0.0, r.majorFaultsPerSec, 0.0001)
        assertEquals(0.0, r.directStallPerSec, 0.0001)
        val none = WbRates.between(prev, prev, 0L)
        assertEquals(0.0, none.writebackMbPerMin, 0.0001)
        val negative = WbRates.between(prev, reset, -50L)
        assertEquals(0.0, negative.directStallPerSec, 0.0001)
    }

    @Test fun historyKeepsNewestFifty() {
        ZramWbHistory.clear()
        try {
            assertTrue(ZramWbHistory.entries().isEmpty())
            for (i in 1..60) {
                ZramWbHistory.add(
                    ZramWbHistory.Entry(
                        atMs = i.toLong(), fullnessBeforePct = i, fullnessAfterPct = i - 1,
                        pagesWritten = i * 2L, durationMs = 5L, exitCode = 0,
                        skippedBelowThreshold = i % 2 == 0
                    )
                )
            }
            val entries = ZramWbHistory.entries()
            assertEquals(ZramWbHistory.MAX_ENTRIES, entries.size)
            assertEquals(50, entries.size)
            assertEquals(60L, entries.first().atMs)
            assertEquals(11L, entries.last().atMs)
            assertTrue(entries.first().skippedBelowThreshold)
            assertFalse(entries.last().skippedBelowThreshold)
        } finally {
            ZramWbHistory.clear()
        }
    }
}
