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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.data.AutoBackup

/**
 * Fires when the autosave alarm goes off: takes one snapshot, then arms the next alarm.
 * Works even when the governor is not running; it does not start the engine.
 */
class AutosaveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RUN) return
        val app = context.applicationContext
        val pending = goAsync()
        Thread({
            try {
                if (AutoBackup.isEnabled(app)) AutoBackup.runNow(app, "autosave")
            } catch (_: Throwable) {
            } finally {
                AutoBackup.reschedule(app)
                pending.finish()
            }
        }, "CoreGov-Autosave").start()
    }

    companion object {
        const val ACTION_RUN = "com.aistudio.coregovernor.mt6789.AUTOSAVE_RUN"
    }
}
