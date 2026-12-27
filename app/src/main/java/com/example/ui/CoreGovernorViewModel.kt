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

package com.example.ui

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import com.example.governor.CulpritTracker
import com.example.governor.MemSnapshot
import com.example.governor.ArtPrefs
import com.example.governor.DexOptLogic
import com.example.governor.DexOptRunner
import com.example.governor.DexOptState
import com.example.governor.DexProvider
import com.example.governor.DexTarget
import com.example.governor.KswapdPrefs
import com.example.governor.LmkPrefs
import com.example.governor.LmkSettings
import com.example.governor.MemoryTuning
import com.example.governor.WbRates
import com.example.governor.ZramWbSetup
import com.example.governor.ZwbLive
import com.example.governor.ZswapSetup
import com.example.governor.SwapPriorityMode
import com.example.service.MemoryStore
import com.example.root.ShellResult
import com.example.governor.ProcRow
import com.example.governor.ProcessMonitor
import com.example.governor.ProtectedPackages
import com.example.governor.RatingAgg
import com.example.governor.RatingModel
import com.example.governor.RatingResult
import com.example.governor.Standby
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import com.example.CoreGovernorApp
import com.example.R
import com.example.data.LocaleHelper
import com.example.governor.BatteryEstimatorUiSnapshot
import com.example.governor.GameThreadHistoryLogic
import com.example.governor.GameThreadInspectionResult
import com.example.governor.GameThreadLogic
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.example.governor.AutoTuneLogic
import com.example.governor.MetricSample
import com.example.governor.PowerModelUiSnapshot
import com.example.governor.SensorPinner
import com.example.governor.SessionInfo
import com.example.governor.UpdateChecker
import com.example.governor.UpdateState
import com.example.model.AutoTuneMode
import com.example.model.AutoTuneParam
import com.example.model.CompositeScoreWeights
import com.example.model.EfficiencyMode
import com.example.model.ExplorationRate
import com.example.model.FreqRange
import com.example.model.GovernorConfig
import com.example.model.GovernorMode
import com.example.model.InstalledAppInfo
import com.example.model.LogEntry
import com.example.model.LogLevel
import com.example.model.ModeOverride
import com.example.model.PerGameProfile
import com.example.model.PowerPolarity
import com.example.model.PowerUnitScale
import com.example.model.PresetItem
import com.example.model.TelemetryState
import com.example.model.ThreadAffinityMapping
import com.example.model.TickProfilerSnapshot
import com.example.model.ThrottleCurveShape
import com.example.model.withOverlayPosPm
import com.example.model.withBoostStrengthFor
import com.example.model.withOverlayBgOpacityFor
import com.example.model.withOverlayTextScaleFor
import com.example.model.withOverlayPosPmFor
import com.example.model.withOverlayPositionResetFor
import com.example.model.withOverlayScalePctFor
import com.example.service.OverlayStyle
import com.example.model.withOverlayPositionsReset
import com.example.model.withOverlayScalePct
import com.example.service.GovernorService
import com.example.service.BootState
import com.example.service.BootPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CoreGovernorViewModel(application: Application) : AndroidViewModel(application) {

    private val engine = (application as CoreGovernorApp).engine

    private fun lctx(): Context = LocaleHelper.wrap(getApplication())

    val hardwareSpec = engine.hardwareSpec
    val config = engine.config
    val presets = engine.presets
    val telemetry = engine.telemetry

    /**
     * v6.0.0: the screen feed. The engine still publishes every tick into [telemetry] (the service, overlay and
     * recording use it), but the screens read this flow: it takes the newest sample at most every
     * [GovernorConfig.uiFeedIntervalMs] (default 500 ms, about 2 Hz), so a 50 ms control loop does not redraw the
     * whole UI twenty times a second. The interval comes from the settings screen and applies immediately.
     */
    private val uiFeedSamples = Channel<TelemetryState>(Channel.CONFLATED)
    private val _uiTelemetry = MutableStateFlow(telemetry.value)
    val uiTelemetry: StateFlow<TelemetryState> = _uiTelemetry.asStateFlow()

    /** v6.0.0: what the app itself costs (CPU share, tick and phase times), shown in the Log tab. */
    val profiler: StateFlow<TickProfilerSnapshot> = engine.profilerStatus

    // Low-rate views of telemetry so the top bar and similar do not recompose on every tick.
    val activeMode: StateFlow<GovernorMode> = telemetry
        .map { it.activeMode }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), telemetry.value.activeMode)
    val isRunning: StateFlow<Boolean> = telemetry
        .map { it.isRunning }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), telemetry.value.isRunning)
    val sensorPin = engine.sensorPinner.state
    /** v8.1.0: launcher core pin status read back from /proc. */
    val launcherPinStatus: StateFlow<com.example.governor.LauncherPinStatus> = engine.launcherPinStatus
    /** v9.0.0: experimental FramePacer status. */
    val framePacerStatus: StateFlow<com.example.governor.FramePacerStatus> = engine.framePacerStatus
    val protectionStatus: StateFlow<com.example.governor.ProtectionStatus> = engine.processProtection.status
    val logs: StateFlow<List<LogEntry>> = engine.logs
    val powerModelSnapshot: StateFlow<PowerModelUiSnapshot> = engine.powerModel.uiSnapshot
    val batterySnapshot: StateFlow<BatteryEstimatorUiSnapshot> = engine.batteryEstimator.snapshot
    val batteryHistory: StateFlow<List<com.example.governor.BatteryHistoryPoint>> = engine.batteryHistory.history
    fun clearBatteryHistory() = engine.batteryHistory.clear()
    val batteryWearBuckets: StateFlow<List<com.example.governor.WearDailyBucket>> = engine.batteryWear.buckets
    fun clearBatteryWear() = engine.batteryWear.clear()
    val stutterHunterStatus: StateFlow<com.example.governor.StutterHunterStatus> =
        com.example.governor.StutterHunterRunner.status

    // Performance Metrics tab
    val metricsLive: StateFlow<List<MetricSample>> = engine.metrics.live
    val metricsSessions: StateFlow<List<SessionInfo>> = engine.metrics.sessions
    val metricsRecording: StateFlow<Boolean> = engine.metrics.recording

    private val _selectedSession = MutableStateFlow<SessionInfo?>(null)
    val selectedSession: StateFlow<SessionInfo?> = _selectedSession.asStateFlow()

    private val _selectedSamples = MutableStateFlow<List<MetricSample>>(emptyList())
    val selectedSamples: StateFlow<List<MetricSample>> = _selectedSamples.asStateFlow()

    private val _comparisonSamples = MutableStateFlow<Map<String, List<MetricSample>>>(emptyMap())
    val comparisonSamples: StateFlow<Map<String, List<MetricSample>>> = _comparisonSamples.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps.asStateFlow()

    private val _isLoadingApps = MutableStateFlow(false)
    val isLoadingApps: StateFlow<Boolean> = _isLoadingApps.asStateFlow()

    private val _usageStatsGranted = MutableStateFlow(engine.hasUsageStatsPermission())
    val usageStatsGranted: StateFlow<Boolean> = _usageStatsGranted.asStateFlow()

    private val _gameThreadInspection = MutableStateFlow(
        GameThreadInspectionResult(
            availableCpuCount = GameThreadLogic.availableCpuCount(hardwareSpec.value)
        )
    )
    val gameThreadInspection: StateFlow<GameThreadInspectionResult> = _gameThreadInspection.asStateFlow()

    private val _isRefreshingGameThreads = MutableStateFlow(false)
    val isRefreshingGameThreads: StateFlow<Boolean> = _isRefreshingGameThreads.asStateFlow()
    private val gameThreadRefreshMutex = Mutex()

    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState: StateFlow<UpdateState> = _updateState.asStateFlow()

    private val _includePrereleases = MutableStateFlow(
        UpdateChecker.includePrereleases(application)
    )
    val includePrereleases: StateFlow<Boolean> = _includePrereleases.asStateFlow()

    private val _dismissedUpdateVersion = MutableStateFlow(
        UpdateChecker.dismissedVersion(application)
    )
    val dismissedUpdateVersion: StateFlow<String?> = _dismissedUpdateVersion.asStateFlow()

    val currentVersion: String = com.example.BuildConfig.VERSION_NAME

    /** After an update, do not wait for Android's late "package replaced" broadcast. */
    private fun resumeAfterUpdate() {
        val ctx = getApplication<Application>()
        val start = BootPolicy.shouldStartOnOpen(
            BootState.restoreEnabled(ctx),
            BootState.wasRunning(ctx),
            GovernorService.isRunning(),
            BootState.installTime(ctx),
            BootState.startedInstallTime(ctx)
        )
        if (!start) return
        try {
            GovernorService.start(ctx)
            engine.log(LogLevel.INFO, "Boot", "Restarted on app open after an update.")
        } catch (e: Exception) {
            engine.log(LogLevel.WARN, "Boot", "Restart on app open failed: ${e.message}")
        }
    }

    init {
        resumeAfterUpdate()
        viewModelScope.launch(Dispatchers.IO) {
            engine.discoverHardware(forceRefresh = false)
        }
        // v6.0.0: conflate the engine's per-tick telemetry into a low-rate screen feed.
        // v6.1.8: collect on Default so per-tick telemetry wakes never touch the main thread.
        viewModelScope.launch(Dispatchers.Default) {
            telemetry.collect { sample -> uiFeedSamples.trySend(sample) }
        }
        viewModelScope.launch {
            for (sample in uiFeedSamples) {
                _uiTelemetry.value = sample
                delay(config.value.uiFeedIntervalMs.coerceIn(100, 2000).toLong())
            }
        }
        loadInstalledApps()
        if (UpdateChecker.autoCheckDue(application)) checkForUpdate()
    }

    /** Asks GitHub for releases with ETag & rate-limit caching. Safe to call repeatedly; ignores taps while busy. */
    fun checkForUpdate() {
        if (_updateState.value == UpdateState.Checking) return
        _updateState.value = UpdateState.Checking
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                UpdateChecker.fetch(getApplication(), currentVersion)
            }
            _updateState.value = result
            when (result) {
                is UpdateState.Available ->
                    engine.log(LogLevel.INFO, "Update", "New version ${result.latest} available (installed ${result.current})")
                is UpdateState.Failed ->
                    engine.log(LogLevel.WARN, "Update", "Update check failed: ${result.reason}")
                else -> Unit
            }
        }
    }

    fun setIncludePrereleases(on: Boolean) {
        val ctx = getApplication<Application>()
        UpdateChecker.setIncludePrereleases(ctx, on)
        _includePrereleases.value = on
        val cached = UpdateChecker.evaluateFromCache(ctx, currentVersion)
        if (cached != null) {
            _updateState.value = cached
        } else {
            checkForUpdate()
        }
    }

    fun dismissUpdate(version: String) {
        UpdateChecker.setDismissedVersion(getApplication(), version)
        _dismissedUpdateVersion.value = version
    }

    fun openUrl(url: String) {
        if (url.isBlank()) return
        val ctx = getApplication<Application>()
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(i)
        } catch (_: android.content.ActivityNotFoundException) {
            engine.log(LogLevel.WARN, "Update", "No browser available to open $url")
        } catch (_: Exception) {
            engine.log(LogLevel.WARN, "Update", "Could not open $url")
        }
    }

    fun refreshUsageStatsPermission() {
        _usageStatsGranted.value = engine.hasUsageStatsPermission()
    }

    fun rediscoverHardware() {
        viewModelScope.launch(Dispatchers.IO) {
            engine.discoverHardware(forceRefresh = true)
        }
    }

    fun refreshGpuOppTable() {
        viewModelScope.launch(Dispatchers.IO) {
            engine.refreshGpuOppTable()
        }
    }

    fun toggleGovernorRunning() {
        val ctx = getApplication<Application>()
        if (telemetry.value.isRunning) {
            GovernorService.stop(ctx)
        } else {
            GovernorService.start(ctx)
        }
    }

    fun setModeOverride(override: ModeOverride) {
        engine.updateConfig { it.copy(modeOverride = override) }
        engine.log(LogLevel.INFO, "Mode", "Mode override set to ${override.name}")
    }

    fun updatePollInterval(ms: Long) {
        engine.updateConfig { it.copy(pollIntervalMs = ms.coerceIn(50L, 1000L)) }
    }

    fun updateAdaptivePolling(enabled: Boolean) {
        engine.updateConfig { it.copy(adaptivePollingEnabled = enabled) }
    }

    /** v6.0.0: how long the calm stretch may sleep (200-1500 ms). */
    fun updateAdaptivePollMax(ms: Long) {
        engine.updateConfig {
            it.copy(
                adaptivePollMaxMs = ms.coerceIn(
                    com.example.governor.PollPolicy.MIN_STRETCH_MS,
                    com.example.governor.PollPolicy.MAX_STRETCH_LIMIT_MS
                )
            )
        }
    }

    /** v6.0.0: how often the screens take a telemetry sample (100-2000 ms, default 500 = about 2 Hz). */
    fun updateUiFeedInterval(ms: Int) {
        engine.updateConfig { it.copy(uiFeedIntervalMs = ms.coerceIn(100, 2000)) }
    }

    fun updateSafetyFloor(pct: Float) {
        engine.updateConfig { it.copy(safetyFloorPct = pct.coerceIn(5f, 95f)) }
    }

    fun updateStartOnBoot(enabled: Boolean) {
        engine.updateConfig { it.copy(startOnBoot = enabled) }
    }

    fun setProtectFromKill(enabled: Boolean) = engine.setProtectFromKill(enabled)
    fun reverifyProtection() = engine.reverifyProtection()

    fun updateCpuLoadUsesBusiestCore(enabled: Boolean) {
        engine.updateConfig { it.copy(cpuLoadUsesBusiestCore = enabled) }
    }

    /** v9.3.1 (Section 7): CPU base governor choice ("auto" or a governor offered on every policy). */
    fun updateCpuBaseGovernor(value: String) {
        val clean = value.trim().lowercase().ifEmpty { "auto" }
        engine.updateConfig { it.copy(cpuBaseGovernor = clean) }
        engine.log(LogLevel.INFO, "CpuPin", "CPU base governor set to $clean")
    }

    /** v9.3.1 (Section 6/7): GPU base governor choice ("auto" or an offered devfreq governor). */
    fun updateGpuBaseGovernor(value: String) {
        val clean = value.trim().lowercase().ifEmpty { "auto" }
        engine.updateConfig { it.copy(gpuBaseGovernor = clean) }
        engine.log(LogLevel.INFO, "GpuGov", "GPU base governor set to $clean")
    }

    fun updateScreenOffSaving(
        enabled: Boolean? = null,
        delaySec: Int? = null,
        exemptMusic: Boolean? = null,
        exemptCharging: Boolean? = null
    ) {
        engine.updateConfig { cfg ->
            cfg.copy(
                screenOffSavingEnabled = enabled ?: cfg.screenOffSavingEnabled,
                screenOffDelaySec = (delaySec ?: cfg.screenOffDelaySec).coerceIn(0, 60),
                screenOffExemptMusic = exemptMusic ?: cfg.screenOffExemptMusic,
                screenOffExemptCharging = exemptCharging ?: cfg.screenOffExemptCharging
            )
        }
    }

    fun updateOverlay(
        enabled: Boolean? = null,
        clickThrough: Boolean? = null,
        gameOnly: Boolean? = null,
        opacityPct: Int? = null,
        compactScalePct: Int? = null,
        expandedScalePct: Int? = null,
        bgOpacityPct: Int? = null,
        isLandscape: Boolean = false
    ) {
        if (enabled == true) {
            val ctx = getApplication<Application>()
            if (!Settings.canDrawOverlays(ctx)) {
                viewModelScope.launch {
                    engine.rootShell.exec("appops set ${ctx.packageName} SYSTEM_ALERT_WINDOW allow")
                    if (Settings.canDrawOverlays(ctx)) {
                        engine.updateConfig { cfg ->
                            cfg.copy(
                                overlayEnabled = true,
                                overlayClickThrough = clickThrough ?: cfg.overlayClickThrough,
                                overlayGameOnly = gameOnly ?: cfg.overlayGameOnly,
                                overlayOpacityPct = (opacityPct ?: cfg.overlayOpacityPct).coerceIn(30, 100),
                                overlayBgOpacityPct = (bgOpacityPct ?: cfg.overlayBgOpacityPct).coerceIn(0, 100),
                                // The main slider sets every style; the per-style sliders then fine-tune one.
                                overlayCompactBgOpacityPct = if (bgOpacityPct != null) -1 else cfg.overlayCompactBgOpacityPct,
                                overlayExpandedBgOpacityPct = if (bgOpacityPct != null) -1 else cfg.overlayExpandedBgOpacityPct,
                                overlayDetailedBgOpacityPct = if (bgOpacityPct != null) -1 else cfg.overlayDetailedBgOpacityPct
                            ).withOverlayScalePct(
                                landscape = isLandscape,
                                compactPct = compactScalePct,
                                expandedPct = expandedScalePct
                            )
                        }
                    } else {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${ctx.packageName}")
                        ).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        ctx.startActivity(intent)
                    }
                }
                return
            }
        }
        engine.updateConfig { cfg ->
            cfg.copy(
                overlayEnabled = enabled ?: cfg.overlayEnabled,
                overlayClickThrough = clickThrough ?: cfg.overlayClickThrough,
                overlayGameOnly = gameOnly ?: cfg.overlayGameOnly,
                overlayOpacityPct = (opacityPct ?: cfg.overlayOpacityPct).coerceIn(30, 100),
                overlayBgOpacityPct = (bgOpacityPct ?: cfg.overlayBgOpacityPct).coerceIn(0, 100),
                                // The main slider sets every style; the per-style sliders then fine-tune one.
                                overlayCompactBgOpacityPct = if (bgOpacityPct != null) -1 else cfg.overlayCompactBgOpacityPct,
                                overlayExpandedBgOpacityPct = if (bgOpacityPct != null) -1 else cfg.overlayExpandedBgOpacityPct,
                                overlayDetailedBgOpacityPct = if (bgOpacityPct != null) -1 else cfg.overlayDetailedBgOpacityPct
            ).withOverlayScalePct(
                landscape = isLandscape,
                compactPct = compactScalePct,
                expandedPct = expandedScalePct
            )
        }
    }

    fun updateOverlayPosition(xPm: Int?, yPm: Int?, reset: Boolean = false, isLandscape: Boolean = false) {
        // Orientation comes from the screen the user is looking at (same as the size sliders).
        val landscape = isLandscape
        engine.updateConfig { cfg ->
            if (reset) {
                cfg.withOverlayPositionsReset()
            } else {
                cfg.withOverlayPosPm(landscape, xPm, yPm)
            }
        }
    }

    /** Tunes one overlay style (size, position and/or background opacity) without it having to be the active one. */
    fun updateOverlayStyle(
        style: OverlayStyle,
        isLandscape: Boolean,
        scalePct: Int?,
        xPm: Int?,
        yPm: Int?,
        bgOpacityPct: Int?,
        reset: Boolean
    ) {
        engine.updateConfig { cfg ->
            var next = cfg
            if (reset) next = next.withOverlayPositionResetFor(style)
            if (scalePct != null) next = next.withOverlayScalePctFor(style, isLandscape, scalePct)
            if (xPm != null || yPm != null) next = next.withOverlayPosPmFor(style, isLandscape, xPm, yPm)
            if (bgOpacityPct != null) next = next.withOverlayBgOpacityFor(style, bgOpacityPct)
            next
        }
    }

    /** v3.8.0: text size of one overlay style (70..160 %). */
    fun setOverlayTextScale(style: OverlayStyle, pct: Int) {
        engine.updateConfig { cfg -> cfg.withOverlayTextScaleFor(style, pct) }
    }

    /** v4.4.0: toggle CPU and GPU (or SoC fallback) temperatures across all three overlay styles. */
    fun setOverlayShowCpuGpuTemps(show: Boolean) {
        engine.updateConfig { cfg -> cfg.copy(overlayShowCpuGpuTemps = show) }
    }

    /** v5.1.0 Phase 2: per-item overlay extras toggles (Ping, RAM, Battery %, FPS sparkline). */
    fun setOverlayExtras(
        showPing: Boolean? = null,
        showRam: Boolean? = null,
        showBattery: Boolean? = null,
        showFpsSparkline: Boolean? = null
    ) {
        engine.updateConfig { cfg ->
            cfg.copy(
                overlayShowPing = showPing ?: cfg.overlayShowPing,
                overlayShowRam = showRam ?: cfg.overlayShowRam,
                overlayShowBattery = showBattery ?: cfg.overlayShowBattery,
                overlayShowFpsSparkline = showFpsSparkline ?: cfg.overlayShowFpsSparkline
            )
        }
    }

    /** v5.3.6: overlay redraw and live-watts battery read interval, in ms. */
    fun setOverlayRefreshMs(ms: Int) {
        engine.updateConfig { cfg -> cfg.copy(overlayRefreshMs = ms.coerceIn(100, 2000)) }
    }

    /** v5.3.4: how heavy the overlay FPS measuring is. */
    fun setFpsMeasure(light: Boolean? = null, callbackOnly: Boolean? = null) {
        engine.updateConfig { cfg ->
            cfg.copy(
                fpsLightMode = light ?: cfg.fpsLightMode,
                fpsCallbackOnly = callbackOnly ?: cfg.fpsCallbackOnly
            )
        }
    }

    fun selectCpuTempSensor(path: String?) {
        engine.updateConfig { cfg -> cfg.copy(selectedCpuTempSensorPath = path?.trim()?.takeIf { it.isNotEmpty() }) }
    }

    fun selectGpuTempSensor(path: String?) {
        engine.updateConfig { cfg -> cfg.copy(selectedGpuTempSensorPath = path?.trim()?.takeIf { it.isNotEmpty() }) }
    }

    fun updateSensorPin(
        enabled: Boolean? = null,
        rate: SensorPinner.Rate? = null,
        toggleType: Int? = null,
        pauseWhenScreenOff: Boolean? = null,
        gameOnly: Boolean? = null
    ) {
        engine.sensorPinner.setConfig { cfg ->
            val types = if (toggleType == null) {
                cfg.sensorTypes
            } else if (toggleType in cfg.sensorTypes) {
                // Keep at least one sensor selected.
                if (cfg.sensorTypes.size > 1) cfg.sensorTypes - toggleType else cfg.sensorTypes
            } else {
                cfg.sensorTypes + toggleType
            }
            cfg.copy(
                enabled = enabled ?: cfg.enabled,
                rate = rate ?: cfg.rate,
                sensorTypes = types,
                pauseWhenScreenOff = pauseWhenScreenOff ?: cfg.pauseWhenScreenOff,
                gameOnly = gameOnly ?: cfg.gameOnly
            )
        }
    }

    fun updateRamPin(enabled: Boolean? = null, gameOnly: Boolean? = null) {
        engine.updateConfig { cfg ->
            cfg.copy(
                ramPinMax = enabled ?: cfg.ramPinMax,
                ramPinGameOnly = gameOnly ?: cfg.ramPinGameOnly
            )
        }
    }

    fun selectTempSensor(path: String) {
        engine.updateConfig { it.copy(selectedTempSensorPath = path) }
    }

    fun updateClusterRange(mode: GovernorMode, policyId: Int, range: FreqRange) {
        engine.updateConfig { cfg ->
            if (mode == GovernorMode.NORMAL) {
                val updatedMap = cfg.normalMode.cpuRangesKhz.toMutableMap().apply { put(policyId, range) }
                cfg.copy(normalMode = cfg.normalMode.copy(cpuRangesKhz = updatedMap))
            } else {
                val updatedMap = cfg.gameMode.cpuRangesKhz.toMutableMap().apply { put(policyId, range) }
                cfg.copy(gameMode = cfg.gameMode.copy(cpuRangesKhz = updatedMap))
            }
        }
    }

    fun updateGpuRange(mode: GovernorMode, range: FreqRange) {
        engine.updateConfig { cfg ->
            if (mode == GovernorMode.NORMAL) {
                cfg.copy(normalMode = cfg.normalMode.copy(gpuRangeKhz = range))
            } else {
                cfg.copy(gameMode = cfg.gameMode.copy(gpuRangeKhz = range))
            }
        }
    }

    fun updateModeScalingParams(
        mode: GovernorMode,
        headroomPct: Float? = null,
        rampUpSpeed: Float? = null,
        rampDownSpeed: Float? = null,
        gpuHeadroomPct: Float? = null,
        gpuRampUpSpeed: Float? = null,
        gpuRampDownSpeed: Float? = null,
        launchBurstEnabled: Boolean? = null,
        launchBurstDurationMs: Long? = null,
        launchSpikeThresholdPct: Float? = null
    ) {
        engine.updateConfig { cfg ->
            val current = if (mode == GovernorMode.NORMAL) cfg.normalMode else cfg.gameMode
            val next = current.copy(
                headroomPct = headroomPct ?: current.headroomPct,
                rampUpSpeed = rampUpSpeed ?: current.rampUpSpeed,
                rampDownSpeed = rampDownSpeed ?: current.rampDownSpeed,
                gpuHeadroomPct = gpuHeadroomPct ?: current.gpuHeadroomPct,
                gpuRampUpSpeed = gpuRampUpSpeed ?: current.gpuRampUpSpeed,
                gpuRampDownSpeed = gpuRampDownSpeed ?: current.gpuRampDownSpeed,
                launchBurstEnabled = launchBurstEnabled ?: current.launchBurstEnabled,
                launchBurstDurationMs = launchBurstDurationMs ?: current.launchBurstDurationMs,
                launchSpikeThresholdPct = launchSpikeThresholdPct ?: current.launchSpikeThresholdPct
            )
            if (mode == GovernorMode.NORMAL) cfg.copy(normalMode = next) else cfg.copy(gameMode = next)
        }
    }

    /** v5.5.5: independent battery-level and temperature gates for the Normal-mode launch burst. */
    fun updateLaunchBurstGate(
        batteryGateEnabled: Boolean? = null,
        minBatteryPct: Int? = null,
        tempGateEnabled: Boolean? = null,
        maxTempC: Float? = null
    ) {
        engine.updateConfig { cfg ->
            val m = cfg.normalMode
            cfg.copy(
                normalMode = m.copy(
                    launchBurstBatteryGateEnabled = batteryGateEnabled ?: m.launchBurstBatteryGateEnabled,
                    launchBurstMinBatteryPct = (minBatteryPct ?: m.launchBurstMinBatteryPct).coerceIn(1, 99),
                    launchBurstTempGateEnabled = tempGateEnabled ?: m.launchBurstTempGateEnabled,
                    launchBurstMaxTempC = (maxTempC ?: m.launchBurstMaxTempC).coerceIn(30f, 60f)
                )
            )
        }
    }

    /** v5.3.2: budget-aware smooth limiter (energy bank). */
    fun updateBudgetSmooth(
        budgetAware: Boolean? = null,
        maxOverPct: Float? = null,
        powerAwareSplit: Boolean? = null,
        smartPowerPriority: Boolean? = null
    ) {
        engine.updateConfig { cfg ->
            val pt = cfg.powerThrottle
            cfg.copy(
                powerThrottle = pt.copy(
                    budgetAware = budgetAware ?: pt.budgetAware,
                    budgetMaxOverPct = (maxOverPct ?: pt.budgetMaxOverPct).coerceIn(0f, 50f),
                    powerAwareSplit = powerAwareSplit ?: pt.powerAwareSplit,
                    smartPowerPriority = smartPowerPriority ?: pt.smartPowerPriority
                )
            )
        }
    }

    /** v5.3.1: heat zones, CPU/GPU safety cutoffs and the thermal/power agreement. */
    fun updateThermalAgreement(
        zoneAware: Boolean? = null,
        componentStartC: Float? = null,
        cpuCutoffC: Float? = null,
        gpuCutoffC: Float? = null,
        agreementEnabled: Boolean? = null,
        agreementBlend: Float? = null
    ) {
        engine.updateConfig { cfg ->
            val t = cfg.tempThrottle
            cfg.copy(
                tempThrottle = t.copy(
                    zoneAware = zoneAware ?: t.zoneAware,
                    componentStartC = (componentStartC ?: t.componentStartC).coerceIn(40f, 90f),
                    cpuCutoffC = (cpuCutoffC ?: t.cpuCutoffC).coerceIn(70f, 95f),
                    gpuCutoffC = (gpuCutoffC ?: t.gpuCutoffC).coerceIn(70f, 95f),
                    agreementEnabled = agreementEnabled ?: t.agreementEnabled,
                    agreementBlend = (agreementBlend ?: t.agreementBlend).coerceIn(0f, 1f)
                )
            )
        }
    }

    fun updateTempThrottle(
        enabled: Boolean? = null,
        startTempC: Float? = null,
        fullTempC: Float? = null,
        cpuMaxReductionPct: Float? = null,
        gpuMaxReductionPct: Float? = null,
        curveShape: ThrottleCurveShape? = null,
        reactionSpeed: Float? = null,
        hysteresisC: Float? = null,
        chargingAware: Boolean? = null,
        chargingStartOffsetC: Float? = null
    ) {
        engine.updateConfig { cfg ->
            val t = cfg.tempThrottle
            val newStart = startTempC ?: t.startTempC
            val newFull = (fullTempC ?: t.fullTempC).coerceAtLeast(newStart + 2f)
            cfg.copy(
                tempThrottle = t.copy(
                    enabled = enabled ?: t.enabled,
                    startTempC = newStart,
                    fullTempC = newFull,
                    cpuMaxReductionPct = cpuMaxReductionPct ?: t.cpuMaxReductionPct,
                    gpuMaxReductionPct = gpuMaxReductionPct ?: t.gpuMaxReductionPct,
                    curveShape = curveShape ?: t.curveShape,
                    reactionSpeed = reactionSpeed ?: t.reactionSpeed,
                    hysteresisC = hysteresisC ?: t.hysteresisC,
                    chargingAware = chargingAware ?: t.chargingAware,
                    chargingStartOffsetC = (chargingStartOffsetC ?: t.chargingStartOffsetC).coerceIn(0f, 5f)
                )
            )
        }
    }

    fun updatePowerThrottle(
        enabled: Boolean? = null,
        limitWatts: Float? = null,
        sustainMs: Long? = null,
        stepPct: Float? = null,
        releaseStepPct: Float? = null,
        averagingSamples: Int? = null,
        unitScale: PowerUnitScale? = null,
        polarity: PowerPolarity? = null,
        componentAware: Boolean? = null
    ) {
        engine.updateConfig { cfg ->
            val p = cfg.powerThrottle
            cfg.copy(
                powerThrottle = p.copy(
                    enabled = enabled ?: p.enabled,
                    limitWatts = limitWatts ?: p.limitWatts,
                    sustainMs = sustainMs ?: p.sustainMs,
                    stepPct = stepPct ?: p.stepPct,
                    releaseStepPct = releaseStepPct ?: p.releaseStepPct,
                    averagingSamples = averagingSamples ?: p.averagingSamples,
                    unitScale = unitScale ?: p.unitScale,
                    polarity = polarity ?: p.polarity,
                    componentAware = componentAware ?: p.componentAware
                )
            )
        }
    }

    fun setSmoothMinConfidence(pct: Int) {
        engine.updateConfig { cfg -> cfg.copy(smoothMinConfidencePct = pct.coerceIn(10, 95)) }
    }

    fun setSmoothSliceMs(ms: Int) {
        engine.updateConfig { cfg -> cfg.copy(smoothSliceMs = ms.coerceIn(30, 400)) }
    }

    fun setSmoothFixDrift(enabled: Boolean) {
        engine.updateConfig { cfg -> cfg.copy(smoothFixDrift = enabled) }
    }

    fun setSmoothSliceAuto(enabled: Boolean) {
        // Switching learning on starts from scratch (forgets earlier results); switching it off keeps nothing in use.
        engine.updateConfig { cfg ->
            cfg.copy(smoothSliceAuto = enabled, smoothLearnedSlices = if (enabled) "" else cfg.smoothLearnedSlices)
        }
    }

    fun setSmoothPowerLimit(enabled: Boolean) {
        engine.updateConfig { cfg ->
            cfg.copy(powerThrottle = cfg.powerThrottle.copy(smoothPowerLimit = enabled))
        }
    }

    /** v4.7.0 Game HUD (crosshair and screen filter). Applies live; not a tuning change, so no session marker. */
    fun updateGameHud(transform: (com.example.model.GameHudConfig) -> com.example.model.GameHudConfig) {
        engine.updateConfig(markMidSession = false) { it.copy(gameHud = transform(it.gameHud)) }
    }

    fun updateAfterburn(
        enabled: Boolean? = null,
        strength: com.example.model.BoostStrength? = null,
        thermalConditionEnabled: Boolean? = null,
        thermalMarginC: Float? = null,
        batteryConditionEnabled: Boolean? = null,
        batteryThresholdPct: Int? = null,
        voltageSagEnabled: Boolean? = null,
        toastEnabled: Boolean? = null
    ) {
        engine.updateConfig { cfg ->
            val b = cfg.afterburn
            cfg.copy(
                afterburn = b.copy(
                    enabled = enabled ?: b.enabled,
                    strength = strength ?: b.strength,
                    thermalConditionEnabled = thermalConditionEnabled ?: b.thermalConditionEnabled,
                    thermalMarginC = (thermalMarginC ?: b.thermalMarginC).coerceIn(3f, 8f),
                    batteryConditionEnabled = batteryConditionEnabled ?: b.batteryConditionEnabled,
                    batteryThresholdPct = (batteryThresholdPct ?: b.batteryThresholdPct).coerceIn(10, 90),
                    voltageSagEnabled = voltageSagEnabled ?: b.voltageSagEnabled,
                    toastEnabled = toastEnabled ?: b.toastEnabled
                )
            )
        }
    }

    fun updateStutterHunter(
        enabled: Boolean? = null,
        mode: com.example.model.StutterHunterMode? = null,
        dipPct: Int? = null,
        cpuThresholdPct: Int? = null
    ) {
        engine.updateConfig { cfg ->
            val h = cfg.stutterHunter
            cfg.copy(
                stutterHunter = h.copy(
                    enabled = enabled ?: h.enabled,
                    mode = mode ?: h.mode,
                    dipPct = (dipPct ?: h.dipPct).coerceIn(60, 90),
                    cpuThresholdPct = (cpuThresholdPct ?: h.cpuThresholdPct).coerceIn(10, 40)
                )
            )
        }
    }

    fun toggleHunterWhitelist(packageName: String) {
        engine.updateConfig { cfg ->
            val h = cfg.stutterHunter
            val next = h.whitelist.toMutableSet()
            if (packageName in next) next.remove(packageName) else next.add(packageName)
            cfg.copy(stutterHunter = h.copy(whitelist = next))
        }
    }

    fun toggleBoostPackage(packageName: String) {
        engine.updateConfig { cfg ->
            val next = cfg.boostPackages.toMutableSet()
            val removing = packageName in next
            if (removing) next.remove(packageName) else next.add(packageName)
            val updated = cfg.copy(boostPackages = next)
            // A removed app also forgets its own strength.
            if (removing) updated.withBoostStrengthFor(packageName, null) else updated
        }
    }

    /** Sets one boosted app's Afterburn strength; null makes it follow the main strength again. */
    fun setBoostStrength(packageName: String, strength: com.example.model.BoostStrength?) {
        engine.updateConfig { cfg -> cfg.withBoostStrengthFor(packageName, strength) }
    }

    fun toggleGamePackage(packageName: String) {
        engine.updateConfig { cfg ->
            val next = cfg.gamePackages.toMutableSet()
            if (packageName in next) next.remove(packageName) else next.add(packageName)
            cfg.copy(gamePackages = next)
        }
    }

    fun refreshGameThreads() {
        viewModelScope.launch {
            if (gameThreadRefreshMutex.isLocked) return@launch
            gameThreadRefreshMutex.withLock {
                _isRefreshingGameThreads.value = true
                try {
                    val result = withContext(Dispatchers.IO) {
                        engine.inspectForegroundGameThreads()
                    }
                    _gameThreadInspection.value = result
                } finally {
                    _isRefreshingGameThreads.value = false
                }
            }
        }
    }

    fun setGameThreadEnabled(enabled: Boolean) {
        engine.updateConfig { cfg ->
            cfg.copy(gameThreadController = cfg.gameThreadController.copy(enabled = enabled))
        }
    }

    fun setGameThreadAutoClassify(enabled: Boolean) {
        engine.updateConfig { cfg ->
            cfg.copy(gameThreadController = cfg.gameThreadController.copy(autoClassify = enabled))
        }
    }

    fun setGameThreadSelectedGame(packageName: String) {
        val clean = packageName.trim()
        engine.updateConfig { cfg ->
            cfg.copy(gameThreadController = cfg.gameThreadController.copy(selectedGamePackage = clean))
        }
        refreshGameThreads()
    }

    fun removeHistoricalThread(packageName: String, threadName: String) {
        engine.updateConfig { cfg ->
            val updated = GameThreadHistoryLogic.removeHistoricalThread(
                config = cfg.gameThreadController,
                packageName = packageName,
                threadName = threadName
            )
            if (updated == cfg.gameThreadController) cfg else cfg.copy(gameThreadController = updated)
        }
    }

    fun clearGameThreadHistory(packageName: String) {
        engine.updateConfig { cfg ->
            val updated = GameThreadHistoryLogic.clearGameHistory(
                config = cfg.gameThreadController,
                packageName = packageName
            )
            if (updated == cfg.gameThreadController) cfg else cfg.copy(gameThreadController = updated)
        }
    }

    fun clearAllThreadHistory() {
        engine.updateConfig { cfg ->
            val updated = GameThreadHistoryLogic.clearAllHistory(cfg.gameThreadController)
            if (updated == cfg.gameThreadController) cfg else cfg.copy(gameThreadController = updated)
        }
    }

    fun upsertThreadMappings(newMappings: List<ThreadAffinityMapping>) {
        if (newMappings.isEmpty()) return
        val cpuCount = GameThreadLogic.availableCpuCount(hardwareSpec.value)
        engine.updateConfig { cfg ->
            val gtc = cfg.gameThreadController
            val updated = gtc.mappings.toMutableList()
            for (raw in newMappings) {
                val pattern = raw.pattern.trim()
                val mask = GameThreadLogic.sanitizeHexMask(raw.cpuMask, cpuCount) ?: continue
                if (pattern.isEmpty()) continue
                val clean = raw.copy(
                    pattern = pattern,
                    cpuMask = mask,
                    packageName = raw.packageName.trim()
                )
                val existingIdx = updated.indexOfFirst {
                    it.pattern == clean.pattern &&
                        it.exactMatch == clean.exactMatch &&
                        it.packageName == clean.packageName
                }
                if (existingIdx >= 0) {
                    updated[existingIdx] = clean
                } else {
                    updated.add(clean)
                }
            }
            cfg.copy(gameThreadController = gtc.copy(mappings = updated))
        }
    }

    fun updateThreadMapping(index: Int, mapping: ThreadAffinityMapping) {
        val cpuCount = GameThreadLogic.availableCpuCount(hardwareSpec.value)
        val pattern = mapping.pattern.trim()
        val mask = GameThreadLogic.sanitizeHexMask(mapping.cpuMask, cpuCount) ?: return
        if (pattern.isEmpty()) return
        val clean = mapping.copy(
            pattern = pattern,
            cpuMask = mask,
            packageName = mapping.packageName.trim()
        )
        engine.updateConfig { cfg ->
            val gtc = cfg.gameThreadController
            if (index !in gtc.mappings.indices) return@updateConfig cfg
            val updated = gtc.mappings.toMutableList()
            updated[index] = clean
            cfg.copy(gameThreadController = gtc.copy(mappings = updated))
        }
    }

    fun removeThreadMapping(index: Int) {
        engine.updateConfig { cfg ->
            val gtc = cfg.gameThreadController
            if (index !in gtc.mappings.indices) return@updateConfig cfg
            val updated = gtc.mappings.toMutableList()
            updated.removeAt(index)
            cfg.copy(gameThreadController = gtc.copy(mappings = updated))
        }
    }

    fun saveNamedPreset(name: String) = engine.saveNamedPreset(name)
    fun loadPreset(preset: PresetItem) = engine.loadPreset(preset)
    fun deletePreset(preset: PresetItem) = engine.deletePreset(preset)

    fun exportJson(uri: Uri): Boolean {
        val ok = engine.storage.exportToUri(uri, config.value, presets.value)
        engine.log(
            if (ok) LogLevel.INFO else LogLevel.ERROR,
            "Export",
            if (ok) "Exported configuration JSON." else "Failed to export configuration JSON."
        )
        return ok
    }

    fun importJson(uri: Uri): Boolean {
        val result = engine.storage.importFromUri(uri)
        return if (result != null) {
            engine.applyImportedData(result.first, result.second)
            true
        } else {
            engine.log(LogLevel.ERROR, "Import", "Invalid or unreadable JSON file.")
            false
        }
    }

    fun clearLogs() = engine.clearLogs()

    /** The live metrics list is only built while the Metrics tab is on screen. */
    fun setMetricsTabVisible(visible: Boolean) {
        engine.metrics.setLiveVisible(visible)
    }

    fun setEnergyTabVisible(visible: Boolean) {
        engine.powerModel.setUiVisible(visible)
        engine.batteryEstimator.setUiVisible(visible)
        engine.setSmartUiVisible(visible)
    }

    // v2.7.0 Smart app profiles / Adaptive refresh rate
    val appDemandRows = engine.appDemand.rows
    val appControls = engine.appDemand.controls
    val refreshState = engine.refreshCtl.state

    fun setSmartEnabled(on: Boolean) = engine.updateConfig { it.copy(smartAppProfilesEnabled = on) }
    fun setSmartMode(m: com.example.model.SmartAppMode) = engine.updateConfig { it.copy(smartAppMode = m) }
    fun smartSetControl(pkg: String, c: com.example.governor.AppControl, o: com.example.governor.AppOverride) =
        engine.appDemand.setControl(pkg, c, o)
    fun smartResetApp(pkg: String) = engine.appDemand.resetApp(pkg)

    // v4.6.0 App Control tab
    val appControlSettings = engine.appControl.settings
    val appControlStatus = engine.appControl.status
    fun appControlSetEnabled(on: Boolean) = engine.appControl.update { it.copy(enabled = on) }
    fun appControlUpdate(t: (com.example.governor.AppControlSettings) -> com.example.governor.AppControlSettings) =
        engine.appControl.update(t)
    fun appControlSetRule(pkg: String, rule: com.example.governor.AppRule?) = engine.appControl.update { s ->
        if (rule == null) s.copy(rules = s.rules - pkg) else s.copy(rules = s.rules + (pkg to rule.copy(pkg = pkg)))
    }
    fun setAdaptiveRefresh(on: Boolean) = engine.updateConfig { it.copy(adaptiveRefreshEnabled = on) }
    fun setAdaptiveHz(idle: Int? = null, active: Int? = null, delayMs: Int? = null) = engine.updateConfig {
        it.copy(
            adaptiveIdleHz = idle ?: it.adaptiveIdleHz,
            adaptiveActiveHz = active ?: it.adaptiveActiveHz,
            adaptiveIdleDelayMs = delayMs ?: it.adaptiveIdleDelayMs
        )
    }
    fun testRefreshSwitch() = engine.refreshCtl.testSwitch()

    // v2.7.1 Screen-off analysis
    val screenOffSnapshot = engine.screenOff.snapshot
    fun setScreenOffEnabled(on: Boolean) = engine.updateConfig { it.copy(screenOffAnalysisEnabled = on) }
    fun resetScreenOff() = engine.screenOff.resetAll()

    fun updateBatterySettings(
        estimationEnabled: Boolean? = null,
        designCapacityOverrideMah: Int? = null
    ) {
        engine.updateConfig { cfg ->
            cfg.copy(
                batteryEstimationEnabled = estimationEnabled ?: cfg.batteryEstimationEnabled,
                batteryDesignCapacityOverrideMah = (designCapacityOverrideMah ?: cfg.batteryDesignCapacityOverrideMah).coerceAtLeast(0)
            )
        }
    }

    fun resetBatteryEstimate() {
        viewModelScope.launch(Dispatchers.IO) {
            engine.batteryEstimator.resetEstimate()
        }
    }

    fun updateEfficiencySettings(
        learningEnabled: Boolean? = null,
        efficiencyEnabled: Boolean? = null,
        efficiencyMode: EfficiencyMode? = null,
        minConfidencePct: Int? = null,
        explorationRate: ExplorationRate? = null
    ) {
        engine.updateConfig { cfg ->
            cfg.copy(
                powerModelLearningEnabled = learningEnabled ?: cfg.powerModelLearningEnabled,
                efficiencyLearningEnabled = efficiencyEnabled ?: cfg.efficiencyLearningEnabled,
                efficiencyMode = efficiencyMode ?: cfg.efficiencyMode,
                minConfidencePct = (minConfidencePct ?: cfg.minConfidencePct).coerceIn(20, 95),
                explorationRate = explorationRate ?: cfg.explorationRate
            )
        }
    }

    fun updateBackgroundDetection(scope: Int, thresholdPct: Int) {
        engine.updateConfig { it.copy(orchBgScope = scope.coerceIn(0, 2), orchBgThresholdPct = thresholdPct.coerceIn(5, 40)) }
    }

    fun updateHogPinning(enabled: Boolean, policyId: Int, hogPct: Int) {
        engine.updateConfig { it.copy(orchPinHogs = enabled, orchPinPolicy = policyId, orchHogPct = hogPct.coerceIn(20, 100)) }
    }

    /** v8.1.0: switch + per-core selection for pinning the default launcher's threads. */
    fun updateLauncherPin(enabled: Boolean, cpus: Set<Int>) {
        engine.updateConfig {
            it.copy(
                launcherPinEnabled = enabled,
                launcherPinCores = cpus.filter { c -> c in 0..7 }.toSet()
            )
        }
    }

    /** v9.1.0: off-by-default demotion of eligible background user apps. */
    fun updateBgUserDemote(enabled: Boolean, nice: Int) {
        engine.updateConfig {
            it.copy(
                bgUserDemoteEnabled = enabled,
                bgUserDemoteNice = nice.coerceIn(1, 19)
            )
        }
    }

    fun updateHwcPriority(enabled: Boolean, nice: Int) {
        engine.updateConfig {
            it.copy(
                hwcPriorityEnabled = enabled,
                hwcPriorityNice = nice.coerceIn(-20, -1)
            )
        }
    }

    fun updateSystemUiPriority(enabled: Boolean, nice: Int) {
        engine.updateConfig {
            it.copy(
                systemUiPriorityEnabled = enabled,
                systemUiPriorityNice = nice.coerceIn(-20, -1)
            )
        }
    }

    /** v9.0.0: experimental event-driven FramePacer settings (off by default). */
    fun updateFramePacer(settings: com.example.governor.FramePacerLogic.Settings) {
        engine.updateConfig {
            it.copy(
                framePacerEnabled = settings.enabled,
                framePacerNice = settings.nice.coerceIn(-10, -1),
                framePacerNiceStep = settings.niceStep.coerceIn(1, 4),
                framePacerNiceFloor = settings.niceFloor.coerceIn(-10, -1),
                framePacerUclamp = settings.uclamp,
                framePacerUclampMin = settings.uclampMin.coerceIn(0, 1024),
                framePacerAffinity = settings.affinity,
                framePacerMaxThreads = settings.maxThreads.coerceIn(1, 16),
                framePacerHoldMs = settings.holdMs.coerceIn(100L, 5_000L),
                framePacerDecayMs = settings.decayMs.coerceIn(100L, 10_000L),
                framePacerCooldownMs = settings.cooldownMs.coerceIn(0L, 5_000L),
                framePacerDutyPct = settings.dutyPct.coerceIn(10, 100),
                framePacerVerboseLogging = settings.verboseLogging
            )
        }
    }

    fun restoreFramePacerNow() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                engine.restoreFramePacerNow()
            } catch (_: Throwable) {
            }
        }
    }

    fun resetPowerModel() {
        viewModelScope.launch(Dispatchers.IO) {
            engine.powerModel.reset()
        }
    }

    fun exportPowerModelJson(): String = engine.powerModel.exportJson()

    fun selectSession(info: SessionInfo?) {
        _selectedSession.value = info
        _selectedSamples.value = emptyList()
        if (info == null) return
        viewModelScope.launch {
            val samples = engine.metrics.loadSession(info)
            // Ignore the result if another session was picked while loading.
            if (_selectedSession.value?.fileName == info.fileName) _selectedSamples.value = samples
        }
    }

    fun loadComparisonSamples(sessions: List<SessionInfo>) {
        if (sessions.isEmpty()) {
            _comparisonSamples.value = emptyMap()
            return
        }
        val names = sessions.map { it.fileName }.toSet()
        viewModelScope.launch {
            val current = _comparisonSamples.value
            val next = HashMap<String, List<MetricSample>>(sessions.size)
            for (info in sessions) {
                val cached = current[info.fileName]
                next[info.fileName] = cached ?: engine.metrics.loadSession(info)
            }
            _comparisonSamples.value = next.filterKeys { it in names }
        }
    }

    fun toggleSessionKept(info: SessionInfo) {
        val nextKept = !info.kept
        if (_selectedSession.value?.fileName == info.fileName) {
            _selectedSession.value = _selectedSession.value?.copy(kept = nextKept)
        }
        viewModelScope.launch { engine.metrics.setSessionKept(info, nextKept) }
    }

    fun deleteSession(info: SessionInfo) {
        if (_selectedSession.value?.fileName == info.fileName) selectSession(null)
        viewModelScope.launch { engine.metrics.deleteSession(info) }
    }

    fun deleteAllSessions(includeKept: Boolean = false) {
        if (includeKept || _selectedSession.value?.kept != true) selectSession(null)
        viewModelScope.launch { engine.metrics.deleteAllSessions(includeKept) }
    }

    fun updateScoreWeights(weights: CompositeScoreWeights) {
        engine.updateConfig(markMidSession = false) { it.copy(scoreWeights = weights) }
    }

    fun setPerGameProfile(pkg: String, profile: PerGameProfile?) {
        val clean = pkg.trim()
        if (clean.isEmpty()) return
        engine.updateConfig { cfg ->
            val next = cfg.perGameProfiles.toMutableMap()
            if (profile == null || profile.isEmpty) {
                next.remove(clean)
            } else {
                next[clean] = profile
            }
            cfg.copy(perGameProfiles = next)
        }
    }

    fun setAutoTuneEnabled(pkg: String, enabled: Boolean) {
        engine.updateConfig(markMidSession = false) { AutoTuneLogic.setEnabled(it, pkg, enabled) }
    }

    fun setAutoTuneMode(pkg: String, mode: AutoTuneMode) {
        engine.updateConfig(markMidSession = false) { AutoTuneLogic.setMode(it, pkg, mode) }
    }

    fun setAutoTuneMinMinutes(pkg: String, minutes: Int) {
        engine.updateConfig(markMidSession = false) { AutoTuneLogic.setMinSessionMinutes(it, pkg, minutes) }
    }

    fun setAutoTunePaused(pkg: String, paused: Boolean) {
        engine.updateConfig(markMidSession = false) { AutoTuneLogic.setPaused(it, pkg, paused) }
    }

    fun toggleAutoTuneLock(pkg: String, param: AutoTuneParam) {
        engine.updateConfig(markMidSession = false) { AutoTuneLogic.toggleLockParam(it, pkg, param) }
    }

    fun applyAutoTuneSuggestion(pkg: String) {
        engine.updateConfig { AutoTuneLogic.applySuggestion(it, pkg) }
    }

    fun resetAutoTuneToBaseline(pkg: String) {
        engine.updateConfig { AutoTuneLogic.resetToBaseline(it, pkg) }
    }

    fun revertAutoTuneToUserSettings(pkg: String) {
        engine.updateConfig { AutoTuneLogic.revertToUserSettings(it, pkg) }
    }

    fun retuneAutoTune(pkg: String) {
        engine.updateConfig(markMidSession = false) { AutoTuneLogic.retune(it, pkg) }
    }

    fun clearLiveMetrics() = engine.metrics.clearLive()

    /** Copies a saved session's CSV file to a location the user picked. */
    fun exportSessionCsv(info: SessionInfo, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                    engine.metrics.sessionFile(info).inputStream().use { it.copyTo(out) }
                }
                engine.log(LogLevel.INFO, "Metrics", "Saved session CSV to the chosen file.")
            } catch (e: Exception) {
                engine.log(LogLevel.WARN, "Metrics", "Could not save the CSV: ${e.message}")
            }
        }
    }

    // ---- Device rating ----

    val deviceRating: StateFlow<RatingResult> = combine(
        engine.rating.snapshot,
        engine.screenOff.snapshot
    ) { agg, off ->
        val standby = if (off.hasData && off.offPctPerHWeek >= 0f) Standby(off.offPctPerHWeek, off.deepSleepPctWeek) else null
        RatingModel.compute(agg, standby)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RatingModel.compute(RatingAgg(), null))

    fun resetRating() = engine.resetRatingData()

    val ratingHistory = engine.ratingHistory.points

    fun updateHeatPrediction(enabled: Boolean? = null, leadS: Float? = null) {
        engine.updateConfig { cfg ->
            val t = cfg.tempThrottle
            cfg.copy(tempThrottle = t.copy(
                predictEnabled = enabled ?: t.predictEnabled,
                predictLeadS = (leadS ?: t.predictLeadS).coerceIn(20f, 120f)
            ))
        }
    }

    // ---- Channel leaderboard (t.me/coregovernorscores, read-only) ----

    private val _channel = MutableStateFlow<com.example.governor.ChannelState>(com.example.governor.ChannelState.Idle)
    val channelScores: StateFlow<com.example.governor.ChannelState> = _channel.asStateFlow()

    fun refreshChannelScores() {
        if (_channel.value is com.example.governor.ChannelState.Loading) return
        _channel.value = com.example.governor.ChannelState.Loading
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val r = com.example.governor.ChannelScores.fetch()
            _channel.value = r
            if (r is com.example.governor.ChannelState.Failed) {
                engine.log(LogLevel.WARN, "Scores", "Could not read the score channel: ${r.reason}")
            }
        }
    }

    fun deviceInfo(): com.example.governor.ChannelScores.DeviceInfo =
        com.example.governor.ChannelScores.deviceInfo(getApplication(), hardwareSpec.value)

    // ---- System tab: process monitor ----

    private val _systemRows = MutableStateFlow<List<ProcRow>>(emptyList())
    val systemRows: StateFlow<List<ProcRow>> = _systemRows.asStateFlow()
    private val _systemError = MutableStateFlow<String?>(null)
    val systemError: StateFlow<String?> = _systemError.asStateFlow()
    private val _systemNote = MutableStateFlow<String?>(null)
    val systemNote: StateFlow<String?> = _systemNote.asStateFlow()
    private val _culpritThreshold = MutableStateFlow(15f)
    val culpritThreshold: StateFlow<Float> = _culpritThreshold.asStateFlow()

    private var systemJob: Job? = null
    private var prevTicks: Map<Int, Long>? = null
    private var prevMs = 0L
    private val tracker = CulpritTracker()

    fun setCulpritThreshold(pct: Float) { _culpritThreshold.value = pct }
    fun dismissSystemNote() { _systemNote.value = null }

    @Volatile
    private var appInForeground = true

    /** Called from the activity lifecycle (started = true, stopped = false). */
    fun setAppInForeground(foreground: Boolean) {
        appInForeground = foreground
    }

    private fun canSampleProcesses(): Boolean {
        if (!appInForeground) return false
        val pm = getApplication<Application>().getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isInteractive ?: true
    }

    /** Sampling runs only while the System tab is on screen, the app is in front and the screen is on. */
    fun setSystemTabVisible(visible: Boolean) {
        if (visible) {
            if (systemJob?.isActive == true) return
            systemJob = viewModelScope.launch(Dispatchers.IO) {
                while (isActive) {
                    if (!canSampleProcesses()) {
                        // Paused: drop the old reading so a long gap is not averaged into the next one.
                        if (prevTicks != null) {
                            prevTicks = null
                            tracker.clear()
                        }
                        delay(PROCESS_PAUSED_CHECK_MS)
                        continue
                    }
                    val first = prevTicks == null
                    sampleProcesses()
                    // The first sample is immediate and the next follows quickly, so CPU % shows up fast.
                    delay(if (first) PROCESS_FIRST_GAP_MS else PROCESS_SAMPLE_MS)
                }
            }
        } else {
            systemJob?.cancel()
            systemJob = null
            prevTicks = null
            tracker.clear()
        }
    }

    private suspend fun sampleProcesses() {
        try {
            // v5.5.2: exec() already checks/starts the session under its own lock; a separate ensureSession() was one extra hop.
            val r = engine.scanShell.exec(ProcessMonitor.COMMAND)
            val now = System.currentTimeMillis()
            val procs = ProcessMonitor.parse(r.stdout)
            if (procs.isEmpty()) {
                _systemError.value = lctx().getString(R.string.system_err_no_root)
                return
            }
            _systemError.value = null
            val prev = prevTicks
            val rows = ProcessMonitor.group(
                procs, prev, if (prev == null) 0L else now - prevMs,
                engine.telemetry.value.foregroundPackage, protectedPackages()
            )
            prevTicks = procs.associate { it.pid to it.ticks }
            prevMs = now
            _systemRows.value = tracker.update(rows, _culpritThreshold.value)
        } catch (e: Exception) {
            _systemError.value = lctx().getString(R.string.system_err_failed, e.message ?: "")
        }
    }

    private fun protectedPackages(): Set<String> = ProtectedPackages.resolve(getApplication())

    /** Stops an app with root. Only real, unprotected, non-foreground packages are allowed. */
    // ---- Memory tab (v4.6.2) ----
    private val _memSnapshot = MutableStateFlow<MemSnapshot?>(null)
    val memSnapshot: StateFlow<MemSnapshot?> = _memSnapshot.asStateFlow()
    private val _memBusy = MutableStateFlow(false)
    val memBusy: StateFlow<Boolean> = _memBusy.asStateFlow()
    private val _memNote = MutableStateFlow<String?>(null)
    val memNote: StateFlow<String?> = _memNote.asStateFlow()

    private val _swapMode = MutableStateFlow(MemoryStore.mode(application))
    private val _bootApply = MutableStateFlow(MemoryStore.applyOnBoot(application))
    val bootApply: StateFlow<Boolean> = _bootApply.asStateFlow()
    fun setBootApply(v: Boolean) { MemoryStore.setApplyOnBoot(getApplication(), v); _bootApply.value = v }
    val swapMode: StateFlow<SwapPriorityMode> = _swapMode.asStateFlow()

    private val _kswapdPrefs = MutableStateFlow(MemoryStore.kswapd(application))
    val kswapdPrefs: StateFlow<KswapdPrefs> = _kswapdPrefs.asStateFlow()

    private val _artPrefs = MutableStateFlow(MemoryStore.art(application))
    val artPrefs: StateFlow<ArtPrefs> = _artPrefs.asStateFlow()

    // v7.6.0: dex opt manager (Memory > Kernel). The queue itself lives in DexOptRunner so it survives leaving the tab.
    private val _dexPrefs = MutableStateFlow(MemoryStore.dexOpt(application))
    val dexPrefs: StateFlow<DexOptLogic.DexOptPrefs> = _dexPrefs.asStateFlow()
    private val _dexProviders = MutableStateFlow(DexOptLogic.availableProviders(android.os.Build.VERSION.SDK_INT, null))
    val dexProviders: StateFlow<List<DexProvider>> = _dexProviders.asStateFlow()
    val dexState: StateFlow<DexOptState> = DexOptRunner.state

    fun setDexPrefs(v: DexOptLogic.DexOptPrefs) {
        _dexPrefs.value = v
        MemoryStore.saveDexOpt(getApplication(), v)
    }

    /** Reads `cmd package help` once so only the providers this phone really has are offered. */
    fun refreshDexProviders() {
        viewModelScope.launch { readDexApps() }
        viewModelScope.launch(Dispatchers.IO) {
            val sdk = android.os.Build.VERSION.SDK_INT
            val help = com.example.root.RootOneShot.runForOutput("cmd package help 2>&1", 5_000L)
            val list = DexOptLogic.availableProviders(sdk, help)
            _dexProviders.value = list
            val fixed = DexOptLogic.sanitize(_dexPrefs.value, sdk, list.map { it.id }.toSet())
            if (fixed != _dexPrefs.value) setDexPrefs(fixed)
        }
    }

    fun startDexOpt() {
        val prefs = _dexPrefs.value
        val labels = _dexApps.value.associate { it.packageName to it.label }
        val targets = prefs.selected.filter { it in labels }.sortedBy { labels[it]?.lowercase() }
            .map { DexTarget(it, labels[it] ?: it) }
        val ctx = getApplication<Application>()
        val ok = DexOptRunner.start(
            targets = targets,
            prefs = prefs,
            sdk = android.os.Build.VERSION.SDK_INT,
            learned = { f -> MemoryStore.dexRatio(ctx, f.arg) },
            onLearned = { f, r -> MemoryStore.saveDexRatio(ctx, f.arg, r) },
            log = { lvl, msg -> engine.log(lvl, "DexOpt", msg) }
        )
        if (!ok) _memNote.value = lctx().getString(R.string.dex_note_not_started)
    }

    fun cancelDexOpt() = DexOptRunner.cancel(_dexPrefs.value.providerId)
    fun clearDexResults() = DexOptRunner.clearResults()

    // v5.6.0: saved zswap setup (null = none saved)
    private val _zswapSaved = MutableStateFlow(MemoryStore.zswap(application))
    val zswapSaved: StateFlow<ZswapSetup?> = _zswapSaved.asStateFlow()

    // v6.3: saved ZRAM writeback setup (null = none saved)
    private val _zwbSaved = MutableStateFlow(MemoryStore.zwb(application))
    val zwbSaved: StateFlow<ZramWbSetup?> = _zwbSaved.asStateFlow()
    private val _zwbLive = MutableStateFlow<ZwbLive?>(null)
    val zwbLive: StateFlow<ZwbLive?> = _zwbLive.asStateFlow()
    private val _zwbRates = MutableStateFlow(WbRates())
    val zwbRates: StateFlow<WbRates> = _zwbRates.asStateFlow()
    private val _zwbLifetime = MutableStateFlow(MemoryStore.lifetimeWrittenBytes(application))
    val zwbLifetimeBytes: StateFlow<Long> = _zwbLifetime.asStateFlow()

    // v5.6.1: lmkd thresholds chosen in the Memory tab
    private val _lmkPrefs = MutableStateFlow(MemoryStore.lmk(application))
    val lmkPrefs: StateFlow<LmkPrefs> = _lmkPrefs.asStateFlow()

    fun dismissMemNote() { _memNote.value = null }

    fun refreshMemory() {
        viewModelScope.launch(Dispatchers.IO) {
            val r = engine.rootShell.exec(MemoryTuning.READ_SCRIPT)
            if (r.stdout.isNotBlank()) _memSnapshot.value = MemoryTuning.parse(r.stdout)
        }
    }

    /** Runs on its own `su` process so a long dd never holds the shared governor shell. */
    private fun runOneShotRoot(script: String): ShellResult = try {
        val p = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        ShellResult(p.waitFor(), out.trim())
    } catch (t: Throwable) {
        ShellResult(-1, "", t.message ?: "su failed")
    }

    private fun applyMemory(label: String, script: String?, okCodes: Set<Int> = setOf(0), onOk: () -> Unit = {}) {
        if (_memBusy.value) return
        if (script == null) {
            _memNote.value = lctx().getString(R.string.mem_note_bad_input, label)
            return
        }
        _memBusy.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val r = runOneShotRoot(script)
            val ok = r.exitCode in okCodes
            if (ok) onOk()
            _memNote.value = if (ok) {
                lctx().getString(R.string.mem_note_applied, label)
            } else {
                lctx().getString(R.string.mem_note_failed, label, r.exitCode)
            }
            engine.log(if (ok) LogLevel.INFO else LogLevel.WARN, "Memory", "$label: exit ${r.exitCode} ${r.stdout.take(120)}")
            reloadMemSnapshot()
            _memBusy.value = false
        }
    }

    /** Re-reads the memory snapshot after a change, so the cards show what the phone has now. */
    private suspend fun reloadMemSnapshot() {
        val rr = engine.rootShell.exec(MemoryTuning.READ_SCRIPT)
        if (rr.stdout.isNotBlank()) _memSnapshot.value = MemoryTuning.parse(rr.stdout)
    }

    fun applyZram(sizeMb: Int, alg: String) {
        // v6.3: a saved enabled writeback setup is re-attached on every ZRAM rebuild so it is not silently lost.
        val zwb = _zwbSaved.value?.takeIf { it.enabled && sizeMb > 0 }
        val script = if (zwb != null) {
            MemoryTuning.zramWritebackScript(sizeMb, alg, _swapMode.value.zramPrio, zwb)
        } else {
            MemoryTuning.zramScript(sizeMb, alg, _swapMode.value.zramPrio)
        }
        applyMemory("ZRAM", script) {
            MemoryStore.saveZram(getApplication(), sizeMb, alg)
        }
    }
    fun applySwapFile(path: String, sizeMb: Int) =
        applyMemory("Swap file", MemoryTuning.swapFileScript(path, sizeMb, _swapMode.value.filePrio)) {
            MemoryStore.saveSwapFile(getApplication(), path, sizeMb)
        }
    fun applySwapPriority(mode: SwapPriorityMode) {
        _swapMode.value = mode
        val snap = _memSnapshot.value
        applyMemory("Swap priority", MemoryTuning.priorityScript(mode, (snap?.zramDiskBytes ?: 0L) > 0L, snap?.swapFilePath)) {
            MemoryStore.saveMode(getApplication(), mode)
        }
    }
    /** v5.4.0: pin kswapd (and optionally kcompactd) to the cores in [mask]; saved so it can be kept/re-applied. */
    fun applyKswapd(mask: Int, kcompactd: Boolean, keep: Boolean, relief: Int) =
        applyMemory("kswapd cores", MemoryTuning.kswapdScript(mask, kcompactd)) {
            val v = KswapdPrefs(mask, kcompactd, keep, relief)
            MemoryStore.saveKswapd(getApplication(), v)
            _kswapdPrefs.value = v
        }

    /** v5.4.3: keep ART compile processes (dex2oat) on the cores in [mask]; also moves any compile running now. */
    fun applyArt(mask: Int, keep: Boolean) =
        applyMemory("ART compile cores", MemoryTuning.artPinScript(mask), okCodes = setOf(0, MemoryTuning.ART_FOUND_EXIT)) {
            val v = ArtPrefs(mask, keep)
            MemoryStore.saveArt(getApplication(), v)
            _artPrefs.value = v
        }

    /** Forgets the saved choice and lets any running compile use every core again. */
    fun resetArt() {
        val ids = _memSnapshot.value?.cpus?.map { it.id }.orEmpty().ifEmpty { (0..7).toList() }
        applyMemory("ART compile cores", MemoryTuning.artPinScript(MemoryTuning.maskOf(ids)), okCodes = setOf(0, MemoryTuning.ART_FOUND_EXIT)) {
            val v = ArtPrefs(null, _artPrefs.value.keep)
            MemoryStore.saveArt(getApplication(), v)
            _artPrefs.value = v
        }
    }

    /** Lets kswapd and kcompactd run on every core again and forgets the saved pin. */
    fun resetKswapd() {
        val ids = _memSnapshot.value?.cpus?.map { it.id }.orEmpty().ifEmpty { (0..7).toList() }
        val all = MemoryTuning.maskOf(ids)
        applyMemory("kswapd cores", MemoryTuning.kswapdScript(all, true)) {
            val v = KswapdPrefs(null, _kswapdPrefs.value.kcompactd, _kswapdPrefs.value.keep, _kswapdPrefs.value.relief)
            MemoryStore.saveKswapd(getApplication(), v)
            _kswapdPrefs.value = v
        }
    }

    fun applyVm(swappiness: Int, vfs: Int, minFreeKb: Int, dirty: Int, dirtyBg: Int) =
        applyMemory("VM tunables", MemoryTuning.vmScript(swappiness, vfs, minFreeKb, dirty, dirtyBg)) {
            MemoryStore.saveVm(getApplication(), intArrayOf(swappiness, vfs, minFreeKb, dirty, dirtyBg))
        }

    /** v5.6.0: writes the zswap settings (pool and compressor first, on/off last) and saves them for boot. */
    fun applyZswap(setup: ZswapSetup) =
        applyMemory("Zswap", MemoryTuning.zswapScript(setup)) {
            MemoryStore.saveZswap(getApplication(), setup)
            _zswapSaved.value = setup
        }

    /** Forgets the saved zswap setup (the kernel keeps whatever is set right now). */
    fun forgetZswap() {
        MemoryStore.clearZswap(getApplication())
        _zswapSaved.value = null
    }

    /** v6.3: attaches/detaches ZRAM writeback (rebuilds ZRAM with the backing device) and saves the setup. */
    fun applyZramWriteback(setup: ZramWbSetup) {
        val snap = _memSnapshot.value
        val zramMb = when {
            snap != null && snap.zramDiskBytes > 0L -> (snap.zramDiskBytes / (1024L * 1024L)).toInt()
            snap != null -> 0
            else -> MemoryStore.load(getApplication()).zramMb ?: 0
        }
        val alg = snap?.zramAlg.orEmpty()
        val script = when {
            setup.enabled && zramMb > 0 -> MemoryTuning.zramWritebackScript(zramMb, alg, _swapMode.value.zramPrio, setup)
            setup.enabled -> null
            else -> MemoryTuning.zramScript(zramMb, alg, _swapMode.value.zramPrio)
        }
        applyMemory("ZRAM writeback", script) {
            MemoryStore.saveZwb(getApplication(), setup)
            _zwbSaved.value = setup
        }
    }

    /** v6.3: forgets the saved writeback setup (the kernel keeps whatever is attached right now). */
    fun forgetZramWriteback() {
        MemoryStore.clearZwb(getApplication())
        _zwbSaved.value = null
    }

    /** v6.3: runs one writeback pass right now using the saved pass limit (or the default). */
    fun writeBackNow() {
        val limit = _zwbSaved.value?.passLimitMb ?: 256
        applyMemory("ZRAM writeback", MemoryTuning.zramWritebackTickScript(limit))
    }

    /** v6.3: light live read of the writeback counters, refreshed while the Swap page is visible. */
    fun refreshZwb() {
        viewModelScope.launch(Dispatchers.IO) {
            val r = engine.rootShell.exec(MemoryTuning.ZWB_LIVE_SCRIPT)
            if (r.stdout.isNotBlank()) {
                val prev = _zwbLive.value
                val cur = MemoryTuning.parseZwbLive(r.stdout, prev)
                val now = System.currentTimeMillis()
                if (prev != null && prev.atMs > 0L) _zwbRates.value = WbRates.between(prev, cur, now - prev.atMs)
                _zwbLive.value = cur.copy(atMs = now)
                _zwbLifetime.value = MemoryStore.noteBdWrites(getApplication(), cur.bdWrites)
            }
        }
    }

    fun resetZwbLifetime() {
        MemoryStore.resetLifetime(getApplication())
        _zwbLifetime.value = 0L
    }

    /** v5.6.1: applies lmkd thresholds from the Memory tab and asks lmkd to re-read them at once. */
    fun applyLmk(settings: LmkSettings) {
        if (_memBusy.value) return
        val v = LmkPrefs(settings.normalized(), active = true)
        _memBusy.value = true
        // Saved before the App Control switch is touched, so its next pass keeps exactly these values.
        MemoryStore.saveLmk(getApplication(), v)
        _lmkPrefs.value = v
        // One owner at a time: the Memory card takes over from the App Control relax switch.
        engine.appControl.update { it.copy(relaxLmkd = false) }
        viewModelScope.launch(Dispatchers.IO) {
            val ok = engine.appControl.applyLmkTuning(v.settings)
            _memNote.value = lctx().getString(if (ok) R.string.mem_lmk_note_applied else R.string.mem_lmk_note_failed)
            engine.log(
                if (ok) LogLevel.INFO else LogLevel.WARN, "Memory",
                "lmkd tuning: ${if (ok) "applied" else "failed"} (${v.settings.partialMs}/${v.settings.completeMs}/${v.settings.swapLowPct})"
            )
            reloadMemSnapshot()
            _memBusy.value = false
        }
    }

    /** v5.6.1: puts the phone's own lmkd values back and forgets that the Memory tab holds any. */
    fun resetLmk() {
        if (_memBusy.value) return
        val v = LmkPrefs(_lmkPrefs.value.settings, active = false)
        _memBusy.value = true
        MemoryStore.saveLmk(getApplication(), v)
        _lmkPrefs.value = v
        engine.appControl.update { it.copy(relaxLmkd = false) }
        viewModelScope.launch(Dispatchers.IO) {
            engine.appControl.applyLmkTuning(null)
            _memNote.value = lctx().getString(R.string.mem_lmk_note_restored)
            engine.log(LogLevel.INFO, "Memory", "lmkd tuning: phone values restored")
            reloadMemSnapshot()
            _memBusy.value = false
        }
    }

    /** v5.6.0: light read of only the zswap settings and counters, for the live view. */
    fun refreshZswap() {
        viewModelScope.launch(Dispatchers.IO) {
            val cur = _memSnapshot.value
            if (cur == null) {
                refreshMemory()
                return@launch
            }
            val r = engine.rootShell.exec(MemoryTuning.ZSWAP_READ_SCRIPT)
            if (r.stdout.isNotBlank()) {
                _memSnapshot.value = cur.copy(zswap = MemoryTuning.parseZswap(r.stdout, cur.zswap))
            }
        }
    }

    fun killApp(row: ProcRow) {
        if (!row.killable) return
        viewModelScope.launch(Dispatchers.IO) {
            val r = engine.rootShell.exec("am force-stop ${row.key}")
            val ok = r.isSuccess
            _systemNote.value = if (ok) {
                lctx().getString(R.string.system_note_stopped, row.key)
            } else {
                lctx().getString(R.string.system_note_stop_failed, row.key)
            }
            engine.log(if (ok) LogLevel.INFO else LogLevel.WARN, "System", "Stop ${row.key}: ${if (ok) "ok" else r.error ?: "failed"}")
        }
    }

    /** v8.3.5: every installed package that has code, launcher icon or not (System UI etc.), for dex opt only. */
    private val _dexApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val dexApps: StateFlow<List<InstalledAppInfo>> = _dexApps.asStateFlow()

    private suspend fun readDexApps() {
        _dexApps.value = withContext(Dispatchers.IO) {
            val pm = getApplication<Application>().packageManager
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(0)
                .filter { (it.flags and ApplicationInfo.FLAG_HAS_CODE) != 0 && DexOptLogic.isValidPackage(it.packageName) }
                .map {
                    InstalledAppInfo(
                        packageName = it.packageName,
                        label = it.loadLabel(pm).toString().ifBlank { it.packageName },
                        isSystemApp = (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    )
                }
                .sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
        }
    }

    fun loadInstalledApps() {
        viewModelScope.launch {
            _isLoadingApps.value = true
            val list = withContext(Dispatchers.IO) {
                val pm = getApplication<Application>().packageManager
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, 0)
                }
                val selfPkg = getApplication<Application>().packageName
                resolved
                    .mapNotNull { ri ->
                        val ai = ri.activityInfo?.applicationInfo ?: return@mapNotNull null
                        if (ai.packageName == selfPkg) return@mapNotNull null
                        val label = ri.loadLabel(pm).toString().ifBlank { ai.packageName }
                        val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        InstalledAppInfo(
                            packageName = ai.packageName,
                            label = label,
                            isSystemApp = isSys
                        )
                    }
                    .distinctBy { it.packageName }
                    .sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
            }
            _installedApps.value = list
            _isLoadingApps.value = false
        }
    }
}

/** System tab process sampling: normal gap (v2.7.4: 8 s, was 4 s), quick second sample, and pause re-check. */
private const val PROCESS_SAMPLE_MS = 8_000L
private const val PROCESS_FIRST_GAP_MS = 3_000L
private const val PROCESS_PAUSED_CHECK_MS = 2_000L
