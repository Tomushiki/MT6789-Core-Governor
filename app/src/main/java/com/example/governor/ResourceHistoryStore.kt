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
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.example.governor

import android.app.Application
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors

/**
 * One retained Resource-monitor sample. Rates are bytes/sec and percents; [gpuPct] and
 * [gpuFreqKhz] are -1 when unavailable.
 */
data class ResourceLogPoint(
    val tMs: Long,
    val cpuPct: Float,
    val memPct: Float,
    val usedMb: Float,
    val totalMb: Float,
    val readBps: Float,
    val writeBps: Float,
    val rxBps: Float,
    val txBps: Float,
    val gpuPct: Float,
    val gpuFreqKhz: Float = -1f,
    val swapUsedMb: Float = 0f,
    val swapTotalMb: Float = 0f
)

/** Instantaneous CPU core / cluster / GPU detail that is shown but not persisted. */
data class ResourceLiveDetail(
    val coreLoads: Map<Int, Float>,
    val clusters: List<CoreCluster>,
    val gpu: GpuReading?,
    val gpuMaxFreqKhz: Long = 0L
)

/**
 * Application-scoped, optional long history for the Resources page (Windows Task Manager style).
 *
 * - Keeps a time-based ring buffer of [ResourceLogPoint]s for the chosen window (Live / 5 min / 10 min),
 *   evicting the oldest samples as the limit is reached.
 * - The buffer lives at application scope, so switching tabs (or the Performance/Processes sub-pages)
 *   does not empty the graphs.
 * - Long windows are also persisted to a compact CSV file, written at most once per [FLUSH_INTERVAL_MS]
 *   and on [flushNow], so reopening the manager after an app restart shows the recent log immediately.
 *
 * All state is a [StateFlow]; disk work runs on a single background thread.
 */
class ResourceHistoryStore(private val app: Application) {

    companion object {
        const val MODE_LIVE = 0
        const val MODE_5_MIN = 5
        const val MODE_10_MIN = 10

        /** Resources page sampling cadence; a 10-minute window holds about 400 samples. */
        const val SAMPLE_INTERVAL_MS = 1_500L

        /** The short live sparkline keeps this many samples regardless of the long window. */
        const val LIVE_POINTS = 60

        private const val PREFS = "resource_history"
        private const val KEY_MINUTES = "history_minutes"
        private const val KEY_HARDWARE = "hardware_identity_v1"
        private const val FILE_NAME = "resource_history.csv"
        private const val FLUSH_INTERVAL_MS = 10_000L
        // Hard safety cap so a clock jump or a very fast sampler can never grow the file without bound.
        private const val HARD_CAP = 800

        /** Samples older than the window are dropped; Live mode keeps only the newest [LIVE_POINTS]. */
        fun evict(list: List<ResourceLogPoint>, minutes: Int, nowMs: Long): List<ResourceLogPoint> {
            if (list.isEmpty()) return list
            val windowed = if (minutes <= 0) {
                list.takeLast(LIVE_POINTS)
            } else {
                val cutoff = nowMs - minutes * 60_000L
                // Keep the newest sample even if the wall clock jumped, so the graph never blanks.
                val kept = list.filter { it.tMs >= cutoff }
                if (kept.isEmpty()) list.takeLast(1) else kept
            }
            return if (windowed.size > HARD_CAP) windowed.takeLast(HARD_CAP) else windowed
        }

        private fun parseLine(line: String): ResourceLogPoint? {
            val f = line.split(',')
            if (f.size < 10) return null
            return try {
                ResourceLogPoint(
                    tMs = f[0].toLong(),
                    cpuPct = f[1].toFloat(),
                    memPct = f[2].toFloat(),
                    usedMb = f[3].toFloat(),
                    totalMb = f[4].toFloat(),
                    readBps = f[5].toFloat(),
                    writeBps = f[6].toFloat(),
                    rxBps = f[7].toFloat(),
                    txBps = f[8].toFloat(),
                    gpuPct = f[9].toFloat(),
                    // Older lines have no GPU clock / swap fields; keep them as unavailable/zero.
                    gpuFreqKhz = f.getOrNull(10)?.toFloatOrNull() ?: -1f,
                    swapUsedMb = f.getOrNull(11)?.toFloatOrNull() ?: 0f,
                    swapTotalMb = f.getOrNull(12)?.toFloatOrNull() ?: 0f
                )
            } catch (_: NumberFormatException) {
                null
            }
        }

        private fun ResourceLogPoint.toCsv(): String = listOf(
            tMs, cpuPct, memPct, usedMb, totalMb, readBps, writeBps, rxBps, txBps, gpuPct, gpuFreqKhz,
            swapUsedMb, swapTotalMb
        ).joinToString(",") { it.toString() }

        private const val HW_SEP = '\u001F'

        private fun encodeHardware(h: HardwareIdentity): String = listOf(
            h.chipset, h.socId.orEmpty(), h.gpu, h.cpu, h.ramType,
            h.process.orEmpty(), h.cores.toString(), if (h.matchedDb) "1" else "0"
        ).joinToString(HW_SEP.toString())

        private fun decodeHardware(raw: String?): HardwareIdentity? {
            if (raw.isNullOrBlank()) return null
            val f = raw.split(HW_SEP)
            if (f.size < 8) return null
            return runCatching {
                HardwareIdentity(
                    chipset = f[0],
                    socId = f[1].ifEmpty { null },
                    gpu = f[2],
                    cpu = f[3],
                    ramType = f[4],
                    process = f[5].ifEmpty { null },
                    cores = f[6].toIntOrNull() ?: 0,
                    matchedDb = f[7] == "1"
                )
            }.getOrNull()
        }
    }

    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CoreGov-ResHist").apply { isDaemon = true }
    }

    private val _minutes = MutableStateFlow(prefs.getInt(KEY_MINUTES, MODE_5_MIN))
    val minutes: StateFlow<Int> = _minutes.asStateFlow()

    private val _samples = MutableStateFlow(loadInitial())
    val samples: StateFlow<List<ResourceLogPoint>> = _samples.asStateFlow()

    private val _live = MutableStateFlow<ResourceLiveDetail?>(null)
    val live: StateFlow<ResourceLiveDetail?> = _live.asStateFlow()

    // Chipset / GPU / CPU / RAM identity resolved from the built-in ChipsetDatabase and cached.
    private val _hardware = MutableStateFlow(decodeHardware(prefs.getString(KEY_HARDWARE, null)))
    val hardware: StateFlow<HardwareIdentity?> = _hardware.asStateFlow()

    /** Caches a resolved hardware identity; unchanged values are ignored. */
    fun setHardware(info: HardwareIdentity) {
        if (info == _hardware.value) return
        _hardware.value = info
        prefs.edit().putString(KEY_HARDWARE, encodeHardware(info)).apply()
    }

    @Volatile private var lastFlushMs = 0L

    private fun historyFile(): File = File(app.filesDir, FILE_NAME)

    private fun loadInitial(): List<ResourceLogPoint> {
        val mode = prefs.getInt(KEY_MINUTES, MODE_5_MIN)
        if (mode <= 0) return emptyList()
        val file = historyFile()
        if (!file.exists()) return emptyList()
        val loaded = runCatching {
            file.useLines { lines -> lines.mapNotNull { parseLine(it) }.toList() }
        }.getOrDefault(emptyList())
        return evict(loaded, mode, System.currentTimeMillis())
    }

    /** Changes the retained window (0 = short live graph only) and trims/persists immediately. */
    fun setMinutes(minutes: Int) {
        val m = minutes.coerceIn(0, 10)
        if (m == _minutes.value) return
        _minutes.value = m
        prefs.edit().putInt(KEY_MINUTES, m).apply()
        _samples.value = evict(_samples.value, m, System.currentTimeMillis())
        if (m <= 0) {
            io.execute { runCatching { historyFile().delete() } }
        } else {
            flushNow()
        }
    }

    /** Appends one sample, evicts old ones, updates live detail and schedules a throttled disk write. */
    fun add(point: ResourceLogPoint, live: ResourceLiveDetail?) {
        val mode = _minutes.value
        _samples.value = evict(_samples.value + point, mode, point.tMs)
        if (live != null) _live.value = live
        if (mode > 0 && point.tMs - lastFlushMs >= FLUSH_INTERVAL_MS) flushNow()
    }

    /** Writes the current buffer to disk off the UI thread (atomic temp + rename). */
    fun flushNow() {
        if (_minutes.value <= 0) return
        val snapshot = _samples.value
        lastFlushMs = System.currentTimeMillis()
        io.execute {
            try {
                val target = historyFile()
                val tmp = File(target.parentFile, "$FILE_NAME.tmp")
                tmp.bufferedWriter().use { w ->
                    snapshot.forEach { w.write(it.toCsv()); w.newLine() }
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    // rename across the same dir should always work; fall back to a copy.
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } catch (_: Throwable) {
                // History persistence is best-effort; the in-memory graph keeps working.
            }
        }
    }
}
