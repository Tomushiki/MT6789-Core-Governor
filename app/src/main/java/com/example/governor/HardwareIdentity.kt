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

import com.example.root.RootShell
import java.util.Locale

/** Raw identification inputs collected once for the Resource monitor. */
data class HardwareProbe(
    val props: Map<String, String> = emptyMap(),
    val glRenderer: String? = null,
    val ddrHint: String? = null
)

/**
 * Human-readable hardware identity of the device the governor is running on:
 * chipset, GPU model, CPU core layout, RAM type and process node.
 */
data class HardwareIdentity(
    val chipset: String,
    val socId: String?,
    val gpu: String,
    val cpu: String,
    val ramType: String,
    val process: String?,
    val cores: Int,
    val matchedDb: Boolean
)

/**
 * Resolves the hardware identity from the built-in [ChipsetDatabase].
 *
 * Fast path: uses Build fields already in memory (Build.SOC_MODEL / Build.HARDWARE), so a known
 * SoC such as MT6789 resolves with zero extra shell calls. If that misses, platform properties
 * are read once through the root shell, and only an unknown SoC falls back to probing the GLES
 * renderer and DRAM hints.
 */
object HardwareIdentityResolver {

    const val PROPS_COMMAND =
        "for p in ro.soc.model ro.soc.manufacturer ro.chipname ro.board.platform ro.hardware " +
            "ro.boot.hardware ro.mediatek.platform ro.hardware.chipname ro.boot.chipname ro.product.board; " +
            "do echo \"P:\$p=\$(getprop \$p 2>/dev/null)\"; done; " +
            "echo \"H:\$(grep -m1 -i '^Hardware' /proc/cpuinfo 2>/dev/null | cut -d: -f2-)\""

    const val DDR_COMMAND =
        "getprop 2>/dev/null | grep -iE 'lpddr|ddr[345]|dram' | head -n 8; " +
            "dmesg 2>/dev/null | grep -iE 'lpddr|ddr[345]|dram' | head -n 8"

    private val DDR_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("(?i)lpddr5x|\\blp5x\\b") to "LPDDR5X",
        Regex("(?i)lpddr5|\\blp5\\b") to "LPDDR5",
        Regex("(?i)lpddr4x|\\blp4x\\b") to "LPDDR4X",
        Regex("(?i)lpddr4|\\blp4\\b") to "LPDDR4",
        Regex("(?i)lpddr3|\\blp3\\b") to "LPDDR3",
        Regex("(?i)lpddr2") to "LPDDR2",
        Regex("(?i)\\bddr5\\b") to "DDR5",
        Regex("(?i)\\bddr4\\b") to "DDR4",
        Regex("(?i)\\bddr3\\b") to "DDR3"
    )

    private val GENERIC_PLATFORMS = setOf(
        "unknown", "generic", "qcom", "mtk", "mediatek", "samsung", "exynos", "google",
        "unisoc", "spreadtrum", "arm", "android", "goldfish", "ranchu", "vsoc"
    )

    /** Parses the `P:key=value` and `H:cpuinfo Hardware` lines produced by [PROPS_COMMAND]. */
    fun parseProps(output: String?): Map<String, String> {
        if (output.isNullOrBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (raw in output.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("P:") -> {
                    val rest = line.substring(2)
                    val eq = rest.indexOf('=')
                    if (eq > 0) {
                        val key = rest.substring(0, eq).trim()
                        val value = rest.substring(eq + 1).trim()
                        if (key.isNotEmpty() && value.isNotEmpty() && !value.equals("unknown", ignoreCase = true)) {
                            map[key] = value
                        }
                    }
                }
                line.startsWith("H:") -> {
                    val value = line.substring(2).trim()
                    if (value.isNotEmpty() && !value.equals("unknown", ignoreCase = true)) {
                        map["cpuinfo.hardware"] = value
                    }
                }
            }
        }
        return map
    }

    /** Extracts a memory type (LPDDR4X, LPDDR5, ...) from property or kernel log text. */
    fun parseDdr(output: String?): String? {
        if (output.isNullOrBlank()) return null
        for ((pattern, label) in DDR_PATTERNS) {
            if (pattern.containsMatchIn(output)) return label
        }
        return null
    }

    private fun normalizeManufacturer(raw: String?): String {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.equals("unknown", ignoreCase = true)) return ""
        val lower = value.lowercase(Locale.US)
        return when {
            lower.contains("mediatek") || lower == "mtk" -> "MediaTek"
            lower.contains("qualcomm") || lower == "qcom" -> "Qualcomm"
            lower.contains("samsung") || lower.contains("exynos") -> "Samsung"
            lower.contains("hisilicon") || lower.contains("huawei") || lower.contains("kirin") -> "HiSilicon"
            lower.contains("google") -> "Google"
            lower.contains("unisoc") || lower.contains("spreadtrum") -> "Unisoc"
            else -> value
        }
    }

    private fun usablePlatform(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.lowercase(Locale.US) in GENERIC_PLATFORMS) return null
        if (value.length < 2) return null
        return value
    }

    /** Pure resolution from collected probe data plus Build fields; heavily unit-testable. */
    fun resolve(
        probe: HardwareProbe,
        fallbackSocModel: String? = null,
        fallbackHardware: String? = null,
        fallbackBoard: String? = null,
        fallbackManufacturer: String? = null,
        fallbackCores: Int = 0
    ): HardwareIdentity {
        val props = probe.props
        val identifiers = listOf(
            props["ro.soc.model"],
            fallbackSocModel,
            props["ro.chipname"],
            props["ro.board.platform"],
            props["ro.hardware.chipname"],
            props["ro.boot.chipname"],
            props["ro.boot.hardware"],
            props["ro.hardware"],
            props["ro.mediatek.platform"],
            props["cpuinfo.hardware"],
            fallbackHardware,
            props["ro.product.board"],
            fallbackBoard
        )
        val spec = ChipsetDatabase.lookup(identifiers)
        if (spec != null) {
            val coreCount = if (spec.cores > 0) spec.cores else fallbackCores.coerceAtLeast(0)
            val cpuText = if (spec.cpu.isBlank()) {
                if (coreCount > 0) "$coreCount cores" else "Unknown"
            } else if (coreCount > 0) {
                "${spec.cpu} · $coreCount cores"
            } else {
                spec.cpu
            }
            val ram = spec.ramType.ifBlank { probe.ddrHint.orEmpty() }.ifBlank { "Unknown" }
            return HardwareIdentity(
                chipset = ChipsetDatabase.label(spec),
                socId = spec.id,
                gpu = spec.gpu,
                cpu = cpuText,
                ramType = ram,
                process = spec.processNm.ifBlank { null },
                cores = coreCount,
                matchedDb = true
            )
        }

        val manufacturer = normalizeManufacturer(props["ro.soc.manufacturer"] ?: fallbackManufacturer)
        val platformRaw = identifiers.firstNotNullOfOrNull { usablePlatform(it) }
        val displayId = platformRaw?.uppercase(Locale.US).orEmpty()
        val chipset = when {
            manufacturer.isNotEmpty() && displayId.isNotEmpty() && !displayId.contains(manufacturer, ignoreCase = true) ->
                "$manufacturer $displayId"
            displayId.isNotEmpty() -> displayId
            manufacturer.isNotEmpty() -> "$manufacturer SoC"
            else -> "Unknown chipset"
        }
        val cores = fallbackCores.coerceAtLeast(0)
        val gpu = probe.glRenderer?.trim()?.takeIf { it.isNotEmpty() } ?: "Unknown GPU"
        return HardwareIdentity(
            chipset = chipset,
            socId = displayId.ifEmpty { null },
            gpu = gpu,
            cpu = if (cores > 0) "$cores cores" else "Unknown",
            ramType = probe.ddrHint ?: "Unknown",
            process = null,
            cores = cores,
            matchedDb = false
        )
    }

    /** Resolves the hardware identity, touching the root shell only when the fast path misses. */
    suspend fun probe(
        shell: RootShell,
        socModel: String?,
        hardware: String?,
        board: String?,
        manufacturer: String?,
        cores: Int
    ): HardwareIdentity {
        val quick = resolve(HardwareProbe(), socModel, hardware, board, manufacturer, cores)
        if (quick.matchedDb) return quick

        val propsOut = runCatching { shell.exec(PROPS_COMMAND).stdout }.getOrNull()
        val props = parseProps(propsOut)
        val fromProps = resolve(HardwareProbe(props = props), socModel, hardware, board, manufacturer, cores)
        if (fromProps.matchedDb) return fromProps

        val needDdr = fromProps.ramType == "Unknown"
        val needGpu = fromProps.gpu == "Unknown GPU"
        if (!needDdr && !needGpu) return fromProps

        val ddrOut = if (needDdr) runCatching { shell.exec(DDR_COMMAND).stdout }.getOrNull() else null
        val glOut = if (needGpu) runCatching { shell.exec(GpuModelName.COMMAND).stdout }.getOrNull() else null
        val enriched = HardwareProbe(
            props = props,
            glRenderer = GpuModelName.parse(glOut),
            ddrHint = parseDdr(ddrOut)
        )
        return resolve(enriched, socModel, hardware, board, manufacturer, cores)
    }
}
