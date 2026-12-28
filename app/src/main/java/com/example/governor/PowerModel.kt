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

import com.example.model.BatteryState
import com.example.model.HardwareSpec
import com.example.model.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

data class ComponentFreqCurvePoint(
    val freqMhz: Int,
    val predictedMw: Float,
    val confidencePct: Float,
    val samples: Int
)

data class ComponentPowerSummary(
    val componentId: String,
    val displayName: String,
    val liveFreqMhz: Int,
    val liveUtilPct: Float,
    val livePredictedMw: Float,
    val liveConfidencePct: Float,
    val curvePoints: List<ComponentFreqCurvePoint>
)

data class PowerModelUiSnapshot(
    val totalSamples: Long = 0L,
    val overallConfidencePct: Float = 0f,
    val scenariosLearned: Int = 0,
    val lastSavedMs: Long = 0L,
    val baselineMw: Float = 650f,
    val liveMeasuredMw: Float = 0f,
    val liveEstimatedMw: Float = 0f,
    val liveErrorPct: Float = 0f,
    val activeScenario: String = "idle",
    val batteryState: BatteryState = BatteryState.DISCHARGING,
    val components: List<ComponentPowerSummary> = emptyList()
)

data class ModelStorageStats(val samples: Long, val buckets: Int, val scenarios: Int, val bytes: Long)

/**
 * On-device learned power model and efficiency governor helper.
 *
 * Algorithm:
 *   Total device discharge power is modeled additively as:
 *     P_pred(mW) = baselineMw + sum_i w[component_i, freq_i, utilBand_i]
 *
 *   Training runs on a ~1 Hz background coroutine using preallocated primitive staging buffers:
 *   - Sample filtering drops charging, screen-off sleep, invalid/zero wattage, transient frequency/load
 *     jumps (>40% clock/load delta across 1 s), and rolling-MAD outliers.
 *   - Online Projected Regularized LMS updates `baselineMw` and active bucket weights `w[k]` with
 *     normalized step size `lr / (1 + k)`, non-negative clamping, gentle L2 shrinkage toward a weak
 *     physical prior when a bucket has few samples, and exponential sample-count decay (`0.9995`)
 *     so the model continuously adapts over device lifetime.
 *   - Global weights are paired with a bounded cross-scenario overlay (max 24 scenarios, LRU evicted)
 *     and blended smoothly by bucket confidence (0..100%).
 */
class PowerModel(
    private val storageFile: File,
    private val onLog: (LogLevel, String, String) -> Unit = { _, _, _ -> }
) {

    companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_CLUSTERS = 8
        const val MAX_SCENARIOS = 24
        const val MAX_GLOBAL_BUCKETS = 1024
        const val MAX_SCENARIO_BUCKETS = 384
        const val MAX_FILE_BYTES = 1536 * 1024
        const val MAX_COUNT = 1_000_000_000L
        private const val MAX_RAW_COUNT = 1_000_000
        /** v4.0.6 faster learning: confidence curve time constant in samples (was 16: ~60% at 14 samples, now ~60% at 8). */
        private const val CONF_TAU_SAMPLES = 9f
        /** Share of the neighbour's confidence a never-visited frequency inherits when its power is interpolated (was 0.45). */
        private const val INTERP_CONF_FACTOR = 0.7f

        fun utilBand(utilPct: Float): Int = when {
            utilPct < 10f -> 0
            utilPct < 25f -> 1
            utilPct < 50f -> 2
            utilPct < 75f -> 3
            else -> 4
        }

        fun bandMidUtil(band: Int): Float = when (band) {
            0 -> 5f
            1 -> 17.5f
            2 -> 37.5f
            3 -> 62.5f
            else -> 87.5f
        }

        fun scenarioKeyFor(fgPkg: String, isGame: Boolean, isInteractive: Boolean): String {
            if (!isInteractive) return "idle"
            if (fgPkg.isBlank() || fgPkg == "com.android.systemui") return "idle"
            return if (isGame) "game:$fgPkg" else fgPkg
        }
    }

    private data class BucketStats(
        var powerMw: Float,
        var effSamples: Float = 0f,
        var rawCount: Int = 0,
        var penaltyFactor: Float = 1f,
        var lastSeenMs: Long = 0L
    )

    private data class ScenarioData(
        val key: String,
        var lastAccessMs: Long,
        var sampleCount: Long = 0L,
        val buckets: MutableMap<Long, BucketStats> = HashMap()
    )

    private data class ComponentMeta(
        val index: Int,
        val componentId: String,
        val displayName: String,
        val isGpu: Boolean,
        val freqsMhz: IntArray,
        val maxFreqMhz: Int,
        val coreCount: Int
    )

    private class TickStagingSlot {
        var seq: Long = 0L
        var timestampMs: Long = 0L
        var watts: Float = 0f
        var isCharging: Boolean = false
        var batteryState: BatteryState = BatteryState.DISCHARGING
        var isInteractive: Boolean = true
        var isSleepSaving: Boolean = false
        var isGame: Boolean = false
        var fgPkg: String = ""
        var fps: Float = -1f
        var clusterCount: Int = 0
        val clusterPolicyIds = IntArray(MAX_CLUSTERS)
        val clusterFreqMhz = IntArray(MAX_CLUSTERS)
        val clusterUtilPct = FloatArray(MAX_CLUSTERS)
        val clusterCoreCounts = IntArray(MAX_CLUSTERS)
        var gpuAvailable: Boolean = false
        var gpuFreqMhz: Int = 0
        var gpuUtilPct: Float = 0f
    }


    private val stageLock = Any()
    private val staging = TickStagingSlot()
    private var lastProcessedSeq = 0L

    private val modelLock = Any()

    // v5.5.3: prediction memo. The control loop asks for the same component/frequency/load several times per tick
    // (power split, then every smooth-limiter ladder step). A hit returns the same immutable Pair, so it costs no model
    // work and no allocation. Entries are valid only for the [predGen] they were stored under: every place that changes
    // what predictPowerMw can return (hardware spec, reset, load, backoff penalty) calls bumpPredGen()
    // inside modelLock, and the engine also calls invalidatePredictionCache() at the start of every control tick, so
    // nothing is ever reused across ticks. Guarded by modelLock like the model itself.
    private val predCacheSize = 128
    private val predComp = arrayOfNulls<String>(predCacheSize)
    private val predScen = arrayOfNulls<String>(predCacheSize)
    private val predFreq = IntArray(predCacheSize)
    private val predUtilBits = IntArray(predCacheSize)
    private val predGenAt = IntArray(predCacheSize)
    private val predVal = arrayOfNulls<Pair<Float, Float>>(predCacheSize)
    private var predGen = 1

    /** Must be called with [modelLock] held. */
    private fun bumpPredGen() {
        predGen++
    }

    /** v5.5.3: called by the engine at the start of every control tick; drops all memoized predictions. */
    fun invalidatePredictionCache() {
        synchronized(modelLock) { predGen++ }
    }
    private val componentIdToIndex = HashMap<String, Int>()
    private val componentMetaById = LinkedHashMap<String, ComponentMeta>()
    private val globalBuckets = HashMap<Long, BucketStats>()
    private val scenarios = LinkedHashMap<String, ScenarioData>()

    private var calibrated: CalibratedBase? = null
    private var baselineMw: Float = 650f
    private var totalSamples: Long = 0L
    private var dirty: Boolean = false
    private var lastSavedMs: Long = 0L

    private var recentAbsErrorPctEma = -1f
    private var recentErrorSamples = 0

    // Live diagnostics (updated at ~1 Hz)
    private var liveMeasuredMw = 0f
    private var liveEstimatedMw = 0f
    private var liveActiveScenario = "idle"
    private var lastTrainBatteryState = BatteryState.DISCHARGING
    private val liveCompFreqMhz = HashMap<String, Int>()
    private val liveCompUtilPct = HashMap<String, Float>()

    @Volatile
    private var uiVisible: Boolean = false
    @Volatile
    private var controlNeedsSamples = false
    private val samplerWanted = MutableStateFlow(false)
    private var samplerJob: Job? = null
    private var appScope: CoroutineScope? = null

    private val _uiSnapshot = MutableStateFlow(PowerModelUiSnapshot())
    val uiSnapshot: StateFlow<PowerModelUiSnapshot> = _uiSnapshot.asStateFlow()

    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
        updateSamplerWanted()
        if (visible) {
            refreshUiSnapshotNow()
        }
    }

    /** The orchestrator reads [recentErrorPct], so sampling must also run while it is on. */
    fun setControlNeedsSamples(needed: Boolean) {
        if (needed == controlNeedsSamples) return
        controlNeedsSamples = needed
        updateSamplerWanted()
    }

    @Synchronized
    private fun updateSamplerWanted() {
        val wanted = uiVisible || controlNeedsSamples
        // An error figure from before a pause is stale: collect fresh samples before trusting it again.
        if (wanted && !samplerWanted.value) synchronized(modelLock) { recentErrorSamples = 0 }
        samplerWanted.value = wanted
    }

    fun start(scope: CoroutineScope) {
        appScope = scope
        if (samplerJob?.isActive == true) return
        samplerJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                samplerWanted.first { it }
                delay(1_000L)
                processLatestSampleIfDue()
            }
        }
    }

    /**
     * Makes a measured calibration the base of the model (null = none). [fresh] = just measured, so its idle
     * average also replaces the learned baseline.
     */
    fun setCalibration(base: CalibratedBase?, fresh: Boolean) {
        synchronized(modelLock) {
            bumpPredGen()
            calibrated = base
            if (base != null && (fresh || totalSamples == 0L)) {
                baselineMw = base.idleMw.coerceIn(150f, 3500f)
                if (fresh) dirty = true
            }
        }
        if (uiVisible) refreshUiSnapshotNow()
    }

    private var jointLoad = false

    fun calibrationBase(): CalibratedBase? = synchronized(modelLock) { calibrated }

    val hasCalibration: Boolean get() = synchronized(modelLock) { calibrated != null }

    /** The app sets this false: a calibrated part then uses the calibration only, not old learned samples. */
    @Volatile
    var blendLearnedIntoCalibration = true

    /** True while CPU and GPU are both busy, so the measured combined correction applies. */
    fun setJointLoad(joint: Boolean) {
        synchronized(modelLock) {
            if (joint == jointLoad) return
            jointLoad = joint
            bumpPredGen()
        }
    }

    fun storageStats(): ModelStorageStats = synchronized(modelLock) {
        ModelStorageStats(
            totalSamples, globalBuckets.size + scenarios.values.sumOf { it.buckets.size }, scenarios.size,
            if (storageFile.isFile) storageFile.length() else 0L
        )
    }

    private fun calibratedCurveLocked(component: String): CalibratedCurve? =
        calibrated?.curves?.get(component)?.takeIf { it.isUsable }

    /** Calibrated prior, moved towards learned samples only as far as those are trusted. */
    private fun calibratedPredictLocked(
        curve: CalibratedCurve, key: Long, freqMhz: Int, prior: Float, scenarioKey: String
    ): Pair<Float, Float> {
        if (!blendLearnedIntoCalibration) return prior to (curve.at(freqMhz).second * 100f).coerceIn(0f, 100f)
        val (learned, conf01) = predictBucketMwLocked(key, prior, scenarioKey)
        return (prior + (learned - prior) * conf01) to (max(conf01, curve.at(freqMhz).second) * 100f).coerceIn(0f, 100f)
    }

    fun updateHardwareSpec(hw: HardwareSpec) {
        synchronized(modelLock) {
            bumpPredGen()
            val freshOrder = LinkedHashMap<String, ComponentMeta>()
            for (p in hw.cpuPolicies) {
                val id = "cpu_${p.policyId}"
                val freqsMhz = p.availableFreqsKhz
                    .map { (it / 1000L).toInt() }
                    .filter { it > 0 }
                    .distinct()
                    .sorted()
                    .toIntArray()
                val idx = getOrAssignCompIndexLocked(id)
                freshOrder[id] = ComponentMeta(
                    index = idx,
                    componentId = id,
                    displayName = p.name.ifBlank { "CPU Policy ${p.policyId}" },
                    isGpu = false,
                    freqsMhz = freqsMhz,
                    maxFreqMhz = freqsMhz.lastOrNull() ?: 2200,
                    coreCount = p.relatedCpus.size.coerceAtLeast(1)
                )
            }
            if (hw.gpu.discovered && hw.gpu.oppTable.isNotEmpty()) {
                val id = "gpu"
                val freqsMhz = hw.gpu.oppTable
                    .map { (it.freqKhz / 1000L).toInt() }
                    .filter { it > 0 }
                    .distinct()
                    .sorted()
                    .toIntArray()
                val idx = getOrAssignCompIndexLocked(id)
                freshOrder[id] = ComponentMeta(
                    index = idx,
                    componentId = id,
                    displayName = "GPU",
                    isGpu = true,
                    freqsMhz = freqsMhz,
                    maxFreqMhz = freqsMhz.lastOrNull() ?: 1000,
                    coreCount = 1
                )
            }
            if (freshOrder.isNotEmpty()) {
                componentMetaById.clear()
                componentMetaById.putAll(freshOrder)
            }
        }
        if (uiVisible) refreshUiSnapshotNow()
    }

    /**
     * Zero-allocation staging call from GovernorEngine control tick.
     */
    fun submitTick(
        timestampMs: Long,
        watts: Float,
        isCharging: Boolean,
        isInteractive: Boolean,
        isSleepSaving: Boolean,
        isGame: Boolean,
        fgPkg: String,
        fps: Float,
        clusterCount: Int,
        clusterPolicyIds: IntArray,
        clusterFreqMhz: IntArray,
        clusterUtilPct: FloatArray,
        clusterCoreCounts: IntArray,
        gpuAvailable: Boolean,
        gpuFreqMhz: Int,
        gpuUtilPct: Float,
        batteryState: BatteryState = if (isCharging) BatteryState.CHARGING else BatteryState.DISCHARGING
    ) {
        synchronized(stageLock) {
            staging.timestampMs = timestampMs
            staging.watts = watts
            staging.isCharging = isCharging
            staging.batteryState = batteryState
            staging.isInteractive = isInteractive
            staging.isSleepSaving = isSleepSaving
            staging.isGame = isGame
            staging.fgPkg = fgPkg
            staging.fps = fps
            val n = clusterCount.coerceIn(0, MAX_CLUSTERS)
            staging.clusterCount = n
            for (i in 0 until n) {
                staging.clusterPolicyIds[i] = clusterPolicyIds[i]
                staging.clusterFreqMhz[i] = clusterFreqMhz[i]
                staging.clusterUtilPct[i] = clusterUtilPct[i]
                staging.clusterCoreCounts[i] = clusterCoreCounts[i]
            }
            staging.gpuAvailable = gpuAvailable
            staging.gpuFreqMhz = gpuFreqMhz
            staging.gpuUtilPct = gpuUtilPct
            staging.seq += 1L
        }
    }

    private fun processLatestSampleIfDue() {
        var timestampMs = 0L
        var watts = 0f
        var isCharging = false
        var batteryState = BatteryState.DISCHARGING
        var isInteractive = true
        var isSleepSaving = false
        var isGame = false
        var fgPkg = ""
        var clusterCount = 0
        val policyIds = IntArray(MAX_CLUSTERS)
        val freqMhz = IntArray(MAX_CLUSTERS)
        val utilPct = FloatArray(MAX_CLUSTERS)
        val coreCounts = IntArray(MAX_CLUSTERS)
        var gpuAvailable = false
        var gpuFreqMhz = 0
        var gpuUtilPct = 0f

        synchronized(stageLock) {
            if (staging.seq == lastProcessedSeq || staging.seq == 0L) {
                if (uiVisible) refreshUiSnapshotNow()
                return
            }
            lastProcessedSeq = staging.seq
            timestampMs = staging.timestampMs
            watts = staging.watts
            isCharging = staging.isCharging
            batteryState = staging.batteryState
            isInteractive = staging.isInteractive
            isSleepSaving = staging.isSleepSaving
            isGame = staging.isGame
            fgPkg = staging.fgPkg
            clusterCount = staging.clusterCount
            for (i in 0 until clusterCount) {
                policyIds[i] = staging.clusterPolicyIds[i]
                freqMhz[i] = staging.clusterFreqMhz[i]
                utilPct[i] = staging.clusterUtilPct[i]
                coreCounts[i] = staging.clusterCoreCounts[i]
            }
            gpuAvailable = staging.gpuAvailable
            gpuFreqMhz = staging.gpuFreqMhz
            gpuUtilPct = staging.gpuUtilPct
        }

        trainStepInternal(
            timestampMs = timestampMs,
            watts = watts,
            isCharging = isCharging,
            isInteractive = isInteractive,
            isSleepSaving = isSleepSaving,
            isGame = isGame,
            fgPkg = fgPkg,
            clusterCount = clusterCount,
            clusterPolicyIds = policyIds,
            clusterFreqMhz = freqMhz,
            clusterUtilPct = utilPct,
            clusterCoreCounts = coreCounts,
            gpuAvailable = gpuAvailable,
            gpuFreqMhz = gpuFreqMhz,
            gpuUtilPct = gpuUtilPct,
            batteryState = batteryState
        )

        if (uiVisible) {
            refreshUiSnapshotNow()
        }
    }

    /**
     * Updates the live estimate and the recent prediction error from one sample.
     * Internal for deterministic unit tests and the background 1 Hz sampler.
     */
    internal fun trainStepInternal(
        timestampMs: Long,
        watts: Float,
        isCharging: Boolean,
        isInteractive: Boolean,
        isSleepSaving: Boolean,
        isGame: Boolean,
        fgPkg: String,
        clusterCount: Int,
        clusterPolicyIds: IntArray,
        clusterFreqMhz: IntArray,
        clusterUtilPct: FloatArray,
        clusterCoreCounts: IntArray,
        gpuAvailable: Boolean,
        gpuFreqMhz: Int,
        gpuUtilPct: Float,
        batteryState: BatteryState = if (isCharging) BatteryState.CHARGING else BatteryState.DISCHARGING
    ) {
        val scenarioKey = scenarioKeyFor(fgPkg, isGame, isInteractive)
        val measuredMw = (watts * 1000f).coerceIn(0f, 60_000f)

        synchronized(modelLock) {
            bumpPredGen()
            liveActiveScenario = scenarioKey
            liveMeasuredMw = measuredMw
            if (batteryState != lastTrainBatteryState) {
                lastTrainBatteryState = batteryState
            }

            val activeKeys = ArrayList<Long>(clusterCount + 1)
            val activePriors = ArrayList<Float>(clusterCount + 1)
            for (i in 0 until clusterCount) {
                val pid = clusterPolicyIds[i]
                val compId = "cpu_$pid"
                val fMhz = snapFreqMhzLocked(compId, clusterFreqMhz[i])
                val u = clusterUtilPct[i].coerceIn(0f, 100f)
                val cores = clusterCoreCounts[i].coerceAtLeast(1)
                ensureMetaExistsLocked(compId, "CPU Policy $pid", isGpu = false, fMhz = fMhz, cores = cores)

                liveCompFreqMhz[compId] = fMhz
                liveCompUtilPct[compId] = u


                if (fMhz > 0) {
                    val key = packBucketKeyLocked(compId, fMhz, utilBand(u))
                    activeKeys.add(key)
                    activePriors.add(computePriorMwLocked(compId, fMhz, u))
                }
            }

            if (gpuAvailable && gpuFreqMhz > 0) {
                val compId = "gpu"
                val fMhz = snapFreqMhzLocked(compId, gpuFreqMhz)
                val u = gpuUtilPct.coerceIn(0f, 100f)
                ensureMetaExistsLocked(compId, "GPU", isGpu = true, fMhz = fMhz, cores = 1)

                liveCompFreqMhz[compId] = fMhz
                liveCompUtilPct[compId] = u


                val key = packBucketKeyLocked(compId, fMhz, utilBand(u))
                activeKeys.add(key)
                activePriors.add(computePriorMwLocked(compId, fMhz, u))
            }
            // Live model prediction for this sample
            var estSum = baselineMw
            for (idx in activeKeys.indices) {
                estSum += predictBucketMwLocked(activeKeys[idx], activePriors[idx], scenarioKey).first
            }
            liveEstimatedMw = estSum

            val isDischargeState = !isCharging && batteryState == BatteryState.DISCHARGING

            val powerValid = watts.isFinite() && watts > 0.05f && watts <= 60f
            // v7.0: recent prediction error gates predictive control; it is measured on valid discharging ticks.
            if (isInteractive && !isSleepSaving && isDischargeState && powerValid && activeKeys.isNotEmpty()) {
                val errPct = (abs(estSum - measuredMw) / max(measuredMw, 50f) * 100f).coerceIn(0f, 200f)
                recentAbsErrorPctEma = if (recentErrorSamples == 0) errPct
                else recentAbsErrorPctEma + (errPct - recentAbsErrorPctEma) * 0.18f
                recentErrorSamples = min(recentErrorSamples + 1, MAX_RAW_COUNT)
            }

        }
    }

    /**
     * v7.0.0: recent absolute prediction error in percent (measured vs model estimate before the update).
     * Returns 100 until a few valid discharging samples have been seen, so predictions are not trusted blindly.
     */
    fun recentErrorPct(): Float = synchronized(modelLock) {
        if (recentErrorSamples < 3 || recentAbsErrorPctEma < 0f) 100f else recentAbsErrorPctEma
    }

    /**
     * Predicts power draw (mW) and confidence (0..100%) for a component at given frequency and utilization.
     */
    fun predictPowerMw(
        component: String,
        freqMhz: Int,
        utilPct: Float,
        scenarioKey: String
    ): Pair<Float, Float> {
        synchronized(modelLock) {
            val utilBits = java.lang.Float.floatToRawIntBits(utilPct)
            val slot = ((component.hashCode() * 31 + freqMhz) * 31 + utilBits + scenarioKey.hashCode() * 17).let { (it xor (it ushr 15)) and (predCacheSize - 1) }
            val hit = predVal[slot]
            if (hit != null && predGenAt[slot] == predGen && predFreq[slot] == freqMhz && predUtilBits[slot] == utilBits &&
                predComp[slot] == component && predScen[slot] == scenarioKey
            ) {
                return hit
            }
            val computed = predictPowerMwComputeLocked(component, freqMhz, utilPct, scenarioKey)
            predComp[slot] = component
            predScen[slot] = scenarioKey
            predFreq[slot] = freqMhz
            predUtilBits[slot] = utilBits
            predGenAt[slot] = predGen
            predVal[slot] = computed
            return computed
        }
    }

    private fun predictPowerMwComputeLocked(
        component: String,
        freqMhz: Int,
        utilPct: Float,
        scenarioKey: String
    ): Pair<Float, Float> {
        val snappedFreq = snapFreqMhzLocked(component, freqMhz)
        val band = utilBand(utilPct.coerceIn(0f, 100f))
        val compIdx = componentIdToIndex[component]
        val prior = computePriorMwLocked(component, snappedFreq, utilPct)
        if (compIdx == null) return prior to ((calibratedCurveLocked(component)?.at(snappedFreq)?.second ?: 0f) * 100f)
        val key = packKey(compIdx, snappedFreq, band)
        calibratedCurveLocked(component)?.let { return calibratedPredictLocked(it, key, snappedFreq, prior, scenarioKey) }
        val (pred, conf01) = predictBucketMwLocked(key, prior, scenarioKey)
        if (conf01 > 0.01f) {
            return pred to (conf01 * 100f).coerceIn(0f, 100f)
        }
        // Fallback interpolation across nearest observed frequency bucket in same component
        val interp = interpolateComponentPowerLocked(compIdx, snappedFreq, band, prior, scenarioKey)
        return interp.first to (interp.second * 100f).coerceIn(0f, 100f)
    }

    fun refreshUiSnapshotNow() {
        val nowMs = System.currentTimeMillis()
        val snap = synchronized(modelLock) {
            val comps = componentMetaById.values.map { meta ->
                val lFreq = liveCompFreqMhz[meta.componentId] ?: 0
                val lUtil = liveCompUtilPct[meta.componentId] ?: 0f
                val (lMw, lConf) = if (lFreq > 0) {
                    val prior = computePriorMwLocked(meta.componentId, lFreq, lUtil)
                    val key = packKey(meta.index, snapFreqMhzLocked(meta.componentId, lFreq), utilBand(lUtil))
                    val (mw, conf01) = predictBucketMwLocked(key, prior, liveActiveScenario)
                    mw to (conf01 * 100f)
                } else 0f to 0f

                // Build compact power-vs-frequency curve across representative mid-band (band 2 = 25..50%)
                // or observed best confidence band for each known freq step (cap to ~8 representative points if huge)
                val stepList = meta.freqsMhz.toList()
                val sampledFreqs = if (stepList.size <= 10) stepList else {
                    val stride = max(1, stepList.size / 8)
                    stepList.filterIndexed { idx, _ -> idx % stride == 0 || idx == stepList.lastIndex }
                }
                val points = sampledFreqs.map { fMhz ->
                    val band = 2
                    val key = packKey(meta.index, fMhz, band)
                    val prior = computePriorMwLocked(meta.componentId, fMhz, bandMidUtil(band))
                    val gBucket = globalBuckets[key]
                    val (mw, conf01) = if (gBucket != null) {
                        predictBucketMwLocked(key, prior, liveActiveScenario)
                    } else {
                        // Fall back to best observed band at this frequency if band 2 isn't populated yet
                        var bestBucket: BucketStats? = null
                        var bestKey = key
                        for (b in 0..4) {
                            val k2 = packKey(meta.index, fMhz, b)
                            val gb = globalBuckets[k2]
                            if (gb != null && (bestBucket == null || gb.rawCount > bestBucket.rawCount)) {
                                bestBucket = gb
                                bestKey = k2
                            }
                        }
                        if (bestBucket != null) {
                            predictBucketMwLocked(bestKey, prior, liveActiveScenario)
                        } else {
                            prior to 0f
                        }
                    }
                    val count = (0..4).sumOf { b -> globalBuckets[packKey(meta.index, fMhz, b)]?.rawCount ?: 0 }
                    ComponentFreqCurvePoint(
                        freqMhz = fMhz,
                        predictedMw = mw,
                        confidencePct = (conf01 * 100f).coerceIn(0f, 100f),
                        samples = count
                    )
                }

                ComponentPowerSummary(
                    componentId = meta.componentId,
                    displayName = meta.displayName,
                    liveFreqMhz = lFreq,
                    liveUtilPct = lUtil,
                    livePredictedMw = lMw,
                    liveConfidencePct = lConf.coerceIn(0f, 100f),
                    curvePoints = points
                )
            }

            val errPct = if (liveMeasuredMw > 50f) {
                (abs(liveEstimatedMw - liveMeasuredMw) / liveMeasuredMw * 100f).coerceIn(0f, 999f)
            } else 0f

            PowerModelUiSnapshot(
                totalSamples = totalSamples,
                overallConfidencePct = computeOverallConfidenceLocked(),
                scenariosLearned = scenarios.size,
                lastSavedMs = lastSavedMs,
                baselineMw = baselineMw,
                liveMeasuredMw = liveMeasuredMw,
                liveEstimatedMw = liveEstimatedMw,
                liveErrorPct = errPct,
                activeScenario = liveActiveScenario,
                batteryState = lastTrainBatteryState,
                components = comps
            )
        }
        _uiSnapshot.value = snap
    }

    fun load() {
        if (!storageFile.exists() || storageFile.length() > 4L * MAX_FILE_BYTES) return
        try {
            val raw = storageFile.readText()
            if (raw.isBlank()) return
            deserializeFromJsonString(raw)
        } catch (_: Throwable) {
        }
        if (uiVisible) refreshUiSnapshotNow()
    }

    fun flush() {
        val json = synchronized(modelLock) {
            if (!dirty) return
            lastSavedMs = System.currentTimeMillis()
            dirty = false
            serializeToJsonStringLocked()
        }
        writeJsonAtomically(json)
    }

    fun reset() {
        synchronized(modelLock) {
            bumpPredGen()
            globalBuckets.clear()
            scenarios.clear()
            baselineMw = calibrated?.idleMw?.coerceIn(150f, 3500f) ?: 650f
            totalSamples = 0L
            dirty = false
            lastSavedMs = 0L
            recentAbsErrorPctEma = -1f
            recentErrorSamples = 0
            liveMeasuredMw = 0f
            liveEstimatedMw = 0f
            lastTrainBatteryState = BatteryState.DISCHARGING
        }
        try {
            if (storageFile.exists()) storageFile.delete()
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            if (tmp.exists()) tmp.delete()
        } catch (_: Throwable) {
        }
        refreshUiSnapshotNow()
        onLog(LogLevel.INFO, "PowerModel", "Power model reset.")
    }

    fun exportJson(): String = synchronized(modelLock) { serializeToJsonStringLocked() }

    private fun writeJsonAtomically(jsonText: String) {
        val parent = storageFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${storageFile.name}.tmp")
        try {
            tmp.writeText(jsonText)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (_: Throwable) {
            try {
                if (tmp.exists()) tmp.delete()
            } catch (_: Throwable) {
            }
        }
    }

    /** Drops the least recently used scenarios until the file fits its limit. */
    private fun serializeToJsonStringLocked(): String {
        var text = buildJsonLocked()
        while (text.length > MAX_FILE_BYTES && scenarios.isNotEmpty()) {
            scenarios.values.minByOrNull { it.lastAccessMs }?.let { scenarios.remove(it.key) }
            text = buildJsonLocked()
        }
        return text
    }

    private fun buildJsonLocked(): String {
        val root = JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("savedAtMs", System.currentTimeMillis())
            put("baselineMw", baselineMw.toDouble())
            put("totalSamples", totalSamples)

            val compArr = JSONArray()
            for ((compId, idx) in componentIdToIndex) {
                compArr.put(JSONObject().apply {
                    put("id", compId)
                    put("idx", idx)
                })
            }
            put("components", compArr)

            put("globalBuckets", bucketsToJsonArray(globalBuckets))

            val scenArr = JSONArray()
            for (s in scenarios.values) {
                scenArr.put(JSONObject().apply {
                    put("key", s.key)
                    put("lastAccessMs", s.lastAccessMs)
                    put("sampleCount", s.sampleCount)
                    put("buckets", bucketsToJsonArray(s.buckets))
                })
            }
            put("scenarios", scenArr)
        }
        return root.toString()
    }

    private fun bucketsToJsonArray(map: Map<Long, BucketStats>): JSONArray {
        val arr = JSONArray()
        for ((key, b) in map) {
            arr.put(JSONObject().apply {
                put("k", key)
                put("p", b.powerMw.toDouble())
                put("es", b.effSamples.toDouble())
                put("rc", b.rawCount)
                put("pf", b.penaltyFactor.toDouble())
                put("ls", b.lastSeenMs)
            })
        }
        return arr
    }

    private fun deserializeFromJsonString(raw: String) {
        val root = JSONObject(raw)
        synchronized(modelLock) {
            bumpPredGen()
            baselineMw = root.optDouble("baselineMw", 650.0).toFloat().coerceIn(150f, 3500f)
            totalSamples = root.optLong("totalSamples", 0L).coerceIn(0L, MAX_COUNT)
            lastSavedMs = root.optLong("savedAtMs", 0L)

            val savedIdxToId = HashMap<Int, String>()
            val compArr = root.optJSONArray("components")
            if (compArr != null) {
                for (i in 0 until compArr.length()) {
                    val c = compArr.getJSONObject(i)
                    val id = c.optString("id")
                    val idx = c.optInt("idx", -1)
                    if (id.isNotBlank() && idx >= 0) {
                        savedIdxToId[idx] = id
                        getOrAssignCompIndexLocked(id)
                    }
                }
            }

            fun remapKey(oldKey: Long): Long {
                val oldCompIdx = (oldKey ushr 32).toInt()
                val rest = oldKey and 0xFFFFFFFFL
                val compId = savedIdxToId[oldCompIdx] ?: return oldKey
                val newIdx = componentIdToIndex[compId] ?: oldCompIdx
                return (newIdx.toLong() shl 32) or rest
            }

            globalBuckets.clear()
            val gArr = root.optJSONArray("globalBuckets")
            if (gArr != null) {
                for (i in 0 until min(gArr.length(), MAX_GLOBAL_BUCKETS)) {
                    val o = gArr.getJSONObject(i)
                    val k = remapKey(o.getLong("k"))
                    globalBuckets[k] = BucketStats(
                        powerMw = o.optDouble("p", 300.0).toFloat().coerceIn(5f, 15_000f),
                        effSamples = o.optDouble("es", 0.0).toFloat().coerceAtLeast(0f),
                        rawCount = o.optInt("rc", 0).coerceAtLeast(0),
                        penaltyFactor = o.optDouble("pf", 1.0).toFloat().coerceIn(0.1f, 1f),
                        lastSeenMs = o.optLong("ls", 0L)
                    )
                }
            }

            scenarios.clear()
            val sArr = root.optJSONArray("scenarios")
            if (sArr != null) {
                for (i in 0 until min(sArr.length(), MAX_SCENARIOS)) {
                    val so = sArr.getJSONObject(i)
                    val sKey = so.optString("key").ifBlank { continue }
                    val sData = ScenarioData(
                        key = sKey,
                        lastAccessMs = so.optLong("lastAccessMs", 0L),
                        sampleCount = so.optLong("sampleCount", 0L)
                    )
                    val bArr = so.optJSONArray("buckets")
                    if (bArr != null) {
                        for (j in 0 until min(bArr.length(), MAX_SCENARIO_BUCKETS)) {
                            val o = bArr.getJSONObject(j)
                            val k = remapKey(o.getLong("k"))
                            sData.buckets[k] = BucketStats(
                                powerMw = o.optDouble("p", 300.0).toFloat().coerceIn(5f, 15_000f),
                                effSamples = o.optDouble("es", 0.0).toFloat().coerceAtLeast(0f),
                                rawCount = o.optInt("rc", 0).coerceAtLeast(0),
                                penaltyFactor = o.optDouble("pf", 1.0).toFloat().coerceIn(0.1f, 1f),
                                lastSeenMs = o.optLong("ls", 0L)
                            )
                        }
                    }
                    scenarios[sKey] = sData
                }
            }
            recentAbsErrorPctEma = -1f
            recentErrorSamples = 0
            dirty = false
        }
    }

    private fun predictBucketMwLocked(
        key: Long,
        prior: Float,
        scenarioKey: String
    ): Pair<Float, Float> {
        val g = globalBuckets[key]
        val s = scenarios[scenarioKey]?.buckets?.get(key)
        if (g == null && s == null) return prior to 0f

        val confG = g?.let { bucketConfidence01(it) } ?: 0f
        val confS = s?.let { bucketConfidence01(it) } ?: 0f

        val blendedMw = when {
            g != null && s != null -> {
                val wS = (confS * 0.72f).coerceIn(0f, 0.85f)
                s.powerMw * wS + g.powerMw * (1f - wS)
            }
            s != null -> s.powerMw
            else -> g!!.powerMw
        }
        val combinedConf = max(confG, confS)
        return blendedMw to combinedConf.coerceIn(0f, 1f)
    }

    private fun interpolateComponentPowerLocked(
        compIdx: Int,
        targetFreqMhz: Int,
        targetBand: Int,
        prior: Float,
        scenarioKey: String
    ): Pair<Float, Float> {
        var nearestKey = -1L
        var nearestDist = Int.MAX_VALUE
        var nearestBucket: BucketStats? = null
        var nearestFreq = targetFreqMhz

        for ((k, b) in globalBuckets) {
            if ((k ushr 32).toInt() != compIdx) continue
            val kBand = (k and 0xFL).toInt()
            val kFreq = ((k ushr 4) and 0xFFFFFFFL).toInt()
            val dist = abs(kFreq - targetFreqMhz) + abs(kBand - targetBand) * 250
            if (dist < nearestDist) {
                nearestDist = dist
                nearestKey = k
                nearestBucket = b
                nearestFreq = kFreq
            }
        }
        if (nearestBucket == null || nearestKey < 0L) return prior to 0f
        val ratio = if (nearestFreq > 0) (targetFreqMhz.toFloat() / nearestFreq.toFloat()).pow(1.4f).coerceIn(0.35f, 2.5f) else 1f
        val (baseMw, baseConf) = predictBucketMwLocked(nearestKey, prior, scenarioKey)
        return (baseMw * ratio).coerceIn(5f, 15_000f) to (baseConf * INTERP_CONF_FACTOR)
    }

    private fun bucketConfidence01(b: BucketStats): Float {
        // Reaches ~0.60 around 8 effective samples, ~0.85 around 17 samples, ~0.96 around 29 samples.
        val rawConf = 1f - exp(-b.effSamples / CONF_TAU_SAMPLES)
        return (rawConf * b.penaltyFactor).coerceIn(0f, 1f)
    }

    private fun computeOverallConfidenceLocked(): Float {
        if (globalBuckets.isEmpty()) return 0f
        var sum = 0f
        var weight = 0f
        for (b in globalBuckets.values) {
            val w = b.effSamples.coerceIn(1f, 30f)
            sum += bucketConfidence01(b) * w
            weight += w
        }
        return if (weight > 0f) (sum / weight * 100f).coerceIn(0f, 100f) else 0f
    }

    private fun getOrAssignCompIndexLocked(componentId: String): Int {
        return componentIdToIndex.getOrPut(componentId) { componentIdToIndex.size }
    }

    private fun ensureMetaExistsLocked(componentId: String, displayName: String, isGpu: Boolean, fMhz: Int, cores: Int) {
        if (componentMetaById.containsKey(componentId)) return
        val idx = getOrAssignCompIndexLocked(componentId)
        val freqs = if (fMhz > 0) intArrayOf(fMhz) else IntArray(0)
        componentMetaById[componentId] = ComponentMeta(
            index = idx,
            componentId = componentId,
            displayName = displayName,
            isGpu = isGpu,
            freqsMhz = freqs,
            maxFreqMhz = max(fMhz, if (isGpu) 1000 else 2200),
            coreCount = cores
        )
    }

    private fun snapFreqMhzLocked(componentId: String, rawMhz: Int): Int {
        if (rawMhz <= 0) return 0
        val freqs = componentMetaById[componentId]?.freqsMhz ?: return rawMhz
        if (freqs.isEmpty()) return rawMhz
        var best = freqs[0]
        var bestDist = abs(best - rawMhz)
        for (i in 1 until freqs.size) {
            val d = abs(freqs[i] - rawMhz)
            if (d < bestDist) {
                bestDist = d
                best = freqs[i]
            }
        }
        return best
    }

    private fun packBucketKeyLocked(componentId: String, freqMhz: Int, band: Int): Long {
        val idx = getOrAssignCompIndexLocked(componentId)
        return packKey(idx, freqMhz, band)
    }

    private fun packKey(compIdx: Int, freqMhz: Int, band: Int): Long {
        val f = freqMhz.coerceIn(0, 0x0FFFFFFF)
        val b = band.coerceIn(0, 4)
        return (compIdx.toLong() shl 32) or (f.toLong() shl 4) or b.toLong()
    }

    private fun computePriorMwLocked(componentId: String, freqMhz: Int, utilPct: Float): Float {
        val meta = componentMetaById[componentId]
        val maxF = (meta?.maxFreqMhz ?: if (componentId == "gpu") 1000 else 2200).coerceAtLeast(1)
        val fRatio = (freqMhz.toFloat() / maxF.toFloat()).coerceIn(0.15f, 1.2f)
        val uRatio = (utilPct.coerceIn(0f, 100f) / 100f)
        calibratedCurveLocked(componentId)?.let {
            val base = calibrated ?: return@let
            val together = if (jointLoad) base.combinedFactor else 1f
            return (it.at(freqMhz).first * base.loadShare(componentId, uRatio) * together).coerceIn(5f, 15_000f)
        }
        val baseMaxMw = if (meta?.isGpu == true || componentId == "gpu") {
            1600f
        } else {
            val cores = (meta?.coreCount ?: 2).coerceIn(1, 8)
            450f + cores * 220f
        }
        return (baseMaxMw * fRatio.pow(1.65f) * (0.18f + 0.82f * uRatio)).coerceIn(15f, 10_000f)
    }

}
