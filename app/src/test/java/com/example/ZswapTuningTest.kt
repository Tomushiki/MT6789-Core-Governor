package com.example

import com.example.governor.MemSetup
import com.example.governor.MemoryTuning
import com.example.governor.ZswapInfo
import com.example.governor.ZswapPreset
import com.example.governor.ZswapSetup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZswapTuningTest {
    private val sample = """
        ##ZSWAP
        accept_threshold_percent=90
        compressor=lzo
        enabled=Y
        max_pool_percent=20
        same_filled_pages_enabled=Y
        zpool=zbud
        ##ZSWAPSTAT
        duplicate_entry=0
        pool_limit_hit=3
        pool_total_size=104857600
        reject_alloc_fail=1
        reject_compress_poor=7
        reject_kmemcache_fail=0
        reject_reclaim_fail=2
        same_filled_pages=500
        stored_pages=51200
        written_back_pages=1000
        ##ZKERNEL
        5.10.246-g101c234ed89f-dirty
        ##ZCOMP
        deflate
        lz4
        lzo
        lzo-rle
        zstd
        ##ZPOOLS
        CONFIG_ZBUD=y
    """.trimIndent()

    @Test fun parsesSettingsAndCounters() {
        val z = MemoryTuning.parseZswap(sample)
        assertTrue(z.present)
        assertTrue(z.enabled)
        assertEquals("lzo", z.compressor)
        assertEquals("zbud", z.zpool)
        assertEquals(20, z.maxPoolPercent)
        assertEquals(90, z.acceptThresholdPercent)
        assertEquals(true, z.sameFilled)
        assertNull(z.nonSameFilled)
        assertEquals("5.10.246-g101c234ed89f-dirty", z.kernel)
        assertEquals(listOf("deflate", "lz4", "lzo", "lzo-rle", "zstd"), z.compressors)
        assertEquals(listOf("zbud"), z.zpools)
        assertTrue(z.statsAvailable)
        assertEquals(104857600L, z.poolBytes)
        assertEquals(51200L, z.storedPages)
        assertEquals(1000L, z.writtenBackPages)
        assertEquals(3L, z.poolLimitHit)
        assertEquals(10L, z.rejects)
    }

    @Test fun mathOfStoredAndSavedAndRatio() {
        val z = MemoryTuning.parseZswap(sample)
        assertEquals(209715200L, z.storedBytes)
        assertEquals(104857600L, z.savedBytes)
        assertEquals(2.0, z.ratio!!, 0.0001)
        assertNull(ZswapInfo(poolBytes = 0, storedPages = 10).ratio)
        assertEquals(0L, ZswapInfo(poolBytes = 500, storedPages = 0).savedBytes)
        assertEquals(1_638_400_000L, ZswapInfo(maxPoolPercent = 20).poolLimitBytes(8_000_000L))
    }

    @Test fun fullSnapshotCarriesZswap() {
        val s = MemoryTuning.parse("##MEMINFO\nMemTotal: 100 kB\n" + sample)
        assertTrue(s.zswap.present)
        assertEquals("zbud", s.zswap.zpool)
    }

    @Test fun noZswapKernelIsReportedAsAbsent() {
        val z = MemoryTuning.parseZswap("##ZSWAP\n##ZSWAPSTAT\n##ZKERNEL\n5.10.1")
        assertFalse(z.present)
        assertEquals("5.10.1", z.kernel)
    }

    @Test fun missingStatsAreNotInvented() {
        val z = MemoryTuning.parseZswap("##ZSWAP\nenabled=N\ncompressor=lzo\nzpool=zbud\n##ZSWAPSTAT")
        assertTrue(z.present)
        assertFalse(z.enabled)
        assertFalse(z.statsAvailable)
    }

    @Test fun lightReadKeepsListsFromTheFullRead() {
        val prev = MemoryTuning.parseZswap(sample)
        val z = MemoryTuning.parseZswap(
            "##ZSWAP\nenabled=N\ncompressor=lz4\nzpool=zbud\nmax_pool_percent=25\n##ZSWAPSTAT\nstored_pages=0\npool_total_size=0",
            prev
        )
        assertFalse(z.enabled)
        assertEquals(25, z.maxPoolPercent)
        assertEquals(prev.compressors, z.compressors)
        assertEquals(prev.zpools, z.zpools)
        assertEquals(prev.kernel, z.kernel)
        assertNull(z.ratio)
    }

    @Test fun readScriptsAskForEverything() {
        val full = MemoryTuning.READ_SCRIPT
        assertTrue(full.contains("##ZSWAP"))
        assertTrue(full.contains("##ZSWAPSTAT"))
        assertTrue(full.contains("##ZCOMP"))
        assertTrue(full.contains("##ZPOOLS"))
        assertTrue(full.contains("##ZKERNEL"))
        assertTrue(full.contains("##MEMINFO"))
        assertTrue(full.contains("\${f##*/}"))
        val light = MemoryTuning.ZSWAP_READ_SCRIPT
        assertTrue(light.contains("/sys/module/zswap/parameters"))
        assertTrue(light.contains("/sys/kernel/debug/zswap"))
        assertFalse(light.contains("##ZCOMP"))
    }

    @Test fun scriptWritesPoolAndCompressorFirstAndSwitchLast() {
        val sc = MemoryTuning.zswapScript(ZswapSetup(true, "lz4", "zbud", 25, 85, true, null))!!
        val zpool = sc.indexOf("echo zbud > \$P/zpool")
        val comp = sc.indexOf("echo lz4 > \$P/compressor")
        val max = sc.indexOf("echo 25 > \$P/max_pool_percent")
        val acc = sc.indexOf("echo 85 > \$P/accept_threshold_percent")
        val same = sc.indexOf("echo Y > \$P/same_filled_pages_enabled")
        val on = sc.indexOf("echo Y > \$P/enabled")
        assertTrue(zpool in 0 until comp)
        assertTrue(comp < max && max < acc && acc < same && same < on)
        assertFalse(sc.contains("non_same_filled_pages_enabled"))
        assertTrue(sc.contains("exit ${MemoryTuning.ZSWAP_MISSING_EXIT}"))
        assertTrue(sc.contains("exit ${MemoryTuning.ZSWAP_FAIL_EXIT}"))
    }

    @Test fun scriptClampsValuesAndCanSwitchOff() {
        val sc = MemoryTuning.zswapScript(ZswapSetup(false, "", "", 500, 0, null, true))!!
        assertTrue(sc.contains("echo 90 > \$P/max_pool_percent"))
        assertTrue(sc.contains("echo 1 > \$P/accept_threshold_percent"))
        assertTrue(sc.contains("echo N > \$P/enabled"))
        assertTrue(sc.contains("echo Y > \$P/non_same_filled_pages_enabled"))
        assertFalse(sc.contains("/compressor"))
        assertFalse(sc.contains("/zpool"))
    }

    @Test fun scriptRejectsUnsafeNames() {
        assertNull(MemoryTuning.zswapScript(ZswapSetup(compressor = "lz4; rm -rf /")))
        assertNull(MemoryTuning.zswapScript(ZswapSetup(zpool = "zbud && reboot")))
        assertNull(MemoryTuning.zswapScript(ZswapSetup(compressor = "../x")))
    }

    @Test fun presetsUseOnlyWhatTheKernelHas() {
        val info = ZswapInfo(
            present = true, compressor = "lzo", zpool = "zbud", sameFilled = true,
            compressors = listOf("lzo", "lz4", "zstd"), zpools = listOf("zbud")
        )
        val fast = MemoryTuning.zswapPreset(ZswapPreset.FAST, info)
        assertEquals("lz4", fast.compressor)
        assertEquals("zbud", fast.zpool)
        assertEquals(12, fast.maxPoolPercent)
        assertEquals(95, fast.acceptThresholdPercent)
        assertEquals(true, fast.sameFilled)
        assertNull(fast.nonSameFilled)
        val bal = MemoryTuning.zswapPreset(ZswapPreset.BALANCED, info)
        assertEquals("lz4", bal.compressor) // lzo-rle is not offered here
        assertEquals(20, bal.maxPoolPercent)
        val dense = MemoryTuning.zswapPreset(ZswapPreset.DENSE, info)
        assertEquals("zstd", dense.compressor)
        assertEquals("zbud", dense.zpool)
        assertEquals(30, dense.maxPoolPercent)
        assertEquals(85, dense.acceptThresholdPercent)
        val withZ3 = MemoryTuning.zswapPreset(ZswapPreset.DENSE, info.copy(zpools = listOf("zbud", "z3fold")))
        assertEquals("z3fold", withZ3.zpool)
    }

    @Test fun sysfsStatsAndWritebackAreRead() {
        val z = MemoryTuning.parseZswap("##ZSWAP\nenabled=Y\nwriteback=N\nstat_pool_bytes=4096\nstat_stored_pages=3\n##ZSWAPSTAT")
        assertEquals(false, z.writeback)
        assertTrue(z.statsAvailable)
        assertEquals(4096L, z.poolBytes)
        assertEquals(3L, z.storedPages)
    }

    @Test fun writebackIsWrittenOnlyWhenChosen() {
        assertFalse(MemoryTuning.zswapScript(ZswapSetup())!!.contains("writeback"))
        val sc = MemoryTuning.zswapScript(ZswapSetup(writeback = false))!!
        assertTrue(sc.contains("echo N > \$P/writeback"))
    }

    @Test fun presetFallsBackToCurrentValues() {
        val info = ZswapInfo(present = true, compressor = "weird", zpool = "odd")
        val s = MemoryTuning.zswapPreset(ZswapPreset.FAST, info)
        assertEquals("weird", s.compressor)
        assertEquals("odd", s.zpool)
    }

    @Test fun bootScriptAppliesZswapFirstInItsOwnSubshell() {
        val setup = MemSetup(zramMb = 2048, zramAlg = "lz4", zswap = ZswapSetup(true, "lz4", "zbud", 20, 90, true, null))
        assertFalse(setup.isEmpty)
        val sc = MemoryTuning.bootScript(setup)!!
        assertTrue(sc.startsWith("(\n"))
        assertTrue(sc.indexOf("\$P/compressor") < sc.indexOf("swapoff"))
        assertTrue(sc.indexOf(")\n") < sc.indexOf("swapoff"))
    }

    @Test fun zswapOnlySetupIsNotEmptyAndBadZswapFailsTheWholeScript() {
        assertFalse(MemSetup(zswap = ZswapSetup()).isEmpty)
        assertNotNull(MemoryTuning.bootScript(MemSetup(zswap = ZswapSetup())))
        assertTrue(MemSetup().isEmpty)
    }
}
