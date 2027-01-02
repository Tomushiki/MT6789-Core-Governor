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

package com.example

import android.app.Application
import android.content.Context
import com.example.data.LocaleHelper
import com.example.governor.GovernorEngine
import com.example.governor.ResourceHistoryStore

class CoreGovernorApp : Application() {
    val engine: GovernorEngine by lazy { GovernorEngine(this) }
    // v12.25: optional persistent 5/10-minute Resource monitor history (process-scoped ring buffer).
    val resourceHistory: ResourceHistoryStore by lazy { ResourceHistoryStore(this) }
    val benchmark: com.example.benchmark.BenchmarkController by lazy {
        com.example.benchmark.BenchmarkController(this, com.example.benchmark.EngineBenchmarkHost(this, engine))
    }

    override fun onCreate() {
        super.onCreate()
        // v7.5.0: apply a restore staged from the Autosave card before any store reads its data.
        try { com.example.data.AutoBackup.applyPendingRestore(this) } catch (_: Throwable) {}
        com.example.service.MemoryStore.syncRelief(this)
        com.example.benchmark.IdleCalibrator(this, engine, benchmark).start()
        com.example.service.Floodgate.start(this, engine)
        // v7.5.0 autosave: arm the next alarm, and catch up right away when a run was missed (phone off, alarm lost).
        try {
            com.example.data.AutoBackup.reschedule(this)
            if (com.example.data.AutoBackup.isDue(this)) {
                Thread({
                    try { Thread.sleep(45_000L); if (com.example.data.AutoBackup.isDue(this)) com.example.data.AutoBackup.runNow(this, "autosave") } catch (_: Throwable) {}
                }, "CoreGov-AutosaveCatchUp").start()
            }
        } catch (_: Throwable) {}
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }
}
