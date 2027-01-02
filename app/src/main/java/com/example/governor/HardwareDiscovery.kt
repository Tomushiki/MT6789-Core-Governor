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
 */

package com.example.governor

import com.example.model.BatteryPowerSpec
import com.example.model.CpuPolicySpec
import com.example.model.DdrSpec
import com.example.model.DeviceCapabilities
import com.example.model.GpuSpec
import com.example.model.HardwareSpec
import com.example.model.ThermalSensorSpec
import com.example.root.RootShell

private val HW_WHITESPACE_REGEX = Regex("\\s+")

class HardwareDiscovery(private val rootShell: RootShell) {

    suspend fun discover(): HardwareSpec {
        val notes = mutableListOf<String>()
        val rootOk = rootShell.ensureSession()
        if (!rootOk) {
            notes.add("Root access (su) not granted or unavailable.")
            return HardwareSpec(
                discoveredAtMs = System.currentTimeMillis(),
                rootGranted = false,
                discoveryNotes = notes
            )
        }

        // v12.3.0: each step is timed so a slow start can be traced from the Logs tab.
        val timings = StringBuilder()
        var mark = android.os.SystemClock.elapsedRealtime()
        fun lap(name: String) {
            val now = android.os.SystemClock.elapsedRealtime()
            timings.append(' ').append(name).append(' ').append(now - mark).append("ms")
            mark = now
        }

        val capabilities = discoverCapabilities(notes)
        lap("kernel")
        val cpuPolicies = discoverCpuPolicies(notes)
        lap("cpu")
        val gpuSpec = discoverGpu(notes, capabilities)
        lap("gpu")
        val thermalSensors = discoverThermalSensors(notes)
        lap("thermal")
        val batteryPower = discoverBatteryPower(notes)
        lap("battery")
        val ddrSpec = if (capabilities.ddrDevfreq) {
            discoverDdr(notes)
        } else {
            notes.add("Memory (DDR) devfreq node not available.")
            null
        }
        lap("memory")
        notes.add("Hardware scan steps:$timings.")

        return HardwareSpec(
            discoveredAtMs = System.currentTimeMillis(),
            rootGranted = true,
            cpuPolicies = cpuPolicies,
            gpu = gpuSpec,
            thermalSensors = thermalSensors,
            batteryPower = batteryPower,
            discoveryNotes = notes,
            ddr = ddrSpec,
            capabilities = capabilities
        )
    }

    /**
     * v5.4.8: one shell call tests every feature path. The result is kept in [HardwareSpec] so the
     * loop can gate on what the kernel has instead of trying a vendor path and logging a failure.
     */
    private suspend fun discoverCapabilities(notes: MutableList<String>): DeviceCapabilities {
        val res = rootShell.exec(
            DeviceProfile.capabilityProbes.joinToString("; ") { p -> "[ -e '${p.path}' ] && echo 'CAP:${p.key}'" }
        )
        val found = res.stdout.lines()
            .map { it.trim() }
            .filter { it.startsWith("CAP:") }
            .map { it.removePrefix("CAP:") }
            .toSet()
        val caps = DeviceProfile.capabilitiesFrom(found)
        notes.add("Kernel capabilities: ${caps.summary()}.")
        if (caps.kernelThermalEngine) {
            notes.add("Kernel thermal engine present: the governor's caps are layered on top of it.")
        }
        return caps
    }

    private suspend fun discoverDdr(notes: MutableList<String>): DdrSpec? {
        val lsRes = rootShell.exec("ls /sys/class/devfreq 2>/dev/null")
        val entries = lsRes.stdout.trim().split(HW_WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (!lsRes.isSuccess || entries.isEmpty()) {
            notes.add("Memory (DDR) devfreq node not available.")
            return null
        }

        val keywords = listOf("dvfsrc", "ddr", "dmc", "emi", "mif")
        var matchedDir: String? = null
        for (kw in keywords) {
            val candidates = entries.filter { it.contains(kw, ignoreCase = true) }
            for (name in candidates) {
                val basePath = "/sys/class/devfreq/$name"
                val curPath = "$basePath/cur_freq"
                val minPath = "$basePath/min_freq"
                val availPath = "$basePath/available_frequencies"
                val checkRes = rootShell.exec(
                    "[ -r '$curPath' ] && [ -r '$minPath' ] && [ -r '$availPath' ] && echo 'OK'"
                )
                if (checkRes.stdout.contains("OK")) {
                    matchedDir = basePath
                    break
                }
            }
            if (matchedDir != null) break
        }

        if (matchedDir == null) {
            notes.add("Memory (DDR) devfreq node not available.")
            return null
        }

        val curPath = "$matchedDir/cur_freq"
        val minPath = "$matchedDir/min_freq"
        val availPath = "$matchedDir/available_frequencies"
        val availRaw = rootShell.readFile(availPath).orEmpty()
        val availableHz = availRaw.trim()
            .split(HW_WHITESPACE_REGEX)
            .mapNotNull { it.toLongOrNull() }
            .filter { it > 0L }
            .distinct()
            .sorted()

        if (availableHz.isEmpty()) {
            notes.add("Memory (DDR) devfreq frequencies unavailable at $matchedDir.")
            return null
        }

        notes.add(
            "Memory (DDR) node ready ($matchedDir): ${availableHz.first() / 1_000_000}–${availableHz.last() / 1_000_000} MHz (${availableHz.size} steps)."
        )
        return DdrSpec(
            basePath = matchedDir,
            curFreqPath = curPath,
            minFreqPath = minPath,
            availableHz = availableHz
        )
    }

    suspend fun discoverGpu(
        notes: MutableList<String> = mutableListOf(),
        capabilities: DeviceCapabilities = DeviceCapabilities()
    ): GpuSpec {
        val oppTableCandidates = listOf(
            "/proc/gpufreqv2/gpu_working_opp_table",
            "/proc/gpufreqv2/gpu_signed_opp_table",
            "/proc/gpufreqv2/stack_working_opp_table"
        )
        val gedLoadCandidates = listOf(
            "/sys/kernel/ged/hal/gpu_utilization",
            "/sys/module/ged/parameters/gpu_loading"
        )
        val controlPaths = listOf(
            "/proc/gpufreqv2/gpufreq_status",
            "/proc/gpufreqv2/fix_target_opp_index"
        )

        val legacyPaths = listOf(GpuNodes.V1_OPP_DUMP, GpuNodes.V1_VAR_DUMP, GpuNodes.V1_OPP_FREQ)
        val allProbePaths = oppTableCandidates + gedLoadCandidates + controlPaths + legacyPaths
        val existsRes = rootShell.exec(
            allProbePaths.joinToString("; ") { p -> "[ -e '$p' ] && echo 'EXISTS:$p'" }
        )
        val existing = existsRes.stdout.lines()
            .filter { it.startsWith("EXISTS:") }
            .map { it.removePrefix("EXISTS:").trim() }
            .toSet()

        val readPaths = (oppTableCandidates + controlPaths).filter { it in existing }
        val batch = rootShell.readFilesBatch(readPaths)

        var chosenTablePath: String? = null
        var parsedTable = ParsedOppTableResult(emptyList(), "No OPP table found")
        for (candidate in oppTableCandidates) {
            val content = batch[candidate].orEmpty()
            if (content.isNotBlank()) {
                val res = SysfsParsers.parseGpufreqOppTable(content)
                if (res.sortedOpps.isNotEmpty()) {
                    chosenTablePath = candidate
                    parsedTable = res
                    break
                }
            }
        }

        var statusPath = "/proc/gpufreqv2/gpufreq_status".takeIf { it in existing }
        var fixOppPath = "/proc/gpufreqv2/fix_target_opp_index".takeIf { it in existing }

        // v12.25.1: legacy gpufreq fallback, used only when gpufreqv2 cannot both list and pin clocks.
        if ((parsedTable.sortedOpps.isEmpty() || fixOppPath == null) && GpuNodes.V1_OPP_DUMP in existing) {
            val dump = rootShell.readFile(GpuNodes.V1_OPP_DUMP).orEmpty()
            val legacy = GpuNodes.legacyTable(SysfsParsers.parseGpufreqOppTable(dump))
            if (legacy.sortedOpps.isNotEmpty()) {
                parsedTable = legacy
                chosenTablePath = GpuNodes.V1_OPP_DUMP
                statusPath = GpuNodes.V1_VAR_DUMP.takeIf { it in existing }
                fixOppPath = GpuNodes.V1_OPP_FREQ.takeIf { it in existing }
                notes.add("gpufreqv2 unusable; using the legacy /proc/gpufreq interface.")
            }
        }
        val availableGedLoadPaths = gedLoadCandidates.filter { it in existing }

        val sortedFreqs = parsedTable.sortedOpps.map { it.freqKhz }
        val discovered = parsedTable.sortedOpps.isNotEmpty() || fixOppPath != null || statusPath != null
        val devfreq = discoverGpuDevfreq(notes)
        if (devfreq != null) {
            notes.add(
                "GPU devfreq node: ${devfreq.nodePath} (governor=${devfreq.governor.ifBlank { "unknown" }}, " +
                    "available=${devfreq.availableGovernors.joinToString().ifBlank { "none" }})."
            )
        } else {
            notes.add("GPU devfreq governor node not found; fix-OPP control only.")
        }

        notes.add(
            if (parsedTable.sortedOpps.isNotEmpty()) {
                "GPU OPP table loaded from $chosenTablePath: ${parsedTable.sortedOpps.size} OPPs " +
                    "(${sortedFreqs.first() / 1000}–${sortedFreqs.last() / 1000} MHz), ${parsedTable.orderDescription}. " +
                    "GED load candidates: ${availableGedLoadPaths.joinToString().ifBlank { "none" }}."
            } else {
                "GPU OPP table empty or unavailable under /proc/gpufreqv2/ and /proc/gpufreq/."
            }
        )

        // v5.4.8: non-MediaTek kernels expose the GPU through KGSL/devfreq instead. Frequencies and a
        // load node are enough to monitor it; without a fix-opp node the loop only computes targets.
        if (!discovered && capabilities.kgsl) {
            val kgslBase = "/sys/class/kgsl/kgsl-3d0"
            val freqCandidates = listOf("$kgslBase/gpu_available_frequencies", "$kgslBase/devfreq/available_frequencies")
            val loadCandidates = listOf("$kgslBase/gpu_busy_percentage", "$kgslBase/devfreq/gpu_load")
            val probe = (freqCandidates + loadCandidates).joinToString("; ") { p -> "[ -e '$p' ] && echo 'EXISTS:$p'" }
            val kgslExisting = rootShell.exec(probe).stdout.lines()
                .map { it.trim() }
                .filter { it.startsWith("EXISTS:") }
                .map { it.removePrefix("EXISTS:") }
                .toSet()
            val freqPath = freqCandidates.firstOrNull { it in kgslExisting }
            val freqs = freqPath?.let { rootShell.readFile(it) }?.let { SysfsParsers.parseFreqListKhz(it) }.orEmpty()
            if (freqs.isNotEmpty()) {
                val opps = freqs.mapIndexed { i, f -> com.example.model.GpuOpp(oppIndex = i, freqKhz = f) }
                notes.add(
                    "GPU OPP table loaded from $freqPath (KGSL): ${freqs.size} OPPs " +
                        "(${freqs.first() / 1000}–${freqs.last() / 1000} MHz). Monitoring only (no fix-opp node)."
                )
                return GpuSpec(
                    discovered = true,
                    oppTableSourcePath = freqPath,
                    detectedOrderNote = "KGSL devfreq table",
                    gedLoadCandidatePaths = loadCandidates.filter { it in kgslExisting },
                    oppTable = opps,
                    availableFreqsKhz = freqs,
                    devfreqNodePath = devfreq?.nodePath,
                    devfreqGovernorPath = devfreq?.governorPath,
                    devfreqGovernor = devfreq?.governor?.ifBlank { null },
                    availableGovernors = devfreq?.availableGovernors.orEmpty()
                )
            }
            notes.add("KGSL present but no readable GPU frequency table.")
        }

        return GpuSpec(
            discovered = discovered,
            oppTableSourcePath = chosenTablePath,
            detectedOrderNote = parsedTable.orderDescription,
            gpufreqStatusPath = statusPath,
            gpufreqFixOppPath = fixOppPath,
            gedLoadCandidatePaths = availableGedLoadPaths,
            oppTable = parsedTable.sortedOpps,
            availableFreqsKhz = sortedFreqs,
            devfreqNodePath = devfreq?.nodePath,
            devfreqGovernorPath = devfreq?.governorPath,
            devfreqGovernor = devfreq?.governor?.ifBlank { null },
            availableGovernors = devfreq?.availableGovernors.orEmpty()
        )
    }

    private class GpuDevfreqInfo(
        val nodePath: String,
        val governorPath: String,
        val governor: String,
        val availableGovernors: List<String>
    )

    /**
     * v9.3.1 (Section 6): discover the GPU devfreq node under /sys/class/devfreq matching mali/gpu, or the
     * KGSL kgsl-3d0/devfreq node. DDR/dvfsrc/dmc/mif nodes are never chosen.
     */
    private suspend fun discoverGpuDevfreq(notes: MutableList<String>): GpuDevfreqInfo? {
        val ls = rootShell.exec(
            "ls -d /sys/class/devfreq/* 2>/dev/null; " +
                "[ -d /sys/class/kgsl/kgsl-3d0/devfreq ] && echo /sys/class/kgsl/kgsl-3d0/devfreq"
        )
        val candidates = ls.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        fun eligible(path: String): Boolean {
            val lower = path.lowercase()
            if (lower.contains("dvfsrc") || lower.contains("ddr") || lower.contains("dmc") ||
                lower.contains("dram") || lower.contains("/mif") || lower.contains("bus")
            ) return false
            val base = lower.substringAfterLast('/')
            return base.contains("mali") || base.contains("gpu") || lower.contains("/kgsl-3d0/devfreq")
        }
        val eligiblePaths = candidates.filter { eligible(it) }
        val chosen = eligiblePaths.firstOrNull { it.lowercase().substringAfterLast('/').let { b -> b.contains("mali") || b.contains("gpu") } }
            ?: eligiblePaths.firstOrNull()
            ?: return null
        val govPath = "$chosen/governor"
        val availPath = "$chosen/available_governors"
        val batch = rootShell.readFilesBatch(listOf(govPath, availPath))
        val gov = batch[govPath]?.trim().orEmpty()
        val avail = (batch[availPath] ?: "")
            .trim()
            .split(HW_WHITESPACE_REGEX)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        return GpuDevfreqInfo(chosen, govPath, gov, avail)
    }

    private suspend fun discoverCpuPolicies(notes: MutableList<String>): List<CpuPolicySpec> {
        val lsRes = rootShell.exec("ls -d /sys/devices/system/cpu/cpufreq/policy* 2>/dev/null")
        if (!lsRes.isSuccess || lsRes.stdout.isBlank()) {
            notes.add("No cpufreq policy directories found.")
            return emptyList()
        }

        val policyDirs = lsRes.stdout.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sortedBy { path ->
                path.substringAfterLast("policy").toIntOrNull() ?: Int.MAX_VALUE
            }

        val readPaths = policyDirs.flatMap { dir ->
            listOf(
                "$dir/related_cpus",
                "$dir/scaling_available_frequencies",
                "$dir/scaling_governor",
                "$dir/scaling_min_freq",
                "$dir/scaling_max_freq",
                "$dir/scaling_boost_frequencies",
                "$dir/cpuinfo_min_freq",
                "$dir/cpuinfo_max_freq",
                "$dir/scaling_available_governors"
            )
        }
        val batch = rootShell.readFilesBatch(readPaths)

        val policies = mutableListOf<CpuPolicySpec>()
        for (dir in policyDirs) {
            val id = dir.substringAfterLast("policy").toIntOrNull() ?: continue
            val related = (batch["$dir/related_cpus"] ?: "")
                .trim()
                .split(HW_WHITESPACE_REGEX)
                .mapNotNull { it.toIntOrNull() }
                .sorted()
            val hwMin = (batch["$dir/cpuinfo_min_freq"] ?: "").toLongOrNull() ?: 0L
            val hwMax = (batch["$dir/cpuinfo_max_freq"] ?: "").toLongOrNull() ?: 0L
            // v5.4.8: merge every ladder source. Kernels that publish scaling_available_freq instead of
            // scaling_available_frequencies (or only cpuinfo min/max) used to collapse to two steps.
            val freqs = DeviceProfile.resolveFreqLadder(
                primary = SysfsParsers.parseFreqListKhz(batch["$dir/scaling_available_frequencies"] ?: ""),
                boost = SysfsParsers.parseFreqListKhz(batch["$dir/scaling_boost_frequencies"] ?: ""),
                hardwareMinKhz = hwMin,
                hardwareMaxKhz = hwMax
            )
            val gov = (batch["$dir/scaling_governor"] ?: "schedutil").ifBlank { "schedutil" }
            val origMin = (batch["$dir/scaling_min_freq"] ?: "").toLongOrNull()
                ?: (batch["$dir/cpuinfo_min_freq"] ?: "").toLongOrNull()
                ?: freqs.firstOrNull() ?: 0L
            val origMax = (batch["$dir/scaling_max_freq"] ?: "").toLongOrNull()
                ?: (batch["$dir/cpuinfo_max_freq"] ?: "").toLongOrNull()
                ?: freqs.lastOrNull() ?: 0L

            val resolvedFreqs = freqs.ifEmpty {
                listOfNotNull(origMin.takeIf { it > 0 }, origMax.takeIf { it > 0 }).distinct().sorted()
            }
            val availGovs = (batch["$dir/scaling_available_governors"] ?: "")
                .trim()
                .split(HW_WHITESPACE_REGEX)
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
            policies.add(
                CpuPolicySpec(
                    policyId = id,
                    name = "policy$id",
                    path = dir,
                    relatedCpus = related,
                    availableFreqsKhz = resolvedFreqs,
                    origGovernor = gov,
                    origMinFreqKhz = origMin,
                    origMaxFreqKhz = origMax,
                    availableGovernors = availGovs
                )
            )
        }
        // v5.4.8: names come from the resolved profile (rank by top OPP + core count), not from fixed MHz.
        val profile = DeviceProfile.describe(policies)
        val labelled = policies.map { p ->
            val cluster = profile.clusters.firstOrNull { it.policyId == p.policyId }
                ?: return@map p
            val coreRange = when {
                p.relatedCpus.isEmpty() -> "policy${p.policyId}"
                p.relatedCpus.size == 1 -> "CPU ${p.relatedCpus.first()}"
                else -> "CPU ${p.relatedCpus.first()}-${p.relatedCpus.last()}"
            }
            p.copy(name = "${cluster.role.label} ($coreRange)")
        }
        notes.add("Discovered ${labelled.size} CPU policy cluster(s).")
        notes.addAll(profile.notes)
        return labelled
    }

    private suspend fun discoverThermalSensors(notes: MutableList<String>): List<ThermalSensorSpec> {
        val sensors = mutableListOf<ThermalSensorSpec>()

        val battTempPath = "/sys/class/power_supply/battery/temp"
        val battCheck = rootShell.exec("[ -r '$battTempPath' ] && cat '$battTempPath'")
        if (battCheck.isSuccess && battCheck.stdout.isNotBlank()) {
            // v5.4.8: the scale comes from the value, not a hardcoded tenths assumption.
            val battRaw = battCheck.stdout.trim().toDoubleOrNull()
            val battDivisor = battRaw?.let { SensorFreshness.resolveDivisor(it, 1f) }
            if (battDivisor != null) {
                val tempC = SysfsParsers.parseTemperatureC(battCheck.stdout, battDivisor) ?: 0f
                sensors.add(
                    ThermalSensorSpec(
                        id = "battery_psy",
                        label = "Battery (power_supply)",
                        path = battTempPath,
                        category = "Battery",
                        divisorToCelsius = battDivisor,
                        initialTempC = tempC
                    )
                )
            }
        }

        val tzRes = rootShell.exec("ls -d /sys/class/thermal/thermal_zone* 2>/dev/null")
        val tzDirs = tzRes.stdout.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sortedBy { it.substringAfterLast("thermal_zone").toIntOrNull() ?: Int.MAX_VALUE }

        if (tzDirs.isNotEmpty()) {
            val paths = tzDirs.flatMap { listOf("$it/type", "$it/temp") }
            val batch = rootShell.readFilesBatch(paths)
            for (dir in tzDirs) {
                val type = batch["$dir/type"]?.trim().orEmpty()
                val rawTemp = batch["$dir/temp"]?.trim().orEmpty()
                if (type.isBlank() || rawTemp.isBlank()) continue
                // v5.4.8: resolve the scale instead of guessing millidegrees from one sample. A zone that
                // read 0 at discovery used to lock divisor 1 and then silently disappear; it is now kept
                // with divisor 0 (unknown) and resolved from its first real value at runtime.
                val num = rawTemp.toDoubleOrNull() ?: continue
                val divisor = SensorFreshness.resolveDivisor(num, 1f)
                val tempC = if (divisor != null) (num / divisor).toFloat() else 0f
                if (divisor != null && tempC !in SensorFreshness.MIN_PLAUSIBLE_C..SensorFreshness.MAX_PLAUSIBLE_C) continue

                val category = classifyThermalZone(type)
                val zoneName = dir.substringAfterLast("/")
                sensors.add(
                    ThermalSensorSpec(
                        id = zoneName,
                        label = "$type ($category)",
                        path = "$dir/temp",
                        category = category,
                        divisorToCelsius = divisor ?: 0f,
                        initialTempC = tempC
                    )
                )
            }
        }
        notes.add("Discovered ${sensors.size} thermal sensor(s).")
        return sensors
    }

    private fun classifyThermalZone(type: String): String {
        val lower = type.lowercase()
        return when {
            "batt" in lower || "charger" in lower -> "Battery"
            "cpu" in lower || "mtktscpu" in lower || "ap" in lower -> "CPU"
            "gpu" in lower || "mali" in lower -> "GPU"
            "soc" in lower || "tsap" in lower || "mtkts" in lower -> "SoC"
            "pmic" in lower -> "PMIC"
            "skin" in lower || "shell" in lower -> "Skin"
            else -> "Thermal"
        }
    }

    private suspend fun discoverBatteryPower(notes: MutableList<String>): BatteryPowerSpec {
        val gaugeDirs = listOf("battery", "Battery", "mtk-gauge", "bms", "battery_psy", "max170xx_battery", "fuel_gauge")
        val candidatesCurrent = gaugeDirs.map { "/sys/class/power_supply/$it/current_now" }
        val candidatesVoltage = gaugeDirs.map { "/sys/class/power_supply/$it/voltage_now" }
        val candidatesChargeFull = gaugeDirs.map { "/sys/class/power_supply/$it/charge_full" }
        val candidatesChargeFullDesign = gaugeDirs.map { "/sys/class/power_supply/$it/charge_full_design" }
        val candidatesCycleCount = gaugeDirs.map { "/sys/class/power_supply/$it/cycle_count" }
        // v5.4.8: the status node is not always lowercase "battery".
        val candidatesStatus = gaugeDirs.map { "/sys/class/power_supply/$it/status" }
        val all = candidatesCurrent + candidatesVoltage +
            candidatesStatus +
            candidatesChargeFull + candidatesChargeFullDesign + candidatesCycleCount
        val existsRes = rootShell.exec(
            all.joinToString("; ") { p -> "[ -r '$p' ] && echo 'EXISTS:$p'" }
        )
        val existing = existsRes.stdout.lines()
            .filter { it.startsWith("EXISTS:") }
            .map { it.removePrefix("EXISTS:").trim() }
            .toSet()

        val curPath = candidatesCurrent.firstOrNull { it in existing }
        val voltPath = candidatesVoltage.firstOrNull { it in existing }
        val statusPath = candidatesStatus.firstOrNull { it in existing }
        val chargeFullPath = candidatesChargeFull.firstOrNull { it in existing }
        val chargeFullDesignPath = candidatesChargeFullDesign.firstOrNull { it in existing }
        val cycleCountPath = candidatesCycleCount.firstOrNull { it in existing }

        notes.add(
            if (curPath != null && voltPath != null) {
                "Battery power nodes ready ($curPath)."
            } else {
                "Battery current/voltage nodes partially unavailable."
            }
        )
        return BatteryPowerSpec(
            currentPath = curPath,
            voltagePath = voltPath,
            statusPath = statusPath,
            chargeFullPath = chargeFullPath,
            chargeFullDesignPath = chargeFullDesignPath,
            cycleCountPath = cycleCountPath
        )
    }
}

/**
 * v4.4.0 Pure CPU / GPU thermal sensor resolver for the floating overlay.
 *
 * Auto-pick tie-break rule when `selectedPath == null`:
 * Sensors are ordered as discovered (battery first, then thermal_zone0, thermal_zone1, ... ascending).
 * - CPU picks the first sensor with category "CPU".
 * - GPU picks the first sensor with category "GPU"; if none exists, it falls back to the first "SoC"
 *   sensor and sets `isSocFallback = true` so the overlay labels it "SoC" instead of "GPU".
 */
object ThermalSensorSelector {
    data class GpuPick(
        val sensor: ThermalSensorSpec?,
        val isSocFallback: Boolean
    )

    fun selectCpuSensor(
        sensors: List<ThermalSensorSpec>,
        selectedPath: String?
    ): ThermalSensorSpec? {
        val clean = selectedPath?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null) {
            return sensors.firstOrNull { it.path == clean }
        }
        return sensors.firstOrNull { it.category.equals("CPU", ignoreCase = true) }
    }

    fun selectGpuSensor(
        sensors: List<ThermalSensorSpec>,
        selectedPath: String?
    ): GpuPick {
        val clean = selectedPath?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null) {
            val explicit = sensors.firstOrNull { it.path == clean }
            return GpuPick(
                sensor = explicit,
                isSocFallback = explicit != null && explicit.category.equals("SoC", ignoreCase = true)
            )
        }
        val gpu = sensors.firstOrNull { it.category.equals("GPU", ignoreCase = true) }
        if (gpu != null) return GpuPick(sensor = gpu, isSocFallback = false)
        val soc = sensors.firstOrNull { it.category.equals("SoC", ignoreCase = true) }
        return if (soc != null) GpuPick(sensor = soc, isSocFallback = true) else GpuPick(null, false)
    }
}
