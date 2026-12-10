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
 * v5.4.8 sensor freshness (pure, no Android dependencies).
 *
 * Two things the old per-tick read did not account for:
 *
 *  1. **Nodes update slower than the loop runs.** MTK thermal zones refresh every 1-5 s, several Qualcomm tsens
 *     zones every 5-10 s, while the control tick runs every 200-400 ms. The same sample was therefore fed into
 *     the EMA, the peak latch, the heat predictor and the arbiter ten or more times. Nothing was technically
 *     wrong in the maths, but one measurement was integrated as if it were many: fast overshoot on the way up,
 *     and a cut that stayed on after the temperature had already fallen.
 *  2. **The scale is not a constant.** The same zone can report Celsius (45), tenths (452) or millidegrees
 *     (45000) depending on the driver, and some report Celsius as a float ("45.2"). Discovery used to guess the
 *     scale once from a single sample, so a zone that happened to read 0 at that moment was scaled by 1 for the
 *     rest of the session and then filtered out as implausible.
 *
 * [Gate] resolves the scale per node on every read and learns the node's own update cadence, so "fresh" means
 * "this node produced a new value", not "the loop ticked again".
 */
object SensorFreshness {

    /** Used until a node has been seen to change often enough to know better. */
    const val DEFAULT_CADENCE_MS = 2_000L
    const val MIN_CADENCE_MS = 400L
    const val MAX_CADENCE_MS = 8_000L
    /** A sample older than cadence x this is stale. */
    const val STALE_FACTOR = 2.5f
    const val MIN_STALE_MS = 1_500L
    const val MAX_STALE_MS = 12_000L
    /** Plausible die/board temperature window in Celsius. */
    const val MIN_PLAUSIBLE_C = -30f
    const val MAX_PLAUSIBLE_C = 125f

    /** Scales kernels actually use: Celsius, tenths, hundredths, millidegrees. */
    val DIVISOR_CANDIDATES = floatArrayOf(1f, 10f, 100f, 1000f)

    data class Sample(
        /** Temperature in Celsius, or the last good one when the node could not be read. */
        val tempC: Float,
        /** Parsed raw value (the node's own units). */
        val raw: Double,
        /** The node produced a different value than the previous read. */
        val changed: Boolean,
        /** Time since the node last produced a different value. */
        val ageMs: Long,
        /** False when this is a repeated value older than the node's own update cadence allows. */
        val fresh: Boolean,
        /** Learned update interval of the node (ms). */
        val cadenceMs: Long,
        /** Divisor this read used. */
        val divisor: Float
    )

    /** Temperature for [raw] under [divisor], or null when the result is not a plausible temperature. */
    fun plausibleC(raw: Double, divisor: Float): Float? {
        if (raw <= 0.0 || divisor <= 0f) return null
        val t = (raw / divisor).toFloat()
        return if (t.isFinite() && t in MIN_PLAUSIBLE_C..MAX_PLAUSIBLE_C) t else null
    }

    /**
     * The divisor to read [raw] with. [hint] is kept while it still gives a plausible temperature, so a node
     * never flips scale between reads; otherwise the first candidate that is plausible wins.
     * Fractional raw values are Celsius already (some drivers publish "45.2").
     */
    fun resolveDivisor(raw: Double, hint: Float): Float? {
        if (raw <= 0.0) return null
        if (plausibleC(raw, hint) != null) return hint
        // A fractional value cannot be in tenths or millidegrees.
        if (raw != kotlin.math.floor(raw) && plausibleC(raw, 1f) != null) return 1f
        for (d in DIVISOR_CANDIDATES) if (plausibleC(raw, d) != null) return d
        return null
    }

    /**
     * v5.4.8: how many control ticks one sample of a node spans, used to time-correct smoothing.
     * Clamped to 1..16: a sample is never integrated less than once, and the correction never
     * turns the filter into a snap.
     */
    fun ticksSpanned(cadenceMs: Long, tickMs: Long): Float {
        if (tickMs <= 0L || cadenceMs <= 0L) return 1f
        return (cadenceMs.toFloat() / tickMs.toFloat()).coerceIn(1f, 16f)
    }

    /**
     * Reads one temperature node and keeps its state. One instance per engine; [reset] on config/hardware change.
     */
    class Gate(
        private val minCadenceMs: Long = MIN_CADENCE_MS,
        private val maxCadenceMs: Long = MAX_CADENCE_MS,
        private val staleFactor: Float = STALE_FACTOR
    ) {
        private class Node {
            var divisor = 0f
            var lastRaw = Double.NaN
            var lastChangeMs = -1L
            var cadenceMs = DEFAULT_CADENCE_MS
            var lastTempC = 0f
            var everResolved = false
        }

        private val nodes = HashMap<String, Node>()

        fun reset() = nodes.clear()

        /** Nodes seen so far, for the log/diagnostics. */
        val nodeCount: Int get() = nodes.size

        /**
         * @param rawText  contents of the node (already read)
         * @param hintDivisor the discovery-time guess, used only as a starting point
         * @return the sample, or null when the node has never produced a plausible value
         */
        fun observe(path: String, rawText: String?, hintDivisor: Float, nowMs: Long): Sample? {
            val node = nodes.getOrPut(path) {
                Node().apply { divisor = if (hintDivisor > 0f) hintDivisor else 1f }
            }
            val raw = rawText?.trim()?.toDoubleOrNull()
            if (raw == null || raw <= 0.0) return staleSample(node, nowMs)

            val divisor = resolveDivisor(raw, node.divisor) ?: return staleSample(node, nowMs)
            if (divisor != node.divisor) {
                node.divisor = divisor
                node.everResolved = true
            }
            val tempC = plausibleC(raw, divisor) ?: return staleSample(node, nowMs)
            node.lastTempC = tempC

            val changed = !node.lastRaw.isNaN() && raw != node.lastRaw
            if (node.lastRaw.isNaN()) {
                // First read: no cadence known yet, count it as a change so the tick can use it.
                node.lastRaw = raw
                node.lastChangeMs = nowMs
                return Sample(tempC, raw, changed = true, ageMs = 0L, fresh = true, cadenceMs = node.cadenceMs, divisor = divisor)
            }

            if (changed) {
                val interval = nowMs - node.lastChangeMs
                if (node.lastChangeMs >= 0L && interval in minCadenceMs..maxCadenceMs) {
                    // Slow EMA: one long gap (a wake-up from sleep) must not become the new cadence.
                    node.cadenceMs = (node.cadenceMs * 0.7f + interval * 0.3f).toLong()
                        .coerceIn(minCadenceMs, maxCadenceMs)
                }
                node.lastChangeMs = nowMs
            }
            node.lastRaw = raw

            val ageMs = if (node.lastChangeMs < 0L) 0L else (nowMs - node.lastChangeMs).coerceAtLeast(0L)
            val staleAfter = (node.cadenceMs * staleFactor).coerceIn(MIN_STALE_MS.toFloat(), MAX_STALE_MS.toFloat())
            return Sample(
                tempC = tempC,
                raw = raw,
                changed = changed,
                ageMs = ageMs,
                fresh = changed || ageMs <= staleAfter,
                cadenceMs = node.cadenceMs,
                divisor = divisor
            )
        }

        private fun staleSample(node: Node, nowMs: Long): Sample? {
            if (node.lastRaw.isNaN()) return null
            val ageMs = if (node.lastChangeMs < 0L) Long.MAX_VALUE else (nowMs - node.lastChangeMs).coerceAtLeast(0L)
            return Sample(
                tempC = node.lastTempC,
                raw = node.lastRaw,
                changed = false,
                ageMs = ageMs,
                fresh = false,
                cadenceMs = node.cadenceMs,
                divisor = node.divisor
            )
        }
    }

}
