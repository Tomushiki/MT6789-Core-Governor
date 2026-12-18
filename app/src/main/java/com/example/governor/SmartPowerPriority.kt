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

import kotlin.math.roundToInt

/**
 * v7.0.0 Smart power priority (pure, no Android dependencies).
 *
 * The existing power cap decides how much total power has to go. This object only decides WHERE it
 * goes, using the learned power model and the background/foreground attribution:
 *
 *  1. Background-heavy CPU clusters are cut first (the lowest/little cluster first among them).
 *  2. Parts with spare headroom are cut next.
 *  3. Foreground-critical parts (the busy game cluster / GPU) are cut last.
 *  4. Release is the reverse order: foreground first, then spare, then background-heavy last.
 *
 * Cuts are stored as committed milliwatts per part. On every control tick the baseline behaviour's
 * cut is converted to model mW and, if predictions are trusted, a small early cut is added from
 * the projected total (including higher utilisation when frequency drops) and the short draw
 * trend. The measured draw always has the final say: predictions are only used near the limit and
 * are ignored while the measured draw is comfortably below it or the recent model error is high.
 *
 * Fallbacks return the existing baseline caps unchanged (same behaviour as switch off): no
 * reliable attribution, all load foreground, empty/invalid model, or untrusted predictions.
 * v7.2.0: soft fallbacks hold the last cuts for 3 ticks, then decay them to zero over about 1 s;
 * hard-invalid inputs still drop immediately. Caps are never raised above the baseline while
 * holding/decaying.
 */
object SmartPowerPriority {
    /** A usable little-core floor: percent of the cluster's allowed frequency range. */
    const val LITTLE_CORE_FLOOR_PCT = 55f
    /** Share of a part's load that counts as background-heavy. */
    const val BACKGROUND_HEAVY_SHARE = 0.5f
    const val ALL_FOREGROUND_SHARE = 0.92f
    const val ALL_BACKGROUND_SHARE = 0.08f
    /** v7.3: trust predictions on entry while the recent model error stays within this band. */
    const val MAX_RECENT_ERROR_PCT = 12f
    /** v7.3: once trusted, keep smart mode until the error clearly exceeds this band. */
    const val MAX_LEAVE_ERROR_PCT = 15f
    /** v7.3: or trust when the absolute watt error is within 6% of the limit. */
    const val MAX_ABS_ERROR_LIMIT_PCT = 6f
    /** v7.3: the predictive early cut keeps its own stricter error band. */
    const val MAX_PREDICTIVE_ERROR_PCT = 8f
    /** v7.2.0: smart priority only asks for the background scan near/at the limit. */
    const val SMART_SCAN_WATT_FRAC = 0.80f
    /** v7.2.0: soft fallbacks hold cuts for this many consecutive fallback ticks. */
    const val FALLBACK_HOLD_TICKS = 3
    /** v7.2.0: ... then decay the held cuts to zero over about this long. */
    const val FALLBACK_DECAY_MS = 1_000L
    /** v7.2.0: projection cache freshness limit. */
    const val PROJECTION_CACHE_TTL_MS = 2_000L
    /** Start looking at the projected draw when the measured draw is this close to the limit. */
    const val NEAR_LIMIT_FRAC = 0.88f
    /** Predictive target sits slightly under the limit to absorb the next clock step. */
    const val NEAR_TARGET_FRAC = 0.98f
    const val PREDICT_LOOKAHEAD_S = 0.45f
    /** Predictive extra is bounded to this share of the limit; measured control stays in charge. */
    const val MAX_PREDICTIVE_SHARE = 0.06f
    /** Measured draw this far under the limit vetoes any predictive extra. */
    const val RELEASE_SAFE_FRAC = 0.90f
    const val TREND_ALPHA = 0.35f
    const val MIN_CUT_MW = 0.5f

    enum class Tier(val label: String) {
        BACKGROUND("background-first"),
        SPARE("spare-headroom"),
        FOREGROUND("foreground-last")
    }

    /** One frequency step and the cap percent at which the existing clock selector reaches it. */
    data class ProjectionPoint(
        val capPct: Float,
        val freqKhz: Long = 0L,
        val powerMw: Float,
        val confidencePct: Float = 100f
    )

    data class Part(
        val id: String,
        val displayName: String = id,
        val isGpu: Boolean = false,
        val isLittle: Boolean = false,
        val loadPct: Float = 0f,
        /** 0..1 share of this part's CPU time attributed to background cpusets. GPU is 0. */
        val backgroundShare: Float = 0f,
        /** 0..1 share of foreground work; normally 1 - backgroundShare. */
        val foregroundShare: Float = 1f - backgroundShare,
        val currentFreqKhz: Long = 0L,
        /** Current behaviour's power cap for this part before thermal/afterburn post-processing. */
        val baselineCapPct: Float = 100f,
        /** Model projection from the allowed minimum to the allowed maximum clock. */
        val projection: List<ProjectionPoint> = emptyList()
    )

    data class Input(
        val nowMs: Long,
        val limitW: Float,
        val measuredW: Float,
        val fastW: Float = measuredW,
        val restW: Float = 1f,
        val scale: Float = 1f,
        /** Recent absolute model error in percent; predictions are trusted only while small. */
        val modelErrorPct: Float = 100f,
        /** True when the power split/model-backed state is usable this tick. */
        val modelTrusted: Boolean = false,
        /** False while the background/foreground sample is missing or stale. */
        val attributionReliable: Boolean = false,
        val safetyFloorPct: Float = 20f,
        /** v7.2.0: minimum projection confidence (percent) required between floor and 100%. */
        val minConfidencePct: Float = 0f,
        val parts: List<Part> = emptyList()
    )

    data class Output(
        val capsPct: Map<String, Float>,
        val tiers: Map<String, Tier>,
        val cutMw: Map<String, Float>,
        val predictedTotalW: Float,
        val predictedAfterW: Float,
        val measuredW: Float,
        val fastW: Float,
        val modelErrorPct: Float,
        val drawTrendWPerSec: Float,
        val predictiveExtraMw: Float,
        val usedPrediction: Boolean,
        val fallbackReason: String?,
        val cutsText: String
    )

    private data class State(
        val cutMw: MutableMap<String, Float> = HashMap(),
        var lastFastW: Float = Float.NaN,
        var lastNowMs: Long = 0L,
        var drawTrendWPerSec: Float = 0f,
        var fallbackStreak: Int = 0,
        var decaying: Boolean = false,
        var decayElapsedMs: Long = 0L,
        var decayLastMs: Long = 0L,
        var modelGateOpen: Boolean = false
    )

    class Controller {
        private var state = State()

        fun reset() {
            // In place: the engine may call this every control tick while the switch is off.
            state.cutMw.clear()
            state.lastFastW = Float.NaN
            state.lastNowMs = 0L
            state.drawTrendWPerSec = 0f
            state.fallbackStreak = 0
            state.decaying = false
            state.decayElapsedMs = 0L
            state.decayLastMs = 0L
            state.modelGateOpen = false
        }

        fun step(input: Input): Output = stepInternal(state, input)
    }

    /** v7.2.0: smart priority only requests the background scan when it can matter. */
    fun smartScanNeeded(
        powerThrottleActive: Boolean,
        avgWatts: Float,
        fastWatts: Float,
        limitWatts: Float
    ): Boolean {
        if (powerThrottleActive) return true
        if (!limitWatts.isFinite() || limitWatts <= 0f) return false
        val threshold = limitWatts * SMART_SCAN_WATT_FRAC
        return (avgWatts.isFinite() && avgWatts >= threshold) ||
            (fastWatts.isFinite() && fastWatts >= threshold)
    }

    /** v7.2.0: a paused scan (every cluster below the load threshold) means zero background share. */
    fun attributionReliable(attributionFresh: Boolean, backgroundPct: Float, scanPaused: Boolean): Boolean =
        scanPaused || (attributionFresh && backgroundPct >= 0f)

    /**
     * v7.2.0: per-part projection cache. Rebuilds only when the ladder/allowed range, the
     * scenario key, the smoothed-load bucket (5% steps) or the raw-load bucket (10% steps)
     * changes, or when 2 s have passed.
     */
    class ProjectionCache {
        private data class Entry(
            val ladderKey: Any?,
            val allowedMinKhz: Long,
            val allowedMaxKhz: Long,
            val scenarioKey: String,
            val loadBucketPct: Int,
            val rawLoadBucketPct: Int,
            val builtAtMs: Long,
            val points: List<ProjectionPoint>
        )

        private val entries = HashMap<String, Entry>()

        fun projectionFor(
            id: String,
            ladderKey: Any?,
            allowedMinKhz: Long,
            allowedMaxKhz: Long,
            scenarioKey: String,
            smoothedLoadPct: Float,
            rawLoadPct: Float,
            nowMs: Long,
            build: () -> List<ProjectionPoint>
        ): List<ProjectionPoint> {
            val bucket = (smoothedLoadPct.coerceIn(0f, 100f) / 5f).roundToInt() * 5
            val rawBucket = (rawLoadPct.coerceIn(0f, 100f) / 10f).roundToInt() * 10
            val e = entries[id]
            if (e != null &&
                e.allowedMinKhz == allowedMinKhz &&
                e.allowedMaxKhz == allowedMaxKhz &&
                e.scenarioKey == scenarioKey &&
                e.loadBucketPct == bucket &&
                e.rawLoadBucketPct == rawBucket &&
                (e.ladderKey === ladderKey || e.ladderKey == ladderKey) &&
                nowMs >= e.builtAtMs &&
                nowMs - e.builtAtMs < PROJECTION_CACHE_TTL_MS
            ) {
                return e.points
            }
            val pts = build()
            entries[id] = Entry(ladderKey, allowedMinKhz, allowedMaxKhz, scenarioKey, bucket, rawBucket, nowMs, pts)
            return pts
        }

        fun clear() {
            entries.clear()
        }
    }

    fun floorFor(part: Part, safetyFloorPct: Float): Float {
        val base = safetyFloorPct.coerceIn(0f, 99f)
        val little = if (part.isLittle) maxOf(base, LITTLE_CORE_FLOOR_PCT.coerceIn(0f, 99f)) else base
        return little.coerceIn(0f, 100f)
    }

    /** Short draw trend in W/s, updated from the existing fast watts; no new sampling. */
    private fun updateTrend(s: State, nowMs: Long, fastW: Float): Float {
        val valid = fastW.isFinite() && fastW >= 0f
        if (!valid) {
            s.lastFastW = Float.NaN
            s.lastNowMs = nowMs
            return s.drawTrendWPerSec
        }
        if (s.lastFastW.isFinite() && s.lastNowMs > 0L && nowMs > s.lastNowMs) {
            val dt = nowMs - s.lastNowMs
            if (dt <= 2_000L) {
                val instant = ((fastW - s.lastFastW) * 1000f / dt.toFloat()).coerceIn(-20f, 20f)
                s.drawTrendWPerSec += (instant - s.drawTrendWPerSec) * TREND_ALPHA
            } else {
                s.drawTrendWPerSec = 0f
            }
        }
        s.lastFastW = fastW
        s.lastNowMs = nowMs
        return s.drawTrendWPerSec
    }

    private fun stepInternal(s: State, input: Input): Output {
        val limit = input.limitW.coerceAtLeast(0.0f)
        val floorSafety = input.safetyFloorPct.coerceIn(0f, 99f)
        val trend = updateTrend(s, input.nowMs, input.fastW)

        val measured = if (input.measuredW.isFinite() && input.measuredW > 0f) input.measuredW else 0f
        val fast = if (input.fastW.isFinite() && input.fastW > 0f) input.fastW else measured
        // Fallbacks and the baseline itself must keep the existing behaviour exactly: never raise a baseline cap.
        val baselineCaps = input.parts.associate { p ->
            p.id to p.baselineCapPct.coerceIn(floorSafety, 100f)
        }

        // v7.2.0: normalise each projection once per step and reuse it (including fallbacks).
        val pointsById = HashMap<String, List<ProjectionPoint>>(input.parts.size)
        for (p in input.parts) {
            val pts = normalizedProjection(p.projection)
            if (pts != null) pointsById[p.id] = pts
        }
        val tiers = input.parts.associate { it.id to classifyTier(it) }

        fun immediateFallback(reason: String): Output {
            s.cutMw.clear()
            s.fallbackStreak = 0
            s.decaying = false
            s.decayElapsedMs = 0L
            s.decayLastMs = 0L
            s.modelGateOpen = false
            val predW = projectedTotalW(input.parts, baselineCaps, input.restW, input.scale, pointsById)
            return Output(
                capsPct = baselineCaps,
                tiers = tiers,
                cutMw = input.parts.associate { it.id to 0f },
                predictedTotalW = predW,
                predictedAfterW = predW,
                measuredW = measured,
                fastW = fast,
                modelErrorPct = input.modelErrorPct,
                drawTrendWPerSec = trend,
                predictiveExtraMw = 0f,
                usedPrediction = false,
                fallbackReason = reason,
                cutsText = "none ($reason)"
            )
        }

        if (input.parts.isEmpty()) return immediateFallback("no parts")
        // Hard-invalid model inputs drop immediately, without hold or decay.
        for (p in input.parts) {
            val pts = pointsById[p.id] ?: return immediateFallback("empty or invalid model for ${p.id}")
            val p0 = powerAt(pts, 100f)
            val floor = floorFor(p, floorSafety)
            val pFloor = powerAt(pts, floor)
            if (!p0.isFinite() || p0 <= 0f) return immediateFallback("invalid model power for ${p.id}")
            // A projection with no power change over its usable range cannot guide a cut.
            if (floor < 99.5f && p0 <= pFloor + 0.5f) return immediateFallback("flat model for ${p.id}")
        }
        if (!input.scale.isFinite() || input.scale <= 0f || !input.restW.isFinite() || input.restW < 0f) {
            return immediateFallback("model scale unavailable")
        }

        val p100 = HashMap<String, Float>(input.parts.size)
        val floorById = HashMap<String, Float>(input.parts.size)
        val capacity = HashMap<String, Float>(input.parts.size)
        for (p in input.parts) {
            val pts = pointsById.getValue(p.id)
            val v100 = powerAt(pts, 100f)
            p100[p.id] = v100
            // Little cores keep a usable floor, but a baseline that is already lower (a strong cap) is not raised.
            val fl = minOf(floorFor(p, floorSafety), baselineCaps.getValue(p.id)).coerceIn(0f, 100f)
            floorById[p.id] = fl
            val pFloor = powerAt(pts, fl)
            capacity[p.id] = (v100 - pFloor).coerceAtLeast(0f)
        }

        fun clampStateCuts() {
            val liveIds = input.parts.map { it.id }.toSet()
            val cuts = s.cutMw
            cuts.keys.retainAll(liveIds)
            for (p in input.parts) {
                val cur = cuts[p.id] ?: 0f
                cuts[p.id] = cur.coerceIn(0f, capacity.getValue(p.id))
            }
        }

        /** Soft fallback: hold the last cuts for 3 ticks, then decay them over ~1 s. */
        fun softFallback(reason: String): Output {
            s.fallbackStreak += 1
            if (s.fallbackStreak < FALLBACK_HOLD_TICKS) {
                s.decaying = false
                s.decayElapsedMs = 0L
                s.decayLastMs = 0L
                clampStateCuts()
            } else if (!s.decaying) {
                s.decaying = true
                s.decayElapsedMs = 0L
                s.decayLastMs = input.nowMs
                clampStateCuts()
            } else {
                val dt = (input.nowMs - s.decayLastMs).coerceIn(0L, FALLBACK_DECAY_MS)
                s.decayLastMs = input.nowMs
                if (dt > 0L) {
                    val oldElapsed = s.decayElapsedMs
                    val newElapsed = (oldElapsed + dt).coerceAtMost(FALLBACK_DECAY_MS)
                    val oldRemain = (FALLBACK_DECAY_MS - oldElapsed).coerceAtLeast(1L)
                    val newRemain = FALLBACK_DECAY_MS - newElapsed
                    val factor = newRemain.toFloat() / oldRemain.toFloat()
                    val cuts = s.cutMw
                    val iter = cuts.entries.iterator()
                    while (iter.hasNext()) {
                        val e = iter.next()
                        val v = e.value * factor
                        if (v <= 0.01f) iter.remove() else e.setValue(v)
                    }
                    s.decayElapsedMs = newElapsed
                    if (newElapsed >= FALLBACK_DECAY_MS) {
                        cuts.clear()
                        s.decaying = false
                    }
                }
                clampStateCuts()
            }
            val capsOut = LinkedHashMap<String, Float>(input.parts.size)
            val cutOut = LinkedHashMap<String, Float>(input.parts.size)
            for (p in input.parts) {
                val cut = (s.cutMw[p.id] ?: 0f).coerceIn(0f, capacity.getValue(p.id))
                val cap = capForCut(pointsById.getValue(p.id), floorById.getValue(p.id), p100.getValue(p.id), cut)
                    .coerceAtMost(baselineCaps.getValue(p.id))
                capsOut[p.id] = cap
                cutOut[p.id] = cut
            }
            val predictedTotal = projectedTotalW(input.parts, baselineCaps, input.restW, input.scale, pointsById)
            val predictedAfter = projectedTotalW(input.parts, capsOut, input.restW, input.scale, pointsById)
            return Output(
                capsPct = capsOut,
                tiers = tiers,
                cutMw = cutOut,
                predictedTotalW = predictedTotal,
                predictedAfterW = predictedAfter,
                measuredW = measured,
                fastW = fast,
                modelErrorPct = input.modelErrorPct,
                drawTrendWPerSec = trend,
                predictiveExtraMw = 0f,
                usedPrediction = false,
                fallbackReason = reason,
                cutsText = "none ($reason)"
            )
        }

        if (!input.attributionReliable) return softFallback("background attribution unavailable")
        val activeParts = input.parts.filter { it.loadPct >= 5f }
        if (activeParts.isNotEmpty() && activeParts.all {
                it.foregroundShare >= ALL_FOREGROUND_SHARE && it.backgroundShare <= ALL_BACKGROUND_SHARE
            }
        ) {
            return softFallback("all load foreground")
        }
        val minConfidence = input.minConfidencePct
        if (minConfidence.isFinite() && minConfidence > 0f) {
            for (p in input.parts) {
                val floor = floorFor(p, floorSafety)
                var partMin = Float.POSITIVE_INFINITY
                val pts = pointsById.getValue(p.id)
                for (pt in pts) {
                    if (pt.capPct >= floor - 0.01f && pt.capPct <= 100.01f) {
                        val c = if (pt.confidencePct.isFinite()) pt.confidencePct else 0f
                        if (c < partMin) partMin = c
                    }
                }
                if (partMin < minConfidence) return softFallback("low model confidence for ${p.id}")
            }
        }

        val error = input.modelErrorPct
        val errorFinite = error.isFinite() && error >= 0f
        // error% of measured watts <= 6% of the limit  <=>  error * measured <= limit * 6 (avoids float division at the edge).
        val wattErrorOk = errorFinite && measured > 0f && limit > 0f &&
            error * measured <= limit * MAX_ABS_ERROR_LIMIT_PCT
        val enterErrorOk = errorFinite && (error <= MAX_RECENT_ERROR_PCT || wattErrorOk)
        val leaveErrorOk = errorFinite && (error <= MAX_LEAVE_ERROR_PCT || wattErrorOk)
        val gateAllows = if (s.modelGateOpen) leaveErrorOk else enterErrorOk
        val trusted = input.modelTrusted && errorFinite && gateAllows
        if (!trusted) {
            if (!input.modelTrusted || !leaveErrorOk) s.modelGateOpen = false
            val errorText = if (errorFinite) "%.1f".format(java.util.Locale.US, error) else "unknown"
            return softFallback("model error $errorText%")
        }
        s.modelGateOpen = true
        s.fallbackStreak = 0
        s.decaying = false
        s.decayElapsedMs = 0L
        s.decayLastMs = 0L

        val ranked = input.parts.sortedWith(priorityComparator(tiers))
        var baselineCutMw = 0f
        for (p in input.parts) {
            val baseCap = baselineCaps.getValue(p.id)
            baselineCutMw += (p100.getValue(p.id) - powerAt(pointsById.getValue(p.id), baseCap)).coerceAtLeast(0f)
        }
        val predictedAtBaselineW = projectedTotalW(input.parts, baselineCaps, input.restW, input.scale, pointsById)

        // Predictive early action. Measured draw is the veto: comfortably below the limit means no extra cut.
        // v7.3: the early cut keeps its own, stricter error band than the main trust gate.
        val predictiveErrorOk = errorFinite && error <= MAX_PREDICTIVE_ERROR_PCT
        val measuredSafe = measured > 0f && measured < limit * RELEASE_SAFE_FRAC
        val nearLimit = limit > 0f && (measured >= limit * NEAR_LIMIT_FRAC || fast >= limit * 0.95f)
        val predictedExcessW = if (predictiveErrorOk && !measuredSafe && nearLimit) {
            val projectedWithTrend = predictedAtBaselineW + maxOf(0f, trend * PREDICT_LOOKAHEAD_S)
            maxOf(0f, projectedWithTrend - limit * NEAR_TARGET_FRAC)
        } else {
            0f
        }
        val extraRealW = if (predictedExcessW > 0f) {
            minOf(predictedExcessW, limit * MAX_PREDICTIVE_SHARE)
        } else {
            0f
        }
        val predictiveExtraMw = if (extraRealW > 0f) extraRealW * 1000f / input.scale else 0f
        val targetCutMw = baselineCutMw + predictiveExtraMw

        // Drop state for parts that disappeared and clamp retained cuts to the current projection range.
        val liveIds = input.parts.map { it.id }.toSet()
        val cuts = s.cutMw
        cuts.keys.retainAll(liveIds)
        for (p in input.parts) {
            val cur = cuts[p.id] ?: 0f
            cuts[p.id] = cur.coerceIn(0f, capacity.getValue(p.id))
        }
        var committed = input.parts.sumOf { (cuts[it.id] ?: 0f).toDouble() }.toFloat()

        if (targetCutMw > committed + 0.01f) {
            // Cut order: background-heavy first, then spare headroom, then foreground-critical.
            var need = targetCutMw - committed
            for (p in ranked) {
                if (need <= 0.01f) break
                val cur = cuts[p.id] ?: 0f
                val room = (capacity.getValue(p.id) - cur).coerceAtLeast(0f)
                val add = minOf(need, room)
                if (add > 0f) {
                    cuts[p.id] = cur + add
                    need -= add
                }
            }
            committed = input.parts.sumOf { (cuts[it.id] ?: 0f).toDouble() }.toFloat()
        } else if (targetCutMw < committed - 0.01f) {
            // Release order is the exact reverse: foreground first, then spare, then background last.
            var release = committed - targetCutMw
            for (p in ranked.asReversed()) {
                if (release <= 0.01f) break
                val cur = cuts[p.id] ?: 0f
                val rem = minOf(release, cur)
                if (rem > 0f) {
                    cuts[p.id] = cur - rem
                    release -= rem
                }
            }
            committed = input.parts.sumOf { (cuts[it.id] ?: 0f).toDouble() }.toFloat()
        }

        val capsOut = LinkedHashMap<String, Float>(input.parts.size)
        val cutOut = LinkedHashMap<String, Float>(input.parts.size)
        for (p in input.parts) {
            val cut = (cuts[p.id] ?: 0f).coerceIn(0f, capacity.getValue(p.id))
            val cap = capForCut(pointsById.getValue(p.id), floorById.getValue(p.id), p100.getValue(p.id), cut)
            capsOut[p.id] = cap
            cutOut[p.id] = cut
        }
        val predictedAfterW = projectedTotalW(input.parts, capsOut, input.restW, input.scale, pointsById)

        val cutsText = input.parts.sortedBy { tiers.getValue(it.id).ordinal }.joinToString("; ") { p ->
            val base = baselineCaps.getValue(p.id)
            val cap = capsOut.getValue(p.id)
            val cut = cutOut.getValue(p.id)
            if (cut <= MIN_CUT_MW && cap >= base - 0.05f) {
                "${p.id} ${cap.toInt()}%"
            } else {
                "${p.id} ${tiers.getValue(p.id).label} ${base.toInt()}->${cap.toInt()}% (-${cut.toInt()}mW)"
            }
        }
        val usedPrediction = predictiveExtraMw > MIN_CUT_MW
        return Output(
            capsPct = capsOut,
            tiers = tiers,
            cutMw = cutOut,
            predictedTotalW = predictedAtBaselineW,
            predictedAfterW = predictedAfterW,
            measuredW = measured,
            fastW = fast,
            modelErrorPct = error,
            drawTrendWPerSec = trend,
            predictiveExtraMw = predictiveExtraMw,
            usedPrediction = usedPrediction,
            fallbackReason = null,
            cutsText = cutsText + (if (usedPrediction) " | early cut ${predictiveExtraMw.toInt()}mW (trend ${"%+.2f".format(java.util.Locale.US, trend)}W/s)" else "")
        )
    }

    fun classifyTier(part: Part): Tier {
        val bg = part.backgroundShare.coerceIn(0f, 1f)
        val fg = part.foregroundShare.coerceIn(0f, 1f)
        if (bg >= BACKGROUND_HEAVY_SHARE && bg > fg) return Tier.BACKGROUND
        val critical = fg >= 0.5f && (part.loadPct >= 55f || (part.isGpu && part.loadPct >= 35f))
        return if (critical) Tier.FOREGROUND else Tier.SPARE
    }

    private fun priorityComparator(tiers: Map<String, Tier>): Comparator<Part> {
        return Comparator { a, b ->
            val ta = tiers[a.id] ?: Tier.SPARE
            val tb = tiers[b.id] ?: Tier.SPARE
            if (ta != tb) return@Comparator ta.ordinal.compareTo(tb.ordinal)
            when (ta) {
                Tier.BACKGROUND -> compareValues(if (a.isLittle) 0 else 1, if (b.isLittle) 0 else 1)
                    .let { if (it != 0) it else b.backgroundShare.compareTo(a.backgroundShare) }
                Tier.SPARE -> compareValues(if (a.isLittle) 0 else 1, if (b.isLittle) 0 else 1)
                    .let { if (it != 0) it else a.foregroundShare.compareTo(b.foregroundShare) }
                    .let { if (it != 0) it else a.loadPct.compareTo(b.loadPct) }
                Tier.FOREGROUND -> b.backgroundShare.compareTo(a.backgroundShare)
                    .let { if (it != 0) it else a.loadPct.compareTo(b.loadPct) }
            }
        }
    }

    /** Sorts by cap, makes power non-decreasing (running max), rejects empty/non-finite/invalid data. */
    private fun normalizedProjection(raw: List<ProjectionPoint>): List<ProjectionPoint>? {
        if (raw.isEmpty()) return null
        val sorted = raw.sortedBy { it.capPct }
        var run = 0f
        val out = ArrayList<ProjectionPoint>(sorted.size)
        for (pt in sorted) {
            if (!pt.capPct.isFinite() || pt.capPct < -0.01f || pt.capPct > 100.01f) return null
            if (!pt.powerMw.isFinite() || pt.powerMw <= 0f) return null
            run = maxOf(run, pt.powerMw)
            out.add(pt.copy(capPct = pt.capPct.coerceIn(0f, 100f), powerMw = run))
        }
        return out
    }

    /** Linear interpolation between the model's own projection points; flat below the first point. */
    private fun powerAt(points: List<ProjectionPoint>, capPct: Float): Float {
        if (points.isEmpty()) return 0f
        val cap = capPct.coerceIn(0f, 100f)
        val last = points.size - 1
        if (cap <= points[0].capPct) return points[0].powerMw
        if (cap >= points[last].capPct) return points[last].powerMw
        var i = 1
        while (i <= last) {
            val b = points[i]
            if (cap <= b.capPct) {
                val a = points[i - 1]
                val span = b.capPct - a.capPct
                if (span <= 1e-5f) return b.powerMw
                val t = ((cap - a.capPct) / span).coerceIn(0f, 1f)
                return a.powerMw + (b.powerMw - a.powerMw) * t
            }
            i++
        }
        return points[last].powerMw
    }

    private fun capForCut(
        points: List<ProjectionPoint>,
        floorPct: Float,
        p100: Float,
        cutMw: Float
    ): Float {
        val floor = floorPct.coerceIn(0f, 100f)
        if (cutMw <= 0.001f) return 100f
        val target = p100 - cutMw
        if (target <= powerAt(points, floor) + 0.001f) return floor
        var lo = floor
        var hi = 100f
        repeat(12) {
            val mid = (lo + hi) * 0.5f
            if (powerAt(points, mid) < target) lo = mid else hi = mid
        }
        return hi.coerceIn(floor, 100f)
    }

    private fun projectedTotalW(
        parts: List<Part>,
        caps: Map<String, Float>,
        restW: Float,
        scale: Float,
        normalizedById: Map<String, List<ProjectionPoint>>
    ): Float {
        if (parts.isEmpty() || !scale.isFinite() || scale <= 0f || !restW.isFinite()) return 0f
        var sumMw = 0f
        for (p in parts) {
            val pts = normalizedById[p.id] ?: continue
            sumMw += powerAt(pts, caps[p.id] ?: p.baselineCapPct)
        }
        return (restW + sumMw * scale / 1000f).coerceAtLeast(0f)
    }
}
