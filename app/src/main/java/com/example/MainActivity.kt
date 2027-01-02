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

package com.example

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ListAlt
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.ListAlt
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.LocaleHelper
import com.example.governor.SessionExport
import com.example.governor.SessionInfo
import com.example.governor.UpdateState
import com.example.model.GovernorMode
import com.example.ui.AdaptiveRefreshCard
import com.example.ui.AppDemandCard
import com.example.ui.AppControlScreen
import com.example.ui.AppsScreen
import com.example.ui.AutoTuneScreen
import com.example.ui.ScreenOffCard
import com.example.ui.CoreGovernorViewModel
import com.example.ui.EnergyScreen
import com.example.ui.GameHudScreen
import com.example.ui.LogOpsScreen
import com.example.ui.MonitorHomeScreen
import com.example.ui.PresetsScreen
import com.example.ui.AppsControlScreen
import com.example.ui.MemoryScreen
import com.example.ui.MemoryUsageSection
import com.example.ui.ResourceMonitorScreen
import com.example.ui.MonitorScreen
import com.example.ui.DexOptUi
import com.example.ui.OppTableScreen
import com.example.ui.ProcessMonitorScreen
import com.example.ui.SystemScreen
import com.example.ui.PerformanceScreen
import com.example.ui.PhoenixBottomBar
import com.example.ui.PhoenixDestination
import com.example.ui.PhoenixTopHeader
import com.example.ui.SessionComparisonScreen
import com.example.ui.SessionDetailScreen
import com.example.ui.TuningScreen
import com.example.ui.theme.CoreGovernorTheme

enum class NavTab(
    @StringRes val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    MONITOR(R.string.nav_monitor, Icons.Filled.Speed, Icons.Outlined.Speed),
    ENERGY(R.string.nav_energy, Icons.Filled.Bolt, Icons.Outlined.Bolt),
    TUNING(R.string.nav_tuning, Icons.Filled.Tune, Icons.Outlined.Tune),
    MEMORY(R.string.nav_memory, Icons.Filled.Storage, Icons.Outlined.Storage),
    SYSTEM(R.string.nav_system, Icons.Filled.Memory, Icons.Outlined.Memory),
    APPS(R.string.nav_apps, Icons.Filled.Apps, Icons.Outlined.Apps),
    RESOURCES(R.string.nav_resources, Icons.Filled.Memory, Icons.Outlined.Memory),
    LOG(R.string.nav_log, Icons.Filled.ListAlt, Icons.Outlined.ListAlt),
    BENCHMARK(R.string.nav_benchmark, Icons.Filled.Speed, Icons.Outlined.Speed)
}

data class HudDeepLinkRequest(
    val tabName: String? = null,
    val monitorPage: Int? = null,
    val nonce: Int = 0
)

class MainActivity : ComponentActivity() {
    private var navRequestState by mutableStateOf<HudDeepLinkRequest?>(null)
    private var navNonce = 0

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        com.example.ui.theme.Appearance.init(applicationContext)
        handleNavIntent(intent)
        setContent {
            CoreGovernorTheme {
                com.example.ui.AppearanceBackground {
                    CoreGovernorRootScreen(navRequest = navRequestState)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNavIntent(intent)
    }

    private fun handleNavIntent(intent: Intent?) {
        val tabName = intent?.getStringExtra(EXTRA_NAV_TAB) ?: return
        val monitorPage = if (intent.hasExtra(EXTRA_MONITOR_PAGE)) {
            intent.getIntExtra(EXTRA_MONITOR_PAGE, -1).takeIf { it in 0..2 }
        } else null
        navNonce += 1
        navRequestState = HudDeepLinkRequest(tabName = tabName, monitorPage = monitorPage, nonce = navNonce)
    }

    override fun onStop() {
        super.onStop()
        val engine = (application as CoreGovernorApp).engine
        engine.storage.flush()
        engine.powerModel.flush()
        engine.appDemand.flush()
        engine.batteryEstimator.flush()
    }

    companion object {
        const val EXTRA_NAV_TAB = "extra_nav_tab"
        const val EXTRA_MONITOR_PAGE = "extra_monitor_page"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CoreGovernorRootScreen(
    vm: CoreGovernorViewModel = viewModel(),
    navRequest: HudDeepLinkRequest? = null
) {
    val context = LocalContext.current
    val benchmark = (context.applicationContext as CoreGovernorApp).benchmark
    com.example.ui.BenchmarkHostEffects(benchmark)

    val hardwareSpec by vm.hardwareSpec.collectAsStateWithLifecycle()
    val config by vm.config.collectAsStateWithLifecycle()
    val presets by vm.presets.collectAsStateWithLifecycle()
    // Only the active mode is read at the root, so the top bar does not recompose on every telemetry tick.
    val activeMode by vm.activeMode.collectAsStateWithLifecycle()
    val sensorPin by vm.sensorPin.collectAsStateWithLifecycle()
    val installedApps by vm.installedApps.collectAsStateWithLifecycle()
    val dexApps by vm.dexApps.collectAsStateWithLifecycle()
    val isLoadingApps by vm.isLoadingApps.collectAsStateWithLifecycle()
    val usageStatsGranted by vm.usageStatsGranted.collectAsStateWithLifecycle()
    val metricsSessions by vm.metricsSessions.collectAsStateWithLifecycle()
    val metricsRecording by vm.metricsRecording.collectAsStateWithLifecycle()
    val selectedSession by vm.selectedSession.collectAsStateWithLifecycle()
    val selectedSamples by vm.selectedSamples.collectAsStateWithLifecycle()
    val comparisonSamples by vm.comparisonSamples.collectAsStateWithLifecycle()
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    val includePrereleases by vm.includePrereleases.collectAsStateWithLifecycle()
    val dismissedUpdateVersion by vm.dismissedUpdateVersion.collectAsStateWithLifecycle()
    val protectionStatus by vm.protectionStatus.collectAsStateWithLifecycle()
    val stutterHunterStatus by vm.stutterHunterStatus.collectAsStateWithLifecycle()
    val gameThreadInspection by vm.gameThreadInspection.collectAsStateWithLifecycle()
    val isRefreshingGameThreads by vm.isRefreshingGameThreads.collectAsStateWithLifecycle()
    var showUpdatePanel by rememberSaveable { mutableStateOf(false) }

    val smartControls by vm.appControls.collectAsStateWithLifecycle()
    val appControlSettings by vm.appControlSettings.collectAsStateWithLifecycle()
    var currentTab by rememberSaveable { mutableStateOf(NavTab.MONITOR) }
    var lastMoreTab by rememberSaveable { mutableStateOf(NavTab.MEMORY) }
    var monitorRequestedPage by rememberSaveable { mutableStateOf<Int?>(null) }
    var monitorRequestedNonce by rememberSaveable { mutableStateOf(0) }
    var monitorPage by rememberSaveable { mutableStateOf(0) }
    // v5.7.0: the Memory tab's page lives here so it is kept while another tab is open.
    var memoryPage by rememberSaveable { mutableStateOf(1) }
    var appsRequestedPage by rememberSaveable { mutableStateOf<Int?>(null) }
    var appsRequestedNonce by rememberSaveable { mutableStateOf(0) }
    var autoTunePkg by rememberSaveable { mutableStateOf<String?>(null) }
    var detailSessionFileName by rememberSaveable { mutableStateOf<String?>(null) }
    var compareSessionFiles by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(navRequest?.nonce) {
        val req = navRequest ?: return@LaunchedEffect
        // v5.4.5: Metrics now lives on the Monitor tab (page 3) and Control on the Apps tab (page 1).
        val legacyMetrics = req.tabName == "METRICS"
        val legacyControl = req.tabName == "CONTROL"
        val targetTab = when {
            legacyMetrics -> NavTab.MONITOR
            legacyControl -> NavTab.APPS
            else -> NavTab.entries.firstOrNull { it.name == req.tabName }
        } ?: return@LaunchedEffect
        autoTunePkg = null
        detailSessionFileName = null
        compareSessionFiles = emptyList()
        currentTab = targetTab
        if (targetTab == NavTab.MEMORY || targetTab == NavTab.SYSTEM || targetTab == NavTab.LOG ||
            targetTab == NavTab.BENCHMARK
        ) {
            lastMoreTab = targetTab
        }
        val page = when {
            legacyMetrics -> 3
            targetTab == NavTab.MONITOR -> req.monitorPage
            else -> null
        }
        if (page != null) {
            monitorRequestedPage = page
            monitorRequestedNonce += 1
        }
        if (legacyControl) {
            appsRequestedPage = 1
            appsRequestedNonce += 1
        }
    }
    var detailCsvTarget by remember { mutableStateOf<SessionInfo?>(null) }
    val detailCsvLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        val target = detailCsvTarget
        if (uri != null && target != null) {
            vm.exportSessionCsv(target, uri)
            Toast.makeText(context, context.getString(R.string.metrics_saving_csv), Toast.LENGTH_SHORT).show()
        }
    }
    // Tracks whether the activity is started (in front), so hidden tabs never do background UI work.
    var appStarted by remember { mutableStateOf(true) }
    val activityLifecycle = (context as? ComponentActivity)?.lifecycle
    DisposableEffect(activityLifecycle) {
        val lc = activityLifecycle
        if (lc == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> {
                        appStarted = true
                        vm.setAppInForeground(true)
                    }
                    Lifecycle.Event.ON_STOP -> {
                        appStarted = false
                        vm.setAppInForeground(false)
                    }
                    else -> Unit
                }
            }
            lc.addObserver(observer)
            onDispose { lc.removeObserver(observer) }
        }
    }
    LaunchedEffect(currentTab) {
        vm.setEnergyTabVisible(currentTab == NavTab.ENERGY)
        if (currentTab == NavTab.MEMORY || currentTab == NavTab.RESOURCES) vm.refreshMemory()
    }
    LaunchedEffect(currentTab, appStarted) {
        vm.setPowerSamplerVisible(appStarted && currentTab == NavTab.ENERGY)
    }
    LaunchedEffect(currentTab, appStarted, monitorPage) {
        vm.setMetricsTabVisible(appStarted && currentTab == NavTab.MONITOR && monitorPage == 3)
    }

    // Android 13+ notification permission for Foreground Service status notification
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { }
    )
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val hasSubScreen = detailSessionFileName != null || compareSessionFiles.isNotEmpty() || autoTunePkg != null
    BackHandler(enabled = hasSubScreen || currentTab != NavTab.MONITOR) {
        when {
            detailSessionFileName != null -> detailSessionFileName = null
            compareSessionFiles.isNotEmpty() -> compareSessionFiles = emptyList()
            autoTunePkg != null -> autoTunePkg = null
            else -> currentTab = NavTab.MONITOR
        }
    }

    val hasBackground = com.example.ui.theme.Appearance.background != null
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = if (hasBackground) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            val versionSummary = when (val u = updateState) {
                is UpdateState.Checking -> stringResource(R.string.update_status_checking, vm.currentVersion)
                is UpdateState.UpToDate -> stringResource(R.string.update_status_up_to_date, vm.currentVersion)
                is UpdateState.Available -> stringResource(R.string.update_status_available, vm.currentVersion, u.latest)
                is UpdateState.Failed.RateLimited -> stringResource(
                    R.string.update_status_rate_limited,
                    vm.currentVersion,
                    com.example.governor.UpdateChecker.formatRetryTime(u.retryAtMs)
                )
                is UpdateState.Failed.Offline -> stringResource(R.string.update_status_offline, vm.currentVersion)
                is UpdateState.Failed.NoRelease -> stringResource(R.string.update_status_no_release, vm.currentVersion)
                is UpdateState.Failed.Http -> stringResource(R.string.update_status_http, vm.currentVersion, u.code)
                is UpdateState.Failed -> stringResource(R.string.update_status_failed, vm.currentVersion)
                else -> stringResource(R.string.update_status_idle, vm.currentVersion)
            }
            PhoenixTopHeader(
                versionSummary = versionSummary,
                isGameMode = activeMode == GovernorMode.GAME,
                hasBackground = hasBackground,
                scrollBehavior = scrollBehavior,
                onCheckUpdate = {
                    showUpdatePanel = true
                    vm.checkForUpdate()
                }
            )
        },
        bottomBar = {
            PhoenixBottomBar(
                currentDestination = PhoenixDestination.fromTab(currentTab),
                hasBackground = hasBackground,
                onSelect = { dest ->
                    val nextTab = when (dest) {
                        PhoenixDestination.HOME -> NavTab.MONITOR
                        PhoenixDestination.TUNE -> NavTab.TUNING
                        PhoenixDestination.ENERGY -> NavTab.ENERGY
                        PhoenixDestination.APPS -> NavTab.APPS
                        PhoenixDestination.RESOURCES -> NavTab.RESOURCES
                        PhoenixDestination.MORE -> lastMoreTab
                    }
                    if (currentTab != nextTab) {
                        autoTunePkg = null
                        detailSessionFileName = null
                        compareSessionFiles = emptyList()
                    }
                    currentTab = nextTab
                    if (nextTab == NavTab.APPS) vm.refreshUsageStatsPermission()
                }
            )
        }
    ) { innerPadding ->
        Column(Modifier.padding(innerPadding)) {
        val availUpdate = updateState as? UpdateState.Available
        val showAvailCard = availUpdate != null && (showUpdatePanel || dismissedUpdateVersion != availUpdate.latest)
        if (showAvailCard || showUpdatePanel) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .testTag("update_card"),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                )
            ) {
                Column(Modifier.padding(12.dp)) {
                    when (val u = updateState) {
                        is UpdateState.Available -> {
                            val titleText = if (u.isPrerelease) {
                                stringResource(R.string.update_card_prerelease, u.latest)
                            } else {
                                stringResource(R.string.update_card_available, u.latest)
                            }
                            Text(
                                text = titleText,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = stringResource(R.string.update_card_installed, u.current),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            if (u.notes.isNotBlank()) {
                                Text(
                                    text = u.notes,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                        }
                        is UpdateState.Checking -> {
                            Text(
                                text = stringResource(R.string.update_card_checking),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        is UpdateState.UpToDate -> {
                            Text(
                                text = stringResource(R.string.update_card_up_to_date, u.current),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        is UpdateState.Failed.RateLimited -> {
                            Text(
                                text = stringResource(
                                    R.string.update_card_rate_limited,
                                    com.example.governor.UpdateChecker.formatRetryTime(u.retryAtMs)
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        is UpdateState.Failed.Offline -> {
                            Text(
                                text = stringResource(R.string.update_card_offline),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        is UpdateState.Failed.NoRelease -> {
                            Text(
                                text = stringResource(R.string.update_card_no_release),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        is UpdateState.Failed.Http -> {
                            Text(
                                text = stringResource(R.string.update_card_http, u.code),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        is UpdateState.Failed -> {
                            Text(
                                text = u.reason,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        UpdateState.Idle -> {
                            Text(
                                text = stringResource(R.string.update_card_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.update_include_prereleases),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        androidx.compose.material3.Switch(
                            checked = includePrereleases,
                            onCheckedChange = vm::setIncludePrereleases,
                            modifier = Modifier.testTag("include_prereleases_switch")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        (com.example.governor.SelfUpdater.step.collectAsStateWithLifecycle().value as? com.example.governor.InstallStep.Error)?.let {
                            Text(it.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        }
                        val avail = updateState as? UpdateState.Available
                        if (avail != null) {
                            if (avail.pageUrl.isNotBlank()) {
                                TextButton(onClick = { vm.openUrl(avail.pageUrl) }) {
                                    Text(stringResource(R.string.update_btn_notes))
                                }
                            }
                            TextButton(
                                onClick = {
                                    vm.dismissUpdate(avail.latest)
                                    showUpdatePanel = false
                                },
                                modifier = Modifier.testTag("update_dismiss_button")
                            ) { Text(stringResource(R.string.common_dismiss)) }
                            val ctx = androidx.compose.ui.platform.LocalContext.current
                            val install by com.example.governor.SelfUpdater.step.collectAsStateWithLifecycle()
                            val now = install
                            Button(
                                enabled = now !is com.example.governor.InstallStep.Downloading &&
                                    now !is com.example.governor.InstallStep.Installing,
                                onClick = {
                                    if (!avail.downloadUrl.endsWith(".apk", ignoreCase = true)) {
                                        vm.openUrl(avail.downloadUrl)
                                    } else if (now is com.example.governor.InstallStep.Ready && now.url == avail.downloadUrl) {
                                        com.example.governor.SelfUpdater.install(ctx, (ctx.applicationContext as CoreGovernorApp).engine, now.apk)
                                    } else {
                                        com.example.governor.SelfUpdater.download(ctx, avail.downloadUrl)
                                    }
                                },
                                modifier = Modifier.testTag("update_download_button")
                            ) {
                                Text(when (now) {
                                    is com.example.governor.InstallStep.Downloading -> "${now.pct}%"
                                    is com.example.governor.InstallStep.Ready -> stringResource(R.string.update_btn_install)
                                    is com.example.governor.InstallStep.Installing -> stringResource(R.string.update_installing)
                                    is com.example.governor.InstallStep.Error -> stringResource(R.string.common_retry)
                                    else -> stringResource(R.string.update_btn_download)
                                })
                            }
                        } else {
                            TextButton(
                                onClick = { showUpdatePanel = false },
                                modifier = Modifier.testTag("update_dismiss_button")
                            ) { Text(stringResource(R.string.common_dismiss)) }
                            if (updateState !is UpdateState.Checking) {
                                TextButton(onClick = { vm.checkForUpdate() }) {
                                    Text(stringResource(R.string.common_retry))
                                }
                            }
                        }
                    }
                }
            }
        }
        Box(Modifier.weight(1f)) {
        when (currentTab) {
            NavTab.MONITOR -> {
                // Live telemetry is collected only here, so only the Monitor tab recomposes on each tick.
                // v4.6.5: a Live / Presets switch on top (same style as Log / OPPs). The telemetry is collected
                // inside the Live lambda, so the switch itself does not recompose on every tick.
                MonitorHomeScreen(
                    liveContent = {
                        val telemetry by vm.uiTelemetry.collectAsStateWithLifecycle()
                        MonitorScreen(
                            telemetry = telemetry,
                            hardwareSpec = hardwareSpec,
                            onToggleGovernor = vm::toggleGovernorRunning,
                            onSelectModeOverride = vm::setModeOverride,
                            onRediscover = vm::rediscoverHardware,
                            modifier = Modifier
                        )
                    },
                    presetsContent = {
                        PresetsScreen(
                            presets = presets,
                            currentConfig = config,
                            hardwareSpec = hardwareSpec,
                            onLoad = vm::loadPreset,
                            onSave = vm::saveNamedPreset,
                            onDelete = vm::deletePreset,
                            modifier = Modifier
                        )
                    },
                    hudContent = {
                        GameHudScreen(
                            config = config.gameHud,
                            onUpdate = vm::updateGameHud,
                            modifier = Modifier
                        )
                    },
                    metricsContent = {
                val metricsLive by vm.metricsLive.collectAsStateWithLifecycle()
                val appLabels = remember(installedApps) { installedApps.associate { it.packageName to it.label } }
                val detailInfo = remember(detailSessionFileName, metricsSessions, selectedSession) {
                    val fn = detailSessionFileName ?: return@remember null
                    metricsSessions.firstOrNull { it.fileName == fn } ?: selectedSession?.takeIf { it.fileName == fn }
                }
                val compareList = remember(compareSessionFiles, metricsSessions) {
                    compareSessionFiles.mapNotNull { fn -> metricsSessions.firstOrNull { it.fileName == fn } }
                }
                LaunchedEffect(compareList) {
                    if (compareList.size >= 2) vm.loadComparisonSamples(compareList)
                }
                LaunchedEffect(detailInfo?.fileName) {
                    if (detailInfo != null && selectedSession?.fileName != detailInfo.fileName) {
                        vm.selectSession(detailInfo)
                    }
                }
                when {
                    detailInfo != null -> {
                        val samplesForDetail = if (selectedSession?.fileName == detailInfo.fileName) selectedSamples else emptyList()
                        val detailAppName = appLabels[detailInfo.packageName] ?: detailInfo.packageName
                        SessionDetailScreen(
                            session = detailInfo,
                            samples = samplesForDetail,
                            appName = detailAppName,
                            scoreWeights = config.scoreWeights,
                            onUpdateWeights = vm::updateScoreWeights,
                            onToggleKeep = { vm.toggleSessionKept(detailInfo) },
                            onShareSummary = {
                                val text = SessionExport.summaryText(
                                    title = detailAppName,
                                    startMs = detailInfo.startMs,
                                    s = detailInfo.summary,
                                    device = Build.MODEL ?: "Android",
                                    appVersion = vm.currentVersion
                                )
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, text)
                                }
                                context.startActivity(
                                    Intent.createChooser(send, context.getString(R.string.metrics_share_chooser))
                                )
                            },
                            onExportCsv = {
                                detailCsvTarget = detailInfo
                                detailCsvLauncher.launch(detailInfo.fileName)
                            },
                            onBack = { detailSessionFileName = null },
                            modifier = Modifier
                        )
                    }
                    compareList.size >= 2 -> {
                        SessionComparisonScreen(
                            sessions = compareList,
                            samplesByFile = comparisonSamples,
                            appLabels = appLabels,
                            scoreWeights = config.scoreWeights,
                            onBack = { compareSessionFiles = emptyList() },
                            modifier = Modifier
                        )
                    }
                    else -> {
                        PerformanceScreen(
                            live = metricsLive,
                            sessions = metricsSessions,
                            selectedSession = selectedSession,
                            selectedSamples = selectedSamples,
                            recording = metricsRecording,
                            appLabels = appLabels,
                            scoreWeights = config.scoreWeights,
                            onSelectSession = vm::selectSession,
                            onDeleteSession = vm::deleteSession,
                            onDeleteAllSessions = vm::deleteAllSessions,
                            onToggleSessionKeep = vm::toggleSessionKept,
                            onOpenSessionDetail = { s ->
                                vm.selectSession(s)
                                detailSessionFileName = s.fileName
                            },
                            onOpenCompare = { list ->
                                compareSessionFiles = list.map { it.fileName }
                            },
                            onUpdateScoreWeights = vm::updateScoreWeights,
                            onClearLive = vm::clearLiveMetrics,
                            onExportCsv = vm::exportSessionCsv,
                            modifier = Modifier
                        )
                    }
                }
                    },
                    onPageChanged = { monitorPage = it },
                    requestedPage = monitorRequestedPage,
                    requestedPageNonce = monitorRequestedNonce,
                    modifier = Modifier
                )
            }
            NavTab.ENERGY -> {
                val energySnapshot by vm.powerModelSnapshot.collectAsStateWithLifecycle()
                val batterySnapshot by vm.batterySnapshot.collectAsStateWithLifecycle()
                val batteryHistory by vm.batteryHistory.collectAsStateWithLifecycle()
                val batteryWearBuckets by vm.batteryWearBuckets.collectAsStateWithLifecycle()
                val demandRows by vm.appDemandRows.collectAsStateWithLifecycle()
                val refreshUi by vm.refreshState.collectAsStateWithLifecycle()
                val screenOffSnap by vm.screenOffSnapshot.collectAsStateWithLifecycle()
                val isRunning by vm.isRunning.collectAsStateWithLifecycle()
                val launcherPinStatus by vm.launcherPinStatus.collectAsStateWithLifecycle()
                val framePacerStatus by vm.framePacerStatus.collectAsStateWithLifecycle()
                val launcherPinCpus = remember(hardwareSpec) {
                    val existing = hardwareSpec.cpuPolicies
                        .flatMap { it.relatedCpus }
                        .filter { it in 0..7 }
                        .distinct()
                        .sorted()
                    existing.ifEmpty {
                        (0 until Runtime.getRuntime().availableProcessors().coerceIn(1, 8)).toList()
                    }
                }
                EnergyScreen(
                    snapshot = energySnapshot,
                    batterySnapshot = batterySnapshot,
                    config = config,
                    isRunning = isRunning,
                    onUpdateSettings = vm::updateEfficiencySettings,
                    onUpdateBackground = vm::updateBackgroundDetection,
                    onUpdatePinning = vm::updateHogPinning,
                    onUpdateBgUserDemote = vm::updateBgUserDemote,
                    onUpdateHwcPriority = vm::updateHwcPriority,
                    onUpdateSystemUiPriority = vm::updateSystemUiPriority,
                    onResetModel = vm::resetPowerModel,
                    onExportJson = vm::exportPowerModelJson,
                    onUpdateBatterySettings = vm::updateBatterySettings,
                    onResetBatteryEstimate = vm::resetBatteryEstimate,
                    modifier = Modifier,
                    telemetryFlow = vm.uiTelemetry,
                    batteryHistory = batteryHistory,
                    onClearBatteryHistory = vm::clearBatteryHistory,
                    batteryWearBuckets = batteryWearBuckets,
                    onClearBatteryWear = vm::clearBatteryWear,
                    launcherPinStatus = launcherPinStatus,
                    availableCpus = launcherPinCpus,
                    onUpdateLauncherPin = vm::updateLauncherPin,
                    framePacerStatus = framePacerStatus,
                    onUpdateFramePacer = vm::updateFramePacer,
                    onRestoreFramePacerNow = vm::restoreFramePacerNow,
                    extraContent = {
                        item(key = "smart_app_demand") {
                            AppDemandCard(
                                config = config,
                                rows = demandRows,
                                labels = installedApps.associate { it.packageName to it.label },
                                onToggle = vm::setSmartEnabled,
                                onMode = vm::setSmartMode
                            )
                        }
                        item(key = "screen_off") {
                            ScreenOffCard(
                                config = config,
                                snap = screenOffSnap,
                                onToggle = vm::setScreenOffEnabled,
                                onReset = vm::resetScreenOff
                            )
                        }
                        item(key = "adaptive_refresh") {
                            AdaptiveRefreshCard(
                                config = config,
                                state = refreshUi,
                                onToggle = vm::setAdaptiveRefresh,
                                onHz = { i, a, d -> vm.setAdaptiveHz(i, a, d) },
                                onTest = vm::testRefreshSwitch
                            )
                        }
                    }
                )
            }
            NavTab.TUNING -> TuningScreen(
                config = config,
                hardwareSpec = hardwareSpec,
                telemetryFlow = vm.uiTelemetry,
                presets = presets,
                onUpdatePollInterval = vm::updatePollInterval,
                onUpdateAdaptivePolling = vm::updateAdaptivePolling,
                onUpdateAdaptivePollMax = vm::updateAdaptivePollMax,
                onUpdateUiFeedInterval = vm::updateUiFeedInterval,
                onSetPhoenixBoost = vm::setPhoenixBoost,
                onSetPhoenixAppFocus = vm::setPhoenixAppFocus,
                onSetBurstOvershoot = vm::setBurstOvershoot,
                onUpdateStartOnBoot = vm::updateStartOnBoot,
                onUpdateCpuLoadUsesBusiestCore = vm::updateCpuLoadUsesBusiestCore,
                onUpdateCpuBaseGovernor = vm::updateCpuBaseGovernor,
                onUpdateGpuBaseGovernor = vm::updateGpuBaseGovernor,
                onUpdateScreenOffSaving = vm::updateScreenOffSaving,
                onUpdateOverlay = vm::updateOverlay,
                onUpdateOverlayPosition = vm::updateOverlayPosition,
                onUpdateOverlayStyle = vm::updateOverlayStyle,
                onSetOverlayTextScale = vm::setOverlayTextScale,
                onSetOverlayShowCpuGpuTemps = vm::setOverlayShowCpuGpuTemps,
                onSelectCpuTempSensor = vm::selectCpuTempSensor,
                onSelectGpuTempSensor = vm::selectGpuTempSensor,
                onSetOverlayExtras = vm::setOverlayExtras,
                onSetFpsMeasure = vm::setFpsMeasure,
                onSetOverlayRefreshMs = vm::setOverlayRefreshMs,
                onUpdateRamPin = vm::updateRamPin,
                onUpdateClusterRange = vm::updateClusterRange,
                onUpdateGpuRange = vm::updateGpuRange,
                onUpdateModeScalingParams = vm::updateModeScalingParams,
                onUpdateLaunchBurstGate = vm::updateLaunchBurstGate,
                onSelectTempSensor = vm::selectTempSensor,
                onUpdateTempThrottle = vm::updateTempThrottle,
                onUpdateThermalAgreement = vm::updateThermalAgreement,
                onUpdateHeatPrediction = vm::updateHeatPrediction,
                onUpdatePowerThrottle = vm::updatePowerThrottle,
                onSavePreset = vm::saveNamedPreset,
                onLoadPreset = vm::loadPreset,
                onDeletePreset = vm::deletePreset,
                onExportJson = vm::exportJson,
                onImportJson = vm::importJson,
                onRediscoverHardware = vm::rediscoverHardware,
                sensorPin = sensorPin,
                onUpdateSensorPin = vm::updateSensorPin,
                protectionStatus = protectionStatus,
                onSetProtectFromKill = vm::setProtectFromKill,
                onReverifyProtection = vm::reverifyProtection,
                stutterHunterStatus = stutterHunterStatus,
                installedApps = installedApps,
                onUpdateStutterHunter = vm::updateStutterHunter,
                onToggleHunterWhitelist = vm::toggleHunterWhitelist,
                gameThreadInspection = gameThreadInspection,
                isRefreshingGameThreads = isRefreshingGameThreads,
                onRefreshGameThreads = vm::refreshGameThreads,
                onSetGameThreadEnabled = vm::setGameThreadEnabled,
                onSetGameThreadAutoClassify = vm::setGameThreadAutoClassify,
                onSetGameThreadSelectedGame = vm::setGameThreadSelectedGame,
                onUpsertThreadMappings = vm::upsertThreadMappings,
                onUpdateThreadMapping = vm::updateThreadMapping,
                onRemoveThreadMapping = vm::removeThreadMapping,
                onRemoveHistoricalThread = vm::removeHistoricalThread,
                onClearGameThreadHistory = vm::clearGameThreadHistory,
                onClearAllThreadHistory = vm::clearAllThreadHistory,
                modifier = Modifier
            )
            NavTab.MEMORY -> {
                PhoenixSegmentedBarHost(
                    activeTab = currentTab,
                    onSelect = { sub ->
                        lastMoreTab = sub
                        currentTab = sub
                    }
                ) {
                val memSnap by vm.memSnapshot.collectAsStateWithLifecycle()
                val memBusy by vm.memBusy.collectAsStateWithLifecycle()
                val memNote by vm.memNote.collectAsStateWithLifecycle()
                val swapMode by vm.swapMode.collectAsStateWithLifecycle()
                val bootApply by vm.bootApply.collectAsStateWithLifecycle()
                val kswapdPrefs by vm.kswapdPrefs.collectAsStateWithLifecycle()
                val artPrefs by vm.artPrefs.collectAsStateWithLifecycle()
                val dexPrefs by vm.dexPrefs.collectAsStateWithLifecycle()
                val dexProviders by vm.dexProviders.collectAsStateWithLifecycle()
                val zswapSaved by vm.zswapSaved.collectAsStateWithLifecycle()
                val zwbSaved by vm.zwbSaved.collectAsStateWithLifecycle()
                val zwbLive by vm.zwbLive.collectAsStateWithLifecycle()
                val zwbRates by vm.zwbRates.collectAsStateWithLifecycle()
                val zwbLifetime by vm.zwbLifetimeBytes.collectAsStateWithLifecycle()
                val lmkPrefs by vm.lmkPrefs.collectAsStateWithLifecycle()
                val acSettings by vm.appControlSettings.collectAsStateWithLifecycle()
                MemoryScreen(
                    snapshot = memSnap,
                    busy = memBusy,
                    note = memNote,
                    onRefresh = vm::refreshMemory,
                    onDismissNote = vm::dismissMemNote,
                    onApplyZram = vm::applyZram,
                    onApplySwapFile = vm::applySwapFile,
                    onApplyVm = vm::applyVm,
                    swapMode = swapMode,
                    bootApply = bootApply,
                    onBootApply = vm::setBootApply,
                    onApplyPriority = vm::applySwapPriority,
                    kswapdPrefs = kswapdPrefs,
                    onApplyKswapd = vm::applyKswapd,
                    onResetKswapd = vm::resetKswapd,
                    artPrefs = artPrefs,
                    onApplyArt = vm::applyArt,
                    onResetArt = vm::resetArt,
                    dexOpt = DexOptUi(
                        state = vm.dexState,
                        prefs = dexPrefs,
                        providers = dexProviders,
                        apps = dexApps,
                        onPrefs = vm::setDexPrefs,
                        onRefreshProviders = vm::refreshDexProviders,
                        onStart = vm::startDexOpt,
                        onCancel = vm::cancelDexOpt,
                        onClear = vm::clearDexResults
                    ),
                    zswapSaved = zswapSaved,
                    onApplyZswap = vm::applyZswap,
                    onForgetZswap = vm::forgetZswap,
                    onRefreshZswap = vm::refreshZswap,
                    lmkPrefs = lmkPrefs,
                    relaxInAppControl = acSettings.relaxLmkd,
                    onApplyLmk = vm::applyLmk,
                    onResetLmk = vm::resetLmk,
                    zwbSaved = zwbSaved,
                    onApplyZramWriteback = vm::applyZramWriteback,
                    onWriteBackNow = vm::writeBackNow,
                    onForgetZramWriteback = vm::forgetZramWriteback,
                    onRefreshZwb = vm::refreshZwb,
                    zwbLive = zwbLive,
                    zwbRates = zwbRates,
                    zwbLifetimeBytes = zwbLifetime,
                    onResetZwbLifetime = vm::resetZwbLifetime,
                    page = memoryPage,
                    onPage = { memoryPage = it },
                    modifier = Modifier
                )
                }
            }
            NavTab.APPS -> {
                AppsControlScreen(
                    showSwitch = autoTunePkg == null,
                    requestedPage = appsRequestedPage,
                    requestedPageNonce = appsRequestedNonce,
                    appsContent = {
                val atPkg = autoTunePkg
                if (atPkg != null) {
                    val label = installedApps.firstOrNull { it.packageName == atPkg }?.label ?: atPkg
                    val pkgSessions = remember(metricsSessions, atPkg) {
                        metricsSessions.filter { it.packageName == atPkg }
                    }
                    AutoTuneScreen(
                        packageName = atPkg,
                        appName = label,
                        config = config,
                        sessions = pkgSessions,
                        onSetEnabled = { vm.setAutoTuneEnabled(atPkg, it) },
                        onSetMode = { vm.setAutoTuneMode(atPkg, it) },
                        onSetMinMinutes = { vm.setAutoTuneMinMinutes(atPkg, it) },
                        onSetPaused = { vm.setAutoTunePaused(atPkg, it) },
                        onToggleLockParam = { vm.toggleAutoTuneLock(atPkg, it) },
                        onApplySuggestion = { vm.applyAutoTuneSuggestion(atPkg) },
                        onResetToBaseline = { vm.resetAutoTuneToBaseline(atPkg) },
                        onRevertToUserSettings = { vm.revertAutoTuneToUserSettings(atPkg) },
                        onRetune = { vm.retuneAutoTune(atPkg) },
                        onUpdateProfile = { vm.setPerGameProfile(atPkg, it) },
                        onOpenSessionDetail = { s ->
                            vm.selectSession(s)
                            detailSessionFileName = s.fileName
                            currentTab = NavTab.MONITOR
                            monitorRequestedPage = 3
                            monitorRequestedNonce += 1
                            autoTunePkg = null
                        },
                        onCompareTrialWithBaseline = { baseFn, trialFn ->
                            compareSessionFiles = listOf(baseFn, trialFn)
                            detailSessionFileName = null
                            currentTab = NavTab.MONITOR
                            monitorRequestedPage = 3
                            monitorRequestedNonce += 1
                            autoTunePkg = null
                        },
                        onBack = { autoTunePkg = null },
                        modifier = Modifier
                    )
                } else {
                    AppsScreen(
                        installedApps = installedApps,
                        isLoadingApps = isLoadingApps,
                        gamePackages = config.gamePackages,
                        usageStatsGranted = usageStatsGranted,
                        onToggleGamePackage = vm::toggleGamePackage,
                        onRefreshUsageStats = vm::refreshUsageStatsPermission,
                        modifier = Modifier,
                        smartControls = smartControls,
                        onSmartSet = vm::smartSetControl,
                        onSmartReset = vm::smartResetApp,
                        autoTuneByPkg = config.autoTuneByPkg,
                        perGameProfiles = config.perGameProfiles,
                        onOpenAutoTune = { autoTunePkg = it.packageName }
                    )
                }
                    },
                    controlContent = {
                        AppControlScreen(
                installedApps = installedApps,
                isLoadingApps = isLoadingApps,
                settings = appControlSettings,
                statusFlow = vm.appControlStatus,
                onSetEnabled = vm::appControlSetEnabled,
                onUpdateSettings = vm::appControlUpdate,
                onSetRule = vm::appControlSetRule,
                modifier = Modifier
            )
                    },
                    modifier = Modifier
                )
            }
            NavTab.RESOURCES -> {
                val procRows by vm.systemRows.collectAsStateWithLifecycle()
                val sysError by vm.systemError.collectAsStateWithLifecycle()
                val sysNote by vm.systemNote.collectAsStateWithLifecycle()
                val threshold by vm.culpritThreshold.collectAsStateWithLifecycle()
                val labels = remember(installedApps) { installedApps.associate { it.packageName to it.label } }
                val memSnap by vm.memSnapshot.collectAsStateWithLifecycle()
                val zwbSaved by vm.zwbSaved.collectAsStateWithLifecycle()
                val zwbLifetime by vm.zwbLifetimeBytes.collectAsStateWithLifecycle()
                ResourceMonitorScreen(
                    memoryDetail = { MemoryUsageSection(memSnap, zwbSaved, zwbLifetime, vm::refreshMemory) },
                    processes = {
                        ProcessMonitorScreen(
                            onVisible = vm::setSystemTabVisible,
                            rows = procRows,
                            error = sysError,
                            note = sysNote,
                            thresholdPct = threshold,
                            appLabels = labels,
                            onThreshold = vm::setCulpritThreshold,
                            onKill = vm::killApp,
                            onDismissNote = vm::dismissSystemNote
                        )
                    }
                )
            }
            NavTab.SYSTEM -> {
                PhoenixSegmentedBarHost(
                    activeTab = currentTab,
                    onSelect = { sub ->
                        lastMoreTab = sub
                        currentTab = sub
                    }
                ) {
                val rating by vm.deviceRating.collectAsStateWithLifecycle()
                val history by vm.ratingHistory.collectAsStateWithLifecycle()
                val channel by vm.channelScores.collectAsStateWithLifecycle()
                SystemScreen(
                    rating = rating,
                    history = history,
                    channel = channel,
                    onRefreshChannel = vm::refreshChannelScores,
                    deviceInfo = vm::deviceInfo,
                    onResetRating = vm::resetRating,
                    modifier = Modifier
                )
                }
            }
            NavTab.BENCHMARK -> {
                PhoenixSegmentedBarHost(
                    activeTab = currentTab,
                    onSelect = { sub ->
                        lastMoreTab = sub
                        currentTab = sub
                    }
                ) {
                    com.example.ui.BenchmarkScreen(
                        controller = benchmark,
                        cpuMaxC = config.tempThrottle.cpuCutoffC,
                        gpuMaxC = config.tempThrottle.gpuCutoffC
                    )
                }
            }
            NavTab.LOG -> {
                PhoenixSegmentedBarHost(
                    activeTab = currentTab,
                    onSelect = { sub ->
                        lastMoreTab = sub
                        currentTab = sub
                    }
                ) {
                // v6.1.8: logs are only read while the Log tab is open, so the root does not recompose on log bursts.
                val logs by vm.logs.collectAsStateWithLifecycle()
                // v6.0.0: the self-profiler updates about once a second, independent of the screen feed.
                val profiler by vm.profiler.collectAsStateWithLifecycle()
                LogOpsScreen(
                    logs = logs,
                    onClearLogs = vm::clearLogs,
                    profiler = profiler,
                    oppsContent = {
                        OppTableScreen(
                            hardwareSpec = hardwareSpec,
                            telemetryFlow = vm.uiTelemetry,
                            onRefreshTable = vm::refreshGpuOppTable,
                            modifier = Modifier
                        )
                    },
                    modifier = Modifier
                )
                }
            }
        }
        }
        }
    }
}

@Composable
private fun PhoenixSegmentedBarHost(
    activeTab: NavTab,
    onSelect: (NavTab) -> Unit,
    content: @Composable () -> Unit
) {
    val selectedIndex = when (activeTab) {
        NavTab.SYSTEM -> 1
        NavTab.LOG -> 2
        NavTab.BENCHMARK -> 3
        else -> 0
    }
    Column(modifier = Modifier.fillMaxSize()) {
        com.example.ui.components.PhoenixSegmentedBar(
            labels = listOf(
                stringResource(R.string.nav_memory),
                stringResource(R.string.nav_system),
                stringResource(R.string.nav_log),
                stringResource(R.string.nav_benchmark)
            ),
            selectedIndex = selectedIndex,
            onSelect = { idx ->
                onSelect(
                    when (idx) {
                        1 -> NavTab.SYSTEM
                        2 -> NavTab.LOG
                        3 -> NavTab.BENCHMARK
                        else -> NavTab.MEMORY
                    }
                )
            },
            testTags = listOf("nav_memory", "nav_system", "nav_log", "nav_benchmark"),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            content()
        }
    }
}
