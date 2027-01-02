package com.example.benchmark

import com.example.model.HardwareSpec
import org.json.JSONObject
import java.io.File

/** One idle-measured point; [clocks] is only filled for CPU+GPU mixes. */
data class IdlePoint(val idleMw: Float, val s: OppSample, val clocks: Map<String, Int> = emptyMap())

/** Partial calibration kept between idle sessions. */
class IdleStore(private val file: File) {
    /** Saved points, plus those an existing calibration already measured. */
    fun load(old: CalibrationProfile?): LinkedHashMap<String, IdlePoint> {
        val out = LinkedHashMap<String, IdlePoint>()
        old?.components?.forEach { (id, list) ->
            list.forEach { s ->
                // CPU keys are in kHz. GPU keys are table positions, so those are measured again.
                if (id != "gpu") out["$id@${s.requestedMhz * 1000L}"] = IdlePoint(old.idleMw, s)
            }
        }
        try {
            val root = JSONObject(file.readText())
            for (k in root.keys()) {
                val o = root.getJSONObject(k)
                val c = o.getJSONObject("c")
                out[k] = IdlePoint(
                    o.getDouble("i").toFloat(),
                    OppSample(o.getInt("q"), o.getInt("a"), o.getDouble("w").toFloat(), o.getInt("n"),
                        o.optDouble("r", Double.NaN).toFloat(), o.getInt("k")),
                    c.keys().asSequence().associateWith { c.getInt(it) }
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun save(points: Map<String, IdlePoint>) {
        val root = JSONObject()
        for ((key, p) in points) {
            val o = JSONObject().put("i", p.idleMw.toDouble()).put("q", p.s.requestedMhz).put("a", p.s.achievedMhz)
                .put("w", p.s.mw.toDouble()).put("n", p.s.samples).put("k", p.s.cores)
                .put("c", JSONObject(p.clocks))
            if (!p.s.rate.isNaN() && !p.s.rate.isInfinite()) o.put("r", p.s.rate.toDouble())
            root.put(key, o)
        }
        file.writeText(root.toString())
    }

    fun clear() { file.delete() }

    fun assemble(done: Map<String, IdlePoint>, kernel: String, device: String, app: String, hw: HardwareSpec): CalibrationProfile {
        val idle = done.values.map { it.idleMw }.sorted()[done.size / 2]
        val points = done.filterKeys { !it.startsWith("half") && !it.startsWith("mix") }.entries
            .groupBy({ it.key.substringBefore('@') }, { it.value.s })
        val half = points.keys.associateWith { id ->
            val h = done["half@$id"]?.s?.mw ?: 0f
            val full = points.getValue(id).maxByOrNull { it.achievedMhz }?.mw ?: 0f
            if (full > 0f) (h / full).coerceIn(0.18f, 1f) else 1f
        }
        val plain = CalibrationProfile(kernel, device, System.currentTimeMillis(), app, false, idle, points, 0f, half)
        val base = plain.toBase()
        val mixes = CalibrationRules.mixes(true)
        val top = hw.gpu.oppTable.maxOf { it.freqKhz }
        val combined = done.entries.filter { it.key.startsWith("mix@") }.map { (key, p) ->
            val mix = mixes[key.substringAfter('@').toInt()]
            var predicted = idle
            var clock = 0f
            for (c in hw.cpuPolicies) {
                val mhz = p.clocks["cpu${c.policyId}"] ?: 0
                val id = "cpu_${c.policyId}"
                base.curves[id]?.let { predicted += it.at(mhz).first * base.loadShare(id, mix.cpuLoad / 100f) }
                clock += mhz * 1000f / c.availableFreqsKhz.max()
            }
            val gpuMhz = p.clocks["gpu"] ?: 0
            base.curves["gpu"]?.let { predicted += it.at(gpuMhz).first * base.loadShare("gpu", mix.gpuLoad / 100f) }
            CombinedSample((clock * 100f / hw.cpuPolicies.size).toInt(), mix.cpuLoad, predicted, idle + p.s.mw,
                (gpuMhz * 100_000f / top).toInt(), mix.gpuLoad)
        }
        val full = combined.filter { it.loadPct == 100 && it.gpuLoadPct == 100 }
        val error = full.map { kotlin.math.abs(it.predictedMw - it.measuredMw) / it.measuredMw * 100f }.average().toFloat()
        return plain.copy(combinedErrorPct = error, combined = combined)
    }
}
