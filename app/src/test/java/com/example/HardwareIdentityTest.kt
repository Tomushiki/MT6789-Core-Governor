package com.example

import com.example.governor.HardwareIdentityResolver
import com.example.governor.HardwareProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareIdentityTest {

    @Test
    fun mt6789MatchesChipsetList() {
        val hw = HardwareIdentityResolver.resolve(
            HardwareProbe(),
            fallbackHardware = "mt6789",
            fallbackCores = 8
        )
        assertTrue(hw.matchedDb)
        assertEquals("MediaTek Helio G99 (MT6789)", hw.chipset)
        assertEquals("ARM Mali-G57 MC2", hw.gpu)
        assertEquals("LPDDR4X", hw.ramType)
        assertEquals("6 nm", hw.process)
        assertTrue(hw.cpu.contains("Cortex-A76"))
        assertTrue(hw.cpu.contains("8 cores"))
    }

    @Test
    fun qualcommAndCodenamesMatch() {
        val hw = HardwareIdentityResolver.resolve(
            HardwareProbe(mapOf("ro.board.platform" to "SM6375", "ro.soc.manufacturer" to "Qualcomm")),
            fallbackCores = 8
        )
        assertEquals("Qualcomm Snapdragon 695 5G (SM6375)", hw.chipset)
        assertEquals("Adreno 619", hw.gpu)
        assertEquals("LPDDR4X", hw.ramType)

        val kalama = HardwareIdentityResolver.resolve(HardwareProbe(mapOf("ro.board.platform" to "kalama")), fallbackCores = 8)
        assertTrue(kalama.chipset.contains("Snapdragon 8 Gen 2"))
        assertEquals("LPDDR5X", kalama.ramType)

        val lahai = HardwareIdentityResolver.resolve(HardwareProbe(mapOf("ro.board.platform" to "lahaina")), fallbackCores = 8)
        assertTrue(lahai.chipset.contains("Snapdragon 888"))
    }

    @Test
    fun samsungHuaweiAndTensorMatch() {
        val exy = HardwareIdentityResolver.resolve(HardwareProbe(mapOf("ro.board.platform" to "s5e8825")), fallbackCores = 8)
        assertEquals("Samsung Exynos 1280", exy.chipset)
        assertEquals("ARM Mali-G68 MP4", exy.gpu)

        val kirin = HardwareIdentityResolver.resolve(HardwareProbe(mapOf("ro.board.platform" to "hi6250")), fallbackCores = 8)
        assertEquals("HiSilicon Kirin 659", kirin.chipset)

        val tensor = HardwareIdentityResolver.resolve(HardwareProbe(mapOf("ro.board.platform" to "gs201")), fallbackCores = 8)
        assertEquals("Google Tensor G2", tensor.chipset)
        assertEquals("LPDDR5", tensor.ramType)
    }

    @Test
    fun parsesPropsDdrAndCpuinfoVariant() {
        val props = HardwareIdentityResolver.parseProps(
            "P:ro.board.platform=mt6789\nP:ro.soc.model=\nH:MT6789V/W\nnoise"
        )
        assertEquals("mt6789", props["ro.board.platform"])
        assertEquals("MT6789V/W", props["cpuinfo.hardware"])

        val hw = HardwareIdentityResolver.resolve(
            HardwareProbe(mapOf("cpuinfo.hardware" to "MT6789V/W")),
            fallbackCores = 8
        )
        assertTrue(hw.matchedDb)
        assertTrue(hw.chipset.contains("MT6789"))

        assertEquals("LPDDR5X", HardwareIdentityResolver.parseDdr("dram: LPDDR5X 8533"))
        assertEquals("LPDDR4X", HardwareIdentityResolver.parseDdr("kernel: LP4X 4266MHz"))
        assertEquals("LPDDR5", HardwareIdentityResolver.parseDdr("lp5 memory"))
        assertEquals(null, HardwareIdentityResolver.parseDdr("no memory info"))
    }

    @Test
    fun unknownSocFallsBackToProbeData() {
        val hw = HardwareIdentityResolver.resolve(
            HardwareProbe(
                props = mapOf("ro.board.platform" to "matrix9000", "ro.soc.manufacturer" to "Acme"),
                glRenderer = "Adreno (TM) 999",
                ddrHint = "LPDDR5"
            ),
            fallbackCores = 8
        )
        assertFalse(hw.matchedDb)
        assertEquals("Acme MATRIX9000", hw.chipset)
        assertEquals("Adreno (TM) 999", hw.gpu)
        assertEquals("LPDDR5", hw.ramType)
        assertEquals("8 cores", hw.cpu)
    }

    @Test
    fun exactQualcommVariantWinsOverBase() {
        val base = HardwareIdentityResolver.resolve(HardwareProbe(mapOf("ro.board.platform" to "sm7150")), fallbackCores = 8)
        assertTrue(base.chipset.contains("730"))
        val ac = HardwareIdentityResolver.resolve(HardwareProbe(mapOf("ro.board.platform" to "sm7150-ac")), fallbackCores = 8)
        assertTrue(ac.chipset.contains("732G"))
    }
}
