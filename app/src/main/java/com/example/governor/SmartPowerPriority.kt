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
 */
object SmartPowerPriority {
    /** A usable little-core floor: percent of the cluster's allowed frequency range. */
    const val LITTLE_CORE_FLOOR_PCT = 55f
    /** Share of a part's load that counts as background-heavy. */
    const val BACKGROUND_HEAVY_SHARE = 0.5f
    const val ALL_FOREGROUND_SHARE = 0.92f
    const val ALL_BACKGROUND_SHARE = 0.08f
    /** v7.0: trust predictions only while the recent model error stays within this band. */
    const val MAX_RECENT_ERROR_PCT = 8f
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
        /** Minimum cap this part may be given (safety floor, raised for little cores by [floorFor]). */
        val floorPct: Float = 0f,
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
        var drawTrendWPerSec: Float = 0f
    )

    class Controller {
        private var state = State()

        fun reset() {
            // In place: the engine may call this every control tick while the switch is off.
            state.cutMw.clear()
            state.lastFastW = Float.NaN
            state.lastNowMs = 0L
            state.drawTrendWPerSec = 0f
        }

        fun step(input: Input): Output = stepInternal(state, input)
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

        fun fallback(reason: String): Output {
            s.cutMw.clear()
            val tiers = input.parts.associate { it.id to classifyTier(it) }
            val predW = projectedTotalW(input.parts, baselineCaps, input.restW, input.scale)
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

        if (input.parts.isEmpty()) return fallback("no parts")
        if (!input.attributionReliable) return fallback("background attribution unavailable")
        val activeParts = input.parts.filter { it.loadPct >= 5f || it.isGpu && it.loadPct >= 5f }
        if (activeParts.isNotEmpty() && activeParts.all {
                it.foregroundShare >= ALL_FOREGROUND_SHARE && it.backgroundShare <= ALL_BACKGROUND_SHARE
            }
        ) {
            return fallback("all load foreground")
        }
        if (!input.scale.isFinite() || input.scale <= 0f || !input.restW.isFinite() || input.restW < 0f) {
            return fallback("model scale unavailable")
        }
        val pointsById = HashMap<String, List<ProjectionPoint>>()
        for (p in input.parts) {
            val pts = normalizedProjection(p.projection)
            if (pts == null) return fallback("empty or invalid model for ${p.id}")
            val p0 = powerAt(pts, 100f)
            val floor = floorFor(p, floorSafety)
            val pFloor = powerAt(pts, floor)
            if (!p0.isFinite() || p0 <= 0f) return fallback("invalid model power for ${p.id}")
            // A projection with no power change over its usable range cannot guide a cut.
            if (floor < 99.5f && p0 <= pFloor + 0.5f) return fallback("flat model for ${p.id}")
            pointsById[p.id] = pts
        }
        val error = input.modelErrorPct
        val trusted = input.modelTrusted && error.isFinite() && error >= 0f && error <= MAX_RECENT_ERROR_PCT
        if (!trusted) return fallback("model error ${if (error.isFinite()) "%.1f".format(java.util.Locale.US, error) else "unknown"}%")

        val tiers = input.parts.associate { it.id to classifyTier(it) }
        val ranked = input.parts.sortedWith(priorityComparator(tiers))

        fun pAt(p: Part, capPct: Float): Float = powerAt(pointsById.getValue(p.id), capPct)
        val p100 = input.parts.associate { it.id to pAt(it, 100f) }
        val floorById = input.parts.associate { p ->
            // Little cores keep a usable floor, but a baseline that is already lower (a strong cap) is not raised.
            val littleFloor = floorFor(p, floorSafety)
            val base = baselineCaps.getValue(p.id)
            p.id to minOf(littleFloor, base).coerceIn(0f, 100f)
        }
        val pFloor = input.parts.associate { it.id to pAt(it, floorById.getValue(it.id)) }
        val capacity = input.parts.associate { it.id to (p100.getValue(it.id) - pFloor.getValue(it.id)).coerceAtLeast(0f) }

        var baselineCutMw = 0f
        for (p in input.parts) {
            val baseCap = baselineCaps.getValue(p.id)
            baselineCutMw += (p100.getValue(p.id) - pAt(p, baseCap)).coerceAtLeast(0f)
        }
        val predictedAtBaselineW = (input.restW + input.parts.sumOf {
            pAt(it, baselineCaps.getValue(it.id)).toDouble()
        }.toFloat() * input.scale / 1000f).coerceAtLeast(0f)

        // Predictive early action. Measured draw is the veto: comfortably below the limit means no extra cut.
        val measuredSafe = measured > 0f && measured < limit * RELEASE_SAFE_FRAC
        val nearLimit = limit > 0f && (measured >= limit * NEAR_LIMIT_FRAC || fast >= limit * 0.95f)
        val predictedExcessW = if (!measuredSafe && nearLimit) {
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

        val capsOut = LinkedHashMap<String, Float>()
        val cutOut = LinkedHashMap<String, Float>()
        for (p in input.parts) {
            val cut = (cuts[p.id] ?: 0f).coerceIn(0f, capacity.getValue(p.id))
            val cap = capForCut(pointsById.getValue(p.id), floorById.getValue(p.id), p100.getValue(p.id), cut)
            capsOut[p.id] = cap
            cutOut[p.id] = cut
        }
        val predictedAfterW = (input.restW + input.parts.sumOf {
            pAt(it, capsOut.getValue(it.id)).toDouble()
        }.toFloat() * input.scale / 1000f).coerceAtLeast(0f)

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
        if (cap <= points.first().capPct) return points.first().powerMw
        if (cap >= points.last().capPct) return points.last().powerMw
        for (i in 1 until points.size) {
            val b = points[i]
            if (cap <= b.capPct) {
                val a = points[i - 1]
                val span = b.capPct - a.capPct
                if (span <= 1e-5f) return b.powerMw
                val t = ((cap - a.capPct) / span).coerceIn(0f, 1f)
                return a.powerMw + (b.powerMw - a.powerMw) * t
            }
        }
        return points.last().powerMw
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
        repeat(24) {
            val mid = (lo + hi) * 0.5f
            if (powerAt(points, mid) < target) lo = mid else hi = mid
        }
        return hi.coerceIn(floor, 100f)
    }

    private fun projectedTotalW(
        parts: List<Part>,
        caps: Map<String, Float>,
        restW: Float,
        scale: Float
    ): Float {
        if (parts.isEmpty() || !scale.isFinite() || scale <= 0f || !restW.isFinite()) return 0f
        var sumMw = 0f
        for (p in parts) {
            val pts = normalizedProjection(p.projection) ?: continue
            sumMw += powerAt(pts, caps[p.id] ?: p.baselineCapPct)
        }
        return (restW + sumMw * scale / 1000f).coerceAtLeast(0f)
    }
}
