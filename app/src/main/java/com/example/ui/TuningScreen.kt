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

import android.content.Context
import android.content.res.Configuration
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Whatshot
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.governor.BaseGovernorPolicy
import com.example.governor.GameThreadInspectionResult
import com.example.governor.GpuGovernorPolicy
import com.example.governor.SensorPinner
import com.example.governor.ThermalSensorSelector
import com.example.model.FreqRange
import com.example.model.GovernorConfig
import com.example.model.overlayBgOpacityFor
import com.example.model.overlayTextScaleFor
import com.example.model.OVERLAY_TEXT_SCALE_MAX_PCT
import com.example.model.OVERLAY_TEXT_SCALE_MIN_PCT
import com.example.model.overlayPosPmFor
import com.example.model.overlayScaleFor
import com.example.model.GovernorMode
import com.example.model.HardwareSpec
import com.example.model.PowerPolarity
import com.example.model.PowerUnitScale
import com.example.model.PresetItem
import com.example.model.TelemetryState
import com.example.model.ThreadAffinityMapping
import com.example.model.ThrottleCurveShape
import com.example.service.BootState
import com.example.service.OverlaySizing
import com.example.service.OverlayStyle
import com.example.ui.components.DiscreteFreqSlider
import com.example.ui.components.EcuCard
import com.example.ui.components.SettingSliderRow
import com.example.ui.components.SettingSwitchRow
import com.example.ui.theme.MonoMetricStyle
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private enum class TuningCategory(
    @StringRes val labelRes: Int,
    @StringRes val hubTitleRes: Int,
    @StringRes val hubDescRes: Int,
    val icon: androidx.compose.ui.graphics.vector.ImageVector
) {
    ALL(R.string.tuning_cat_all, R.string.tuning_cat_all, R.string.tuning_cat_all, Icons.Filled.Tune),
    RANGES(R.string.tuning_cat_ranges, R.string.tuning_hub_ranges, R.string.tuning_hub_ranges_d, Icons.Filled.Speed),
    CONTROL(R.string.tuning_cat_control, R.string.tuning_hub_control, R.string.tuning_hub_control_d, Icons.Filled.Settings),
    THERMAL(R.string.tuning_cat_thermal, R.string.tuning_hub_thermal, R.string.tuning_hub_thermal_d, Icons.Filled.Whatshot),
    POWER(R.string.tuning_cat_power, R.string.tuning_hub_power, R.string.tuning_hub_power_d, Icons.Filled.Bolt),
    SCREEN_OFF(R.string.tuning_cat_screen_off, R.string.tuning_hub_screen_off, R.string.tuning_hub_screen_off_d, Icons.Filled.Bedtime),
    OVERLAY(R.string.tuning_cat_overlay, R.string.tuning_hub_overlay, R.string.tuning_hub_overlay_d, Icons.Filled.Layers),
    NIFTY(R.string.tuning_cat_nifty, R.string.tuning_hub_nifty, R.string.tuning_hub_nifty_d, Icons.Filled.SportsEsports),
    GAME_THREADS(R.string.tuning_cat_game_threads, R.string.tuning_hub_threads, R.string.tuning_hub_threads_d, Icons.Filled.Memory),
    PRESETS(R.string.tuning_cat_presets, R.string.tuning_hub_presets, R.string.tuning_hub_presets_d, Icons.Filled.Save)
}

/** One row on the Tuning home page rendered inside a grouped rounded container. */
@Composable
private fun TuningHubTile(
    cat: TuningCategory,
    status: Boolean?,
    onClick: () -> Unit,
    index: Int = 0,
    count: Int = 1
) {
    val active = status == true
    com.example.ui.components.PhoenixGroupedRow(
        index = index,
        count = count,
        onClick = onClick,
        modifier = Modifier.testTag("tuning_tile_${cat.name.lowercase()}")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                    .background(
                        if (active) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = cat.icon,
                    contentDescription = null,
                    tint = if (active) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(21.dp)
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(cat.hubTitleRes),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    stringResource(cat.hubDescRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (status != null) {
                Text(
                    stringResource(if (status) R.string.tuning_hub_on else R.string.tuning_hub_off),
                    style = com.example.ui.theme.InstrumentLabelStyle,
                    color = if (status) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

/** Slow-changing telemetry facts the Tuning screen needs (a change here is rare, unlike a live tick). */
private data class TuningTelemetryInfo(
    val ddrSupported: Boolean,
    val isRunning: Boolean,
    val clusterCount: Int,
    val clusterCpuCount: Int,
    val gpuDevfreqNode: String = "",
    val gpuDevfreqGovernor: String = "",
    val gpuAvailableGovernors: List<String> = emptyList(),
    val cpuGovernorWarning: String = "",
    val gpuGovernorWarning: String = "",
    val cpuGovernorResolved: String = "",
    val gpuGovernorResolved: String = "",
    val gpuStabilityResult: String = ""
)

@Composable
fun TuningScreen(
    config: GovernorConfig,
    hardwareSpec: HardwareSpec,
    telemetryFlow: StateFlow<TelemetryState>,
    presets: List<PresetItem>,
    onUpdatePollInterval: (Long) -> Unit,
    onUpdateAdaptivePolling: (Boolean) -> Unit,
    onUpdateAdaptivePollMax: (Long) -> Unit,
    onUpdateUiFeedInterval: (Int) -> Unit,
    onUpdateSafetyFloor: (Float) -> Unit,
    onSetSafetyFloorEnabled: (Boolean) -> Unit = {},
    onSetPhoenixBoost: (Boolean, Float) -> Unit = { _, _ -> },
    onUpdateStartOnBoot: (Boolean) -> Unit,
    onUpdateCpuLoadUsesBusiestCore: (Boolean) -> Unit,
    onUpdateCpuBaseGovernor: (String) -> Unit = {},
    onUpdateGpuBaseGovernor: (String) -> Unit = {},
    onUpdateScreenOffSaving: (
        enabled: Boolean?,
        delaySec: Int?,
        exemptMusic: Boolean?,
        exemptCharging: Boolean?
    ) -> Unit,
    onUpdateOverlay: (
        enabled: Boolean?,
        clickThrough: Boolean?,
        gameOnly: Boolean?,
        opacityPct: Int?,
        compactScalePct: Int?,
        expandedScalePct: Int?,
        bgOpacityPct: Int?,
        isLandscape: Boolean
    ) -> Unit,
    onUpdateOverlayPosition: (Int?, Int?, Boolean, Boolean) -> Unit,
    onUpdateOverlayStyle: (OverlayStyle, Boolean, Int?, Int?, Int?, Int?, Boolean) -> Unit,
    onSetOverlayTextScale: (OverlayStyle, Int) -> Unit,
    onSetOverlayShowCpuGpuTemps: (Boolean) -> Unit = {},
    onSelectCpuTempSensor: (String?) -> Unit = {},
    onSelectGpuTempSensor: (String?) -> Unit = {},
    onSetOverlayExtras: (Boolean?, Boolean?, Boolean?, Boolean?) -> Unit = { _, _, _, _ -> },
    onSetFpsMeasure: (Boolean?, Boolean?) -> Unit = { _, _ -> },
    onSetOverlayRefreshMs: (Int) -> Unit = {},
    onUpdateRamPin: (Boolean?, Boolean?) -> Unit,
    onUpdateClusterRange: (GovernorMode, Int, FreqRange) -> Unit,
    onUpdateGpuRange: (GovernorMode, FreqRange) -> Unit,
    onUpdateModeScalingParams: (
        mode: GovernorMode,
        headroomPct: Float?,
        rampUpSpeed: Float?,
        rampDownSpeed: Float?,
        gpuHeadroomPct: Float?,
        gpuRampUpSpeed: Float?,
        gpuRampDownSpeed: Float?,
        launchBurstEnabled: Boolean?,
        launchBurstDurationMs: Long?,
        launchSpikeThresholdPct: Float?
    ) -> Unit,
    onUpdateLaunchBurstGate: (
        batteryGateEnabled: Boolean?,
        minBatteryPct: Int?,
        tempGateEnabled: Boolean?,
        maxTempC: Float?
    ) -> Unit,
    onSelectTempSensor: (String) -> Unit,
    onUpdateTempThrottle: (
        enabled: Boolean?,
        startTempC: Float?,
        fullTempC: Float?,
        cpuMaxReductionPct: Float?,
        gpuMaxReductionPct: Float?,
        curveShape: ThrottleCurveShape?,
        reactionSpeed: Float?,
        hysteresisC: Float?,
        chargingAware: Boolean?,
        chargingStartOffsetC: Float?
    ) -> Unit,
    onUpdateHeatPrediction: (Boolean?, Float?) -> Unit = { _, _ -> },
    onUpdateThermalAgreement: (
        zoneAware: Boolean?,
        componentStartC: Float?,
        cpuCutoffC: Float?,
        gpuCutoffC: Float?,
        agreementEnabled: Boolean?,
        agreementBlend: Float?
    ) -> Unit,
    onUpdateBudgetSmooth: (
        budgetAware: Boolean?,
        maxOverPct: Float?,
        powerAwareSplit: Boolean?,
        smartPowerPriority: Boolean?
    ) -> Unit,
    onUpdatePowerThrottle: (
        enabled: Boolean?,
        limitWatts: Float?,
        sustainMs: Long?,
        stepPct: Float?,
        releaseStepPct: Float?,
        averagingSamples: Int?,
        unitScale: PowerUnitScale?,
        polarity: PowerPolarity?,
        componentAware: Boolean?
    ) -> Unit,
    onSetSmoothPowerLimit: (Boolean) -> Unit,
    onSetSmoothMinConfidence: (Int) -> Unit,
    onSetSmoothSliceMs: (Int) -> Unit,
    onSetSmoothFixDrift: (Boolean) -> Unit,
    onUpdateAfterburn: (
        enabled: Boolean?,
        strength: com.example.model.BoostStrength?,
        thermalConditionEnabled: Boolean?,
        thermalMarginC: Float?,
        batteryConditionEnabled: Boolean?,
        batteryThresholdPct: Int?,
        voltageSagEnabled: Boolean?,
        toastEnabled: Boolean?
    ) -> Unit,
    onSetBoostStrength: (String, com.example.model.BoostStrength?) -> Unit,
    onSavePreset: (String) -> Unit,
    onLoadPreset: (PresetItem) -> Unit,
    onDeletePreset: (PresetItem) -> Unit,
    onExportJson: (android.net.Uri) -> Boolean,
    onImportJson: (android.net.Uri) -> Boolean,
    onRediscoverHardware: () -> Unit,
    sensorPin: SensorPinner.State,
    onUpdateSensorPin: (
        enabled: Boolean?,
        rate: SensorPinner.Rate?,
        toggleType: Int?,
        pauseWhenScreenOff: Boolean?,
        gameOnly: Boolean?
    ) -> Unit,
    protectionStatus: com.example.governor.ProtectionStatus = com.example.governor.ProtectionStatus(),
    onSetProtectFromKill: (Boolean) -> Unit = {},
    onReverifyProtection: () -> Unit = {},
    stutterHunterStatus: com.example.governor.StutterHunterStatus = com.example.governor.StutterHunterStatus(),
    installedApps: List<com.example.model.InstalledAppInfo> = emptyList(),
    onUpdateStutterHunter: (
        enabled: Boolean?,
        mode: com.example.model.StutterHunterMode?,
        dipPct: Int?,
        cpuThresholdPct: Int?
    ) -> Unit = { _, _, _, _ -> },
    onToggleHunterWhitelist: (String) -> Unit = {},
    gameThreadInspection: GameThreadInspectionResult = GameThreadInspectionResult(),
    isRefreshingGameThreads: Boolean = false,
    onRefreshGameThreads: () -> Unit = {},
    onSetGameThreadEnabled: (Boolean) -> Unit = {},
    onSetGameThreadAutoClassify: (Boolean) -> Unit = {},
    onSetGameThreadSelectedGame: (String) -> Unit = {},
    onUpsertThreadMappings: (List<ThreadAffinityMapping>) -> Unit = {},
    onUpdateThreadMapping: (Int, ThreadAffinityMapping) -> Unit = { _, _ -> },
    onRemoveThreadMapping: (Int) -> Unit = {},
    onRemoveHistoricalThread: (String, String) -> Unit = { _, _ -> },
    onClearGameThreadHistory: (String) -> Unit = {},
    onClearAllThreadHistory: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    // Only the slow-changing bits of telemetry are read here, so this screen does not recompose on every tick.
    val tuningInfo by remember(telemetryFlow) {
        telemetryFlow
            .map { t ->
                TuningTelemetryInfo(
                    ddrSupported = t.ddrSupported,
                    isRunning = t.isRunning,
                    clusterCount = t.clusters.size,
                    clusterCpuCount = t.clusters.sumOf { it.relatedCpus.size },
                    gpuDevfreqNode = t.gpu.devfreqNodePath,
                    gpuDevfreqGovernor = t.gpu.devfreqGovernor,
                    gpuAvailableGovernors = t.gpu.availableGovernors,
                    cpuGovernorWarning = t.cpuGovernorWarning,
                    gpuGovernorWarning = t.gpuGovernorWarning,
                    cpuGovernorResolved = t.cpuGovernorResolved,
                    gpuGovernorResolved = t.gpuGovernorResolved,
                    gpuStabilityResult = t.gpuStabilityResult
                )
            }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = telemetryFlow.value.let { t ->
            TuningTelemetryInfo(
                ddrSupported = t.ddrSupported,
                isRunning = t.isRunning,
                clusterCount = t.clusters.size,
                clusterCpuCount = t.clusters.sumOf { it.relatedCpus.size },
                gpuDevfreqNode = t.gpu.devfreqNodePath,
                gpuDevfreqGovernor = t.gpu.devfreqGovernor,
                gpuAvailableGovernors = t.gpu.availableGovernors,
                cpuGovernorWarning = t.cpuGovernorWarning,
                gpuGovernorWarning = t.gpuGovernorWarning,
                cpuGovernorResolved = t.cpuGovernorResolved,
                gpuGovernorResolved = t.gpuGovernorResolved,
                gpuStabilityResult = t.gpuStabilityResult
            )
        }
    )
    var selectedCategory by rememberSaveable { mutableStateOf(TuningCategory.ALL) }
    var editingMode by rememberSaveable { mutableStateOf(GovernorMode.NORMAL) }
    var tuneSearchQuery by rememberSaveable { mutableStateOf("") }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var presetNameInput by remember { mutableStateOf("") }
    var fineOverlayControl by rememberSaveable { mutableStateOf(false) }
    var minimalTab by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(selectedCategory) {
        if (selectedCategory == TuningCategory.GAME_THREADS) {
            onRefreshGameThreads()
        }
    }

    BackHandler(enabled = selectedCategory != TuningCategory.ALL) {
        selectedCategory = TuningCategory.ALL
    }

    val editingModeLabel = stringResource(
        if (editingMode == GovernorMode.NORMAL) R.string.mode_normal else R.string.mode_game
    )
    val editingModeLower = editingModeLabel.lowercase(Locale.getDefault())

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            val ok = onExportJson(uri)
            Toast.makeText(
                context,
                context.getString(
                    if (ok) R.string.tuning_toast_exported else R.string.tuning_toast_export_failed
                ),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val ok = onImportJson(uri)
            Toast.makeText(
                context,
                context.getString(
                    if (ok) R.string.tuning_toast_imported else R.string.tuning_toast_import_failed
                ),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // v5.4.5: the Tuning tab opens on a home page of category tiles; a tile opens one focused page with a back arrow.
        if (selectedCategory != TuningCategory.ALL) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { selectedCategory = TuningCategory.ALL },
                    modifier = Modifier.testTag("tuning_back")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.tuning_hub_back)
                    )
                }
                Text(
                    text = stringResource(selectedCategory.hubTitleRes),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (selectedCategory == TuningCategory.ALL) {
                val q = tuneSearchQuery.trim().lowercase(Locale.getDefault())
                val statusFor: (TuningCategory) -> Boolean? = { cat ->
                    when (cat) {
                        TuningCategory.THERMAL -> config.tempThrottle.enabled
                        TuningCategory.POWER -> config.powerThrottle.enabled
                        TuningCategory.SCREEN_OFF -> config.screenOffSavingEnabled
                        TuningCategory.OVERLAY -> config.overlayEnabled
                        TuningCategory.NIFTY -> config.afterburn.enabled || config.stutterHunter.enabled
                        TuningCategory.GAME_THREADS -> config.gameThreadController.enabled
                        else -> null
                    }
                }
                val commonOrder = listOf(
                    TuningCategory.RANGES,
                    TuningCategory.THERMAL,
                    TuningCategory.POWER,
                    TuningCategory.SCREEN_OFF,
                    TuningCategory.OVERLAY,
                    TuningCategory.PRESETS
                )
                val advancedOrder = listOf(
                    TuningCategory.CONTROL,
                    TuningCategory.NIFTY,
                    TuningCategory.GAME_THREADS
                )
                item(key = "tuning_hub_search") {
                    Spacer(modifier = Modifier.height(6.dp))
                    com.example.ui.components.PhoenixSearchBar(
                        query = tuneSearchQuery,
                        onQueryChange = { tuneSearchQuery = it },
                        placeholder = stringResource(R.string.tuning_search_hint)
                    )
                }
                item(key = "tuning_hub_intro") {
                    Text(
                        text = stringResource(R.string.tuning_hub_intro),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
                if (q.isEmpty()) {
                    item(key = "tuning_common_header") {
                        Text(
                            text = stringResource(R.string.tuning_group_common),
                            style = com.example.ui.theme.InstrumentLabelStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 4.dp)
                        )
                    }
                    item(key = "tuning_common_group") {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            commonOrder.forEachIndexed { idx, cat ->
                                TuningHubTile(
                                    cat = cat,
                                    status = statusFor(cat),
                                    onClick = { selectedCategory = cat },
                                    index = idx,
                                    count = commonOrder.size
                                )
                            }
                        }
                    }
                    item(key = "tuning_advanced_section") {
                        com.example.ui.components.PhoenixCollapsibleSection(
                            title = stringResource(R.string.tuning_group_advanced),
                            subtitle = stringResource(R.string.tuning_group_advanced_desc),
                            badge = "${advancedOrder.size}",
                            expanded = advancedExpanded,
                            onToggle = { advancedExpanded = !advancedExpanded }
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                advancedOrder.forEachIndexed { idx, cat ->
                                    TuningHubTile(
                                        cat = cat,
                                        status = statusFor(cat),
                                        onClick = { selectedCategory = cat },
                                        index = idx,
                                        count = advancedOrder.size
                                    )
                                }
                            }
                        }
                    }
                } else {
                    val allCats = commonOrder + advancedOrder
                    val matched = allCats.filter { cat ->
                        val title = context.getString(cat.hubTitleRes).lowercase(Locale.getDefault())
                        val desc = context.getString(cat.hubDescRes).lowercase(Locale.getDefault())
                        val short = context.getString(cat.labelRes).lowercase(Locale.getDefault())
                        title.contains(q) || desc.contains(q) || short.contains(q)
                    }
                    if (matched.isEmpty()) {
                        item(key = "tuning_search_empty") {
                            EcuCard {
                                Text(
                                    text = stringResource(R.string.tuning_search_empty, tuneSearchQuery),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else {
                        item(key = "tuning_search_group") {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                matched.forEachIndexed { idx, cat ->
                                    TuningHubTile(
                                        cat = cat,
                                        status = statusFor(cat),
                                        onClick = { selectedCategory = cat },
                                        index = idx,
                                        count = matched.size
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // 1. Frequency Ranges (Normal vs Game Mode)
            if (selectedCategory == TuningCategory.RANGES) {
                item {
                    val activeProfile = if (editingMode == GovernorMode.NORMAL) config.normalMode else config.gameMode
                    EcuCard {
                        Text(
                            text = stringResource(R.string.tuning_ranges_header),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            GovernorMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = editingMode == mode,
                                    onClick = { editingMode = mode },
                                    label = {
                                        Text(
                                            stringResource(
                                                if (mode == GovernorMode.NORMAL) R.string.tuning_mode_normal_apps
                                                else R.string.tuning_mode_games
                                            )
                                        )
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("edit_mode_${mode.name.lowercase()}")
                                )
                            }
                        }
                        Text(
                            text = stringResource(
                                if (editingMode == GovernorMode.NORMAL) R.string.tuning_ranges_normal_desc
                                else R.string.tuning_ranges_game_desc
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (hardwareSpec.cpuPolicies.isEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.tuning_ranges_no_policies),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        } else {
                            hardwareSpec.cpuPolicies.forEach { policy ->
                                val freqs = policy.availableFreqsKhz
                                if (freqs.isNotEmpty()) {
                                    val range = activeProfile.cpuRangesKhz[policy.policyId]
                                        ?: FreqRange(freqs.first(), freqs.last())
                                    Spacer(modifier = Modifier.height(14.dp))
                                    Text(
                                        text = stringResource(R.string.monitor_policy_header, policy.policyId, policy.name),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    DiscreteFreqSlider(
                                        title = stringResource(R.string.tuning_min_freq),
                                        freqsKhz = freqs,
                                        selectedKhz = range.minKhz,
                                        onSelectKhz = { newMin ->
                                            val clampedMax = range.maxKhz.coerceAtLeast(newMin)
                                            onUpdateClusterRange(editingMode, policy.policyId, FreqRange(newMin, clampedMax))
                                        },
                                        explanation = stringResource(R.string.tuning_min_freq_desc, editingModeLower),
                                        testTag = "p${policy.policyId}_min_slider"
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    DiscreteFreqSlider(
                                        title = stringResource(R.string.tuning_max_freq),
                                        freqsKhz = freqs,
                                        selectedKhz = range.maxKhz,
                                        onSelectKhz = { newMax ->
                                            val clampedMin = range.minKhz.coerceAtMost(newMax)
                                            onUpdateClusterRange(editingMode, policy.policyId, FreqRange(clampedMin, newMax))
                                        },
                                        explanation = stringResource(R.string.tuning_max_freq_desc, editingModeLower),
                                        testTag = "p${policy.policyId}_max_slider"
                                    )
                                }
                            }
                        }

                        if (hardwareSpec.gpu.availableFreqsKhz.isNotEmpty()) {
                            val gpuFreqs = hardwareSpec.gpu.availableFreqsKhz
                            val gpuRange = activeProfile.gpuRangeKhz ?: FreqRange(gpuFreqs.first(), gpuFreqs.last())
                            Spacer(modifier = Modifier.height(14.dp))
                            Text(
                                text = stringResource(R.string.tuning_gpu_range_title, gpuFreqs.size),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            DiscreteFreqSlider(
                                title = stringResource(R.string.tuning_gpu_min_freq),
                                freqsKhz = gpuFreqs,
                                selectedKhz = gpuRange.minKhz,
                                onSelectKhz = { newMin ->
                                    onUpdateGpuRange(editingMode, FreqRange(newMin, gpuRange.maxKhz.coerceAtLeast(newMin)))
                                },
                                explanation = stringResource(R.string.tuning_gpu_min_desc, editingModeLower),
                                testTag = "gpu_min_slider"
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            DiscreteFreqSlider(
                                title = stringResource(R.string.tuning_gpu_max_freq),
                                freqsKhz = gpuFreqs,
                                selectedKhz = gpuRange.maxKhz,
                                onSelectKhz = { newMax ->
                                    onUpdateGpuRange(editingMode, FreqRange(gpuRange.minKhz.coerceAtMost(newMax), newMax))
                                },
                                explanation = stringResource(R.string.tuning_gpu_max_desc),
                                testTag = "gpu_max_slider"
                            )
                        }
                    }
                }
            }

            // 2. Core Control Loop & Mode Dynamics
            if (selectedCategory == TuningCategory.CONTROL) {
                item {
                    val activeProfile = if (editingMode == GovernorMode.NORMAL) config.normalMode else config.gameMode
                    val modeCaps = editingModeLabel.uppercase(Locale.getDefault())
                    EcuCard {
                        Text(
                            text = stringResource(R.string.tuning_control_header, modeCaps),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSliderRow(
                            title = stringResource(R.string.tuning_poll_interval),
                            valueText = stringResource(R.string.tuning_poll_interval_val, config.pollIntervalMs.toInt()),
                            explanation = stringResource(R.string.tuning_poll_interval_desc),
                            value = config.pollIntervalMs.toFloat(),
                            valueRange = 80f..350f,
                            onValueChange = { onUpdatePollInterval(it.roundToInt().toLong()) },
                            testTag = "poll_interval_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_adaptive_poll),
                            explanation = stringResource(R.string.tuning_adaptive_poll_desc),
                            checked = config.adaptivePollingEnabled,
                            onCheckedChange = onUpdateAdaptivePolling,
                            testTag = "adaptive_polling_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        // v6.0.0: how far the calm stretch may grow, and how often the screen itself refreshes.
                        SettingSliderRow(
                            title = stringResource(R.string.tuning_poll_max),
                            valueText = stringResource(R.string.tuning_poll_max_val, config.adaptivePollMaxMs.toInt()),
                            explanation = stringResource(R.string.tuning_poll_max_desc),
                            value = config.adaptivePollMaxMs.toFloat(),
                            valueRange = 200f..1500f,
                            onValueChange = { onUpdateAdaptivePollMax(it.roundToLong()) },
                            enabled = config.adaptivePollingEnabled,
                            testTag = "poll_max_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSliderRow(
                            title = stringResource(R.string.tuning_ui_feed),
                            valueText = stringResource(R.string.tuning_poll_max_val, config.uiFeedIntervalMs),
                            explanation = stringResource(R.string.tuning_ui_feed_desc),
                            value = config.uiFeedIntervalMs.toFloat(),
                            valueRange = 100f..2000f,
                            onValueChange = { onUpdateUiFeedInterval(it.roundToInt()) },
                            testTag = "ui_feed_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        PhoenixBoostCard(config = config, onSet = onSetPhoenixBoost)

                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSwitchRow(
                            title = stringResource(R.string.safety_floor_deprecated_title),
                            explanation = stringResource(R.string.safety_floor_deprecated_desc),
                            checked = config.safetyFloorEnabled,
                            onCheckedChange = onSetSafetyFloorEnabled,
                            testTag = "safety_floor_switch"
                        )

                        SettingSliderRow(
                            title = stringResource(R.string.tuning_safety_floor),
                            valueText = "${config.safetyFloorPct.roundToInt()}%",
                            explanation = stringResource(R.string.tuning_safety_floor_desc),
                            value = config.safetyFloorPct,
                            valueRange = 10f..70f,
                            enabled = config.safetyFloorEnabled,
                            onValueChange = { onUpdateSafetyFloor(it.roundToInt().toFloat()) },
                            testTag = "safety_floor_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSliderRow(
                            title = stringResource(R.string.tuning_cpu_headroom, editingModeLabel),
                            valueText = "+${activeProfile.headroomPct.roundToInt()}%",
                            explanation = stringResource(R.string.tuning_cpu_headroom_desc),
                            value = activeProfile.headroomPct,
                            valueRange = 0f..40f,
                            onValueChange = {
                                onUpdateModeScalingParams(editingMode, it.roundToInt().toFloat(), null, null, null, null, null, null, null, null)
                            },
                            testTag = "headroom_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSliderRow(
                            title = stringResource(R.string.tuning_cpu_ramp_up, editingModeLabel),
                            valueText = "${(activeProfile.rampUpSpeed * 100).roundToInt()}%",
                            explanation = stringResource(R.string.tuning_cpu_ramp_up_desc),
                            value = activeProfile.rampUpSpeed,
                            valueRange = 0.2f..1.0f,
                            onValueChange = {
                                onUpdateModeScalingParams(editingMode, null, it, null, null, null, null, null, null, null)
                            },
                            testTag = "ramp_up_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSliderRow(
                            title = stringResource(R.string.tuning_cpu_ramp_down, editingModeLabel),
                            valueText = "${(activeProfile.rampDownSpeed * 100).roundToInt()}%",
                            explanation = stringResource(R.string.tuning_cpu_ramp_down_desc),
                            value = activeProfile.rampDownSpeed,
                            valueRange = 0.02f..0.60f,
                            onValueChange = {
                                onUpdateModeScalingParams(editingMode, null, null, it, null, null, null, null, null, null)
                            },
                            testTag = "ramp_down_slider"
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        SettingSliderRow(
                            title = stringResource(R.string.tuning_gpu_headroom, editingModeLabel),
                            valueText = "+${activeProfile.gpuHeadroomPct.roundToInt()}%",
                            explanation = stringResource(R.string.tuning_gpu_headroom_desc),
                            value = activeProfile.gpuHeadroomPct,
                            valueRange = 0f..40f,
                            onValueChange = {
                                onUpdateModeScalingParams(editingMode, null, null, null, it.roundToInt().toFloat(), null, null, null, null, null)
                            },
                            testTag = "gpu_headroom_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSliderRow(
                            title = stringResource(R.string.tuning_gpu_ramp_up, editingModeLabel),
                            valueText = "${(activeProfile.gpuRampUpSpeed * 100).roundToInt()}%",
                            explanation = stringResource(R.string.tuning_gpu_ramp_up_desc),
                            value = activeProfile.gpuRampUpSpeed,
                            valueRange = 0.2f..1.0f,
                            onValueChange = {
                                onUpdateModeScalingParams(editingMode, null, null, null, null, it, null, null, null, null)
                            },
                            testTag = "gpu_ramp_up_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSliderRow(
                            title = stringResource(R.string.tuning_gpu_ramp_down, editingModeLabel),
                            valueText = "${(activeProfile.gpuRampDownSpeed * 100).roundToInt()}%",
                            explanation = stringResource(R.string.tuning_gpu_ramp_down_desc),
                            value = activeProfile.gpuRampDownSpeed,
                            valueRange = 0.02f..0.60f,
                            onValueChange = {
                                onUpdateModeScalingParams(editingMode, null, null, null, null, null, it, null, null, null)
                            },
                            testTag = "gpu_ramp_down_slider"
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_launch_burst),
                            explanation = stringResource(R.string.tuning_launch_burst_desc),
                            checked = config.normalMode.launchBurstEnabled,
                            onCheckedChange = {
                                onUpdateModeScalingParams(GovernorMode.NORMAL, null, null, null, null, null, null, it, null, null)
                            },
                            testTag = "launch_burst_switch"
                        )

                        if (config.normalMode.launchBurstEnabled) {
                            Spacer(modifier = Modifier.height(10.dp))
                            SettingSliderRow(
                                title = stringResource(R.string.tuning_launch_burst_dur),
                                valueText = stringResource(R.string.tuning_poll_interval_val, config.normalMode.launchBurstDurationMs.toInt()),
                                explanation = stringResource(R.string.tuning_launch_burst_dur_desc),
                                value = config.normalMode.launchBurstDurationMs.toFloat(),
                                valueRange = 200f..2500f,
                                onValueChange = {
                                    onUpdateModeScalingParams(GovernorMode.NORMAL, null, null, null, null, null, null, null, it.roundToInt().toLong(), null)
                                },
                                testTag = "launch_burst_duration_slider"
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            SettingSliderRow(
                                title = stringResource(R.string.tuning_launch_spike),
                                valueText = "+${config.normalMode.launchSpikeThresholdPct.roundToInt()}%",
                                explanation = stringResource(R.string.tuning_launch_spike_desc),
                                value = config.normalMode.launchSpikeThresholdPct,
                                valueRange = 15f..75f,
                                onValueChange = {
                                    onUpdateModeScalingParams(GovernorMode.NORMAL, null, null, null, null, null, null, null, null, it.roundToInt().toFloat())
                                },
                                testTag = "launch_spike_slider"
                            )

                            // v5.5.5: two independent "do not burst when..." gates, kept with the burst setup.
                            Spacer(modifier = Modifier.height(12.dp))
                            SettingSwitchRow(
                                title = stringResource(R.string.tuning_burst_batt_gate),
                                explanation = stringResource(R.string.tuning_burst_batt_gate_desc),
                                checked = config.normalMode.launchBurstBatteryGateEnabled,
                                onCheckedChange = { onUpdateLaunchBurstGate(it, null, null, null) },
                                testTag = "launch_burst_batt_gate_switch"
                            )
                            if (config.normalMode.launchBurstBatteryGateEnabled) {
                                Spacer(modifier = Modifier.height(8.dp))
                                SettingSliderRow(
                                    title = stringResource(R.string.tuning_burst_batt_level),
                                    valueText = "${config.normalMode.launchBurstMinBatteryPct}%",
                                    explanation = stringResource(R.string.tuning_burst_batt_level_desc),
                                    value = config.normalMode.launchBurstMinBatteryPct.toFloat(),
                                    valueRange = 5f..80f,
                                    onValueChange = { onUpdateLaunchBurstGate(null, it.roundToInt(), null, null) },
                                    testTag = "launch_burst_batt_level_slider"
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            SettingSwitchRow(
                                title = stringResource(R.string.tuning_burst_temp_gate),
                                explanation = stringResource(R.string.tuning_burst_temp_gate_desc),
                                checked = config.normalMode.launchBurstTempGateEnabled,
                                onCheckedChange = { onUpdateLaunchBurstGate(null, null, it, null) },
                                testTag = "launch_burst_temp_gate_switch"
                            )
                            if (config.normalMode.launchBurstTempGateEnabled) {
                                Spacer(modifier = Modifier.height(8.dp))
                                SettingSliderRow(
                                    title = stringResource(R.string.tuning_burst_temp_level),
                                    valueText = "${config.normalMode.launchBurstMaxTempC.roundToInt()}\u00B0C",
                                    explanation = stringResource(R.string.tuning_burst_temp_level_desc),
                                    value = config.normalMode.launchBurstMaxTempC,
                                    valueRange = 30f..60f,
                                    onValueChange = { onUpdateLaunchBurstGate(null, null, null, it.roundToInt().toFloat()) },
                                    testTag = "launch_burst_temp_level_slider"
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_busiest_core),
                            explanation = stringResource(R.string.tuning_busiest_core_desc),
                            checked = config.cpuLoadUsesBusiestCore,
                            onCheckedChange = onUpdateCpuLoadUsesBusiestCore,
                            testTag = "cpu_load_busiest_switch"
                        )

                        Spacer(modifier = Modifier.height(12.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_start_on_boot),
                            explanation = stringResource(R.string.tuning_start_on_boot_desc),
                            checked = config.startOnBoot,
                            onCheckedChange = onUpdateStartOnBoot,
                            testTag = "boot_start_switch"
                        )

                        Spacer(modifier = Modifier.height(12.dp))
                        val bootContext = LocalContext.current
                        var restoreLastState by remember { mutableStateOf(BootState.restoreEnabled(bootContext)) }
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_restore_last_state),
                            explanation = stringResource(R.string.tuning_restore_last_state_desc),
                            checked = restoreLastState,
                            onCheckedChange = {
                                restoreLastState = it
                                BootState.setRestoreEnabled(bootContext, it)
                            },
                            testTag = "restore_last_state_switch"
                        )
                        val guardAt = remember { BootState.guardTrippedAt(bootContext) }
                        if (guardAt > 0L) {
                            Text(
                                text = stringResource(R.string.tuning_boot_guard_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // v9.3.1 (Sections 6/7): CPU/GPU base governors, GPU devfreq info and governor warnings.
            if (selectedCategory == TuningCategory.CONTROL) {
                item(key = "base_governors_card") {
                    val cpuOptions = remember(hardwareSpec.cpuPolicies) {
                        BaseGovernorPolicy.cpuOptions(hardwareSpec.cpuPolicies.map { it.availableGovernors })
                    }
                    val gpuNode = tuningInfo.gpuDevfreqNode.ifBlank { hardwareSpec.gpu.devfreqNodePath.orEmpty() }
                    val gpuAvailable = tuningInfo.gpuAvailableGovernors.ifEmpty { hardwareSpec.gpu.availableGovernors }
                    val gpuCurrent = tuningInfo.gpuDevfreqGovernor.ifBlank { hardwareSpec.gpu.devfreqGovernor.orEmpty() }
                    val autoText = stringResource(R.string.common_auto)
                    val noneText = stringResource(R.string.common_none)
                    EcuCard {
                        Text(
                            text = stringResource(R.string.tuning_base_gov_header),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        GovernorChoiceDropdown(
                            title = stringResource(R.string.tuning_cpu_base_gov),
                            selected = config.cpuBaseGovernor.ifBlank { BaseGovernorPolicy.AUTO },
                            options = listOf(BaseGovernorPolicy.AUTO) + cpuOptions,
                            autoText = autoText,
                            enabled = cpuOptions.isNotEmpty(),
                            testTag = "cpu_base_governor_dropdown",
                            onSelect = onUpdateCpuBaseGovernor
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.tuning_cpu_base_gov_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (cpuOptions.isEmpty()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.tuning_base_gov_no_options),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (tuningInfo.cpuGovernorResolved.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.tuning_gov_status, tuningInfo.cpuGovernorResolved),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (tuningInfo.cpuGovernorWarning.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = governorWarningText(tuningInfo.cpuGovernorWarning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        if (gpuNode.isNotBlank() && gpuAvailable.isNotEmpty()) {
                            GovernorChoiceDropdown(
                                title = stringResource(R.string.tuning_gpu_base_gov),
                                selected = config.gpuBaseGovernor.ifBlank { GpuGovernorPolicy.AUTO },
                                options = listOf(GpuGovernorPolicy.AUTO) + GpuGovernorPolicy.options(gpuAvailable),
                                autoText = autoText,
                                enabled = true,
                                testTag = "gpu_base_governor_dropdown",
                                onSelect = onUpdateGpuBaseGovernor
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.tuning_gpu_base_gov_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.tuning_gpu_devfreq_node, gpuNode),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = stringResource(
                                    R.string.tuning_gpu_devfreq_governor,
                                    gpuCurrent.ifBlank { noneText }
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = stringResource(
                                    R.string.tuning_gpu_devfreq_available,
                                    gpuAvailable.joinToString().ifBlank { noneText }
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.tuning_gpu_base_gov_unavailable),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (tuningInfo.gpuGovernorResolved.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.tuning_gov_status, tuningInfo.gpuGovernorResolved),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (tuningInfo.gpuGovernorWarning.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = governorWarningText(tuningInfo.gpuGovernorWarning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (tuningInfo.gpuStabilityResult.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.tuning_gpu_stability_result, tuningInfo.gpuStabilityResult),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // 2a-ter. Background keep-alive (battery optimization + root protection)
            if (selectedCategory == TuningCategory.CONTROL) {
                item {
                    ProtectionCard(
                        enabled = config.protectFromKillEnabled,
                        status = protectionStatus,
                        onToggle = onSetProtectFromKill,
                        onReverify = onReverifyProtection
                    )
                }
                item { BatteryOptimizationCard() }
                item { AutosaveCard() }
            }

            // 2a-bis. Memory (RAM)
            if (selectedCategory == TuningCategory.CONTROL) {
                item {
                    EcuCard {
                        Text(
                            text = stringResource(R.string.tuning_ram_header),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        if (!tuningInfo.ddrSupported) {
                            Text(
                                text = stringResource(R.string.tuning_ram_unsupported),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            SettingSwitchRow(
                                title = stringResource(R.string.tuning_ram_pin_max),
                                explanation = stringResource(R.string.tuning_ram_pin_max_desc),
                                checked = config.ramPinMax,
                                onCheckedChange = { onUpdateRamPin(it, null) },
                                testTag = "ram_pin_max_switch"
                            )

                            Spacer(modifier = Modifier.height(10.dp))
                            SettingSwitchRow(
                                title = stringResource(R.string.tuning_ram_game_only),
                                explanation = stringResource(R.string.tuning_ram_game_only_desc),
                                checked = config.ramPinGameOnly,
                                onCheckedChange = { onUpdateRamPin(null, it) },
                                enabled = config.ramPinMax,
                                testTag = "ram_pin_game_only_switch"
                            )
                        }
                    }
                }
            }

            // 2b. Screen-off power saving
            if (selectedCategory == TuningCategory.SCREEN_OFF) {
                item {
                    EcuCard {
                        Text(
                            text = stringResource(R.string.tuning_screen_off_header),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_screen_off_enable),
                            explanation = stringResource(R.string.tuning_screen_off_enable_desc),
                            checked = config.screenOffSavingEnabled,
                            onCheckedChange = { onUpdateScreenOffSaving(it, null, null, null) },
                            testTag = "screen_off_saving_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSliderRow(
                            title = stringResource(R.string.tuning_screen_off_delay),
                            valueText = stringResource(R.string.tuning_screen_off_delay_val, config.screenOffDelaySec),
                            explanation = stringResource(R.string.tuning_screen_off_delay_desc),
                            value = config.screenOffDelaySec.toFloat(),
                            valueRange = 0f..60f,
                            steps = 59,
                            onValueChange = {
                                onUpdateScreenOffSaving(null, it.roundToInt().coerceIn(0, 60), null, null)
                            },
                            enabled = config.screenOffSavingEnabled,
                            testTag = "screen_off_delay_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_screen_off_music),
                            explanation = stringResource(R.string.tuning_screen_off_music_desc),
                            checked = config.screenOffExemptMusic,
                            onCheckedChange = { onUpdateScreenOffSaving(null, null, it, null) },
                            enabled = config.screenOffSavingEnabled,
                            testTag = "screen_off_exempt_music_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_screen_off_charging),
                            explanation = stringResource(R.string.tuning_screen_off_charging_desc),
                            checked = config.screenOffExemptCharging,
                            onCheckedChange = { onUpdateScreenOffSaving(null, null, null, it) },
                            enabled = config.screenOffSavingEnabled,
                            testTag = "screen_off_exempt_charging_switch"
                        )
                    }
                }
            }

            // v3.6.6 Charge sleep guard (Screen-off section)
            if (selectedCategory == TuningCategory.SCREEN_OFF) {
                item { ChargeGuardCard() }
            }

            // 2c. Overlay
            if (selectedCategory == TuningCategory.OVERLAY) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !minimalTab,
                            onClick = { minimalTab = false },
                            label = { Text(stringResource(R.string.minimal_tab_classic)) }
                        )
                        FilterChip(
                            selected = minimalTab,
                            onClick = { minimalTab = true },
                            label = { Text(stringResource(R.string.minimal_tab_minimal)) },
                            modifier = Modifier.testTag("overlay_minimal_tab")
                        )
                    }
                }
                if (minimalTab) item { FpsPillCard(config) }
                if (minimalTab) item { MinimalOverlayCard(config) }
                if (!minimalTab) item {
                    EcuCard {
                        Text(
                            text = stringResource(R.string.tuning_overlay_header),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_overlay_enable),
                            explanation = stringResource(R.string.tuning_overlay_enable_desc),
                            checked = config.overlayEnabled,
                            onCheckedChange = { onUpdateOverlay(it, null, null, null, null, null, null, false) },
                            testTag = "overlay_enabled_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_overlay_click_through),
                            explanation = stringResource(R.string.tuning_overlay_click_through_desc),
                            checked = config.overlayClickThrough,
                            onCheckedChange = { onUpdateOverlay(null, it, null, null, null, null, null, false) },
                            enabled = config.overlayEnabled,
                            testTag = "overlay_click_through_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_overlay_game_only),
                            explanation = stringResource(R.string.tuning_overlay_game_only_desc),
                            checked = config.overlayGameOnly,
                            onCheckedChange = { onUpdateOverlay(null, null, it, null, null, null, null, false) },
                            enabled = config.overlayEnabled,
                            testTag = "overlay_game_only_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_overlay_cpu_gpu_temps),
                            explanation = stringResource(R.string.tuning_overlay_cpu_gpu_temps_desc),
                            checked = config.overlayShowCpuGpuTemps,
                            onCheckedChange = onSetOverlayShowCpuGpuTemps,
                            enabled = config.overlayEnabled,
                            testTag = "overlay_show_cpu_gpu_temps_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        val autoCpuSensor = remember(hardwareSpec.thermalSensors) {
                            ThermalSensorSelector.selectCpuSensor(hardwareSpec.thermalSensors, null)
                        }
                        val autoGpuPick = remember(hardwareSpec.thermalSensors) {
                            ThermalSensorSelector.selectGpuSensor(hardwareSpec.thermalSensors, null)
                        }
                        OverlayTempSensorDropdown(
                            title = stringResource(R.string.tuning_overlay_cpu_sensor),
                            sensors = hardwareSpec.thermalSensors,
                            selectedPath = config.selectedCpuTempSensorPath,
                            autoSensor = autoCpuSensor,
                            autoIsSocFallback = false,
                            enabled = config.overlayEnabled && config.overlayShowCpuGpuTemps,
                            testTag = "overlay_cpu_sensor_dropdown",
                            onSelect = onSelectCpuTempSensor
                        )

                        Spacer(modifier = Modifier.height(8.dp))
                        OverlayTempSensorDropdown(
                            title = stringResource(R.string.tuning_overlay_gpu_sensor),
                            sensors = hardwareSpec.thermalSensors,
                            selectedPath = config.selectedGpuTempSensorPath,
                            autoSensor = autoGpuPick.sensor,
                            autoIsSocFallback = autoGpuPick.isSocFallback,
                            enabled = config.overlayEnabled && config.overlayShowCpuGpuTemps,
                            testTag = "overlay_gpu_sensor_dropdown",
                            onSelect = onSelectGpuTempSensor
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_overlay_ping),
                            explanation = stringResource(R.string.tuning_overlay_ping_desc),
                            checked = config.overlayShowPing,
                            onCheckedChange = { onSetOverlayExtras(it, null, null, null) },
                            enabled = config.overlayEnabled,
                            testTag = "overlay_show_ping_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_overlay_ram),
                            explanation = stringResource(R.string.tuning_overlay_ram_desc),
                            checked = config.overlayShowRam,
                            onCheckedChange = { onSetOverlayExtras(null, it, null, null) },
                            enabled = config.overlayEnabled,
                            testTag = "overlay_show_ram_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_overlay_battery),
                            explanation = stringResource(R.string.tuning_overlay_battery_desc),
                            checked = config.overlayShowBattery,
                            onCheckedChange = { onSetOverlayExtras(null, null, it, null) },
                            enabled = config.overlayEnabled,
                            testTag = "overlay_show_battery_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = stringResource(R.string.tuning_overlay_sparkline),
                            explanation = stringResource(R.string.tuning_overlay_sparkline_desc),
                            checked = config.overlayShowFpsSparkline,
                            onCheckedChange = { onSetOverlayExtras(null, null, null, it) },
                            enabled = config.overlayEnabled,
                            testTag = "overlay_show_sparkline_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSliderRow(
                            title = "Overlay update interval",
                            valueText = "${config.overlayRefreshMs} ms",
                            explanation = "How often the overlay redraws and reads the battery for live watts. Every redraw hands the display a new frame on top of your game, and every battery read wakes the fuel gauge, so a longer interval costs less FPS. Before 5.3.6 this was a 150 ms redraw and a battery read every 120 ms.",
                            value = config.overlayRefreshMs.toFloat(),
                            valueRange = 100f..2000f,
                            steps = 18,
                            onValueChange = { onSetOverlayRefreshMs(((it / 100f).roundToInt() * 100).coerceIn(100, 2000)) },
                            enabled = config.overlayEnabled,
                            testTag = "overlay_refresh_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = "Light FPS measurement",
                            explanation = "The overlay's FPS reading asks SurfaceFlinger for frame data many times a second, which can cause a brief hitch about every second in games. Light mode asks once every 2 seconds and skips the per-layer scans. Turn off for the old, more detailed measuring.",
                            checked = config.fpsLightMode,
                            onCheckedChange = { onSetFpsMeasure(it, null) },
                            enabled = config.overlayEnabled,
                            testTag = "fps_light_mode_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = "FPS from task callback only",
                            explanation = "No SurfaceFlinger requests at all, so no hitches from FPS measuring. Some games (those drawing into a SurfaceView) may then show no FPS.",
                            checked = config.fpsCallbackOnly,
                            onCheckedChange = { onSetFpsMeasure(null, it) },
                            enabled = config.overlayEnabled,
                            testTag = "fps_callback_only_switch"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSliderRow(
                            title = stringResource(R.string.tuning_overlay_opacity),
                            valueText = "${config.overlayOpacityPct}%",
                            explanation = stringResource(R.string.tuning_overlay_opacity_desc),
                            value = config.overlayOpacityPct.toFloat(),
                            valueRange = 30f..100f,
                            steps = 69,
                            onValueChange = {
                                onUpdateOverlay(null, null, null, it.roundToInt().coerceIn(30, 100), null, null, null, false)
                            },
                            enabled = config.overlayEnabled,
                            testTag = "overlay_opacity_slider"
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        SettingSliderRow(
                            title = stringResource(R.string.tuning_overlay_bg_opacity),
                            valueText = "${config.overlayBgOpacityPct}%",
                            explanation = stringResource(R.string.tuning_overlay_bg_opacity_desc),
                            value = config.overlayBgOpacityPct.toFloat(),
                            valueRange = 0f..100f,
                            steps = 99,
                            onValueChange = {
                                onUpdateOverlay(null, null, null, null, null, null, it.roundToInt().coerceIn(0, 100), false)
                            },
                            enabled = config.overlayEnabled,
                            testTag = "overlay_bg_opacity_slider"
                        )

                        val configuration = LocalConfiguration.current
                        val density = LocalDensity.current.density
                        val windowManager = remember(context) {
                            context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                        }
                        val overlayStrings = remember(configuration, context) {
                            OverlaySizing.OverlayStrings.fromContext(context)
                        }
                        val (screenW, screenH) = remember(
                            configuration.orientation,
                            configuration.screenWidthDp,
                            configuration.screenHeightDp
                        ) {
                            OverlaySizing.getScreenSizePx(windowManager)
                        }
                        val detailedRowCount = remember(
                            tuningInfo.clusterCount,
                            tuningInfo.clusterCpuCount,
                            hardwareSpec.cpuPolicies.size,
                            hardwareSpec.cpuPolicies.sumOf { it.relatedCpus.size },
                            config.overlayShowCpuGpuTemps,
                            config.overlayShowPing,
                            config.overlayShowRam,
                            config.overlayShowBattery
                        ) {
                            val clusters = when {
                                tuningInfo.clusterCount > 0 -> tuningInfo.clusterCount
                                hardwareSpec.cpuPolicies.isNotEmpty() -> hardwareSpec.cpuPolicies.size
                                else -> 0
                            }
                            val cores = when {
                                tuningInfo.clusterCount > 0 -> tuningInfo.clusterCpuCount
                                hardwareSpec.cpuPolicies.isNotEmpty() -> hardwareSpec.cpuPolicies.sumOf { it.relatedCpus.size }
                                else -> 0
                            }
                            val extraRows = (if (config.overlayShowPing) 1 else 0) +
                                (if (config.overlayShowRam) 1 else 0) +
                                (if (config.overlayShowBattery) 1 else 0)
                            OverlaySizing.detailedRowCount(clusters, cores, config.overlayShowCpuGpuTemps, extraRows)
                        }
                        val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        val scaleOrientLabel = stringResource(
                            if (isLandscape) R.string.tuning_overlay_orient_landscape
                            else R.string.tuning_overlay_orient_portrait
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        val headerAlpha = if (config.overlayEnabled) 1f else 0.38f
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.tuning_overlay_size_pos),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = headerAlpha)
                                )
                                Text(
                                    text = stringResource(
                                        if (fineOverlayControl) R.string.tuning_overlay_fine_on
                                        else R.string.tuning_overlay_fine_off
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = headerAlpha)
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            FilterChip(
                                selected = fineOverlayControl,
                                onClick = { fineOverlayControl = !fineOverlayControl },
                                enabled = config.overlayEnabled,
                                label = { Text(stringResource(R.string.tuning_overlay_fine_chip)) },
                                modifier = Modifier.testTag("overlay_fine_chip")
                            )
                        }

                        val activeStyle = when {
                            config.overlayDetailed -> OverlayStyle.DETAILED
                            config.overlayExpanded -> OverlayStyle.EXPANDED
                            else -> OverlayStyle.COMPACT
                        }
                        for (style in OverlayStyle.entries) key(style) {
                            Spacer(modifier = Modifier.height(14.dp))
                            OverlayStyleControls(
                                style = style,
                                isActive = style == activeStyle,
                                config = config,
                                isLandscape = isLandscape,
                                orientLabel = scaleOrientLabel,
                                screenW = screenW,
                                screenH = screenH,
                                density = density,
                                strings = overlayStrings,
                                detailedRowCount = detailedRowCount,
                                fineMode = fineOverlayControl,
                                onUpdateOverlayStyle = onUpdateOverlayStyle,
                                onSetOverlayTextScale = onSetOverlayTextScale
                            )
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        OutlinedButton(
                            onClick = { onUpdateOverlayPosition(null, null, true, isLandscape) },
                            enabled = config.overlayEnabled,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("overlay_reset_position_button")
                        ) {
                            Text(stringResource(R.string.tuning_overlay_reset_pos))
                        }
                    }
                }
            }

            // 2d. Nifty features (sensor pinning)
            if (selectedCategory == TuningCategory.NIFTY) {
                item {
                    SensorPinSection(
                        state = sensorPin,
                        isRunning = tuningInfo.isRunning,
                        onUpdate = onUpdateSensorPin
                    )
                }
                item {
                    AfterburnSection(
                        config = config,
                        telemetryFlow = telemetryFlow,
                        onUpdateAfterburn = onUpdateAfterburn,
                        installedApps = installedApps,
                        onSetBoostStrength = onSetBoostStrength
                    )
                }
                item {
                    StutterHunterSection(
                        config = config,
                        status = stutterHunterStatus,
                        installedApps = installedApps,
                        onUpdateStutterHunter = onUpdateStutterHunter,
                        onToggleWhitelist = onToggleHunterWhitelist
                    )
                }
            }

            // 3. Temperature Throttling
            if (selectedCategory == TuningCategory.THERMAL) {
                item {
                    ThermalThrottleSection(
                        config = config,
                        hardwareSpec = hardwareSpec,
                        telemetryFlow = telemetryFlow,
                        onSelectTempSensor = onSelectTempSensor,
                        onUpdateTempThrottle = onUpdateTempThrottle
                    )
                }
                item {
                    ThermalAgreementSection(
                        config = config,
                        telemetryFlow = telemetryFlow,
                        onUpdate = onUpdateThermalAgreement,
                        onPredict = onUpdateHeatPrediction
                    )
                }
            }

            // 4. Power Throttling
            if (selectedCategory == TuningCategory.POWER) {
                item {
                    PowerThrottleSection(
                        config = config,
                        telemetryFlow = telemetryFlow,
                        onUpdatePowerThrottle = onUpdatePowerThrottle,
                        onSetSmoothPowerLimit = onSetSmoothPowerLimit,
                        onSetSmoothMinConfidence = onSetSmoothMinConfidence,
                        onSetSmoothSliceMs = onSetSmoothSliceMs,
                        onSetSmoothFixDrift = onSetSmoothFixDrift
                    )
                }
                item {
                    BudgetSmoothSection(
                        config = config,
                        telemetryFlow = telemetryFlow,
                        onUpdate = onUpdateBudgetSmooth
                    )
                }
            }

            // 4b. Game Thread Controller (opened from its tile on the Tuning home page)
            if (selectedCategory == TuningCategory.GAME_THREADS) {
                gameThreadsItems(
                    config = config,
                    hardwareSpec = hardwareSpec,
                    inspection = gameThreadInspection,
                    isRefreshing = isRefreshingGameThreads,
                    installedApps = installedApps,
                    onRefresh = onRefreshGameThreads,
                    onSetEnabled = onSetGameThreadEnabled,
                    onSetAutoClassify = onSetGameThreadAutoClassify,
                    onSetSelectedGame = onSetGameThreadSelectedGame,
                    onUpsertMappings = onUpsertThreadMappings,
                    onUpdateMapping = onUpdateThreadMapping,
                    onRemoveMapping = onRemoveThreadMapping,
                    onRemoveHistoricalThread = onRemoveHistoricalThread,
                    onClearGameHistory = onClearGameThreadHistory,
                    onClearAllHistory = onClearAllThreadHistory
                )
            }

            // 5. Presets, JSON Export/Import & Hardware Details
            if (selectedCategory == TuningCategory.PRESETS) {
                item {
                    EcuCard {
                        Text(
                            text = stringResource(R.string.tuning_presets_header),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = presetNameInput,
                                onValueChange = { presetNameInput = it },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("preset_name_input"),
                                placeholder = { Text(stringResource(R.string.tuning_preset_hint)) },
                                singleLine = true
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = {
                                    if (presetNameInput.isNotBlank()) {
                                        onSavePreset(presetNameInput)
                                        presetNameInput = ""
                                    }
                                },
                                modifier = Modifier.testTag("save_preset_button")
                            ) {
                                Icon(Icons.Default.Save, contentDescription = stringResource(R.string.tuning_save_preset_cd))
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        presets.forEach { preset ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(text = preset.name, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        text = stringResource(
                                            if (preset.builtIn) R.string.tuning_preset_builtin
                                            else R.string.tuning_preset_user
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Row {
                                    OutlinedButton(
                                        onClick = { onLoadPreset(preset) },
                                        modifier = Modifier.testTag("load_preset_${preset.id}")
                                    ) {
                                        Text(stringResource(R.string.common_load))
                                    }
                                    if (!preset.builtIn) {
                                        IconButton(onClick = { onDeletePreset(preset) }) {
                                            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.tuning_delete_preset_cd))
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { exportLauncher.launch("coregovernor_config.json") },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("export_json_button")
                            ) {
                                Icon(Icons.Default.Upload, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.tuning_export_json))
                            }
                            OutlinedButton(
                                onClick = { importLauncher.launch(arrayOf("application/json", "*/*")) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("import_json_button")
                            ) {
                                Icon(Icons.Default.Download, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.tuning_import_json))
                            }
                        }
                    }
                }

                item {
                    val noneText = stringResource(R.string.common_none)
                    EcuCard {
                        Text(
                            text = stringResource(R.string.tuning_hw_header),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(
                                R.string.tuning_hw_counts,
                                hardwareSpec.cpuPolicies.size,
                                hardwareSpec.gpu.oppTable.size,
                                hardwareSpec.thermalSensors.size
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = stringResource(
                                R.string.tuning_hw_opp,
                                hardwareSpec.gpu.oppTableSourcePath ?: noneText,
                                hardwareSpec.gpu.detectedOrderNote
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(
                                R.string.tuning_hw_ged,
                                hardwareSpec.gpu.gedLoadCandidatePaths.joinToString().ifBlank { noneText }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(
                                R.string.tuning_hw_battery,
                                hardwareSpec.batteryPower.currentPath ?: noneText
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = onRediscoverHardware,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("tuning_rediscover_button")
                        ) {
                            Text(stringResource(R.string.tuning_reprobe_hw))
                        }
                    }
                }
            }
        }
    }
}

/** Size + X/Y position for one overlay style (all three are always editable, not only the active one). */
@Composable
private fun OverlayStyleControls(
    style: OverlayStyle,
    isActive: Boolean,
    config: GovernorConfig,
    isLandscape: Boolean,
    orientLabel: String,
    screenW: Int,
    screenH: Int,
    density: Float,
    strings: OverlaySizing.OverlayStrings,
    detailedRowCount: Int,
    fineMode: Boolean,
    onUpdateOverlayStyle: (OverlayStyle, Boolean, Int?, Int?, Int?, Int?, Boolean) -> Unit,
    onSetOverlayTextScale: (OverlayStyle, Int) -> Unit
) {
    val tag = style.name.lowercase()
    val styleName = stringResource(
        when (style) {
            OverlayStyle.COMPACT -> R.string.tuning_overlay_style_compact
            OverlayStyle.EXPANDED -> R.string.tuning_overlay_style_expanded
            OverlayStyle.DETAILED -> R.string.tuning_overlay_style_detailed
        }
    )
    val textScalePct = config.overlayTextScaleFor(style)
    val showCpuGpuTemps = config.overlayShowCpuGpuTemps
    val showPing = config.overlayShowPing
    val showRam = config.overlayShowRam
    val showBattery = config.overlayShowBattery
    val showFpsSparkline = config.overlayShowFpsSparkline
    val maxScalePct = remember(
        screenW,
        screenH,
        density,
        style,
        detailedRowCount,
        strings,
        textScalePct,
        showCpuGpuTemps,
        showPing,
        showRam,
        showBattery,
        showFpsSparkline
    ) {
        val (natW, natH) = OverlaySizing.measureNaturalSizeAtScaleOne(
            density,
            style,
            detailedRowCount,
            strings = strings,
            textScalePct = textScalePct,
            showCpuGpuTemps = showCpuGpuTemps,
            showPing = showPing,
            showRam = showRam,
            showBattery = showBattery,
            showFpsSparkline = showFpsSparkline
        )
        OverlaySizing.maxScalePct(screenW, screenH, style, natW, natH)
    }
    val scalePct = config.overlayScaleFor(style, isLandscape)
        .coerceIn(OverlaySizing.MIN_SCALE_PCT, maxScalePct)
    val (posX, posY) = config.overlayPosPmFor(style, isLandscape)
    val x = posX.coerceIn(0, 1000)
    val y = posY.coerceIn(0, 1000)
    val enabled = config.overlayEnabled

    Text(
        text = stringResource(
            if (isActive) R.string.tuning_overlay_style_header_active else R.string.tuning_overlay_style_header,
            styleName.replaceFirstChar { it.uppercase() }
        ),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.38f)
    )
    Spacer(modifier = Modifier.height(6.dp))
    OverlayFineSliderRow(
        title = stringResource(R.string.tuning_overlay_style_size, orientLabel),
        valueText = "$scalePct%",
        explanation = stringResource(
            R.string.tuning_overlay_style_size_desc,
            OverlaySizing.MIN_SCALE_PCT,
            maxScalePct
        ),
        value = scalePct,
        fullMin = OverlaySizing.MIN_SCALE_PCT,
        fullMax = maxScalePct,
        stepAmount = 1,
        fineHalfWindow = 10,
        fineMode = fineMode,
        onIntValueChange = { onUpdateOverlayStyle(style, isLandscape, it, null, null, null, false) },
        enabled = enabled,
        testTag = "overlay_${tag}_scale_slider"
    )
    Spacer(modifier = Modifier.height(8.dp))
    OverlayFineSliderRow(
        title = stringResource(R.string.tuning_overlay_style_pos_x, orientLabel),
        valueText = "${String.format(Locale.US, "%.1f", x / 10f)}%",
        explanation = stringResource(R.string.tuning_overlay_pos_x_desc),
        value = x,
        fullMin = 0,
        fullMax = 1000,
        stepAmount = 1,
        fineHalfWindow = 100,
        fineMode = fineMode,
        onIntValueChange = { onUpdateOverlayStyle(style, isLandscape, null, it, null, null, false) },
        enabled = enabled,
        testTag = "overlay_${tag}_pos_x_slider"
    )
    Spacer(modifier = Modifier.height(8.dp))
    OverlayFineSliderRow(
        title = stringResource(R.string.tuning_overlay_style_pos_y, orientLabel),
        valueText = "${String.format(Locale.US, "%.1f", y / 10f)}%",
        explanation = stringResource(R.string.tuning_overlay_pos_y_desc),
        value = y,
        fullMin = 0,
        fullMax = 1000,
        stepAmount = 1,
        fineHalfWindow = 100,
        fineMode = fineMode,
        onIntValueChange = { onUpdateOverlayStyle(style, isLandscape, null, null, it, null, false) },
        enabled = enabled,
        testTag = "overlay_${tag}_pos_y_slider"
    )
    Spacer(modifier = Modifier.height(8.dp))
    val bgOpacity = config.overlayBgOpacityFor(style)
    OverlayFineSliderRow(
        title = stringResource(R.string.tuning_overlay_style_bg_opacity),
        valueText = "$bgOpacity%",
        explanation = stringResource(R.string.tuning_overlay_style_bg_opacity_desc),
        value = bgOpacity,
        fullMin = 0,
        fullMax = 100,
        stepAmount = 1,
        fineHalfWindow = 10,
        fineMode = fineMode,
        onIntValueChange = { onUpdateOverlayStyle(style, isLandscape, null, null, null, it, false) },
        enabled = enabled,
        testTag = "overlay_${tag}_bg_opacity_slider"
    )
    Spacer(modifier = Modifier.height(8.dp))
    OverlayFineSliderRow(
        title = stringResource(R.string.tuning_overlay_style_text_size),
        valueText = "$textScalePct%",
        explanation = stringResource(R.string.tuning_overlay_style_text_size_desc),
        value = textScalePct,
        fullMin = OVERLAY_TEXT_SCALE_MIN_PCT,
        fullMax = OVERLAY_TEXT_SCALE_MAX_PCT,
        stepAmount = 1,
        fineHalfWindow = 10,
        fineMode = fineMode,
        onIntValueChange = { onSetOverlayTextScale(style, it) },
        enabled = enabled,
        testTag = "overlay_${tag}_text_size_slider"
    )
    Spacer(modifier = Modifier.height(4.dp))
    TextButton(
        onClick = { onUpdateOverlayStyle(style, isLandscape, null, null, null, null, true) },
        enabled = enabled,
        modifier = Modifier.testTag("overlay_${tag}_reset_position_button")
    ) {
        Text(stringResource(R.string.tuning_overlay_style_reset_pos, styleName))
    }
}

@Composable
private fun OverlayFineSliderRow(
    title: String,
    valueText: String,
    explanation: String,
    value: Int,
    fullMin: Int,
    fullMax: Int,
    stepAmount: Int,
    fineHalfWindow: Int,
    fineMode: Boolean,
    onIntValueChange: (Int) -> Unit,
    enabled: Boolean,
    testTag: String,
    modifier: Modifier = Modifier
) {
    val safeMax = fullMax.coerceAtLeast(fullMin)
    val clampedValue = value.coerceIn(fullMin, safeMax)
    var fineAnchor by remember(fineMode, fullMin, safeMax) {
        mutableIntStateOf(clampedValue)
    }
    var isDragging by remember { mutableStateOf(false) }
    var lastCommittedInDrag by remember { mutableIntStateOf(clampedValue) }
    val isNudgingRef = remember { booleanArrayOf(false) }
    val liveValueRef = remember { intArrayOf(clampedValue) }

    SideEffect {
        if (!isNudgingRef[0] && !isDragging) {
            liveValueRef[0] = clampedValue
        }
    }

    LaunchedEffect(clampedValue, fineMode, fullMin, safeMax) {
        if (!isDragging && !isNudgingRef[0]) {
            fineAnchor = clampedValue
        }
    }

    val rangeStart = if (fineMode) (fineAnchor - fineHalfWindow).coerceAtLeast(fullMin) else fullMin
    val rangeEnd = if (fineMode) (fineAnchor + fineHalfWindow).coerceAtMost(safeMax) else safeMax
    val hasSpan = rangeEnd > rangeStart
    val sliderStart = rangeStart.toFloat()
    val sliderEnd = if (hasSpan) rangeEnd.toFloat() else (rangeStart + 1).toFloat()
    val sliderVal = clampedValue.coerceIn(rangeStart, rangeEnd).toFloat()
    val contentAlpha = if (enabled) 1f else 0.38f

    fun stepBy(delta: Int) {
        val prev = liveValueRef[0]
        val next = (prev + delta).coerceIn(fullMin, safeMax)
        if (next != prev) {
            liveValueRef[0] = next
            fineAnchor = next
            onIntValueChange(next)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = valueText,
                style = MonoMetricStyle.copy(fontSize = MaterialTheme.typography.labelMedium.fontSize),
                color = MaterialTheme.colorScheme.primary.copy(alpha = contentAlpha)
            )
        }
        com.example.ui.components.PhoenixExpressiveSlider(
            value = sliderVal,
            onValueChange = { raw ->
                isDragging = true
                val snapped = raw.roundToInt().coerceIn(rangeStart, rangeEnd)
                lastCommittedInDrag = snapped
                liveValueRef[0] = snapped
                onIntValueChange(snapped)
            },
            onValueChangeFinished = {
                isDragging = false
                fineAnchor = lastCommittedInDrag.coerceIn(fullMin, safeMax)
            },
            valueRange = sliderStart..sliderEnd,
            steps = 0,
            enabled = enabled && hasSpan,
            modifier = if (testTag.isNotEmpty()) Modifier.testTag(testTag) else Modifier
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = explanation,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                NudgeButton(
                    symbol = "\u2212",
                    contentDescription = stringResource(R.string.common_decrease, title),
                    enabled = enabled && clampedValue > fullMin,
                    onPressStart = {
                        isNudgingRef[0] = true
                        liveValueRef[0] = clampedValue
                    },
                    onStep = { stepBy(-stepAmount) },
                    onPressEnd = {
                        isNudgingRef[0] = false
                        fineAnchor = liveValueRef[0].coerceIn(fullMin, safeMax)
                    },
                    testTag = if (testTag.isNotEmpty()) "${testTag}_minus" else ""
                )
                NudgeButton(
                    symbol = "+",
                    contentDescription = stringResource(R.string.common_increase, title),
                    enabled = enabled && clampedValue < safeMax,
                    onPressStart = {
                        isNudgingRef[0] = true
                        liveValueRef[0] = clampedValue
                    },
                    onStep = { stepBy(stepAmount) },
                    onPressEnd = {
                        isNudgingRef[0] = false
                        fineAnchor = liveValueRef[0].coerceIn(fullMin, safeMax)
                    },
                    testTag = if (testTag.isNotEmpty()) "${testTag}_plus" else ""
                )
            }
        }
    }
}

@Composable
private fun NudgeButton(
    symbol: String,
    contentDescription: String,
    enabled: Boolean,
    onPressStart: () -> Unit,
    onStep: () -> Unit,
    onPressEnd: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier
) {
    val latestEnabled by rememberUpdatedState(enabled)
    val latestOnPressStart by rememberUpdatedState(onPressStart)
    val latestOnStep by rememberUpdatedState(onStep)
    val latestOnPressEnd by rememberUpdatedState(onPressEnd)
    val interactionSource = remember { MutableInteractionSource() }
    val scope = rememberCoroutineScope()
    val shape = RoundedCornerShape(10.dp)
    val contentAlpha = if (enabled) 1f else 0.38f

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 0.7f else 0.3f),
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (enabled) 0.8f else 0.3f)
        ),
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(shape)
            .indication(interactionSource, ripple())
            .semantics(mergeDescendants = true) {
                this.contentDescription = contentDescription
                role = Role.Button
                if (!latestEnabled) {
                    disabled()
                } else {
                    onClick {
                        latestOnPressStart()
                        latestOnStep()
                        latestOnPressEnd()
                        true
                    }
                }
            }
            .let { if (testTag.isNotEmpty()) it.testTag(testTag) else it }
            .pointerInput(interactionSource) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (!latestEnabled) return@awaitEachGesture
                    val press = PressInteraction.Press(down.position)
                    interactionSource.tryEmit(press)
                    latestOnPressStart()

                    var cancelled = false
                    var heldRepeated = false
                    val holdStartMs = SystemClock.uptimeMillis()
                    val repeatJob = scope.launch {
                        delay(400L)
                        heldRepeated = true
                        while (isActive && latestEnabled) {
                            latestOnStep()
                            val elapsed = SystemClock.uptimeMillis() - holdStartMs
                            val interval = if (elapsed >= 1500L) 35L else 80L
                            delay(interval)
                        }
                    }

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null || !change.pressed) {
                                if (change != null && change.changedToUp()) {
                                    change.consume()
                                }
                                break
                            }
                            val distSq = (change.position - down.position).getDistanceSquared()
                            val slop = viewConfiguration.touchSlop
                            if (distSq > slop * slop || change.isConsumed) {
                                cancelled = true
                                break
                            }
                        }
                    } finally {
                        repeatJob.cancel()
                        if (cancelled) {
                            interactionSource.tryEmit(PressInteraction.Cancel(press))
                        } else {
                            interactionSource.tryEmit(PressInteraction.Release(press))
                            if (!heldRepeated && latestEnabled) {
                                latestOnStep()
                            }
                        }
                        latestOnPressEnd()
                    }
                }
            }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = symbol,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha)
            )
        }
    }
}

@Composable
private fun OverlayTempSensorDropdown(
    title: String,
    sensors: List<com.example.model.ThermalSensorSpec>,
    selectedPath: String?,
    autoSensor: com.example.model.ThermalSensorSpec?,
    autoIsSocFallback: Boolean,
    enabled: Boolean,
    testTag: String,
    onSelect: (String?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val explicit = remember(sensors, selectedPath) {
        selectedPath?.let { p -> sensors.firstOrNull { it.path == p } }
    }
    val buttonText = if (explicit != null) {
        "${explicit.label} (${String.format(Locale.US, "%.1f", explicit.initialTempC)} °C)"
    } else if (autoSensor != null) {
        if (autoIsSocFallback) {
            stringResource(R.string.tuning_overlay_sensor_auto_soc, autoSensor.label, String.format(Locale.US, "%.1f", autoSensor.initialTempC))
        } else {
            stringResource(R.string.tuning_overlay_sensor_auto_val, autoSensor.label, String.format(Locale.US, "%.1f", autoSensor.initialTempC))
        }
    } else {
        stringResource(R.string.tuning_overlay_sensor_auto_none)
    }

    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f)
    )
    Spacer(modifier = Modifier.height(4.dp))
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag)
        ) {
            Text(text = buttonText, maxLines = 1)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = {
                    val autoLabel = if (autoSensor != null) {
                        stringResource(R.string.tuning_overlay_sensor_auto_val, autoSensor.label, String.format(Locale.US, "%.1f", autoSensor.initialTempC))
                    } else {
                        stringResource(R.string.common_auto)
                    }
                    Text(autoLabel)
                },
                onClick = {
                    onSelect(null)
                    expanded = false
                }
            )
            sensors.forEach { sensor ->
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                R.string.thermal_sensor_item,
                                sensor.label,
                                String.format(Locale.US, "%.1f", sensor.initialTempC)
                            )
                        )
                    },
                    onClick = {
                        onSelect(sensor.path)
                        expanded = false
                    }
                )
            }
        }
    }
}


@Composable
private fun GovernorChoiceDropdown(
    title: String,
    selected: String,
    options: List<String>,
    autoText: String,
    enabled: Boolean,
    testTag: String,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val label = if (selected.equals("auto", ignoreCase = true)) autoText else selected
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f)
    )
    Spacer(modifier = Modifier.height(4.dp))
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag)
        ) {
            Text(text = label, maxLines = 1)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(if (option.equals("auto", ignoreCase = true)) autoText else option) },
                    onClick = {
                        onSelect(option)
                        expanded = false
                    }
                )
            }
        }
    }
}

@Composable
private fun governorWarningText(code: String): String = when (code) {
    BaseGovernorPolicy.WARN_CPU_MIN_IGNORED -> stringResource(R.string.gov_warn_cpu_min_ignored)
    BaseGovernorPolicy.WARN_CPU_POWERSAVE_SLOW -> stringResource(R.string.gov_warn_cpu_powersave_slow)
    BaseGovernorPolicy.WARN_CPU_WRITE_FAILED -> stringResource(R.string.gov_warn_cpu_write_failed)
    BaseGovernorPolicy.WARN_GPU_WRITE_FAILED -> stringResource(R.string.gov_warn_gpu_write_failed)
    BaseGovernorPolicy.WARN_GPU_FALLBACK -> stringResource(R.string.gov_warn_gpu_fallback)
    BaseGovernorPolicy.WARN_GPU_CLOCK_MISMATCH -> stringResource(R.string.gov_warn_gpu_clock_mismatch)
    BaseGovernorPolicy.WARN_GPU_TEST_NONE -> stringResource(R.string.gov_warn_gpu_test_none)
    BaseGovernorPolicy.WARN_GPU_TEST_DONE -> stringResource(R.string.gov_warn_gpu_test_done)
    else -> code
}
