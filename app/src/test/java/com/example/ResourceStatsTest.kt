package com.example

import com.example.governor.ResourceStats
import org.junit.Assert.assertEquals
import org.junit.Test

class ResourceStatsTest {
    private fun dump(user: Int, idle: Int, sectors: Int, rx: Int) = """
        cpu  $user 0 0 $idle 0 0 0 0 0 0
           8       0 sda 1 0 $sectors 0 1 0 $sectors 0 0 0 0
           8       1 sda1 1 0 999999 0 1 0 999999 0 0 0 0
        wlan0: $rx 0 0 0 0 0 0 0 500 0 0 0 0 0 0 0
         tun0: 999999 0 0 0 0 0 0 0 999999 0 0 0 0 0 0 0
    """.trimIndent()

    @Test
    fun ratesIgnorePartitionsAndTunnels() {
        val r = ResourceStats.rates(
            ResourceStats.parse(dump(100, 100, 0, 0))!!,
            ResourceStats.parse(dump(175, 125, 2048, 4096))!!, 2000L
        )
        assertEquals(75f, r.cpuPct, 0.01f)
        assertEquals(524288f, r.readBps, 0.01f)
        assertEquals(524288f, r.writeBps, 0.01f)
        assertEquals(2048f, r.rxBps, 0.01f)
        assertEquals(0f, r.txBps, 0.01f)
    }

    @Test
    fun parsesTopologyClustersAndFrequencies() {
        val out = """
            ===TOPO===
            /sys/devices/system/cpu/cpufreq/policy0/related_cpus:0 1 2 3 4 5
            /sys/devices/system/cpu/cpufreq/policy0/scaling_cur_freq:1500000
            /sys/devices/system/cpu/cpufreq/policy0/cpuinfo_max_freq:2000000
            /sys/devices/system/cpu/cpufreq/policy6/related_cpus:6 7
            /sys/devices/system/cpu/cpufreq/policy6/scaling_cur_freq:2200000
            /sys/devices/system/cpu/cpufreq/policy6/cpuinfo_max_freq:2200000
        """.trimIndent()
        val t = ResourceStats.parseTopology(out)
        assertEquals(2, t.size)
        val little = t.first { it.policyId == 0 }
        assertEquals(listOf(0, 1, 2, 3, 4, 5), little.coreIds)
        assertEquals(1500000L, little.curKhz)
        assertEquals(2000000L, little.maxKhz)
        assertEquals(listOf(6, 7), t.first { it.policyId == 6 }.coreIds)
    }

    @Test
    fun parsesGpuLoadAndHzFrequency() {
        val ged = ResourceStats.parseGpu("/sys/kernel/ged/hal/gpu_utilization:42\n")
        assertEquals(42f, ged?.loadPct ?: 0f, 0.01f)
        val kgsl = ResourceStats.parseGpu(
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage:37 0\n" +
                "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq:800000000\n" +
                "/sys/class/kgsl/kgsl-3d0/devfreq/max_freq:1200000000\n"
        )
        assertEquals(37f, kgsl?.loadPct ?: 0f, 0.01f)
        // devfreq cur_freq/max_freq are Hz and are normalised to kHz.
        assertEquals(800000L, kgsl?.freqKhz)
        assertEquals(1200000L, kgsl?.maxFreqKhz)
    }

    @Test
    fun mtkGpufreqStatusOverridesDevfreqClockAndMarksSection() {
        val mtk = ResourceStats.parseGpu(
            "===GPU===\n" +
                "/sys/class/devfreq/gpufreq/mali/load:12\n" +
                "/sys/class/devfreq/gpufreq/mali/cur_freq:800000000\n" +
                "===GPUFREQ===\n" +
                "[GPU-OPP]      Index: 7, Freq: 550000, Volt: 72500, Vsram: 80000\n" +
                "===MEM===\n" +
                "MemTotal: 8000000 kB\n"
        )
        assertEquals(12f, mtk?.loadPct ?: 0f, 0.01f)
        // Actual MTK OPP clock wins over the devfreq estimate.
        assertEquals(550000L, mtk?.freqKhz)
    }

    @Test
    fun parsesSwapUsedAndTotalMb() {
        val out = "===MEM===\n" +
            "MemTotal: 8000000 kB\nMemFree: 1000000 kB\nMemAvailable: 2000000 kB\n" +
            "SwapTotal: 8388604 kB\nSwapFree: 4644848 kB\n"
        val swap = ResourceStats.parseSwap(out)
        assertEquals(8192f, swap?.totalMb ?: 0f, 1f)
        assertEquals((8388604L - 4644848L) / 1024f, swap?.usedMb ?: 0f, 1f)
    }

    @Test
    fun compactSpeedAndFreqLabels() {
        assertEquals("0", ResourceStats.speedCompact(0f))
        assertEquals("46K/s", ResourceStats.speedCompact(47_000f))
        assertEquals("1.4M/s", ResourceStats.speedCompact(1_500_000f))
        assertEquals("2.2G", ResourceStats.freqShort(2_200_000L))
        assertEquals("850M", ResourceStats.freqShort(850_000L))
        assertEquals("", ResourceStats.freqLabel(0L))
    }
}
