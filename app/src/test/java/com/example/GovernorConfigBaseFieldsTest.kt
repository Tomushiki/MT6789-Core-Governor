package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.data.ConfigStorage
import com.example.governor.BaseGovernorPolicy
import com.example.governor.GpuGovernorPolicy
import com.example.model.GpuSpec
import com.example.model.GovernorConfig
import com.example.model.HardwareSpec
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GovernorConfigBaseFieldsTest {
    @Test
    fun newConfigDefaultsToAuto() {
        val cfg = GovernorConfig()
        assertEquals("auto", cfg.cpuBaseGovernor)
        assertEquals("auto", cfg.gpuBaseGovernor)
    }

    @Test
    fun oldConfigWithoutBaseGovernorFieldsLoadsAuto() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val f = File(ctx.filesDir, "core_governor_config.json")
        try {
            f.writeText("""{"pollIntervalMs": 150, "adaptivePollingEnabled": true}""")
            val cfg = ConfigStorage(ctx).loadConfig()
            assertEquals("auto", cfg.cpuBaseGovernor)
            assertEquals("auto", cfg.gpuBaseGovernor)
        } finally {
            f.delete()
        }
    }

    @Test
    fun exportImportRoundTripsBaseGovernorChoices() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val tmp = File(ctx.cacheDir, "base_gov_export_test.json")
        try {
            val storage = ConfigStorage(ctx)
            val cfg = GovernorConfig(cpuBaseGovernor = "schedutil", gpuBaseGovernor = "simple_ondemand")
            val ok = storage.exportToUri(Uri.fromFile(tmp), cfg, emptyList())
            assertEquals(true, ok)
            val imported = storage.importFromUri(Uri.fromFile(tmp))
            assertEquals("schedutil", imported?.first?.cpuBaseGovernor)
            assertEquals("simple_ondemand", imported?.first?.gpuBaseGovernor)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun hardwareSanitizeRejectsUnavailableChoicesButKeepsValidOnes() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val hw = HardwareSpec(
            cpuPolicies = listOf(
                com.example.model.CpuPolicySpec(
                    policyId = 0, name = "policy0", path = "/sys/devices/system/cpu/cpufreq/policy0",
                    relatedCpus = listOf(0), availableFreqsKhz = listOf(1_000_000L),
                    origGovernor = "schedutil", origMinFreqKhz = 1_000_000L, origMaxFreqKhz = 1_000_000L,
                    availableGovernors = listOf("performance", "schedutil", "powersave")
                )
            ),
            gpu = GpuSpec(availableGovernors = listOf("performance", "simple_ondemand", "powersave"))
        )
        val storage = ConfigStorage(ctx)
        val bad = storage.populateDefaultsForHardware(
            GovernorConfig(cpuBaseGovernor = "made_up", gpuBaseGovernor = "userspace"), hw
        )
        assertEquals(BaseGovernorPolicy.AUTO, bad.cpuBaseGovernor)
        assertEquals(GpuGovernorPolicy.AUTO, bad.gpuBaseGovernor)
        val good = storage.populateDefaultsForHardware(
            GovernorConfig(cpuBaseGovernor = "schedutil", gpuBaseGovernor = "simple_ondemand"), hw
        )
        assertEquals("schedutil", good.cpuBaseGovernor)
        assertEquals("simple_ondemand", good.gpuBaseGovernor)
    }

    @Test
    fun mtkGpuStatusRequiresRealOppIndexAndNeverFabricates() {
        // Exact MTK line from the device status node.
        val mtk = "[GPU-OPP]      Index: 7, Freq: 550000, Volt: 72500, Vsram: 80000"
        val opps = listOf(
            com.example.model.GpuOpp(oppIndex = 5, freqKhz = 550_000L),
            com.example.model.GpuOpp(oppIndex = 7, freqKhz = 550_000L)
        )
        val parsed = com.example.governor.SysfsParsers.parseGpufreqStatus(mtk, opps)
        assertEquals(7, parsed.oppIndex)
        assertEquals(550_000L, parsed.freqKhz)
        // A status line without any OPP index must not invent one from frequency.
        val noIndex = com.example.governor.SysfsParsers.parseGpufreqStatus(
            "[GPUFREQ-STATUS] Freq: 550000 KHz, loading: 40%", opps
        )
        assertEquals(null, noIndex.oppIndex)
        assertEquals(550_000L, noIndex.freqKhz)
    }
}
