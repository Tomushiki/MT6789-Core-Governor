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

import com.example.governor.DexOptLogic.DexLine
import com.example.governor.DexOptLogic.DexOptPrefs
import com.example.model.LogLevel
import com.example.root.RootOneShot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One app in the queue. */
data class DexTarget(val packageName: String, val label: String)

/** Live view of the app being optimised right now. */
data class DexCurrent(
    val packageName: String,
    val label: String,
    /** 0..1, or -1 when unknown (nothing measurable yet). An estimate, see [DexOptLogic.progressFraction]. */
    val fraction: Float = -1f,
    val writtenBytes: Long = 0L,
    val expectedBytes: Long = 0L,
    val elapsedMs: Long = 0L,
    /** PID of the running dex2oat, 0 when none is running (Android is preparing, or finishing). */
    val dex2oatPid: Int = 0
)

data class DexResult(
    val packageName: String,
    val label: String,
    val ok: Boolean,
    val exitCode: Int,
    val durationMs: Long,
    val message: String,
    val outputBytes: Long
)

data class DexOptState(
    val running: Boolean = false,
    val cancelling: Boolean = false,
    val total: Int = 0,
    /** Apps already finished (ok or not). */
    val done: Int = 0,
    val current: DexCurrent? = null,
    val results: List<DexResult> = emptyList(),
    val providerId: String = DexOptLogic.DEFAULT_PROVIDER,
    val startedAtMs: Long = 0L,
    val finishedAtMs: Long = 0L,
    val cancelled: Boolean = false
) {
    val failed: Int get() = results.count { !it.ok }
}

/**
 * v7.6.0: runs the dex opt queue. Each app gets its OWN short-lived `su` process (never the shared governor root
 * shell, so the control loop is never held up by a compile that takes minutes). The script streams size markers
 * while Android compiles, and this class turns them into [DexOptState].
 *
 * Lives in its own scope so a running queue keeps going when the user leaves the Memory tab.
 */
object DexOptRunner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DexOptState())
    val state: StateFlow<DexOptState> = _state.asStateFlow()

    @Volatile private var job: Job? = null
    @Volatile private var proc: Process? = null
    @Volatile private var cancelRequested = false

    /** Minimum gap between two state updates, so the UI is not redrawn faster than it can show. */
    private const val UI_EVERY_MS = 350L

    fun start(
        targets: List<DexTarget>,
        prefs: DexOptPrefs,
        sdk: Int,
        learned: (DexFilter) -> Double?,
        onLearned: (DexFilter, Double) -> Unit,
        log: (LogLevel, String) -> Unit
    ): Boolean {
        if (_state.value.running) return false
        val queue = targets.filter { DexOptLogic.isValidPackage(it.packageName) }.distinctBy { it.packageName }
        if (queue.isEmpty()) return false
        cancelRequested = false
        _state.value = DexOptState(
            running = true, total = queue.size, providerId = prefs.providerId,
            startedAtMs = System.currentTimeMillis()
        )
        log(LogLevel.INFO, "Started: ${queue.size} app(s), provider ${prefs.providerId}, filter ${prefs.filter.arg}")
        job = scope.launch {
            try {
                for (t in queue) {
                    if (cancelRequested || !isActive) break
                    val res = runOne(t, prefs, learned, onLearned)
                    _state.update { it.copy(done = it.done + 1, current = null, results = it.results + res) }
                    log(
                        if (res.ok) LogLevel.INFO else LogLevel.WARN,
                        "${t.packageName}: ${if (res.ok) "ok" else "failed (exit ${res.exitCode})"} in " +
                            "${DexOptLogic.fmtDuration(res.durationMs)} ${res.message.take(120)}"
                    )
                }
            } catch (t: Throwable) {
                log(LogLevel.WARN, "Stopped by an error: ${t.message}")
            } finally {
                proc = null
                val was = cancelRequested
                _state.update {
                    it.copy(running = false, cancelling = false, current = null, cancelled = was,
                        finishedAtMs = System.currentTimeMillis())
                }
                log(LogLevel.INFO, if (was) "Cancelled" else "Finished")
            }
        }
        return true
    }

    /** Stops after killing the running compile. The app being compiled is reported as failed. */
    fun cancel(providerId: String) {
        if (!_state.value.running) return
        cancelRequested = true
        _state.update { it.copy(cancelling = true) }
        try { proc?.destroyForcibly() } catch (_: Throwable) {}
        scope.launch { RootOneShot.run(DexOptLogic.cancelScript(providerId), 5_000L) }
    }

    /** Clears the finished list (does nothing while running). */
    fun clearResults() {
        if (_state.value.running) return
        _state.value = DexOptState(providerId = _state.value.providerId)
    }

    private fun runOne(
        t: DexTarget,
        prefs: DexOptPrefs,
        learned: (DexFilter) -> Double?,
        onLearned: (DexFilter, Double) -> Unit
    ): DexResult {
        val begin = System.currentTimeMillis()
        val steps = DexOptLogic.stepsFor(t.packageName, prefs)
        val script = DexOptLogic.scriptFor(t.packageName, steps)
        val filter = prefs.filter
        val prov = DexOptLogic.provider(prefs.providerId)
        // Everything except the maintenance actions (reset, delete) writes compiled files, so it can be measured.
        val measurable = prov.group != DexGroup.MAINTENANCE
        // Only providers whose filter is known teach the size estimate (a reason picks its own filter).
        val learnable = prov.usesFilter || prov.id == "profile_guided"
        // Reasons and jobs choose their own filter (normally speed-profile), so that is the best guess for them.
        val effFilter = if (prov.usesFilter) filter else DexFilter.SPEED_PROFILE

        _state.update { it.copy(current = DexCurrent(t.packageName, t.label)) }

        var baseKb = 0L
        var dexBytes = 0L
        var apkBytes = 0L
        var expected = 0L
        var exit = -1
        var finalKb = 0L
        var message = ""
        var lastUi = 0L

        try {
            val p = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
            proc = p
            p.inputStream.bufferedReader().use { r ->
                while (true) {
                    val raw = r.readLine() ?: break
                    when (val line = DexOptLogic.parseLine(raw)) {
                        is DexLine.Info -> {
                            baseKb = line.baseKb
                            dexBytes = line.dexBytes
                            apkBytes = line.apkBytes
                            expected = DexOptLogic.expectedOutputBytes(dexBytes, apkBytes, effFilter, learned(effFilter))
                            _state.update {
                                it.copy(current = it.current?.copy(expectedBytes = expected))
                            }
                        }
                        is DexLine.Progress -> {
                            val now = System.currentTimeMillis()
                            if (now - lastUi >= UI_EVERY_MS) {
                                lastUi = now
                                val grown = ((line.oatKb - baseKb) * 1024L).coerceAtLeast(0L)
                                val frac = if (measurable) DexOptLogic.progressFraction(grown, expected, false) else -1f
                                _state.update {
                                    it.copy(
                                        current = DexCurrent(
                                            t.packageName, t.label, frac, grown, expected,
                                            now - begin, line.dex2oatPid
                                        )
                                    )
                                }
                            }
                        }
                        is DexLine.End -> finalKb = line.oatKb
                        is DexLine.Out -> message = line.text
                        is DexLine.Done -> exit = line.exitCode
                        null -> Unit
                    }
                }
            }
            try { p.waitFor() } catch (_: InterruptedException) {}
        } catch (e: Throwable) {
            message = e.message ?: "su failed"
        } finally {
            proc = null
        }

        val cancelledNow = cancelRequested && exit != 0
        val ok = exit == 0 && !cancelledNow
        if (ok && learnable && finalKb > 0L) {
            DexOptLogic.learnedRatio(finalKb, dexBytes, learned(effFilter))?.let { onLearned(effFilter, it) }
        }
        val msg = when {
            cancelledNow -> "Cancelled"
            message.isNotBlank() -> message.trim()
            ok -> "Success"
            else -> "No answer from the system"
        }
        return DexResult(
            t.packageName, t.label, ok, exit, System.currentTimeMillis() - begin, msg,
            finalKb * 1024L
        )
    }
}
