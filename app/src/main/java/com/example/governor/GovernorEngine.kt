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

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.example.data.withThreadHistoryOf
import com.example.data.withoutThreadHistory
import com.example.data.ConfigStorage
import com.example.data.OriginalCpuBackup
import com.example.data.OriginalHardwareBackup
import com.example.model.withFpsPillOf
import com.example.model.BatteryState
import com.example.model.ClusterLiveState
import com.example.model.CpuPolicySpec
import com.example.model.GpuSpec
import com.example.model.GpuOpp
import com.example.model.EffectiveGameConfig
import com.example.model.GovernorConfig
import com.example.model.GovernorMode
import com.example.model.ModeProfile
import com.example.model.GpuLiveState
import com.example.model.HardwareSpec
import com.example.model.LogEntry
import com.example.model.LogLevel
import com.example.model.ModeOverride
import com.example.model.PowerThrottleConfig
import com.example.model.PowerUnitScale
import com.example.model.PresetItem
import com.example.model.TelemetrySample
import com.example.model.TelemetryState
import com.example.model.TickProfilerSnapshot
import com.example.root.ControlLoopWriter
import com.example.root.FastWriter
import com.example.root.RootShell
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

private val WHITESPACE_REGEX = Regex("\\s+")

/** No throttle cap goes below this share of the allowed clock range. */
private const val MIN_CAP_PCT = 5f
private const val EARLY_MAX_CUT_PCT = 12f


/** How long a power reading may be reused when a fresh one cannot be read. */
private const val STALE_POWER_REUSE_MS = 2_500L

/** v3.8.1: weight of the newest power sample in the overlay's live watts (higher = faster, noisier). */
private const val LIVE_WATTS_ALPHA = 0.6f

/** v3.8.2: how often the overlay's own power reader samples the battery nodes. */
private const val LIVE_SAMPLER_PERIOD_MS = 120L

/** v3.8.2: while the overlay's own reader has published this recently, the control tick leaves liveWatts alone. */
private const val LIVE_SAMPLER_FRESH_MS = 600L
private const val LOG_FLUSH_MIN_INTERVAL_MS = 250L

/** v6.4.2: how often the raw current_now change rate is summarized, to establish the fuel-gauge floor. */
private const val CURRENT_CHANGE_LOG_MS = 10_000L

/**
 * v6.0.0: the governor / min / max limits stay the same for long stretches, so they are read at most every
 * [STATIC_READ_PERIOD_MS], and only re-read early (after a write) once [STATIC_READ_MIN_GAP_MS] has passed.
 */
private const val STATIC_READ_PERIOD_MS = 1_500L
private const val STATIC_READ_MIN_GAP_MS = 500L

/**
 * v6.0.0: the background process scan (every process in the background cpusets, through root) only runs while
 * total CPU load is at least this. Below it there is no contention to find, so the scan is skipped.
 */
private const val BG_SCAN_MIN_CPU_PCT = 30f

/**
 * v7.2.0: same result as `GovernorMath.capacityTargetKhz(ladder.subList(0, endIndex + 1), utilPct)`
 * without allocating the subList on every projection point.
 */
private fun capacityTargetKhz(ladder: List<Long>, endIndex: Int, utilPct: Float): Long {
    if (ladder.isEmpty() || endIndex < 0) return 0L
    val end = endIndex.coerceAtMost(ladder.lastIndex)
    val floor = ladder[0]
    if (end == 0) return floor
    val ceiling = ladder[end]
    val needKhz = (ceiling * (utilPct.coerceIn(0f, 100f) / 100f)).toLong()
    var best = floor
    var bestDiff = Long.MAX_VALUE
    var i = 0
    while (i <= end) {
        val f = ladder[i]
        val d = abs(f - needKhz)
        if (d < bestDiff || (d == bestDiff && f < best)) {
            best = f
            bestDiff = d
        }
        i++
    }
    return best
}

/** v6.0.0: after this many untrusted helper read replies, reads fall back to the shared shell for the session. */
private const val MAX_HELPER_READ_FAILURES = 3

/** v6.0.0: the stretched sleep probes /proc/stat directly at most this often to end the stretch on a spike. */
private const val STRETCH_PROBE_MIN_GAP_MS = 120L

/**
 * Single authoritative governor controller for CoreGovernor v2.
 * GPU control operates solely via real OPP indexes written to /proc/gpufreqv2/fix_target_opp_index.
 */
class GovernorEngine(context: Context) {

    // IMPORTANT: log state must be declared FIRST. Stores below (RatingStore, etc.) call log()
    // from their constructors; if these were declared later they'd still be null -> crash on startup.
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()
    private val logIdSeq = AtomicLong(1L)
    // v6.1.8: coalesce log-publish snapshots (250 ms) so a burst does not copy the 400-entry list per line.
    private val logLock = Any()
    private val logRing = ArrayDeque<LogEntry>()
    private var logLastFlushMs = 0L
    private var logFlushScheduled = false
    // v6.1.8: declared with the log state because log() may schedule flushes from early store constructors.
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val appContext = context.applicationContext
    val storage = ConfigStorage(appContext)
    val rootShell = RootShell().apply {
        onLog = { msg -> log(LogLevel.INFO, "RootShell", msg) }
    }

    /**
     * v3.7.0 second root shell for slow, occasional jobs (thread scan, process scans, FPS dumpsys), so they
     * can never queue in front of the control loop's power/frequency reads. Writes stay on [rootShell].
     */
    val bgShell = RootShell().apply {
        onLog = { msg -> log(LogLevel.INFO, "RootShell(bg)", msg) }
    }

    /**
     * v3.7.0 third root shell: process scans (Stutter Hunter, System tab) get their own lane so they can
     * never queue behind the thread scan or the FPS dumpsys on [bgShell]. Read-only; writes stay on [rootShell].
     */
    val scanShell = RootShell().apply {
        onLog = { msg -> log(LogLevel.INFO, "RootShell(scan)", msg) }
    }

    /**
     * v4.0.8 fourth root shell: only the Game Thread Controller's scan and taskset writes. A scan can hold a shell for
     * several seconds in a busy game; on [bgShell] it queued the FPS reads behind it (FPS updated about every 8 s).
     */
    val threadShell = RootShell().apply {
        onLog = { msg -> log(LogLevel.INFO, "RootShell(thread)", msg) }
    }
    /**
     * v4.3.1 Dedicated non-blocking, bounded, coalescing control-loop writers for CPU and GPU.
     * Isolated from [rootShell] (130 ms polling reads).
     */
    private val controlCpuFastWriter: FastWriter by lazy {
        FastWriter(
            apkPath = appContext.applicationInfo.sourceDir,
            label = "Control CPU fast writer",
            niceName = "cg-fastwrite-cpu"
        ) { msg -> log(LogLevel.INFO, "ControlCpu", msg) }
    }
    private val controlGpuFastWriter: FastWriter by lazy {
        FastWriter(
            apkPath = appContext.applicationInfo.sourceDir,
            label = "Control GPU fast writer",
            niceName = "cg-fastwrite-gpu"
        ) { msg -> log(LogLevel.INFO, "ControlGpu", msg) }
    }
    private val controlCpuWriter: ControlLoopWriter by lazy {
        ControlLoopWriter(
            channelTag = "ControlCpu",
            fastWriter = controlCpuFastWriter,
            fallbackWriteOrdered = { writes -> rootShell.writeSysfsOrdered(writes) },
            onLog = { isErr, tag, msg -> log(if (isErr) LogLevel.ERROR else LogLevel.INFO, tag, msg) }
        )
    }
    private val controlGpuWriter: ControlLoopWriter by lazy {
        ControlLoopWriter(
            channelTag = "ControlGpu",
            fastWriter = controlGpuFastWriter,
            fallbackWriteOrdered = { writes -> rootShell.writeSysfsOrdered(writes) },
            onLog = { isErr, tag, msg -> log(if (isErr) LogLevel.ERROR else LogLevel.INFO, tag, msg) }
        )
    }

    /**
     * v6.0.0 Dedicated root helper for the control loop's reads. It reads all of one tick's files and answers in one
     * compact line, with no shell command, no forked `cat` and no delimiter echoes; that is the single largest
     * saving of a tick. It is a separate helper process from the writers, so its calls never wait behind a write,
     * and every failure falls back to [RootShell.readFilesBatch] for that tick.
     */
    private val fastReader: FastWriter by lazy {
        FastWriter(
            apkPath = appContext.applicationInfo.sourceDir,
            label = "Fast reader",
            niceName = "cg-fastread"
        ) { msg -> log(LogLevel.INFO, "FastRead", msg) }
    }

    /** v6.0.0 Self-profiler: the app's own CPU share and the real cost of each tick phase (shown in the Log tab). */
    private val profiler = GovernorProfiler()
    private val _profilerStatus = MutableStateFlow(TickProfilerSnapshot())
    val profilerStatus: StateFlow<TickProfilerSnapshot> = _profilerStatus.asStateFlow()
    private var profilerJob: Job? = null

    /** v6.0.0: helper replies that did not match the request; after a few, reads stay on the shell for the session. */
    private var helperReadFailures = 0
    private var helperReadGivenUp = false
    private var helperReadAnnounced = false

    /** v6.0.0: last real values of the seldom-changing control files (governor / min / max), with their read time. */
    private val staticFiles = HashMap<String, String>()
    private var lastStaticReadAtMs = 0L
    @Volatile private var staticReadDirty = true

    /** v6.0.0: true while the background process scan is paused for lack of CPU load (logged on change only). */
    private var bgScanPaused = false
    private var lastBgSkipCountedMs = 0L

    /** v6.0.0: the CPU ids of the running tick, reused by the stretched-sleep spike probe (no per-slice allocation). */
    private var tickCpuIds: List<Int> = emptyList()
    private val discovery = HardwareDiscovery(rootShell)
    private val foregroundDetector = ForegroundDetector(appContext, rootShell) { interaction.lastTouchMs }

    /** Sensor pinning (Nifty features). Own settings; runs only while the governor is running. */
    val sensorPinner = SensorPinner(appContext) { level, tag, msg -> log(level, tag, msg) }

    /** Root keep-alive protections + watchdog manager (Fix 4). */
    val processProtection = ProcessProtectionManager(appContext, rootShell) { level, tag, msg ->
        log(level, tag, msg)
    }

    private var controlJob: Job? = null

    /** Live and saved history for the Performance Metrics tab. */
    val metrics = MetricsRecorder(java.io.File(appContext.filesDir, "metrics_sessions"), engineScope) { level, tag, msg ->
        log(level, tag, msg)
    }

    /** Overall device rating totals (rating.json). */
    val rating = RatingStore(java.io.File(appContext.filesDir, "rating.json"), engineScope) { level, tag, msg ->
        log(level, tag, msg)
    }

    val ratingHistory = RatingHistory(java.io.File(appContext.filesDir, "rating_history.json"))
    /** Usage since the last history point (separate from the all-time rating). */
    private val ratingWindow = RatingStore(java.io.File(appContext.filesDir, "rating_window.json"), engineScope) { level, tag, msg ->
        log(level, tag, msg)
    }
    private val heatPredictor = HeatPredictor()
    private val floorHold = FloorHold()
    private var floorEasing = false

    /** Hash of the throttle settings; stored so a change is still seen after a restart. */
    private fun noteRatingSettings() {
        val c = _config.value
        val sig = (c.tempThrottle.toString() + c.powerThrottle.toString()).hashCode()
        val prefs = appContext.getSharedPreferences("rating_history", 0)
        if (prefs.contains("sig") && prefs.getInt("sig", 0) != sig) {
            prefs.edit().putBoolean("changed", true).apply()
            ratingWindow.reset() // don't mix two setups in one score
        }
        if (!prefs.contains("sig") || prefs.getInt("sig", 0) != sig) prefs.edit().putInt("sig", sig).apply()
    }

    private fun recordRatingPoint() {
        val agg = ratingWindow.snapshot.value
        if (agg.seconds < RatingModel.MIN_SECONDS) return
        val score = RatingModel.compute(agg, null).score ?: return
        val prefs = appContext.getSharedPreferences("rating_history", 0)
        ratingHistory.add(ScorePoint(System.currentTimeMillis(), score, prefs.getBoolean("changed", false)))
        prefs.edit().putBoolean("changed", false).apply()
        ratingWindow.reset()
    }

    fun resetRatingData() {
        rating.reset(); ratingWindow.reset(); ratingHistory.clear()
    }

    init {
        metrics.onSample = { s, inGame ->
            rating.add(s.fps, s.watts, s.tempC, s.cpuLoadPct, inGame, s.batteryState.isPluggedOrCharging)
            noteRatingSettings()
            ratingWindow.add(s.fps, s.watts, s.tempC, s.cpuLoadPct, inGame, s.batteryState.isPluggedOrCharging)
            recordRatingPoint()
        }
        metrics.snapshotProvider = { pkg ->
            val cleanPkg = pkg.ifBlank { _telemetry.value.foregroundPackage }
            val preparedCfg = prepareAutoTuneForSessionStart(cleanPkg)
            val eff = AutoTuneLogic.resolveEffectiveForGame(preparedCfg, cleanPkg)
            SessionTweakSnapshot.capture(preparedCfg, eff, cleanPkg)
        }
        metrics.onSessionSaved = { savedInfo ->
            engineScope.launch(Dispatchers.Default) {
                handleSessionSavedForAutoTune(savedInfo)
            }
        }
    }

    private val orchestrator = ResourceOrchestrator()
    private val hogPinner by lazy { HogPinner(appContext, rootShell) }
    private var lastPinSequence = 0L
    private val backgroundIsolator by lazy { BackgroundIsolator(appContext, rootShell) }
    /** v9.1.0: dedicated root shell for the priority controller so its scans never share another shell. */
    private val priorityShell = RootShell().apply {
        onLog = { msg -> log(LogLevel.INFO, "PriorityShell", msg) }
    }
    private val foregroundPriority by lazy {
        ForegroundPriorityController(appContext, priorityShell) { msg ->
            log(LogLevel.INFO, "ForegroundPriority", msg)
        }
    }
    /** v8.1.0: pins all threads of the default launcher package to the selected cores. */
    private val launcherPinner by lazy {
        LauncherPinner(appContext, rootShell) { level, tag, msg -> log(level, tag, msg) }
    }
    val launcherPinStatus: StateFlow<LauncherPinStatus> get() = launcherPinner.status

    /** v9.0.0: experimental off-by-default event-driven frame pacing priority. */
    private val framePacer by lazy {
        FramePacerController(
            context = appContext,
            shell = rootShell,
            log = { level, tag, msg -> log(level, tag, msg) },
            ownPid = android.os.Process.myPid(),
            fpsProvider = { _telemetry.value.fps },
            lastTouchMsProvider = { interaction.lastTouchMs },
            preferredCoresProvider = { fastestCoresFor(_hardwareSpec.value) },
            hogPinnedPidsProvider = { hogPinner.pinnedPids() },
            launcherTargetProvider = { launcherPinner.currentLauncherTarget() }
        )
    }
    val framePacerStatus: StateFlow<FramePacerStatus> get() = framePacer.status

    private fun fastestCoresFor(spec: HardwareSpec): Set<Int> {
        val policies = spec.cpuPolicies.filter { it.relatedCpus.isNotEmpty() }
        val fastest = policies.maxByOrNull { it.availableFreqsKhz.lastOrNull() ?: it.origMaxFreqKhz } ?: return emptySet()
        return fastest.relatedCpus.filter { it in 0..7 }.toSet()
    }

    suspend fun restoreFramePacerNow() {
        framePacer.restoreAll("Restore all now")
    }

    /** On-device learned power model & opt-in efficiency governor helper. */
    private val phoenixMemory by lazy {
        PhoenixMemory(java.io.File(appContext.filesDir, "phoenix_memory.json")) { log(LogLevel.INFO, "PhoenixMemory", it) }
    }
    val powerModel = PowerModel(java.io.File(appContext.filesDir, "power_model.json")) { level, tag, msg ->
        log(level, tag, msg)
    }.also { it.blendLearnedIntoCalibration = false }

    /** Long-term battery capacity estimator & charge/discharge energy integrator. */
    val batteryEstimator = BatteryEstimator(java.io.File(appContext.filesDir, "battery_model.json"), engineScope) { level, tag, msg ->
        log(level, tag, msg)
    }

    /** v4.2.0: a week of battery level/power/temperature history for the Energy screen graphs. */
    val batteryHistory = BatteryHistoryStore(java.io.File(appContext.filesDir, "battery_history.csv"), engineScope)

    /** Last 24 h of average CPU cluster and GPU load per foreground app. */
    val appUsage = AppUsageLog(java.io.File(appContext.filesDir, "app_usage.tsv"), engineScope)

    /** v4.4.0: 90-day daily battery wear estimator & breakdown buckets. */
    val batteryWear = BatteryWearStore(java.io.File(appContext.filesDir, "battery_wear.csv"), engineScope)

    /** v2.7.0 Smart app profiles: per-app learned demand + ceilings/floors. */
    val appDemand = AppDemandModel(java.io.File(appContext.filesDir, "app_profiles.json"), engineScope, { l, t, m -> log(l, t, m) }) { pkg ->
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) appContext.packageManager.getApplicationInfo(pkg, 0).category else -1
        } catch (_: Throwable) {
            -1
        }
    }

    /** v2.7.0 Shared touch interaction signal (smart profiles + adaptive refresh). */
    val interaction = InteractionSignal(engineScope) { l, t, m -> log(l, t, m) }

    init {
        // v9.3.1 (Section 1): additive listener wakes a stretched sleep immediately without touching onTouch.
        interaction.addOnTouchListener { touchWake.trySend(Unit) }
    }

    /** v2.7.1 Screen-off power analysis. */
    val screenOff = ScreenOffAnalyzer(appContext, rootShell, engineScope, { _config.value.screenOffAnalysisEnabled }) { l, t, m -> log(l, t, m) }

    /** v3.6.6 Charge sleep guard (stops background apps while charging with the screen off) and fast wake. */
    val chargeGuard = ChargeGuard(
        ctx = appContext,
        rootShell = rootShell,
        scope = engineScope,
        isCharging = { stableBatteryState.isPluggedOrCharging || isDeviceCharging() },
        onWakeHint = { onWakeHint() }
    ) { l, t, m -> log(l, t, m) }

    /** v4.6.0 App Control tab: background rules, wake-up limits, freezing and app priority. Runs on the scan shell. */
    val appControl = AppControlManager(
        ctx = appContext,
        shell = scanShell,
        scope = engineScope,
        foregroundPkg = { _telemetry.value.foregroundPackage },
        isScreenOn = { isScreenInteractive }
    ) { l, t, m -> log(l, t, m) }

    @Volatile private var wakeBoostUntilMs = 0L
    private val WAKE_BOOST_MS = 2500L

    /** v2.7.0 Adaptive refresh rate. */
    val refreshCtl = RefreshRateController(
        context = appContext,
        rootShell = rootShell,
        scope = engineScope,
        log = { l, t, m -> log(l, t, m) },
        interaction = interaction,
        cfgProvider = { _config.value },
        fpsProvider = { _telemetry.value.fps },
        gameProvider = { _telemetry.value.activeMode == GovernorMode.GAME },
        screenOnProvider = { isScreenInteractive && !isSleepSaving },
        onAutoDisable = { updateConfig { it.copy(adaptiveRefreshEnabled = false) } }
    )
    private val smartLoad = FloatArray(4)
    private val smartRatio = FloatArray(4)
    private var smartWasOn = false

    private val configUpdateLock = Any()

    // v4.0.0 Zero-allocation per-game override cache (recomputed ONLY when config instance or fg package changes).
    private var cachedResolveCfgRef: GovernorConfig? = null
    private var cachedResolvePkg: String = ""
    private var cachedEffectiveGameProfile: EffectiveGameConfig? = null
    private var lastAutoTunePrepPkg: String = ""

    private fun resolveEffectiveGameCached(cfg: GovernorConfig, activeMode: GovernorMode, fgPkg: String): EffectiveGameConfig? {
        if (activeMode != GovernorMode.GAME || fgPkg.isBlank()) {
            cachedResolveCfgRef = null
            cachedResolvePkg = ""
            cachedEffectiveGameProfile = null
            return null
        }
        if (cfg !== cachedResolveCfgRef || fgPkg != cachedResolvePkg || cachedEffectiveGameProfile == null) {
            cachedResolveCfgRef = cfg
            cachedResolvePkg = fgPkg
            cachedEffectiveGameProfile = AutoTuneLogic.resolveEffectiveForGame(cfg, fgPkg)
        }
        return cachedEffectiveGameProfile
    }

    private fun prepareAutoTuneForSessionStart(pkg: String): GovernorConfig {
        if (pkg.isBlank()) return _config.value
        val cur = _config.value
        val quickCheck = AutoTuneLogic.prepareSessionStart(cur, pkg)
        if (quickCheck === cur || quickCheck == cur) return cur
        synchronized(configUpdateLock) {
            val latest = _config.value
            val prepared = AutoTuneLogic.prepareSessionStart(latest, pkg)
            if (prepared != latest) {
                _config.value = prepared
                storage.saveConfigDebounced(prepared)
                val st = prepared.autoTuneByPkg[pkg]
                val cand = st?.pendingCandidate
                if (cand != null) {
                    log(
                        LogLevel.INFO,
                        "AutoTune",
                        "Trial #${st.pendingTrialId} ready for $pkg: ${cand.param.name} -> ${AutoTuneLogic.formatValue(cand.param, cand.value)}"
                    )
                }
            }
            return _config.value
        }
    }

    private fun handleSessionSavedForAutoTune(session: SessionInfo) {
        val pkg = session.packageName
        if (pkg.isBlank()) return
        var evaluatedRecord: com.example.model.AutoTuneTrialRecord? = null
        var convergedNow = false
        updateConfig(markMidSession = false) { cfg ->
            val st = cfg.autoTuneByPkg[pkg] ?: return@updateConfig cfg
            if (!st.enabled || st.paused) return@updateConfig cfg
            val prevCount = st.trials.size
            val nextCfg = AutoTuneLogic.evaluateCompletedSession(cfg, session)
            val nextSt = nextCfg.autoTuneByPkg[pkg]
            if (nextSt != null && nextSt.trials.size > prevCount) {
                evaluatedRecord = nextSt.trials.lastOrNull()
            }
            if (nextSt != null && !st.converged && nextSt.converged) {
                convergedNow = true
            }
            nextCfg
        }
        evaluatedRecord?.let { rec ->
            log(
                LogLevel.INFO,
                "AutoTune",
                "$pkg Trial #${rec.trialId} -> ${rec.status.name} (${rec.reasonCode}, avg ${"%.1f".format(Locale.US, rec.avgFps)} FPS, p5 ${"%.1f".format(Locale.US, rec.p5Fps)})"
            )
        }
        if (convergedNow) {
            log(LogLevel.INFO, "AutoTune", "$pkg auto-tune converged.")
        }
    }

    private fun isTuningConfigChange(prev: GovernorConfig, next: GovernorConfig): Boolean {
        return prev.gameMode != next.gameMode ||
            prev.tempThrottle != next.tempThrottle ||
            prev.powerThrottle != next.powerThrottle ||
            prev.ramPinMax != next.ramPinMax ||
            prev.ramPinGameOnly != next.ramPinGameOnly ||
            prev.stutterHunter != next.stutterHunter ||
            prev.gameThreadController.enabled != next.gameThreadController.enabled ||
            prev.gameThreadController.mappings != next.gameThreadController.mappings ||
            prev.adaptiveRefreshEnabled != next.adaptiveRefreshEnabled ||
            prev.adaptiveIdleHz != next.adaptiveIdleHz ||
            prev.adaptiveActiveHz != next.adaptiveActiveHz ||
            prev.perGameProfiles != next.perGameProfiles ||
            prev.orchestratorEnabled != next.orchestratorEnabled ||
            prev.efficiencyMode != next.efficiencyMode ||
            prev.hwcPriorityEnabled != next.hwcPriorityEnabled ||
            prev.hwcPriorityNice != next.hwcPriorityNice ||
            prev.systemUiPriorityEnabled != next.systemUiPriorityEnabled ||
            prev.systemUiPriorityNice != next.systemUiPriorityNice ||
            prev.framePacerEnabled != next.framePacerEnabled ||
            prev.framePacerNice != next.framePacerNice ||
            prev.framePacerNiceStep != next.framePacerNiceStep ||
            prev.framePacerNiceFloor != next.framePacerNiceFloor ||
            prev.framePacerUclamp != next.framePacerUclamp ||
            prev.framePacerUclampMin != next.framePacerUclampMin ||
            prev.framePacerAffinity != next.framePacerAffinity ||
            prev.framePacerMaxThreads != next.framePacerMaxThreads ||
            prev.framePacerHoldMs != next.framePacerHoldMs ||
            prev.framePacerDecayMs != next.framePacerDecayMs ||
            prev.framePacerCooldownMs != next.framePacerCooldownMs ||
            prev.framePacerDutyPct != next.framePacerDutyPct
    }

    /** v3.6.7/3.6.8 Game Thread Controller: thread-level taskset CPU affinity in Game mode & thread history. */
    val gameThreadRuntime = GameThreadRuntime(
        shellExec = { cmd -> threadShell.exec(cmd) },
        log = { l, t, m -> log(l, t, m) },
        onThreadsObserved = { pkg, procName, observedAtMs, threads ->
            recordObservedGameThreads(pkg, procName, observedAtMs, threads)
        }
    )

    fun setSmartUiVisible(visible: Boolean) {
        appDemand.uiActive = visible
        refreshCtl.uiActive = visible
    }

    private fun resolveAppDisplayName(packageName: String): String {
        val clean = packageName.trim()
        if (clean.isEmpty()) return ""
        return try {
            val pm = appContext.packageManager ?: return ""
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(clean, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(clean, 0)
            }
            pm.getApplicationLabel(appInfo)?.toString()?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun recordObservedGameThreads(
        packageName: String,
        processName: String,
        observedAtMs: Long,
        threads: List<LiveThreadInfo>
    ) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty() || threads.isEmpty()) return
        val displayName = resolveAppDisplayName(cleanPkg)
        val cpuCount = GameThreadLogic.availableCpuCount(_hardwareSpec.value)
        updateConfig { cfg ->
            val updatedGtc = GameThreadHistoryLogic.mergeObservation(
                config = cfg.gameThreadController,
                packageName = cleanPkg,
                displayName = displayName,
                processName = processName,
                observedThreads = threads,
                observedAtMs = observedAtMs,
                availableCpuCount = cpuCount
            )
            if (updatedGtc == cfg.gameThreadController) cfg else cfg.copy(gameThreadController = updatedGtc)
        }
    }

    suspend fun inspectForegroundGameThreads(nowMs: Long = System.currentTimeMillis()): GameThreadInspectionResult {
        val rootOk = rootShell.ensureSession()
        val fgPkg = foregroundDetector.detectForegroundPackage(nowMs)
        val cfg = _config.value
        val cpuCount = GameThreadLogic.availableCpuCount(_hardwareSpec.value)
        return gameThreadRuntime.inspectForegroundGame(
            nowMs = nowMs,
            fgPkg = fgPkg,
            gamePackages = cfg.gamePackages,
            rootAvailable = rootOk,
            availableCpuCount = cpuCount,
            config = cfg.gameThreadController
        )
    }

    private val _hardwareSpec = MutableStateFlow(HardwareSpec())
    val hardwareSpec: StateFlow<HardwareSpec> = _hardwareSpec.asStateFlow()

    private val _config = MutableStateFlow(storage.loadConfig())
    val config: StateFlow<GovernorConfig> = _config.asStateFlow()

    private val _presets = MutableStateFlow<List<PresetItem>>(emptyList())
    val presets: StateFlow<List<PresetItem>> = _presets.asStateFlow()

    private val _telemetry = MutableStateFlow(TelemetryState(modeOverride = _config.value.modeOverride))
    val telemetry: StateFlow<TelemetryState> = _telemetry.asStateFlow()


    // Loop internal state
    private var prevCpuTicks: Map<Int, CpuTickSnapshot> = emptyMap()
    private val prevRawClusterLoad = mutableMapOf<Int, Float>()
    private val smoothedClusterLoad = mutableMapOf<Int, Float>()
    private val smoothedCoreLoad = mutableMapOf<Int, Float>()
    private var smoothedTotalCpuLoad = 0f
    private var smoothedGpuLoad = 0f

    private data class PolicyPinState(
        var maxOnly: Boolean = false,
        var minRevertCount: Int = 0,
        var perfUnavailable: Boolean = false,
        var minWorksInPerformance: Boolean? = null,
        var pendingPerfMinCheckTargetKhz: Long? = null,
        var pendingPerfMinCheckAtMs: Long = 0L,
        var perfStickFailCount: Int = 0
    )

    private enum class SleepWakeReason {
        SCREEN_ON,
        EXEMPT,
        DISABLED
    }

    private val lastWrittenCpuFreq = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private val lastReassertMs = mutableMapOf<Int, Long>()
    private val lastDriftLogMs = mutableMapOf<Int, Long>()
    private val driftCount = mutableMapOf<Int, Int>()
    private val policyPinState = mutableMapOf<Int, PolicyPinState>()
    private val lastWrittenGpuOppIndex = java.util.concurrent.atomic.AtomicReference<Int?>(null)
    private val failedWriteCooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val failureLogThrottle = WriteRetryPolicy.FailureLogThrottle()

    // v9.3.1 (Section 4/6): GPU override verifier, governor runtime and Auto stability test.
    private val gpuOverrideVerifier = GpuOverrideVerifier()
    private val gpuSpikeDetector = GpuSpikeDetector()
    private var gpuOverrideTimes = ArrayDeque<Long>()
    private var gpuStabilityState = GpuGovernorStabilityTest.State()
    private var gpuStabilityLastTickMs = 0L
    private var gpuStabilityOverridesSinceTick = 0
    private var gpuStabilityTestedBootId: String = ""
    private var gpuStabilitySavedKernel: String = ""
    private var gpuStabilitySavedGovernor: String = ""
    private var gpuKernelRelease: String = ""
    private var gpuBootId: String = ""
    private var gpuOriginalGovernor: String? = null
    private var gpuActiveGovernor: String? = null
    private var lastGpuGovWriteMs: Long = 0L
    private var gpuAutoFallbackGovernor: String? = null
    private var gpuGovernorVerifyAtMs = 0L
    private var gpuGovernorVerifyTargetIndex: Int? = null
    private var gpuGovernorVerifyChoice: String? = null
    private var gpuGovernorVerifyPrevious: String? = null
    private val gpuGovernorStabilityFile by lazy { File(appContext.filesDir, "gpu_governor_stability.json") }

    // v9.3.1 (Section 3): GPU-only spike burst state.
    private var gpuSpikeDetectorState = GpuSpikeDetector.State()
    private var gpuBurstEndTimeMs = 0L

    // v9.3.1 (Section 1/2): stretched sleep wake channel and probe state.
    private val touchWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var stretchProbeUnavailableLogged = false
    private var stretchBaselineGpuLoadPct: Float? = null

    @Volatile private var cpuGovernorWarning: String = ""
    @Volatile private var gpuGovernorWarning: String = ""
    @Volatile private var cpuGovernorResolved: String = ""
    @Volatile private var gpuGovernorResolved: String = ""
    @Volatile private var gpuStabilityResult: String = ""
    private var gpuSleepGovernorSwitched: Boolean = false
    private var gpuSleepGovernorSaved: String? = null

    // v2.7.4 adaptive polling state (written by the control tick, read by the control loop)
    private var pollState = PollPolicy.State()
    // v5.4.8: timestamp of the previous control tick (time span of a slow sensor's sample).
    private var lastControlTickMs = 0L
    @Volatile
    private var pollNextIntervalMs = 0L
    private val PHOENIX_MAX_POLL_MS = 150L
    private var pollStretchLogged = false
    private var pollLastLogMs = 0L

    // Screen-off power saving state
    @Volatile
    private var isScreenInteractive: Boolean =
        (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    @Volatile
    private var isSleepSaving: Boolean = false
    private val sleepMutex = Mutex()
    private var sleepWatcherJob: Job? = null
    private var wakeSignal = CompletableDeferred<Unit>()

    // GED GPU load candidate tracking: prefer first candidate that demonstrates changing values
    private val gedLastValByPath = mutableMapOf<String, Float>()
    private val gedChangedByPath = mutableMapOf<String, Boolean>()
    private var lockedGedLoadPath: String? = null

    /** v5.0.2: the control tick's file list, kept between ticks (see runControlTick). */
    private class ReadPathsCache(
        val hw: HardwareSpec,
        val ged: String?,
        val temp: String?,
        val cpu: String?,
        val gpu: String?,
        val slowBatt: Boolean,
        val ddr: Boolean,
        /** v6.0.0: whether this list also contains the seldom-read governor/min/max files. */
        val staticIncluded: Boolean,
        val paths: List<String>
    )

    private var readPathsCache: ReadPathsCache? = null

    // Launch burst state
    private var lastForegroundPkg = ""
    private var burstEndTimeMs = 0L
    // v5.5.5: launch-burst gates (battery level / temperature)
    private var burstTempLatched = false
    private var burstGateBlocked = false
    /** Parts Phoenix is holding down right now: their load is constant pressure, not a new spike. */
    private val burstPinned = HashSet<String>()
    private val pinnedUntilMs = HashMap<String, Long>()
    private val phoenixCeilKhz = HashMap<String, Long>()
    /** Old over new ceiling where Phoenix just lowered it: that much load rise is not new work. */
    private val phoenixCeilDrop = HashMap<String, Float>()

    /** v5.5.5: false while the user's battery or temperature gate vetoes launch bursts. Logs only on change. */
    private fun launchBurstAllowed(mode: ModeProfile): Boolean {
        val tel = _telemetry.value
        val hottest = maxOf(tel.temperatureC, tel.cpuTempC, tel.gpuTempC, cachedBattTempC)
        val r = LaunchBurstGate.evaluate(
            mode = mode,
            batteryPct = cachedBatteryPct,
            charging = stableBatteryState.isPluggedOrCharging,
            tempC = hottest,
            tempLatched = burstTempLatched
        )
        burstTempLatched = r.tempLatched
        if (r.allowed == burstGateBlocked) {
            burstGateBlocked = !r.allowed
            log(LogLevel.INFO, "Burst", if (r.allowed) "Launch burst re-enabled." else "Launch burst disabled: ${r.reason}")
        }
        return r.allowed
    }

    // Thermal throttle state
    private var latchedPeakTempC = 0f
    // v5.4.8: one gate per temperature node. Slow kernel zones are integrated once per real update,
    // and each node's scale is resolved from its own values instead of a one-shot discovery guess.
    private val thermalGate = SensorFreshness.Gate()
    // v5.4.8: the lowest frequency the kernel actually enforces per policy (see DeviceProfile.FloorBook).
    private val floorBook = DeviceProfile.FloorBook()
    private var currentTempCpuCapPct = 100f
    private var currentTempGpuCapPct = 100f
    // v5.3.1: the system-sensor curve keeps its own smoothing memory; currentTemp*CapPct is the final thermal cap
    // (system curve and the per-component CPU/GPU view together, lower of the two).
    private var sysTempCpuCapPct = 100f
    private var sysTempGpuCapPct = 100f
    private var arbiterState = ThermalArbiter.State()
    private var heatZone = com.example.model.HeatZone.NONE
    private var heatPressure = 0f
    private var lastHeatZoneLogMs = 0L
    private var lastLoggedHeatZone = com.example.model.HeatZone.NONE

    private val batteryTruthModel = BatteryTruthModel().also {
        it.load(appContext.getSharedPreferences("battery_truth", 0).getString("profile", null))
    }
    private var batteryTruth = BatteryTruthState()
    private var lastCalLogStamp = ""

    // Power throttle state
    private val wattWindow = ArrayDeque<Float>()

    /** v5.5.2: deduplicated CPU ids for one discovered policy list, rebuilt only when discovery replaces that list. */
    private class CpuIdCache(val policies: List<CpuPolicySpec>, val ids: List<Int>)

    @Volatile
    private var cpuIdCache: CpuIdCache? = null

    private fun allCpuIdsFor(policies: List<CpuPolicySpec>): List<Int> {
        val c = cpuIdCache
        if (c != null && c.policies === policies) return c.ids
        val ids = policies.flatMap { it.relatedCpus }.distinct()
        cpuIdCache = CpuIdCache(policies, ids)
        return ids
    }

    /**
     * v5.5.2: mean of the newest [count] watt samples (oldest to newest, Double sum), without the toList()/takeLast()
     * copies. Same arithmetic and order as `takeLast(count).average()`; fewer samples than [count] uses all of them.
     */
    private fun wattWindowAverage(count: Int): Double = averageOfLast(wattWindow, count)
    // v3.8.1: fast watts for the overlay (EMA over the raw samples), 0 = no sample yet.
    private var liveWattsEma = 0f

    // v3.8.2: the overlay's own power reader. It runs on its own timer, so a slow control tick in a game
    // (many frequency writes through the root shell) no longer slows the live watts.
    private var liveSamplerJob: Job? = null
    @Volatile private var liveSamplerPublishedAtMs = 0L
    private var currentPowerCapPct = 100f
    private var lastNoCalibrationLogMs = -60_000L
    // v6.4.2: raw current_now change statistics (values already read each tick; no new reader).
    private var currentChangeWindowStartMs = 0L
    private var currentChangeReads = 0
    private var currentChangeCount = 0
    private var currentChangeLastValue: Long? = null
    private var currentChangeLastAtMs = 0L
    private var currentChangeMinGapMs = Long.MAX_VALUE
    private var currentChangeMaxGapMs = 0L

    // v5.3.3 power-aware CPU/GPU split. Everything is sized once; the tick only reads and writes these.
    private var splitCpuParts = 0
    private var splitWasWanted = false

    private val WATCHDOG_PERIOD_MS = 1_000L
    private val TICK_STALL_MS = 3_000L
    private val TICK_STALL_REPEAT_MS = 4_000L

    // Write latency and drift counting
    private enum class WriteLane { CONTROL_CPU, CONTROL_GPU, FALLBACK_SHELL }

    private val writeLatCpu = WriteLatencyTracker()
    private val writeLatGpu = WriteLatencyTracker()
    private val writeLatOther = WriteLatencyTracker()
    private val driftTotal = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private var lastLatLogMs = 0L
    private var lastSlowWriteLogMs = 0L

    // v5.4.1: thermal cap per cluster after the kswapd relief (equals currentTempCpuCapPct when no relief applies)
    private val clusterThermalCaps = HashMap<Int, Float>()
    private var lastKswapdReliefLogMs = 0L


    /** Uses the raw current_now value already read this tick; never adds a sysfs/root read. */
    private fun trackCurrentChanges(nowMs: Long, rawCurrent: Long?, enabled: Boolean) {
        if (!enabled) {
            currentChangeWindowStartMs = 0L
            currentChangeReads = 0
            currentChangeCount = 0
            currentChangeLastValue = null
            currentChangeLastAtMs = 0L
            currentChangeMinGapMs = Long.MAX_VALUE
            currentChangeMaxGapMs = 0L
            return
        }
        if (rawCurrent == null) return
        if (currentChangeWindowStartMs == 0L) currentChangeWindowStartMs = nowMs
        currentChangeReads++
        val prev = currentChangeLastValue
        if (prev != null && rawCurrent != prev) {
            currentChangeCount++
            if (currentChangeLastAtMs > 0L) {
                val gap = nowMs - currentChangeLastAtMs
                if (gap < currentChangeMinGapMs) currentChangeMinGapMs = gap
                if (gap > currentChangeMaxGapMs) currentChangeMaxGapMs = gap
            }
            currentChangeLastAtMs = nowMs
        }
        currentChangeLastValue = rawCurrent
        val window = nowMs - currentChangeWindowStartMs
        if (window >= CURRENT_CHANGE_LOG_MS) {
            val reads = currentChangeReads.coerceAtLeast(1)
            val avgGap = if (currentChangeCount > 0) window / currentChangeCount else -1L
            val minTxt = if (currentChangeMinGapMs == Long.MAX_VALUE) "-" else "${currentChangeMinGapMs}ms"
            val maxTxt = if (currentChangeMaxGapMs > 0L) "${currentChangeMaxGapMs}ms" else "-"
            log(
                LogLevel.INFO,
                "PowerSample",
                "current_now=${currentChangeLastValue} changed $currentChangeCount time(s) in ${"%.1f".format(Locale.US, window / 1000f)}s " +
                    "(avg ${if (avgGap >= 0) "${avgGap}ms" else "-"}, min $minTxt, max $maxTxt), reads=$reads"
            )
            currentChangeWindowStartMs = nowMs
            currentChangeReads = 0
            currentChangeCount = 0
            currentChangeMinGapMs = Long.MAX_VALUE
            currentChangeMaxGapMs = 0L
        }
    }

    // RAM pin state
    private var ramPinned = false
    private var ramOrigMinHz = 0L
    private var lastRamReassertMs = 0L

    // FPS sampler state
    private var fpsJob: Job? = null
    private var timestatsEnabled = false
    private var fpsDaemon: FpsDaemonClient? = null
    private var fpsDaemonFailed = false
    private var fpsDaemonStartRt = 0L
    private var fpsDaemonMode = ""

    // Power model staging & cached battery/refresh state (zero-alloc on tick)
    private val pmClusterPolicyIds = IntArray(PowerModel.MAX_CLUSTERS)
    private val pmClusterFreqMhz = IntArray(PowerModel.MAX_CLUSTERS)
    private val pmClusterUtilPct = FloatArray(PowerModel.MAX_CLUSTERS)
    private val pmClusterCoreCounts = IntArray(PowerModel.MAX_CLUSTERS)
    @Volatile private var cachedBatteryPct = -1
    @Volatile private var lastBatteryCheckMs = 0L
    private var lastSlowBattSysfsReadMs = 0L
    @Volatile private var cachedBmStatus = -1
    @Volatile private var cachedBmPlugged = -1
    @Volatile private var cachedBattTempC = 0f
    @Volatile private var cachedBattVoltMv = 0f
    @Volatile private var cachedBattHealthLabel = "n/a"
    private var cachedChargeCounterMah = -1f
    private var cachedCycleCount = -1
    @Volatile private var stableBatteryState = BatteryState.UNKNOWN
    private var candidateBatteryState = BatteryState.UNKNOWN
    private var candidateBatterySinceMs = 0L
    @Volatile private var learnedDischargeSign = 0
    private var dischargeSignScore = 0
    private var smoothedChargeWatts = 0f
    private var lastGoodPowerReading: PowerReading? = null
    private var lastGoodPowerAtMs = 0L

    private fun readSysfsDirect(path: String): Long? = try {
        java.io.File(path).readText().trim().toLongOrNull()
    } catch (_: Throwable) {
        null
    }

    // Calibration (More > Benchmark)
    val calibrationStore = com.example.benchmark.CalibrationStore(java.io.File(appContext.filesDir, "calibration.json"))
    val calibrationKernel: String get() = System.getProperty("os.version").orEmpty()
    val calibrationDevice: String get() = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} ${android.os.Build.DEVICE}"

    @Volatile
    private var calibrationStartRequest: (() -> Unit)? = null
    private val calibrationFlag = java.io.File(appContext.filesDir, "calibration_hold")

    /**
     * Saves the live CPU limits as the hardware backup, so a finish, a crash, the next app start and a detached
     * root watchdog can all put them back. A reboot resets these kernel files by itself.
     */
    internal suspend fun beginCalibrationHold(hw: HardwareSpec, onStartRequest: () -> Unit): Boolean {
        if (_telemetry.value.isRunning || controlJob?.isActive == true) return false
        storage.loadOriginalHardwareBackup()?.let { restoreFromBackup(it) }
        val cpus = ArrayList<OriginalCpuBackup>()
        for (p in hw.cpuPolicies) {
            val governor = rootShell.readFile("${p.path}/scaling_governor")?.trim().orEmpty()
            val minKhz = rootShell.readFile("${p.path}/scaling_min_freq")?.trim()?.toLongOrNull()
            val maxKhz = rootShell.readFile("${p.path}/scaling_max_freq")?.trim()?.toLongOrNull()
            if (governor.isEmpty() || minKhz == null || maxKhz == null) return false
            cpus.add(OriginalCpuBackup(policyPath = p.path, governor = governor, minFreqKhz = minKhz, maxFreqKhz = maxKhz))
        }
        val backup = OriginalHardwareBackup(
            cpus = cpus, fixOppPath = hw.gpu.gpufreqFixOppPath, gpuGovernorPath = null, gpuOriginalGovernor = null
        )
        storage.saveOriginalHardwareBackup(backup)
        if (storage.loadOriginalHardwareBackup() == null) return false
        installCrashRestoreHook()
        calibrationStartRequest = onStartRequest
        startCalibrationWatchdog(backup)
        return true
    }

    internal fun calibrationHeartbeat() {
        calibrationFlag.setLastModified(System.currentTimeMillis())
    }

    /** Restores even if the app is killed: runs until the flag is removed, the process is gone or it goes quiet. */
    private suspend fun startCalibrationWatchdog(backup: OriginalHardwareBackup) {
        val flag = calibrationFlag.absolutePath
        calibrationFlag.writeText("1")
        val script = java.io.File(appContext.filesDir, "calibration_watchdog.sh")
        val restore = StringBuilder()
        for (c in backup.cpus) {
            restore.append("echo ${c.maxFreqKhz} > '${c.policyPath}/scaling_max_freq'\n")
            restore.append("echo ${c.minFreqKhz} > '${c.policyPath}/scaling_min_freq'\n")
            restore.append("echo ${c.maxFreqKhz} > '${c.policyPath}/scaling_max_freq'\n")
        }
        backup.fixOppPath?.let { restore.append("echo ${GpuNodes.releaseValue(it)} > '$it'\n") }
        script.writeText(
            "while [ -f '$flag' ] && [ -d /proc/${android.os.Process.myPid()} ] && " +
                "[ $(( $(date +%s) - $(stat -c %Y '$flag') )) -lt 30 ]; do sleep 2; done\n" +
                "if [ -f '$flag' ]; then\n${restore}rm -f '$flag'\nfi\n"
        )
        rootShell.exec("setsid sh '${script.absolutePath}' >/dev/null 2>&1 </dev/null &")
    }

    internal suspend fun endCalibrationHold(): Boolean {
        val backup = storage.loadOriginalHardwareBackup()
        var ok = true
        if (backup != null) {
            failedWriteCooldownUntil.clear()
            restoreFromBackup(backup)
            for (c in backup.cpus) {
                val max = rootShell.readFile("${c.policyPath}/scaling_max_freq")?.trim()?.toLongOrNull()
                if (max != c.maxFreqKhz) ok = false
            }
            // Keep the record when the kernel refused it, so the next start tries again.
            if (!ok) {
                storage.saveOriginalHardwareBackup(backup)
                log(LogLevel.ERROR, "Calibration", "Clock limits were not fully restored; a reboot resets them.")
            }
        }
        calibrationFlag.delete()
        calibrationStartRequest = null
        return ok
    }

    // Crash handler
    private var defaultCrashHandler: Thread.UncaughtExceptionHandler? = null
    private var crashHookInstalled = false

    init {
        _presets.value = storage.loadPresets(_hardwareSpec.value)
        val initialCfg = _config.value
        batteryEstimator.updateConfig(initialCfg.batteryEstimationEnabled, initialCfg.batteryDesignCapacityOverrideMah)
        engineScope.launch(Dispatchers.IO) {
            powerModel.load()
            // Read the learned samples now, so the control loop never waits on the file.
            phoenixMemory.snapshot()
            calibrationStore.find(calibrationKernel, calibrationDevice)?.let {
                powerModel.setCalibration(it.toBase(), fresh = false)
            }
            batteryEstimator.load()
            batteryHistory.load()
            appUsage.load()
            batteryWear.load()
            // v8.1.0: release launcher pins left by a killed session, only if the PID is still the same process.
            launcherPinner.cleanupOnStart()
            // v9.0.0: restore any FramePacer records left by a crash in this same boot.
            try {
                framePacer.recoverOnStartup()
            } catch (_: Throwable) {
            }
        }
        powerModel.start(engineScope)
        log(LogLevel.INFO, "Engine", "CoreGovernor v2 initialized (OPP-index GPU control).")
    }

    fun hasUsageStatsPermission(): Boolean = foregroundDetector.hasUsageStatsPermission(forceRefresh = true)

    private val discoveryMutex = Mutex()

    /**
     * Only one hardware scan at a time. Opening the app and starting the governor both ask for one, so a
     * caller that had to wait takes the result of the scan that finished meanwhile.
     */
    /** True when the last scan read untouched clocks and governors, so the next start may reuse it. */
    @Volatile private var idleScanFresh = false

    /**
     * v12.3.0: a start reuses the scan made when the app was opened (at most 10 minutes old) and re-reads only the
     * GPU table, which an overclock module can change. Any other start scans everything, as before.
     */
    private suspend fun hardwareForStart(): HardwareSpec {
        // Waits for a scan already in progress instead of running a second one after it.
        val known = discoveryMutex.withLock { _hardwareSpec.value }
        val reuse = idleScanFresh && known.gpu.gpufreqStatusPath != null &&
            System.currentTimeMillis() - known.discoveredAtMs < 600_000L
        val hw = if (reuse) refreshGpuOppTable() else discoverHardware(forceRefresh = true)
        // The governor changes clocks from here on.
        idleScanFresh = false
        return hw
    }

    suspend fun discoverHardware(forceRefresh: Boolean = false): HardwareSpec {
        val askedMs = System.currentTimeMillis()
        return discoveryMutex.withLock {
            val known = _hardwareSpec.value
            val usable = known.discoveredAtMs > 0L &&
                (!forceRefresh || (known.rootGranted && known.discoveredAtMs >= askedMs))
            if (usable) known else scanHardware()
        }
    }

    private suspend fun scanHardware(): HardwareSpec {
        _telemetry.update { it.copy(isDiscovering = true) }
        log(LogLevel.INFO, "Discovery", "Probing CPU policies, gpufreqv2 OPP table, GED loading nodes, thermals, and battery...")

        idleScanFresh = false
        val hw = discovery.discover()
        _hardwareSpec.value = hw
        powerModel.updateHardwareSpec(hw)
        hw.discoveryNotes.forEach { note ->
            log(if (hw.rootGranted) LogLevel.INFO else LogLevel.ERROR, "Discovery", note)
        }

        if (hw.rootGranted && !_telemetry.value.isRunning && calibrationStartRequest == null) {
            val staleBackup = storage.loadOriginalHardwareBackup()
            if (staleBackup != null) {
                log(LogLevel.WARN, "Recovery", "Found un-restored hardware backup from previous session; restoring.")
                restoreFromBackup(staleBackup)
            } else {
                idleScanFresh = controlJob?.isActive != true
            }
        }

        val populatedCfg = storage.populateDefaultsForHardware(_config.value, hw)
        _config.value = populatedCfg
        storage.saveConfig(populatedCfg)
        _presets.value = storage.loadPresets(hw)

        // Also capture an initial gpufreq_status snapshot when idle so Monitor/OPP screen has raw status right away
        var initialGpuState = _telemetry.value.gpu
        if (hw.rootGranted && hw.gpu.gpufreqStatusPath != null) {
            val statusRaw = rootShell.readFile(hw.gpu.gpufreqStatusPath).orEmpty()
            val parsed = SysfsParsers.parseGpufreqStatus(statusRaw, hw.gpu.oppTable)
            initialGpuState = initialGpuState.copy(
                available = hw.gpu.discovered,
                currentOppIndex = parsed.oppIndex ?: -1,
                currentFreqKhz = parsed.freqKhz ?: 0L,
                rawGpufreqStatus = statusRaw,
                minAvailableKhz = hw.gpu.availableFreqsKhz.firstOrNull() ?: 0L,
                maxAvailableKhz = hw.gpu.availableFreqsKhz.lastOrNull() ?: 0L
            )
        }

        _telemetry.update {
            it.copy(
                isDiscovering = false,
                rootGranted = hw.rootGranted,
                gpu = initialGpuState,
                ddrSupported = hw.ddr != null,
                tempSensorLabel = hw.thermalSensors.firstOrNull { s -> s.path == populatedCfg.selectedTempSensorPath }?.label
                    ?: hw.thermalSensors.firstOrNull()?.label ?: "Unassigned"
            )
        }
        return hw
    }

    suspend fun refreshGpuOppTable(): HardwareSpec {
        if (!rootShell.ensureSession()) return _hardwareSpec.value
        val notes = mutableListOf<String>()
        val freshGpu = discovery.discoverGpu(notes)
        val statusRaw = freshGpu.gpufreqStatusPath?.let { rootShell.readFile(it) }.orEmpty()
        val parsed = SysfsParsers.parseGpufreqStatus(statusRaw, freshGpu.oppTable)

        val updatedHw = _hardwareSpec.value.copy(gpu = freshGpu)
        _hardwareSpec.value = updatedHw
        powerModel.updateHardwareSpec(updatedHw)
        notes.forEach { log(LogLevel.INFO, "GpuOpp", it) }

        val populatedCfg = storage.populateDefaultsForHardware(_config.value, updatedHw)
        _config.value = populatedCfg
        storage.saveConfig(populatedCfg)

        _telemetry.update {
            it.copy(
                gpu = it.gpu.copy(
                    available = freshGpu.discovered,
                    currentOppIndex = parsed.oppIndex ?: it.gpu.currentOppIndex,
                    currentFreqKhz = parsed.freqKhz ?: it.gpu.currentFreqKhz,
                    rawGpufreqStatus = statusRaw.ifBlank { it.gpu.rawGpufreqStatus },
                    minAvailableKhz = freshGpu.availableFreqsKhz.firstOrNull() ?: 0L,
                    maxAvailableKhz = freshGpu.availableFreqsKhz.lastOrNull() ?: 0L
                )
            )
        }
        return updatedHw
    }

    fun startGovernor() {
        calibrationStartRequest?.let {
            log(LogLevel.WARN, "Start", "Calibration is running: it is being stopped first, then the governor starts.")
            it()
            return
        }
        if (controlJob?.isActive == true) return
        controlJob = engineScope.launch {
            val startedMs = android.os.SystemClock.elapsedRealtime()
            rootShell.ensureSession()
            val suMs = android.os.SystemClock.elapsedRealtime() - startedMs
            val hw = hardwareForStart()

            val discoveryMs = android.os.SystemClock.elapsedRealtime() - startedMs

            if (!hw.rootGranted) {
                log(LogLevel.ERROR, "Start", "Cannot start governor: root (su) access denied.")
                _telemetry.update { it.copy(isRunning = false, rootGranted = false) }
                return@launch
            }

            if (hw.cpuPolicies.isEmpty()) {
                log(LogLevel.ERROR, "Start", "Cannot start governor: no CPU cpufreq policies discovered.")
                return@launch
            }
            // v9.2.0: finish restoring saved nice records (9.1.0/9.0.0 same-boot upgrades included)
            // before the control loop or any new priority work starts, even when every priority switch is off.
            val priorityStartMs = android.os.SystemClock.elapsedRealtime()
            try {
                foregroundPriority.restoreAll()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                log(LogLevel.WARN, "Priority", "Startup priority restore failed: ${e.message ?: e.javaClass.simpleName}")
            }
            val priorityMs = android.os.SystemClock.elapsedRealtime() - priorityStartMs
            refreshCtl.start()
            screenOff.begin(isScreenInteractive)
            // v6.0.0: root helper that reads a whole tick's files in one compact reply (falls back to the shell).
            fastReader.startAsync()
            // v4.3.1: isolated control-loop CPU and GPU helpers + bounded coalescing async writers.
            controlCpuWriter.start()
            controlGpuWriter.start()

            // v9.3.1 (Section 6/7): read the real original GPU governor before any write and keep it in the backup.
            val gpuGovPath = hw.gpu.devfreqGovernorPath
            val currentGpuGov = hw.gpu.devfreqGovernor?.trim()?.takeIf { it.isNotEmpty() }
                ?: gpuGovPath?.let { rootShell.readFile(it)?.trim()?.takeIf { g -> g.isNotEmpty() } }
            val existingBackup = storage.loadOriginalHardwareBackup()
            val savedGpuOrig = existingBackup?.gpuOriginalGovernor?.trim()?.takeIf { it.isNotEmpty() }
            val realOriginalGpuGov = savedGpuOrig ?: currentGpuGov
            gpuOriginalGovernor = realOriginalGpuGov
            // Restore the saved original if a previous run stopped without restoring it, before applying our choice.
            if (gpuGovPath != null && savedGpuOrig != null && currentGpuGov != null &&
                !currentGpuGov.equals(savedGpuOrig, ignoreCase = true)
            ) {
                if (safeWriteSysfs(gpuGovPath, savedGpuOrig)) {
                    lastGpuGovWriteMs = System.currentTimeMillis()
                    log(LogLevel.INFO, "GpuGov", "Startup restored original GPU governor '$savedGpuOrig' before applying the setting.")
                }
            }
            val effectiveStartingGpuGov = if (savedGpuOrig != null && currentGpuGov != null &&
                !currentGpuGov.equals(savedGpuOrig, ignoreCase = true)
            ) (if (failedWriteCooldownUntil[gpuGovPath.orEmpty()] == null) savedGpuOrig else currentGpuGov) else currentGpuGov
            val backup = OriginalHardwareBackup(
                cpus = hw.cpuPolicies.map {
                    OriginalCpuBackup(
                        policyPath = it.path,
                        governor = it.origGovernor,
                        minFreqKhz = it.origMinFreqKhz,
                        maxFreqKhz = it.origMaxFreqKhz
                    )
                },
                fixOppPath = hw.gpu.gpufreqFixOppPath,
                gpuGovernorPath = gpuGovPath,
                gpuOriginalGovernor = realOriginalGpuGov
            )
            storage.saveOriginalHardwareBackup(backup)
            installCrashRestoreHook()

            batteryEstimator.resetSession()
            resetLoopState()
            loadGpuIdentityAndStore()
            gpuActiveGovernor = effectiveStartingGpuGov
            applyCpuBaseGovernors(hw, _config.value)
            applyGpuGovernorOnStart(hw, _config.value)

            _telemetry.update { it.copy(isRunning = true, rootGranted = true) }
            val readyMs = android.os.SystemClock.elapsedRealtime() - startedMs
            log(LogLevel.INFO, "Engine", "Control loop started (poll=${_config.value.pollIntervalMs}ms) after ${readyMs}ms: su ${suMs}ms, hardware discovery ${discoveryMs - suMs}ms, priority restore ${priorityMs}ms, setup ${readyMs - discoveryMs - priorityMs}ms. App process age ${android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()}ms.")

            if (!isScreenInteractive && _config.value.screenOffSavingEnabled) {
                scheduleScreenOffWatcher()
            }
            startFpsSampler()
            startLiveWattsSampler()
            startControlWatchdog()
            startProfiler()
            startBatteryRefresher()
            sensorPinner.setScreenInteractive(isScreenInteractive)
            sensorPinner.setServiceRunning(true)

            try {
                while (isActive) {
                    val cycleStart = System.currentTimeMillis()
                    val cycleStartNs = System.nanoTime()
                    val waitSignal: CompletableDeferred<Unit>? = sleepMutex.withLock {
                        if (isSleepSaving) {
                            CompletableDeferred<Unit>().also { wakeSignal = it }
                        } else {
                            tickStartedMs = cycleStart
                            setTickPhase(TickPhase.START)
                            try {
                                runControlTick(_hardwareSpec.value, cycleStart)
                            } finally {
                                val tickUs = (System.nanoTime() - cycleStartNs) / 1_000L
                                setTickPhase(TickPhase.IDLE)
                                profiler.onTick(tickUs, cycleStart)
                                tickStartedMs = 0L
                            }
                            null
                        }
                    }
                    if (waitSignal != null) {
                        waitSignal.await()
                        continue
                    }
                    val elapsed = System.currentTimeMillis() - cycleStart
                    val baseInterval = _config.value.pollIntervalMs.coerceIn(50L, 1000L)
                    val nextInterval = pollNextIntervalMs
                    val targetInterval = if (nextInterval > baseInterval) nextInterval else baseInterval
                    val sleepMs = (targetInterval - elapsed).coerceAtLeast(15L)
                    if (targetInterval > baseInterval) {
                        sleepStretched(sleepMs, baseInterval)
                    } else {
                        delay(sleepMs)
                    }
                }
            } finally {
                metrics.onStopped()
                gameThreadJob?.cancel()
                gameThreadJob = null
                framePacerJob?.cancel()
                framePacerJob = null
                priorityJob?.cancel()
                priorityJob = null
                controlCpuWriter.stop()
                controlGpuWriter.stop()
                fastReader.stop()
                stopFpsSampler()
                stopLiveWattsSampler()
                stopControlWatchdog()
                sensorPinner.setGameActive(false)
                sensorPinner.setServiceRunning(false)
                sleepWatcherJob?.cancel()
                sleepWatcherJob = null
                isSleepSaving = false
                restoreOriginalHardwareInternal()
            }
        }
    }

    /** v5.1.2: when the running control tick began (0 while no tick is running). Read by the watchdog. */
    @Volatile private var tickStartedMs = 0L
    private var controlWatchdogJob: Job? = null
    private var batteryRefresherJob: Job? = null
    private var gameThreadJob: Job? = null
    private var framePacerJob: Job? = null
    /** v9.1.0: priority controller job (HWC / background-user demote), one at a time. */
    private var priorityJob: Job? = null

    /** v5.2.7: which step of the running tick we are in, and since when (read by the watchdog). */
    @Volatile private var tickPhase = "idle"
    @Volatile private var tickPhaseSinceMs = 0L

    /** v6.0.0: the same instant in nanoseconds, for the profiler's microsecond phase costs (control loop only). */
    private var tickPhaseSinceNs = 0L

    @Volatile private var lastSlowStepLogMs = 0L

    private fun setTickPhase(phase: String) {
        val now = System.currentTimeMillis()
        val nowNs = System.nanoTime()
        val prev = tickPhase
        val tookMs = now - tickPhaseSinceMs
        // v6.0.0: every phase change is measured for the self-profiler (finished steps only; the idle gap is not one).
        if (tickPhaseSinceNs > 0L && prev != TickPhase.IDLE && prev != phase) {
            profiler.onPhase(prev, (nowNs - tickPhaseSinceNs) / 1_000L)
        }
        if (TickPhase.isSlowStep(prev, tookMs) && now - lastSlowStepLogMs >= 3_000L) {
            lastSlowStepLogMs = now
            log(LogLevel.WARN, "Tick", "Slow tick step '$prev' took ${tookMs}ms.")
        }
        tickPhase = phase
        tickPhaseSinceMs = now
        tickPhaseSinceNs = nowNs
    }

    /**
     * v6.0.0 Self-profiler job: once a second, sample this process' own CPU time (/proc/self/stat) and publish the
     * profiler snapshot. The tick costs themselves are recorded by the control loop; this job only adds the app's
     * CPU share, so it costs one small file read per second.
     */
    private fun startProfiler() {
        if (profilerJob?.isActive == true) return
        profilerJob = engineScope.launch(Dispatchers.Default) {
            val clockTicksPerSec = try {
                android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK)
            } catch (_: Throwable) {
                100L
            }
            while (isActive) {
                val now = System.currentTimeMillis()
                try {
                    profiler.pollAppCpu(now, clockTicksPerSec)
                    _profilerStatus.value = profiler.snapshot()
                } catch (_: Throwable) {
                }
                delay(1_000L)
            }
        }
    }

    private fun stopProfiler() {
        profilerJob?.cancel()
        profilerJob = null
    }

    /**
     * v5.2.7: BatteryManager.getIntProperty and registerReceiver are binder calls into system_server. They used to run
     * inside every control tick, so a slow system_server (apps frozen, binder calls waiting) stalled the whole tick,
     * and the watchdog could not free it because no root shell was involved. They now run here and the tick only
     * reads the cached values.
     */
    private fun startBatteryRefresher() {
        if (batteryRefresherJob?.isActive == true) return
        batteryRefresherJob = engineScope.launch(Dispatchers.IO) {
            var lastSlowLogMs = 0L
            while (isActive) {
                if (!isSleepSaving) {
                    val t0 = System.currentTimeMillis()
                    try {
                        refreshBatteryStatusIfDue(t0)
                    } catch (_: Throwable) {
                    }
                    val tookMs = System.currentTimeMillis() - t0
                    if (tookMs >= 1_000L && t0 - lastSlowLogMs >= 10_000L) {
                        lastSlowLogMs = t0
                        log(LogLevel.WARN, "Battery", "Battery status read took ${tookMs}ms (system_server is slow to answer).")
                    }
                }
                delay(1_000L)
            }
        }
    }

    /**
     * v5.1.2: frees a control tick that hangs (seen after wake-up: a root command that never returns froze every
     * reading, so the overlay and the Monitor numbers stopped while the rest of the app still worked). Killing the
     * stuck `su` session makes the blocked read return; the next command opens a fresh session and the loop goes on.
     */
    private fun startControlWatchdog() {
        if (controlWatchdogJob?.isActive == true) return
        controlWatchdogJob = engineScope.launch(Dispatchers.Default) {
            var lastAbortMs = 0L
            while (isActive) {
                delay(WATCHDOG_PERIOD_MS)
                val started = tickStartedMs
                if (started == 0L) continue
                val now = System.currentTimeMillis()
                val stuckMs = now - started
                if (stuckMs < TICK_STALL_MS || now - lastAbortMs < TICK_STALL_REPEAT_MS) continue
                lastAbortMs = now
                val phase = tickPhase
                val phaseMs = now - tickPhaseSinceMs
                val rootPhase = TickPhase.waitsOnRootCommand(phase)
                log(
                    LogLevel.WARN,
                    "Watchdog",
                    "Control tick stuck for ${stuckMs}ms in step '$phase' for ${phaseMs}ms " +
                        "(screen=${if (isScreenInteractive) "on" else "off"}, sleepSaving=$isSleepSaving): " +
                        if (rootPhase) "restarting the root shells." else "not a root command, root shells left alone."
                )
                // Killing su only helps when the tick waits on a root command; for anything else it just disturbs the shells.
                if (rootPhase) {
                    rootShell.abortRunningCommand()
                }
            }
        }
    }

    private fun stopControlWatchdog() {
        controlWatchdogJob?.cancel()
        controlWatchdogJob = null
        batteryRefresherJob?.cancel()
        batteryRefresherJob = null
        gameThreadJob?.cancel()
        gameThreadJob = null
        stopProfiler()
        tickStartedMs = 0L
    }

    fun setInitialScreenInteractive(interactive: Boolean) {
        isScreenInteractive = interactive
        foregroundDetector.setScreenInteractive(interactive)
    }

    /**
     * Stretched (adaptive) sleep. Sleeps in slices of the configured interval so a touch, a screen
     * change or a config change ends the stretch within one normal interval, as before.
     *
     * v6.0.0: the sleep can now be up to [GovernorConfig.adaptivePollMaxMs] (default 800 ms), so one more thing may end
     * it: a real CPU spike. /proc/stat is read directly (no shell, no helper) a few times during the stretch, and the
     * first load at or above [PollPolicy.STRETCH_WAKE_LOAD_PCT] ends it at once. The calm tracking then starts over, so
     * the loop is back to its base interval on the very next tick.
     */
    private suspend fun sleepStretched(totalMs: Long, sliceMs: Long) {
        val touchAtStart = interaction.lastTouchMs
        val cfgAtStart = _config.value
        val hw = _hardwareSpec.value
        val cpuIds = tickCpuIds.ifEmpty { allCpuIdsFor(hw.cpuPolicies) }
        val lockedGed = lockedGedLoadPath
        val probePaths = listOfNotNull("/proc/stat", lockedGed)
        // Drain a stale wake poke from before this stretch.
        while (touchWake.tryReceive().isSuccess) { /* drop */ }

        fun parseProbe(values: List<String>?): Pair<Map<Int, CpuTickSnapshot>?, Float?> {
            if (values == null || values.size != probePaths.size) return null to null
            val ticks = SysfsParsers.parseProcStat(values[0]).takeIf { it.isNotEmpty() }
            val gpuLoad = lockedGed?.let { path ->
                val idx = probePaths.indexOf(path)
                if (idx >= 0) SysfsParsers.parseGpuUtilPct(values[idx]) else null
            }
            return ticks to gpuLoad
        }

        val baseProbe = if (cpuIds.isNotEmpty()) parseProbe(readStretchProbe(probePaths)) else (null to null)
        var probePrevTicks = baseProbe.first
        var prevGpuLoad = baseProbe.second
        var remaining = totalMs
        var lastProbeAt = android.os.SystemClock.elapsedRealtime()
        while (remaining > 0L) {
            val slice = minOf(remaining, sliceMs.coerceAtLeast(15L))
            val wokeByTouch = kotlinx.coroutines.withTimeoutOrNull(slice) {
                touchWake.receive()
                true
            } == true
            remaining -= slice
            if (wokeByTouch) {
                pollState = PollPolicy.State()
                return
            }
            if (remaining <= 0L) return
            val cfgNow = _config.value
            if (interaction.lastTouchMs != touchAtStart ||
                !isScreenInteractive ||
                cfgNow.pollIntervalMs != cfgAtStart.pollIntervalMs ||
                !cfgNow.adaptivePollingEnabled ||
                cfgNow.modeOverride != cfgAtStart.modeOverride
            ) {
                pollState = PollPolicy.State()
                return
            }
            if (probePrevTicks != null && cpuIds.isNotEmpty()) {
                val nowTick = android.os.SystemClock.elapsedRealtime()
                if (nowTick - lastProbeAt >= STRETCH_PROBE_MIN_GAP_MS) {
                    lastProbeAt = nowTick
                    val (curr, gpuLoad) = parseProbe(readStretchProbe(probePaths))
                    if (curr != null) {
                        val prevTicks = probePrevTicks
                        if (prevTicks != null) {
                            val res = StretchWakePolicy.evaluate(
                                policies = hw.cpuPolicies,
                                prevTicks = prevTicks,
                                currTicks = curr,
                                prevGpuLoadPct = prevGpuLoad,
                                gpuLoadPct = gpuLoad,
                                useBusiestCore = cfgNow.cpuLoadUsesBusiestCore
                            )
                            if (res.wake) {
                                // Hand the probe's previous snapshot to the next tick so its own load/spike
                                // calculation sees the same spike window and can start the launch burst.
                                res.baselinePrevTicks?.let { prevCpuTicks = it }
                                val gpuSpiked = gpuLoad != null &&
                                    (gpuLoad >= StretchWakePolicy.GPU_WAKE_LOAD_PCT ||
                                        ((res.gpuRisePct ?: 0f) >= StretchWakePolicy.GPU_WAKE_RISE_PCT))
                                if (gpuSpiked) stretchBaselineGpuLoadPct = res.baselineGpuLoadPct
                                pollState = PollPolicy.State()
                                return
                            }
                        }
                        probePrevTicks = curr
                        if (gpuLoad != null) prevGpuLoad = gpuLoad
                    }
                }
            }
        }
    }

    /**
     * v9.3.1 (Section 2): stretched-sleep probe through the existing root fast reader only when it is ready.
     * No shell fallback and no process fork; unavailable is logged once per session.
     */
    private suspend fun readStretchProbe(paths: List<String>): List<String>? {
        if (!fastReader.isReady) {
            fastReader.startAsync()
            if (!stretchProbeUnavailableLogged) {
                stretchProbeUnavailableLogged = true
                log(LogLevel.INFO, "Poll", "Stretched-sleep probe unavailable (root fast reader not ready); sleep ends only by touch/screen/config.")
            }
            return null
        }
        val values = try {
            fastReader.read(paths)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (values == null && !stretchProbeUnavailableLogged) {
            stretchProbeUnavailableLogged = true
            log(LogLevel.INFO, "Poll", "Stretched-sleep probe unavailable (root fast reader refused); sleep ends only by touch/screen/config.")
        }
        return values
    }

    /** Power button seen while the screen is off: leave sleep saving and boost clocks before the screen lights. */
    private fun onWakeHint() {
        if (isScreenInteractive) return
        wakeBoostUntilMs = System.currentTimeMillis() + WAKE_BOOST_MS
        if (isSleepSaving) engineScope.launch { exitSleepSaving(SleepWakeReason.SCREEN_ON) }
    }

    fun onScreenOff() {
        framePacerJob?.cancel()
        framePacerJob = null
        priorityJob?.cancel()
        priorityJob = null
        screenOff.onScreenOff()
        chargeGuard.onScreenOff()
        appControl.onScreenOff()
        interaction.setActive(false, false)
        appDemand.flush()
        isScreenInteractive = false
        foregroundDetector.setScreenInteractive(false)
        sensorPinner.setScreenInteractive(false)
        launcherPinner.onScreenOff()
        engineScope.launch {
            framePacer.restoreAll("screen off")
            foregroundPriority.restoreAll()
        }
        if (controlJob?.isActive == true && _config.value.screenOffSavingEnabled) {
            scheduleScreenOffWatcher()
        }
    }

    fun onScreenOn() {
        isScreenInteractive = true
        foregroundDetector.setScreenInteractive(true)
        chargeGuard.onScreenOn()
        appControl.onScreenOn()
        if (ChargeGuardStore.load(appContext).fastWake) {
            wakeBoostUntilMs = System.currentTimeMillis() + WAKE_BOOST_MS
        }
        screenOff.onScreenOn()
        sensorPinner.setScreenInteractive(true)
        sleepWatcherJob?.cancel()
        sleepWatcherJob = null
        if (isSleepSaving) {
            engineScope.launch {
                exitSleepSaving(SleepWakeReason.SCREEN_ON)
            }
        }
    }

    private fun scheduleScreenOffWatcher() {
        sleepWatcherJob?.cancel()
        if (controlJob?.isActive != true) return
        val cfg = _config.value
        if (!cfg.screenOffSavingEnabled || isScreenInteractive) return

        sleepWatcherJob = engineScope.launch {
            val delayMs = cfg.screenOffDelaySec.coerceIn(0, 60) * 1000L
            if (delayMs > 0L) {
                delay(delayMs)
            }
            while (isActive && !isScreenInteractive && _config.value.screenOffSavingEnabled && controlJob?.isActive == true) {
                val currentCfg = _config.value
                val exempt = isSleepExempt(currentCfg)
                if (exempt) {
                    if (isSleepSaving) {
                        exitSleepSaving(SleepWakeReason.EXEMPT)
                    }
                } else {
                    if (!isSleepSaving) {
                        enterSleepSaving()
                    }
                }
                delay(10_000L)
            }
        }
    }

    private fun isSleepExempt(cfg: GovernorConfig): Boolean {
        if (cfg.screenOffExemptMusic) {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am?.isMusicActive == true) return true
        }
        // The charge sleep guard replaces the "keep normal while charging" exemption while it is on.
        if (cfg.screenOffExemptCharging && !ChargeGuardStore.load(appContext).enabled &&
            (stableBatteryState.isPluggedOrCharging || isDeviceCharging())
        ) {
            return true
        }
        return false
    }

    private fun isDeviceCharging(): Boolean {
        val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        if (bm != null && bm.isCharging) return true
        val battIntent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = battIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = battIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged != 0
    }

    private fun refreshBatteryStatusIfDue(nowMs: Long) {
        val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val quickStatus = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) ?: -1
        val statusChanged = quickStatus > 0 && cachedBmStatus > 0 && quickStatus != cachedBmStatus
        if (!statusChanged && lastBatteryCheckMs > 0L && nowMs - lastBatteryCheckMs < 3_000L) return
        lastBatteryCheckMs = nowMs

        val battIntent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val intentStatus = battIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        cachedBmStatus = if (intentStatus > 0) intentStatus else quickStatus
        cachedBmPlugged = battIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1

        val level = battIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        if (level >= 0) {
            cachedBatteryPct = ((level * 100f) / scale).roundToInt().coerceIn(0, 100)
        }
        val rawTemp = battIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        if (rawTemp != Int.MIN_VALUE && rawTemp in -300..1200) {
            cachedBattTempC = rawTemp / 10f
        }
        val rawVolt = battIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        if (rawVolt > 0) {
            cachedBattVoltMv = if (rawVolt > 20_000) rawVolt / 1000f else rawVolt.toFloat()
        }
        val healthInt = battIntent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            ?: BatteryManager.BATTERY_HEALTH_UNKNOWN
        cachedBattHealthLabel = when (healthInt) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
            else -> "n/a"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && battIntent != null) {
            val cyc = battIntent.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1)
            if (cyc >= 0) cachedCycleCount = cyc
        }
        val ccUah = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: Int.MIN_VALUE
        cachedChargeCounterMah = if (ccUah > 0 && ccUah != Int.MIN_VALUE) ccUah / 1000f else -1f

        batteryEstimator.updateBatteryProperties(
            batteryPct = cachedBatteryPct,
            tempC = cachedBattTempC,
            voltageMv = cachedBattVoltMv,
            healthLabel = cachedBattHealthLabel,
            chargeCounterMah = cachedChargeCounterMah,
            cycleCount = cachedCycleCount
        )
    }

    private suspend fun enterSleepSaving() {
        sleepMutex.withLock {
            if (controlJob?.isActive != true) return@withLock
            if (isSleepSaving || isScreenInteractive) return@withLock
            if (System.currentTimeMillis() < wakeBoostUntilMs) return@withLock
            val cfg = _config.value
            if (!cfg.screenOffSavingEnabled || isSleepExempt(cfg)) return@withLock

            controlCpuWriter.clearPending()
            controlGpuWriter.clearPending()
            priorityJob?.cancel()
            priorityJob = null
            framePacer.restoreAll("sleep saving")
            foregroundPriority.restoreAll()
            launcherPinner.onScreenOff()
            isSleepSaving = true
            val hw = _hardwareSpec.value
            for (p in hw.cpuPolicies) {
                val lowestKhz = p.availableFreqsKhz.firstOrNull() ?: p.origMinFreqKhz
                if (lowestKhz > 0L) {
                    val ok = writeCpuPinnedFreq(p.path, lowestKhz, raising = false)
                    if (ok) {
                        lastWrittenCpuFreq[p.policyId] = lowestKhz
                    }
                }
            }
            val gpuOpps = hw.gpu.oppTable
            val fixPath = hw.gpu.gpufreqFixOppPath
            // v9.3.1 (Section 6): sleep saving must reach the lowest GPU clock under the chosen governor.
            // Reset override tracking so no verifier rewrites happen during sleep, and if performance blocks
            // the lowest OPP switch to the saved original governor (restored on wake).
            gpuOverrideVerifier.reset()
            gpuGovernorVerifyAtMs = 0L
            lastWrittenGpuOppIndex.set(null)
            val devfreqGovPath = hw.gpu.devfreqGovernorPath
            if (devfreqGovPath != null && hw.gpu.availableGovernors.isNotEmpty()) {
                if (gpuOriginalGovernor.isNullOrBlank()) {
                    gpuOriginalGovernor = hw.gpu.devfreqGovernor?.trim()?.takeIf { it.isNotEmpty() } ?: gpuActiveGovernor
                }
                var sleepGov = GpuGovernorPolicy.governorForSleep(
                    choice = cfg.gpuBaseGovernor,
                    available = hw.gpu.availableGovernors,
                    originalGovernor = gpuOriginalGovernor,
                    performanceBlocksLowest = true
                )
                if (!GpuGovernorPolicy.isSpecific(cfg.gpuBaseGovernor)) {
                    val saved = gpuStabilitySavedGovernor.trim().lowercase()
                    if (saved.isNotEmpty() && gpuStabilitySavedKernel == gpuKernelRelease && saved != "performance" &&
                        saved in hw.gpu.availableGovernors.map { it.lowercase() }
                    ) {
                        sleepGov = saved
                    }
                }
                if (sleepGov != null && sleepGov != gpuActiveGovernor) {
                    lastGpuGovWriteMs = System.currentTimeMillis()
                    val ok = safeWriteSysfs(devfreqGovPath, sleepGov)
                    if (ok) {
                        lastGpuGovWriteMs = System.currentTimeMillis()
                        gpuSleepGovernorSaved = gpuActiveGovernor
                        gpuSleepGovernorSwitched = true
                        gpuActiveGovernor = sleepGov
                        log(LogLevel.INFO, "GpuGov", "Sleep saving: GPU governor -> $sleepGov so the lowest clock can be reached.")
                    }
                }
            }
            if (gpuOpps.isNotEmpty() && fixPath != null) {
                val lowestOppIdx = gpuOpps.first().oppIndex
                if (safeWriteSysfs(fixPath, GpuNodes.pinValue(fixPath, gpuOpps.first()))) {
                    lastWrittenGpuOppIndex.set(lowestOppIdx)
                }
            }
            val ddr = hw.ddr
            if (ramPinned && ddr != null) {
                val restoreHz = if (ramOrigMinHz > 0L) ramOrigMinHz else (ddr.availableHz.firstOrNull() ?: 0L)
                if (restoreHz > 0L) {
                    safeWriteSysfs(ddr.minFreqPath, restoreHz.toString())
                }
                ramPinned = false
                log(LogLevel.INFO, "RamPin", "RAM released (${restoreHz / 1_000_000L} MHz min)")
            }
            log(LogLevel.INFO, "ScreenOff", "Sleep saving active: clocks pinned to minimum.")
        }
    }

    private suspend fun exitSleepSaving(reason: SleepWakeReason) {
        sleepMutex.withLock {
            if (!isSleepSaving) return@withLock
            isSleepSaving = false
            prevCpuTicks = emptyMap()
            when (reason) {
                SleepWakeReason.SCREEN_ON -> {
                    val cfg = _config.value
                    if (cfg.normalMode.launchBurstEnabled && cfg.normalMode.launchBurstDurationMs > 0L &&
                        launchBurstAllowed(cfg.normalMode)
                    ) {
                        burstEndTimeMs = System.currentTimeMillis() + cfg.normalMode.launchBurstDurationMs
                    }
                    log(LogLevel.INFO, "ScreenOff", "Screen on: control resumed.")
                }
                SleepWakeReason.EXEMPT -> {
                    log(LogLevel.INFO, "ScreenOff", "Exemption active: control resumed.")
                }
                SleepWakeReason.DISABLED -> {
                    log(LogLevel.INFO, "ScreenOff", "Screen-off saving disabled: control resumed.")
                }
            }
            // v9.3.1: restore the configured/learned GPU governor after sleep saving.
            if (gpuSleepGovernorSwitched) {
                val hw = _hardwareSpec.value
                val path = hw.gpu.devfreqGovernorPath
                val cfgNow = _config.value
                val desired = desiredGpuGovernor(cfgNow, hw.gpu, null) ?: gpuSleepGovernorSaved
                if (path != null && !desired.isNullOrBlank()) {
                    failedWriteCooldownUntil.remove(path)
                    lastGpuGovWriteMs = System.currentTimeMillis()
                    if (safeWriteSysfs(path, desired)) {
                        lastGpuGovWriteMs = System.currentTimeMillis()
                        gpuActiveGovernor = desired
                        if (gpuGovernorWarning == BaseGovernorPolicy.WARN_GPU_WRITE_FAILED) {
                            gpuGovernorWarning = ""
                        }
                    } else {
                        gpuGovernorWarning = BaseGovernorPolicy.WARN_GPU_WRITE_FAILED
                        log(LogLevel.WARN, "GpuGov", "Wake: could not restore GPU governor '$desired'; will retry in the control tick.")
                    }
                }
                gpuSleepGovernorSwitched = false
                gpuSleepGovernorSaved = null
                gpuGovernorVerifyAtMs = 0L
                gpuOverrideVerifier.reset()
                lastWrittenGpuOppIndex.set(null)
                staticReadDirty = true
            }
            wakeSignal.complete(Unit)
        }
    }

    fun stopAndRestore() {
        framePacerJob?.cancel()
        framePacerJob = null
        priorityJob?.cancel()
        priorityJob = null
        appControl.stop()
        storage.flush()
        powerModel.flush()
        phoenixMemory.flush(System.currentTimeMillis(), force = true)
        batteryEstimator.flush()
        batteryHistory.flush()
        appUsage.flush()
        batteryWear.flush()
        appDemand.flush()
        screenOff.stop()
        chargeGuard.stop()
        appDemand.release()
        smartWasOn = false
        interaction.setActive(false, false)
        refreshCtl.shutdown()
        gameThreadRuntime.reset()
        metrics.onStopped()
        stopFpsSampler()
        stopLiveWattsSampler()
        stopControlWatchdog()
        fastReader.stop()
        controlCpuWriter.stop()
        controlGpuWriter.stop()
        sensorPinner.setServiceRunning(false)
        sleepWatcherJob?.cancel()
        sleepWatcherJob = null
        isSleepSaving = false
        wakeSignal.complete(Unit)
        val job = controlJob
        controlJob = null
        if (job != null && job.isActive) {
            log(LogLevel.INFO, "Engine", "Stopping governor and restoring original kernel state...")
            job.cancel()
        } else {
            engineScope.launch {
                restoreOriginalHardwareInternal()
            }
        }
    }

    private suspend fun restoreOriginalHardwareInternal() = withContext(NonCancellable) {
        sleepMutex.withLock {
            controlCpuWriter.clearPending()
            controlGpuWriter.clearPending()
            failedWriteCooldownUntil.clear()
            backgroundIsolator.restore()
            val protectedLauncherNames = launcherPinner.launcherExclusionNames()
            hogPinner.releaseAll(protectedLauncherNames)
            launcherPinner.releaseAll()
            framePacer.restoreAll("service stopped")
            foregroundPriority.restoreAll()
            orchestrator.reset()
            OrchestratorStatus.verdict.value = null
            val backup = storage.loadOriginalHardwareBackup()
            if (backup != null) {
                restoreFromBackup(backup)
            } else {
                val hw = _hardwareSpec.value
                for (p in hw.cpuPolicies) {
                    safeWriteSysfs("${p.path}/scaling_governor", p.origGovernor)
                    safeWriteSysfs("${p.path}/scaling_min_freq", p.origMinFreqKhz.toString())
                    safeWriteSysfs("${p.path}/scaling_max_freq", p.origMaxFreqKhz.toString())
                }
                val gpuGovPath = hw.gpu.devfreqGovernorPath
                val gpuGovOrig = gpuOriginalGovernor?.trim()?.takeIf { it.isNotEmpty() }
                    ?: hw.gpu.devfreqGovernor?.trim()?.takeIf { it.isNotEmpty() }
                if (gpuGovPath != null && gpuGovOrig != null) {
                    failedWriteCooldownUntil.remove(gpuGovPath)
                    val ok = safeWriteSysfs(gpuGovPath, gpuGovOrig)
                    log(
                        if (ok) LogLevel.INFO else LogLevel.ERROR,
                        "GpuGov",
                        "Restore GPU governor ($gpuGovPath <- $gpuGovOrig): ${if (ok) "OK" else "FAILED"}"
                    )
                }
                hw.gpu.gpufreqFixOppPath?.let { path ->
                    val release = GpuNodes.releaseValue(path)
                    val ok = safeWriteSysfs(path, release)
                    log(
                        if (ok) LogLevel.INFO else LogLevel.ERROR,
                        "GpuOpp",
                        "Restore GPU control ($path <- $release): ${if (ok) "OK" else "FAILED"}"
                    )
                }
            }
            if (ramPinned) {
                val ddr = _hardwareSpec.value.ddr
                val restoreHz = if (ramOrigMinHz > 0L) ramOrigMinHz else (ddr?.availableHz?.firstOrNull() ?: 0L)
                if (ddr != null && restoreHz > 0L) {
                    safeWriteSysfs(ddr.minFreqPath, restoreHz.toString())
                    log(LogLevel.INFO, "RamPin", "RAM released (${restoreHz / 1_000_000L} MHz min)")
                }
                ramPinned = false
                ramOrigMinHz = 0L
            }
            lastWrittenCpuFreq.clear()
            lastReassertMs.clear()
            lastDriftLogMs.clear()
            driftCount.clear()
            policyPinState.clear()
            lastWrittenGpuOppIndex.set(null)
            gpuOverrideVerifier.resetAll()
            gpuOverrideTimes.clear()
            gpuGovernorVerifyAtMs = 0L
            gpuGovernorVerifyChoice = null
            gpuGovernorVerifyPrevious = null
            gpuGovernorVerifyTargetIndex = null
            gpuSleepGovernorSwitched = false
            gpuSleepGovernorSaved = null
            cpuGovernorWarning = ""
            gpuGovernorWarning = ""
            _telemetry.update {
                it.copy(
                    isRunning = false,
                    burstActive = false,
                    burstRemainingMs = 0L,
                    gpuBurstActive = false,
                    cpuGovernorWarning = "",
                    gpuGovernorWarning = "",
                    tempThrottleActive = false,
                    powerThrottleActive = false,
                    ddrPinned = false,
                    fps = -1f
                )
            }
            log(LogLevel.INFO, "Restore", "Original CPU governors and GPU unpinned (-1) restored.")
        }
    }

    private suspend fun restoreFromBackup(backup: OriginalHardwareBackup) {
        for (cpu in backup.cpus) {
            safeWriteSysfs("${cpu.policyPath}/scaling_max_freq", cpu.maxFreqKhz.toString())
            safeWriteSysfs("${cpu.policyPath}/scaling_min_freq", cpu.minFreqKhz.toString())
            safeWriteSysfs("${cpu.policyPath}/scaling_governor", cpu.governor)
        }
        val gpuGovPath = backup.gpuGovernorPath
        val gpuGovOrig = backup.gpuOriginalGovernor
        if (!gpuGovPath.isNullOrBlank() && !gpuGovOrig.isNullOrBlank()) {
            failedWriteCooldownUntil.remove(gpuGovPath)
            val ok = safeWriteSysfs(gpuGovPath, gpuGovOrig)
            log(
                if (ok) LogLevel.INFO else LogLevel.ERROR,
                "GpuGov",
                "Restore GPU governor ($gpuGovPath <- $gpuGovOrig): ${if (ok) "OK" else "FAILED"}"
            )
        }
        backup.fixOppPath?.let { path ->
            val release = GpuNodes.releaseValue(path)
            val ok = safeWriteSysfs(path, release)
            log(
                if (ok) LogLevel.INFO else LogLevel.ERROR,
                "GpuOpp",
                "Unpin GPU OPP ($path <- $release): ${if (ok) "OK" else "FAILED"}"
            )
        }
        storage.clearOriginalHardwareBackup()
    }

    /**
     * v5.4.8: a component node that has not produced a new value for longer than any live zone can stay
     * constant is treated as unknown, so a stuck sensor can neither hold a cutoff nor count as heat.
     */
    private fun componentTempC(sample: SensorFreshness.Sample?): Float {
        if (sample == null) return -1f
        if (sample.ageMs > SensorFreshness.MAX_STALE_MS) return -1f
        return sample.tempC
    }

    /** v5.4.8: control ticks this sample spans, for time-corrected smoothing (1 when unknown). */
    private fun sampleTicks(sample: SensorFreshness.Sample?, tickDtMs: Long): Float {
        if (sample == null || tickDtMs <= 0L) return 1f
        return SensorFreshness.ticksSpanned(sample.cadenceMs, tickDtMs)
    }

    /** v6.0.0: the governor and the min/max limits of every policy: the files that rarely change. */
    private fun buildStaticReadPaths(hw: HardwareSpec): List<String> {
        val paths = ArrayList<String>(hw.cpuPolicies.size * 3)
        for (p in hw.cpuPolicies) {
            paths.add("${p.path}/scaling_governor")
            paths.add("${p.path}/scaling_min_freq")
            paths.add("${p.path}/scaling_max_freq")
        }
        return paths
    }

    /** v6.0.0: a helper reply is trusted only when it matches the request and its /proc/stat carries CPU lines. */
    private fun helperReplyTrusted(paths: List<String>, values: List<String>): Boolean {
        if (values.size != paths.size) return false
        for (i in paths.indices) {
            if (paths[i] != "/proc/stat") continue
            val v = values[i]
            if (v.isBlank() || !v.contains("cpu")) return false
        }
        return true
    }

    /**
     * v6.0.0: the one-shot "does min stick under the performance governor" check needs limits read after the
     * switch, so a static read is forced once its 140 ms wait is over.
     */
    private fun perfMinCheckDue(nowMs: Long): Boolean {
        for (state in policyPinState.values) {
            if (!state.maxOnly || state.minWorksInPerformance != null) continue
            if (state.pendingPerfMinCheckTargetKhz == null) continue
            if (nowMs - state.pendingPerfMinCheckAtMs >= 140L) return true
        }
        return false
    }

    /**
     * v6.0.0: reads one tick's files. The root helper answers all of them in one compact line (no shell, no forked
     * cat); when it is not ready, refuses, or sends a reply that does not match the request, this tick falls back to
     * the shared shell exactly as before. The profiler counts both kinds, so the saving is visible in the Log tab.
     */
    private suspend fun readTickFiles(paths: List<String>): Map<String, String> {
        if (paths.isEmpty()) return emptyMap()
        if (!helperReadGivenUp) {
            if (!fastReader.isReady) {
                // Not started yet, starting, or waiting out a failure pause: retry here, use the shell meanwhile.
                fastReader.startAsync()
                if (fastReader.isDisabled) helperReadGivenUp = true
            } else {
                val t0 = System.nanoTime()
                val values = fastReader.read(paths)
                val tookUs = (System.nanoTime() - t0) / 1_000L
                if (values != null && helperReplyTrusted(paths, values)) {
                    profiler.onRead(viaHelper = true, tookUs = tookUs, ok = true)
                    if (helperReadFailures > 0) helperReadFailures = 0
                    if (!helperReadAnnounced) {
                        helperReadAnnounced = true
                        log(
                            LogLevel.INFO,
                            "FastRead",
                            "Control reads now come from the root helper (${paths.size} files in ${tookUs / 1_000f} ms); the shell is only a fallback."
                        )
                    }
                    // v6.1.8: the helper trims each value before replying, so the app does not allocate new strings here.
                    val map = LinkedHashMap<String, String>(paths.size)
                    for (i in paths.indices) map[paths[i]] = values[i]
                    return map
                }
                profiler.onRead(viaHelper = true, tookUs = tookUs, ok = false)
                if (fastReader.isDisabled) {
                    helperReadGivenUp = true
                } else if (values != null) {
                    // A reply came back but did not describe this request: do not use it.
                    helperReadFailures++
                    if (helperReadFailures >= MAX_HELPER_READ_FAILURES) {
                        helperReadGivenUp = true
                        log(
                            LogLevel.WARN,
                            "FastRead",
                            "Helper replies did not match the request $helperReadFailures time(s); control reads stay on the shell for this session."
                        )
                    }
                }
            }
        }
        val t0 = System.nanoTime()
        val batch = rootShell.readFilesBatch(paths)
        profiler.onRead(viaHelper = false, tookUs = (System.nanoTime() - t0) / 1_000L, ok = batch.isNotEmpty())
        return batch
    }

    /** v6.0.0: a successful write of a seldom-read file makes the next tick re-read it (after STATIC_READ_MIN_GAP_MS). */
    private fun markStaticDirtyIfPolicy(path: String) {
        if (path.endsWith("/scaling_governor") ||
            path.endsWith("/scaling_min_freq") ||
            path.endsWith("/scaling_max_freq")
        ) {
            staticReadDirty = true
        }
    }

    private class PhoenixPlan(
        val cpuCapPct: Map<Int, Float>,
        val cpuKhz: Map<Int, Long>,
        val gpuCapPct: Float,
        val gpuKhz: Long,
        val lowestCapPct: Float
    )

    private var phoenixKey: List<Any?>? = null
    private var phoenixSolution: PhoenixBoost.Solution? = null

    /** v12.0.0: null when Phoenix Boost is off, asleep or the phone is not fully calibrated. */
    private fun phoenixPlan(
        cfg: com.example.model.GovernorConfig,
        hw: HardwareSpec,
        mode: com.example.model.ModeProfile,
        power: com.example.model.PowerThrottleConfig
    ): PhoenixPlan? {
        val cal = if (cfg.phoenixBoostEnabled && isScreenInteractive && !isSleepSaving) powerModel.calibrationBase() else null
        if (cal == null) {
            phoenixKey = null
            phoenixSolution = null
            PhoenixBoostStatus.solution.value = null
            PhoenixBoostStatus.scenarios.value = emptyList()
            return null
        }
        val limitW = if (power.enabled) power.limitWatts else 0f
        // The measured correction, in steps of 0.1 so the table does not flicker.
        // Base clocks must also count what the samples learned, or they would rise as the correction settles.
        val learned = phoenixPlanner.correction * phoenixMemory.typicalRatio()
        val corr = kotlin.math.ceil(learned.coerceAtLeast(1f) * 10f - 0.5f) / 10f
        val key = listOf(cal, hw, cfg.phoenixBudgetW, limitW, corr)
        if (key != phoenixKey) {
            phoenixKey = key
            val parts = LinkedHashMap<String, List<Long>>()
            for (p in hw.cpuPolicies) parts["cpu_${p.policyId}"] = p.availableFreqsKhz.filter { it > 0L }.sorted()
            if (hw.gpu.discovered && hw.gpu.oppTable.isNotEmpty()) {
                parts["gpu"] = hw.gpu.oppTable.map { it.freqKhz }.filter { it > 0L }.sorted()
            }
            val rows = PhoenixBoost.SCENARIOS.mapNotNull { sc ->
                PhoenixBoost.solve(cal, parts, cfg.phoenixBudgetW, limitW, sc.cpuLoad, sc.gpuLoad, corr)
                    ?.let { PhoenixBoost.Row(sc, it) }
            }
            PhoenixBoostStatus.scenarios.value = rows
            phoenixSolution = rows.firstOrNull()?.solution
            PhoenixBoostStatus.solution.value = phoenixSolution
        }
        val solution = phoenixSolution ?: return null
        val cpuPct = HashMap<Int, Float>()
        val cpuKhz = HashMap<Int, Long>()
        for (p in hw.cpuPolicies) {
            val khz = solution.baseKhz["cpu_${p.policyId}"] ?: continue
            val min = p.availableFreqsKhz.firstOrNull() ?: p.origMinFreqKhz
            val max = p.availableFreqsKhz.lastOrNull() ?: p.origMaxFreqKhz
            val range = mode.cpuRangesKhz[p.policyId]
            val low = (range?.minKhz ?: min).coerceIn(min, max)
            val high = (range?.maxKhz ?: max).coerceIn(low, max)
            cpuKhz[p.policyId] = khz.coerceIn(low, high)
            cpuPct[p.policyId] = PhoenixBoost.capPctFor(khz, low, high)
        }
        var gpuPct = 0f
        var gpuKhz = 0L
        val baseGpu = solution.baseKhz["gpu"]
        if (baseGpu != null) {
            val min = hw.gpu.oppTable.minOf { it.freqKhz }
            val max = hw.gpu.oppTable.maxOf { it.freqKhz }
            val low = (mode.gpuRangeKhz?.minKhz ?: min).coerceIn(min, max)
            val high = (mode.gpuRangeKhz?.maxKhz ?: max).coerceIn(low, max)
            gpuKhz = baseGpu.coerceIn(low, high)
            gpuPct = PhoenixBoost.gpuCapPctFor(baseGpu, hw.gpu.oppTable.map { it.freqKhz }, low, high)
        }
        val lowest = (cpuPct.values + listOfNotNull(baseGpu?.let { gpuPct })).minOrNull() ?: 0f
        return PhoenixPlan(cpuPct, cpuKhz, gpuPct, gpuKhz, lowest)
    }

    private class PhoenixCaps(val cpuCapPct: Map<Int, Float>, val gpuCapPct: Float?)

    private val phoenixPlanner = PhoenixPlanner()

    private val foregroundCores = ForegroundCores()

    /** Latest known shares; a new scan runs beside the control loop, never inside it. */
    private fun foregroundShares(app: String, hw: HardwareSpec, nowMs: Long): Map<Int, Float> {
        foregroundCores.scanCommand(app, nowMs)?.let { command ->
            val policyOf = hw.cpuPolicies.flatMap { p -> p.relatedCpus.map { it to p.policyId } }.toMap()
            engineScope.launch(Dispatchers.IO) {
                val result = scanShell.exec(command)
                foregroundCores.update(app, result.stdout, policyOf, System.currentTimeMillis())
            }
        }
        return foregroundCores.sharesFor(app, nowMs)
    }

    /** v12.10.0: nothing until the app's threads are known. */
    private fun appGpuShare(foreground: Map<Int, Float>, gpuLoad: Float): Float {
        val cluster = foreground.maxByOrNull { it.value }?.key ?: return 0f
        return phoenixPlanner.gpuShare(gpuLoad, clusterPeakLoads[cluster] ?: 100f)
    }

    private var underLoggedMs = 0L

    /** v12.12.0: says why the draw is well under the watt limit while something is busy. */
    private fun noteUnderLimit(nowMs: Long, hw: HardwareSpec, parts: List<PhoenixPlanner.Part>, plan: PhoenixPlanner.Plan,
        measuredW: Float, limitW: Float
    ) {
        if (measuredW <= 0.3f || measuredW >= limitW * 0.85f || nowMs - underLoggedMs < 15_000L) return
        val busy = parts.filter { it.peakPct >= 75f }
        if (busy.isEmpty()) return
        underLoggedMs = nowMs
        val topClock = hw.cpuPolicies.associate { "cpu_${it.policyId}" to (it.availableFreqsKhz.maxOrNull() ?: 0L) } +
            ("gpu" to (hw.gpu.oppTable.maxOfOrNull { it.freqKhz } ?: 0L))
        val reasons = busy.map { p ->
            val ceiling = plan.ceilingKhz[p.id] ?: 0L
            val thermalPct = if (p.id == "gpu") currentTempGpuCapPct else currentTempCpuCapPct
            val why = when {
                thermalPct < 99.5f -> "held by temperature"
                ceiling < p.maxKhz -> "held by Phoenix's estimate"
                p.maxKhz < (topClock[p.id] ?: 0L) -> "held by your frequency range"
                p.curKhz < p.maxKhz * 95 / 100 -> "allowed its top clock but running lower"
                else -> "already at its top clock"
            }
            "${p.id} ${p.curKhz / 1000} of ${p.maxKhz / 1000} MHz, $why"
        }
        log(LogLevel.INFO, "Phoenix", String.format(java.util.Locale.US,
            "Under the limit: %.1f of %.1f W (estimate %.1f). %s.", measuredW, limitW, plan.predictedW, reasons.joinToString("; ")))
    }

    private var plannerRuns = 0
    private var plannerTotalUs = 0L
    private var plannerMaxUs = 0L
    private var plannerLoggedMs = 0L

    private fun notePlannerTime(nowMs: Long, tookUs: Long, foreground: Map<Int, Float>) {
        plannerRuns++
        plannerTotalUs += tookUs
        plannerMaxUs = maxOf(plannerMaxUs, tookUs)
        if (nowMs - plannerLoggedMs < 60_000L) return
        plannerLoggedMs = nowMs
        val where = foreground.entries.joinToString { "policy${it.key} ${(it.value * 100).roundToInt()}%" }
        log(LogLevel.INFO, "Phoenix", "Planner: average ${plannerTotalUs / plannerRuns} us, worst $plannerMaxUs us over $plannerRuns runs. App on screen runs on: ${where.ifEmpty { "not known yet" }}.")
        plannerRuns = 0
        plannerTotalUs = 0L
        plannerMaxUs = 0L
    }

    /** v12.8.0: busiest-core load per cluster, whatever the load setting says, for budget borrowing. */
    private val clusterPeakLoads = HashMap<Int, Float>()

    private fun notePeakLoads(hw: HardwareSpec, curr: Map<Int, CpuTickSnapshot>) {
        for (p in hw.cpuPolicies) {
            clusterPeakLoads[p.policyId] = SysfsParsers.computeClusterLoadPct(p.relatedCpus, prevCpuTicks, curr, true)
        }
    }
    private var boundCalibration: CalibratedBase? = null

    /** Sorted clock tables, redone only when hardware discovery hands over a new list. */
    private val phoenixClocks = HashMap<String, Pair<Any, List<Long>>>()

    private fun sortedClocks(id: String, source: Any, clocks: () -> List<Long>): List<Long> {
        phoenixClocks[id]?.let { if (it.first === source) return it.second }
        return clocks().filter { it > 0L }.sorted().also { phoenixClocks[id] = source to it }
    }
    private var phoenixDriving = false
    private var phoenixWasSteady = false

    private fun stopPhoenixDrive() {
        if (!phoenixDriving) return
        phoenixDriving = false
        burstPinned.clear()
        pinnedUntilMs.clear()
        phoenixCeilKhz.clear()
        phoenixCeilDrop.clear()
        phoenixPlanner.reset()
        PhoenixBoostStatus.drive.value = null
        PhoenixBoostStatus.measured.value = null
    }

    /** v12.1.0: clock ceilings from the planner, as cap percents of each allowed range. */
    private fun phoenixDrivePlan(
        nowMs: Long,
        hw: HardwareSpec,
        mode: com.example.model.ModeProfile,
        batch: Map<String, String>,
        cpuLoads: Map<Int, Float>,
        gpuLoad: Float,
        gpuCurKhz: Long,
        isGame: Boolean,
        limitW: Float,
        measuredW: Float,
        nowW: Float,
        sustainMs: Long,
        app: String
    ): PhoenixCaps? {
        val cal = powerModel.calibrationBase() ?: return null
        val solution = phoenixSolution ?: return null
        val foreground = foregroundShares(app, hw, nowMs)
        val parts = ArrayList<PhoenixPlanner.Part>()
        val ranges = HashMap<String, Pair<Long, Long>>()
        for (p in hw.cpuPolicies) {
            val id = "cpu_${p.policyId}"
            val freqs = sortedClocks(id, p.availableFreqsKhz) { p.availableFreqsKhz }
            if (freqs.isEmpty()) continue
            val range = mode.cpuRangesKhz[p.policyId]
            val low = (range?.minKhz ?: freqs.first()).coerceIn(freqs.first(), freqs.last())
            val high = (range?.maxKhz ?: freqs.last()).coerceIn(low, freqs.last())
            val floor = (solution.baseKhz[id] ?: low).coerceIn(low, high)
            val steps = freqs.filter { it in low..high }.ifEmpty { listOf(high) }
            val cur = batch["${p.path}/scaling_cur_freq"]?.trim()?.toLongOrNull() ?: steps.last()
            parts.add(PhoenixPlanner.Part(id, steps, cpuLoads[p.policyId] ?: 0f, cur, 1f, floor, freqs.last(),
                clusterPeakLoads[p.policyId] ?: 100f, foreground[p.policyId] ?: 0f))
            ranges[id] = low to high
        }
        val gpuFreqs = sortedClocks("gpu", hw.gpu.oppTable) { hw.gpu.oppTable.map { it.freqKhz } }
        if (hw.gpu.discovered && gpuFreqs.isNotEmpty()) {
            val low = (mode.gpuRangeKhz?.minKhz ?: gpuFreqs.first()).coerceIn(gpuFreqs.first(), gpuFreqs.last())
            val high = (mode.gpuRangeKhz?.maxKhz ?: gpuFreqs.last()).coerceIn(low, gpuFreqs.last())
            val floor = (solution.baseKhz["gpu"] ?: low).coerceIn(low, high)
            val steps = gpuFreqs.filter { it in low..high }.ifEmpty { listOf(high) }
            val cur = if (gpuCurKhz > 0L) gpuCurKhz else steps.last()
            parts.add(PhoenixPlanner.Part("gpu", steps, gpuLoad, cur, if (isGame) 2f else 1f, floor, gpuFreqs.last(),
                fgShare = appGpuShare(foreground, gpuLoad)))
            ranges["gpu"] = low to high
        }
        if (parts.isEmpty()) return null
        // The calibration's fingerprint is a string: build it only when the calibration object changes.
        if (cal !== boundCalibration) {
            boundCalibration = cal
            phoenixMemory.bind(
                "${cal.idleMw}|${cal.combinedFactor}|" + cal.curves.toSortedMap().entries.joinToString {
                    "${it.key}:${it.value.at(1000).first}:${it.value.at(2000).first}"
                }
            )
        }
        phoenixPlanner.memory = phoenixMemory
        phoenixPlanner.appFocus = if (_config.value.phoenixAppFocus) 1f else 0f
        val startNs = System.nanoTime()
        val plan = phoenixPlanner.step(nowMs, cal, parts, limitW, measuredW, nowW, sustainMs)
        if (phoenixPlanner.steady != phoenixWasSteady) {
            phoenixWasSteady = phoenixPlanner.steady
            log(LogLevel.INFO, "Phoenix", String.format(java.util.Locale.US, "%s at %.1f of %.1f W.",
                if (phoenixWasSteady) "Holding clocks steady" else "Adjusting again", if (nowW > 0.3f) nowW else measuredW, limitW))
        }
        notePlannerTime(nowMs, (System.nanoTime() - startNs) / 1_000L, foreground)
        for (part in parts) {
            val high = ranges[part.id]?.second ?: continue
            val old = phoenixCeilKhz[part.id]
            val peak = if (part.id == "gpu") gpuLoad else clusterPeakLoads[part.id.removePrefix("cpu_").toInt()] ?: 0f
            // Held for a moment after the last sighting, so a one-tick dip cannot let a burst in.
            if (BurstEligibility.pinned(old, high, peak)) pinnedUntilMs[part.id] = nowMs + BurstEligibility.PIN_HOLD_MS
            if (nowMs < (pinnedUntilMs[part.id] ?: 0L)) burstPinned.add(part.id) else burstPinned.remove(part.id)
        }
        // A burst next to a pinned part only gets what still fits just above the limit.
        var ceilings = plan.ceilingKhz
        if ((nowMs < burstEndTimeMs || nowMs < gpuBurstEndTimeMs) && burstPinned.isNotEmpty() && limitW > 0f) {
            val top = parts.associate { it.id to it.maxKhz }
            val load = parts.associate { it.id to if (it.id in burstPinned) it.loadPct / 100f else 1f }
            ceilings = BurstEligibility.fit(
                ceilings, parts.associate { it.id to it.steps },
                parts.filter { it.id !in burstPinned }.associate { it.id to it.baseKhz },
                limitW * (1f + _config.value.burstOvershootPct / 100f)
            ) { cal.draw(it, load, top) * plan.correction / 1000f }
        }
        for (part in parts) {
            val high = ranges[part.id]?.second ?: continue
            val new = ceilings[part.id] ?: high
            phoenixCeilDrop[part.id] = BurstEligibility.drop(phoenixCeilKhz[part.id], new)
            phoenixCeilKhz[part.id] = new
        }
        noteUnderLimit(nowMs, hw, parts, plan, measuredW, limitW)
        if (phoenixMemory.saveDue(nowMs)) engineScope.launch(Dispatchers.IO) { phoenixMemory.flush(nowMs) }
        phoenixDriving = true
        PhoenixBoostStatus.drive.value = plan.predictedW to limitW
        PhoenixBoostStatus.measured.value = measuredW to plan.correction
        val cpuPct = HashMap<Int, Float>()
        var gpuPct: Float? = null
        for ((id, khz) in ceilings) {
            val (low, high) = ranges[id] ?: continue
            if (id == "gpu") {
                gpuPct = PhoenixBoost.gpuCapPctFor(khz, gpuFreqs, low, high)
            } else {
                cpuPct[id.removePrefix("cpu_").toInt()] = PhoenixBoost.capPctFor(khz, low, high)
            }
        }
        return PhoenixCaps(cpuPct, gpuPct)
    }

    private fun stepFloorHold(nowMs: Long, tempC: Float, enabled: Boolean, fullC: Float, leadS: Float): Float {
        if (!enabled) {
            floorHold.reset()
            floorEasing = false
            return 1f
        }
        // The predictor's rate is 0 when heat prediction is off (it is reset), leaving only the measured slope.
        val hold = floorHold.step(nowMs, tempC, fullC, heatPredictor.rateCPerS, leadS)
        val easing = hold < 0.995f
        if (easing != floorEasing) {
            floorEasing = easing
            log(
                LogLevel.INFO,
                "HeatZone",
                if (easing) "Base clock easing off: ${"%.1f".format(Locale.US, tempC)}C against a ${fullC.roundToInt()}C limit."
                else "Base clock fully held again."
            )
        }
        return hold
    }

    private suspend fun runControlTick(hw: HardwareSpec, nowMs: Long) {
        // v5.5.3: power-model predictions are memoized within one tick only (see PowerModel.predictPowerMw).
        powerModel.invalidatePredictionCache()
        val rawCfg = _config.value
        pollNextIntervalMs = 0L
        // v5.4.8: real time since the last tick, so a slow sensor's sample can be smoothed with the
        // time span it represents instead of once per tick.
        val tickDtMs = if (lastControlTickMs > 0L) (nowMs - lastControlTickMs).coerceIn(50L, 2_000L) else 0L
        lastControlTickMs = nowMs

        // Read locked GED load path, or probe all GED candidates until one returns a changing value
        val gedCandidatesToRead = lockedGedLoadPath?.let { listOf(it) } ?: hw.gpu.gedLoadCandidatePaths
        val tempSensor = hw.thermalSensors.firstOrNull { it.path == rawCfg.selectedTempSensorPath }
            ?: hw.thermalSensors.firstOrNull()
        val cpuSensor = ThermalSensorSelector.selectCpuSensor(hw.thermalSensors, rawCfg.selectedCpuTempSensorPath)
        val gpuPick = ThermalSensorSelector.selectGpuSensor(hw.thermalSensors, rawCfg.selectedGpuTempSensorPath)
        val gpuSensor = gpuPick.sensor

        val readSlowBattSysfs = lastSlowBattSysfsReadMs == 0L || nowMs - lastSlowBattSysfsReadMs >= 600_000L
        if (readSlowBattSysfs) {
            lastSlowBattSysfsReadMs = nowMs
        }
        val readDdr = rawCfg.overlayEnabled && rawCfg.overlayDetailed

        // v6.0.0: the tick's files are split by how often they can actually change. Frequencies, temperatures,
        // battery, GPU status and /proc/stat are read every tick. The governor and the min/max limits stay the same
        // for long stretches: they are read at most every STATIC_READ_PERIOD_MS, and only re-read shortly after one
        // of them was written (with a STATIC_READ_MIN_GAP_MS floor, so a burst of writes - e.g. the fast switcher -
        // cannot turn this back into a read every tick).
        val staticDue = staticFiles.isEmpty() || lastStaticReadAtMs == 0L ||
            perfMinCheckDue(nowMs) ||
            (staticReadDirty && nowMs - lastStaticReadAtMs >= STATIC_READ_MIN_GAP_MS) ||
            nowMs - lastStaticReadAtMs >= STATIC_READ_PERIOD_MS
        val staticPaths = if (staticDue) buildStaticReadPaths(hw) else emptyList()

        // v5.0.2: the dynamic path list only changes with the hardware, the picked sensors, the GED lock, the overlay
        // detail switch, the 10-minute slow battery read and the static read schedule, so it is reused between ticks.
        val cached = readPathsCache
        val readPaths: List<String> = if (cached != null &&
            cached.hw === hw &&
            cached.ged == lockedGedLoadPath &&
            cached.temp == tempSensor?.path &&
            cached.cpu == cpuSensor?.path &&
            cached.gpu == gpuSensor?.path &&
            cached.slowBatt == readSlowBattSysfs &&
            cached.ddr == readDdr &&
            cached.staticIncluded == staticDue
        ) {
            cached.paths
        } else {
            val list = mutableListOf("/proc/stat")
            for (p in hw.cpuPolicies) {
                list.add("${p.path}/scaling_cur_freq")
            }
            if (staticDue) list.addAll(staticPaths)
            hw.gpu.gpufreqStatusPath?.let { list.add(it) }
            hw.gpu.devfreqGovernorPath?.let { list.add(it) }
            list.addAll(gedCandidatesToRead)
            tempSensor?.let { list.add(it.path) }
            cpuSensor?.let { list.add(it.path) }
            gpuSensor?.let { list.add(it.path) }
            hw.batteryPower.currentPath?.let { list.add(it) }
            hw.batteryPower.voltagePath?.let { list.add(it) }
            if (readSlowBattSysfs) {
                hw.batteryPower.chargeFullPath?.let { list.add(it) }
                hw.batteryPower.chargeFullDesignPath?.let { list.add(it) }
                hw.batteryPower.cycleCountPath?.let { list.add(it) }
            }
            if (readDdr) {
                hw.ddr?.curFreqPath?.let { list.add(it) }
            }
            val built = list.distinct()
            readPathsCache = ReadPathsCache(
                hw, lockedGedLoadPath, tempSensor?.path, cpuSensor?.path, gpuSensor?.path,
                readSlowBattSysfs, readDdr, staticDue, built
            )
            built
        }

        setTickPhase(TickPhase.ROOT_READ)
        // v6.0.0: one compact reply from the root helper when it is available, otherwise the shared shell as before.
        val batch = readTickFiles(readPaths)
        if (batch.isEmpty()) return

        if (staticDue) {
            lastStaticReadAtMs = nowMs
            staticReadDirty = false
            for (path in staticPaths) {
                batch[path]?.let { staticFiles[path] = it }
            }
        }

        // v5.2.7: the battery binder calls now run on their own job (startBatteryRefresher), never inside the tick.
        if (readSlowBattSysfs) {
            val fullMah = hw.batteryPower.chargeFullPath?.let { batch[it] }?.let { SysfsParsers.parseCapacityMah(it) }
            val designMah = hw.batteryPower.chargeFullDesignPath?.let { batch[it] }?.let { SysfsParsers.parseCapacityMah(it) }
            val sysfsCycles = hw.batteryPower.cycleCountPath?.let { batch[it] }?.let { SysfsParsers.parseCycleCount(it) }
            batteryEstimator.updateSlowSysfs(fullMah = fullMah, designMah = designMah, cycleCount = sysfsCycles)
        }

        // 1. Foreground app & Mode decision
        setTickPhase(TickPhase.FOREGROUND)
        val fgPkg = foregroundDetector.detectForegroundPackage(nowMs)
        setTickPhase(TickPhase.COMPUTE)
        val prevFg = lastForegroundPkg
        val appChanged = fgPkg.isNotBlank() && prevFg.isNotBlank() && fgPkg != prevFg && fgPkg != appContext.packageName
        if (fgPkg.isNotBlank()) lastForegroundPkg = fgPkg

        val activeMode = when (rawCfg.modeOverride) {
            ModeOverride.FORCE_NORMAL -> GovernorMode.NORMAL
            ModeOverride.FORCE_GAME -> GovernorMode.GAME
            ModeOverride.AUTO -> if (fgPkg in rawCfg.gamePackages) GovernorMode.GAME else GovernorMode.NORMAL
        }
        // Activate next Auto-Tune trial ONLY at game session start (never mid-session).
        val pickedCfg = if (activeMode == GovernorMode.GAME && fgPkg.isNotBlank()) {
            if (!metrics.recording.value && fgPkg != lastAutoTunePrepPkg) {
                lastAutoTunePrepPkg = fgPkg
                prepareAutoTuneForSessionStart(fgPkg)
            } else {
                rawCfg
            }
        } else {
            lastAutoTunePrepPkg = ""
            rawCfg
        }
        val cfg = pickedCfg
        val effGame = resolveEffectiveGameCached(cfg, activeMode, fgPkg)
        val modeProfile = if (activeMode == GovernorMode.GAME) (effGame?.gameMode ?: cfg.gameMode) else cfg.normalMode
        val effTempThrottle = if (activeMode == GovernorMode.GAME && effGame != null) effGame.tempThrottle else cfg.tempThrottle
        val rawPowerThrottle = if (activeMode == GovernorMode.GAME && effGame != null) effGame.powerThrottle else cfg.powerThrottle
        // v12.5.0: the power limit is part of Phoenix Boost and does nothing without it.
        val effPowerThrottle = rawPowerThrottle.copy(enabled = rawPowerThrottle.enabled && cfg.phoenixBoostEnabled)
        sensorPinner.setGameActive(activeMode == GovernorMode.GAME)

        // 2. CPU loads from /proc/stat
        val currTicks = SysfsParsers.parseProcStat(batch["/proc/stat"].orEmpty())
        val clusterRawLoads = mutableMapOf<Int, Float>()
        var maxLoadSpike = 0f
        for (p in hw.cpuPolicies) {
            val load = SysfsParsers.computeClusterLoadPct(p.relatedCpus, prevCpuTicks, currTicks, cfg.cpuLoadUsesBusiestCore)
            clusterRawLoads[p.policyId] = load
            val prevLoad = prevRawClusterLoad[p.policyId] ?: load
            val id = "cpu_${p.policyId}"
            if (id !in burstPinned) {
                maxLoadSpike = maxOf(maxLoadSpike, BurstEligibility.spike(prevLoad, load, phoenixCeilDrop[id] ?: 1f))
            }
            prevRawClusterLoad[p.policyId] = load
        }
        notePeakLoads(hw, currTicks)
        val allCpuIds = allCpuIdsFor(hw.cpuPolicies)
        tickCpuIds = allCpuIds
        val rawTotalCpuLoad = SysfsParsers.computeTotalCpuLoadPct(allCpuIds, prevCpuTicks, currTicks)
        smoothedTotalCpuLoad = (smoothedTotalCpuLoad + (rawTotalCpuLoad - smoothedTotalCpuLoad) * 0.4f)
            .coerceIn(0f, 100f)
        val rawCoreLoads = SysfsParsers.computePerCoreLoadPct(allCpuIds, prevCpuTicks, currTicks)
        for ((cpuId, rawPct) in rawCoreLoads) {
            val oldPct = smoothedCoreLoad[cpuId] ?: 0f
            smoothedCoreLoad[cpuId] = (oldPct + (rawPct - oldPct) * 0.4f).coerceIn(0f, 100f)
        }
        prevCpuTicks = currTicks

        // v9.3.1 (Section 3): the GPU status/load used for the early GPU-spike decision is kept and reused
        // by the GPU scaling block later in this same tick (the status file is not parsed twice).
        val gpuSpec = hw.gpu
        val earlyGpuReady = gpuSpec.discovered && gpuSpec.oppTable.isNotEmpty()
        val rawStatusText = if (earlyGpuReady) gpuSpec.gpufreqStatusPath?.let { batch[it].orEmpty() }.orEmpty() else ""
        val statusParsed = if (earlyGpuReady) {
            SysfsParsers.parseGpufreqStatus(rawStatusText, gpuSpec.oppTable)
        } else {
            ParsedGpufreqStatus()
        }
        val (rawGpuLoad, activeLoadPath) = if (earlyGpuReady) {
            resolveGedGpuLoad(
                candidates = gedCandidatesToRead,
                batch = batch,
                statusUtilFallback = statusParsed.utilPct
            )
        } else {
            0f to "none"
        }

        // 3. Launch burst (Normal mode only) + separate GPU-only spike burst.
        val launchBurstGateAllowed = activeMode == GovernorMode.NORMAL &&
            modeProfile.launchBurstEnabled && modeProfile.launchBurstDurationMs > 0L &&
            isScreenInteractive && !isSleepSaving && launchBurstAllowed(modeProfile)
        if (launchBurstGateAllowed) {
            val spikeDetected = maxLoadSpike >= modeProfile.launchSpikeThresholdPct
            if (appChanged || spikeDetected) {
                val reason = if (appChanged) "app switch ($fgPkg)" else "load spike (+${maxLoadSpike.toInt()}%)"
                if (nowMs >= burstEndTimeMs) {
                    log(LogLevel.INFO, "Burst", "Launch burst ${modeProfile.launchBurstDurationMs}ms triggered by $reason")
                }
                burstEndTimeMs = nowMs + modeProfile.launchBurstDurationMs
            }
        } else {
            burstEndTimeMs = 0L
        }
        // GPU spike detector runs every tick so cooldown/armed state follows load and clock changes.
        val stretchGpuBaseline = stretchBaselineGpuLoadPct
        if (stretchGpuBaseline != null) {
            stretchBaselineGpuLoadPct = null
            if (earlyGpuReady) gpuSpikeDetectorState = gpuSpikeDetectorState.copy(prevLoadPct = stretchGpuBaseline)
        }
        val gpuBurstWasActive = nowMs < gpuBurstEndTimeMs
        val gpuSpikePrevLoad = gpuSpikeDetectorState.prevLoadPct
        val spikeResult = gpuSpikeDetector.step(
            gpuSpikeDetectorState,
            GpuSpikeDetector.Input(
                nowMs = nowMs,
                loadPct = if (earlyGpuReady) rawGpuLoad else null,
                freqKhz = statusParsed.freqKhz,
                gateAllowed = launchBurstGateAllowed && !arbiterState.gpuCutoff && "gpu" !in burstPinned,
                gpuBurstActive = gpuBurstWasActive
            )
        )
        gpuSpikeDetectorState = spikeResult.state
        if (spikeResult.trigger) {
            gpuBurstEndTimeMs = nowMs + modeProfile.launchBurstDurationMs
            val rise = if (gpuSpikePrevLoad >= 0f) rawGpuLoad - gpuSpikePrevLoad else 0f
            log(
                LogLevel.INFO,
                "Burst",
                "GPU burst ${modeProfile.launchBurstDurationMs}ms triggered by GPU spike (+${rise.toInt()}%, load ${rawGpuLoad.roundToInt()}%)"
            )
        }
        if (!launchBurstGateAllowed) {
            // Existing app/CPU burst expiry also ends any GPU-only burst when bursts are gated off.
            gpuBurstEndTimeMs = 0L
        }
        // v3.6.6 fast wake: a power-button wake forces max clocks for a moment, whatever the burst setting is.
        if (nowMs < wakeBoostUntilMs && burstEndTimeMs < wakeBoostUntilMs) burstEndTimeMs = wakeBoostUntilMs
        val burstActive = nowMs < burstEndTimeMs
        val gpuBurstActive = nowMs < gpuBurstEndTimeMs
        val burstRemaining = (burstEndTimeMs - nowMs).coerceAtLeast(0L)

        setTickPhase(TickPhase.POWER)
        // 5. Power & Battery State (with 3s hysteresis)
        // v3.7.0: when the root read lacks the battery nodes, read them directly (no shell, so it cannot
        // queue behind a busy root shell). Falls back to nothing if the app is not allowed to read them.
        val rawCurrentOrNull = hw.batteryPower.currentPath?.let { path ->
            batch[path]?.trim()?.toLongOrNull() ?: readSysfsDirect(path)
        }
        val rawVoltageOrNull = hw.batteryPower.voltagePath?.let { path ->
            batch[path]?.trim()?.toLongOrNull() ?: readSysfsDirect(path)
        }
        // A failed/empty read (busy root shell in games) must not count as a 0 W sample: reuse the last good
        // reading, but only briefly. A frozen value used to stay on screen (and drive the cap) indefinitely.
        val readMissing = hw.batteryPower.currentPath != null && hw.batteryPower.voltagePath != null &&
            (rawCurrentOrNull == null || rawVoltageOrNull == null) && lastGoodPowerReading != null &&
            nowMs - lastGoodPowerAtMs < STALE_POWER_REUSE_MS
        val rawCurrent = rawCurrentOrNull ?: 0L
        val rawVoltage = rawVoltageOrNull ?: 0L
        val rawReading = if (readMissing) {
            lastGoodPowerReading!!
        } else if (hw.batteryPower.currentPath != null && hw.batteryPower.voltagePath != null) {
            SysfsParsers.computePowerReading(
                rawCurrent = rawCurrent,
                rawVoltage = rawVoltage,
                unitScale = cfg.powerThrottle.unitScale,
                polarity = cfg.powerThrottle.polarity,
                bmStatus = cachedBmStatus,
                bmPlugged = cachedBmPlugged,
                learnedDischargeSign = learnedDischargeSign
            )
        } else {
            val fallbackState = when {
                cachedBmPlugged == 0 -> BatteryState.DISCHARGING
                cachedBmStatus == BatteryManager.BATTERY_STATUS_CHARGING -> BatteryState.CHARGING
                cachedBmStatus == BatteryManager.BATTERY_STATUS_FULL -> BatteryState.FULL_PLUGGED
                cachedBmPlugged > 0 -> BatteryState.CHARGING
                else -> BatteryState.UNKNOWN
            }
            PowerReading(
                signedWatts = 0f,
                dischargeWatts = 0f,
                chargeWatts = 0f,
                state = fallbackState,
                currentMa = 0f,
                voltageMv = cachedBattVoltMv
            )
        }

        if (!readMissing && rawCurrentOrNull != null && rawVoltageOrNull != null) {
            lastGoodPowerReading = rawReading
            lastGoodPowerAtMs = nowMs
        }

        // Learn AUTO_ABS sign from clear BatteryManager status vs raw current
        if (abs(rawReading.currentMa) > 150f) {
            when (cachedBmStatus) {
                BatteryManager.BATTERY_STATUS_DISCHARGING -> {
                    val vote = if (rawReading.currentMa > 0f) 1 else -1
                    dischargeSignScore = (dischargeSignScore + vote).coerceIn(-5, 5)
                }
                BatteryManager.BATTERY_STATUS_CHARGING -> {
                    val vote = if (rawReading.currentMa < 0f) 1 else -1
                    dischargeSignScore = (dischargeSignScore + vote).coerceIn(-5, 5)
                }
            }
            if (abs(dischargeSignScore) >= 3) {
                learnedDischargeSign = if (dischargeSignScore > 0) 1 else -1
            }
        }

        val rawState = rawReading.state
        if (rawState != BatteryState.UNKNOWN) {
            if (stableBatteryState == BatteryState.UNKNOWN) {
                stableBatteryState = rawState
                candidateBatteryState = rawState
                candidateBatterySinceMs = nowMs
                log(LogLevel.INFO, "Battery", "Battery state -> ${rawState.name}")
            } else if (rawState == stableBatteryState) {
                candidateBatteryState = stableBatteryState
                candidateBatterySinceMs = nowMs
            } else {
                if (candidateBatteryState != rawState) {
                    candidateBatteryState = rawState
                    candidateBatterySinceMs = nowMs
                } else if (nowMs - candidateBatterySinceMs >= 3_000L) {
                    val prevState = stableBatteryState
                    stableBatteryState = rawState
                    wattWindow.clear()
                    liveWattsEma = 0f
                    if (rawState != BatteryState.DISCHARGING) {
                        currentPowerCapPct = 100f
                    }
                    if (rawState != BatteryState.CHARGING) {
                        smoothedChargeWatts = 0f
                    }
                    log(
                        LogLevel.INFO,
                        "Battery",
                        "Battery: ${prevState.name} -> ${rawState.name} (I=${"%.0f".format(Locale.US, rawReading.currentMa)}mA, V=${"%.0f".format(Locale.US, rawReading.voltageMv)}mV)"
                    )
                }
            }
        }

        trackCurrentChanges(
            nowMs = nowMs,
            rawCurrent = rawCurrentOrNull,
            enabled = effPowerThrottle.enabled && stableBatteryState == BatteryState.DISCHARGING
        )

        // 4. Temperature & Thermal Throttle (now charging-aware via shared stableBatteryState)
        // v5.4.8: each node is read through the freshness gate. Its scale is resolved from its own values
        // (a zone that read 0 at discovery no longer locks divisor 1 for the session) and a repeated value
        // is not integrated into the filters again.
        val sysSample = tempSensor?.let { sensor ->
            thermalGate.observe(sensor.path, batch[sensor.path], sensor.divisorToCelsius, nowMs)
        }
        val cpuSample = cpuSensor?.let { sensor ->
            thermalGate.observe(sensor.path, batch[sensor.path], sensor.divisorToCelsius, nowMs)
        }
        val gpuSample = gpuSensor?.let { sensor ->
            thermalGate.observe(sensor.path, batch[sensor.path], sensor.divisorToCelsius, nowMs)
        }
        val tempC = sysSample?.tempC ?: _telemetry.value.temperatureC
        val cpuTempC = componentTempC(cpuSample)
        val gpuTempC = componentTempC(gpuSample)

        val (nextTempCpuCap, nextTempGpuCap, nextLatchedPeak) = GovernorMath.stepTempCap(
            currentTempC = tempC,
            prevLatchedPeakTempC = latchedPeakTempC,
            prevCapCpuPct = sysTempCpuCapPct,
            prevCapGpuPct = sysTempGpuCapPct,
            config = effTempThrottle,
            safetyFloorPct = MIN_CAP_PCT,
            isChargingOrPlugged = stableBatteryState.isPluggedOrCharging,
            sampleChanged = sysSample?.changed ?: true,
            sampleTicks = sampleTicks(sysSample, tickDtMs)
        )
        latchedPeakTempC = nextLatchedPeak
        sysTempCpuCapPct = nextTempCpuCap
        sysTempGpuCapPct = nextTempGpuCap
        // v5.3.1: which part is hot (CPU, GPU or the whole system) and the hard CPU/GPU safety cutoffs.
        val arb = ThermalArbiter.step(
            prev = arbiterState,
            cpuTempC = cpuTempC,
            gpuTempC = gpuTempC,
            systemTempC = tempC,
            cfg = effTempThrottle,
            safetyFloorPct = MIN_CAP_PCT,
            isChargingOrPlugged = stableBatteryState.isPluggedOrCharging,
            cpuSampleFresh = cpuSample?.fresh ?: true,
            gpuSampleFresh = gpuSample?.fresh ?: true,
            cpuSampleChanged = cpuSample?.changed ?: true,
            gpuSampleChanged = gpuSample?.changed ?: true,
            cpuSampleTicks = sampleTicks(cpuSample, tickDtMs),
            gpuSampleTicks = sampleTicks(gpuSample, tickDtMs),
            nowMs = nowMs,
            cutoffDwellMs = ThermalArbiter.DEFAULT_CUTOFF_DWELL_MS
        )
        val prevCpuCutoff = arbiterState.cpuCutoff
        val prevGpuCutoff = arbiterState.gpuCutoff
        arbiterState = arb.state
        heatZone = arb.zone
        heatPressure = arb.pressure
        currentTempCpuCapPct = minOf(sysTempCpuCapPct, arb.cpuCapPct)
        currentTempGpuCapPct = minOf(sysTempGpuCapPct, arb.gpuCapPct)
        if (arb.cpuCutoffActive != prevCpuCutoff) {
            log(
                if (arb.cpuCutoffActive) LogLevel.WARN else LogLevel.INFO,
                "ThermalCutoff",
                if (arb.cpuCutoffActive) "CPU safety cutoff reached (${"%.1f".format(Locale.US, cpuTempC)}C >= ${effTempThrottle.cpuCutoffC.roundToInt()}C): CPU forced to the safety floor."
                else "CPU cooled below the safety cutoff (${"%.1f".format(Locale.US, cpuTempC)}C): cutoff released."
            )
        }
        if (arb.gpuCutoffActive != prevGpuCutoff) {
            log(
                if (arb.gpuCutoffActive) LogLevel.WARN else LogLevel.INFO,
                "ThermalCutoff",
                if (arb.gpuCutoffActive) "GPU safety cutoff reached (${"%.1f".format(Locale.US, gpuTempC)}C >= ${effTempThrottle.gpuCutoffC.roundToInt()}C): GPU forced to the safety floor."
                else "GPU cooled below the safety cutoff (${"%.1f".format(Locale.US, gpuTempC)}C): cutoff released."
            )
        }
        if (heatZone != lastLoggedHeatZone && nowMs - lastHeatZoneLogMs >= 5_000L) {
            lastHeatZoneLogMs = nowMs
            lastLoggedHeatZone = heatZone
            if (heatZone != com.example.model.HeatZone.NONE) {
                log(
                    LogLevel.INFO,
                    "HeatZone",
                    "Hot part: ${heatZone.name} (CPU ${"%.0f".format(Locale.US, arb.cpuHeat * 100f)}%, GPU ${"%.0f".format(Locale.US, arb.gpuHeat * 100f)}%, system ${"%.0f".format(Locale.US, arb.sysHeat * 100f)}%)."
                )
            }
        }
        // Early heat prediction: a small extra cut while the temperature is climbing towards the limit.
        val predictCfg = cfg.tempThrottle
        if (effTempThrottle.enabled && predictCfg.predictEnabled) {
            val earlyCap = heatPredictor.step(
                nowMs, tempC, effTempThrottle.startTempC, effTempThrottle.fullTempC,
                predictCfg.predictLeadS, EARLY_MAX_CUT_PCT
            ).coerceAtLeast(MIN_CAP_PCT)
            currentTempCpuCapPct = minOf(currentTempCpuCapPct, earlyCap)
            currentTempGpuCapPct = minOf(currentTempGpuCapPct, earlyCap)
        } else {
            heatPredictor.reset()
        }
        val tempThrottleActive = (effTempThrottle.enabled &&
            (currentTempCpuCapPct < 99.5f || currentTempGpuCapPct < 99.5f)) ||
            arbiterState.cpuCutoff || arbiterState.gpuCutoff

        // 4b. Battery level graded from voltage.
        batteryTruth = batteryTruthModel.update(
            nowMs = nowMs,
            voltageMv = if (rawReading.voltageMv > 0f) rawReading.voltageMv else cachedBattVoltMv,
            dischargeMa = if (stableBatteryState == BatteryState.DISCHARGING) abs(rawReading.currentMa) else -abs(rawReading.currentMa),
            gaugePct = cachedBatteryPct,
            discharging = stableBatteryState == BatteryState.DISCHARGING,
            plugged = stableBatteryState.isPluggedOrCharging
        )
        batteryTruthModel.takeDirtySerialized()?.let { txt ->
            appContext.getSharedPreferences("battery_truth", 0).edit().putString("profile", txt).apply()
            // v4.5.0: progress is saved at every percent step; only log when the calibration itself changes.
            val stamp = "${batteryTruth.calChargeDone}/${batteryTruth.calDischargeDone}/${batteryTruth.calCapacityMah.roundToInt()}"
            if (stamp != lastCalLogStamp) {
                lastCalLogStamp = stamp
                log(LogLevel.INFO, "Battery", "Battery calibration saved (full-charge ${batteryTruth.fullChargeMv.roundToInt()} mV, capacity ${batteryTruth.calCapacityMah.roundToInt()} mAh).")
            }
        }
        val phoenix = phoenixPlan(cfg, hw, modeProfile, effPowerThrottle)

        // 5b. Measured watts (discharging only) for Phoenix Boost's power limit.
        val maxWin = effPowerThrottle.averagingSamples.coerceIn(2, 40)
        val avgWatts: Float
        var tickFastWatts = 0f
        if (stableBatteryState == BatteryState.DISCHARGING) {
            if (rawState == BatteryState.DISCHARGING) {
                wattWindow.addLast(rawReading.dischargeWatts)
                while (wattWindow.size > maxWin) wattWindow.removeFirst()
            }
            avgWatts = if (wattWindow.isNotEmpty()) wattWindowAverage(wattWindow.size).toFloat() else rawReading.dischargeWatts
            val fastWatts = if (wattWindow.isNotEmpty()) wattWindowAverage(3).toFloat() else avgWatts
            tickFastWatts = fastWatts
            smoothedChargeWatts = 0f
        } else {
            wattWindow.clear()
            liveWattsEma = 0f
            avgWatts = 0f
            smoothedChargeWatts = if (stableBatteryState == BatteryState.CHARGING) {
                val cw = if (rawState == BatteryState.CHARGING) rawReading.chargeWatts else smoothedChargeWatts
                if (smoothedChargeWatts <= 0f) cw else smoothedChargeWatts + (cw - smoothedChargeWatts) * 0.35f
            } else {
                0f
            }
        }
        val phoenixDrives = phoenix != null && effPowerThrottle.enabled && effPowerThrottle.limitWatts > 0f &&
            stableBatteryState == BatteryState.DISCHARGING
        if (!phoenixDrives) {
            stopPhoenixDrive()
            currentPowerCapPct = 100f
        }
        if (effPowerThrottle.enabled && effPowerThrottle.limitWatts > 0f && powerModel.calibrationBase() == null &&
            nowMs - lastNoCalibrationLogMs >= 60_000L
        ) {
            lastNoCalibrationLogMs = nowMs
            log(LogLevel.WARN, "Phoenix", "The power limit needs calibration. No watt limit is applied.")
        }
        // Set from the planner's previous ceilings.
        val powerThrottleActive = phoenixDrives && currentPowerCapPct < 99.5f

        val prevTelemetry = _telemetry.value
        val prevGpu = prevTelemetry.gpu
        val isGameMode = activeMode == GovernorMode.GAME
        powerModel.setJointLoad(
            prevTelemetry.gpu.smoothedLoadPct >= 30f && prevTelemetry.clusters.any { it.smoothedLoadPct >= 30f }
        )

        logWriteLatency(nowMs)

        val clusterCapPct = mutableMapOf<Int, Float>()
        // v5.3.1 agreement step: thermal and power both get a say (see ThermalArbiter.merge). Off = lowest cap wins, as before.
        val agreementBlend = if (effTempThrottle.agreementEnabled) effTempThrottle.agreementBlend.coerceIn(0f, 1f) else 0f
        for (p in hw.cpuPolicies) {
            // v5.4.1: the cluster holding the pinned kswapd keeps more speed under every throttle source.
            val reliefPct = if (KswapdRelief.appliesTo(p.relatedCpus)) KswapdRelief.reliefPct else 0
            val clusterThermalCap = KswapdRelief.relieve(currentTempCpuCapPct, reliefPct)
            clusterThermalCaps[p.policyId] = clusterThermalCap
            clusterCapPct[p.policyId] = ThermalArbiter.merge(clusterThermalCap, 100f, MIN_CAP_PCT, agreementBlend)
            if (reliefPct > 0 && clusterThermalCap > currentTempCpuCapPct + 0.5f && nowMs - lastKswapdReliefLogMs >= 30_000L) {
                lastKswapdReliefLogMs = nowMs
                log(
                    LogLevel.INFO, "Memory",
                    "kswapd relief on ${p.name}: thermal cap ${currentTempCpuCapPct.roundToInt()}% -> ${clusterThermalCap.roundToInt()}% ($reliefPct% of the cut removed)."
                )
            }
        }

        var effectiveCpuCapPct = ThermalArbiter.merge(currentTempCpuCapPct, 100f, MIN_CAP_PCT, agreementBlend)
        var effectiveGpuCapPct = ThermalArbiter.merge(currentTempGpuCapPct, 100f, MIN_CAP_PCT, agreementBlend)

        val latestFps = prevTelemetry.fps

        setTickPhase(TickPhase.SMART_PROFILE)
        // 5b. v2.7.0 smart app profiles (learning + ceilings/floors). Skipped entirely when disabled.
        val needTouch = cfg.smartAppProfilesEnabled || cfg.adaptiveRefreshEnabled || cfg.framePacerEnabled ||
            cfg.adaptivePollingEnabled
        interaction.setActive(needTouch, isScreenInteractive && !isSleepSaving)
        val smartOn = cfg.smartAppProfilesEnabled && isScreenInteractive && !isSleepSaving && fgPkg.isNotBlank()
        if (smartOn) {
            smartLoad.fill(-1f)
            smartRatio.fill(-1f)
            var si = 0
            for (p in hw.cpuPolicies) {
                if (si > 2) break
                val maxA = p.availableFreqsKhz.lastOrNull() ?: p.origMaxFreqKhz
                val cur = batch["${p.path}/scaling_cur_freq"]?.trim()?.toLongOrNull() ?: 0L
                if (maxA > 0L && cur > 0L) {
                    smartLoad[si] = clusterRawLoads[p.policyId] ?: 0f
                    smartRatio[si] = (cur.toFloat() / maxA.toFloat()).coerceIn(0f, 1f)
                }
                si++
            }
            val pg = prevTelemetry.gpu
            if (pg.available && pg.maxAvailableKhz > 0L) {
                val gf = if (pg.currentFreqKhz > 0L) pg.currentFreqKhz else pg.targetFreqKhz
                if (gf > 0L) {
                    smartLoad[3] = pg.loadPct
                    smartRatio[3] = (gf.toFloat() / pg.maxAvailableKhz.toFloat()).coerceIn(0f, 1f)
                }
            }
            appDemand.tick(
                nowMs = nowMs,
                pkg = fgPkg,
                isGame = isGameMode,
                mode = cfg.smartAppMode,
                cpuClusters = si.coerceAtMost(3),
                load = smartLoad,
                freqRatio = smartRatio,
                fps = latestFps,
                discharging = stableBatteryState == BatteryState.DISCHARGING,
                watts = rawReading.dischargeWatts,
                touchAtMs = interaction.lastTouchMs
            )
            appDemand.flushIfDue(nowMs)
            smartWasOn = true
        } else if (smartWasOn) {
            appDemand.release()
            smartWasOn = false
        }
        val smartApply = smartOn && !isGameMode && appDemand.outputsActive

        // 5c. v5.8.0 Adaptive Resource Orchestration (part of the opt-in efficiency governor).
        // v6.1.2: Hardware Composer priority is independent of this block and works in Normal mode too.
        // v8.1.0: default launcher core pinning.
        launcherPinner.tick(
            nowMs = nowMs,
            enabled = cfg.launcherPinEnabled,
            screenInteractive = isScreenInteractive,
            sleepSaving = isSleepSaving,
            foregroundPackage = fgPkg,
            selectedCores = cfg.launcherPinCores,
            availableCpus = allCpuIds
        )
        val launcherPinNames = if (cfg.launcherPinEnabled) launcherPinner.launcherExclusionNames() else emptySet<String>()
        val orchOn = cfg.orchestratorEnabled && powerModel.hasCalibration && isScreenInteractive && !isSleepSaving
        // v6.1.2: Hardware Composer has its own independent toggle.
        val hwcPriorityOn = cfg.hwcPriorityEnabled && isScreenInteractive && !isSleepSaving
        val sysUiPriorityOn = cfg.systemUiPriorityEnabled && isScreenInteractive && !isSleepSaving
        val launcherExclusionNames = launcherPinNames
        val orchBgScopeOn = cfg.orchBgScope == 2 || (cfg.orchBgScope == 1 && isGameMode)
        val orchBgOn = orchOn && orchBgScopeOn
        val needBgSample = orchBgOn
        if (needBgSample) {
            if (smoothedTotalCpuLoad >= BG_SCAN_MIN_CPU_PCT) {
                if (bgScanPaused) {
                    bgScanPaused = false
                    log(
                        LogLevel.INFO,
                        "Orchestrator",
                        "Background scan resumed: total CPU load ${smoothedTotalCpuLoad.roundToInt()}%."
                    )
                }
                backgroundIsolator.sample(
                    nowMs,
                    batch["/proc/stat"].orEmpty(),
                    allCpuIds.size,
                    launcherExclusionNames
                )
            } else {
                // v6.0.0: the scan walks every process of the background cpusets through root, which is expensive and
                // pointless while the device is calm: below BG_SCAN_MIN_CPU_PCT there is no contention to find. The last
                // measurement is kept (not reset) so the orchestrator's hold does not flap on every quiet tick.
                if (!bgScanPaused) {
                    bgScanPaused = true
                    log(
                        LogLevel.INFO,
                        "Orchestrator",
                        "Background scan paused: total CPU load ${smoothedTotalCpuLoad.roundToInt()}% < ${
                            BG_SCAN_MIN_CPU_PCT.roundToInt()
                        }%, nothing to contend with."
                    )
                }
                if (nowMs - lastBgSkipCountedMs >= 3_000L) {
                    lastBgSkipCountedMs = nowMs
                    profiler.onBackgroundScanSkipped()
                }
            }
        } else {
            backgroundIsolator.resetSample()
            bgScanPaused = false
        }
        // v12.0.0: throttling stops at the base clock, except in an emergency.
        // v12.13.0: past the limit the base clock is let go gradually, and earlier when the heat is climbing.
        val hold = stepFloorHold(nowMs, tempC, effTempThrottle.enabled, effTempThrottle.fullTempC, predictCfg.predictLeadS)
        val phoenixHot = hold <= 0f
        val phoenixCpu = if (phoenixHot || arbiterState.cpuCutoff) null else phoenix
        val phoenixGpu = if (phoenixHot || arbiterState.gpuCutoff) null else phoenix
        // While the planner drives, its ceilings outrank the base clock: the power limit wins.
        var driven: PhoenixCaps? = null
        fun applyPhoenixFloor() {
            if (phoenixCpu != null) {
                for ((policy, pct) in phoenixCpu.cpuCapPct) {
                    clusterCapPct[policy] = FloorHold.raise(clusterCapPct[policy] ?: effectiveCpuCapPct, minOf(pct, driven?.cpuCapPct?.get(policy) ?: pct), hold)
                }
                effectiveCpuCapPct = clusterCapPct.values.minOrNull() ?: effectiveCpuCapPct
            }
            if (phoenixGpu != null) effectiveGpuCapPct = FloorHold.raise(effectiveGpuCapPct, minOf(phoenixGpu.gpuCapPct, driven?.gpuCapPct ?: phoenixGpu.gpuCapPct), hold)
        }
        fun applyPhoenixDrive() {
            if (phoenix == null || !phoenixDrives) return
            phoenixMemory.context = "${if (isGameMode) "game " else ""}$fgPkg, CPU ${cpuTempC.roundToInt()}C"
            val plan = phoenixDrivePlan(
                nowMs, hw, modeProfile, batch, clusterRawLoads, rawGpuLoad, prevTelemetry.gpu.currentFreqKhz,
                isGameMode, effPowerThrottle.limitWatts, avgWatts,
                if (rawState == BatteryState.DISCHARGING) rawReading.dischargeWatts else 0f,
                effPowerThrottle.sustainMs, fgPkg
            ) ?: return
            driven = plan
            for (p in hw.cpuPolicies) {
                val pct = plan.cpuCapPct[p.policyId] ?: continue
                clusterCapPct[p.policyId] = minOf(clusterThermalCaps[p.policyId] ?: currentTempCpuCapPct, pct)
            }
            effectiveCpuCapPct = clusterCapPct.values.minOrNull() ?: effectiveCpuCapPct
            plan.gpuCapPct?.let { effectiveGpuCapPct = minOf(currentTempGpuCapPct, it) }
            currentPowerCapPct = (plan.cpuCapPct.values + listOfNotNull(plan.gpuCapPct)).minOrNull() ?: 100f
        }
        applyPhoenixDrive()
        applyPhoenixFloor()
        val rawOrch = if (orchOn) {
            val orchBgPct = if (orchBgScopeOn) backgroundIsolator.backgroundPct else -1f
            val orchFgPct = if (orchBgScopeOn) backgroundIsolator.foregroundPct else 0f
            OrchestratorStatus.backgroundPct.value = orchBgPct
            orchestrator.step(
                OrchestratorInput(
                    nowMs = nowMs,
                    isGame = isGameMode,
                    busiestClusterLoadPct = clusterRawLoads.values.maxOrNull() ?: 0f,
                    gpuLoadPct = prevGpu.smoothedLoadPct,
                    gpuAvailable = prevGpu.available,
                    fps = latestFps.toFloat(),
                    tempC = tempC,
                    throttleStartC = effTempThrottle.startTempC,
                    thermalEnabled = effTempThrottle.enabled,
                    powerLimitActive = powerThrottleActive,
                    backgroundPct = orchBgPct,
                    foregroundPct = orchFgPct,
                    backgroundThresholdPct = cfg.orchBgThresholdPct.toFloat()
                ),
                cfg.efficiencyMode
            )
        } else {
            orchestrator.reset()
            OrchestratorPlan()
        }
        // An Auto-Tune trial must measure only its own change: no orchestrator floors or ceilings during one.
        val tuning = isGameMode && cfg.autoTuneByPkg[fgPkg]?.let { it.enabled && !it.paused && it.pendingCandidate != null } == true
        val orch = if (tuning) {
            rawOrch.copy(cpuFloorPct = 0f, cpuCeilPct = 100f, gpuFloorPct = 0f, gpuCeilPct = 100f)
        } else rawOrch
        if (orchOn && cfg.orchPinHogs && (cfg.orchBgScope == 2 || (cfg.orchBgScope == 1 && isGameMode))) {
            if (OrchestratorStatus.clusters.value.isEmpty()) {
                OrchestratorStatus.clusters.value = hw.cpuPolicies.map { p ->
                    p.policyId to "CPU ${p.relatedCpus.sorted().joinToString(",")}"
                }
            }
            if (backgroundIsolator.sequence != lastPinSequence) {
                val artPinned = com.example.service.MemoryStore.art(appContext).mask != null
                lastPinSequence = backgroundIsolator.sequence
                val targetPolicy = hw.cpuPolicies.firstOrNull { it.policyId == cfg.orchPinPolicy }
                    ?: hw.cpuPolicies.minByOrNull { it.origMaxFreqKhz }
                hogPinner.update(
                    usage = backgroundIsolator.usage,
                    names = backgroundIsolator.names,
                    hogPct = cfg.orchHogPct.toFloat(),
                    targetCpus = targetPolicy?.relatedCpus?.sorted().orEmpty(),
                    allCpus = allCpuIds.toList(),
                    ownPid = android.os.Process.myPid(),
                    owned = { name ->
                        // ART compile cores card, Game Thread Controller and the default launcher keep the last word.
                        launcherExclusionNames.any { ForegroundPriorityLogic.commMatches(name, it) } ||
                            (artPinned && (name.startsWith("dex2oat") || name.startsWith("odrefresh"))) ||
                            cfg.gamePackages.any { it.takeLast(15) == name || it.take(15) == name }
                    },
                    // v8.1.0: while launcher pinning is on, HogPinner must never taskset the launcher.
                    protectedNames = launcherPinNames
                ).forEach { log(LogLevel.INFO, "Orchestrator", it) }
            }
        } else {
            hogPinner.releaseAll(launcherPinNames)
        }
        val littleCpus = hw.cpuPolicies.minByOrNull { it.origMaxFreqKhz }?.relatedCpus?.sorted().orEmpty()
        if (littleCpus.isNotEmpty()) {
            backgroundIsolator.apply(orch.restrictBackground, "${littleCpus.first()}-${littleCpus.last()}")
        }
        val newVerdict = if (orchOn) orch.verdict else null
        if (OrchestratorStatus.verdict.value != newVerdict) {
            OrchestratorStatus.verdict.value = newVerdict
            if (newVerdict != null) log(LogLevel.INFO, "Orchestrator", "${newVerdict.title}: ${newVerdict.action}")
        }

        // 5d. v9.1.0/v9.2.0 HWC/background-user priority runs on its own job and
        // dedicated root shell so shell scans never stall the control loop.
        val bgDemoteOn = cfg.bgUserDemoteEnabled && isScreenInteractive && !isSleepSaving
        val priorityWanted = hwcPriorityOn || bgDemoteOn || sysUiPriorityOn
        if (priorityWanted && priorityJob?.isActive != true) {
            val pNow = nowMs
            val pCfg = cfg
            val pFg = fgPkg
            val pHwcOn = hwcPriorityOn
            val pBgOn = bgDemoteOn
            val pSysUiOn = sysUiPriorityOn
            val pScreen = isScreenInteractive
            val pSleep = isSleepSaving
            val pPackages = if (pBgOn) AppControlStore.priorityPackages(appContext) else emptySet()
            priorityJob = engineScope.launch(Dispatchers.Default) {
                try {
                    foregroundPriority.tick(
                        nowMs = pNow,
                        hwcEnabled = pHwcOn,
                        bgEnabled = pBgOn,
                        screenInteractive = pScreen,
                        sleepSaving = pSleep,
                        fgPkg = pFg,
                        hwcNice = pCfg.hwcPriorityNice,
                        bgNice = pCfg.bgUserDemoteNice,
                        ownPid = android.os.Process.myPid(),
                        priorityPackages = pPackages,
                        gamePackages = pCfg.gamePackages,
                        sysUiEnabled = pSysUiOn,
                        sysUiNice = pCfg.systemUiPriorityNice
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // a failed priority scan must never reach the control loop
                }
            }
        }

        setTickPhase(TickPhase.CPU_WRITE)
        // 6. CPU cluster target selection & write-on-change (min = max)
        val clusterLiveList = mutableListOf<ClusterLiveState>()
        var pmClusterIdx = 0
        // 9.3.1 build fix: local function = its own JVM method (runControlTick passed the 64 KB per-method limit).
        suspend fun applyCpuClusterTargets() {
            for (p in hw.cpuPolicies) {
                val rawLoad = clusterRawLoads[p.policyId] ?: 0f
                val prevSmoothed = smoothedClusterLoad[p.policyId] ?: rawLoad
                val smoothed = GovernorMath.stepSmoothedLoad(
                    previousSmoothed = prevSmoothed,
                    rawLoadPct = rawLoad,
                    headroomPct = modeProfile.headroomPct,
                    rampUpSpeed = modeProfile.rampUpSpeed,
                    rampDownSpeed = modeProfile.rampDownSpeed
                )
                smoothedClusterLoad[p.policyId] = smoothed

                val range = modeProfile.cpuRangesKhz[p.policyId]
                val minAvailable = p.availableFreqsKhz.firstOrNull() ?: p.origMinFreqKhz
                val maxAvailable = p.availableFreqsKhz.lastOrNull() ?: p.origMaxFreqKhz
                val allowedMin = (range?.minKhz ?: minAvailable).coerceIn(minAvailable, maxAvailable)
                val allowedMax = (range?.maxKhz ?: maxAvailable).coerceIn(allowedMin, maxAvailable)
                val baseCapPct = clusterCapPct[p.policyId] ?: effectiveCpuCapPct
                var smartMin = allowedMin
                var smartCapPct = baseCapPct
                if (smartApply && allowedMax > allowedMin) {
                    val ci = hw.cpuPolicies.indexOf(p)
                    if (ci in 0..2) {
                        val cw = appDemand.ceilWork[ci]
                        if (cw < 99.5f) {
                            val cf = cw / 100f * maxAvailable
                            if (cf < allowedMax) {
                                val span = (allowedMax - allowedMin).toFloat()
                                smartCapPct = minOf(baseCapPct, ((cf - allowedMin) / span * 100f).coerceIn(0f, 100f))
                            }
                        }
                        val fw = appDemand.floorWork[ci]
                        if (fw > 0f && baseCapPct >= 99.5f && rawLoad >= 10f) {
                            val ff = (fw / 100f * maxAvailable).toLong()
                            if (ff > allowedMin) smartMin = ff.coerceIn(allowedMin, allowedMax)
                        }
                    }
                }

                // Orchestrator: only when no thermal/power cap is already cutting this cluster.
                if (baseCapPct >= 99.5f && allowedMax > allowedMin) {
                    smartCapPct = minOf(smartCapPct, orch.cpuCeilPct)
                    if (orch.cpuFloorPct > 0f && rawLoad >= 60f) {
                        val of = allowedMin + ((allowedMax - allowedMin) * (orch.cpuFloorPct / 100f)).toLong()
                        smartMin = maxOf(smartMin, of)
                        smartCapPct = baseCapPct
                    }
                }

                // v12.4.5: app profiles and the orchestrator may not cut under Phoenix's base clock.
                // v12.12.0: while Phoenix holds a watt limit it alone sets the ceilings, so spare budget can be used.
                smartCapPct = if (driven != null) baseCapPct else PhoenixBoost.protectCap(
                    smartCapPct, baseCapPct, phoenixCpu?.cpuCapPct?.get(p.policyId), null
                )

                // v5.4.8: never ask below a floor the kernel has already enforced (see DeviceProfile.FloorBook).
                smartMin = floorBook.effectiveMin(p.policyId, smartMin, nowMs).coerceIn(allowedMin, allowedMax)

                val (stdTargetFreq, cappedMax) = GovernorMath.selectFrequency(
                    availableFreqsKhz = p.availableFreqsKhz,
                    allowedMinKhz = smartMin,
                    allowedMaxKhz = allowedMax,
                    capPct = smartCapPct,
                    loadPct = smoothed,
                    forceMaxDuringBurst = burstActive && "cpu_${p.policyId}" !in burstPinned
                )
                val preActualFreq = batch["${p.path}/scaling_cur_freq"]?.toLongOrNull() ?: stdTargetFreq
                val targetFreq = stdTargetFreq

                // v6.0.0: the governor and the limits are read rarely (see staticDue above); a value that was written during
                // this tick is re-read within STATIC_READ_MIN_GAP_MS, so the checks below stay truthful without a read every tick.
                val liveGov = staticFiles["${p.path}/scaling_governor"]?.trim().orEmpty().ifBlank { "powersave" }
                var effectiveGov = liveGov
                val prevWritten = lastWrittenCpuFreq[p.policyId]
                val liveMin = staticFiles["${p.path}/scaling_min_freq"]?.trim()?.toLongOrNull()
                val liveMax = staticFiles["${p.path}/scaling_max_freq"]?.trim()?.toLongOrNull()
                val pinState = policyPinState.getOrPut(p.policyId) { PolicyPinState() }
                val cpuGovChoice = cfg.cpuBaseGovernor
                val specificCpuGovernor = BaseGovernorPolicy.isSpecific(cpuGovChoice)
                var justSwitchedToPerf = false

                if (pinState.maxOnly && pinState.minWorksInPerformance == null && staticDue) {
                    val checkTarget = pinState.pendingPerfMinCheckTargetKhz
                    if (checkTarget != null && nowMs - pinState.pendingPerfMinCheckAtMs >= 140L) {
                        pinState.pendingPerfMinCheckTargetKhz = null
                        if (liveMin == checkTarget) {
                            pinState.minWorksInPerformance = true
                            log(
                                LogLevel.INFO,
                                "CpuPin",
                                "policy${p.policyId}: min sticks under performance governor; pinning min=max."
                            )
                        } else {
                            pinState.minWorksInPerformance = false
                            log(
                                LogLevel.WARN,
                                "CpuPin",
                                "policy${p.policyId}: min still reverted under performance; pinning max only."
                            )
                        }
                    }
                }

                // v6.0.0: the limits below are cached; the revert detection must count real observations, so it only
                // runs on ticks that actually re-read them (otherwise one stale value could count three times).
                if (staticDue && !pinState.maxOnly && !pinState.perfUnavailable && prevWritten != null) {
                    if (liveMax == prevWritten && liveMin != null && liveMin != prevWritten) {
                        // v5.4.8: the kernel kept a higher min than we wrote. After a few consistent
                        // refusals this is a real floor, not a governor switch.
                        if (liveMin > prevWritten && floorBook.noteClamped(p.policyId, liveMin, nowMs)) {
                            log(
                                LogLevel.INFO,
                                "CpuPin",
                                "policy${p.policyId}: kernel floor ${liveMin / 1000} MHz learned; requests below it are raised."
                            )
                        }
                        pinState.minRevertCount += 1
                        if (pinState.minRevertCount >= 3) {
                            if (specificCpuGovernor) {
                                // v9.3.1 (Section 7): explicit base governor is kept; the kernel ignores scaling_min_freq,
                                // so write max only from now on and warn the UI.
                                pinState.maxOnly = true
                                pinState.minWorksInPerformance = false
                                pinState.minRevertCount = 0
                                pinState.perfStickFailCount = 0
                                val isPowersave = cpuGovChoice.trim().lowercase() == "powersave"
                                cpuGovernorWarning = if (isPowersave) {
                                    BaseGovernorPolicy.WARN_CPU_POWERSAVE_SLOW
                                } else {
                                    BaseGovernorPolicy.WARN_CPU_MIN_IGNORED
                                }
                                cpuGovernorResolved = "specific: ${cpuGovChoice.trim().lowercase()} (max only)"
                                log(
                                    LogLevel.WARN,
                                    "CpuPin",
                                    "policy${p.policyId}: kernel ignores scaling_min_freq under '${cpuGovChoice.trim().lowercase()}'; writing max only." +
                                        if (isPowersave) " CPU stays slow under powersave." else ""
                                )
                            } else {
                                val availGovsRaw = rootShell.readFile("${p.path}/scaling_available_governors").orEmpty()
                                val availGovs = availGovsRaw.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
                                val perfAllowed = "performance" in availGovs
                                val switched = perfAllowed && safeWriteCpuControlSync("${p.path}/scaling_governor", "performance")
                                if (switched) {
                                    pinState.maxOnly = true
                                    pinState.minRevertCount = 0
                                    pinState.perfStickFailCount = 0
                                    effectiveGov = "performance"
                                    justSwitchedToPerf = true
                                    storage.setPerformancePinPolicy(p.policyId, true)
                                    log(
                                        LogLevel.INFO,
                                        "CpuPin",
                                        "policy${p.policyId}: kernel ignores scaling_min_freq; switching to max-only pinning with performance governor."
                                    )
                                } else {
                                    pinState.maxOnly = false
                                    pinState.minRevertCount = 0
                                    pinState.perfUnavailable = true
                                    storage.setPerformancePinPolicy(p.policyId, false)
                                    if (liveGov != "powersave") {
                                        failedWriteCooldownUntil.remove("${p.path}/scaling_governor")
                                        if (safeWriteCpuControlSync("${p.path}/scaling_governor", "powersave")) {
                                            effectiveGov = "powersave"
                                        }
                                    }
                                    log(
                                        LogLevel.WARN,
                                        "CpuPin",
                                        "performance governor unavailable; back to min/max pinning."
                                    )
                                }
                            }
                        }
                    } else {
                        pinState.minRevertCount = 0
                        // A lower min was accepted: any learned floor above it was only a temporary clamp.
                        if (liveMin != null && floorBook.noteAccepted(p.policyId, liveMin)) {
                            log(
                                LogLevel.INFO,
                                "CpuPin",
                                "policy${p.policyId}: lower min accepted again; learned floor cleared."
                            )
                        }
                    }
                }

                val desiredGov = if (specificCpuGovernor) {
                    cpuGovChoice.trim().lowercase()
                } else if (pinState.maxOnly) {
                    "performance"
                } else {
                    "powersave"
                }
                if (effectiveGov != desiredGov) {
                    val govPath = "${p.path}/scaling_governor"
                    val canTryGov = shouldAttemptWrite(govPath, nowMs)
                    if (canTryGov) {
                        val govOk = safeWriteCpuControlSync(govPath, desiredGov)
                        if (govOk) {
                            effectiveGov = desiredGov
                            if (specificCpuGovernor) {
                                if (desiredGov == "powersave") {
                                    val hadWarn = cpuGovernorWarning == BaseGovernorPolicy.WARN_CPU_POWERSAVE_SLOW
                                    cpuGovernorWarning = BaseGovernorPolicy.WARN_CPU_POWERSAVE_SLOW
                                    if (!hadWarn) {
                                        log(LogLevel.WARN, "CpuPin", "policy${p.policyId}: powersave keeps the CPU slow; frequency control cannot raise it.")
                                    }
                                } else if (cpuGovernorWarning == BaseGovernorPolicy.WARN_CPU_WRITE_FAILED) {
                                    cpuGovernorWarning = ""
                                }
                                cpuGovernorResolved = "specific: $desiredGov"
                            }
                        } else if (!specificCpuGovernor && pinState.maxOnly) {
                            pinState.maxOnly = false
                            pinState.minRevertCount = 0
                            pinState.perfUnavailable = true
                            storage.setPerformancePinPolicy(p.policyId, false)
                            failedWriteCooldownUntil.remove(govPath)
                            if (safeWriteCpuControlSync(govPath, "powersave")) {
                                effectiveGov = "powersave"
                            }
                            log(
                                LogLevel.WARN,
                                "CpuPin",
                                "performance governor unavailable; back to min/max pinning."
                            )
                        } else if (specificCpuGovernor) {
                            // v9.3.1 (Section 7): keep the choice, show it in UI and retry after 750 ms.
                            cpuGovernorWarning = BaseGovernorPolicy.WARN_CPU_WRITE_FAILED
                            cpuGovernorResolved = "pending: $desiredGov"
                        }
                    } else if (specificCpuGovernor) {
                        cpuGovernorWarning = BaseGovernorPolicy.WARN_CPU_WRITE_FAILED
                        cpuGovernorResolved = "pending: $desiredGov"
                    }
                }

                val cpuPinKey = cpuPinQueueKey(p.path)
                val cpuWriteBusy = controlCpuWriter.isPendingOrInFlight(cpuPinKey)
                val writeMaxOnly = pinState.maxOnly && pinState.minWorksInPerformance == false
                // v6.0.0: a drift can only be judged on a tick that actually re-read the limits; on the cached ticks the
                // old values would trigger blind re-asserts (and reset the fail counters between real observations).
                val drifted = staticDue && !cpuWriteBusy && prevWritten != null && prevWritten == targetFreq &&
                    if (writeMaxOnly) {
                        liveMax != null && liveMax != targetFreq
                    } else {
                        (liveMin != null && liveMin != targetFreq) || (liveMax != null && liveMax != targetFreq)
                    }
                val reassertDue = drifted && nowMs - (lastReassertMs[p.policyId] ?: 0L) >= 400L
                if (!specificCpuGovernor && pinState.maxOnly && pinState.minWorksInPerformance != null && prevWritten != null && prevWritten == targetFreq) {
                    if (reassertDue) {
                        pinState.perfStickFailCount += 1
                        if (pinState.perfStickFailCount >= 3) {
                            storage.setPerformancePinPolicy(p.policyId, false)
                            pinState.maxOnly = false
                            pinState.minWorksInPerformance = null
                            pinState.minRevertCount = 0
                            pinState.perfStickFailCount = 0
                            pinState.pendingPerfMinCheckTargetKhz = null
                            failedWriteCooldownUntil.remove("${p.path}/scaling_governor")
                            if (safeWriteCpuControlSync("${p.path}/scaling_governor", "powersave")) {
                                effectiveGov = "powersave"
                            }
                            log(
                                LogLevel.WARN,
                                "CpuPin",
                                "policy${p.policyId}: pinned min=max stopped sticking; cleared saved performance flag and re-detecting."
                            )
                        }
                    } else if (staticDue && !drifted) {
                        pinState.perfStickFailCount = 0
                    }
                }
                if (targetFreq > 0L && (targetFreq != prevWritten || reassertDue || justSwitchedToPerf)) {
                    if (reassertDue) {
                        lastReassertMs[p.policyId] = nowMs
                        // The kernel/system overriding the limits now and then is normal and is fixed on the spot, so it is
                        // only counted here and summarised once a minute (keeps the log, and the 400-line buffer, free for real events).
                        val n = (driftCount[p.policyId] ?: 0) + 1
                        driftCount[p.policyId] = n
                        driftTotal[p.policyId] = (driftTotal[p.policyId] ?: 0) + 1
                        if (nowMs - (lastDriftLogMs[p.policyId] ?: 0L) >= 60_000L) {
                            lastDriftLogMs[p.policyId] = nowMs
                            driftCount[p.policyId] = 0
                            log(LogLevel.INFO, "CpuDrift", "policy${p.policyId}: kernel changed the limits $n time(s) since the last note; each one was re-asserted (normal). Last: wanted ${targetFreq / 1000} MHz, kernel had min=${liveMin?.div(1000)} max=${liveMax?.div(1000)} MHz.")
                        }
                    }
                    val maxPath = "${p.path}/scaling_max_freq"
                    val minPath = "${p.path}/scaling_min_freq"
                    val freqStr = targetFreq.toString()
                    val writes = if (pinState.maxOnly && pinState.minWorksInPerformance == false) {
                        listOf(maxPath to freqStr)
                    } else {
                        val raising = if (reassertDue) (liveMax == null || targetFreq >= liveMax) else (prevWritten == null || targetFreq >= prevWritten)
                        if (raising) listOf(maxPath to freqStr, minPath to freqStr) else listOf(minPath to freqStr, maxPath to freqStr)
                    }
                    if (writes.all { shouldAttemptWrite(it.first, nowMs) }) {
                        val policyId = p.policyId
                        val maxOnlyCheck = pinState.maxOnly && pinState.minWorksInPerformance == null
                        val submitted = controlCpuWriter.submit(cpuPinKey, writes) { outcome ->
                            val lane = if (outcome.usedFallback) WriteLane.FALLBACK_SHELL else WriteLane.CONTROL_CPU
                            recordWriteLatency(outcome.writes.first().first, outcome.elapsedMs, lane)
                            if (!outcome.succeeded) {
                                val failNow = System.currentTimeMillis()
                                for (fp in outcome.failedPaths) {
                                    failedWriteCooldownUntil[fp] = failNow + WriteRetryPolicy.retryDelayMs(fp)
                                }
                                lastWrittenCpuFreq.remove(policyId, targetFreq)
                                val logKey = outcome.failedPaths.firstOrNull() ?: "cpu_$policyId"
                                if (failureLogThrottle.shouldLog(logKey, failNow)) {
                                    log(
                                        LogLevel.ERROR,
                                        "SysfsWrite",
                                        "ControlCpu write failed [${outcome.failedPaths.joinToString()} <- $freqStr]: ${outcome.errorSummary}"
                                    )
                                }
                            } else {
                                outcome.writes.forEach { failureLogThrottle.clear(it.first) }
                            }
                        }
                        if (submitted != null) {
                            lastWrittenCpuFreq[policyId] = targetFreq
                            // v6.0.0: the files just written will change; re-read them on the next due static read.
                            staticReadDirty = true
                            if (maxOnlyCheck) {
                                pinState.pendingPerfMinCheckTargetKhz = targetFreq
                                pinState.pendingPerfMinCheckAtMs = nowMs
                            }
                        }
                    }
                }

                val actualFreq = preActualFreq
                if (pmClusterIdx < PowerModel.MAX_CLUSTERS) {
                    pmClusterPolicyIds[pmClusterIdx] = p.policyId
                    pmClusterFreqMhz[pmClusterIdx] = (actualFreq / 1000L).toInt()
                    pmClusterUtilPct[pmClusterIdx] = rawLoad
                    pmClusterCoreCounts[pmClusterIdx] = p.relatedCpus.size.coerceAtLeast(1)
                    pmClusterIdx++
                }
                clusterLiveList.add(
                    ClusterLiveState(
                        policyId = p.policyId,
                        name = p.name,
                        relatedCpus = p.relatedCpus,
                        loadPct = rawLoad,
                        smoothedLoadPct = smoothed,
                        targetFreqKhz = targetFreq,
                        actualFreqKhz = actualFreq,
                        governor = effectiveGov,
                        allowedMinKhz = allowedMin,
                        allowedMaxKhz = allowedMax,
                        cappedMaxKhz = cappedMax,
                        minAvailableKhz = minAvailable,
                        maxAvailableKhz = maxAvailable
                    )
                )
            }
        }
        applyCpuClusterTargets()

        setTickPhase(TickPhase.GPU_WRITE)
        // 7. GPU scaling solely via sorted OPP positions -> real oppIndex pinned to /proc/gpufreqv2/fix_target_opp_index
        var gpuLiveState = GpuLiveState(
            available = gpuSpec.discovered,
            devfreqNodePath = gpuSpec.devfreqNodePath.orEmpty(),
            devfreqGovernor = gpuActiveGovernor ?: gpuSpec.devfreqGovernor.orEmpty(),
            availableGovernors = gpuSpec.availableGovernors
        )
        // 9.3.1 build fix: local function = its own JVM method (runControlTick passed the 64 KB per-method limit).
        suspend fun applyGpuScaling() {
            if (earlyGpuReady) {
                val gpuForceMax = (burstActive || gpuBurstActive) && "gpu" !in burstPinned
                smoothedGpuLoad = GovernorMath.stepSmoothedLoad(
                    previousSmoothed = smoothedGpuLoad,
                    rawLoadPct = rawGpuLoad,
                    headroomPct = modeProfile.gpuHeadroomPct,
                    rampUpSpeed = modeProfile.gpuRampUpSpeed,
                    rampDownSpeed = modeProfile.gpuRampDownSpeed
                )

                val gMinAvail = gpuSpec.oppTable.first().freqKhz
                val gMaxAvail = gpuSpec.oppTable.last().freqKhz
                val gRange = modeProfile.gpuRangeKhz
                val gAllowedMin = (gRange?.minKhz ?: gMinAvail).coerceIn(gMinAvail, gMaxAvail)
                val gAllowedMax = (gRange?.maxKhz ?: gMaxAvail).coerceIn(gAllowedMin, gMaxAvail)

                var gSmartMin = gAllowedMin
                var gSmartCap = effectiveGpuCapPct
                if (smartApply && gAllowedMax > gAllowedMin) {
                    val cw = appDemand.ceilWork[3]
                    if (cw < 99.5f) {
                        val cf = cw / 100f * gMaxAvail
                        if (cf < gAllowedMax) {
                            val span = (gAllowedMax - gAllowedMin).toFloat()
                            gSmartCap = minOf(effectiveGpuCapPct, ((cf - gAllowedMin) / span * 100f).coerceIn(0f, 100f))
                        }
                    }
                    val fw = appDemand.floorWork[3]
                    if (fw > 0f && effectiveGpuCapPct >= 99.5f && smoothedGpuLoad >= 10f) {
                        val ff = (fw / 100f * gMaxAvail).toLong()
                        if (ff > gAllowedMin) gSmartMin = ff.coerceIn(gAllowedMin, gAllowedMax)
                    }
                }
                if (effectiveGpuCapPct >= 99.5f && gAllowedMax > gAllowedMin) {
                    gSmartCap = minOf(gSmartCap, orch.gpuCeilPct)
                    if (orch.gpuFloorPct > 0f) {
                        val of = gAllowedMin + ((gAllowedMax - gAllowedMin) * (orch.gpuFloorPct / 100f)).toLong()
                        gSmartMin = maxOf(gSmartMin, of)
                        gSmartCap = effectiveGpuCapPct
                    }
                }
                gSmartCap = if (driven != null) effectiveGpuCapPct
                else PhoenixBoost.protectCap(gSmartCap, effectiveGpuCapPct, phoenixGpu?.gpuCapPct, null)
                val selection = GovernorMath.selectGpuOppPosition(
                    sortedOpps = gpuSpec.oppTable,
                    allowedMinKhz = gSmartMin,
                    allowedMaxKhz = gAllowedMax,
                    capPct = gSmartCap,
                    loadPct = smoothedGpuLoad,
                    forceMaxDuringBurst = gpuForceMax
                )
                // v9.3.1 (Section 6): GPU devfreq base governor (auto/per-choice, verification, fallback).
                val activeTestCandidate = if (gpuStabilityState.testing) {
                    gpuStabilityState.candidates.getOrNull(gpuStabilityState.candidateIndex)
                } else null
                val gpuGovPath = gpuSpec.devfreqGovernorPath
                if (gpuGovPath != null && gpuSpec.availableGovernors.isNotEmpty()) {
                    if (gpuOriginalGovernor.isNullOrBlank()) {
                        gpuOriginalGovernor = hw.gpu.devfreqGovernor?.trim()?.takeIf { it.isNotEmpty() }
                            ?: batch[gpuGovPath]?.trim()?.takeIf { it.isNotEmpty() }
                    }
                    val liveGpuGov = batch[gpuGovPath]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    if (gpuActiveGovernor.isNullOrBlank()) {
                        gpuActiveGovernor = liveGpuGov ?: gpuOriginalGovernor
                    } else if (!isSleepSaving && liveGpuGov != null &&
                        !controlGpuWriter.isPendingOrInFlight("gpu_gov") &&
                        nowMs - lastGpuGovWriteMs >= 600L && liveGpuGov != gpuActiveGovernor
                    ) {
                        // External change (init script/system daemon): refresh what is live so the desired
                        // base governor is re-asserted below, and capture the very first live value as original.
                        gpuActiveGovernor = liveGpuGov
                        if (gpuOriginalGovernor.isNullOrBlank()) gpuOriginalGovernor = liveGpuGov
                    }
                    val desiredGov = desiredGpuGovernor(cfg, gpuSpec, activeTestCandidate)
                    if (!isSleepSaving && desiredGov != null && desiredGov != gpuActiveGovernor &&
                        !controlGpuWriter.isPendingOrInFlight("gpu_gov") && shouldAttemptWrite(gpuGovPath, nowMs)
                    ) {
                        submitGpuGovernorWrite(gpuSpec, desiredGov, nowMs, "base")
                    }
                    if (!gpuStabilityState.testing) {
                        stepGpuGovernorVerification(gpuSpec, cfg, nowMs, statusParsed)
                    }
                }

                if (selection != null) {
                    val chosenPos = selection.targetPos
                    val chosenOpp = gpuSpec.oppTable[chosenPos]
                    val targetOppIdx = chosenOpp.oppIndex
                    val targetFreqKhz = chosenOpp.freqKhz

                    if (targetOppIdx != lastWrittenGpuOppIndex.get()) {
                        val fixPath = gpuSpec.gpufreqFixOppPath
                        if (fixPath != null && shouldAttemptWrite(fixPath, nowMs)) {
                            val writeNow = System.currentTimeMillis()
                            val submitted = controlGpuWriter.submit(fixPath, listOf(fixPath to GpuNodes.pinValue(fixPath, chosenOpp))) { outcome ->
                                val lane = if (outcome.usedFallback) WriteLane.FALLBACK_SHELL else WriteLane.CONTROL_GPU
                                recordWriteLatency(fixPath, outcome.elapsedMs, lane)
                                if (outcome.succeeded) {
                                    lastWrittenGpuOppIndex.set(targetOppIdx)
                                    gpuOverrideVerifier.markWrite(targetOppIdx, System.currentTimeMillis())
                                    failureLogThrottle.clear(fixPath)
                                } else {
                                    val failNow = System.currentTimeMillis()
                                    failedWriteCooldownUntil[fixPath] = failNow + WriteRetryPolicy.retryDelayMs(fixPath)
                                    lastWrittenGpuOppIndex.compareAndSet(targetOppIdx, null)
                                    gpuOverrideVerifier.markWriteFailed(targetOppIdx)
                                    if (failureLogThrottle.shouldLog(fixPath, failNow)) {
                                        log(
                                            LogLevel.ERROR,
                                            "GpuOpp",
                                            "Pin OPP idx=$targetOppIdx (pos=$chosenPos/${gpuSpec.oppTable.lastIndex}, " +
                                                "${targetFreqKhz} kHz / ${targetFreqKhz / 1000} MHz) -> FAILED (${outcome.errorSummary})"
                                        )
                                    }
                                }
                            }
                            if (submitted != null) {
                                lastWrittenGpuOppIndex.set(targetOppIdx)
                                gpuOverrideVerifier.markWrite(targetOppIdx, writeNow)
                            }
                        }
                    }

                    // v9.3.1 (Section 4): verify kernel did not override our OPP; bounded rewrites/backoff.
                    val expectedFreq = gpuSpec.oppTable.firstOrNull { it.oppIndex == lastWrittenGpuOppIndex.get() }?.freqKhz ?: 0L
                    val overridesBefore = gpuOverrideVerifier.state.totalOverrides
                    // While the fix-OPP node is missing or still in write cooldown, no rewrite can be issued;
                    // tell the verifier not to count a mismatch/rewrite that the engine would silently drop.
                    val gFixPath = gpuSpec.gpufreqFixOppPath
                    val fixWriteBlocked = gFixPath == null || !shouldAttemptWrite(gFixPath, nowMs)
                    val vStep = gpuOverrideVerifier.step(
                        nowMs = nowMs,
                        writtenIndex = lastWrittenGpuOppIndex.get(),
                        liveIndex = statusParsed.oppIndex,
                        expectedFreqKhz = expectedFreq,
                        liveFreqKhz = statusParsed.freqKhz ?: 0L,
                        fastOwned = fixWriteBlocked,
                        sleepSaving = isSleepSaving,
                        running = true
                    )
                    val newOverrides = (vStep.state.totalOverrides - overridesBefore).toInt()
                    if (newOverrides > 0) {
                        gpuStabilityOverridesSinceTick += newOverrides
                        repeat(newOverrides) { gpuOverrideTimes.addLast(nowMs) }
                    }
                    if (vStep.rewriteIndex != null && gFixPath != null && shouldAttemptWrite(gFixPath, nowMs)) {
                        val rewriteIdx = vStep.rewriteIndex
                        val rewriteOpp = gpuSpec.oppTable.firstOrNull { it.oppIndex == rewriteIdx }
                        val submitted = if (rewriteOpp == null) null else controlGpuWriter.submit(gFixPath, listOf(gFixPath to GpuNodes.pinValue(gFixPath, rewriteOpp))) { outcome ->
                            val lane = if (outcome.usedFallback) WriteLane.FALLBACK_SHELL else WriteLane.CONTROL_GPU
                            recordWriteLatency(gFixPath, outcome.elapsedMs, lane)
                            if (outcome.succeeded) {
                                lastWrittenGpuOppIndex.set(rewriteIdx)
                            } else {
                                val failNow = System.currentTimeMillis()
                                failedWriteCooldownUntil[gFixPath] = failNow + WriteRetryPolicy.retryDelayMs(gFixPath)
                                lastWrittenGpuOppIndex.compareAndSet(rewriteIdx, null)
                                if (failureLogThrottle.shouldLog(gFixPath, failNow)) {
                                    log(LogLevel.ERROR, "GpuOpp", "GPU override rewrite idx=$rewriteIdx -> FAILED (${outcome.errorSummary})")
                                }
                            }
                        }
                        if (submitted != null) lastWrittenGpuOppIndex.set(rewriteIdx)
                    }
                    if (vStep.enteredBackoff) {
                        log(
                            LogLevel.WARN,
                            "GpuDrift",
                            "GPU OPP override did not stick after ${GpuOverrideVerifier.MAX_FAILED_REWRITES} rewrites; backing off ${GpuOverrideVerifier.BACKOFF_MS / 1000}s."
                        )
                    }
                    if (vStep.summaryOverrideCount > 0) {
                        log(
                            LogLevel.INFO,
                            "GpuDrift",
                            "kernel overrode the GPU OPP ${vStep.summaryOverrideCount} time(s) since the last note; each one was re-asserted."
                        )
                    }

                    gpuLiveState = GpuLiveState(
                        available = true,
                        loadPct = rawGpuLoad,
                        smoothedLoadPct = smoothedGpuLoad,
                        loadSourcePath = activeLoadPath,
                        targetSortedPos = chosenPos,
                        targetOppIndex = targetOppIdx,
                        targetFreqKhz = targetFreqKhz,
                        currentOppIndex = statusParsed.oppIndex ?: -1,
                        currentFreqKhz = statusParsed.freqKhz ?: 0L,
                        rawGpufreqStatus = rawStatusText,
                        allowedMinPos = selection.allowedMinPos,
                        allowedMaxPos = selection.allowedMaxPos,
                        cappedMaxPos = selection.cappedMaxPos,
                        allowedMinKhz = gpuSpec.oppTable[selection.allowedMinPos].freqKhz,
                        allowedMaxKhz = gpuSpec.oppTable[selection.allowedMaxPos].freqKhz,
                        cappedMaxKhz = selection.cappedMaxKhz,
                        minAvailableKhz = gMinAvail,
                        maxAvailableKhz = gMaxAvail,
                        devfreqNodePath = gpuSpec.devfreqNodePath.orEmpty(),
                        devfreqGovernor = gpuActiveGovernor ?: gpuSpec.devfreqGovernor.orEmpty(),
                        availableGovernors = gpuSpec.availableGovernors,
                        overridesTotal = gpuOverrideVerifier.state.totalOverrides,
                        lastWrittenOppIndex = lastWrittenGpuOppIndex.get() ?: -1
                    )
                } else {
                    gpuLiveState = gpuLiveState.copy(
                        available = true,
                        loadPct = rawGpuLoad,
                        smoothedLoadPct = smoothedGpuLoad,
                        loadSourcePath = activeLoadPath,
                        currentOppIndex = statusParsed.oppIndex ?: -1,
                        currentFreqKhz = statusParsed.freqKhz ?: 0L,
                        rawGpufreqStatus = rawStatusText,
                        minAvailableKhz = gMinAvail,
                        maxAvailableKhz = gMaxAvail,
                        devfreqNodePath = gpuSpec.devfreqNodePath.orEmpty(),
                        devfreqGovernor = gpuActiveGovernor ?: gpuSpec.devfreqGovernor.orEmpty(),
                        availableGovernors = gpuSpec.availableGovernors,
                        overridesTotal = gpuOverrideVerifier.state.totalOverrides,
                        lastWrittenOppIndex = lastWrittenGpuOppIndex.get() ?: -1
                    )
                }
            }
        }
        applyGpuScaling()

        // v9.3.1 (Section 6): Auto-GPU stability test (only Auto, max once per boot, keyed by kernel release).
        if (earlyGpuReady) {
            stepGpuStabilityTest(
                gpuSpec = gpuSpec,
                cfg = cfg,
                nowMs = nowMs,
                gpuLoadPct = rawGpuLoad,
                thermalCapped = tempThrottleActive || arbiterState.gpuCutoff || currentTempGpuCapPct < 99.5f,
                powerCapped = powerThrottleActive
            )
        }

        powerModel.setControlNeedsSamples(cfg.orchestratorEnabled && powerModel.hasCalibration)
        powerModel.submitTick(
            timestampMs = nowMs,
            watts = if (stableBatteryState == BatteryState.DISCHARGING) rawReading.dischargeWatts else 0f,
            isCharging = stableBatteryState.isPluggedOrCharging,
            isInteractive = isScreenInteractive,
            isSleepSaving = isSleepSaving,
            isGame = isGameMode,
            fgPkg = fgPkg,
            fps = latestFps,
            clusterCount = pmClusterIdx,
            clusterPolicyIds = pmClusterPolicyIds,
            clusterFreqMhz = pmClusterFreqMhz,
            clusterUtilPct = pmClusterUtilPct,
            clusterCoreCounts = pmClusterCoreCounts,
            gpuAvailable = gpuLiveState.available,
            gpuFreqMhz = ((if (gpuLiveState.currentFreqKhz > 0L) gpuLiveState.currentFreqKhz else gpuLiveState.targetFreqKhz) / 1000L).toInt(),
            gpuUtilPct = gpuLiveState.loadPct,
            batteryState = stableBatteryState,
        )

        // Per-app usage history: reuses the loads already read for this tick.
        appUsage.record(
            nowMs = System.currentTimeMillis(),
            pkg = if (isScreenInteractive) fgPkg else "",
            policyIds = pmClusterPolicyIds,
            cpuLoadPct = pmClusterUtilPct,
            clusterCount = pmClusterIdx,
            gpuLoadPct = if (gpuLiveState.available) gpuLiveState.loadPct else -1f
        )

        batteryEstimator.setCalibrationAnchor(batteryTruth.calCapacityMah, batteryTruth.calCapacitySlow, batteryTruth.calQuality)
        val estVoltMv = if (rawReading.voltageMv > 0f) rawReading.voltageMv else cachedBattVoltMv
        batteryEstimator.recordTick(
            nowMs = nowMs,
            batteryState = stableBatteryState,
            absCurrentMa = abs(rawReading.currentMa),
            voltageMv = estVoltMv,
            dischargeWatts = if (stableBatteryState == BatteryState.DISCHARGING) rawReading.dischargeWatts else 0f,
            chargeWatts = if (stableBatteryState == BatteryState.CHARGING) rawReading.chargeWatts else 0f,
            batteryPct = cachedBatteryPct,
            pollIntervalMs = cfg.pollIntervalMs,
            estimationEnabled = cfg.batteryEstimationEnabled,
            internalResistanceMohm = if (batteryTruth.resistanceSamples >= 3) batteryTruth.internalResistanceMohm else 0f
        )
        val sampleWallMs = System.currentTimeMillis()
        val signedWearWatts = when (stableBatteryState) {
            BatteryState.CHARGING -> rawReading.chargeWatts
            BatteryState.DISCHARGING -> -rawReading.dischargeWatts
            else -> 0f
        }
        batteryHistory.record(
            BatteryHistoryPoint(
                timeMs = sampleWallMs,
                pct = cachedBatteryPct,
                state = stableBatteryState,
                watts = signedWearWatts,
                tempC = cachedBattTempC,
                voltageMv = estVoltMv,
                screenOn = isScreenInteractive
            )
        )
        val wearEstSnap = batteryEstimator.snapshot.value
        val wearCapWh = when {
            wearEstSnap.combinedCapacityWh > 1f -> wearEstSnap.combinedCapacityWh
            wearEstSnap.designCapacityMah > 0 -> wearEstSnap.designCapacityMah * 3.85f / 1000f
            else -> WearConstants.DEFAULT_CAPACITY_WH
        }
        batteryWear.record(
            timeMs = sampleWallMs,
            pct = cachedBatteryPct,
            state = stableBatteryState,
            signedWatts = signedWearWatts,
            tempC = cachedBattTempC,
            capacityWh = wearCapWh
        )

        setTickPhase(TickPhase.RAM_PIN)
        // 7b. Keep RAM at max & read DDR frequency if detailed overlay active
        val ddrSpec = hw.ddr
        val desiredPin = cfg.ramPinMax && ddrSpec != null && isScreenInteractive && (!cfg.ramPinGameOnly || activeMode == GovernorMode.GAME)
        if (ddrSpec != null && ddrSpec.availableHz.isNotEmpty()) {
            val maxHz = ddrSpec.availableHz.last()
            val minHz = ddrSpec.availableHz.first()
            if (desiredPin && !ramPinned) {
                val curMin = rootShell.readFile(ddrSpec.minFreqPath)?.trim()?.toLongOrNull()
                ramOrigMinHz = if (curMin != null && curMin < maxHz) curMin else minHz
                if (safeWriteSysfs(ddrSpec.minFreqPath, maxHz.toString())) {
                    ramPinned = true
                    lastRamReassertMs = nowMs
                    log(LogLevel.INFO, "RamPin", "RAM pinned at ${maxHz / 1_000_000L} MHz")
                }
            } else if (ramPinned && desiredPin) {
                if (nowMs - lastRamReassertMs >= 5_000L) {
                    lastRamReassertMs = nowMs
                    val liveMin = rootShell.readFile(ddrSpec.minFreqPath)?.trim()?.toLongOrNull()
                    if (liveMin != maxHz) {
                        safeWriteSysfs(ddrSpec.minFreqPath, maxHz.toString())
                    }
                }
            } else if (!desiredPin && ramPinned) {
                val restoreHz = if (ramOrigMinHz > 0L) ramOrigMinHz else minHz
                safeWriteSysfs(ddrSpec.minFreqPath, restoreHz.toString())
                ramPinned = false
                log(LogLevel.INFO, "RamPin", "RAM released (${restoreHz / 1_000_000L} MHz min)")
            }
        } else if (ramPinned) {
            ramPinned = false
        }

        val ddrFreqMhz = if (cfg.overlayEnabled && cfg.overlayDetailed && ddrSpec != null) {
            (batch[ddrSpec.curFreqPath]?.trim()?.toLongOrNull() ?: 0L) / 1_000_000L
        } else {
            0L
        }

        // v3.8.1: live watts for the overlay. The averaged value above (10 samples by default) lags by about a
        // second and a half, which hides spikes; this one follows the raw samples closely.
        val liveWatts: Float = if (stableBatteryState == BatteryState.DISCHARGING) {
            if (rawState == BatteryState.DISCHARGING && !readMissing) {
                val raw = rawReading.dischargeWatts
                liveWattsEma = if (liveWattsEma <= 0f) raw else liveWattsEma + (raw - liveWattsEma) * LIVE_WATTS_ALPHA
            }
            if (liveWattsEma > 0f) liveWattsEma else avgWatts
        } else {
            liveWattsEma = 0f
            0f
        }

        val signedWattsOut = when (stableBatteryState) {
            BatteryState.DISCHARGING -> -avgWatts
            BatteryState.CHARGING -> smoothedChargeWatts
            BatteryState.FULL_PLUGGED, BatteryState.UNKNOWN -> 0f
        }
        val estSnap = batteryEstimator.snapshot.value
        val resolvedCycles = if (cachedCycleCount >= 0) cachedCycleCount else estSnap.cycleCount

        setTickPhase(TickPhase.TELEMETRY)
        // 8. Push telemetry & history sample
        val pollDuration = System.currentTimeMillis() - nowMs
        var publishedTelemetry: TelemetryState? = null
        // 9.3.1 build fix: local function = its own JVM method (runControlTick passed the 64 KB per-method limit).
        fun publishTickTelemetry() {
            _telemetry.update { prev ->
                // v5.5.6: one copy per tick instead of two (same result as (history + sample).takeLast(90)).
                val prevHist = prev.history
                val nextHistory = ArrayList<TelemetrySample>(minOf(prevHist.size, 89) + 1).also { out ->
                    out.addAll(if (prevHist.size >= 90) prevHist.subList(prevHist.size - 89, prevHist.size) else prevHist)
                    out.add(
                        TelemetrySample(
                            timestampMs = nowMs,
                            tempC = tempC,
                            watts = avgWatts,
                            avgCpuLoadPct = smoothedTotalCpuLoad,
                            gpuLoadPct = gpuLiveState.loadPct,
                            effectiveCpuCapPct = effectiveCpuCapPct,
                            effectiveGpuCapPct = effectiveGpuCapPct
                        )
                    )
                }

                prev.copy(
                    isRunning = true,
                    rootGranted = true,
                    activeMode = activeMode,
                    modeOverride = cfg.modeOverride,
                    foregroundPackage = fgPkg,
                    burstActive = burstActive,
                    burstRemainingMs = burstRemaining,
                    gpuBurstActive = gpuBurstActive,
                    cpuGovernorWarning = cpuGovernorWarning,
                    gpuGovernorWarning = gpuGovernorWarning,
                    cpuGovernorResolved = cpuGovernorResolved,
                    gpuGovernorResolved = gpuGovernorResolved,
                    gpuStabilityResult = gpuStabilityResult,
                    clusters = clusterLiveList,
                    gpu = gpuLiveState,
                    totalCpuLoadPct = smoothedTotalCpuLoad,
                    coreLoadsPct = smoothedCoreLoad.toMap(),
                    ddrFreqMhz = ddrFreqMhz,
                    ddrSupported = ddrSpec != null,
                    ddrPinned = ramPinned,
                    temperatureC = tempC,
                    tempSensorLabel = tempSensor?.label ?: "Unassigned",
                    cpuTempC = cpuTempC,
                    gpuTempC = gpuTempC,
                    gpuTempIsSocFallback = gpuPick.isSocFallback,
                    watts = avgWatts,
                    // v3.8.2: keep the overlay reader's fresher value when it is running; otherwise use the tick's own.
                    liveWatts = if (liveSamplerPublishedAtMs > 0L &&
                        System.currentTimeMillis() - liveSamplerPublishedAtMs < LIVE_SAMPLER_FRESH_MS &&
                        prev.liveWatts > 0f
                    ) prev.liveWatts else liveWatts,
                    chargeWatts = smoothedChargeWatts,
                    signedWatts = signedWattsOut,
                    batteryState = stableBatteryState,
                    batteryPct = cachedBatteryPct,
                    batteryTempC = cachedBattTempC,
                    batteryVoltageMv = cachedBattVoltMv,
                    batteryHealthLabel = cachedBattHealthLabel,
                    batteryCycleCount = resolvedCycles,
                    chargeCounterMah = cachedChargeCounterMah,
                    rawCurrentMa = rawReading.currentMa,
                    rawVoltageMv = rawReading.voltageMv,
                    tempThrottleActive = tempThrottleActive,
                    tempCpuCapPct = currentTempCpuCapPct,
                    tempGpuCapPct = currentTempGpuCapPct,
                    heatZone = heatZone,
                    cpuCutoffActive = arbiterState.cpuCutoff,
                    gpuCutoffActive = arbiterState.gpuCutoff,
                    powerThrottleActive = powerThrottleActive,
                    powerCapPct = currentPowerCapPct,
                    truePct = if (batteryTruth.valid) batteryTruth.truePct else -1f,
                    trueHeadroomPct = batteryTruth.headroomPct,
                    batteryChemistry = batteryTruth.chemistry.label,
                    batterySagMv = batteryTruth.sagMv,
                    batteryResistanceMohm = batteryTruth.internalResistanceMohm,
                    truthConfidencePct = batteryTruth.confidencePct,
                    calChargeDone = batteryTruth.calChargeDone,
                    calDischargeDone = batteryTruth.calDischargeDone,
                    calRunning = batteryTruth.calRunning,
                    fullChargeMv = batteryTruth.fullChargeMv,
                    fullChargeMah = batteryTruth.fullChargeMah,
                    calDischargeSteps = batteryTruth.calDischargeSteps,
                    calChargeRunPct = batteryTruth.calChargeRunPct,
                    calCapacityMah = batteryTruth.calCapacityMah,
                    effectiveCpuCapPct = effectiveCpuCapPct,
                    effectiveGpuCapPct = effectiveGpuCapPct,
                    lastPollDurationMs = pollDuration,
                    history = nextHistory
                ).also { publishedTelemetry = it }
            }
        }
        publishTickTelemetry()
        metrics.onTelemetry(publishedTelemetry ?: _telemetry.value, nowMs)

        setTickPhase(TickPhase.THREAD_CTL)
        // 8b. v3.6.7 Game Thread Controller (runs >= 2s apart, only when enabled, Game mode, configured game foreground)
        // v5.2.9: the scan and the per-thread taskset commands took 3-7 s in a busy game and the tick waited for all of
        // them (every clock update, power cap and reading stalled with it). They now run on their own job, one at a
        // time; the tick only starts it.
        if (gameThreadJob?.isActive != true) {
            val gtConfig = cfg.gameThreadController
            val gtGamePackages = cfg.gamePackages
            val gtRoot = rootShell.isRootAvailable
            val gtCpuCount = GameThreadLogic.availableCpuCount(hw)
            val gtSleep = isSleepSaving
            gameThreadJob = engineScope.launch(Dispatchers.Default) {
                try {
                    gameThreadRuntime.onControlTick(
                        nowMs = nowMs,
                        config = gtConfig,
                        activeMode = activeMode,
                        fgPkg = fgPkg,
                        gamePackages = gtGamePackages,
                        rootAvailable = gtRoot,
                        availableCpuCount = gtCpuCount,
                        isSleepSaving = gtSleep
                    )
                } catch (_: Throwable) {
                    // a failed scan must never reach the control loop
                }
            }
        }

        // v9.0.0 FramePacer: event-driven frame pacing priority, runs on its own job so shell scans never stall the tick.
        if (cfg.framePacerEnabled && framePacerJob?.isActive != true) {
            val fpCfg = cfg
            val fpNow = nowMs
            val fpFg = fgPkg
            val fpGame = activeMode == GovernorMode.GAME
            val fpScreen = isScreenInteractive
            val fpSleep = isSleepSaving
            val fpThermal = currentTempCpuCapPct
            val fpPower = currentPowerCapPct
            val fpGpu = gpuLiveState.loadPct
            framePacerJob = engineScope.launch(Dispatchers.Default) {
                try {
                    framePacer.tick(
                        nowMs = fpNow,
                        cfg = fpCfg,
                        fgPkg = fpFg,
                        isGame = fpGame,
                        screenInteractive = fpScreen,
                        sleepSaving = fpSleep,
                        thermalCapPct = fpThermal,
                        powerCapPct = fpPower,
                        gpuLoadPct = fpGpu
                    )
                } catch (_: Throwable) {
                    // a failed scan must never reach the control loop
                }
            }
        }

        // 9. v2.7.4 adaptive polling: decide how long the loop may sleep before the next tick.
        val pollBase = cfg.pollIntervalMs.coerceIn(50L, 1000L)
        val pollDecision = PollPolicy.decide(
            pollState,
            PollPolicy.Inputs(
                nowMs = nowMs,
                enabled = cfg.adaptivePollingEnabled,
                baseIntervalMs = pollBase,
                gameMode = activeMode == GovernorMode.GAME,
                burstActive = burstActive || gpuBurstActive,
                tempThrottleActive = tempThrottleActive,
                powerThrottleActive = powerThrottleActive,
                cpuLoadPct = smoothedTotalCpuLoad,
                gpuLoadPct = gpuLiveState.smoothedLoadPct,
                maxLoadSpikePct = maxLoadSpike,
                lastTouchMs = interaction.lastTouchMs,
                screenInteractive = isScreenInteractive,
                foregroundChanged = fgPkg.isNotBlank() && prevFg.isNotBlank() && fgPkg != prevFg,
                // v3.8.1: a visible overlay wants live watts, so the loop is never stretched while it is on.
                // The Minimal overlay redraws slowly, so the loop may still stretch while it is on.
                overlayLive = cfg.overlayEnabled,
                // v6.0.0: the calm sleep may grow up to this (user setting: 200-1500 ms).
                maxStretchMs = cfg.adaptivePollMaxMs,
                // v6.4.2: do not stretch while the draw is near the watt limit (keeps the base poll responsive).
                powerDrawWatts = tickFastWatts,
                powerLimitWatts = if (effPowerThrottle.enabled && stableBatteryState == BatteryState.DISCHARGING) {
                    effPowerThrottle.limitWatts
                } else {
                    0f
                }
            )
        )
        pollState = pollDecision.state
        // v12.4.4: while the planner holds a watt limit, do not let a long calm sleep delay the climb.
        pollNextIntervalMs = if (phoenixDriving) pollDecision.intervalMs.coerceAtMost(PHOENIX_MAX_POLL_MS) else pollDecision.intervalMs
        if (pollDecision.stretched != pollStretchLogged && nowMs - pollLastLogMs >= 10_000L) {
            pollStretchLogged = pollDecision.stretched
            pollLastLogMs = nowMs
            log(
                LogLevel.INFO,
                "Poll",
                if (pollDecision.stretched) {
                    "Adaptive polling: calm, polling every ${pollDecision.intervalMs}ms (min ${pollBase}ms, calm limit ${cfg.adaptivePollMaxMs}ms)."
                } else {
                    "Adaptive polling: activity, polling every ${pollBase}ms."
                }
            )
        }
    }

    /**
     * v3.8.2: reads the battery current and voltage on its own timer while the overlay is showing, so the
     * overlay's watts follow the phone even when a game makes the control tick slow.
     *
     * v5.3.9: this used to fall back to a root shell round-trip whenever the direct sysfs read failed. On this
     * ROM the app may not read /sys/class/power_supply at all (SELinux denies the whole directory), so it fell
     * back on *every* overlay update - one `su` shell command per second, which is easily a dropped frame and
     * made the stutter follow the overlay update interval. The current now comes from [BatteryManager] (part of
     * the framework: no root, no process, no file I/O) and the voltage from the sticky battery broadcast, which
     * is also how Scene reads it. Only the overlay's [TelemetryState.liveWatts] is written here; the limiter,
     * history, logs and notification keep using the control loop's averaged value.
     */
    private fun startLiveWattsSampler() {
        if (liveSamplerJob?.isActive == true) return
        liveSamplerJob = engineScope.launch {
            var directFails = 0
            var ema = 0f
            var slowLogs = 0
            try {
                while (isActive) {
                    val cfg = _config.value
                    val bp = _hardwareSpec.value.batteryPower
                    val curPath = bp.currentPath
                    val voltPath = bp.voltagePath
                    val miniPower = cfg.overlayMinimal && cfg.minimalPower && !cfg.overlayEnabled &&
                        (!cfg.overlayGameOnly || _telemetry.value.activeMode == GovernorMode.GAME)
                    val wanted = (cfg.overlayEnabled || miniPower) && isScreenInteractive && !isSleepSaving &&
                        stableBatteryState == BatteryState.DISCHARGING && curPath != null && voltPath != null
                    if (!wanted) {
                        ema = 0f
                        liveSamplerPublishedAtMs = 0L
                        if (!cfg.overlayEnabled && !(cfg.overlayMinimal && cfg.minimalPower)) {
                            // v5.0.2: overlay off (the usual case): sleep until it is switched on instead of waking 2.5 times a second.
                            withTimeoutOrNull(5_000L) { _config.first { it.overlayEnabled || (it.overlayMinimal && it.minimalPower) } }
                        } else {
                            delay(400L)
                        }
                        continue
                    }
                    val startedAt = SystemClock.elapsedRealtime()
                    var cur: Long? = null
                    var volt: Long? = null
                    if (directFails < 3) {
                        withContext(Dispatchers.IO) {
                            cur = readSysfsDirect(curPath!!)
                            volt = readSysfsDirect(voltPath!!)
                        }
                        if (cur == null || volt == null) directFails++ else directFails = 0
                    }
                    if (cur == null || volt == null) {
                        val ua = batteryManagerCurrentUa()
                        val voltMv = cachedBattVoltMv
                        if (ua != null && voltMv > 0f) {
                            // Same units the sysfs nodes would have given, so the unit/polarity setting keeps working.
                            val maMv = cfg.powerThrottle.unitScale == PowerUnitScale.MA_MV
                            cur = if (maMv) ua / 1000L else ua
                            volt = if (maMv) voltMv.toLong() else (voltMv * 1000f).toLong()
                        }
                    }
                    val readMs = SystemClock.elapsedRealtime() - startedAt
                    if (readMs >= 8L && slowLogs < 20) {
                        slowLogs++
                        log(LogLevel.INFO, "Watts", "Battery read ${readMs}ms")
                    }
                    val c = cur
                    val v = volt
                    if (c != null && v != null) {
                        val r = SysfsParsers.computePowerReading(
                            rawCurrent = c,
                            rawVoltage = v,
                            unitScale = cfg.powerThrottle.unitScale,
                            polarity = cfg.powerThrottle.polarity,
                            bmStatus = cachedBmStatus,
                            bmPlugged = cachedBmPlugged,
                            learnedDischargeSign = learnedDischargeSign
                        )
                        if (r.state == BatteryState.DISCHARGING && r.dischargeWatts > 0f) {
                            ema = if (ema <= 0f) r.dischargeWatts else ema + (r.dischargeWatts - ema) * LIVE_WATTS_ALPHA
                            liveSamplerPublishedAtMs = System.currentTimeMillis()
                            val out = ema
                            _telemetry.update { it.copy(liveWatts = out) }
                        }
                    }
                    // v5.3.6: the battery read follows the overlay update interval (was a fixed 120 ms, 8 fuel-gauge reads a second).
                    delay(maxOf(LIVE_SAMPLER_PERIOD_MS, cfg.overlayRefreshMs.toLong()))
                }
            } finally {
                liveSamplerPublishedAtMs = 0L
            }
        }
    }

    /**
     * v5.3.9: framework battery current in microamps. Returns null when the HAL does not report it, in which
     * case the overlay just keeps the control loop's value instead of paying for a root shell.
     */
    private fun batteryManagerCurrentUa(): Long? {
        val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
        val ua = try {
            bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        } catch (_: Throwable) {
            return null
        }
        // Unsupported values come back as 0 or a huge sentinel; 20 A either way is not a phone.
        if (ua == 0L || ua == Long.MIN_VALUE) return null
        if (ua <= -20_000_000L || ua >= 20_000_000L) return null
        return ua
    }

    private fun stopLiveWattsSampler() {
        liveSamplerJob?.cancel()
        liveSamplerJob = null
        liveSamplerPublishedAtMs = 0L
    }

    /** v7.4: the GT Boost HUD shows a live FPS, so the sampler also runs while it is open (stats overlay off). */
    @Volatile private var hudFpsWanted = false

    fun setHudFpsWanted(on: Boolean) {
        hudFpsWanted = on
    }

    private fun startFpsSampler() {
        if (fpsJob?.isActive == true) return
        fpsJob = engineScope.launch {
            runFpsSamplerLoop()
        }
    }

    private fun stopFpsSampler() {
        fpsJob?.cancel()
        fpsJob = null
        fpsDaemon?.stop()
        fpsDaemon = null
        _telemetry.update { it.copy(fps = -1f) }
    }

    private suspend fun runFpsSamplerLoop() {
        var lastPkg = ""
        var inactivePublished = false
        val lastDiagByKey = mutableMapOf<String, String>()
        var prevTimestats = emptyMap<String, Long>()
        var consecutiveErrors = 0
        var lastSource = ""
        var kernelPath: String? = null
        var kernelChecked = false
        var kernelAwk = false
        var sfLastFrames = -1L
        var sfLastRt = 0L
        var sfUnsupported = false
        var lastLatDetailRt = 0L
        var smoothedFps = 0f
        var lastTid = -2
        var lastHelperNote = ""
        var lastHelperNoteRt = 0L

        val ignored = listOf(
            "StatusBar", "NavigationBar", "ScreenDecor", "Wallpaper", "InputMethod",
            "com.android.systemui", "Letterbox", "Dim Layer", "Splash", "Background for",
            "Display Overlay", "ActivityRecord", "Task=", "WindowToken", "DefaultTaskDisplayArea",
            "RootWrapper", "mWindowContainer", "ImeContainer", "OneHanded", "Bounds for"
        )

        fun diag(msg: String) {
            val key = msg.substringBefore(":")
            if (lastDiagByKey[key] != msg) {
                lastDiagByKey[key] = msg
                log(LogLevel.INFO, "FPS", msg)
            }
        }

        fun q(raw: String): String = "'" + raw.replace("'", "'\"'\"'") + "'"

        // Method A (VTools-style): kernel display fps node, if the device has one
        suspend fun sampleKernel(): Float? {
            if (!kernelChecked) {
                kernelChecked = true
                val r = rootShell.exec(
                    "for f in /sys/class/drm/sde-crtc-0/measured_fps /sys/class/graphics/fb0/measured_fps; do " +
                        "[ -e \$f ] && echo \$f && break; done"
                )
                val path = r.stdout.lines().firstOrNull { it.startsWith("/sys/") }?.trim()
                if (path != null) {
                    kernelPath = path
                    kernelAwk = path.contains("sde-crtc")
                }
            }
            val path = kernelPath ?: return null
            val r = bgShell.exec("cat $path 2>/dev/null")
            if (r.stdout.isBlank()) return null
            val trimmedOut = r.stdout.trim()
            val parts = trimmedOut.split(WHITESPACE_REGEX)
            val token = if (kernelAwk) parts.getOrNull(1) else parts.firstOrNull()
            return token?.toFloatOrNull()
        }

        // Method B (VTools-style): SurfaceFlinger global frame counter (binder transaction 1013)
        suspend fun sampleServiceCall(): Float? {
            if (sfUnsupported) return null
            val r = bgShell.exec("service call SurfaceFlinger 1013 2>/dev/null")
            val text = r.stdout
            val idx = text.indexOf("(")
            if (!text.contains("Parcel") || idx < 0 || text.length < idx + 9) {
                sfUnsupported = true
                return null
            }
            val frames = text.substring(idx + 1, idx + 9).toLongOrNull(16)
            if (frames == null) {
                sfUnsupported = true
                return null
            }
            val now = SystemClock.elapsedRealtime()
            val prevFrames = sfLastFrames
            val prevRt = sfLastRt
            sfLastFrames = frames
            sfLastRt = now
            if (prevFrames < 0L || prevRt <= 0L || now <= prevRt) return null
            if (frames < prevFrames) return null
            return (frames - prevFrames) * 1000f / (now - prevRt)
        }

        // Main method: SurfaceFlinger timestats frame counters.
        // Android 16 lists the same layer several times (one entry per render-rate bucket),
        // so the counters of all entries with the same layer name are added together.
        suspend fun sampleTimestats(pkg: String): Float? {
            if (!timestatsEnabled) {
                bgShell.exec("dumpsys SurfaceFlinger --timestats -enable")
                timestatsEnabled = true
            }
            val res = bgShell.exec("dumpsys SurfaceFlinger --timestats -dump | grep -E '^layerName|^totalFrames'")
            if (res.stdout.isBlank()) return null
            val currentLayers = mutableMapOf<String, Long>()
            var currentLayer: String? = null
            res.stdout.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("layerName")) {
                    val name = trimmed.substringAfter("=", "").trim()
                    if (name.isNotEmpty()) currentLayer = name
                } else if (trimmed.startsWith("totalFrames")) {
                    val cl = currentLayer
                    if (cl != null) {
                        val frames = trimmed.substringAfter("=", "").trim().toLongOrNull()
                        if (frames != null) currentLayers[cl] = (currentLayers[cl] ?: 0L) + frames
                        currentLayer = null
                    }
                }
            }
            val prev = prevTimestats
            prevTimestats = currentLayers
            if (prev.isEmpty() || currentLayers.isEmpty()) return null
            var matching = currentLayers.filterKeys { it.contains(pkg) }
            var usedFallback = false
            if (matching.isEmpty()) {
                usedFallback = true
                matching = currentLayers.filterKeys { n -> ignored.none { n.contains(it, ignoreCase = true) } }
            }
            var maxDelta = 0L
            var bestName = ""
            for ((name, count) in matching) {
                val p = prev[name] ?: continue
                val d = (count - p).coerceAtLeast(0L)
                if (d > maxDelta) {
                    maxDelta = d
                    bestName = name
                }
            }
            diag(
                "timestats method: ${matching.size} layer(s) for $pkg" +
                    (if (usedFallback) " (no package match, fallback)" else "") +
                    ": ${matching.keys.take(3).joinToString(" | ")}"
            )
            return maxDelta.toFloat()
        }

        var lastSampleRt = 0L
        while (engineScope.isActive && controlJob?.isActive == true) {
            val cfg = _config.value
            // All three overlay styles show FPS now (the compact one too), so measure whenever the overlay is on.
            val pillWanted = cfg.fpsPill &&
                (!cfg.fpsPillGameOnly || _telemetry.value.activeMode == GovernorMode.GAME)
            val active = (cfg.overlayEnabled || pillWanted || hudFpsWanted) && isScreenInteractive
            if (!active) {
                if (!inactivePublished) {
                    _telemetry.update { it.copy(fps = -1f) }
                    inactivePublished = true
                }
                lastPkg = ""
                prevTimestats = emptyMap()
                lastSampleRt = 0L
                consecutiveErrors = 0
                if (fpsDaemon != null) {
                    fpsDaemon?.stop()
                    fpsDaemon = null
                }
                delay(1000L)
                continue
            }
            inactivePublished = false

            val enginePkg = _telemetry.value.foregroundPackage
            // The helper knows the focused task itself, so prefer its package: it never lags behind the app switch.
            val helperPkg = fpsDaemon?.takeIf { it.isAlive }?.taskPkg.orEmpty()
            val pkg = if (helperPkg.isNotBlank() && helperPkg != "?" && helperPkg != "focused-root") helperPkg else enginePkg
            if (pkg.isBlank()) {
                diag("No foreground package detected yet")
                _telemetry.update { it.copy(fps = -1f) }
                delay(1000L)
                continue
            }
            // Every app is measured except the system UI itself.
            if (pkg == "com.android.systemui") {
                _telemetry.update { it.copy(fps = -1f) }
                lastPkg = pkg
                delay(1000L)
                continue
            }
            if (pkg != lastPkg) {
                lastPkg = pkg
                prevTimestats = emptyMap()
                lastSampleRt = 0L
                _telemetry.update { it.copy(fps = 0f) }
            }

            // Preferred: root task-FPS callback (same method as Metric)
            // v5.3.4: how heavy the helper's measuring is (settings: Light FPS measurement / Task callback only).
            val wantedFpsMode = if (cfg.fpsCallbackOnly) "callback" else if (cfg.fpsLightMode) "light" else "full"
            // v5.3.7: TimeStats recording is a per-frame cost inside SurfaceFlinger and stays on until it
            // restarts. Only the full mode may leave it on; clear it whenever a lighter mode is selected.
            if (wantedFpsMode != "full" && timestatsEnabled) {
                bgShell.exec("dumpsys SurfaceFlinger --timestats -disable")
                timestatsEnabled = false
            }
            if (fpsDaemon != null && fpsDaemonMode != wantedFpsMode) {
                fpsDaemon?.stop()
                fpsDaemon = null
                lastTid = -1
            }
            if (!fpsDaemonFailed) {
                var d = fpsDaemon
                if (d == null) {
                    d = FpsDaemonClient(appContext.applicationInfo.sourceDir, wantedFpsMode)
                    fpsDaemonMode = wantedFpsMode
                    fpsDaemon = d
                    fpsDaemonStartRt = SystemClock.elapsedRealtime()
                    if (!d.start()) {
                        log(LogLevel.WARN, "FPS", "Task-FPS helper could not start: ${d.lastError}. Using backup methods.")
                        fpsDaemonFailed = true
                    }
                }
                if (!fpsDaemonFailed) {
                    val nowRt = SystemClock.elapsedRealtime()
                    if (!d.isAlive) {
                        log(LogLevel.WARN, "FPS", "Task-FPS helper exited (${d.lastError.ifBlank { d.rawTail() }}). Using backup methods.")
                        fpsDaemonFailed = true
                        d.stop()
                        fpsDaemon = null
                    } else if (d.fpsAtRt > 0L || d.latencyAtRt > 0L || d.globalAtRt > 0L) {
                        diag("Task-FPS helper: task=${d.taskInfo}")
                        if (d.lastError.isNotBlank() && d.lastError != lastHelperNote && nowRt - lastHelperNoteRt > 10000L) {
                            lastHelperNote = d.lastError
                            lastHelperNoteRt = nowRt
                            log(LogLevel.INFO, "FPS", "Helper note: ${d.lastError}")
                        }
                        val tid = d.taskId
                        if (tid != lastTid) { lastTid = tid; smoothedFps = 0f }
                        // Only values that belong to the app on screen right now are used (never the previous app's).
                        val cbFresh = d.fpsAtRt > 0L && d.fpsTask == tid && nowRt - d.fpsAtRt < 3500L
                        // v5.3.7: light mode samples the layer every 2 s, so a 1.5 s window would drop every
                        // other sample and make the overlay blink between a value and 0.
                        val latWindow = if (wantedFpsMode == "light") 3500L else 1500L
                        val latFresh = d.latencyAtRt > 0L && d.latencyTask == tid && nowRt - d.latencyAtRt < latWindow
                        val cbV = if (cbFresh) d.fps else -1f
                        val latV = if (latFresh) d.latencyFps else -1f
                        // The task callback can under-report in games, the layer value can be missing in some apps: take the higher.
                        val glFresh = d.globalAtRt > 0L && d.globalTask == tid && nowRt - d.globalAtRt < 3500L
                        val glV = if (glFresh) d.globalFps else -1f
                        // Apps that draw into a SurfaceView (many games) show up in neither of the two above;
                        // for them use the whole-screen composition rate (ignore the tiny overlay-only updates).
                        val useComp = cbV <= 0f && latV <= 0f && glV > 8f
                        val raw = if (useComp) glV else maxOf(cbV, latV, 0f)
                        val src = when {
                            useComp -> "sf-composition"
                            cbV > latV && cbV >= 0f -> "task-callback"
                            latV >= 0f -> "sf-latency"
                            else -> "no-frames"
                        }
                        // Light smoothing so the number is steady but still reacts within about a second.
                        smoothedFps = if (raw <= 0f) 0f else if (smoothedFps <= 0f) raw else smoothedFps + (raw - smoothedFps) * 0.55f
                        if (src != lastSource) {
                            lastSource = src
                            log(LogLevel.INFO, "FPS", "Source: $src (${d.taskInfo}) ${if (src == "sf-latency") d.latencyLayer else ""}")
                        }
                        if (nowRt - lastLatDetailRt > 8000L) {
                            lastLatDetailRt = nowRt
                            log(LogLevel.INFO, "FPS", "Compare: task=${d.taskInfo} callback=${if (cbFresh) d.fps.toInt().toString() else "none"} layer=${if (latFresh) d.latencyFps.toInt().toString() else "none"} screen=${if (glFresh) d.globalFps.toInt().toString() else "none"} shown=${smoothedFps.toInt()} via=${d.latencyLayer.substringBefore(" |")}")
                        }
                        _telemetry.update { it.copy(fps = smoothedFps) }
                        delay(500L)
                        continue
                    } else {
                        diag("Task-FPS helper: task=${d.taskInfo} err=${d.lastError}")
                        if (nowRt - fpsDaemonStartRt > 8000L) diag("Task-FPS helper running (${d.taskInfo.ifBlank { "no task" }}) but no callback data yet; err=${d.lastError.ifBlank { d.rawTail() }}")
                        // v5.3.4: in the lighter modes the engine must not fall back to its own SurfaceFlinger dumps while the helper warms up.
                        if (wantedFpsMode != "full") {
                            _telemetry.update { it.copy(fps = 0f) }
                            delay(500L)
                            continue
                        }
                    }
                }
            }
            // v5.3.4: callback-only mode never uses the dumpsys backup methods (even when the helper could not start).
            if (wantedFpsMode == "callback") {
                _telemetry.update { it.copy(fps = 0f) }
                delay(1000L)
                continue
            }

            val g = sampleKernel() ?: sampleServiceCall()
            var source = "kernel/service"
            val sampleRt = SystemClock.elapsedRealtime()
            val fpsVal: Float = if (g != null && g > 0f) {
                g
            } else if (wantedFpsMode != "full") {
                // v5.3.7: light mode never falls back to a TimeStats dump, not even while the helper warms up.
                source = "waiting"
                g ?: 0f
            } else {
                val b = sampleTimestats(pkg)
                val elapsed = if (lastSampleRt > 0L) (sampleRt - lastSampleRt) / 1000f else 0f
                if (b != null && elapsed > 0f) {
                    source = "timestats"
                    b / elapsed
                } else {
                    source = "waiting"
                    g ?: 0f
                }
            }
            if (source != lastSource) {
                lastSource = source
                log(LogLevel.INFO, "FPS", "Source: $source (kernelNode=${kernelPath ?: "none"}, sfCounter=${if (sfUnsupported) "unsupported" else "ok"})")
            }
            lastSampleRt = sampleRt

            if (g == null && source == "waiting") {
                consecutiveErrors++
                if (consecutiveErrors >= 5) diag("Both FPS methods returned no data for $pkg (root dumpsys may be blocked)")
            } else {
                consecutiveErrors = 0
            }
            _telemetry.update { it.copy(fps = fpsVal) }
            delay(1000L)
        }
    }

    // -------------------------------------------------------------------------
    // v9.3.1 (Sections 6/7): GPU governor runtime, stability test store and helpers.
    // -------------------------------------------------------------------------

    private suspend fun loadGpuIdentityAndStore() {
        if (gpuKernelRelease.isBlank() || gpuKernelRelease == "unknown") {
            gpuKernelRelease = try {
                rootShell.readFile("/proc/sys/kernel/osrelease")?.trim().orEmpty().ifBlank { "unknown" }
            } catch (_: Throwable) { "unknown" }
        }
        if (gpuBootId.isBlank() || gpuBootId == "unknown") {
            gpuBootId = try {
                rootShell.readFile("/proc/sys/kernel/random/boot_id")?.trim().orEmpty().ifBlank { "unknown" }
            } catch (_: Throwable) { "unknown" }
        }
        val f = gpuGovernorStabilityFile
        if (!f.exists()) return
        try {
            val obj = JSONObject(f.readText())
            val savedKernel = obj.optString("kernel").trim()
            val savedGov = obj.optString("governor").trim()
            val tested = obj.optString("testedBootId").trim()
            val savedResult = obj.optString("result").trim()
            if (savedGov.isNotEmpty()) {
                gpuStabilitySavedKernel = savedKernel
                gpuStabilitySavedGovernor = savedGov
                if (savedKernel == gpuKernelRelease) gpuStabilityResult = savedResult
            }
            if (tested.isNotEmpty() && tested != "unknown" &&
                (savedKernel.isEmpty() || savedKernel == gpuKernelRelease)
            ) {
                gpuStabilityTestedBootId = tested
            }
        } catch (_: Throwable) {
        }
    }

    private fun persistGpuStabilityStore() {
        try {
            val obj = JSONObject().apply {
                put("kernel", gpuStabilitySavedKernel)
                put("governor", gpuStabilitySavedGovernor)
                put("testedBootId", gpuStabilityTestedBootId)
                put("result", gpuStabilityResult)
            }
            gpuGovernorStabilityFile.writeText(obj.toString())
        } catch (_: Throwable) {
        }
    }

    private fun desiredGpuGovernor(
        cfg: GovernorConfig,
        gpuSpec: GpuSpec,
        activeTestCandidate: String?
    ): String? {
        val availableLower = gpuSpec.availableGovernors.map { it.trim().lowercase() }
        fun offered(g: String): Boolean = availableLower.isEmpty() || g in availableLower
        if (GpuGovernorPolicy.isSpecific(cfg.gpuBaseGovernor)) {
            val c = cfg.gpuBaseGovernor.trim().lowercase()
            return if (offered(c)) c else GpuGovernorPolicy.autoGovernor(gpuSpec.availableGovernors, gpuOriginalGovernor)
        }
        val cand = activeTestCandidate?.trim()?.lowercase()
        if (!cand.isNullOrEmpty() && offered(cand)) return cand
        val saved = gpuStabilitySavedGovernor.trim().lowercase()
        if (saved.isNotEmpty() && gpuStabilitySavedKernel == gpuKernelRelease && offered(saved)) return saved
        val fallback = gpuAutoFallbackGovernor?.trim()?.lowercase()
        if (!fallback.isNullOrEmpty() && offered(fallback)) return fallback
        return GpuGovernorPolicy.autoGovernor(gpuSpec.availableGovernors, gpuOriginalGovernor)?.lowercase()
    }

    private fun submitGpuGovernorWrite(gpuSpec: GpuSpec, target: String, nowMs: Long, reason: String) {
        val path = gpuSpec.devfreqGovernorPath ?: return
        val clean = target.trim().lowercase()
        if (clean.isEmpty()) return
        val previous = gpuActiveGovernor
        lastGpuGovWriteMs = System.currentTimeMillis()
        val submitted = controlGpuWriter.submit("gpu_gov", listOf(path to clean)) { outcome ->
            val lane = if (outcome.usedFallback) WriteLane.FALLBACK_SHELL else WriteLane.CONTROL_GPU
            recordWriteLatency(path, outcome.elapsedMs, lane)
            if (outcome.succeeded) {
                val doneAt = System.currentTimeMillis()
                gpuActiveGovernor = clean
                lastGpuGovWriteMs = doneAt
                failureLogThrottle.clear(path)
                if (gpuGovernorWarning == BaseGovernorPolicy.WARN_GPU_WRITE_FAILED) {
                    gpuGovernorWarning = ""
                }
                val cfgNow = _config.value
                gpuGovernorResolved = when {
                    GpuGovernorPolicy.isSpecific(cfgNow.gpuBaseGovernor) -> "specific: $clean"
                    gpuAutoFallbackGovernor == clean -> "auto fallback: $clean"
                    gpuStabilitySavedGovernor == clean && gpuStabilitySavedKernel == gpuKernelRelease -> "auto (saved test): $clean"
                    else -> "auto: $clean"
                }
                if (reason != "sleep") {
                    gpuGovernorVerifyAtMs = doneAt + 600L
                    gpuGovernorVerifyChoice = clean
                    gpuGovernorVerifyPrevious = previous
                    gpuGovernorVerifyTargetIndex = lastWrittenGpuOppIndex.get()
                }
            } else {
                val failNow = System.currentTimeMillis()
                failedWriteCooldownUntil[path] = failNow + WriteRetryPolicy.retryDelayMs(path)
                gpuGovernorWarning = BaseGovernorPolicy.WARN_GPU_WRITE_FAILED
                if (failureLogThrottle.shouldLog(path, failNow)) {
                    log(
                        LogLevel.ERROR,
                        "GpuGov",
                        "GPU governor write failed [$path <- $clean] (${outcome.errorSummary}); keeping choice, retrying after ${WriteRetryPolicy.retryDelayMs(path)} ms."
                    )
                }
            }
        }
        if (submitted == null) {
            lastGpuGovWriteMs = System.currentTimeMillis()
            failedWriteCooldownUntil[path] = nowMs + WriteRetryPolicy.retryDelayMs(path)
        }
    }

    private fun stepGpuGovernorVerification(
        gpuSpec: GpuSpec,
        cfg: GovernorConfig,
        nowMs: Long,
        parsed: ParsedGpufreqStatus
    ) {
        val at = gpuGovernorVerifyAtMs
        if (at <= 0L || nowMs < at) return
        val choice = gpuGovernorVerifyChoice ?: return
        val expectedIdx = lastWrittenGpuOppIndex.get() ?: gpuGovernorVerifyTargetIndex
        val liveFreq = parsed.freqKhz ?: 0L
        if (expectedIdx == null || liveFreq <= 0L) {
            // OPP not written yet or status has no frequency: check briefly, then give up on this verification.
            if (nowMs - at < 3_000L) return
            gpuGovernorVerifyAtMs = 0L
            return
        }
        val expectedOpp = gpuSpec.oppTable.firstOrNull { it.oppIndex == expectedIdx }
        if (expectedOpp == null) {
            gpuGovernorVerifyAtMs = 0L
            return
        }
        gpuGovernorVerifyAtMs = 0L
        val expectedFreq = expectedOpp.freqKhz
        val tolerance = maxOf(80_000L, expectedFreq / 12L)
        if (kotlin.math.abs(liveFreq - expectedFreq) <= tolerance) return
        val prev = gpuGovernorVerifyPrevious
        val msg = "GPU governor '$choice' did not follow requested OPP idx=$expectedIdx (${expectedFreq / 1000} MHz): live ${liveFreq / 1000} MHz"
        val prevOffered = !prev.isNullOrBlank() && prev.trim().lowercase() in gpuSpec.availableGovernors.map { it.lowercase() }
        if (GpuGovernorPolicy.mayAutoFallback(cfg.gpuBaseGovernor) && prevOffered &&
            prev!!.trim().lowercase() != choice.lowercase()
        ) {
            gpuAutoFallbackGovernor = prev.trim().lowercase()
            gpuGovernorWarning = BaseGovernorPolicy.WARN_GPU_FALLBACK
            gpuGovernorResolved = "auto fallback: ${prev.trim().lowercase()}"
            log(LogLevel.WARN, "GpuGov", "$msg; Auto falls back to '${prev.trim().lowercase()}'.")
        } else {
            gpuGovernorWarning = BaseGovernorPolicy.WARN_GPU_CLOCK_MISMATCH
            log(
                LogLevel.WARN,
                "GpuGov",
                "$msg; keeping '$choice' (${if (GpuGovernorPolicy.isSpecific(cfg.gpuBaseGovernor)) "user choice" else "no fallback governor"})."
            )
        }
    }

    private fun stepGpuStabilityTest(
        gpuSpec: GpuSpec,
        cfg: GovernorConfig,
        nowMs: Long,
        gpuLoadPct: Float,
        thermalCapped: Boolean,
        powerCapped: Boolean
    ) {
        val delta = if (gpuStabilityLastTickMs > 0L) {
            (nowMs - gpuStabilityLastTickMs).coerceIn(0L, 5_000L)
        } else 0L
        gpuStabilityLastTickMs = nowMs
        val overridesThisTick = gpuStabilityOverridesSinceTick
        gpuStabilityOverridesSinceTick = 0
        while (gpuOverrideTimes.isNotEmpty() && nowMs - gpuOverrideTimes.first() > GpuGovernorStabilityTest.TRIGGER_WINDOW_MS) {
            gpuOverrideTimes.removeFirst()
        }
        val auto = !GpuGovernorPolicy.isSpecific(cfg.gpuBaseGovernor)
        val path = gpuSpec.devfreqGovernorPath
        val available = gpuSpec.availableGovernors
        if (!auto || path == null || available.isEmpty()) {
            if (!auto) gpuStabilityOverridesSinceTick = 0
            return
        }
        val usable = GpuGovernorStabilityTest.isWindowUsable(
            screenOn = isScreenInteractive,
            sleepSaving = isSleepSaving,
            thermalCapped = thermalCapped,
            powerCapped = powerCapped,
            gpuLoadPct = gpuLoadPct
        )
        if (!gpuStabilityState.testing) {
            if (gpuStabilityState.done) return
            // A result saved for this exact kernel keeps being reused until the kernel changes.
            if (gpuStabilitySavedGovernor.isNotBlank() && gpuStabilitySavedKernel == gpuKernelRelease) {
                gpuStabilityState = gpuStabilityState.copy(done = true)
                return
            }
            if (gpuBootId.isNotBlank() && gpuBootId != "unknown" &&
                gpuStabilityTestedBootId.isNotBlank() && gpuStabilityTestedBootId == gpuBootId
            ) return
            if (!usable) return
            if (!GpuGovernorStabilityTest().shouldStart(gpuStabilityState, gpuOverrideTimes.toList(), nowMs, true)) return
            val candidates = GpuGovernorPolicy.stabilityCandidates(available)
            if (candidates.isEmpty()) {
                log(
                    LogLevel.INFO,
                    "GpuStability",
                    "Repeated GPU OPP overrides detected, but none of performance/dummy/simple_ondemand is offered (${available.joinToString()})."
                )
                gpuStabilityTestedBootId = gpuBootId
                persistGpuStabilityStore()
                gpuStabilityState = gpuStabilityState.copy(done = true)
                return
            }
            gpuStabilityTestedBootId = gpuBootId
            if (gpuStabilitySavedKernel != gpuKernelRelease) {
                // New kernel: drop the previous result before the test starts so a crash mid-test does not
                // leave a stale governor keyed to the old kernel or allow a second test in this boot.
                gpuStabilitySavedKernel = gpuKernelRelease
                gpuStabilitySavedGovernor = ""
                gpuStabilityResult = ""
            }
            persistGpuStabilityStore()
            val res = GpuGovernorStabilityTest().begin(candidates)
            gpuStabilityState = res.state
            log(
                LogLevel.INFO,
                "GpuStability",
                "GPU overrides >= ${GpuGovernorStabilityTest.TRIGGER_OVERRIDES} in ${GpuGovernorStabilityTest.TRIGGER_WINDOW_MS / 1000}s; " +
                    "testing ${candidates.joinToString()} for ${GpuGovernorStabilityTest.CANDIDATE_WINDOW_MS / 1000}s active each."
            )
            val cand = res.candidate
            if (cand != null) {
                log(LogLevel.INFO, "GpuStability", "Trying '$cand'.")
                submitGpuGovernorWrite(gpuSpec, cand, nowMs, "stability")
            }
            return
        }
        val res = GpuGovernorStabilityTest().step(gpuStabilityState, nowMs, delta, usable, overridesThisTick)
        gpuStabilityState = res.state
        when (res.action) {
            GpuGovernorStabilityTest.Action.APPLY_CANDIDATE -> {
                val cand = res.candidate
                if (cand != null) {
                    log(
                        LogLevel.INFO,
                        "GpuStability",
                        "Trying '$cand' for ${GpuGovernorStabilityTest.CANDIDATE_WINDOW_MS / 1000}s " +
                            "(previous done: ${res.state.results.entries.joinToString { "${it.key}=${it.value}" }})."
                    )
                    submitGpuGovernorWrite(gpuSpec, cand, nowMs, "stability")
                }
            }
            GpuGovernorStabilityTest.Action.FINISH -> {
                val chosen = res.candidate
                val resultsText = res.state.results.entries.joinToString(", ") { "${it.key}=${it.value}" }
                if (chosen != null) {
                    gpuStabilitySavedKernel = gpuKernelRelease
                    gpuStabilitySavedGovernor = chosen
                    gpuStabilityResult = "$chosen ($resultsText overrides)"
                    persistGpuStabilityStore()
                    log(
                        LogLevel.INFO,
                        "GpuStability",
                        "Stability test finished; chosen '$chosen' ($resultsText overrides). Saved for kernel '$gpuKernelRelease'."
                    )
                    submitGpuGovernorWrite(gpuSpec, chosen, nowMs, "stability")
                } else {
                    log(LogLevel.WARN, "GpuStability", "Stability test finished without a result.")
                }
            }
            GpuGovernorStabilityTest.Action.NONE -> {}
        }
    }

    private suspend fun applyCpuBaseGovernors(hw: HardwareSpec, cfg: GovernorConfig, announce: Boolean = true) {
        val options = if (hw.cpuPolicies.any { it.availableGovernors.isNotEmpty() }) {
            BaseGovernorPolicy.cpuOptions(hw.cpuPolicies.map { it.availableGovernors })
        } else emptyList()
        val choice = BaseGovernorPolicy.sanitize(cfg.cpuBaseGovernor, options)
        val specific = BaseGovernorPolicy.isSpecific(choice)
        var resolved = choice
        var warning = ""
        cpuGovernorWarning = ""
        for (policy in hw.cpuPolicies) {
            val availLower = policy.availableGovernors.map { it.lowercase() }
            val govPath = "${policy.path}/scaling_governor"
            val pinState = policyPinState.getOrPut(policy.policyId) { PolicyPinState() }
            pinState.maxOnly = false
            pinState.minWorksInPerformance = null
            pinState.pendingPerfMinCheckTargetKhz = null
            pinState.pendingPerfMinCheckAtMs = 0L
            pinState.perfStickFailCount = 0
            pinState.minRevertCount = 0
            pinState.perfUnavailable = false
            if (specific) {
                val target = choice
                pinState.maxOnly = target == "performance"
                if (target == "performance") pinState.minWorksInPerformance = false
                val ok = safeWriteCpuControlSync(govPath, target)
                if (ok) {
                    if (announce) {
                        log(LogLevel.INFO, "CpuPin", "policy${policy.policyId} governor -> $target (base governor, orig=${policy.origGovernor})")
                    }
                } else {
                    warning = BaseGovernorPolicy.WARN_CPU_WRITE_FAILED
                    log(
                        LogLevel.WARN,
                        "CpuPin",
                        "policy${policy.policyId}: base governor '$target' write failed; keeping choice and retrying after ${WriteRetryPolicy.FAST_RETRY_MS} ms."
                    )
                }
                if (target == "powersave") {
                    if (warning != BaseGovernorPolicy.WARN_CPU_WRITE_FAILED) {
                        warning = BaseGovernorPolicy.WARN_CPU_POWERSAVE_SLOW
                    }
                    log(LogLevel.WARN, "CpuPin", "policy${policy.policyId}: powersave base governor keeps the CPU slow; frequency control cannot raise it.")
                }
                resolved = target
            } else {
                val perfOk = ("performance" in availLower) && safeWriteCpuControlSync(govPath, "performance")
                if (perfOk) {
                    pinState.maxOnly = true
                    pinState.minWorksInPerformance = false
                    if (announce) log(LogLevel.INFO, "CpuPin", "policy${policy.policyId} governor -> performance (default; orig=${policy.origGovernor})")
                    resolved = "performance"
                    continue
                } else {
                    storage.setPerformancePinPolicy(policy.policyId, false)
                    if (announce) log(LogLevel.WARN, "CpuPin", "performance governor unavailable; back to min/max pinning.")
                }
                val powOk = safeWriteCpuControlSync(govPath, "powersave")
                if (powOk) {
                    if (announce) log(LogLevel.INFO, "Governor", "policy${policy.policyId} governor -> powersave (orig=${policy.origGovernor})")
                } else {
                    warning = BaseGovernorPolicy.WARN_CPU_WRITE_FAILED
                }
                resolved = "powersave"
            }
        }
        if (specific && warning == BaseGovernorPolicy.WARN_CPU_WRITE_FAILED) {
            cpuGovernorWarning = BaseGovernorPolicy.WARN_CPU_WRITE_FAILED
            cpuGovernorResolved = "pending: $choice"
        } else {
            cpuGovernorResolved = if (specific) "specific: $choice" else "auto: $resolved"
        }
        if (warning.isNotEmpty() && cpuGovernorWarning.isEmpty()) cpuGovernorWarning = warning
    }

    private suspend fun applyGpuGovernorOnStart(hw: HardwareSpec, cfg: GovernorConfig) {
        val gpu = hw.gpu
        val path = gpu.devfreqGovernorPath
        if (path == null) {
            if (gpu.discovered && gpu.availableGovernors.isEmpty()) {
                log(LogLevel.INFO, "GpuGov", "GPU devfreq governor node not found; fix-OPP control only.")
            }
            return
        }
        if (gpuOriginalGovernor.isNullOrBlank()) {
            gpuOriginalGovernor = gpu.devfreqGovernor?.trim()?.takeIf { it.isNotEmpty() }
                ?: rootShell.readFile(path)?.trim()?.takeIf { it.isNotEmpty() }
        }
        if (gpuActiveGovernor.isNullOrBlank()) {
            gpuActiveGovernor = rootShell.readFile(path)?.trim()?.takeIf { it.isNotEmpty() } ?: gpuOriginalGovernor
        }
        val desired = desiredGpuGovernor(cfg, gpu, null)
        if (desired != null && desired != gpuActiveGovernor) {
            lastGpuGovWriteMs = System.currentTimeMillis()
            val ok = safeWriteSysfs(path, desired)
            if (ok) {
                gpuActiveGovernor = desired
                lastGpuGovWriteMs = System.currentTimeMillis()
                failureLogThrottle.clear(path)
                if (gpuGovernorWarning == BaseGovernorPolicy.WARN_GPU_WRITE_FAILED) {
                    gpuGovernorWarning = ""
                }
            } else {
                gpuGovernorWarning = BaseGovernorPolicy.WARN_GPU_WRITE_FAILED
                gpuGovernorResolved = "pending: $desired"
                log(LogLevel.WARN, "GpuGov", "GPU governor '$desired' write failed at start; keeping choice and retrying.")
                return
            }
        }
        val auto = !GpuGovernorPolicy.isSpecific(cfg.gpuBaseGovernor)
        val active = gpuActiveGovernor.orEmpty()
        gpuGovernorResolved = when {
            !auto -> "specific: $active"
            gpuStabilitySavedGovernor.isNotBlank() && gpuStabilitySavedKernel == gpuKernelRelease && gpuStabilitySavedGovernor == active ->
                "auto (saved test): $active"
            gpuAutoFallbackGovernor == active -> "auto fallback: $active"
            else -> "auto: $active"
        }
        if (active.isNotBlank() && active != gpuOriginalGovernor) {
            log(LogLevel.INFO, "GpuGov", "GPU governor -> $active (${if (auto) "auto" else "specific: ${cfg.gpuBaseGovernor}"}, orig=${gpuOriginalGovernor ?: "unknown"}).")
        }
    }

    private fun onBaseGovernorConfigChanged(prev: GovernorConfig, next: GovernorConfig) {
        if (prev.cpuBaseGovernor == next.cpuBaseGovernor && prev.gpuBaseGovernor == next.gpuBaseGovernor) return
        if (prev.cpuBaseGovernor != next.cpuBaseGovernor) {
            policyPinState.clear()
            lastWrittenCpuFreq.clear()
            lastReassertMs.clear()
            lastDriftLogMs.clear()
            driftCount.clear()
            cpuGovernorWarning = ""
            controlCpuWriter.clearPending()
            staticReadDirty = true
            engineScope.launch {
                sleepMutex.withLock {
                    if (controlJob?.isActive == true && !isSleepSaving) {
                        applyCpuBaseGovernors(_hardwareSpec.value, _config.value)
                    }
                }
            }
        }
        if (prev.gpuBaseGovernor != next.gpuBaseGovernor) {
            gpuAutoFallbackGovernor = null
            gpuGovernorWarning = ""
            gpuGovernorVerifyAtMs = 0L
            gpuGovernorVerifyChoice = null
            gpuGovernorVerifyPrevious = null
            gpuGovernorVerifyTargetIndex = null
            gpuOverrideVerifier.reset()
            gpuOverrideTimes.clear()
            gpuStabilityOverridesSinceTick = 0
            gpuStabilityLastTickMs = 0L
            gpuStabilityState = if (GpuGovernorPolicy.isSpecific(next.gpuBaseGovernor)) {
                GpuGovernorStabilityTest.State(done = true)
            } else {
                GpuGovernorStabilityTest.State()
            }
            lastWrittenGpuOppIndex.set(null)
            controlGpuWriter.cancelKey("gpu_gov")
            engineScope.launch {
                sleepMutex.withLock {
                    if (controlJob?.isActive == true && !isSleepSaving) {
                        val hw = _hardwareSpec.value
                        val gpu = hw.gpu
                        val path = gpu.devfreqGovernorPath
                        if (path != null && gpu.availableGovernors.isNotEmpty()) {
                            if (gpuActiveGovernor.isNullOrBlank()) {
                                gpuActiveGovernor = gpu.devfreqGovernor ?: gpuOriginalGovernor
                            }
                            val desired = desiredGpuGovernor(_config.value, gpu, null)
                            if (desired != null && desired != gpuActiveGovernor) {
                                failedWriteCooldownUntil.remove(path)
                                lastGpuGovWriteMs = System.currentTimeMillis()
                                val ok = safeWriteSysfs(path, desired)
                                if (ok) {
                                    lastGpuGovWriteMs = System.currentTimeMillis()
                                    gpuActiveGovernor = desired
                                    if (gpuGovernorWarning == BaseGovernorPolicy.WARN_GPU_WRITE_FAILED) {
                                        gpuGovernorWarning = ""
                                    }
                                    gpuGovernorResolved = if (GpuGovernorPolicy.isSpecific(_config.value.gpuBaseGovernor)) {
                                        "specific: $desired"
                                    } else "auto: $desired"
                                    log(LogLevel.INFO, "GpuGov", "GPU governor -> $desired (from write time).")
                                } else {
                                    gpuGovernorWarning = BaseGovernorPolicy.WARN_GPU_WRITE_FAILED
                                    gpuGovernorResolved = "pending: $desired"
                                }
                            } else if (gpuActiveGovernor != null) {
                                if (gpuGovernorWarning == BaseGovernorPolicy.WARN_GPU_WRITE_FAILED) {
                                    gpuGovernorWarning = ""
                                }
                                gpuGovernorResolved = if (GpuGovernorPolicy.isSpecific(_config.value.gpuBaseGovernor)) {
                                    "specific: ${gpuActiveGovernor}"
                                } else "auto: ${gpuActiveGovernor}"
                            }
                        }
                    }
                }
            }
        }
    }

    private fun resolveGedGpuLoad(
        candidates: List<String>,
        batch: Map<String, String>,
        statusUtilFallback: Float?
    ): Pair<Float, String> {
        lockedGedLoadPath?.let { locked ->
            val v = SysfsParsers.parseGpuUtilPct(batch[locked].orEmpty())
            if (v != null) return v to locked
        }

        var firstValid: Pair<Float, String>? = null
        for (path in candidates) {
            val parsed = SysfsParsers.parseGpuUtilPct(batch[path].orEmpty()) ?: continue
            if (firstValid == null) firstValid = parsed to path
            val prev = gedLastValByPath[path]
            if (prev != null && prev != parsed) {
                gedChangedByPath[path] = true
                if (lockedGedLoadPath == null) {
                    lockedGedLoadPath = path
                    log(LogLevel.INFO, "GpuLoad", "Selected changing GED load node: $path")
                }
                gedLastValByPath[path] = parsed
                return parsed to path
            }
            gedLastValByPath[path] = parsed
        }

        if (firstValid != null) return firstValid
        return (statusUtilFallback ?: 0f) to (if (statusUtilFallback != null) "gpufreq_status" else "none")
    }

    private fun cpuPinQueueKey(policyPath: String): String = "cpu_pin:$policyPath"

    private fun recordWriteLatency(path: String, ms: Float, lane: WriteLane) {
        when (lane) {
            WriteLane.CONTROL_CPU -> writeLatCpu.add(ms)
            WriteLane.CONTROL_GPU -> writeLatGpu.add(ms)
            WriteLane.FALLBACK_SHELL -> writeLatOther.add(ms)
        }
        if (ms >= 150f) {
            val now = System.currentTimeMillis()
            if (now - lastSlowWriteLogMs >= 10_000L) {
                lastSlowWriteLogMs = now
                val laneTag = when (lane) {
                    WriteLane.CONTROL_CPU -> "control CPU"
                    WriteLane.CONTROL_GPU -> "control GPU"
                    WriteLane.FALLBACK_SHELL -> "fallback/normal shell"
                }
                log(LogLevel.WARN, "WriteLat", "Slow frequency write: ${ms.roundToInt()} ms [$path] ($laneTag)")
            }
        }
    }

    private fun logWriteLatency(nowMs: Long) {
        if (nowMs - lastLatLogMs < 30_000L) return
        lastLatLogMs = nowMs
        val c = writeLatCpu.summary()
        val g = writeLatGpu.summary()
        val o = writeLatOther.summary()
        if ((c?.count ?: 0) < 5 && (g?.count ?: 0) < 5 && (o?.count ?: 0) < 5) return
        fun txt(name: String, s: WriteLatencyTracker.Summary?): String? =
            if (s == null || s.count < 5) null else
                "$name n=${s.count} avg ${"%.1f".format(Locale.US, s.avgMs)} p50 ${"%.1f".format(Locale.US, s.p50Ms)} p90 ${"%.1f".format(Locale.US, s.p90Ms)} max ${"%.1f".format(Locale.US, s.maxMs)} ms"
        val cpuStats = controlCpuWriter.stats()
        val gpuStats = controlGpuWriter.stats()
        val statsSuffix = buildList {
            if (cpuStats.coalesced > 0 || cpuStats.fallbacks > 0 || cpuStats.dropped > 0) {
                add("cpuQ(coalesced=${cpuStats.coalesced}, fallback=${cpuStats.fallbacks}, dropped=${cpuStats.dropped})")
            }
            if (gpuStats.coalesced > 0 || gpuStats.fallbacks > 0 || gpuStats.dropped > 0) {
                add("gpuQ(coalesced=${gpuStats.coalesced}, fallback=${gpuStats.fallbacks}, dropped=${gpuStats.dropped})")
            }
        }.joinToString(" ")
        val line = listOfNotNull(
            txt("control CPU", c),
            txt("control GPU", g),
            txt("fallback/other shell", o)
        ).joinToString(" | ")
        val extra = if (statsSuffix.isNotEmpty()) " [$statsSuffix]" else ""
        log(LogLevel.INFO, "WriteLat", "Write time (recent writes): $line$extra")
    }

    /** Synchronous CPU control write (e.g. scaling_governor mode check) using ControlCpu FastWriter first with RootShell fallback. */
    private suspend fun safeWriteCpuControlSync(path: String, value: String): Boolean {
        val now = System.currentTimeMillis()
        if (!shouldAttemptWrite(path, now)) return false
        val t0 = System.nanoTime()
        val codes = if (!controlCpuFastWriter.isDisabled) controlCpuFastWriter.write(listOf(path to value)) else null
        if (codes != null && codes.isNotEmpty() && codes[0] == 0) {
            recordWriteLatency(path, (System.nanoTime() - t0) / 1_000_000f, WriteLane.CONTROL_CPU)
            markStaticDirtyIfPolicy(path)
            markGpuGovernorPathDirty(path)
            failureLogThrottle.clear(path)
            return true
        }
        val res = rootShell.writeSysfs(path, value)
        recordWriteLatency(path, (System.nanoTime() - t0) / 1_000_000f, WriteLane.FALLBACK_SHELL)
        if (!res.isSuccess) {
            val delay = WriteRetryPolicy.retryDelayMs(path)
            failedWriteCooldownUntil[path] = now + delay
            if (failureLogThrottle.shouldLog(path, now)) {
                log(LogLevel.ERROR, "SysfsWrite", "Write failed [$path <- $value] (retry after $delay ms): ${res.error ?: res.stdout}")
            }
            return false
        }
        markStaticDirtyIfPolicy(path)
        markGpuGovernorPathDirty(path)
        failureLogThrottle.clear(path)
        return true
    }


    private suspend fun writeCpuPinnedFreq(policyPath: String, targetKhz: Long, raising: Boolean, shell: RootShell = rootShell): Boolean {
        val freqStr = targetKhz.toString()
        val maxPath = "$policyPath/scaling_max_freq"
        val minPath = "$policyPath/scaling_min_freq"
        // One root round trip, same order as before: raise = max then min, lower = min then max.
        val writes = if (raising) listOf(maxPath to freqStr, minPath to freqStr)
        else listOf(minPath to freqStr, maxPath to freqStr)
        return safeWriteSysfsOrdered(writes, shell).all { it }
    }

    private fun shouldAttemptWrite(path: String, nowMs: Long): Boolean {
        val cooldownUntil = failedWriteCooldownUntil[path] ?: 0L
        return nowMs >= cooldownUntil
    }

    /** Batched [safeWriteSysfs]: per-path cooldown, logging and failure handling are unchanged. */
    private suspend fun safeWriteSysfsOrdered(writes: List<Pair<String, String>>, shell: RootShell = rootShell): List<Boolean> {
        val now = System.currentTimeMillis()
        // Decide once: another coroutine can set a cooldown while we run, and re-checking
        // afterwards would shift which result belongs to which write.
        val allowed = writes.map { shouldAttemptWrite(it.first, now) }
        val attempt = writes.filterIndexed { i, _ -> allowed[i] }
        if (attempt.isEmpty()) return writes.map { false }
        val t0 = System.nanoTime()
        val results = shell.writeSysfsOrdered(attempt)
        recordWriteLatency(attempt.first().first, (System.nanoTime() - t0) / 1_000_000f, WriteLane.FALLBACK_SHELL)
        var n = 0
        return writes.mapIndexed { i, w ->
            if (!allowed[i]) return@mapIndexed false
            val res = results[n++]
            if (!res.isSuccess) {
                val delay = WriteRetryPolicy.retryDelayMs(w.first)
                failedWriteCooldownUntil[w.first] = now + delay
                if (failureLogThrottle.shouldLog(w.first, now)) {
                    log(LogLevel.ERROR, "SysfsWrite", "Write failed [${w.first} <- ${w.second}] (retry after $delay ms): ${res.error ?: res.stdout}")
                }
                false
            } else {
                markStaticDirtyIfPolicy(w.first)
                markGpuGovernorPathDirty(w.first)
                failureLogThrottle.clear(w.first)
                true
            }
        }
    }

    private suspend fun safeWriteSysfs(path: String, value: String, shell: RootShell = rootShell): Boolean {
        val now = System.currentTimeMillis()
        if (!shouldAttemptWrite(path, now)) return false

        val t0 = System.nanoTime()
        val res = shell.writeSysfs(path, value)
        recordWriteLatency(path, (System.nanoTime() - t0) / 1_000_000f, WriteLane.FALLBACK_SHELL)
        if (!res.isSuccess) {
            val delay = WriteRetryPolicy.retryDelayMs(path)
            failedWriteCooldownUntil[path] = now + delay
            if (failureLogThrottle.shouldLog(path, now)) {
                log(LogLevel.ERROR, "SysfsWrite", "Write failed [$path <- $value] (retry after $delay ms): ${res.error ?: res.stdout}")
            }
            return false
        }
        markStaticDirtyIfPolicy(path)
        markGpuGovernorPathDirty(path)
        failureLogThrottle.clear(path)
        return true
    }

    private fun markGpuGovernorPathDirty(path: String) {
        if (path.endsWith("/governor") && path.contains("/devfreq/")) staticReadDirty = true
    }

    fun updateConfig(markMidSession: Boolean = true, transform: (GovernorConfig) -> GovernorConfig) {
        val prev: GovernorConfig
        val next: GovernorConfig
        synchronized(configUpdateLock) {
            prev = _config.value
            // The classic overlay replaces the Minimal one, however it was switched on.
            next = transform(prev).let { if (it.overlayEnabled && it.overlayMinimal) it.copy(overlayMinimal = false) else it }
            if (prev == next) return
            _config.value = next
            storage.saveConfigDebounced(next)
        }
        if (markMidSession && metrics.recording.value && isTuningConfigChange(prev, next)) {
            metrics.recordMidSessionConfigChange()
        }
        if (prev.modeOverride != next.modeOverride) {
            _telemetry.update { it.copy(modeOverride = next.modeOverride) }
        }
        onBaseGovernorConfigChanged(prev, next)

        if (prev.batteryEstimationEnabled != next.batteryEstimationEnabled ||
            prev.batteryDesignCapacityOverrideMah != next.batteryDesignCapacityOverrideMah
        ) {
            batteryEstimator.updateConfig(next.batteryEstimationEnabled, next.batteryDesignCapacityOverrideMah)
        }


        if (prev.gameThreadController.enabled && !next.gameThreadController.enabled) {
            gameThreadRuntime.reset()
        }

        val priorityWasOn = prev.hwcPriorityEnabled || prev.bgUserDemoteEnabled || prev.systemUiPriorityEnabled
        val priorityNowOn = next.hwcPriorityEnabled || next.bgUserDemoteEnabled || next.systemUiPriorityEnabled
        val priorityFeatureDisabled =
            (prev.hwcPriorityEnabled && !next.hwcPriorityEnabled) ||
                (prev.bgUserDemoteEnabled && !next.bgUserDemoteEnabled) ||
                (prev.systemUiPriorityEnabled && !next.systemUiPriorityEnabled)
        val prioritySettingChanged =
            prev.hwcPriorityEnabled != next.hwcPriorityEnabled ||
                prev.bgUserDemoteEnabled != next.bgUserDemoteEnabled ||
                prev.hwcPriorityNice != next.hwcPriorityNice ||
                prev.bgUserDemoteNice != next.bgUserDemoteNice ||
                prev.systemUiPriorityEnabled != next.systemUiPriorityEnabled ||
                prev.systemUiPriorityNice != next.systemUiPriorityNice
        if (priorityWasOn && !priorityNowOn) {
            // Restore FramePacer first so the priority controller/HWC see every thread without a FramePacer claim.
            priorityJob?.cancel()
            priorityJob = null
            engineScope.launch {
                framePacer.restoreAll("priority controller toggled off")
                foregroundPriority.restoreAll()
            }
        } else if (priorityFeatureDisabled) {
            // Any feature switched off: cancel the in-flight run and restore everything first, then let the
            // next tick re-apply whatever remains enabled.
            priorityJob?.cancel()
            priorityJob = null
            engineScope.launch {
                foregroundPriority.restoreAll()
                foregroundPriority.onEnabled()
            }
        } else if (priorityNowOn && prioritySettingChanged) {
            engineScope.launch { foregroundPriority.onEnabled() }
        }

        if (prev.framePacerEnabled && !next.framePacerEnabled) {
            framePacerJob?.cancel()
            framePacerJob = null
            engineScope.launch { framePacer.restoreAll("switched off") }
        } else if (next.framePacerEnabled &&
            ((prev.framePacerUclamp && !next.framePacerUclamp) ||
                (prev.framePacerAffinity && !next.framePacerAffinity))
        ) {
            // Re-apply clean originals rather than leaving uclamp/affinity boosts from the old setting.
            engineScope.launch { framePacer.restoreAll("sub-feature switched off") }
        }

        if (prev.launcherPinEnabled && !next.launcherPinEnabled) {
            engineScope.launch { launcherPinner.releaseAll() }
        }

        if (controlJob?.isActive == true) {
            if (!next.screenOffSavingEnabled) {
                sleepWatcherJob?.cancel()
                sleepWatcherJob = null
                if (isSleepSaving) {
                    engineScope.launch {
                        exitSleepSaving(SleepWakeReason.DISABLED)
                    }
                }
            } else if (!isScreenInteractive) {
                val screenCfgChanged =
                    prev.screenOffSavingEnabled != next.screenOffSavingEnabled ||
                        prev.screenOffDelaySec != next.screenOffDelaySec ||
                        prev.screenOffExemptMusic != next.screenOffExemptMusic ||
                        prev.screenOffExemptCharging != next.screenOffExemptCharging
                if (screenCfgChanged) {
                    if (isSleepSaving && isSleepExempt(next)) {
                        engineScope.launch {
                            exitSleepSaving(SleepWakeReason.EXEMPT)
                        }
                    }
                    if (!isSleepSaving || !prev.screenOffSavingEnabled) {
                        scheduleScreenOffWatcher()
                    }
                }
            }
        }
    }

    fun cycleModeOverride() {
        updateConfig { cfg ->
            val next = when (cfg.modeOverride) {
                ModeOverride.AUTO -> ModeOverride.FORCE_GAME
                ModeOverride.FORCE_GAME -> ModeOverride.FORCE_NORMAL
                ModeOverride.FORCE_NORMAL -> ModeOverride.AUTO
            }
            log(LogLevel.INFO, "Mode", "Mode override -> ${next.name}")
            cfg.copy(modeOverride = next)
        }
    }

    fun setProtectFromKill(enabled: Boolean) {
        updateConfig { it.copy(protectFromKillEnabled = enabled) }
        if (!enabled) {
            processProtection.clearStopFlagSynchronously()
        }
        val running = _telemetry.value.isRunning
        engineScope.launch(Dispatchers.IO) {
            processProtection.applyAndVerify(enabled = enabled, watchServiceAlive = enabled && running)
        }
    }

    fun reverifyProtection() {
        val cfg = _config.value
        val running = _telemetry.value.isRunning
        engineScope.launch(Dispatchers.IO) {
            processProtection.applyAndVerify(
                enabled = cfg.protectFromKillEnabled,
                watchServiceAlive = cfg.protectFromKillEnabled && running
            )
        }
    }

    fun stopProtectionWatchdogAsync() {
        processProtection.clearStopFlagSynchronously()
        engineScope.launch(Dispatchers.IO) {
            processProtection.stopWatchdog()
        }
    }

    fun saveNamedPreset(name: String) {
        val cleanName = name.trim()
        if (cleanName.isBlank()) return
        val newPreset = PresetItem(
            id = "user_${System.currentTimeMillis()}",
            name = cleanName,
            builtIn = false,
            config = _config.value.withoutThreadHistory()
        )
        val updated = _presets.value + newPreset
        _presets.value = updated
        storage.saveUserPresets(updated)
        log(LogLevel.INFO, "Presets", "Saved preset '$cleanName'.")
    }

    fun loadPreset(preset: PresetItem) {
        val previous = _config.value
        val populated = storage.populateDefaultsForHardware(preset.config.copy(gameHud = _config.value.gameHud).withFpsPillOf(_config.value).withThreadHistoryOf(_config.value), _hardwareSpec.value)
        val prevMode = _config.value.modeOverride
        _config.value = populated
        storage.saveConfig(populated)
        onBaseGovernorConfigChanged(previous, populated)
        if (metrics.recording.value) metrics.recordMidSessionConfigChange()
        if (prevMode != populated.modeOverride) {
            _telemetry.update { it.copy(modeOverride = populated.modeOverride) }
        }
        log(LogLevel.INFO, "Presets", "Loaded preset '${preset.name}'.")
    }

    /**
     * v7.4.2: applies only the performance part of a preset (CPU/GPU ranges for both modes, power and
     * temperature throttle, poll interval). Unlike [loadPreset] it leaves overlay settings, the game list,
     * refresh-rate and every other setting untouched. Used by the GT Boost HUD level selector.
     */
    fun applyPresetPerformanceOnly(preset: PresetItem) {
        val p = preset.config
        updateConfig {
            it.copy(
                pollIntervalMs = p.pollIntervalMs,
                gameMode = p.gameMode,
                normalMode = p.normalMode,
                powerThrottle = p.powerThrottle,
                tempThrottle = p.tempThrottle
            )
        }
        log(LogLevel.INFO, "Presets", "Applied performance level '${preset.name}' (performance settings only).")
    }

    fun deletePreset(preset: PresetItem) {
        if (preset.builtIn) return
        val updated = _presets.value.filterNot { it.id == preset.id }
        _presets.value = updated
        storage.saveUserPresets(updated)
        log(LogLevel.INFO, "Presets", "Deleted preset '${preset.name}'.")
    }

    fun applyImportedData(importedConfig: GovernorConfig, importedPresets: List<PresetItem>) {
        val previous = _config.value
        val populated = storage.populateDefaultsForHardware(importedConfig.withThreadHistoryOf(_config.value), _hardwareSpec.value)
        val prevMode = _config.value.modeOverride
        _config.value = populated
        storage.saveConfig(populated)
        onBaseGovernorConfigChanged(previous, populated)
        if (metrics.recording.value) metrics.recordMidSessionConfigChange()
        if (importedPresets.isNotEmpty()) {
            val existingUser = _presets.value.filter { !it.builtIn }
            val merged = _presets.value.filter { it.builtIn } + existingUser + importedPresets.filter { !it.builtIn }
            _presets.value = merged.distinctBy { it.id }
            storage.saveUserPresets(_presets.value)
        }
        if (prevMode != populated.modeOverride) {
            _telemetry.update { it.copy(modeOverride = populated.modeOverride) }
        }
        storage.importedAppControl?.let { imported -> appControl.update { imported } }
        log(LogLevel.INFO, "Import", "Imported JSON configuration (${importedPresets.size} custom preset(s)).")
    }

    fun clearLogs() {
        synchronized(logLock) {
            logRing.clear()
            logLastFlushMs = 0L
            logFlushScheduled = false
            _logs.value = emptyList()
        }
    }

    private fun flushLogs() {
        synchronized(logLock) {
            logFlushScheduled = false
            logLastFlushMs = System.currentTimeMillis()
            _logs.value = ArrayList(logRing)
        }
    }

    fun log(level: LogLevel, tag: String, message: String) {
        val entry = LogEntry(
            id = logIdSeq.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = message
        )
        val waitMs = synchronized(logLock) {
            if (logRing.size >= 400) logRing.removeLast()
            logRing.addFirst(entry)
            val now = System.currentTimeMillis()
            val since = now - logLastFlushMs
            if (since >= LOG_FLUSH_MIN_INTERVAL_MS) {
                logLastFlushMs = now
                logFlushScheduled = false
                _logs.value = ArrayList(logRing)
                -1L
            } else if (logFlushScheduled) {
                -1L
            } else {
                logFlushScheduled = true
                LOG_FLUSH_MIN_INTERVAL_MS - since
            }
        }
        if (waitMs < 0L) return
        if (!engineScope.isActive) {
            flushLogs()
            return
        }
        try {
            engineScope.launch {
                kotlinx.coroutines.delay(waitMs)
                flushLogs()
            }
        } catch (_: Throwable) {
            flushLogs()
        }
    }

    private fun resetLoopState() {
        prevCpuTicks = emptyMap()
        pollState = PollPolicy.State()
        pollNextIntervalMs = 0L
        pollStretchLogged = false
        pollLastLogMs = 0L
        prevRawClusterLoad.clear()
        smoothedClusterLoad.clear()
        smoothedCoreLoad.clear()
        smoothedTotalCpuLoad = 0f
        smoothedGpuLoad = 0f
        controlCpuWriter.clearPending()
        controlGpuWriter.clearPending()
        lastWrittenCpuFreq.clear()
        lastReassertMs.clear()
        lastDriftLogMs.clear()
        policyPinState.clear()
        lastWrittenGpuOppIndex.set(null)
        failedWriteCooldownUntil.clear()
        gedLastValByPath.clear()
        gedChangedByPath.clear()
        lockedGedLoadPath = null
        wattWindow.clear()
        liveWattsEma = 0f
        currentPowerCapPct = 100f
        splitWasWanted = false
        splitCpuParts = 0
        ramPinned = false
        ramOrigMinHz = 0L
        lastRamReassertMs = 0L
        latchedPeakTempC = 0f
        thermalGate.reset()
        floorBook.reset()
        lastControlTickMs = 0L
        currentChangeWindowStartMs = 0L
        currentChangeReads = 0
        currentChangeCount = 0
        currentChangeLastValue = null
        currentChangeLastAtMs = 0L
        currentChangeMinGapMs = Long.MAX_VALUE
        currentChangeMaxGapMs = 0L
        batteryTruthModel.reset()
        currentTempCpuCapPct = 100f
        currentTempGpuCapPct = 100f
        sysTempCpuCapPct = 100f
        sysTempGpuCapPct = 100f
        arbiterState = ThermalArbiter.State()
        heatPredictor.reset()
        floorHold.reset()
        floorEasing = false
        heatZone = com.example.model.HeatZone.NONE
        heatPressure = 0f
        burstEndTimeMs = 0L
        gpuBurstEndTimeMs = 0L
        gpuSpikeDetectorState = GpuSpikeDetector.State()
        gpuOverrideVerifier.resetAll()
        gpuOverrideTimes.clear()
        gpuStabilityOverridesSinceTick = 0
        gpuStabilityLastTickMs = 0L
        gpuStabilityState = GpuGovernorStabilityTest.State()
        gpuGovernorVerifyAtMs = 0L
        gpuGovernorVerifyChoice = null
        gpuGovernorVerifyPrevious = null
        gpuGovernorVerifyTargetIndex = null
        gpuAutoFallbackGovernor = null
        lastGpuGovWriteMs = 0L
        gpuSleepGovernorSwitched = false
        gpuSleepGovernorSaved = null
        stretchProbeUnavailableLogged = false
        stretchBaselineGpuLoadPct = null
        while (touchWake.tryReceive().isSuccess) { /* drain */ }
        cpuGovernorWarning = ""
        gpuGovernorWarning = ""
        cpuGovernorResolved = ""
        gpuGovernorResolved = ""
        failureLogThrottle.clearAll()
        stableBatteryState = BatteryState.UNKNOWN
        candidateBatteryState = BatteryState.UNKNOWN
        candidateBatterySinceMs = 0L
        learnedDischargeSign = 0
        dischargeSignScore = 0
        smoothedChargeWatts = 0f
        lastSlowBattSysfsReadMs = 0L
        lastBatteryCheckMs = 0L
        gameThreadRuntime.reset()
        cachedResolveCfgRef = null
        cachedResolvePkg = ""
        cachedEffectiveGameProfile = null
        lastAutoTunePrepPkg = ""
        // v6.0.0: a (re)started control loop starts with fresh numbers and without stale read caches.
        profiler.reset()
        _profilerStatus.value = TickProfilerSnapshot()
        staticFiles.clear()
        lastStaticReadAtMs = 0L
        staticReadDirty = true
        bgScanPaused = false
        lastBgSkipCountedMs = 0L
        helperReadFailures = 0
        helperReadGivenUp = false
        helperReadAnnounced = false
        readPathsCache = null
    }

    private fun installCrashRestoreHook() {
        if (crashHookInstalled) return
        crashHookInstalled = true
        defaultCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                framePacer.restoreBlockingOnCrash()
            } catch (_: Throwable) {
            }
            try {
                val backup = storage.loadOriginalHardwareBackup()
                if (backup != null) {
                    val cmds = mutableListOf<String>()
                    backup.cpus.forEach { c ->
                        cmds.add("printf '%s' '${c.maxFreqKhz}' > '${c.policyPath}/scaling_max_freq'")
                        cmds.add("printf '%s' '${c.minFreqKhz}' > '${c.policyPath}/scaling_min_freq'")
                        cmds.add("printf '%s' '${c.governor}' > '${c.policyPath}/scaling_governor'")
                    }
                    backup.fixOppPath?.let { cmds.add("printf '%s' '${GpuNodes.releaseValue(it)}' > '$it'") }
                    val gpuGovPath = backup.gpuGovernorPath
                    val gpuGovOrig = backup.gpuOriginalGovernor
                    if (!gpuGovPath.isNullOrBlank() && !gpuGovOrig.isNullOrBlank()) {
                        cmds.add("printf '%s' '$gpuGovOrig' > '$gpuGovPath'")
                    }
                    rootShell.writeSysfsBlocking(cmds)
                    storage.clearOriginalHardwareBackup()
                }
            } catch (_: Throwable) {
            } finally {
                defaultCrashHandler?.uncaughtException(thread, throwable)
            }
        }
    }
}
