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

package com.example.service

import android.content.Context
import android.provider.Settings
import com.example.governor.GovernorEngine
import com.example.model.ColorMatrixConfig
import com.example.model.GovernorMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the last colour-matrix command did, for the HUD page. */
object ColorMatrixStatus {
    enum class State { OFF, OK, FAILED }

    private val _state = MutableStateFlow(State.OFF)
    val state: StateFlow<State> = _state.asStateFlow()
    private val _detail = MutableStateFlow("")
    val detail: StateFlow<String> = _detail.asStateFlow()

    /** v4.7.4: a method that was never confirmed is on trial; without a tap on Keep it is switched off again. */
    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()
    @Volatile internal var onConfirm: (() -> Unit)? = null

    fun confirm() { onConfirm?.invoke() }
    internal fun setPending(b: Boolean) { _pending.value = b }

    internal fun set(s: State, d: String = "") { _state.value = s; _detail.value = d }
}

/** Not tied to the service: the final reset must still run after the service scope is cancelled. */
private val matrixIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * v4.7.2: applies the whole-display colour matrix with a one-off root command (`service call SurfaceFlinger
 * 1015`), only while wanted (switch on, a game in front if "only in games", screen on). It is cleared the
 * moment it is no longer wanted and when the service stops. A flag on disk makes the next start clear a
 * matrix left behind by a killed app. Never uses the control loop's shell.
 *
 * v5.0.0 (races): every command goes through one lock, so the final reset in stop() can no longer overlap a
 * command still running; bursts of slider changes are conflated so the latest value wins instead of a queue
 * of old ones; the reset after the service stops uses its own scope; leaving the game cancels a running trial.
 */
class ColorMatrixController(
    context: Context,
    private val engine: GovernorEngine,
    private val scope: CoroutineScope
) {
    private val prefs = context.applicationContext.getSharedPreferences("hud_color", Context.MODE_PRIVATE)
    private val screenInteractive = MutableStateFlow(true)
    private val lock = Mutex()
    private var job: Job? = null
    private var revertJob: Job? = null
    private var lastSent: String? = null // guarded by lock
    private var currentMethod = 3 // main thread only
    private var trialMethod = 0 // main thread only

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.Main.immediate) {
            ColorMatrixStatus.onConfirm = {
                prefs.edit().putInt(KEY_TRUSTED, currentMethod).apply()
                revertJob?.cancel()
                trialMethod = 0
                ColorMatrixStatus.setPending(false)
            }
            withContext(Dispatchers.IO) {
                lock.withLock {
                    lastSent = null
                    if (prefs.getBoolean(KEY_APPLIED, false)) {
                        run(ColorMatrixMath.resetCommand())
                        prefs.edit().putBoolean(KEY_APPLIED, false).apply()
                    }
                }
            }
            combine(
                engine.config.map { it.gameHud.color }.distinctUntilChanged(),
                engine.telemetry.map { it.activeMode == GovernorMode.GAME }.distinctUntilChanged(),
                screenInteractive
            ) { c, inGame, on -> wanted(c, inGame, on)?.let { cmd -> cmd to c.method } }
                .distinctUntilChanged()
                .conflate()
                .collect { w ->
                    delay(60) // a slider drag sends many values; conflate keeps only the latest
                    if (w == null) {
                        revertJob?.cancel()
                        trialMethod = 0
                        ColorMatrixStatus.setPending(false)
                    } else {
                        currentMethod = w.second
                    }
                    withContext(Dispatchers.IO) { lock.withLock { sendLocked(w?.first) } }
                    if (w != null) armTrial(w.second)
                }
        }
    }

    fun setScreenInteractive(on: Boolean) { screenInteractive.value = on }

    /** A layout the user has not confirmed yet gets 20 s; if nobody taps Keep, it is switched off again. */
    private fun armTrial(method: Int) {
        val pending = ColorMatrixStatus.pending.value
        if (prefs.getInt(KEY_TRUSTED, 0) == method) {
            if (pending) { revertJob?.cancel(); trialMethod = 0; ColorMatrixStatus.setPending(false) }
            return
        }
        if (pending && trialMethod == method) return
        trialMethod = method
        ColorMatrixStatus.setPending(true)
        revertJob?.cancel()
        revertJob = scope.launch(Dispatchers.Main.immediate) {
            delay(TRIAL_MS)
            if (!isActive || !ColorMatrixStatus.pending.value) return@launch
            ColorMatrixStatus.setPending(false)
            trialMethod = 0
            engine.updateConfig(markMidSession = false) {
                it.copy(gameHud = it.gameHud.copy(color = it.gameHud.color.copy(enabled = false)))
            }
            ColorMatrixStatus.set(ColorMatrixStatus.State.FAILED, "Not confirmed, switched off. Try another method.")
        }
    }

    fun stop() {
        revertJob?.cancel()
        ColorMatrixStatus.setPending(false)
        ColorMatrixStatus.onConfirm = null
        job?.cancel(); job = null
        matrixIoScope.launch { lock.withLock { sendLocked(null) } }
    }

    private fun wanted(c: ColorMatrixConfig, inGame: Boolean, screenOn: Boolean): String? {
        if (!c.enabled || !screenOn || (c.gameOnly && !inGame)) return null
        if (ColorMatrixMath.isIdentity(c)) return null
        return ColorMatrixMath.command(c)
    }

    /** Must be called with [lock] held. null = make sure no matrix is set. */
    private fun sendLocked(cmd: String?) {
        if (cmd == lastSent) return
        lastSent = cmd
        if (cmd == null) {
            if (prefs.getBoolean(KEY_APPLIED, false)) {
                run(ColorMatrixMath.resetCommand())
                prefs.edit().putBoolean(KEY_APPLIED, false).apply()
            }
            ColorMatrixStatus.set(ColorMatrixStatus.State.OFF)
            return
        }
        prefs.edit().putBoolean(KEY_APPLIED, true).apply()
        val out = run(cmd)
        val ok = out != null && out.contains("Parcel(") &&
            !out.contains("Error", true) && !out.contains("Exception", true) && !out.contains("not found", true)
        ColorMatrixStatus.set(
            if (ok) ColorMatrixStatus.State.OK else ColorMatrixStatus.State.FAILED,
            (out ?: "no root").trim().replace(Regex("\\s+"), " ").take(160)
        )
    }

    private fun run(cmd: String): String? = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out
    } catch (_: Throwable) {
        null
    }

    private companion object {
        const val KEY_APPLIED = "applied"
        const val KEY_TRUSTED = "trusted_method"
        const val TRIAL_MS = 20_000L
    }
}
