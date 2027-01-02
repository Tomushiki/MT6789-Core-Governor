/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.example.governor

/**
 * One entry of the built-in chipset list: the marketing SoC name plus the details the Resource
 * monitor shows for the hardware the governor is running on.
 *
 * @param id display identifier (MT6789, SM6375, Exynos 1380, Kirin 990, Tensor G2, ...)
 * @param name full marketing chipset name
 * @param gpu marketing GPU name
 * @param cpu CPU cluster layout with core counts and clock ceilings
 * @param cores total logical core count
 * @param ramType memory type supported / used by this SoC
 * @param processNm lithography, empty when not recorded
 */
data class ChipsetSpec(
    val id: String,
    val name: String,
    val gpu: String,
    val cpu: String,
    val cores: Int,
    val ramType: String,
    val processNm: String = ""
)

private fun chipsetRow(
    id: String,
    name: String,
    gpu: String,
    cpu: String,
    cores: Int,
    ram: String,
    node: String = "",
    vararg extraKeys: String
): Pair<List<String>, ChipsetSpec> {
    val spec = ChipsetSpec(id, name, gpu, cpu, cores, ram, node)
    return (listOf(id) + extraKeys).toList() to spec
}

/**
 * Offline chipset list used to identify the device from its SoC platform strings
 * (`ro.board.platform`, `ro.soc.model`, `Build.SOC_MODEL`, `Build.HARDWARE`, /proc/cpuinfo
 * Hardware, and Qualcomm/MediaTek codenames). Pure Kotlin, no Android dependency.
 */
object ChipsetDatabase {

    private val TOKEN_SPLIT = Regex("[^A-Za-z0-9]+")
    private val NON_ALNUM = Regex("[^a-z0-9]")

    private val rows: List<Pair<List<String>, ChipsetSpec>> = listOf(
        // ---------------- MediaTek ----------------
        chipsetRow("MT6580", "MediaTek MT6580", "ARM Mali-400 MP1", "4× Cortex-A7 @ 1.3 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("MT6592", "MediaTek MT6592", "ARM Mali-450 MP4", "8× Cortex-A7 @ 1.7 GHz", 8, "LPDDR3", "28 nm"),
        chipsetRow("MT6735", "MediaTek MT6735", "ARM Mali-T720 MP2", "4× Cortex-A53 @ 1.3 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("MT6737", "MediaTek MT6737", "ARM Mali-T720 MP1", "4× Cortex-A53 @ 1.3 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("MT6739", "MediaTek MT6739", "PowerVR GE8100", "4× Cortex-A53 @ 1.5 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("MT6750", "MediaTek MT6750", "ARM Mali-T860 MP2", "4× Cortex-A53 @ 1.5 GHz + 4× Cortex-A53 @ 1.0 GHz", 8, "LPDDR3", "28 nm"),
        chipsetRow("MT6753", "MediaTek MT6753", "ARM Mali-T720 MP3", "8× Cortex-A53 @ 1.3 GHz", 8, "LPDDR3", "28 nm"),
        chipsetRow("MT6755", "MediaTek Helio P10", "ARM Mali-T860 MP2", "4× Cortex-A53 @ 2.0 GHz + 4× Cortex-A53 @ 1.2 GHz", 8, "LPDDR3", "28 nm", "mt6755m"),
        chipsetRow("MT6757", "MediaTek Helio P20/P25", "ARM Mali-T880 MP2", "4× Cortex-A53 @ 2.3 GHz + 4× Cortex-A53 @ 1.6 GHz", 8, "LPDDR4X", "16 nm", "mt6757cd"),
        chipsetRow("MT6761", "MediaTek Helio A22", "PowerVR GE8300", "4× Cortex-A53 @ 2.0 GHz", 4, "LPDDR4X", "12 nm", "mt6761v"),
        chipsetRow("MT6762", "MediaTek Helio P22", "PowerVR GE8320", "8× Cortex-A53 @ 2.0 GHz", 8, "LPDDR4X", "12 nm", "mt6762m"),
        chipsetRow("MT6763", "MediaTek Helio P23", "ARM Mali-G71 MP2", "4× Cortex-A53 @ 2.3 GHz + 4× Cortex-A53 @ 1.65 GHz", 8, "LPDDR4X", "16 nm", "mt6763t"),
        chipsetRow("MT6765", "MediaTek Helio P35", "PowerVR GE8320", "8× Cortex-A53 @ 2.3 GHz", 8, "LPDDR4X", "12 nm", "mt6765v"),
        chipsetRow("MT6768", "MediaTek Helio P65", "ARM Mali-G52 MC2", "2× Cortex-A75 @ 2.0 GHz + 6× Cortex-A55 @ 1.7 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT6769", "MediaTek Helio G80", "ARM Mali-G52 MC2", "2× Cortex-A75 @ 2.0 GHz + 6× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT6769V", "MediaTek Helio G70", "ARM Mali-G52 MC2", "2× Cortex-A75 @ 2.0 GHz + 6× Cortex-A55 @ 1.7 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT6769T", "MediaTek Helio G80", "ARM Mali-G52 MC2", "2× Cortex-A75 @ 2.0 GHz + 6× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT6769Z", "MediaTek Helio G85", "ARM Mali-G52 MC2", "2× Cortex-A75 @ 2.0 GHz + 6× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT6769H", "MediaTek Helio G88", "ARM Mali-G52 MC2", "2× Cortex-A75 @ 2.0 GHz + 6× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT6771", "MediaTek Helio P60/P70", "ARM Mali-G72 MP3", "4× Cortex-A73 @ 2.0 GHz + 4× Cortex-A53 @ 2.0 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT6779", "MediaTek Helio P90", "PowerVR GM9446", "2× Cortex-A75 @ 2.2 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT6781", "MediaTek Helio G96", "ARM Mali-G57 MC2", "2× Cortex-A76 @ 2.05 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT6785", "MediaTek Helio G90/G90T", "ARM Mali-G76 MC4", "2× Cortex-A76 @ 2.0 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT6789", "MediaTek Helio G99", "ARM Mali-G57 MC2", "2× Cortex-A76 @ 2.2 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "6 nm"),
        chipsetRow("MT6797", "MediaTek Helio X20/X25", "ARM Mali-T880 MP4", "2× Cortex-A72 @ 2.3 GHz + 4× Cortex-A72 @ 2.0 GHz + 4× Cortex-A53 @ 1.4 GHz", 10, "LPDDR3", "20 nm"),
        chipsetRow("MT6799", "MediaTek Helio X30", "PowerVR 7XTP-MT4", "2× Cortex-A73 @ 2.6 GHz + 4× Cortex-A53 @ 2.2 GHz + 4× Cortex-A35 @ 1.9 GHz", 10, "LPDDR4X", "10 nm"),
        chipsetRow("MT6833", "MediaTek Dimensity 700", "ARM Mali-G57 MC2", "2× Cortex-A76 @ 2.2 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("MT6835", "MediaTek Dimensity 6100+", "ARM Mali-G57 MC2", "2× Cortex-A76 @ 2.2 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "6 nm"),
        chipsetRow("MT6853", "MediaTek Dimensity 720", "ARM Mali-G57 MC3", "2× Cortex-A76 @ 2.0 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("MT6853T", "MediaTek Dimensity 800U", "ARM Mali-G57 MC3", "2× Cortex-A76 @ 2.4 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("MT6873", "MediaTek Dimensity 800", "ARM Mali-G57 MC4", "4× Cortex-A76 @ 2.0 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("MT6875", "MediaTek Dimensity 820", "ARM Mali-G57 MC5", "4× Cortex-A76 @ 2.6 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("MT6877", "MediaTek Dimensity 900", "ARM Mali-G68 MC4", "2× Cortex-A78 @ 2.4 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X / LPDDR5", "6 nm"),
        chipsetRow("MT6879", "MediaTek Dimensity 930", "ARM Mali-G68 MC4", "2× Cortex-A78 @ 2.2 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X / LPDDR5", "6 nm"),
        chipsetRow("MT6885", "MediaTek Dimensity 1000", "ARM Mali-G77 MC9", "4× Cortex-A77 @ 2.0 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("MT6889", "MediaTek Dimensity 1000+", "ARM Mali-G77 MC9", "4× Cortex-A77 @ 2.6 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("MT6891", "MediaTek Dimensity 1100", "ARM Mali-G77 MC9", "4× Cortex-A78 @ 2.6 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "6 nm"),
        chipsetRow("MT6893", "MediaTek Dimensity 1200", "ARM Mali-G77 MC9", "1× Cortex-A78 @ 3.0 GHz + 3× Cortex-A78 @ 2.6 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "6 nm"),
        chipsetRow("MT6893Z", "MediaTek Dimensity 1300", "ARM Mali-G77 MC9", "1× Cortex-A78 @ 3.0 GHz + 3× Cortex-A78 @ 2.6 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "6 nm"),
        chipsetRow("MT6895", "MediaTek Dimensity 8100", "ARM Mali-G610 MC6", "4× Cortex-A78 @ 2.85 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR5", "5 nm"),
        chipsetRow("MT6895Z", "MediaTek Dimensity 8200", "ARM Mali-G610 MC6", "4× Cortex-A78 @ 3.1 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR5", "4 nm"),
        chipsetRow("MT6897", "MediaTek Dimensity 8300", "ARM Mali-G615 MC6", "1× Cortex-A715 @ 3.35 GHz + 3× Cortex-A715 @ 3.0 GHz + 4× Cortex-A510 @ 2.2 GHz", 8, "LPDDR5X", "4 nm"),
        chipsetRow("MT6983", "MediaTek Dimensity 9000", "ARM Mali-G710 MC10", "1× Cortex-X2 @ 3.05 GHz + 3× Cortex-A710 @ 2.85 GHz + 4× Cortex-A510 @ 1.8 GHz", 8, "LPDDR5X", "4 nm"),
        chipsetRow("MT6985", "MediaTek Dimensity 9200", "ARM Immortalis-G715 MC11", "1× Cortex-X3 @ 3.05 GHz + 3× Cortex-A715 @ 2.85 GHz + 4× Cortex-A510 @ 1.8 GHz", 8, "LPDDR5X", "4 nm"),
        chipsetRow("MT6989", "MediaTek Dimensity 9300", "ARM Immortalis-G720 MC12", "1× Cortex-X4 @ 3.25 GHz + 3× Cortex-X4 @ 2.85 GHz + 4× Cortex-A720 @ 2.0 GHz", 8, "LPDDR5X", "4 nm"),
        chipsetRow("MT6991", "MediaTek Dimensity 9400", "ARM Immortalis-G925 MC12", "1× Cortex-X925 @ 3.62 GHz + 3× Cortex-X4 @ 3.3 GHz + 4× Cortex-A720 @ 2.4 GHz", 8, "LPDDR5X", "3 nm"),
        chipsetRow("MT8788", "MediaTek Helio P60/P70", "ARM Mali-G72 MP3", "4× Cortex-A73 @ 2.0 GHz + 4× Cortex-A53 @ 2.0 GHz", 8, "LPDDR4X", "12 nm", "mt8788v"),
        chipsetRow("MT8183", "MediaTek Helio P60T / Kompanio 500", "ARM Mali-G72 MP3", "4× Cortex-A73 @ 2.0 GHz + 4× Cortex-A53 @ 2.0 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("MT8163", "MediaTek MT8163", "ARM Mali-T720 MP2", "4× Cortex-A53 @ 1.5 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("MT8167", "MediaTek MT8167", "PowerVR GE8300", "4× Cortex-A53 @ 1.5 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("MT8168", "MediaTek MT8168", "ARM Mali-G52 MC1", "4× Cortex-A53 @ 2.0 GHz", 4, "LPDDR4X", "12 nm"),

        // ---------------- Qualcomm Snapdragon ----------------
        chipsetRow("MSM8909", "Qualcomm Snapdragon 210", "Adreno 304", "4× Cortex-A7 @ 1.1 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("MSM8916", "Qualcomm Snapdragon 410", "Adreno 306", "4× Cortex-A53 @ 1.2 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("MSM8917", "Qualcomm Snapdragon 425", "Adreno 308", "4× Cortex-A53 @ 1.4 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("MSM8920", "Qualcomm Snapdragon 427", "Adreno 308", "4× Cortex-A53 @ 1.4 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("MSM8937", "Qualcomm Snapdragon 430/435", "Adreno 505", "8× Cortex-A53 @ 1.4 GHz", 8, "LPDDR3", "28 nm"),
        chipsetRow("MSM8940", "Qualcomm Snapdragon 435", "Adreno 505", "8× Cortex-A53 @ 1.4 GHz", 8, "LPDDR3", "28 nm"),
        chipsetRow("MSM8953", "Qualcomm Snapdragon 625/626", "Adreno 506", "8× Cortex-A53 @ 2.0 GHz", 8, "LPDDR3", "14 nm"),
        chipsetRow("MSM8996", "Qualcomm Snapdragon 820", "Adreno 530", "2× Kryo Gold @ 2.15 GHz + 2× Kryo Silver @ 1.6 GHz", 4, "LPDDR4", "14 nm"),
        chipsetRow("MSM8998", "Qualcomm Snapdragon 835", "Adreno 540", "4× Kryo Gold @ 2.45 GHz + 4× Kryo Silver @ 1.9 GHz", 8, "LPDDR4X", "10 nm"),
        chipsetRow("SDM429", "Qualcomm Snapdragon 429", "Adreno 504", "4× Cortex-A53 @ 2.0 GHz", 4, "LPDDR3", "12 nm"),
        chipsetRow("SDM439", "Qualcomm Snapdragon 439", "Adreno 505", "8× Cortex-A53 @ 2.0 GHz", 8, "LPDDR3", "12 nm"),
        chipsetRow("SDM450", "Qualcomm Snapdragon 450", "Adreno 506", "8× Cortex-A53 @ 1.8 GHz", 8, "LPDDR3", "14 nm"),
        chipsetRow("SDM630", "Qualcomm Snapdragon 630", "Adreno 508", "4× Cortex-A73 @ 2.2 GHz + 4× Cortex-A53 @ 1.8 GHz", 8, "LPDDR4X", "14 nm"),
        chipsetRow("SDM632", "Qualcomm Snapdragon 632", "Adreno 506", "4× Cortex-A73 @ 1.8 GHz + 4× Cortex-A53 @ 1.8 GHz", 8, "LPDDR4X", "14 nm"),
        chipsetRow("SDM636", "Qualcomm Snapdragon 636", "Adreno 509", "4× Cortex-A73 @ 1.8 GHz + 4× Cortex-A53 @ 1.6 GHz", 8, "LPDDR4X", "14 nm"),
        chipsetRow("SDM660", "Qualcomm Snapdragon 660", "Adreno 512", "4× Cortex-A73 @ 2.2 GHz + 4× Cortex-A53 @ 1.84 GHz", 8, "LPDDR4X", "14 nm"),
        chipsetRow("SDM670", "Qualcomm Snapdragon 670", "Adreno 615", "2× Kryo 360 Gold @ 2.0 GHz + 6× Kryo 360 Silver @ 1.7 GHz", 8, "LPDDR4X", "10 nm"),
        chipsetRow("SDM675", "Qualcomm Snapdragon 675", "Adreno 612", "2× Kryo 460 Gold @ 2.0 GHz + 6× Kryo 460 Silver @ 1.7 GHz", 8, "LPDDR4X", "11 nm", "sm6150"),
        chipsetRow("SDM710", "Qualcomm Snapdragon 710", "Adreno 616", "2× Kryo 360 Gold @ 2.2 GHz + 6× Kryo 360 Silver @ 1.7 GHz", 8, "LPDDR4X", "10 nm"),
        chipsetRow("SDM712", "Qualcomm Snapdragon 712", "Adreno 616", "2× Kryo 360 Gold @ 2.3 GHz + 6× Kryo 360 Silver @ 1.7 GHz", 8, "LPDDR4X", "10 nm"),
        chipsetRow("SDM845", "Qualcomm Snapdragon 845", "Adreno 630", "4× Kryo 385 Gold @ 2.8 GHz + 4× Kryo 385 Silver @ 1.8 GHz", 8, "LPDDR4X", "10 nm"),
        chipsetRow("SM4250", "Qualcomm Snapdragon 460", "Adreno 610", "4× Kryo 240 Gold @ 1.8 GHz + 4× Kryo 240 Silver @ 1.8 GHz", 8, "LPDDR4X", "11 nm"),
        chipsetRow("SM4350", "Qualcomm Snapdragon 480", "Adreno 619", "2× Kryo 460 Gold @ 2.0 GHz + 6× Kryo 460 Silver @ 1.8 GHz", 8, "LPDDR4X", "8 nm"),
        chipsetRow("SM4450", "Qualcomm Snapdragon 4 Gen 2", "Adreno 613", "2× Cortex-A78 @ 2.2 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X / LPDDR5", "4 nm", "crow"),
        chipsetRow("SM6115", "Qualcomm Snapdragon 662", "Adreno 610", "4× Kryo 260 Gold @ 2.0 GHz + 4× Kryo 260 Silver @ 1.8 GHz", 8, "LPDDR4X", "11 nm", "bengal"),
        chipsetRow("SM6125", "Qualcomm Snapdragon 665", "Adreno 610", "4× Kryo 260 Gold @ 2.0 GHz + 4× Kryo 260 Silver @ 1.8 GHz", 8, "LPDDR4X", "11 nm"),
        chipsetRow("SM6225", "Qualcomm Snapdragon 680", "Adreno 610", "4× Kryo 265 Gold @ 2.4 GHz + 4× Kryo 265 Silver @ 1.9 GHz", 8, "LPDDR4X", "6 nm", "khaje", "sm6225-ad"),
        chipsetRow("SM6350", "Qualcomm Snapdragon 690", "Adreno 619L", "2× Kryo 560 Gold @ 2.0 GHz + 6× Kryo 560 Silver @ 1.7 GHz", 8, "LPDDR4X", "8 nm", "lito"),
        chipsetRow("SM6375", "Qualcomm Snapdragon 695 5G", "Adreno 619", "2× Kryo 660 Gold @ 2.2 GHz + 6× Kryo 660 Silver @ 1.7 GHz", 8, "LPDDR4X", "6 nm", "holi"),
        chipsetRow("SM6450", "Qualcomm Snapdragon 6 Gen 1", "Adreno 710", "4× Cortex-A78 @ 2.2 GHz + 4× Cortex-A55 @ 1.8 GHz", 8, "LPDDR5", "4 nm", "parrot"),
        chipsetRow("SM7125", "Qualcomm Snapdragon 720G", "Adreno 618", "2× Kryo 465 Gold @ 2.3 GHz + 6× Kryo 465 Silver @ 1.8 GHz", 8, "LPDDR4X", "8 nm"),
        chipsetRow("SM7150", "Qualcomm Snapdragon 730/730G", "Adreno 618", "2× Kryo 470 Gold @ 2.2 GHz + 6× Kryo 470 Silver @ 1.8 GHz", 8, "LPDDR4X", "8 nm"),
        chipsetRow("SM7150-AC", "Qualcomm Snapdragon 732G", "Adreno 618", "2× Kryo 470 Gold @ 2.3 GHz + 6× Kryo 470 Silver @ 1.8 GHz", 8, "LPDDR4X", "8 nm"),
        chipsetRow("SM7225", "Qualcomm Snapdragon 750G", "Adreno 619", "2× Kryo 570 Gold @ 2.2 GHz + 6× Kryo 570 Silver @ 1.8 GHz", 8, "LPDDR4X", "8 nm"),
        chipsetRow("SM7250", "Qualcomm Snapdragon 765G", "Adreno 620", "1× Kryo 475 Prime @ 2.4 GHz + 1× Kryo 475 Gold @ 2.2 GHz + 6× Kryo 475 Silver @ 1.8 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("SM7325", "Qualcomm Snapdragon 778G", "Adreno 642L", "4× Kryo 670 Gold @ 2.4 GHz + 4× Kryo 670 Silver @ 1.9 GHz", 8, "LPDDR5", "6 nm"),
        chipsetRow("SM7350", "Qualcomm Snapdragon 780G", "Adreno 642", "1× Kryo 670 Prime @ 2.4 GHz + 3× Kryo 670 Gold @ 2.2 GHz + 4× Kryo 670 Silver @ 1.9 GHz", 8, "LPDDR5", "5 nm"),
        chipsetRow("SM7450", "Qualcomm Snapdragon 7 Gen 1", "Adreno 644", "1× Cortex-A710 @ 2.4 GHz + 3× Cortex-A710 @ 2.36 GHz + 4× Cortex-A510 @ 1.8 GHz", 8, "LPDDR5", "4 nm", "tuna"),
        chipsetRow("SM7475", "Qualcomm Snapdragon 7+ Gen 2", "Adreno 725", "1× Cortex-X2 @ 2.91 GHz + 3× Cortex-A710 @ 2.49 GHz + 4× Cortex-A510 @ 1.8 GHz", 8, "LPDDR5", "4 nm"),
        chipsetRow("SM7550", "Qualcomm Snapdragon 7 Gen 3", "Adreno 720", "1× Cortex-A720 @ 2.63 GHz + 3× Cortex-A720 @ 2.4 GHz + 4× Cortex-A520 @ 1.8 GHz", 8, "LPDDR5", "4 nm"),
        chipsetRow("SM7635", "Qualcomm Snapdragon 7s Gen 3", "Adreno 810", "1× Cortex-A720 @ 2.5 GHz + 3× Cortex-A720 @ 2.4 GHz + 4× Cortex-A520 @ 1.8 GHz", 8, "LPDDR5", "4 nm"),
        chipsetRow("SM7675", "Qualcomm Snapdragon 7+ Gen 3", "Adreno 732", "1× Cortex-X4 @ 2.8 GHz + 4× Cortex-A720 @ 2.6 GHz + 3× Cortex-A520 @ 1.9 GHz", 8, "LPDDR5X", "4 nm"),
        chipsetRow("SM7750", "Qualcomm Snapdragon 7 Gen 4", "Adreno 722", "1× Cortex-A720 @ 2.8 GHz + 3× Cortex-A720 @ 2.6 GHz + 4× Cortex-A520 @ 1.9 GHz", 8, "LPDDR5X", "4 nm"),
        chipsetRow("SM8150", "Qualcomm Snapdragon 855/855+", "Adreno 640", "1× Kryo 485 Gold @ 2.84 GHz + 3× Kryo 485 Gold @ 2.42 GHz + 4× Kryo 485 Silver @ 1.8 GHz", 8, "LPDDR4X", "7 nm", "msmnile"),
        chipsetRow("SM8250", "Qualcomm Snapdragon 865/865+", "Adreno 650", "1× Kryo 585 Prime @ 2.84 GHz + 3× Kryo 585 Gold @ 2.42 GHz + 4× Kryo 585 Silver @ 1.8 GHz", 8, "LPDDR4X / LPDDR5", "7 nm", "kona"),
        chipsetRow("SM8250-AC", "Qualcomm Snapdragon 870", "Adreno 650", "1× Kryo 585 Prime @ 3.2 GHz + 3× Kryo 585 Gold @ 2.42 GHz + 4× Kryo 585 Silver @ 1.8 GHz", 8, "LPDDR5", "7 nm"),
        chipsetRow("SM8350", "Qualcomm Snapdragon 888/888+", "Adreno 660", "1× Cortex-X1 @ 2.84 GHz + 3× Cortex-A78 @ 2.4 GHz + 4× Cortex-A55 @ 1.8 GHz", 8, "LPDDR5", "5 nm", "lahaina"),
        chipsetRow("SM8450", "Qualcomm Snapdragon 8 Gen 1", "Adreno 730", "1× Cortex-X2 @ 3.0 GHz + 3× Cortex-A710 @ 2.5 GHz + 4× Cortex-A510 @ 1.8 GHz", 8, "LPDDR5", "4 nm", "taro"),
        chipsetRow("SM8475", "Qualcomm Snapdragon 8+ Gen 1", "Adreno 730", "1× Cortex-X2 @ 3.2 GHz + 3× Cortex-A710 @ 2.75 GHz + 4× Cortex-A510 @ 2.0 GHz", 8, "LPDDR5", "4 nm", "cape"),
        chipsetRow("SM8550", "Qualcomm Snapdragon 8 Gen 2", "Adreno 740", "1× Cortex-X3 @ 3.2 GHz + 4× Cortex-A715 @ 2.8 GHz + 3× Cortex-A510 @ 2.0 GHz", 8, "LPDDR5X", "4 nm", "kalama"),
        chipsetRow("SM8635", "Qualcomm Snapdragon 8s Gen 3", "Adreno 735", "1× Cortex-X4 @ 3.0 GHz + 4× Cortex-A720 @ 2.8 GHz + 3× Cortex-A520 @ 2.0 GHz", 8, "LPDDR5X", "4 nm"),
        chipsetRow("SM8650", "Qualcomm Snapdragon 8 Gen 3", "Adreno 750", "1× Cortex-X4 @ 3.3 GHz + 3× Cortex-A720 @ 3.15 GHz + 2× Cortex-A720 @ 2.96 GHz + 2× Cortex-A520 @ 2.27 GHz", 8, "LPDDR5X", "4 nm", "pineapple"),
        chipsetRow("SM8735", "Qualcomm Snapdragon 8s Gen 4", "Adreno 825", "1× Cortex-X4 @ 3.21 GHz + 3× Cortex-A720 @ 3.0 GHz + 2× Cortex-A720 @ 2.8 GHz + 2× Cortex-A520 @ 2.0 GHz", 8, "LPDDR5X", "4 nm"),
        chipsetRow("SM8750", "Qualcomm Snapdragon 8 Elite", "Adreno 830", "2× Oryon Prime @ 4.32 GHz + 6× Oryon Performance @ 3.53 GHz", 8, "LPDDR5X", "3 nm", "sun"),
        chipsetRow("SM8850", "Qualcomm Snapdragon 8 Elite Gen 5", "Adreno 840", "2× Oryon Prime @ 4.6 GHz + 6× Oryon Performance @ 3.62 GHz", 8, "LPDDR5X", "3 nm"),
        chipsetRow("QCM6490", "Qualcomm QCM6490", "Adreno 643", "1× Kryo 670 Prime @ 2.7 GHz + 3× Kryo 670 Gold @ 2.4 GHz + 4× Kryo 670 Silver @ 1.9 GHz", 8, "LPDDR5", "6 nm"),

        // ---------------- Samsung Exynos ----------------
        chipsetRow("Exynos 7885", "Samsung Exynos 7885", "ARM Mali-G71 MP2", "2× Cortex-A73 @ 2.2 GHz + 6× Cortex-A53 @ 1.6 GHz", 8, "LPDDR4X", "14 nm"),
        chipsetRow("Exynos 7904", "Samsung Exynos 7904", "ARM Mali-G71 MP2", "2× Cortex-A73 @ 1.8 GHz + 6× Cortex-A53 @ 1.6 GHz", 8, "LPDDR4X", "14 nm"),
        chipsetRow("Exynos 850", "Samsung Exynos 850", "ARM Mali-G52 MP1", "8× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "8 nm"),
        chipsetRow("Exynos 880", "Samsung Exynos 880", "ARM Mali-G76 MP5", "2× Cortex-A77 @ 2.0 GHz + 6× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "8 nm"),
        chipsetRow("Exynos 9610", "Samsung Exynos 9610", "ARM Mali-G72 MP3", "4× Cortex-A73 @ 2.3 GHz + 4× Cortex-A53 @ 1.6 GHz", 8, "LPDDR4X", "10 nm"),
        chipsetRow("Exynos 9611", "Samsung Exynos 9611", "ARM Mali-G72 MP3", "4× Cortex-A73 @ 2.3 GHz + 4× Cortex-A53 @ 1.7 GHz", 8, "LPDDR4X", "10 nm"),
        chipsetRow("Exynos 980", "Samsung Exynos 980", "ARM Mali-G76 MP5", "2× Cortex-A77 @ 2.2 GHz + 6× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "8 nm"),
        chipsetRow("Exynos 9810", "Samsung Exynos 9810", "ARM Mali-G72 MP18", "4× Exynos M3 @ 2.9 GHz + 4× Cortex-A55 @ 1.9 GHz", 8, "LPDDR4X", "10 nm"),
        chipsetRow("Exynos 9820", "Samsung Exynos 9820", "ARM Mali-G76 MP12", "2× Exynos M4 @ 2.73 GHz + 2× Cortex-A75 @ 2.3 GHz + 4× Cortex-A55 @ 1.9 GHz", 8, "LPDDR4X", "8 nm"),
        chipsetRow("Exynos 9825", "Samsung Exynos 9825", "ARM Mali-G76 MP12", "2× Exynos M4 @ 2.73 GHz + 2× Cortex-A75 @ 2.4 GHz + 4× Cortex-A55 @ 1.9 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("Exynos 990", "Samsung Exynos 990", "ARM Mali-G77 MP11", "2× Exynos M5 @ 2.73 GHz + 2× Cortex-A76 @ 2.5 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR5", "7 nm"),
        chipsetRow("Exynos 1280", "Samsung Exynos 1280", "ARM Mali-G68 MP4", "2× Cortex-A78 @ 2.4 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "5 nm", "s5e8825"),
        chipsetRow("Exynos 1330", "Samsung Exynos 1330", "ARM Mali-G68 MP2", "2× Cortex-A78 @ 2.4 GHz + 6× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "5 nm"),
        chipsetRow("Exynos 1380", "Samsung Exynos 1380", "ARM Mali-G68 MP5", "4× Cortex-A78 @ 2.4 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X / LPDDR5", "5 nm", "s5e8835"),
        chipsetRow("Exynos 1480", "Samsung Exynos 1480", "Xclipse 530", "4× Cortex-A78 @ 2.75 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X / LPDDR5", "4 nm"),
        chipsetRow("Exynos 1580", "Samsung Exynos 1580", "Xclipse 540", "1× Cortex-A720 @ 2.9 GHz + 3× Cortex-A720 @ 2.6 GHz + 4× Cortex-A520 @ 1.95 GHz", 8, "LPDDR5", "4 nm"),
        chipsetRow("Exynos 2100", "Samsung Exynos 2100", "ARM Mali-G78 MP14", "1× Cortex-X1 @ 2.9 GHz + 3× Cortex-A78 @ 2.8 GHz + 4× Cortex-A55 @ 2.2 GHz", 8, "LPDDR5", "5 nm"),
        chipsetRow("Exynos 2200", "Samsung Exynos 2200", "Xclipse 920", "1× Cortex-X2 @ 2.8 GHz + 3× Cortex-A710 @ 2.52 GHz + 4× Cortex-A510 @ 1.82 GHz", 8, "LPDDR5", "4 nm"),
        chipsetRow("Exynos 2400", "Samsung Exynos 2400", "Xclipse 940", "1× Cortex-X4 @ 3.2 GHz + 2× Cortex-A720 @ 2.9 GHz + 3× Cortex-A720 @ 2.6 GHz + 4× Cortex-A520 @ 1.95 GHz", 10, "LPDDR5X", "4 nm"),
        chipsetRow("Exynos 2500", "Samsung Exynos 2500", "Xclipse 950", "1× Cortex-X925 @ 3.3 GHz + 3× Cortex-A725 @ 2.75 GHz + 4× Cortex-A520 @ 1.8 GHz", 8, "LPDDR5X", "3 nm"),

        // ---------------- HiSilicon Kirin ----------------
        chipsetRow("Kirin 620", "HiSilicon Kirin 620", "ARM Mali-450 MP4", "8× Cortex-A53 @ 1.2 GHz", 8, "LPDDR3", "28 nm", "hi6220"),
        chipsetRow("Kirin 659", "HiSilicon Kirin 659", "ARM Mali-T830 MP2", "4× Cortex-A53 @ 2.36 GHz + 4× Cortex-A53 @ 1.7 GHz", 8, "LPDDR3", "16 nm", "hi6250"),
        chipsetRow("Kirin 710", "HiSilicon Kirin 710", "ARM Mali-G51 MP4", "4× Cortex-A73 @ 2.2 GHz + 4× Cortex-A53 @ 1.7 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("Kirin 710F", "HiSilicon Kirin 710F", "ARM Mali-G51 MP4", "4× Cortex-A73 @ 2.2 GHz + 4× Cortex-A53 @ 1.7 GHz", 8, "LPDDR4X", "12 nm", "kirin710f"),
        chipsetRow("Kirin 710A", "HiSilicon Kirin 710A", "ARM Mali-G51 MP4", "4× Cortex-A73 @ 2.0 GHz + 4× Cortex-A53 @ 1.7 GHz", 8, "LPDDR4X", "14 nm"),
        chipsetRow("Kirin 810", "HiSilicon Kirin 810", "ARM Mali-G52 MP6", "2× Cortex-A76 @ 2.27 GHz + 6× Cortex-A55 @ 1.88 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("Kirin 820", "HiSilicon Kirin 820", "ARM Mali-G57 MP6", "1× Cortex-A76 @ 2.36 GHz + 3× Cortex-A76 @ 2.22 GHz + 4× Cortex-A55 @ 1.84 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("Kirin 960", "HiSilicon Kirin 960", "ARM Mali-G71 MP8", "4× Cortex-A73 @ 2.4 GHz + 4× Cortex-A53 @ 1.8 GHz", 8, "LPDDR4", "16 nm", "hi3660"),
        chipsetRow("Kirin 970", "HiSilicon Kirin 970", "ARM Mali-G72 MP12", "4× Cortex-A73 @ 2.4 GHz + 4× Cortex-A53 @ 1.8 GHz", 8, "LPDDR4X", "10 nm"),
        chipsetRow("Kirin 980", "HiSilicon Kirin 980", "ARM Mali-G76 MP10", "2× Cortex-A76 @ 2.6 GHz + 2× Cortex-A76 @ 1.92 GHz + 4× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("Kirin 985", "HiSilicon Kirin 985", "ARM Mali-G77 MP8", "1× Cortex-A76 @ 2.58 GHz + 3× Cortex-A76 @ 2.4 GHz + 4× Cortex-A55 @ 1.84 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("Kirin 990", "HiSilicon Kirin 990", "ARM Mali-G76 MP16", "2× Cortex-A76 @ 2.86 GHz + 2× Cortex-A76 @ 2.36 GHz + 4× Cortex-A55 @ 1.95 GHz", 8, "LPDDR4X", "7 nm"),
        chipsetRow("Kirin 9000", "HiSilicon Kirin 9000", "ARM Mali-G78 MP24", "1× Cortex-A77 @ 3.13 GHz + 3× Cortex-A77 @ 2.54 GHz + 4× Cortex-A55 @ 2.05 GHz", 8, "LPDDR5", "5 nm"),
        chipsetRow("Kirin 9000E", "HiSilicon Kirin 9000E", "ARM Mali-G78 MP22", "1× Cortex-A77 @ 3.13 GHz + 3× Cortex-A77 @ 2.54 GHz + 4× Cortex-A55 @ 2.05 GHz", 8, "LPDDR5", "5 nm", "kirin9000e"),
        chipsetRow("Kirin 9000S", "HiSilicon Kirin 9000S", "Maleoon 910", "1× Taishan @ 2.62 GHz + 3× Taishan @ 2.15 GHz + 4× Cortex-A510 @ 1.53 GHz", 8, "LPDDR5", "7 nm", "kirin9000s"),

        // ---------------- Google Tensor ----------------
        chipsetRow("Tensor G1", "Google Tensor", "ARM Mali-G78 MP20", "2× Cortex-X1 @ 2.8 GHz + 2× Cortex-A78 @ 2.25 GHz + 4× Cortex-A55 @ 1.8 GHz", 8, "LPDDR5", "5 nm", "tensor"),
        chipsetRow("Tensor G2", "Google Tensor G2", "ARM Mali-G710 MP7", "2× Cortex-X1 @ 2.85 GHz + 2× Cortex-A78 @ 2.35 GHz + 4× Cortex-A55 @ 1.8 GHz", 8, "LPDDR5", "4 nm", "gs201"),
        chipsetRow("Tensor G3", "Google Tensor G3", "ARM Mali-G715 MP7", "1× Cortex-X3 @ 2.91 GHz + 4× Cortex-A715 @ 2.37 GHz + 4× Cortex-A510 @ 1.7 GHz", 9, "LPDDR5X", "4 nm", "zuma"),
        chipsetRow("Tensor G4", "Google Tensor G4", "ARM Mali-G715 MP7", "1× Cortex-X4 @ 3.1 GHz + 3× Cortex-A720 @ 2.6 GHz + 4× Cortex-A520 @ 1.92 GHz", 8, "LPDDR5X", "4 nm", "zumapro"),

        // ---------------- Unisoc ----------------
        chipsetRow("SC9863A", "Unisoc SC9863A", "PowerVR GE8322", "4× Cortex-A55 @ 1.6 GHz + 4× Cortex-A55 @ 1.2 GHz", 8, "LPDDR4X", "28 nm"),
        chipsetRow("SC9832E", "Unisoc SC9832E", "ARM Mali-T820 MP1", "4× Cortex-A53 @ 1.4 GHz", 4, "LPDDR3", "28 nm"),
        chipsetRow("T606", "Unisoc T606", "ARM Mali-G57 MP1", "2× Cortex-A75 @ 1.6 GHz + 6× Cortex-A55 @ 1.6 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("T610", "Unisoc T610", "ARM Mali-G52 MP2", "2× Cortex-A75 @ 1.8 GHz + 6× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("T612", "Unisoc T612", "ARM Mali-G52 MP2", "2× Cortex-A75 @ 1.8 GHz + 6× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("T616", "Unisoc T616", "ARM Mali-G57 MP1", "2× Cortex-A75 @ 2.0 GHz + 6× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "12 nm"),
        chipsetRow("T618", "Unisoc T618", "ARM Mali-G52 MP2", "2× Cortex-A75 @ 2.0 GHz + 6× Cortex-A55 @ 1.8 GHz", 8, "LPDDR4X", "12 nm", "ums512"),
        chipsetRow("T760", "Unisoc T760", "ARM Mali-G57 MP4", "4× Cortex-A76 @ 2.2 GHz + 4× Cortex-A55 @ 2.0 GHz", 8, "LPDDR4X", "6 nm", "ums9230"),
        chipsetRow("T765", "Unisoc T765", "ARM Mali-G57 MP4", "4× Cortex-A76 @ 2.3 GHz + 4× Cortex-A55 @ 2.1 GHz", 8, "LPDDR4X", "6 nm"),
        chipsetRow("T820", "Unisoc T820", "ARM Mali-G57 MP4", "1× Cortex-A76 @ 2.7 GHz + 3× Cortex-A76 @ 2.3 GHz + 4× Cortex-A55 @ 2.1 GHz", 8, "LPDDR4X", "6 nm", "ums9620")
    )

    private val index: Map<String, ChipsetSpec> by lazy {
        val map = LinkedHashMap<String, ChipsetSpec>(rows.size * 2)
        for ((keys, spec) in rows) {
            for (key in keys) {
                val norm = normalize(key)
                if (norm.isNotEmpty()) map.putIfAbsent(norm, spec)
            }
        }
        map
    }

    fun normalize(raw: String): String = raw.lowercase().replace(NON_ALNUM, "")

    /** Total number of distinct chipset identifiers (display IDs + aliases). */
    val size: Int get() = index.size

    /** All chipset display identifiers, sorted; useful for diagnostics / tests. */
    fun allIds(): List<String> = rows.map { it.second.id }.sorted()

    /**
     * Matches a list of platform identifiers (most specific first) against the chipset list.
     * Exact matches win; otherwise the longest key that prefixes either side with at least
     * 4 characters is used, so "MT6789V/W", "SM7150-AC" or "s5e8825" still resolve.
     */
    fun lookup(candidates: List<String?>): ChipsetSpec? {
        if (candidates.isEmpty()) return null
        val probes = ArrayList<String>(candidates.size * 2)
        for (raw in candidates) {
            if (raw.isNullOrBlank()) continue
            val whole = normalize(raw)
            if (whole.length >= 3) probes.add(whole)
            if (raw.any { !it.isLetterOrDigit() }) {
                for (token in raw.split(TOKEN_SPLIT)) {
                    val norm = normalize(token)
                    if (norm.length >= 3 && norm != whole) probes.add(norm)
                }
            }
        }
        for (probe in probes) {
            index[probe]?.let { return it }
        }
        var bestKey = ""
        var bestSpec: ChipsetSpec? = null
        for (probe in probes) {
            if (probe.length < 4) continue
            for ((key, spec) in index) {
                if (key.length < 4) continue
                if ((probe.startsWith(key) || key.startsWith(probe)) && key.length > bestKey.length) {
                    bestKey = key
                    bestSpec = spec
                }
            }
        }
        return bestSpec
    }

    /** Display label for a matched chipset, avoiding "Google Tensor G2 (Tensor G2)". */
    fun label(spec: ChipsetSpec): String =
        if (spec.name.contains(spec.id, ignoreCase = true)) spec.name else "${spec.name} (${spec.id})"
}
