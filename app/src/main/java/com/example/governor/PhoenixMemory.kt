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

import java.io.File
import kotlin.math.abs
import kotlin.math.exp
import org.json.JSONArray
import org.json.JSONObject

/**
 * v12.6.0: at most [MAX] steady moments the phone really went through: clocks and loads in, measured watts out.
 * Each keeps measured / calibrated, which corrects estimates for nearby operating points only.
 */
class PhoenixMemory(private val file: File? = null, private val onSample: (String) -> Unit = {}) {
    /** [clock] is the fraction of the part's top clock, [load] is 0..1. */
    data class Point(val clock: Float, val load: Float)

    data class Sample(
        val at: Map<String, Point>,
        val watts: Float,
        val minW: Float,
        val maxW: Float,
        val calW: Float,
        val hits: Int,
        val timeMs: Long,
        val context: String
    ) {
        val ratio: Float get() = (watts / calW).coerceIn(0.6f, 2.5f)
    }

    /** App and temperature at the moment, stored with the sample. */
    @Volatile var context = ""

    private val samples = ArrayList<Sample>()
    private var signature = ""
    private var dirty = false
    private var savedMs = 0L

    private var startMs = 0L
    private var lastMs = 0L
    private var anchor: Map<String, Point> = emptyMap()
    private val sums = HashMap<String, Point>()
    private var ticks = 0
    private var wattSum = 0f
    private var wattCount = 0
    private var low = 0f
    private var high = 0f

    init {
        load()
    }

    @Synchronized fun snapshot(): List<Sample> = samples.toList()

    /** Samples only mean something against the calibration they were measured with. */
    @Synchronized
    fun bind(calibration: String) {
        if (calibration == signature) return
        if (signature.isNotEmpty()) {
            samples.clear()
            hot = null
        }
        signature = calibration
        startMs = 0L
        dirty = true
    }

    /** The samples flattened for the control loop, rebuilt only after they change. */
    private class Hot(val ids: Array<String>, val values: FloatArray, val ratio: Float, val weight: Float)
    private var hot: List<Hot>? = null
    private var typical = 1f

    private fun hot(): List<Hot> = hot ?: samples.map { s ->
        val ids = s.at.keys.toTypedArray()
        val values = FloatArray(ids.size * 2)
        for ((i, id) in ids.withIndex()) {
            values[2 * i] = s.at.getValue(id).clock
            values[2 * i + 1] = s.at.getValue(id).load
        }
        Hot(ids, values, s.ratio, 0.5f + minOf(s.hits, 8) / 16f)
    }.also { list ->
        hot = list
        typical = if (list.isEmpty()) 1f else list.map { it.ratio }.average().toFloat()
    }

    /** Measured / calibrated expected at this operating point. 1 where nothing similar was seen. */
    @Synchronized
    fun ratioAt(at: Map<String, Point>): Float {
        var sum = PRIOR
        var weights = PRIOR
        val list = hot()
        for (k in list.indices) {
            val h = list[k]
            if (h.ids.size != at.size) continue
            var d = 0f
            var i = 0
            while (i < h.ids.size) {
                val p = at[h.ids[i]] ?: break
                val c = p.clock - h.values[2 * i]
                val l = p.load - h.values[2 * i + 1]
                d += c * c + 2f * l * l
                i++
            }
            if (i == 0 || i < h.ids.size) continue
            val x = d / i / (2f * REACH * REACH)
            // Too far to matter: skip the exp.
            if (x > 8f) continue
            val w = exp(-x) * h.weight
            sum += w * h.ratio
            weights += w
        }
        return sum / weights
    }

    @Synchronized
    fun typicalRatio(): Float {
        hot()
        return typical
    }

    /** Called every driven tick. A sample is taken once clocks and loads have held still for [HOLD_MS]. */
    @Synchronized
    fun observe(nowMs: Long, at: Map<String, Point>, watts: Float, calW: Float) {
        val moved = startMs == 0L || nowMs - lastMs > 1500L || at.keys != anchor.keys || at.any { (id, p) ->
            val a = anchor.getValue(id)
            abs(p.clock - a.clock) > 0.08f || abs(p.load - a.load) > 0.15f
        }
        lastMs = nowMs
        if (watts <= 0.3f || calW <= 0.1f) {
            startMs = 0L
            return
        }
        if (moved) {
            startMs = nowMs
            anchor = at
            sums.clear()
            ticks = 0
            wattSum = 0f
            wattCount = 0
        }
        for ((id, p) in at) {
            val s = sums[id] ?: Point(0f, 0f)
            sums[id] = Point(s.clock + p.clock, s.load + p.load)
        }
        ticks++
        // The measured watts are a moving average: only the second half of the window belongs to this state.
        if (nowMs - startMs >= HOLD_MS / 2) {
            low = if (wattCount == 0) watts else minOf(low, watts)
            high = if (wattCount == 0) watts else maxOf(high, watts)
            wattSum += watts
            wattCount++
        }
        if (nowMs - startMs < HOLD_MS || wattCount == 0) return
        val mean = sums.mapValues { Point(it.value.clock / ticks, it.value.load / ticks) }
        val w = wattSum / wattCount
        startMs = 0L
        // Draw still swinging: not a clean reading.
        if (high - low > w * 0.25f) return
        add(Sample(mean, w, low, high, calW, 1, nowMs, context))
    }

    /** A miss seen right now: stored at once, and it outweighs what was stored for this point before. */
    @Synchronized
    fun record(at: Map<String, Point>, watts: Float, calW: Float, nowMs: Long) {
        if (watts <= 0.3f || calW <= 0.1f) return
        add(Sample(at, watts, watts, watts, calW, 1, nowMs, context), MISS_SHARE)
    }

    @Synchronized
    fun add(sample: Sample, share: Float = 0.25f) {
        val near = samples.indices.minByOrNull { distance(sample.at, samples[it].at) }
        if (near != null && distance(sample.at, samples[near].at) < SAME) {
            samples[near] = merge(samples[near], sample, share)
        } else {
            samples.add(sample)
            // Full: fold the two most alike together, so the set stays spread over what the phone does.
            if (samples.size > MAX) {
                var a = 0
                var b = 1
                var best = Float.MAX_VALUE
                for (i in samples.indices) for (j in i + 1 until samples.size) {
                    val d = distance(samples[i].at, samples[j].at)
                    if (d < best) {
                        best = d
                        a = i
                        b = j
                    }
                }
                samples[a] = merge(samples[a], samples[b])
                samples.removeAt(b)
            }
        }
        hot = null
        dirty = true
        val parts = sample.at.entries.sortedBy { it.key }.joinToString(", ") {
            "${it.key} ${(it.value.clock * 100).toInt()}% clock ${(it.value.load * 100).toInt()}% load"
        }
        onSample(
            "Sample ${samples.size}/$MAX: $parts -> ${"%.2f".format(sample.watts)} W " +
                "(${"%.2f".format(sample.minW)}-${"%.2f".format(sample.maxW)}, calibration said ${"%.2f".format(sample.calW)}) ${sample.context}"
        )
    }

    /** The newer reading always counts for at least [share], so old behaviour fades out. */
    private fun merge(x: Sample, y: Sample, share: Float = 0.25f): Sample {
        val old = if (x.timeMs <= y.timeMs) x else y
        val new = if (old === x) y else x
        val t = maxOf(share, new.hits.toFloat() / (old.hits + new.hits))
        fun mix(a: Float, b: Float) = a + (b - a) * t
        val at = old.at.mapValues { (id, p) ->
            val q = new.at[id] ?: p
            Point(mix(p.clock, q.clock), mix(p.load, q.load))
        }
        return Sample(
            at, mix(old.watts, new.watts), mix(old.minW, new.minW), mix(old.maxW, new.maxW), mix(old.calW, new.calW),
            minOf(old.hits + new.hits, 99), new.timeMs, new.context
        )
    }

    /** Mean squared gap over the parts; load matters twice as much as clock. */
    private fun distance(a: Map<String, Point>, b: Map<String, Point>): Float {
        var sum = 0f
        var n = 0
        for ((id, p) in a) {
            val q = b[id] ?: return 4f
            sum += (p.clock - q.clock) * (p.clock - q.clock) + 2f * (p.load - q.load) * (p.load - q.load)
            n++
        }
        return if (n == 0) 4f else sum / n
    }

    @Synchronized
    fun saveDue(nowMs: Long): Boolean = dirty && nowMs - savedMs >= 30_000L

    /** Saves at most every 30 s unless [force]d. */
    @Synchronized
    fun flush(nowMs: Long, force: Boolean = false) {
        val f = file ?: return
        if (!dirty || (!force && nowMs - savedMs < 30_000L)) return
        savedMs = nowMs
        val arr = JSONArray()
        for (s in samples) {
            val at = JSONObject()
            for ((id, p) in s.at) at.put(id, JSONArray().put(p.clock.toDouble()).put(p.load.toDouble()))
            arr.put(
                JSONObject().put("at", at).put("w", s.watts.toDouble()).put("lo", s.minW.toDouble())
                    .put("hi", s.maxW.toDouble()).put("cal", s.calW.toDouble()).put("n", s.hits)
                    .put("t", s.timeMs).put("ctx", s.context)
            )
        }
        try {
            f.writeText(JSONObject().put("sig", signature).put("samples", arr).toString())
            dirty = false
        } catch (_: Throwable) {
        }
    }

    private fun load() {
        val f = file ?: return
        try {
            if (!f.exists()) return
            val root = JSONObject(f.readText())
            val arr = root.getJSONArray("samples")
            for (i in 0 until minOf(arr.length(), MAX)) {
                val o = arr.getJSONObject(i)
                val at = o.getJSONObject("at")
                val points = HashMap<String, Point>()
                for (id in at.keys()) {
                    val p = at.getJSONArray(id)
                    points[id] = Point(p.getDouble(0).toFloat(), p.getDouble(1).toFloat())
                }
                samples.add(
                    Sample(
                        points, o.getDouble("w").toFloat(), o.getDouble("lo").toFloat(), o.getDouble("hi").toFloat(),
                        o.getDouble("cal").toFloat(), o.getInt("n"), o.getLong("t"), o.optString("ctx")
                    )
                )
            }
            signature = root.optString("sig")
        } catch (_: Throwable) {
            samples.clear()
        }
    }

    private companion object {
        const val MAX = 20
        const val HOLD_MS = 4_000L
        const val REACH = 0.18f
        const val PRIOR = 0.05f
        const val MISS_SHARE = 0.7f
        const val SAME = 0.006f
    }
}
