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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

data class AppUsageRow(
    val pkg: String,
    val foregroundMs: Long,
    /** CPU cluster policy id to average load in percent. */
    val cpuPct: List<Pair<Int, Float>>,
    /** Average GPU load in percent, or null when the GPU load was never readable. */
    val gpuPct: Float?
)

/**
 * Time-weighted CPU and GPU load per foreground app, kept in 15 minute buckets for 24 hours.
 * The loads are for the whole device while the app is on screen. Nothing extra is read from the system.
 */
class AppUsageLog(private val file: File, private val scope: CoroutineScope? = null) {

    companion object {
        const val BUCKET_MS = 15 * 60_000L
        private const val KEEP_BUCKETS = 96L
        private const val MAX_GAP_MS = 10_000L
        private const val SAVE_EVERY_MS = 5 * 60_000L
        private const val MAX_POLICY = 16
    }

    private class Acc {
        var ms = 0L
        var gpuMs = 0L
        var gpuSum = 0.0
        val cpuSum = DoubleArray(MAX_POLICY)
        val cpuMs = LongArray(MAX_POLICY)

        fun add(o: Acc) {
            ms += o.ms
            gpuMs += o.gpuMs
            gpuSum += o.gpuSum
            for (i in 0 until MAX_POLICY) {
                cpuSum[i] += o.cpuSum[i]
                cpuMs[i] += o.cpuMs[i]
            }
        }
    }

    private val buckets = HashMap<Long, HashMap<String, Acc>>()
    private val writeLock = Any()
    private var lastMs = 0L
    private var lastSaveMs = 0L
    private var dirty = false

    /** A blank [pkg] (screen off or unknown app) records nothing and ends the current interval. */
    fun record(
        nowMs: Long, pkg: String, policyIds: IntArray, cpuLoadPct: FloatArray, clusterCount: Int, gpuLoadPct: Float
    ) {
        var save = false
        synchronized(this) {
            if (pkg.isBlank()) {
                lastMs = 0L
                return
            }
            val dt = if (lastMs > 0L) nowMs - lastMs else 0L
            lastMs = nowMs
            if (dt <= 0L || dt > MAX_GAP_MS) return
            val bucket = nowMs / BUCKET_MS
            val apps = buckets[bucket] ?: HashMap<String, Acc>().also {
                buckets[bucket] = it
                prune(bucket)
            }
            val a = apps.getOrPut(pkg) { Acc() }
            a.ms += dt
            for (i in 0 until clusterCount) {
                val id = policyIds[i]
                if (id !in 0 until MAX_POLICY) continue
                a.cpuSum[id] += cpuLoadPct[i].coerceIn(0f, 100f).toDouble() * dt
                a.cpuMs[id] += dt
            }
            if (gpuLoadPct >= 0f) {
                a.gpuSum += gpuLoadPct.coerceAtMost(100f).toDouble() * dt
                a.gpuMs += dt
            }
            dirty = true
            if (lastSaveMs == 0L) lastSaveMs = nowMs
            if (nowMs - lastSaveMs >= SAVE_EVERY_MS) {
                lastSaveMs = nowMs
                save = true
            }
        }
        if (save) scope?.launch(Dispatchers.IO) { flush() }
    }

    /** Apps used in the last [hours], longest on screen first. Accurate to one bucket. */
    @Synchronized
    fun query(nowMs: Long, hours: Int): List<AppUsageRow> {
        val first = (nowMs - hours * 3_600_000L) / BUCKET_MS + 1
        val total = HashMap<String, Acc>()
        for ((bucket, apps) in buckets) {
            if (bucket < first) continue
            for ((pkg, a) in apps) total.getOrPut(pkg) { Acc() }.add(a)
        }
        return total.map { (pkg, a) ->
            AppUsageRow(
                pkg = pkg,
                foregroundMs = a.ms,
                cpuPct = (0 until MAX_POLICY).filter { a.cpuMs[it] > 0L }
                    .map { it to (a.cpuSum[it] / a.cpuMs[it]).toFloat() },
                gpuPct = if (a.gpuMs > 0L) (a.gpuSum / a.gpuMs).toFloat() else null
            )
        }.sortedByDescending { it.foregroundMs }
    }

    fun clear() {
        synchronized(this) {
            buckets.clear()
            dirty = true
        }
        flush()
    }

    fun flush() {
        synchronized(writeLock) {
            val text = synchronized(this) {
                if (!dirty) return
                dirty = false
                buildString {
                    for ((bucket, apps) in buckets) for ((pkg, a) in apps) {
                        append(bucket).append('\t').append(pkg).append('\t').append(a.ms).append('\t')
                        append(a.gpuMs).append('\t').append(a.gpuSum).append('\t')
                        append((0 until MAX_POLICY).filter { a.cpuMs[it] > 0L }
                            .joinToString(",") { "$it:${a.cpuMs[it]}:${a.cpuSum[it]}" })
                        append('\n')
                    }
                }
            }
            try {
                val tmp = File(file.path + ".tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file)) file.writeText(text)
            } catch (_: Throwable) {
            }
        }
    }

    @Synchronized
    fun load() {
        if (!file.exists()) return
        try {
            file.forEachLine { line ->
                val p = line.split('\t')
                val bucket = p.getOrNull(0)?.toLongOrNull()
                if (p.size != 6 || bucket == null) return@forEachLine
                val a = Acc()
                a.ms = p[2].toLongOrNull() ?: return@forEachLine
                a.gpuMs = p[3].toLongOrNull() ?: 0L
                a.gpuSum = p[4].toDoubleOrNull() ?: 0.0
                for (part in p[5].split(',')) {
                    val c = part.split(':')
                    val id = c.getOrNull(0)?.toIntOrNull() ?: continue
                    if (c.size != 3 || id !in 0 until MAX_POLICY) continue
                    a.cpuMs[id] = c[1].toLongOrNull() ?: 0L
                    a.cpuSum[id] = c[2].toDoubleOrNull() ?: 0.0
                }
                buckets.getOrPut(bucket) { HashMap() }[p[1]] = a
            }
        } catch (_: Throwable) {
        }
    }

    private fun prune(newest: Long) {
        buckets.keys.removeAll { it <= newest - KEEP_BUCKETS || it > newest }
    }
}
