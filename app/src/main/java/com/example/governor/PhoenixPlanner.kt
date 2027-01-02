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
 * v12.1.0 Phoenix Boost power planner (pure). Picks one clock ceiling per CPU cluster and the GPU so the
 * calibrated power estimate for the present load fits the limit. Ceilings come down at once when the limit is
 * exceeded and go up one step at a time with a margin, so the draw does not bounce.
 */
class PhoenixPlanner {
    /**
     * [steps] = all allowed clocks in kHz, ascending. Clocks under [baseKhz] are used only when nothing else fits. [loadPct] and [curKhz] are what the
     * part is doing now. [weight] = how much a lost kHz of this part hurts.
     */
    data class Part(val id: String, val steps: List<Long>, val loadPct: Float, val curKhz: Long, val weight: Float,
        val baseKhz: Long = steps.first(), val maxKhz: Long = steps.last(),
        /** v12.8.0: load of the busiest core in this part (the part's own load for the GPU). */
        val peakPct: Float = loadPct,
        /** v12.9.0: share (0..1) of the on-screen app's CPU time running on this cluster. */
        val fgShare: Float = 0f
    )

    data class Plan(val ceilingKhz: Map<String, Long>, val predictedW: Float, val correction: Float)

    private val demandKhz = HashMap<String, Float>()
    /**
     * v12.10.0: how much the GPU counts as the app's own, from how hard it works next to the app's busiest CPU
     * cluster (per-app GPU time is not reported). 0.5 is even; 0 under light GPU load.
     */
    fun gpuShare(gpuLoadPct: Float, appCpuLoadPct: Float): Float {
        val now = if (gpuLoadPct < LEND_PCT) 0f else (0.5f + (gpuLoadPct - appCpuLoadPct) / 50f).coerceIn(0f, 1f)
        gpuHeld += (now - gpuHeld) * 0.3f
        return gpuHeld
    }

    private var gpuHeld = 0f

    private val level = HashMap<String, Int>()

    /** v12.11.0: whether the app's own work steers the budget: 1 on, 0 off. */
    var appFocus = 1f
    /** Busiest-core load that rises at once and falls slowly, so a short pause does not make a part a lender. */
    private val peak = HashMap<String, Float>()
    var correction = 1f
        private set
    private var lastChangeMs = 0L
    private var lastUpMs = 0L

    /** v12.6.0: measured samples that correct the calibration near points already seen. */
    var memory: PhoenixMemory? = null

    /** Estimates already worked out during this step, by the clock step of every part. */
    private val estimates = HashMap<Long, Float>()

    private var missTicks = 0
    private var missW = 0f
    private var missTickMs = 0L
    private var recordedMs = 0L
    private var averageHoldMs = 0L
    private var raiseHoldMs = 0L
    private var overMs = 0f
    private var spent = false
    private var burstTickMs = 0L

    /** v12.22.0: true while the clocks are left alone because the draw sits close enough to the limit. */
    var steady = false
        private set
    private var held: Plan? = null
    private var heldFor: Any? = null
    private val heldLoad = HashMap<String, Float>()
    private val loadAvg = HashMap<String, Float>()
    private var inBandSinceMs = 0L
    private var outSinceMs = 0L

    private fun release() {
        steady = false
        held = null
        inBandSinceMs = 0L
        outSinceMs = 0L
    }

    fun reset() {
        release()
        loadAvg.clear()
        missTicks = 0
        missTickMs = 0L
        recordedMs = 0L
        averageHoldMs = 0L
        raiseHoldMs = 0L
        overMs = 0f
        spent = false
        burstTickMs = 0L
        demandKhz.clear()
        level.clear()
        peak.clear()
        gpuHeld = 0f
        correction = 1f
        lastChangeMs = 0L
        lastUpMs = 0L
    }

    fun step(nowMs: Long, base: CalibratedBase, parts: List<Part>, limitW: Float, measuredW: Float, nowW: Float = 0f,
        sustainMs: Long = 0L
    ): Plan {
        for (p in parts) {
            val load = (p.loadPct / 100f).coerceIn(0f, 1f)
            // A saturated part wants everything: its real demand cannot be seen while it is capped.
            val want = if (load >= SATURATED) p.steps.last().toFloat() else load * p.curKhz
            val prev = demandKhz[p.id] ?: want
            // v12.9.0: a big jump in load is taken at once instead of being eased in.
            val up = if (want - prev > p.maxKhz * JUMP) 1f else DEMAND_UP
            demandKhz[p.id] = prev + (want - prev) * (if (want > prev) up else DEMAND_DOWN)
            peak[p.id] = maxOf(p.peakPct, (peak[p.id] ?: p.peakPct) - PEAK_FALL_PCT)
            val at = level[p.id]
            level[p.id] = if (at == null) p.steps.lastIndex else at.coerceIn(0, p.steps.lastIndex)
        }

        val top = parts.associate { it.id to it.maxKhz }

        fun points(khz: Map<String, Long>, load: Map<String, Float>) = khz.mapValues { (id, f) ->
            PhoenixMemory.Point(f.toFloat() / (top[id] ?: f).coerceAtLeast(1L), (load[id] ?: 0f).coerceIn(0f, 1f))
        }
        // Calibration plus what was measured near this operating point.
        fun drawMw(khz: Map<String, Long>, load: Map<String, Float>): Float =
            base.draw(khz, load, top) * (memory?.ratioAt(points(khz, load)) ?: 1f)

        val nowKhz = parts.associate { it.id to it.curKhz }
        val nowLoad = parts.associate { it.id to it.loadPct / 100f }
        memory?.observe(nowMs, points(nowKhz, nowLoad), measuredW, base.draw(nowKhz, nowLoad, top) / 1000f)

        // Draw may stay above the limit for [sustainMs] in total; only real headroom earns that time back.
        val dt = if (burstTickMs == 0L) 0L else (nowMs - burstTickMs).coerceIn(0L, 1_000L)
        burstTickMs = nowMs
        val draw = if (nowW > 0.3f) nowW else measuredW
        if (draw > limitW * (1f + OVER_BAND)) overMs += dt
        // Steady load held under its top clock is not a lull, so it earns no new over-limit time.
        else if (draw < limitW * REFILL_BELOW && parts.none {
                it.peakPct >= BUSY_PCT && level.getValue(it.id) < it.steps.lastIndex
            }) overMs -= dt * REFILL_RATE
        overMs = overMs.coerceIn(0f, sustainMs.toFloat())
        val wasSpent = spent
        if (overMs >= sustainMs) spent = true else if (overMs <= sustainMs * 0.5f) spent = false
        val allowedW = if (spent) limitW else limitW * BURST_HEADROOM

        // v12.22.0: a phone's draw never sits still. Once it has bounced inside the band for a while, stop adjusting.
        for (p in parts) {
            val prev = loadAvg[p.id] ?: p.loadPct
            loadAvg[p.id] = prev + (p.loadPct - prev) * 0.3f
        }
        val setup: Any = limitW to parts.map { Triple(it.id, it.steps, it.baseKhz) }
        val inBand = draw >= limitW * STEADY_LOW && draw <= limitW * STEADY_HIGH
        held?.let { plan ->
            val loadMoved = parts.any { kotlin.math.abs(loadAvg.getValue(it.id) - (heldLoad[it.id] ?: 0f)) > STEADY_LOAD_PCT }
            if (inBand) outSinceMs = 0L else if (outSinceMs == 0L) outSinceMs = nowMs
            val drifted = outSinceMs != 0L && nowMs - outSinceMs >= STEADY_LEAVE_MS
            if (heldFor == setup && !loadMoved && !drifted) return plan
            release()
        }

        // A miss on the unaveraged reading is recorded and applied at once, not after the average catches up.
        var overshootW = 0f
        if (nowW > 0.3f && nowMs != missTickMs && nowMs - lastChangeMs >= REACT_MS && nowMs - lastUpMs >= REACT_MS) {
            missTickMs = nowMs
            val expected = drawMw(nowKhz, nowLoad) * correction / 1000f
            val high = nowW > allowedW * (1f + OVER_BAND) || nowW > expected * (1f + MISS_HIGH)
            val low = !high && nowW < expected * (1f - MISS_LOW)
            // missTicks counts readings in a row on one side: positive = too high, negative = too low.
            missTicks = when {
                high -> if (missTicks > 0) missTicks + 1 else 1
                low -> if (missTicks < 0) missTicks - 1 else -1
                else -> 0
            }
            // The gentler of the readings, so a single spike does not count.
            missW = when {
                missTicks == 1 || missTicks == -1 -> nowW
                high -> minOf(missW, nowW)
                else -> maxOf(missW, nowW)
            }
            // Overshoots act on the second reading; spare power can wait for more proof.
            if ((missTicks >= 2 || missTicks <= -6) && nowMs - recordedMs >= RECORD_GAP_MS) {
                val calW = base.draw(nowKhz, nowLoad, top) / 1000f
                memory?.record(points(nowKhz, nowLoad), missW, calW, nowMs)
                val learnedW = drawMw(nowKhz, nowLoad) / 1000f
                if (learnedW > 0.1f) correction = (missW / learnedW).coerceIn(MIN_CORRECTION, MAX_CORRECTION)
                if (missW > allowedW * (1f + OVER_BAND)) overshootW = missW - allowedW
                recordedMs = nowMs
                averageHoldMs = nowMs + AVERAGE_HOLD_MS
                missTicks = 0
            }
        }

        // Learn how far the calibration is from the measured draw: quickly when it reads low, slowly when high.
        if (measuredW > 0.3f && nowMs - lastChangeMs >= SETTLE_MS && nowMs >= averageHoldMs) {
            val raw = drawMw(nowKhz, nowLoad) / 1000f
            if (raw > 0.1f) {
                val seen = (measuredW / raw).coerceIn(MIN_CORRECTION, MAX_CORRECTION)
                correction += (seen - correction) * (if (seen > correction) ALPHA_UP else ALPHA_DOWN)
            }
        }

        // Demand is fixed for the rest of this step, so the same clock steps always give the same watts.
        estimates.clear()
        fun estimate(): Float {
            val khz = parts.associate { it.id to it.steps[level.getValue(it.id)] }
            val load = parts.associate { it.id to (demandKhz[it.id] ?: 0f) / khz.getValue(it.id) }
            return drawMw(khz, load) * correction / 1000f
        }
        fun totalW(): Float {
            var key = 0L
            for (p in parts) key = key * 1024L + level.getValue(p.id)
            return estimates[key] ?: estimate().also { estimates[key] = it }
        }

        // Over the limit: lower the part that loses the least work per watt saved, until it fits.
        var w = totalW()
        // The burst time has just run out: take off what is still over, whatever the estimate says.
        if (spent && !wasSpent && dt > 0L && draw > limitW * (1f + OVER_BAND)) overshootW = maxOf(overshootW, draw - limitW)
        // A real overshoot must come down by that much, even where the estimate says it already fits.
        val goalW = if (overshootW > 0f) minOf(allowedW, maxOf(w - overshootW, limitW * 0.7f)) else allowedW
        if (w > allowedW * (1f + OVER_BAND) || overshootW > 0f) {
            if (overshootW > 0f) raiseHoldMs = nowMs + OVERSHOOT_HOLD_MS
            var belowBase = false
            while (w > goalW) {
                var best: Part? = null
                var bestCost = Float.MAX_VALUE
                for (p in parts) {
                    val i = level.getValue(p.id)
                    if (i == 0 || (!belowBase && p.steps[i - 1] < p.baseKhz)) continue
                    level[p.id] = i - 1
                    val saved = (w - totalW()).coerceAtLeast(0.001f)
                    level[p.id] = i
                    val want = demandKhz[p.id] ?: 0f
                    val lost = (minOf(want, p.steps[i].toFloat()) - minOf(want, p.steps[i - 1].toFloat())).coerceAtLeast(0f)
                    // Unused headroom costs next to nothing; among equals the bigger saving wins.
                    val cost = (lost * p.weight + 1f) / saved
                    if (cost < bestCost) {
                        bestCost = cost
                        best = p
                    }
                }
                val chosen = best
                if (chosen == null) {
                    if (belowBase) break
                    belowBase = true
                    continue
                }
                level[chosen.id] = level.getValue(chosen.id) - 1
                lastChangeMs = nowMs
                w = totalW()
            }
        } else if (nowMs >= raiseHoldMs &&
            (!spent || (nowMs - lastChangeMs >= UP_HOLD_MS && nowMs - lastUpMs >= UP_HOLD_MS))
        ) {
            // Room to spare: raise the most starved part by one step, if that still leaves a margin.
            // v12.8.0: a part that is busy and held below its top clock; relaxed parts leave the spare room to it.
            fun busy(p: Part) = (peak[p.id] ?: 0f) >= BUSY_PCT
            // v12.8.1: how much of its room above base a part may give up: all at 35% load, none at 75%.
            // A cluster running most of the on-screen app lends less; all of the app there means it lends nothing.
            fun share(p: Part) = ((BUSY_PCT - (peak[p.id] ?: 100f)) / (BUSY_PCT - LEND_PCT)).coerceIn(0f, 1f) *
                (1f - ((p.fgShare - 0.5f) * 2f).coerceIn(0f, 1f) * appFocus)
            // How far short of its demand a part is; the on-screen app's cluster counts for more.
            fun starve(p: Part): Float {
                val short = ((demandKhz[p.id] ?: 0f) - p.steps[level.getValue(p.id)]) * p.weight
                val pull = 1f + p.fgShare * appFocus * FOCUS_PULL
                return if (short > 0f) short * pull else short / pull
            }
            fun lendFloorKhz(p: Part) = maxOf(p.baseKhz, p.maxKhz - ((p.maxKhz - p.baseKhz) * share(p)).toLong())
            do {
                var raised = false
                val order = parts.sortedByDescending { starve(it) }
                for (p in order) {
                    val i = level.getValue(p.id)
                    if (i >= p.steps.lastIndex) continue
                    // Do not hand lent room back while a busy one is still waiting for it.
                    if (share(p) > 0f && p.steps[i] >= lendFloorKhz(p) && (demandKhz[p.id] ?: 0f) <= p.steps[i] * BUSY_PCT / 100f &&
                        parts.any { busy(it) && level.getValue(it.id) < it.steps.lastIndex }) continue
                    level[p.id] = i + 1
                    val next = totalW()
                    if (next <= allowedW * (1f - UP_MARGIN)) {
                        lastUpMs = nowMs
                        w = next
                        raised = true
                        break
                    }
                    level[p.id] = i
                }
            } while (raised && !spent)

            // Nothing left to hand out: move budget from a less loaded part to the busiest one.
            if (lastUpMs != nowMs && nowMs - lastChangeMs >= UP_HOLD_MS) {
                val borrowers = parts.filter { busy(it) && level.getValue(it.id) < it.steps.lastIndex }
                    .sortedByDescending { starve(it) }
                for (to in borrowers) {
                    val before = HashMap(level)
                    val roomW = maxOf(allowedW * (1f - UP_MARGIN), minOf(w, allowedW))
                    level[to.id] = level.getValue(to.id) + 1
                    var next = totalW()
                    while (next > roomW) {
                        // The lender step that saves the most. Base clocks stay, and it must not become busy itself.
                        var from: Part? = null
                        var fromW = next
                        for (p in parts) {
                            val i = level.getValue(p.id)
                            if (p.id == to.id || share(p) <= 0f || i == 0 || p.steps[i - 1] < lendFloorKhz(p)) continue
                            if ((demandKhz[p.id] ?: 0f) > p.steps[i - 1] * BUSY_PCT / 100f) continue
                            level[p.id] = i - 1
                            val without = totalW()
                            level[p.id] = i
                            if (without < fromW) {
                                fromW = without
                                from = p
                            }
                        }
                        val lender = from ?: break
                        level[lender.id] = level.getValue(lender.id) - 1
                        next = fromW
                    }
                    if (next <= roomW) {
                        w = next
                        lastChangeMs = nowMs
                        lastUpMs = nowMs
                        break
                    }
                    level.putAll(before)
                }
            }
        }
        val result = Plan(parts.associate { it.id to it.steps[level.getValue(it.id)] }, w, correction)
        // Not while burst time is left: the planner is still allowed to go above the limit then.
        val limited = (spent || sustainMs == 0L) && parts.any { level.getValue(it.id) < it.steps.lastIndex }
        if (!inBand || !limited) inBandSinceMs = 0L
        else if (inBandSinceMs == 0L) inBandSinceMs = nowMs
        else if (nowMs - inBandSinceMs >= STEADY_AFTER_MS) {
            steady = true
            held = result
            heldFor = setup
            heldLoad.clear()
            heldLoad.putAll(loadAvg)
            missTicks = 0
        }
        return result
    }

    private companion object {
        /** Close enough: 4.6 to 5.3 W on a 5 W limit. */
        const val STEADY_LOW = 0.92f
        const val STEADY_HIGH = 1.06f
        const val STEADY_AFTER_MS = 1_500L
        const val STEADY_LEAVE_MS = 800L
        const val STEADY_LOAD_PCT = 20f
        const val BURST_HEADROOM = 1.5f
        const val REFILL_BELOW = 0.9f
        const val REFILL_RATE = 0.5f
        const val REACT_MS = 500L
        const val RECORD_GAP_MS = 1_000L
        const val AVERAGE_HOLD_MS = 2_000L
        const val OVERSHOOT_HOLD_MS = 1_500L
        const val MISS_HIGH = 0.08f
        const val MISS_LOW = 0.15f
        const val SATURATED = 0.92f
        /** A part this busy never lends, and may borrow. */
        const val BUSY_PCT = 75f
        /** At or under this a part lends in full; the amount tapers to none at [BUSY_PCT]. */
        const val LEND_PCT = 35f
        const val PEAK_FALL_PCT = 10f
        /** How much a full-strength app share raises a part's claim on spare budget. */
        const val FOCUS_PULL = 3f
        const val DEMAND_UP = 0.4f
        /** A rise of more than this share of the top clock counts as a jump. */
        const val JUMP = 0.2f
        const val DEMAND_DOWN = 0.08f
        const val SETTLE_MS = 800L
        const val UP_HOLD_MS = 150L
        const val OVER_BAND = 0.03f
        const val UP_MARGIN = 0.04f
        const val ALPHA_UP = 0.15f
        const val ALPHA_DOWN = 0.04f
        const val MIN_CORRECTION = 0.6f
        const val MAX_CORRECTION = 2.5f
    }
}
