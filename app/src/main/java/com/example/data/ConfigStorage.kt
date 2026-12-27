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

package com.example.data

import android.content.Context
import android.net.Uri
import com.example.governor.AppControlSettings
import com.example.governor.AppControlStore
import com.example.governor.GameThreadLogic
import com.example.governor.PollPolicy
import com.example.model.AfterburnConfig
import com.example.model.AutoTuneCandidateSpec
import com.example.model.AutoTuneMode
import com.example.model.AutoTuneParam
import com.example.model.AutoTuneTrialRecord
import com.example.model.AutoTuneTrialStatus
import com.example.model.BoostStrength
import com.example.model.CompositeScoreWeights
import com.example.model.EfficiencyMode
import com.example.model.ExplorationRate
import com.example.model.FreqRange
import com.example.model.GameThreadControllerConfig
import com.example.model.GameThreadHistoryRecord
import com.example.model.GameHudConfig
import com.example.model.GovernorConfig
import com.example.model.HardwareSpec
import com.example.model.ModeOverride
import com.example.model.ModeProfile
import com.example.model.PerGameAutoTuneState
import com.example.model.PerGameProfile
import com.example.model.PowerPolarity
import com.example.model.PowerThrottleConfig
import com.example.model.PowerUnitScale
import com.example.model.PresetItem
import com.example.model.SmartAppMode
import com.example.model.StutterHunterConfig
import com.example.model.StutterHunterMode
import com.example.model.TempThrottleConfig
import com.example.model.ThreadAffinityMapping
import com.example.model.ThreadObservationEntry
import com.example.model.ThrottleCurveShape
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import com.example.governor.BaseGovernorPolicy
import com.example.governor.GpuGovernorPolicy
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class OriginalCpuBackup(
    val policyPath: String,
    val governor: String,
    val minFreqKhz: Long,
    val maxFreqKhz: Long
)

data class OriginalHardwareBackup(
    val cpus: List<OriginalCpuBackup>,
    val fixOppPath: String?,
    /** v9.3.1: original GPU devfreq governor restored on stop/crash/startup. */
    val gpuGovernorPath: String? = null,
    val gpuOriginalGovernor: String? = null
)

class ConfigStorage(private val context: Context) {

    private val configFile = File(context.filesDir, "core_governor_config.json")
    private val presetsFile = File(context.filesDir, "core_governor_presets.json")
    private val backupFile = File(context.filesDir, "original_hardware_backup.json")
    private val perfPinFile = File(context.filesDir, "performance_pin_policies.json")

    private val configScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val configWriteLock = Any()
    private var configSaveJob: Job? = null
    private var pendingConfig: GovernorConfig? = null

    fun loadConfig(): GovernorConfig {
        if (!configFile.exists()) return GovernorConfig()
        return try {
            val obj = JSONObject(configFile.readText())
            jsonToConfig(obj)
        } catch (_: Throwable) {
            GovernorConfig()
        }
    }

    fun saveConfig(config: GovernorConfig) {
        synchronized(configWriteLock) {
            configSaveJob?.cancel()
            configSaveJob = null
            pendingConfig = null
            writeConfigAtomically(config)
        }
    }

    fun saveConfigDebounced(config: GovernorConfig, delayMs: Long = 400L) {
        synchronized(configWriteLock) {
            pendingConfig = config
            configSaveJob?.cancel()
            configSaveJob = configScope.launch {
                delay(delayMs)
                synchronized(configWriteLock) {
                    val toWrite = pendingConfig ?: return@synchronized
                    pendingConfig = null
                    configSaveJob = null
                    writeConfigAtomically(toWrite)
                }
            }
        }
    }

    fun flush() {
        synchronized(configWriteLock) {
            configSaveJob?.cancel()
            configSaveJob = null
            val toWrite = pendingConfig ?: return
            pendingConfig = null
            writeConfigAtomically(toWrite)
        }
    }

    private fun writeConfigAtomically(config: GovernorConfig) {
        val tmpFile = File(context.filesDir, "core_governor_config.json.tmp")
        try {
            tmpFile.writeText(configToJson(config).toString())
            if (!tmpFile.renameTo(configFile)) {
                configFile.writeText(tmpFile.readText())
                tmpFile.delete()
            }
        } catch (_: Throwable) {
            try {
                if (tmpFile.exists()) tmpFile.delete()
            } catch (_: Throwable) {
            }
        }
    }

    fun loadPresets(hw: HardwareSpec): List<PresetItem> {
        val defaults = buildBuiltInPresets(hw)
        if (!presetsFile.exists()) return defaults
        return try {
            val arr = JSONArray(presetsFile.readText())
            val userPresets = mutableListOf<PresetItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                userPresets.add(
                    PresetItem(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        builtIn = obj.optBoolean("builtIn", false),
                        config = jsonToConfig(obj.getJSONObject("config")).withoutThreadHistory()
                    )
                )
            }
            defaults + userPresets.filter { !it.builtIn }
        } catch (_: Throwable) {
            defaults
        }
    }

    fun saveUserPresets(presets: List<PresetItem>) {
        val arr = JSONArray()
        presets.filter { !it.builtIn }.forEach { preset ->
            arr.put(
                JSONObject().apply {
                    put("id", preset.id)
                    put("name", preset.name)
                    put("builtIn", false)
                    put("config", configToJson(preset.config))
                }
            )
        }
        try {
            presetsFile.writeText(arr.toString())
        } catch (_: Throwable) {
        }
    }

    fun saveOriginalHardwareBackup(backup: OriginalHardwareBackup) {
        // Keep the first backup of a boot (it holds the real pre-CoreGovernor state), but if it was written by
        // an older build without the GPU governor fields, fill those two fields in without touching the CPUs.
        var toSave = backup
        if (backupFile.exists()) {
            val existing = loadOriginalHardwareBackup() ?: return
            val merged = existing.copy(
                gpuGovernorPath = existing.gpuGovernorPath ?: backup.gpuGovernorPath,
                gpuOriginalGovernor = existing.gpuOriginalGovernor ?: backup.gpuOriginalGovernor
            )
            if (merged == existing) return
            toSave = merged
        }
        val record = toSave
        val obj = JSONObject().apply {
            val cpuArr = JSONArray()
            record.cpus.forEach { cpu ->
                cpuArr.put(JSONObject().apply {
                    put("policyPath", cpu.policyPath)
                    put("governor", cpu.governor)
                    put("minFreqKhz", cpu.minFreqKhz)
                    put("maxFreqKhz", cpu.maxFreqKhz)
                })
            }
            put("cpus", cpuArr)
            put("fixOppPath", record.fixOppPath ?: "")
            put("gpuGovernorPath", record.gpuGovernorPath ?: "")
            put("gpuOriginalGovernor", record.gpuOriginalGovernor ?: "")
        }
        try {
            backupFile.writeText(obj.toString())
        } catch (_: Throwable) {
        }
    }

    fun loadOriginalHardwareBackup(): OriginalHardwareBackup? {
        if (!backupFile.exists()) return null
        return try {
            val obj = JSONObject(backupFile.readText())
            val arr = obj.getJSONArray("cpus")
            val cpus = buildList {
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    add(
                        OriginalCpuBackup(
                            policyPath = c.getString("policyPath"),
                            governor = c.getString("governor"),
                            minFreqKhz = c.getLong("minFreqKhz"),
                            maxFreqKhz = c.getLong("maxFreqKhz")
                        )
                    )
                }
            }
            OriginalHardwareBackup(
                cpus = cpus,
                fixOppPath = obj.optString("fixOppPath").ifBlank { null },
                gpuGovernorPath = obj.optString("gpuGovernorPath").ifBlank { null },
                gpuOriginalGovernor = obj.optString("gpuOriginalGovernor").ifBlank { null }
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun clearOriginalHardwareBackup() {
        try {
            if (backupFile.exists()) backupFile.delete()
        } catch (_: Throwable) {
        }
    }

    fun loadPerformancePinPolicies(): Set<Int> {
        if (!perfPinFile.exists()) return emptySet()
        return try {
            val arr = JSONArray(perfPinFile.readText())
            buildSet {
                for (i in 0 until arr.length()) {
                    add(arr.getInt(i))
                }
            }
        } catch (_: Throwable) {
            emptySet()
        }
    }

    fun setPerformancePinPolicy(policyId: Int, enabled: Boolean) {
        val current = loadPerformancePinPolicies().toMutableSet()
        val changed = if (enabled) current.add(policyId) else current.remove(policyId)
        if (!changed) return
        try {
            val arr = JSONArray()
            current.sorted().forEach { arr.put(it) }
            perfPinFile.writeText(arr.toString())
        } catch (_: Throwable) {
        }
    }

    fun exportToUri(uri: Uri, config: GovernorConfig, presets: List<PresetItem>): Boolean {
        return try {
            val root = JSONObject().apply {
                put("schemaVersion", 3)
                put("exportedAtMs", System.currentTimeMillis())
                put("activeConfig", configToJson(config.withoutThreadHistory()))
                // v8.4: settings kept outside the config (memory, VM, charge guard, look, App Control, ...).
                put("settings", AutoBackup.exportSettings(context))
                val appControlFile = File(context.filesDir, AppControlStore.FILE_NAME)
                if (appControlFile.isFile) put("appControl", JSONObject(appControlFile.readText()))
                put("performancePinPolicies", JSONArray(loadPerformancePinPolicies().sorted()))
                val arr = JSONArray()
                presets.filter { !it.builtIn }.forEach { preset ->
                    arr.put(JSONObject().apply {
                        put("id", preset.id)
                        put("name", preset.name)
                        put("config", configToJson(preset.config.withoutThreadHistory()))
                    })
                }
                put("customPresets", arr)
            }
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(root.toString(2).toByteArray(Charsets.UTF_8))
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun importFromUri(uri: Uri): Pair<GovernorConfig, List<PresetItem>>? {
        return try {
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: return null
            val root = JSONObject(text)
            val cfgObj = if (root.has("activeConfig")) root.getJSONObject("activeConfig") else root
            val importedConfig = jsonToConfig(cfgObj)
            val importedPresets = mutableListOf<PresetItem>()
            if (root.has("customPresets")) {
                val arr = root.getJSONArray("customPresets")
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    importedPresets.add(
                        PresetItem(
                            id = p.optString("id", "imp_${System.currentTimeMillis()}_$i"),
                            name = p.optString("name", "Imported Preset ${i + 1}"),
                            builtIn = false,
                            config = jsonToConfig(p.getJSONObject("config")).withoutThreadHistory()
                        )
                    )
                }
            }
            applyImportedExtras(root)
            importedConfig to importedPresets
        } catch (_: Throwable) {
            null
        }
    }

    /** App Control settings read by the last import; the engine hands them to the running manager. */
    var importedAppControl: AppControlSettings? = null
        private set

    private fun applyImportedExtras(root: JSONObject) {
        importedAppControl = null
        root.optJSONObject("settings")?.let { AutoBackup.importSettings(context, it) }
        root.optJSONObject("appControl")?.let { obj ->
            val tmp = File(context.cacheDir, "import_app_control.json")
            tmp.writeText(obj.toString())
            importedAppControl = AppControlStore(tmp).load()
            tmp.delete()
        }
        root.optJSONArray("performancePinPolicies")?.let { arr ->
            val wanted = (0 until arr.length()).map { arr.getInt(it) }.toSet()
            val now = loadPerformancePinPolicies()
            (now - wanted).forEach { setPerformancePinPolicy(it, false) }
            (wanted - now).forEach { setPerformancePinPolicy(it, true) }
        }
    }

    fun populateDefaultsForHardware(current: GovernorConfig, hw: HardwareSpec): GovernorConfig {
        var updated = current
        if (updated.selectedTempSensorPath.isBlank() && hw.thermalSensors.isNotEmpty()) {
            val preferred = hw.thermalSensors.firstOrNull { it.category == "Battery" }
                ?: hw.thermalSensors.firstOrNull { it.category == "SoC" }
                ?: hw.thermalSensors.first()
            updated = updated.copy(selectedTempSensorPath = preferred.path)
        }

        val normalCpu = updated.normalMode.cpuRangesKhz.toMutableMap()
        val gameCpu = updated.gameMode.cpuRangesKhz.toMutableMap()

        for (policy in hw.cpuPolicies) {
            val freqs = policy.availableFreqsKhz
            if (freqs.isEmpty()) continue
            val minF = freqs.first()
            val maxF = freqs.last()
            if (!normalCpu.containsKey(policy.policyId)) {
                val modIdx = ((freqs.size - 1) * 0.78f).toInt().coerceIn(0, freqs.lastIndex)
                normalCpu[policy.policyId] = FreqRange(minF, freqs[modIdx])
            }
            if (!gameCpu.containsKey(policy.policyId)) {
                val gameMinIdx = ((freqs.size - 1) * 0.25f).toInt().coerceIn(0, freqs.lastIndex)
                gameCpu[policy.policyId] = FreqRange(freqs[gameMinIdx], maxF)
            }
        }

        val gpuFreqs = hw.gpu.availableFreqsKhz
        val normalGpu = updated.normalMode.gpuRangeKhz ?: if (gpuFreqs.isNotEmpty()) {
            val modIdx = ((gpuFreqs.size - 1) * 0.75f).toInt().coerceIn(0, gpuFreqs.lastIndex)
            FreqRange(gpuFreqs.first(), gpuFreqs[modIdx])
        } else null

        val gameGpu = updated.gameMode.gpuRangeKhz ?: if (gpuFreqs.isNotEmpty()) {
            val minIdx = ((gpuFreqs.size - 1) * 0.25f).toInt().coerceIn(0, gpuFreqs.lastIndex)
            FreqRange(gpuFreqs[minIdx], gpuFreqs.last())
        } else null

        // v9.3.1: base governor choices must be offered by this hardware (unknown/stale values load as auto).
        val cpuAvailPerPolicy = hw.cpuPolicies.map { it.availableGovernors }
        val cpuOptions = if (cpuAvailPerPolicy.any { it.isNotEmpty() }) {
            BaseGovernorPolicy.cpuOptions(cpuAvailPerPolicy)
        } else emptyList()
        val gpuOptions = GpuGovernorPolicy.options(hw.gpu.availableGovernors)
        val cpuChoice = BaseGovernorPolicy.sanitize(updated.cpuBaseGovernor, cpuOptions)
        val gpuChoice = GpuGovernorPolicy.sanitize(updated.gpuBaseGovernor, gpuOptions)

        return updated.copy(
            cpuBaseGovernor = cpuChoice,
            gpuBaseGovernor = gpuChoice,
            normalMode = updated.normalMode.copy(cpuRangesKhz = normalCpu, gpuRangeKhz = normalGpu),
            gameMode = updated.gameMode.copy(cpuRangesKhz = gameCpu, gpuRangeKhz = gameGpu)
        )
    }

    private fun buildBuiltInPresets(hw: HardwareSpec): List<PresetItem> {
        val base = populateDefaultsForHardware(GovernorConfig(), hw)

        val coolQuietCpuNormal = hw.cpuPolicies.associate { p ->
            val freqs = p.availableFreqsKhz
            val maxIdx = ((freqs.size - 1) * 0.65f).toInt().coerceIn(0, freqs.lastIndex.coerceAtLeast(0))
            p.policyId to FreqRange(freqs.firstOrNull() ?: 0L, freqs.getOrElse(maxIdx) { 0L })
        }
        val coolQuietGpu = hw.gpu.availableFreqsKhz.let { freqs ->
            if (freqs.isEmpty()) null else FreqRange(freqs.first(), freqs[((freqs.size - 1) * 0.60f).toInt()])
        }

        val gamingCpu = hw.cpuPolicies.associate { p ->
            val freqs = p.availableFreqsKhz
            val minIdx = ((freqs.size - 1) * 0.35f).toInt().coerceIn(0, freqs.lastIndex.coerceAtLeast(0))
            p.policyId to FreqRange(freqs.getOrElse(minIdx) { 0L }, freqs.lastOrNull() ?: 0L)
        }
        val gamingGpu = hw.gpu.availableFreqsKhz.let { freqs ->
            if (freqs.isEmpty()) null else FreqRange(freqs[((freqs.size - 1) * 0.30f).toInt()], freqs.last())
        }

        return listOf(
            PresetItem(
                id = "builtin_balanced",
                name = "Balanced",
                builtIn = true,
                config = base
            ),
            PresetItem(
                id = "builtin_cool",
                name = "Cool & Efficient",
                builtIn = true,
                config = base.copy(
                    pollIntervalMs = 180L,
                    normalMode = base.normalMode.copy(
                        cpuRangesKhz = coolQuietCpuNormal,
                        gpuRangeKhz = coolQuietGpu,
                        headroomPct = 6f,
                        gpuHeadroomPct = 8f,
                        launchBurstDurationMs = 1000L
                    ),
                    tempThrottle = base.tempThrottle.copy(
                        startTempC = 39f,
                        fullTempC = 50f,
                        curveShape = ThrottleCurveShape.AGGRESSIVE
                    ),
                    powerThrottle = base.powerThrottle.copy(limitWatts = 4.8f, sustainMs = 1500L)
                )
            ),
            PresetItem(
                id = "builtin_gaming",
                name = "Sustained Gaming",
                builtIn = true,
                config = base.copy(
                    pollIntervalMs = 120L,
                    gameMode = base.gameMode.copy(
                        cpuRangesKhz = gamingCpu,
                        gpuRangeKhz = gamingGpu,
                        headroomPct = 28f,
                        rampUpSpeed = 0.95f,
                        rampDownSpeed = 0.03f,
                        gpuHeadroomPct = 25f,
                        gpuRampUpSpeed = 0.95f,
                        gpuRampDownSpeed = 0.04f
                    ),
                    tempThrottle = base.tempThrottle.copy(
                        startTempC = 43f,
                        fullTempC = 58f,
                        curveShape = ThrottleCurveShape.GENTLE,
                        cpuMaxReductionPct = 45f,
                        gpuMaxReductionPct = 55f
                    ),
                    powerThrottle = base.powerThrottle.copy(limitWatts = 7.0f, sustainMs = 2500L, stepPct = 2.5f)
                )
            )
        )
    }

    private fun configToJson(c: GovernorConfig): JSONObject {
        return JSONObject().apply {
            put("pollIntervalMs", c.pollIntervalMs)
            put("adaptivePollingEnabled", c.adaptivePollingEnabled)
            put("cpuBaseGovernor", c.cpuBaseGovernor)
            put("gpuBaseGovernor", c.gpuBaseGovernor)
            put("adaptivePollMaxMs", c.adaptivePollMaxMs)
            put("uiFeedIntervalMs", c.uiFeedIntervalMs)
            put("startOnBoot", c.startOnBoot)
            put("protectFromKillEnabled", c.protectFromKillEnabled)
            put("cpuLoadUsesBusiestCore", c.cpuLoadUsesBusiestCore)
            put("screenOffSavingEnabled", c.screenOffSavingEnabled)
            put("screenOffDelaySec", c.screenOffDelaySec)
            put("screenOffExemptMusic", c.screenOffExemptMusic)
            put("screenOffExemptCharging", c.screenOffExemptCharging)
            put("overlayEnabled", c.overlayEnabled)
            put("overlayClickThrough", c.overlayClickThrough)
            put("overlayGameOnly", c.overlayGameOnly)
            put("overlayExpanded", c.overlayExpanded && !c.overlayDetailed)
            put("overlayDetailed", c.overlayDetailed)
            put("overlayMinimal", c.overlayMinimal)
            put("minimalOwnPeak", c.minimalOwnPeak)
            put("minimalSizePct", c.minimalSizePct)
            put("minimalXPm", c.minimalXPm)
            put("minimalYPm", c.minimalYPm)
            put("minimalSizePctL", c.minimalSizePctL)
            put("minimalXPmL", c.minimalXPmL)
            put("minimalYPmL", c.minimalYPmL)
            put("minimalBgPct", c.minimalBgPct)
            put("minimalPower", c.minimalPower)
            put("minimalTemps", c.minimalTemps)
            put("minimalTempMode", c.minimalTempMode)
            put("fpsPill", c.fpsPill)
            put("fpsPillGameOnly", c.fpsPillGameOnly)
            put("fpsPillLocked", c.fpsPillLocked)
            put("fpsPillSnap", c.fpsPillSnap)
            put("fpsPillSizePct", c.fpsPillSizePct)
            put("fpsPillBgPct", c.fpsPillBgPct)
            put("fpsPillFadeSec", c.fpsPillFadeSec)
            put("fpsPillDimPct", c.fpsPillDimPct)
            put("fpsPillXPm", c.fpsPillXPm)
            put("fpsPillYPm", c.fpsPillYPm)
            put("fpsPillXPmL", c.fpsPillXPmL)
            put("fpsPillYPmL", c.fpsPillYPmL)
            put("overlayShowCpuGpuTemps", c.overlayShowCpuGpuTemps)
            put("overlayShowPing", c.overlayShowPing)
            put("overlayShowRam", c.overlayShowRam)
            put("overlayShowBattery", c.overlayShowBattery)
            put("overlayShowFpsSparkline", c.overlayShowFpsSparkline)
            put("fpsLightMode", c.fpsLightMode)
            put("fpsCallbackOnly", c.fpsCallbackOnly)
            put("overlayRefreshMs", c.overlayRefreshMs)
            put("overlayOpacityPct", c.overlayOpacityPct)
            put("overlayBgOpacityPct", c.overlayBgOpacityPct)
            put("overlayCompactScalePct", c.overlayCompactScalePct)
            put("overlayExpandedScalePct", c.overlayExpandedScalePct)
            put("overlayCompactScalePctL", c.overlayCompactScalePctL)
            put("overlayExpandedScalePctL", c.overlayExpandedScalePctL)
            put("overlayDetailedScalePct", c.overlayDetailedScalePct)
            put("overlayDetailedScalePctL", c.overlayDetailedScalePctL)
            put("overlayCompactBgOpacityPct", c.overlayCompactBgOpacityPct)
            put("overlayExpandedBgOpacityPct", c.overlayExpandedBgOpacityPct)
            put("overlayDetailedBgOpacityPct", c.overlayDetailedBgOpacityPct)
            put("overlayCompactTextScalePct", c.overlayCompactTextScalePct)
            put("overlayExpandedTextScalePct", c.overlayExpandedTextScalePct)
            put("overlayDetailedTextScalePct", c.overlayDetailedTextScalePct)
            put("overlayCompactXPm", c.overlayCompactXPm)
            put("overlayCompactYPm", c.overlayCompactYPm)
            put("overlayExpandedXPm", c.overlayExpandedXPm)
            put("overlayExpandedYPm", c.overlayExpandedYPm)
            put("overlayDetailedXPm", c.overlayDetailedXPm)
            put("overlayDetailedYPm", c.overlayDetailedYPm)
            put("overlayCompactXPmL", c.overlayCompactXPmL)
            put("overlayCompactYPmL", c.overlayCompactYPmL)
            put("overlayExpandedXPmL", c.overlayExpandedXPmL)
            put("overlayExpandedYPmL", c.overlayExpandedYPmL)
            put("overlayDetailedXPmL", c.overlayDetailedXPmL)
            put("overlayDetailedYPmL", c.overlayDetailedYPmL)
            put("overlayX", c.overlayX)
            put("overlayY", c.overlayY)
            put("ramPinMax", c.ramPinMax)
            put("ramPinGameOnly", c.ramPinGameOnly)
            put("safetyFloorPct", c.safetyFloorPct.toDouble())
            put("selectedTempSensorPath", c.selectedTempSensorPath)
            put("selectedCpuTempSensorPath", c.selectedCpuTempSensorPath ?: "")
            put("selectedGpuTempSensorPath", c.selectedGpuTempSensorPath ?: "")
            put("modeOverride", c.modeOverride.name)
            put("normalMode", modeToJson(c.normalMode))
            put("gameMode", modeToJson(c.gameMode))
            put("tempThrottle", JSONObject().apply {
                put("enabled", c.tempThrottle.enabled)
                put("startTempC", c.tempThrottle.startTempC.toDouble())
                put("fullTempC", c.tempThrottle.fullTempC.toDouble())
                put("cpuMaxReductionPct", c.tempThrottle.cpuMaxReductionPct.toDouble())
                put("gpuMaxReductionPct", c.tempThrottle.gpuMaxReductionPct.toDouble())
                put("curveShape", c.tempThrottle.curveShape.name)
                put("reactionSpeed", c.tempThrottle.reactionSpeed.toDouble())
                put("hysteresisC", c.tempThrottle.hysteresisC.toDouble())
                put("chargingAware", c.tempThrottle.chargingAware)
                put("chargingStartOffsetC", c.tempThrottle.chargingStartOffsetC.toDouble())
                put("zoneAware", c.tempThrottle.zoneAware)
                put("componentStartC", c.tempThrottle.componentStartC.toDouble())
                put("cpuCutoffC", c.tempThrottle.cpuCutoffC.toDouble())
                put("gpuCutoffC", c.tempThrottle.gpuCutoffC.toDouble())
                put("agreementEnabled", c.tempThrottle.agreementEnabled)
                put("agreementBlend", c.tempThrottle.agreementBlend.toDouble())
                put("predictEnabled", c.tempThrottle.predictEnabled)
                put("predictLeadS", c.tempThrottle.predictLeadS.toDouble())
            })
            put("powerThrottle", JSONObject().apply {
                put("enabled", c.powerThrottle.enabled)
                put("limitWatts", c.powerThrottle.limitWatts.toDouble())
                put("sustainMs", c.powerThrottle.sustainMs)
                put("stepPct", c.powerThrottle.stepPct.toDouble())
                put("releaseStepPct", c.powerThrottle.releaseStepPct.toDouble())
                put("averagingSamples", c.powerThrottle.averagingSamples)
                put("unitScale", c.powerThrottle.unitScale.name)
                put("polarity", c.powerThrottle.polarity.name)
                put("componentAware", c.powerThrottle.componentAware)
                put("smoothPowerLimit", c.powerThrottle.smoothPowerLimit)
                put("budgetAware", c.powerThrottle.budgetAware)
                put("budgetMaxOverPct", c.powerThrottle.budgetMaxOverPct.toDouble())
                put("powerAwareSplit", c.powerThrottle.powerAwareSplit)
                put("smartPowerPriority", c.powerThrottle.smartPowerPriority)
            })
            put("powerModelLearningEnabled", c.powerModelLearningEnabled)
            put("efficiencyLearningEnabled", c.efficiencyLearningEnabled)
            put("efficiencyMode", c.efficiencyMode.name)
            put("orchBgScope", c.orchBgScope)
            put("orchBgThresholdPct", c.orchBgThresholdPct)
            put("orchPinHogs", c.orchPinHogs)
            put("orchPinPolicy", c.orchPinPolicy)
            put("orchHogPct", c.orchHogPct)
            put("launcherPinEnabled", c.launcherPinEnabled)
            put("launcherPinCores", JSONArray().apply { c.launcherPinCores.sorted().forEach { put(it) } })
            put("bgUserDemoteEnabled", c.bgUserDemoteEnabled)
            put("bgUserDemoteNice", c.bgUserDemoteNice)
            put("hwcPriorityEnabled", c.hwcPriorityEnabled)
            put("hwcPriorityNice", c.hwcPriorityNice)
            put("systemUiPriorityEnabled", c.systemUiPriorityEnabled)
            put("systemUiPriorityNice", c.systemUiPriorityNice)
            put("framePacerEnabled", c.framePacerEnabled)
            put("framePacerNice", c.framePacerNice)
            put("framePacerNiceStep", c.framePacerNiceStep)
            put("framePacerNiceFloor", c.framePacerNiceFloor)
            put("framePacerUclamp", c.framePacerUclamp)
            put("framePacerUclampMin", c.framePacerUclampMin)
            put("framePacerAffinity", c.framePacerAffinity)
            put("framePacerMaxThreads", c.framePacerMaxThreads)
            put("framePacerHoldMs", c.framePacerHoldMs)
            put("framePacerDecayMs", c.framePacerDecayMs)
            put("framePacerCooldownMs", c.framePacerCooldownMs)
            put("framePacerDutyPct", c.framePacerDutyPct)
            put("framePacerVerboseLogging", c.framePacerVerboseLogging)
            put("minConfidencePct", c.minConfidencePct)
            put("smoothMinConfidencePct", c.smoothMinConfidencePct)
            put("smoothSliceMs", c.smoothSliceMs)
            put("smoothSliceAuto", c.smoothSliceAuto)
            put("smoothFixDrift", c.smoothFixDrift)
            put("smoothLearnedSlices", c.smoothLearnedSlices)
            put("explorationRate", c.explorationRate.name)
            put("batteryEstimationEnabled", c.batteryEstimationEnabled)
            put("batteryDesignCapacityOverrideMah", c.batteryDesignCapacityOverrideMah)
            val gamesArr = JSONArray()
            c.gamePackages.sorted().forEach { gamesArr.put(it) }
            put("gamePackages", gamesArr)
            put("smartAppProfilesEnabled", c.smartAppProfilesEnabled)
            put("smartAppMode", c.smartAppMode.name)
            put("adaptiveRefreshEnabled", c.adaptiveRefreshEnabled)
            put("adaptiveIdleHz", c.adaptiveIdleHz)
            put("adaptiveActiveHz", c.adaptiveActiveHz)
            put("adaptiveIdleDelayMs", c.adaptiveIdleDelayMs)
            put("screenOffAnalysisEnabled", c.screenOffAnalysisEnabled)
            put("gameHud", JSONObject().apply {
                val h = c.gameHud
                put("crosshairEnabled", h.crosshairEnabled)
                put("crosshairStyle", h.crosshairStyle.name)
                put("crosshairColor", h.crosshairColor)
                put("crosshairSizeDp", h.crosshairSizeDp)
                put("crosshairThicknessDp", h.crosshairThicknessDp)
                put("crosshairGapDp", h.crosshairGapDp)
                put("crosshairOpacityPct", h.crosshairOpacityPct)
                put("crosshairOutline", h.crosshairOutline)
                put("crosshairOffsetXDp", h.crosshairOffsetXDp)
                put("crosshairOffsetYDp", h.crosshairOffsetYDp)
                put("crosshairGameOnly", h.crosshairGameOnly)
                put("filterEnabled", h.filterEnabled)
                put("filterTintColor", h.filterTintColor)
                put("filterTintPct", h.filterTintPct)
                put("filterWarmthPct", h.filterWarmthPct)
                put("filterDimPct", h.filterDimPct)
                put("filterGameOnly", h.filterGameOnly)
                put("touchThrough", h.touchThrough)
                put("quickPanelEnabled", h.quickPanelEnabled)
                put("quickPanelRight", h.quickPanelRight)
                put("quickPanelYPermille", h.quickPanelYPermille)
                put("hudStyle", h.hudStyle.name)
                put("notifSuppressMode", h.notifSuppressMode.name)
                put("brightnessLockEnabled", h.brightnessLockEnabled)
                put("brightnessKeepCurrent", h.brightnessKeepCurrent)
                put("brightnessLockPct", h.brightnessLockPct)
                put("ramCleanOnGameStart", h.ramCleanOnGameStart)
                put("ramCleanDropCaches", h.ramCleanDropCaches)
                put("color", JSONObject().apply {
                    val k = h.color
                    put("enabled", k.enabled); put("gameOnly", k.gameOnly); put("presetId", k.presetId)
                    put("contrastPct", k.contrastPct); put("saturationPct", k.saturationPct)
                    put("brightnessPct", k.brightnessPct); put("warmth", k.warmth)
                    put("redPct", k.redPct); put("greenPct", k.greenPct); put("bluePct", k.bluePct); put("method", k.method); put("warned", k.warned)
                })
            })
            put("afterburn", JSONObject().apply {
                put("enabled", c.afterburn.enabled)
                put("strength", c.afterburn.strength.name)
                put("thermalConditionEnabled", c.afterburn.thermalConditionEnabled)
                put("thermalMarginC", c.afterburn.thermalMarginC.toDouble())
                put("batteryConditionEnabled", c.afterburn.batteryConditionEnabled)
                put("batteryThresholdPct", c.afterburn.batteryThresholdPct)
                put("voltageSagEnabled", c.afterburn.voltageSagEnabled)
                put("toast", c.afterburn.toastEnabled)
            })
            val boostArr = JSONArray()
            c.boostPackages.sorted().forEach { boostArr.put(it) }
            put("boostPackages", boostArr)
            put("boostStrengthByPkg", JSONObject().apply {
                c.boostStrengthByPkg.toSortedMap().forEach { (pkg, st) -> put(pkg, st.name) }
            })
            put("stutterHunter", JSONObject().apply {
                put("enabled", c.stutterHunter.enabled)
                put("mode", c.stutterHunter.mode.name)
                put("dipPct", c.stutterHunter.dipPct)
                put("cpuThresholdPct", c.stutterHunter.cpuThresholdPct)
                val wlArr = JSONArray()
                c.stutterHunter.whitelist.sorted().forEach { wlArr.put(it) }
                put("whitelist", wlArr)
            })
            put("gameThreadController", JSONObject().apply {
                put("enabled", c.gameThreadController.enabled)
                put("autoClassify", c.gameThreadController.autoClassify)
                put("selectedGamePackage", c.gameThreadController.selectedGamePackage)
                if (c.gameThreadController.lastObservedGamePackage.isNotBlank()) {
                    put("lastObservedGamePackage", c.gameThreadController.lastObservedGamePackage)
                }
                val mapArr = JSONArray()
                val patternMap = JSONObject()
                c.gameThreadController.mappings.forEach { m ->
                    val normalizedMask = GameThreadLogic.normalizeStoredHexMask(m.cpuMask) ?: m.cpuMask.trim()
                    mapArr.put(JSONObject().apply {
                        put("pattern", m.pattern)
                        put("cpuMask", normalizedMask)
                        put("exactMatch", m.exactMatch)
                        if (m.packageName.isNotBlank()) put("packageName", m.packageName)
                    })
                    if (m.pattern.isNotBlank() && normalizedMask.isNotBlank() && !patternMap.has(m.pattern)) {
                        patternMap.put(m.pattern, normalizedMask)
                    }
                }
                put("mappings", mapArr)
                put("threadMaskMap", patternMap)
                val histObj = JSONObject()
                c.gameThreadController.threadHistory.toSortedMap().forEach { (pkg, record) ->
                    val cleanPkg = pkg.trim()
                    if (cleanPkg.isEmpty()) return@forEach
                    val tArr = JSONArray()
                    record.threads.forEach { entry ->
                        val tName = entry.threadName.trim()
                        if (tName.isNotEmpty()) {
                            tArr.put(JSONObject().apply {
                                put("threadName", tName)
                                put("lastKnownTid", entry.lastKnownTid.coerceAtLeast(0))
                                put("lastObservedAtMs", entry.lastObservedAtMs.coerceAtLeast(0L))
                                put("observationCount", entry.observationCount.coerceAtLeast(1))
                            })
                        }
                    }
                    histObj.put(cleanPkg, JSONObject().apply {
                        put("packageName", record.packageName.ifBlank { cleanPkg })
                        if (record.displayName.isNotBlank()) put("displayName", record.displayName)
                        if (record.lastProcessName.isNotBlank()) put("lastProcessName", record.lastProcessName)
                        put("lastObservedAtMs", record.lastObservedAtMs.coerceAtLeast(0L))
                        put("threads", tArr)
                    })
                }
                put("threadHistory", histObj)
            })
            put("scoreWeights", JSONObject().apply {
                put("p5FpsPct", c.scoreWeights.p5FpsPct)
                put("avgFpsPct", c.scoreWeights.avgFpsPct)
                put("fpsPerWattPct", c.scoreWeights.fpsPerWattPct)
                put("tempPct", c.scoreWeights.tempPct)
                put("stabilityPct", c.scoreWeights.stabilityPct)
                putFinite("tempThresholdC", c.scoreWeights.tempThresholdC)
            })
            val pgObj = JSONObject()
            c.perGameProfiles.toSortedMap().forEach { (pkg, prof) ->
                if (pkg.isNotBlank() && !prof.isEmpty) {
                    pgObj.put(pkg, perGameProfileToJson(prof))
                }
            }
            put("perGameProfiles", pgObj)
            val atObj = JSONObject()
            c.autoTuneByPkg.toSortedMap().forEach { (pkg, st) ->
                if (pkg.isNotBlank()) {
                    atObj.put(pkg, autoTuneStateToJson(st))
                }
            }
            put("autoTuneByPkg", atObj)
        }
    }

    private fun JSONObject.putFinite(key: String, value: Float) {
        if (value.isFinite()) put(key, value.toDouble())
    }

    private fun perGameProfileToJson(p: PerGameProfile): JSONObject = JSONObject().apply {
        p.headroomPct?.let { putFinite("headroomPct", it) }
        p.rampUpSpeed?.let { putFinite("rampUpSpeed", it) }
        p.rampDownSpeed?.let { putFinite("rampDownSpeed", it) }
        p.gpuHeadroomPct?.let { putFinite("gpuHeadroomPct", it) }
        p.gpuRampUpSpeed?.let { putFinite("gpuRampUpSpeed", it) }
        p.gpuRampDownSpeed?.let { putFinite("gpuRampDownSpeed", it) }
        p.cpuRangesKhz?.let { m ->
            val cpuObj = JSONObject()
            m.forEach { (id, r) ->
                cpuObj.put(id.toString(), JSONObject().apply {
                    put("minKhz", r.minKhz)
                    put("maxKhz", r.maxKhz)
                })
            }
            put("cpuRangesKhz", cpuObj)
        }
        p.gpuRangeKhz?.let { r ->
            put("gpuRangeKhz", JSONObject().apply {
                put("minKhz", r.minKhz)
                put("maxKhz", r.maxKhz)
            })
        }
        p.powerLimitWatts?.let { putFinite("powerLimitWatts", it) }
        p.tempStartC?.let { putFinite("tempStartC", it) }
        p.tempFullC?.let { putFinite("tempFullC", it) }
        p.afterburnStrength?.let { put("afterburnStrength", it.name) }
    }

    private fun trialRecordToJson(t: AutoTuneTrialRecord): JSONObject = JSONObject().apply {
        put("trialId", t.trialId)
        put("timestampMs", t.timestampMs)
        put("sessionFileName", t.sessionFileName)
        t.param?.let { put("param", it.name) }
        put("oldValue", t.oldValue)
        put("newValue", t.newValue)
        putFinite("score", t.score)
        putFinite("baselineScore", t.baselineScore)
        putFinite("bestScoreBefore", t.bestScoreBefore)
        putFinite("avgFps", t.avgFps)
        putFinite("p5Fps", t.p5Fps)
        putFinite("avgWatts", t.avgWatts)
        putFinite("maxTempC", t.maxTempC)
        put("status", t.status.name)
        put("reason", t.reason)
        put("reasonCode", t.reasonCode)
        put("candidateKey", t.candidateKey)
    }

    private fun autoTuneStateToJson(st: PerGameAutoTuneState): JSONObject = JSONObject().apply {
        put("enabled", st.enabled)
        put("paused", st.paused)
        put("mode", st.mode.name)
        put("minSessionMinutes", st.minSessionMinutes)
        putFinite("rewardMarginPct", st.rewardMarginPct)
        put("lockedParams", JSONArray().apply { st.lockedParams.sortedBy { it.name }.forEach { put(it.name) } })
        put("baselineCaptured", st.baselineCaptured)
        if (!st.baselineProfile.isEmpty) put("baselineProfile", perGameProfileToJson(st.baselineProfile))
        st.userOriginalProfile?.let { if (!it.isEmpty) put("userOriginalProfile", perGameProfileToJson(it)) }
        if (!st.bestProfile.isEmpty) put("bestProfile", perGameProfileToJson(st.bestProfile))
        st.candidateProfile?.let { if (!it.isEmpty) put("candidateProfile", perGameProfileToJson(it)) }
        st.pendingCandidate?.let { pc ->
            put("pendingCandidate", JSONObject().apply {
                put("param", pc.param.name)
                put("direction", pc.direction)
                putFinite("value", pc.value)
                put("key", pc.key)
            })
        }
        put("pendingTrialId", st.pendingTrialId)
        st.pendingSuggestion?.let { put("pendingSuggestion", trialRecordToJson(it)) }
        putFinite("baselineScore", st.baselineScore)
        putFinite("baselineP5Fps", st.baselineP5Fps)
        putFinite("bestScore", st.bestScore)
        put("nextTrialId", st.nextTrialId)
        put("paramCursor", st.paramCursor)
        put("consecutiveNoImproveParams", st.consecutiveNoImproveParams)
        put("converged", st.converged)
        put("badCandidateKeys", JSONArray().apply { st.badCandidateKeys.sorted().forEach { put(it) } })
        put("triedCandidateKeys", JSONArray().apply { st.triedCandidateKeys.sorted().forEach { put(it) } })
        put("trials", JSONArray().apply { st.trials.takeLast(60).forEach { put(trialRecordToJson(it)) } })
    }

    private fun modeToJson(m: ModeProfile): JSONObject {
        return JSONObject().apply {
            val cpuObj = JSONObject()
            m.cpuRangesKhz.forEach { (id, range) ->
                cpuObj.put(id.toString(), JSONObject().apply {
                    put("minKhz", range.minKhz)
                    put("maxKhz", range.maxKhz)
                })
            }
            put("cpuRangesKhz", cpuObj)
            m.gpuRangeKhz?.let { g ->
                put("gpuRangeKhz", JSONObject().apply {
                    put("minKhz", g.minKhz)
                    put("maxKhz", g.maxKhz)
                })
            }
            put("headroomPct", m.headroomPct.toDouble())
            put("rampUpSpeed", m.rampUpSpeed.toDouble())
            put("rampDownSpeed", m.rampDownSpeed.toDouble())
            put("gpuHeadroomPct", m.gpuHeadroomPct.toDouble())
            put("gpuRampUpSpeed", m.gpuRampUpSpeed.toDouble())
            put("gpuRampDownSpeed", m.gpuRampDownSpeed.toDouble())
            put("launchBurstEnabled", m.launchBurstEnabled)
            put("launchBurstDurationMs", m.launchBurstDurationMs)
            put("launchSpikeThresholdPct", m.launchSpikeThresholdPct.toDouble())
            put("launchBurstBatteryGateEnabled", m.launchBurstBatteryGateEnabled)
            put("launchBurstMinBatteryPct", m.launchBurstMinBatteryPct)
            put("launchBurstTempGateEnabled", m.launchBurstTempGateEnabled)
            put("launchBurstMaxTempC", m.launchBurstMaxTempC.toDouble())
        }
    }

    private fun jsonToConfig(obj: JSONObject): GovernorConfig {
        val default = GovernorConfig()
        val games = mutableSetOf<String>()
        val gamesArr = obj.optJSONArray("gamePackages")
        if (gamesArr != null) {
            for (i in 0 until gamesArr.length()) {
                games.add(gamesArr.getString(i))
            }
        }
        val boostPkgs = mutableSetOf<String>()
        val boostArr = obj.optJSONArray("boostPackages")
        if (boostArr != null) {
            for (i in 0 until boostArr.length()) boostPkgs.add(boostArr.getString(i))
        }
        val boostStrengths = mutableMapOf<String, BoostStrength>()
        obj.optJSONObject("boostStrengthByPkg")?.let { o ->
            val keys = o.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                BoostStrength.values().firstOrNull { it.name == o.optString(pkg) }?.let { boostStrengths[pkg] = it }
            }
        }
        val ibObj = obj.optJSONObject("afterburn")
        val shObj = obj.optJSONObject("stutterHunter")
        val gtcObj = obj.optJSONObject("gameThreadController")
        val tObj = obj.optJSONObject("tempThrottle")
        val pObj = obj.optJSONObject("powerThrottle")

        val loadedDetailed = obj.optBoolean("overlayDetailed", default.overlayDetailed)
        val loadedExpanded = if (loadedDetailed) false else obj.optBoolean("overlayExpanded", default.overlayExpanded)

        return GovernorConfig(
            pollIntervalMs = obj.optLong("pollIntervalMs", default.pollIntervalMs).coerceIn(50L, 1000L),
            adaptivePollingEnabled = obj.optBoolean("adaptivePollingEnabled", default.adaptivePollingEnabled),
            cpuBaseGovernor = obj.optString("cpuBaseGovernor", default.cpuBaseGovernor).trim().ifBlank { "auto" },
            gpuBaseGovernor = obj.optString("gpuBaseGovernor", default.gpuBaseGovernor).trim().ifBlank { "auto" },
            adaptivePollMaxMs = obj.optLong("adaptivePollMaxMs", default.adaptivePollMaxMs)
                .coerceIn(PollPolicy.MIN_STRETCH_MS, PollPolicy.MAX_STRETCH_LIMIT_MS),
            uiFeedIntervalMs = obj.optInt("uiFeedIntervalMs", default.uiFeedIntervalMs).coerceIn(100, 2000),
            startOnBoot = obj.optBoolean("startOnBoot", default.startOnBoot),
            protectFromKillEnabled = obj.optBoolean("protectFromKillEnabled", default.protectFromKillEnabled),
            cpuLoadUsesBusiestCore = obj.optBoolean("cpuLoadUsesBusiestCore", default.cpuLoadUsesBusiestCore),
            screenOffSavingEnabled = obj.optBoolean("screenOffSavingEnabled", default.screenOffSavingEnabled),
            screenOffDelaySec = obj.optInt("screenOffDelaySec", default.screenOffDelaySec).coerceIn(0, 60),
            screenOffExemptMusic = obj.optBoolean("screenOffExemptMusic", default.screenOffExemptMusic),
            screenOffExemptCharging = obj.optBoolean("screenOffExemptCharging", default.screenOffExemptCharging),
            overlayEnabled = obj.optBoolean("overlayEnabled", default.overlayEnabled),
            overlayClickThrough = obj.optBoolean("overlayClickThrough", default.overlayClickThrough),
            overlayGameOnly = obj.optBoolean("overlayGameOnly", default.overlayGameOnly),
            overlayExpanded = loadedExpanded,
            overlayDetailed = loadedDetailed,
            overlayMinimal = obj.optBoolean("overlayMinimal", default.overlayMinimal),
            minimalOwnPeak = obj.optBoolean("minimalOwnPeak", default.minimalOwnPeak),
            minimalSizePct = obj.optInt("minimalSizePct", default.minimalSizePct).coerceIn(50, 250),
            minimalXPm = obj.optInt("minimalXPm", default.minimalXPm).coerceIn(0, 1000),
            minimalYPm = obj.optInt("minimalYPm", default.minimalYPm).coerceIn(0, 1000),
            minimalSizePctL = obj.optInt("minimalSizePctL", -1).let { if (it < 0) -1 else it.coerceIn(50, 250) },
            minimalXPmL = obj.optInt("minimalXPmL", -1).coerceIn(-1, 1000),
            minimalYPmL = obj.optInt("minimalYPmL", -1).coerceIn(-1, 1000),
            minimalBgPct = obj.optInt("minimalBgPct", default.minimalBgPct).coerceIn(0, 100),
            minimalPower = obj.optBoolean("minimalPower", default.minimalPower),
            minimalTemps = obj.optBoolean("minimalTemps", default.minimalTemps),
            minimalTempMode = obj.optInt("minimalTempMode", default.minimalTempMode).coerceIn(0, 2),
            fpsPill = obj.optBoolean("fpsPill", default.fpsPill),
            fpsPillGameOnly = obj.optBoolean("fpsPillGameOnly", default.fpsPillGameOnly),
            fpsPillLocked = obj.optBoolean("fpsPillLocked", default.fpsPillLocked),
            fpsPillSnap = obj.optBoolean("fpsPillSnap", default.fpsPillSnap),
            fpsPillSizePct = obj.optInt("fpsPillSizePct", default.fpsPillSizePct).coerceIn(60, 250),
            fpsPillBgPct = obj.optInt("fpsPillBgPct", default.fpsPillBgPct).coerceIn(0, 100),
            fpsPillFadeSec = obj.optInt("fpsPillFadeSec", default.fpsPillFadeSec).coerceIn(0, 60),
            fpsPillDimPct = obj.optInt("fpsPillDimPct", default.fpsPillDimPct).coerceIn(10, 90),
            fpsPillXPm = obj.optInt("fpsPillXPm", default.fpsPillXPm).coerceIn(0, 1000),
            fpsPillYPm = obj.optInt("fpsPillYPm", default.fpsPillYPm).coerceIn(0, 1000),
            fpsPillXPmL = obj.optInt("fpsPillXPmL", default.fpsPillXPmL).coerceIn(0, 1000),
            fpsPillYPmL = obj.optInt("fpsPillYPmL", default.fpsPillYPmL).coerceIn(0, 1000),
            overlayShowCpuGpuTemps = obj.optBoolean("overlayShowCpuGpuTemps", default.overlayShowCpuGpuTemps),
            overlayShowPing = obj.optBoolean("overlayShowPing", default.overlayShowPing),
            overlayShowRam = obj.optBoolean("overlayShowRam", default.overlayShowRam),
            overlayShowBattery = obj.optBoolean("overlayShowBattery", default.overlayShowBattery),
            overlayShowFpsSparkline = obj.optBoolean("overlayShowFpsSparkline", default.overlayShowFpsSparkline),
            fpsLightMode = obj.optBoolean("fpsLightMode", default.fpsLightMode),
            fpsCallbackOnly = obj.optBoolean("fpsCallbackOnly", default.fpsCallbackOnly),
            overlayRefreshMs = obj.optInt("overlayRefreshMs", default.overlayRefreshMs).coerceIn(100, 2000),
            overlayOpacityPct = obj.optInt("overlayOpacityPct", default.overlayOpacityPct).coerceIn(30, 100),
            overlayBgOpacityPct = obj.optInt("overlayBgOpacityPct", default.overlayBgOpacityPct).coerceIn(0, 100),
            overlayCompactScalePct = obj.optInt("overlayCompactScalePct", default.overlayCompactScalePct).coerceIn(25, 200),
            overlayExpandedScalePct = obj.optInt("overlayExpandedScalePct", default.overlayExpandedScalePct).coerceIn(25, 200),
            overlayCompactScalePctL = obj.optInt("overlayCompactScalePctL", default.overlayCompactScalePctL).let {
                if (it < 0) -1 else it.coerceIn(25, 200)
            },
            overlayExpandedScalePctL = obj.optInt("overlayExpandedScalePctL", default.overlayExpandedScalePctL).let {
                if (it < 0) -1 else it.coerceIn(25, 200)
            },
            overlayDetailedScalePct = obj.optInt("overlayDetailedScalePct", default.overlayDetailedScalePct).let {
                if (it < 0) -1 else it.coerceIn(25, 200)
            },
            overlayDetailedScalePctL = obj.optInt("overlayDetailedScalePctL", default.overlayDetailedScalePctL).let {
                if (it < 0) -1 else it.coerceIn(25, 200)
            },
            overlayCompactBgOpacityPct = obj.optInt("overlayCompactBgOpacityPct", default.overlayCompactBgOpacityPct).let {
                if (it < 0) -1 else it.coerceIn(0, 100)
            },
            overlayExpandedBgOpacityPct = obj.optInt("overlayExpandedBgOpacityPct", default.overlayExpandedBgOpacityPct).let {
                if (it < 0) -1 else it.coerceIn(0, 100)
            },
            overlayDetailedBgOpacityPct = obj.optInt("overlayDetailedBgOpacityPct", default.overlayDetailedBgOpacityPct).let {
                if (it < 0) -1 else it.coerceIn(0, 100)
            },
            overlayCompactTextScalePct = obj.optInt("overlayCompactTextScalePct", default.overlayCompactTextScalePct).coerceIn(70, 160),
            overlayExpandedTextScalePct = obj.optInt("overlayExpandedTextScalePct", default.overlayExpandedTextScalePct).coerceIn(70, 160),
            overlayDetailedTextScalePct = obj.optInt("overlayDetailedTextScalePct", default.overlayDetailedTextScalePct).coerceIn(70, 160),
            overlayCompactXPm = obj.optInt("overlayCompactXPm", default.overlayCompactXPm).coerceIn(0, 1000),
            overlayCompactYPm = obj.optInt("overlayCompactYPm", default.overlayCompactYPm).coerceIn(0, 1000),
            overlayExpandedXPm = obj.optInt("overlayExpandedXPm", default.overlayExpandedXPm).coerceIn(0, 1000),
            overlayExpandedYPm = obj.optInt("overlayExpandedYPm", default.overlayExpandedYPm).coerceIn(0, 1000),
            overlayDetailedXPm = obj.optInt("overlayDetailedXPm", default.overlayDetailedXPm).coerceIn(0, 1000),
            overlayDetailedYPm = obj.optInt("overlayDetailedYPm", default.overlayDetailedYPm).coerceIn(0, 1000),
            overlayCompactXPmL = obj.optInt("overlayCompactXPmL", obj.optInt("overlayCompactXPm", default.overlayCompactXPmL)).coerceIn(0, 1000),
            overlayCompactYPmL = obj.optInt("overlayCompactYPmL", obj.optInt("overlayCompactYPm", default.overlayCompactYPmL)).coerceIn(0, 1000),
            overlayExpandedXPmL = obj.optInt("overlayExpandedXPmL", obj.optInt("overlayExpandedXPm", default.overlayExpandedXPmL)).coerceIn(0, 1000),
            overlayExpandedYPmL = obj.optInt("overlayExpandedYPmL", obj.optInt("overlayExpandedYPm", default.overlayExpandedYPmL)).coerceIn(0, 1000),
            overlayDetailedXPmL = obj.optInt("overlayDetailedXPmL", obj.optInt("overlayDetailedXPm", default.overlayDetailedXPmL)).coerceIn(0, 1000),
            overlayDetailedYPmL = obj.optInt("overlayDetailedYPmL", obj.optInt("overlayDetailedYPm", default.overlayDetailedYPmL)).coerceIn(0, 1000),
            overlayX = obj.optInt("overlayX", default.overlayX),
            overlayY = obj.optInt("overlayY", default.overlayY),
            ramPinMax = obj.optBoolean("ramPinMax", default.ramPinMax),
            ramPinGameOnly = obj.optBoolean("ramPinGameOnly", default.ramPinGameOnly),
            safetyFloorPct = obj.optDouble("safetyFloorPct", default.safetyFloorPct.toDouble()).toFloat().coerceIn(5f, 95f),
            selectedTempSensorPath = obj.optString("selectedTempSensorPath", ""),
            selectedCpuTempSensorPath = obj.optString("selectedCpuTempSensorPath", "").trim().takeIf { it.isNotEmpty() },
            selectedGpuTempSensorPath = obj.optString("selectedGpuTempSensorPath", "").trim().takeIf { it.isNotEmpty() },
            modeOverride = enumOrDefault(obj.optString("modeOverride"), ModeOverride.AUTO),
            normalMode = obj.optJSONObject("normalMode")?.let { jsonToMode(it, default.normalMode) } ?: default.normalMode,
            gameMode = obj.optJSONObject("gameMode")?.let { jsonToMode(it, default.gameMode) } ?: default.gameMode,
            tempThrottle = if (tObj != null) TempThrottleConfig(
                enabled = tObj.optBoolean("enabled", true),
                startTempC = tObj.optDouble("startTempC", 42.0).toFloat(),
                fullTempC = tObj.optDouble("fullTempC", 56.0).toFloat(),
                cpuMaxReductionPct = tObj.optDouble("cpuMaxReductionPct", 55.0).toFloat(),
                gpuMaxReductionPct = tObj.optDouble("gpuMaxReductionPct", 65.0).toFloat(),
                curveShape = enumOrDefault(tObj.optString("curveShape"), ThrottleCurveShape.LINEAR),
                reactionSpeed = tObj.optDouble("reactionSpeed", 0.35).toFloat(),
                hysteresisC = tObj.optDouble("hysteresisC", 2.0).toFloat(),
                chargingAware = tObj.optBoolean("chargingAware", false),
                chargingStartOffsetC = tObj.optDouble("chargingStartOffsetC", 2.0).toFloat().coerceIn(0f, 5f),
                zoneAware = tObj.optBoolean("zoneAware", true),
                componentStartC = tObj.optDouble("componentStartC", 70.0).toFloat().coerceIn(40f, 90f),
                cpuCutoffC = tObj.optDouble("cpuCutoffC", 90.0).toFloat().coerceIn(70f, 95f),
                gpuCutoffC = tObj.optDouble("gpuCutoffC", 90.0).toFloat().coerceIn(70f, 95f),
                agreementEnabled = tObj.optBoolean("agreementEnabled", true),
                agreementBlend = tObj.optDouble("agreementBlend", 0.4).toFloat().coerceIn(0f, 1f),
                predictEnabled = tObj.optBoolean("predictEnabled", true),
                predictLeadS = tObj.optDouble("predictLeadS", 60.0).toFloat().coerceIn(20f, 120f)
            ) else default.tempThrottle,
            powerThrottle = if (pObj != null) PowerThrottleConfig(
                enabled = pObj.optBoolean("enabled", true),
                limitWatts = pObj.optDouble("limitWatts", 6.0).toFloat(),
                sustainMs = pObj.optLong("sustainMs", 2000L),
                stepPct = pObj.optDouble("stepPct", 3.0).toFloat(),
                releaseStepPct = pObj.optDouble("releaseStepPct", 1.0).toFloat(),
                averagingSamples = pObj.optInt("averagingSamples", 10).coerceIn(2, 40),
                unitScale = enumOrDefault(pObj.optString("unitScale"), PowerUnitScale.AUTO),
                polarity = enumOrDefault(pObj.optString("polarity"), PowerPolarity.AUTO_ABS),
                componentAware = pObj.optBoolean("componentAware", true),
                smoothPowerLimit = pObj.optBoolean("smoothPowerLimit", false),
                budgetAware = pObj.optBoolean("budgetAware", true),
                budgetMaxOverPct = pObj.optDouble("budgetMaxOverPct", 25.0).toFloat().coerceIn(0f, 50f),
                powerAwareSplit = pObj.optBoolean("powerAwareSplit", true),
                smartPowerPriority = pObj.optBoolean("smartPowerPriority", false)
            ) else default.powerThrottle,
            powerModelLearningEnabled = obj.optBoolean("powerModelLearningEnabled", default.powerModelLearningEnabled),
            efficiencyLearningEnabled = obj.optBoolean("efficiencyLearningEnabled", default.efficiencyLearningEnabled),
            efficiencyMode = enumOrDefault(obj.optString("efficiencyMode"), default.efficiencyMode),
            orchBgScope = obj.optInt("orchBgScope", default.orchBgScope).coerceIn(0, 2),
            orchBgThresholdPct = obj.optInt("orchBgThresholdPct", default.orchBgThresholdPct).coerceIn(5, 40),
            orchPinHogs = obj.optBoolean("orchPinHogs", default.orchPinHogs),
            orchPinPolicy = obj.optInt("orchPinPolicy", default.orchPinPolicy),
            orchHogPct = obj.optInt("orchHogPct", default.orchHogPct).coerceIn(20, 100),
            launcherPinEnabled = obj.optBoolean("launcherPinEnabled", default.launcherPinEnabled),
            launcherPinCores = obj.optJSONArray("launcherPinCores")?.let { arr ->
                val cores = linkedSetOf<Int>()
                for (i in 0 until arr.length()) {
                    val cpu = arr.optInt(i, -1)
                    if (cpu in 0..7) cores.add(cpu)
                }
                cores
            } ?: default.launcherPinCores,
            bgUserDemoteEnabled = obj.optBoolean("bgUserDemoteEnabled", default.bgUserDemoteEnabled),
            bgUserDemoteNice = obj.optInt("bgUserDemoteNice", default.bgUserDemoteNice).coerceIn(1, 19),
            hwcPriorityEnabled = obj.optBoolean("hwcPriorityEnabled", default.hwcPriorityEnabled),
            hwcPriorityNice = obj.optInt("hwcPriorityNice", default.hwcPriorityNice).coerceIn(-20, -1),
            systemUiPriorityEnabled = obj.optBoolean("systemUiPriorityEnabled", default.systemUiPriorityEnabled),
            systemUiPriorityNice = obj.optInt("systemUiPriorityNice", default.systemUiPriorityNice).coerceIn(-20, -1),
            framePacerEnabled = obj.optBoolean("framePacerEnabled", default.framePacerEnabled),
            framePacerNice = obj.optInt("framePacerNice", default.framePacerNice).coerceIn(-10, -1),
            framePacerNiceStep = obj.optInt("framePacerNiceStep", default.framePacerNiceStep).coerceIn(1, 4),
            framePacerNiceFloor = obj.optInt("framePacerNiceFloor", default.framePacerNiceFloor).coerceIn(-10, -1),
            framePacerUclamp = obj.optBoolean("framePacerUclamp", default.framePacerUclamp),
            framePacerUclampMin = obj.optInt("framePacerUclampMin", default.framePacerUclampMin).coerceIn(0, 1024),
            framePacerAffinity = obj.optBoolean("framePacerAffinity", default.framePacerAffinity),
            framePacerMaxThreads = obj.optInt("framePacerMaxThreads", default.framePacerMaxThreads).coerceIn(1, 16),
            framePacerHoldMs = obj.optLong("framePacerHoldMs", default.framePacerHoldMs).coerceIn(100L, 5_000L),
            framePacerDecayMs = obj.optLong("framePacerDecayMs", default.framePacerDecayMs).coerceIn(100L, 10_000L),
            framePacerCooldownMs = obj.optLong("framePacerCooldownMs", default.framePacerCooldownMs).coerceIn(0L, 5_000L),
            framePacerDutyPct = obj.optInt("framePacerDutyPct", default.framePacerDutyPct).coerceIn(10, 100),
            framePacerVerboseLogging = obj.optBoolean("framePacerVerboseLogging", default.framePacerVerboseLogging),
            minConfidencePct = obj.optInt("minConfidencePct", default.minConfidencePct).coerceIn(20, 95),
            smoothMinConfidencePct = obj.optInt("smoothMinConfidencePct", default.smoothMinConfidencePct).coerceIn(10, 95),
            smoothSliceMs = obj.optInt("smoothSliceMs", default.smoothSliceMs).coerceIn(30, 400),
            smoothSliceAuto = obj.optBoolean("smoothSliceAuto", default.smoothSliceAuto),
            smoothFixDrift = obj.optBoolean("smoothFixDrift", default.smoothFixDrift),
            smoothLearnedSlices = obj.optString("smoothLearnedSlices", default.smoothLearnedSlices),
            explorationRate = enumOrDefault(obj.optString("explorationRate"), default.explorationRate),
            batteryEstimationEnabled = obj.optBoolean("batteryEstimationEnabled", default.batteryEstimationEnabled),
            batteryDesignCapacityOverrideMah = obj.optInt("batteryDesignCapacityOverrideMah", default.batteryDesignCapacityOverrideMah).coerceAtLeast(0),
            gamePackages = games,
            smartAppProfilesEnabled = obj.optBoolean("smartAppProfilesEnabled", default.smartAppProfilesEnabled),
            smartAppMode = enumOrDefault(obj.optString("smartAppMode"), default.smartAppMode),
            adaptiveRefreshEnabled = obj.optBoolean("adaptiveRefreshEnabled", default.adaptiveRefreshEnabled),
            adaptiveIdleHz = obj.optInt("adaptiveIdleHz", default.adaptiveIdleHz).coerceIn(0, 360),
            adaptiveActiveHz = obj.optInt("adaptiveActiveHz", default.adaptiveActiveHz).coerceIn(0, 360),
            adaptiveIdleDelayMs = obj.optInt("adaptiveIdleDelayMs", default.adaptiveIdleDelayMs).coerceIn(500, 5000),
            screenOffAnalysisEnabled = obj.optBoolean("screenOffAnalysisEnabled", default.screenOffAnalysisEnabled),
            afterburn = if (ibObj != null) AfterburnConfig(
                enabled = ibObj.optBoolean("enabled", false),
                strength = enumOrDefault(ibObj.optString("strength"), BoostStrength.MEDIUM),
                thermalConditionEnabled = ibObj.optBoolean("thermalConditionEnabled", true),
                thermalMarginC = ibObj.optDouble("thermalMarginC", 5.0).toFloat().coerceIn(3f, 8f),
                batteryConditionEnabled = ibObj.optBoolean("batteryConditionEnabled", true),
                batteryThresholdPct = ibObj.optInt("batteryThresholdPct", 40).coerceIn(10, 90),
                voltageSagEnabled = ibObj.optBoolean("voltageSagEnabled", true),
                toastEnabled = ibObj.optBoolean("toast", true)
            ) else default.afterburn,
            boostPackages = boostPkgs,
            boostStrengthByPkg = boostStrengths,
            stutterHunter = if (shObj != null) {
                val wl = mutableSetOf<String>()
                val wlArr = shObj.optJSONArray("whitelist")
                if (wlArr != null) {
                    for (i in 0 until wlArr.length()) {
                        val pkg = wlArr.optString(i).trim()
                        if (pkg.isNotEmpty()) wl.add(pkg)
                    }
                }
                StutterHunterConfig(
                    enabled = shObj.optBoolean("enabled", false),
                    mode = enumOrDefault(shObj.optString("mode"), StutterHunterMode.NOTIFY),
                    dipPct = shObj.optInt("dipPct", 75).coerceIn(60, 90),
                    cpuThresholdPct = shObj.optInt("cpuThresholdPct", 15).coerceIn(10, 40),
                    whitelist = wl
                )
            } else default.stutterHunter,
            gameThreadController = parseGameThreadControllerConfig(gtcObj),
            perGameProfiles = parsePerGameProfiles(obj.optJSONObject("perGameProfiles")),
            autoTuneByPkg = parseAutoTuneMap(obj.optJSONObject("autoTuneByPkg")),
            scoreWeights = parseScoreWeights(obj.optJSONObject("scoreWeights")),
            gameHud = parseGameHud(obj.optJSONObject("gameHud"))
        )
    }

    private fun parseGameHud(o: JSONObject?): GameHudConfig {
        val d = GameHudConfig()
        if (o == null) return d
        return GameHudConfig(
            crosshairEnabled = o.optBoolean("crosshairEnabled", d.crosshairEnabled),
            crosshairStyle = enumOrDefault(o.optString("crosshairStyle"), d.crosshairStyle),
            crosshairColor = o.optInt("crosshairColor", d.crosshairColor),
            crosshairSizeDp = o.optInt("crosshairSizeDp", d.crosshairSizeDp).coerceIn(6, 60),
            crosshairThicknessDp = o.optInt("crosshairThicknessDp", d.crosshairThicknessDp).coerceIn(1, 6),
            crosshairGapDp = o.optInt("crosshairGapDp", d.crosshairGapDp).coerceIn(0, 16),
            crosshairOpacityPct = o.optInt("crosshairOpacityPct", d.crosshairOpacityPct).coerceIn(20, 100),
            crosshairOutline = o.optBoolean("crosshairOutline", d.crosshairOutline),
            crosshairOffsetXDp = o.optInt("crosshairOffsetXDp", d.crosshairOffsetXDp).coerceIn(-150, 150),
            crosshairOffsetYDp = o.optInt("crosshairOffsetYDp", d.crosshairOffsetYDp).coerceIn(-150, 150),
            crosshairGameOnly = o.optBoolean("crosshairGameOnly", d.crosshairGameOnly),
            filterEnabled = o.optBoolean("filterEnabled", d.filterEnabled),
            filterTintColor = o.optInt("filterTintColor", d.filterTintColor),
            filterTintPct = o.optInt("filterTintPct", d.filterTintPct).coerceIn(0, 60),
            filterWarmthPct = o.optInt("filterWarmthPct", d.filterWarmthPct).coerceIn(0, 100),
            filterDimPct = o.optInt("filterDimPct", d.filterDimPct).coerceIn(0, 70),
            filterGameOnly = o.optBoolean("filterGameOnly", d.filterGameOnly),
            touchThrough = o.optBoolean("touchThrough", d.touchThrough),
            quickPanelEnabled = o.optBoolean("quickPanelEnabled", d.quickPanelEnabled),
            quickPanelRight = o.optBoolean("quickPanelRight", d.quickPanelRight),
            quickPanelYPermille = o.optInt("quickPanelYPermille", d.quickPanelYPermille).coerceIn(0, 1000),
            hudStyle = enumOrDefault(o.optString("hudStyle"), d.hudStyle),
            notifSuppressMode = enumOrDefault(o.optString("notifSuppressMode"), d.notifSuppressMode),
            brightnessLockEnabled = o.optBoolean("brightnessLockEnabled", d.brightnessLockEnabled),
            brightnessKeepCurrent = o.optBoolean("brightnessKeepCurrent", d.brightnessKeepCurrent),
            brightnessLockPct = o.optInt("brightnessLockPct", d.brightnessLockPct).coerceIn(5, 100),
            ramCleanOnGameStart = o.optBoolean("ramCleanOnGameStart", d.ramCleanOnGameStart),
            ramCleanDropCaches = o.optBoolean("ramCleanDropCaches", d.ramCleanDropCaches),
            color = parseColorMatrix(o.optJSONObject("color"))
        )
    }

    private fun parseColorMatrix(o: JSONObject?): com.example.model.ColorMatrixConfig {
        val d = com.example.model.ColorMatrixConfig()
        if (o == null) return d
        return com.example.model.ColorMatrixConfig(
            enabled = o.optBoolean("enabled", d.enabled),
            gameOnly = o.optBoolean("gameOnly", d.gameOnly),
            presetId = o.optString("presetId", d.presetId),
            contrastPct = o.optInt("contrastPct", d.contrastPct).coerceIn(50, 200),
            saturationPct = o.optInt("saturationPct", d.saturationPct).coerceIn(0, 250),
            brightnessPct = o.optInt("brightnessPct", d.brightnessPct).coerceIn(-50, 50),
            warmth = o.optInt("warmth", d.warmth).coerceIn(-100, 100),
            redPct = o.optInt("redPct", d.redPct).coerceIn(50, 150),
            greenPct = o.optInt("greenPct", d.greenPct).coerceIn(50, 150),
            bluePct = o.optInt("bluePct", d.bluePct).coerceIn(50, 150),
            method = o.optInt("method", d.method).coerceIn(1, 3),
            warned = o.optBoolean("warned", d.warned)
        )
    }

    private fun parseScoreWeights(obj: JSONObject?): CompositeScoreWeights {
        if (obj == null) return CompositeScoreWeights()
        return CompositeScoreWeights(
            p5FpsPct = obj.optInt("p5FpsPct", 35).coerceIn(0, 100),
            avgFpsPct = obj.optInt("avgFpsPct", 25).coerceIn(0, 100),
            fpsPerWattPct = obj.optInt("fpsPerWattPct", 20).coerceIn(0, 100),
            tempPct = obj.optInt("tempPct", 10).coerceIn(0, 100),
            stabilityPct = obj.optInt("stabilityPct", 10).coerceIn(0, 100),
            tempThresholdC = obj.optDouble("tempThresholdC", 45.0).toFloat().coerceIn(30f, 70f)
        )
    }

    private fun parsePerGameProfiles(obj: JSONObject?): Map<String, PerGameProfile> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, PerGameProfile>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val pkg = keys.next().trim()
            if (pkg.isEmpty()) continue
            val pObj = obj.optJSONObject(pkg) ?: continue
            val prof = jsonToPerGameProfile(pObj)
            if (!prof.isEmpty) out[pkg] = prof
        }
        return out
    }

    private fun jsonToPerGameProfile(obj: JSONObject?): PerGameProfile {
        if (obj == null) return PerGameProfile()
        fun optFloat(k: String): Float? = if (obj.has(k) && !obj.isNull(k)) obj.optDouble(k, Double.NaN).toFloat().takeIf { it.isFinite() } else null
        val cpuObj = obj.optJSONObject("cpuRangesKhz")
        val cpuRanges = if (cpuObj != null) {
            val map = LinkedHashMap<Int, FreqRange>()
            cpuObj.keys().forEach { key ->
                val id = key.toIntOrNull() ?: return@forEach
                val r = cpuObj.optJSONObject(key) ?: return@forEach
                map[id] = FreqRange(r.optLong("minKhz"), r.optLong("maxKhz"))
            }
            map
        } else null
        val gpuRange = obj.optJSONObject("gpuRangeKhz")?.let {
            FreqRange(it.optLong("minKhz"), it.optLong("maxKhz"))
        }
        val abStr = obj.optString("afterburnStrength", "").let { name ->
            BoostStrength.values().firstOrNull { it.name == name }
        }
        return PerGameProfile(
            headroomPct = optFloat("headroomPct"),
            rampUpSpeed = optFloat("rampUpSpeed"),
            rampDownSpeed = optFloat("rampDownSpeed"),
            gpuHeadroomPct = optFloat("gpuHeadroomPct"),
            gpuRampUpSpeed = optFloat("gpuRampUpSpeed"),
            gpuRampDownSpeed = optFloat("gpuRampDownSpeed"),
            cpuRangesKhz = cpuRanges,
            gpuRangeKhz = gpuRange,
            powerLimitWatts = optFloat("powerLimitWatts"),
            tempStartC = optFloat("tempStartC"),
            tempFullC = optFloat("tempFullC"),
            afterburnStrength = abStr
        )
    }

    private fun jsonToTrialRecord(obj: JSONObject?): AutoTuneTrialRecord? {
        if (obj == null) return null
        fun optF(k: String): Float = if (obj.has(k) && !obj.isNull(k)) obj.optDouble(k, Double.NaN).toFloat() else Float.NaN
        val paramName = obj.optString("param", "")
        val param = AutoTuneParam.values().firstOrNull { it.name == paramName }
        return AutoTuneTrialRecord(
            trialId = obj.optInt("trialId", 0),
            timestampMs = obj.optLong("timestampMs", 0L),
            sessionFileName = obj.optString("sessionFileName", ""),
            param = param,
            oldValue = obj.optString("oldValue", ""),
            newValue = obj.optString("newValue", ""),
            score = optF("score"),
            baselineScore = optF("baselineScore"),
            bestScoreBefore = optF("bestScoreBefore"),
            avgFps = optF("avgFps"),
            p5Fps = optF("p5Fps"),
            avgWatts = optF("avgWatts"),
            maxTempC = optF("maxTempC"),
            status = enumOrDefault(obj.optString("status"), AutoTuneTrialStatus.IGNORED),
            reason = obj.optString("reason", ""),
            reasonCode = obj.optString("reasonCode", ""),
            candidateKey = obj.optString("candidateKey", "")
        )
    }

    private fun parseAutoTuneMap(obj: JSONObject?): Map<String, PerGameAutoTuneState> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, PerGameAutoTuneState>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val pkg = keys.next().trim()
            if (pkg.isEmpty()) continue
            val sObj = obj.optJSONObject(pkg) ?: continue
            fun optF(k: String): Float = if (sObj.has(k) && !sObj.isNull(k)) sObj.optDouble(k, Double.NaN).toFloat() else Float.NaN
            val locked = mutableSetOf<AutoTuneParam>()
            sObj.optJSONArray("lockedParams")?.let { arr ->
                for (i in 0 until arr.length()) {
                    AutoTuneParam.values().firstOrNull { it.name == arr.optString(i) }?.let { locked.add(it) }
                }
            }
            val badKeys = mutableSetOf<String>()
            sObj.optJSONArray("badCandidateKeys")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { badKeys.add(it) }
            }
            val triedKeys = mutableSetOf<String>()
            sObj.optJSONArray("triedCandidateKeys")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { triedKeys.add(it) }
            }
            val trials = mutableListOf<AutoTuneTrialRecord>()
            sObj.optJSONArray("trials")?.let { arr ->
                for (i in 0 until arr.length()) {
                    jsonToTrialRecord(arr.optJSONObject(i))?.let { trials.add(it) }
                }
            }
            val pc = sObj.optJSONObject("pendingCandidate")?.let { pcObj ->
                val p = AutoTuneParam.values().firstOrNull { it.name == pcObj.optString("param") } ?: return@let null
                val v = pcObj.optDouble("value", Double.NaN).toFloat()
                if (!v.isFinite()) return@let null
                AutoTuneCandidateSpec(
                    param = p,
                    direction = pcObj.optInt("direction", 1),
                    value = v,
                    key = pcObj.optString("key", "")
                )
            }
            out[pkg] = PerGameAutoTuneState(
                enabled = sObj.optBoolean("enabled", false),
                paused = sObj.optBoolean("paused", false),
                mode = enumOrDefault(sObj.optString("mode"), AutoTuneMode.SUGGEST_ONLY),
                minSessionMinutes = sObj.optInt("minSessionMinutes", 8).coerceIn(1, 30),
                rewardMarginPct = sObj.optDouble("rewardMarginPct", 3.0).toFloat().coerceIn(0.5f, 15f),
                lockedParams = locked,
                baselineCaptured = sObj.optBoolean("baselineCaptured", false),
                baselineProfile = jsonToPerGameProfile(sObj.optJSONObject("baselineProfile")),
                userOriginalProfile = sObj.optJSONObject("userOriginalProfile")?.let { jsonToPerGameProfile(it) },
                bestProfile = jsonToPerGameProfile(sObj.optJSONObject("bestProfile")),
                candidateProfile = sObj.optJSONObject("candidateProfile")?.let { jsonToPerGameProfile(it) },
                pendingCandidate = pc,
                pendingTrialId = sObj.optInt("pendingTrialId", 0),
                pendingSuggestion = jsonToTrialRecord(sObj.optJSONObject("pendingSuggestion")),
                baselineScore = optF("baselineScore"),
                baselineP5Fps = optF("baselineP5Fps"),
                bestScore = optF("bestScore"),
                nextTrialId = sObj.optInt("nextTrialId", 1).coerceAtLeast(1),
                paramCursor = sObj.optInt("paramCursor", 0).coerceAtLeast(0),
                consecutiveNoImproveParams = sObj.optInt("consecutiveNoImproveParams", 0).coerceAtLeast(0),
                converged = sObj.optBoolean("converged", false),
                badCandidateKeys = badKeys,
                triedCandidateKeys = triedKeys,
                trials = trials
            )
        }
        return out
    }

    private fun parseGameThreadControllerConfig(obj: JSONObject?): GameThreadControllerConfig {
        if (obj == null) return GameThreadControllerConfig()
        val mappings = mutableListOf<ThreadAffinityMapping>()
        val mapArr = obj.optJSONArray("mappings")
        if (mapArr != null) {
            for (i in 0 until mapArr.length()) {
                val item = mapArr.optJSONObject(i) ?: continue
                val pattern = item.optString("pattern", "").trim()
                val rawMask = item.optString("cpuMask", "")
                val mask = GameThreadLogic.normalizeStoredHexMask(rawMask) ?: continue
                if (pattern.isEmpty()) continue
                mappings.add(
                    ThreadAffinityMapping(
                        pattern = pattern,
                        cpuMask = mask,
                        exactMatch = item.optBoolean("exactMatch", false),
                        packageName = item.optString("packageName", "").trim()
                    )
                )
            }
        } else {
            val mapObj = obj.optJSONObject("mappings") ?: obj.optJSONObject("threadMaskMap")
            if (mapObj != null) {
                mapObj.keys().forEach { key ->
                    val pattern = key.trim()
                    val mask = GameThreadLogic.normalizeStoredHexMask(mapObj.optString(key, "")) ?: return@forEach
                    if (pattern.isNotEmpty()) {
                        mappings.add(ThreadAffinityMapping(pattern = pattern, cpuMask = mask, exactMatch = false))
                    }
                }
            }
        }
        val historyMap = LinkedHashMap<String, GameThreadHistoryRecord>()
        val histObj = obj.optJSONObject("threadHistory")
        if (histObj != null) {
            histObj.keys().forEach { key ->
                val recObj = histObj.optJSONObject(key) ?: return@forEach
                val pkg = recObj.optString("packageName", key).trim().ifEmpty { key.trim() }
                if (pkg.isEmpty()) return@forEach
                val byName = LinkedHashMap<String, ThreadObservationEntry>()
                val tArr = recObj.optJSONArray("threads")
                if (tArr != null) {
                    for (i in 0 until tArr.length()) {
                        val tObj = tArr.optJSONObject(i) ?: continue
                        val tName = tObj.optString("threadName", "").trim()
                        if (tName.isEmpty()) continue
                        val obsAt = tObj.optLong("lastObservedAtMs", 0L).coerceAtLeast(0L)
                        val prev = byName[tName]
                        val entry = ThreadObservationEntry(
                            threadName = tName,
                            lastKnownTid = tObj.optInt("lastKnownTid", 0).coerceAtLeast(0),
                            lastObservedAtMs = obsAt,
                            observationCount = tObj.optInt("observationCount", 1).coerceAtLeast(1)
                        )
                        if (prev == null || obsAt >= prev.lastObservedAtMs) {
                            byName[tName] = entry
                        }
                    }
                }
                historyMap[pkg] = GameThreadHistoryRecord(
                    packageName = pkg,
                    displayName = recObj.optString("displayName", "").trim(),
                    lastProcessName = recObj.optString("lastProcessName", "").trim(),
                    lastObservedAtMs = recObj.optLong("lastObservedAtMs", 0L).coerceAtLeast(0L),
                    threads = byName.values.toList()
                )
            }
        }
        return GameThreadControllerConfig(
            enabled = obj.optBoolean("enabled", false),
            autoClassify = obj.optBoolean("autoClassify", false),
            selectedGamePackage = obj.optString("selectedGamePackage", "").trim(),
            lastObservedGamePackage = obj.optString("lastObservedGamePackage", "").trim(),
            mappings = mappings,
            threadHistory = historyMap
        )
    }

    private fun jsonToMode(obj: JSONObject, fallback: ModeProfile): ModeProfile {
        val cpuMap = mutableMapOf<Int, FreqRange>()
        val cpuObj = obj.optJSONObject("cpuRangesKhz")
        if (cpuObj != null) {
            cpuObj.keys().forEach { key ->
                val id = key.toIntOrNull() ?: return@forEach
                val r = cpuObj.getJSONObject(key)
                cpuMap[id] = FreqRange(r.getLong("minKhz"), r.getLong("maxKhz"))
            }
        }
        val gpuRange = obj.optJSONObject("gpuRangeKhz")?.let {
            FreqRange(it.getLong("minKhz"), it.getLong("maxKhz"))
        }
        return ModeProfile(
            cpuRangesKhz = cpuMap,
            gpuRangeKhz = gpuRange,
            headroomPct = obj.optDouble("headroomPct", fallback.headroomPct.toDouble()).toFloat(),
            rampUpSpeed = obj.optDouble("rampUpSpeed", fallback.rampUpSpeed.toDouble()).toFloat(),
            rampDownSpeed = obj.optDouble("rampDownSpeed", fallback.rampDownSpeed.toDouble()).toFloat(),
            gpuHeadroomPct = obj.optDouble("gpuHeadroomPct", fallback.gpuHeadroomPct.toDouble()).toFloat(),
            gpuRampUpSpeed = obj.optDouble("gpuRampUpSpeed", fallback.gpuRampUpSpeed.toDouble()).toFloat(),
            gpuRampDownSpeed = obj.optDouble("gpuRampDownSpeed", fallback.gpuRampDownSpeed.toDouble()).toFloat(),
            launchBurstEnabled = obj.optBoolean("launchBurstEnabled", fallback.launchBurstEnabled),
            launchBurstDurationMs = obj.optLong("launchBurstDurationMs", fallback.launchBurstDurationMs),
            launchSpikeThresholdPct = obj.optDouble("launchSpikeThresholdPct", fallback.launchSpikeThresholdPct.toDouble()).toFloat(),
            launchBurstBatteryGateEnabled = obj.optBoolean("launchBurstBatteryGateEnabled", fallback.launchBurstBatteryGateEnabled),
            launchBurstMinBatteryPct = obj.optInt("launchBurstMinBatteryPct", fallback.launchBurstMinBatteryPct).coerceIn(1, 99),
            launchBurstTempGateEnabled = obj.optBoolean("launchBurstTempGateEnabled", fallback.launchBurstTempGateEnabled),
            launchBurstMaxTempC = obj.optDouble("launchBurstMaxTempC", fallback.launchBurstMaxTempC.toDouble()).toFloat().coerceIn(30f, 60f)
        )
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(name: String, default: T): T {
        return try {
            enumValueOf<T>(name)
        } catch (_: Throwable) {
            default
        }
    }
}

/** v8.4: observed game threads are runtime history, not a setting. Presets and exports leave them out. */
fun GovernorConfig.withoutThreadHistory(): GovernorConfig =
    copy(gameThreadController = gameThreadController.copy(threadHistory = emptyMap(), lastObservedGamePackage = ""))

/** Keeps this phone's observed history when another config (preset or import) replaces the current one. */
fun GovernorConfig.withThreadHistoryOf(current: GovernorConfig): GovernorConfig =
    copy(
        gameThreadController = gameThreadController.copy(
            threadHistory = current.gameThreadController.threadHistory,
            lastObservedGamePackage = current.gameThreadController.lastObservedGamePackage
        )
    )
