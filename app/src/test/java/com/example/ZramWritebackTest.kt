package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.governor.MemSetup
import com.example.governor.MemSnapshot
import com.example.governor.MemoryTuning
import com.example.governor.SwapPriorityMode
import com.example.governor.ZramWbSetup
import com.example.service.MemoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class ZramWritebackTest {
    private val zramSys = "/sys/block/zram0"

    @Test fun setupDefaultsAndNonEmpty() {
        val s = ZramWbSetup()
        assertTrue(s.enabled)
        assertEquals(MemoryTuning.DEFAULT_WB_FILE, s.path)
        assertEquals(2048, s.sizeMb)
        assertEquals(85, s.thresholdPct)
        assertEquals(5, s.intervalMin)
        assertEquals(256, s.passLimitMb)
        assertFalse(MemSetup(zwb = s).isEmpty)
        assertTrue(MemSetup().isEmpty)
    }

    @Test fun writebackScriptRejectsBadPathAlgAndSize() {
        assertNull(MemoryTuning.zramWritebackScript(2048, "lz4", 5, ZramWbSetup(path = "/system/wb.img")))
        assertNull(MemoryTuning.zramWritebackScript(2048, "lz4", 5, ZramWbSetup(path = "/sdcard/wb.img")))
        assertNull(MemoryTuning.zramWritebackScript(2048, "lz4", 5, ZramWbSetup(path = "/data/x; reboot")))
        assertNull(MemoryTuning.zramWritebackScript(2048, "lz4", 5, ZramWbSetup(path = "/data/../data/x")))
        assertNull(MemoryTuning.zramWritebackScript(2048, "lz4; rm -rf /", 5, ZramWbSetup()))
        assertNull(MemoryTuning.zramWritebackScript(2048, "lz4", 5, ZramWbSetup(sizeMb = 8)))
        assertNotNull(MemoryTuning.zramWritebackScript(2048, "lz4", 5, ZramWbSetup()))
    }

    @Test fun resetThenBackingDevThenDiskSizeInOrder() {
        val sc = MemoryTuning.zramWritebackScript(2048, "lz4", 5, ZramWbSetup())!!
        val reset = sc.indexOf("echo 1 > $zramSys/reset")
        val attach = sc.indexOf("echo \"\$L\" > $zramSys/backing_dev")
        val disk = sc.indexOf("echo ${2048L * 1024L * 1024L} > $zramSys/disksize || exit 12")
        assertTrue(reset >= 0)
        assertTrue(attach > reset)
        assertTrue(disk > attach)
        assertTrue(sc.contains("fb() {"))
        assertTrue(sc.contains("fb 61"))
        assertTrue(sc.contains("fb 62"))
        assertTrue(sc.contains("fb 63"))
        assertTrue(sc.contains("fb 64"))
        assertTrue(sc.contains("backing_dev"))
    }

    @Test fun zeroSizeOnlyResetsZram() {
        val sc = MemoryTuning.zramWritebackScript(0, "lz4", 5, ZramWbSetup())!!
        assertTrue(sc.contains("swapoff /dev/block/zram0"))
        assertTrue(sc.contains("echo 1 > $zramSys/reset"))
        assertFalse(sc.contains("backing_dev"))
        assertFalse(sc.contains("disksize"))
    }

    @Test fun tickScriptMarksIdleAndWritesBack() {
        val tick = MemoryTuning.zramWritebackTickScript(256)
        assertTrue(tick.startsWith("(\n"))
        assertTrue(tick.trimEnd().endsWith(")"))
        assertTrue(tick.contains("echo 1 > $zramSys/writeback_limit_enable"))
        assertTrue(tick.contains("echo ${256L * 256L} > $zramSys/writeback_limit"))
        assertTrue(tick.contains("echo idle > $zramSys/writeback"))
        assertTrue(tick.contains("echo all > $zramSys/idle"))
        assertTrue(tick.indexOf("echo idle >") < tick.indexOf("echo all >"))
        // Smallest pass clamps to 1 MB = 256 blocks.
        assertTrue(MemoryTuning.zramWritebackTickScript(0).contains("echo 256 > $zramSys/writeback_limit"))
    }

    @Test fun thresholdEdgesAndMissingZram() {
        assertTrue(MemoryTuning.shouldWriteback(85, 100, 85))
        assertFalse(MemoryTuning.shouldWriteback(84, 100, 85))
        assertFalse(MemoryTuning.shouldWriteback(100, 0, 85))
        assertTrue(MemoryTuning.shouldWriteback(100, 100, 150))
        assertTrue(MemoryTuning.shouldWriteback(1, 100, 0))
        val snap = MemoryTuning.parse(
            "##SWAPS\nFilename Type Size Used Priority\n/dev/block/zram0 partition 1000 850 5"
        )
        assertTrue(MemoryTuning.shouldWriteback(snap, 85))
        assertFalse(MemoryTuning.shouldWriteback(snap, 86))
        assertFalse(MemoryTuning.shouldWriteback(MemSnapshot(), 50))
    }

    @Test fun bootScriptUsesWritebackOnlyWhenEnabledAndZramOn() {
        val on = MemoryTuning.bootScript(MemSetup(zramMb = 2048, zramAlg = "lz4", zwb = ZramWbSetup(enabled = true)))!!
        assertTrue(on.contains("backing_dev"))
        assertTrue(on.contains("disksize"))
        val off = MemoryTuning.bootScript(MemSetup(zramMb = 2048, zramAlg = "lz4", zwb = ZramWbSetup(enabled = false)))!!
        assertFalse(off.contains("backing_dev"))
        assertEquals(
            MemoryTuning.zramScript(2048, "lz4", SwapPriorityMode.ZRAM_FIRST.zramPrio)!! + "\n",
            off
        )
        val zero = MemoryTuning.bootScript(MemSetup(zramMb = 0, zramAlg = "lz4", zwb = ZramWbSetup(enabled = true)))!!
        assertFalse(zero.contains("backing_dev"))
        assertFalse(zero.contains("disksize"))
    }

    @Test fun plainZramScriptHasNoWritebackStep() {
        val sc = MemoryTuning.zramScript(2048, "zstd", 5)!!
        assertFalse(sc.contains("backing_dev"))
        assertFalse(sc.contains("writeback"))
        assertTrue(sc.indexOf("reset") < sc.indexOf("disksize"))
    }

    @Test fun zwbEnabledWithInvalidSetupFailsBootScript() {
        assertNull(MemoryTuning.bootScript(MemSetup(zramMb = 2048, zramAlg = "lz4", zwb = ZramWbSetup(path = "/etc/wb"))))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ZramWritebackStoreTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Context>()

    @Before fun clearPrefs() {
        ctx.getSharedPreferences("coregovernor_memory", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun zwbSetupRoundTripAndClear() {
        assertNull(MemoryStore.zwb(ctx))
        val setup = ZramWbSetup(
            enabled = true, path = "/data/cg_zram_wb.img", sizeMb = 1024,
            thresholdPct = 80, intervalMin = 10, passLimitMb = 128
        )
        MemoryStore.saveZwb(ctx, setup)
        assertEquals(setup, MemoryStore.zwb(ctx))
        assertNotNull(MemoryStore.load(ctx).zwb)
        MemoryStore.clearZwb(ctx)
        assertNull(MemoryStore.zwb(ctx))
    }

    @Test fun lifetimeAddsDeltasAndKeepsCountingAcrossCounterReset() {
        assertEquals(100L, MemoryStore.noteBdWrites(ctx, 100))
        assertEquals(250L, MemoryStore.noteBdWrites(ctx, 250))
        // Counter reset by a zram rebuild: nothing negative is added, and new writes count from zero.
        assertEquals(250L, MemoryStore.noteBdWrites(ctx, 0))
        assertEquals(270L, MemoryStore.noteBdWrites(ctx, 20))
        assertEquals(270L, MemoryStore.lifetimeWrittenBytes(ctx))
        // A repeated zero sample adds nothing and never subtracts.
        assertEquals(270L, MemoryStore.noteBdWrites(ctx, 0))
        assertEquals(270L, MemoryStore.lifetimeWrittenBytes(ctx))
    }

    @Test fun resetLifetimeDoesNotRecountCurrentCounter() {
        assertEquals(300L, MemoryStore.noteBdWrites(ctx, 300))
        MemoryStore.resetLifetime(ctx)
        assertEquals(0L, MemoryStore.lifetimeWrittenBytes(ctx))
        assertEquals(0L, MemoryStore.noteBdWrites(ctx, 300))
        assertEquals(5L, MemoryStore.noteBdWrites(ctx, 305))
    }
}
