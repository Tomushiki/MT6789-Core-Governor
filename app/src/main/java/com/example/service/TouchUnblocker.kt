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
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Not tied to the service: the final restore must still run after the service scope is cancelled. */
private val hudIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * v4.7.1: while a HUD window is showing, turns off Android 12+'s "block untrusted touches" check
 * (Settings.Global block_untrusted_touches = 0) so touches always reach the game. The phone's own value is
 * saved first, also on disk in case the app is killed, and put back as soon as the HUD is gone.
 * Uses its own one-off root command, never the control loop's shell.
 *
 * v5.0.0: every change goes through one lock and re-reads the latest wish inside it, so quick on/off
 * toggles can no longer run out of order; the restore uses its own scope so stopping the service cannot
 * cancel it; and a value left behind by a killed app is restored on the next start.
 */
class TouchUnblocker(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("hud_touch", Context.MODE_PRIVATE)
    private val lock = Mutex()
    @Volatile private var wanted = false
    private var engaged = false // guarded by lock

    fun setWanted(want: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (want == wanted) return
        wanted = want
        hudIoScope.launch { sync() }
    }

    /** Puts back the phone's own value if a previous run was killed while it was engaged. */
    fun restoreStale() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        hudIoScope.launch {
            lock.withLock { if (!engaged && !wanted && prefs.getString(KEY_ORIGINAL, null) != null) release() }
        }
    }

    private suspend fun sync() = lock.withLock {
        val want = wanted // latest wish, whatever order the launches ran in
        if (want && !engaged) { engage(); engaged = true } else if (!want && engaged) { release(); engaged = false }
    }

    private fun engage() {
        if (prefs.getString(KEY_ORIGINAL, null) == null) {
            val cur = su("settings get global $SETTING")?.trim().orEmpty()
            prefs.edit().putString(KEY_ORIGINAL, cur.ifEmpty { "null" }).apply()
        }
        su("settings put global $SETTING 0")
    }

    private fun release() {
        val orig = prefs.getString(KEY_ORIGINAL, null) ?: return
        if (orig == "null") su("settings delete global $SETTING") else su("settings put global $SETTING $orig")
        prefs.edit().remove(KEY_ORIGINAL).apply()
    }

    private fun su(cmd: String): String? = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out
    } catch (_: Throwable) {
        null
    }

    private companion object {
        const val SETTING = "block_untrusted_touches"
        const val KEY_ORIGINAL = "original"
    }
}
