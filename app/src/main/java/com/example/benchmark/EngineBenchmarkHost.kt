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

package com.example.benchmark

import android.content.Context
import com.example.BuildConfig
import com.example.governor.GovernorEngine
import com.example.model.GovernorConfig
import com.example.model.HardwareSpec
import com.example.model.LogLevel
import com.example.service.GovernorService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

class EngineBenchmarkHost(context: Context, private val engine: GovernorEngine) : BenchmarkHost {
    private val app = context.applicationContext

    override val appVersion: String get() = BuildConfig.VERSION_NAME

    override suspend fun hardware(): HardwareSpec = engine.discoverHardware()

    override fun config(): GovernorConfig = engine.config.value

    override fun governorRunning(): Boolean = engine.telemetry.value.isRunning

    override suspend fun pauseGovernor(): Boolean {
        engine.log(LogLevel.INFO, "Benchmark", "Pausing the governor for an unthrottled run.")
        engine.stopAndRestore()
        return withTimeoutOrNull(10_000L) { engine.telemetry.first { !it.isRunning } } != null
    }

    override fun resumeGovernor() {
        // Stopped by the user during the run (service gone): leave it stopped.
        if (!GovernorService.isRunning()) return
        engine.log(LogLevel.INFO, "Benchmark", "Restarting the governor.")
        engine.startGovernor()
        engine.appControl.start()
    }

    override suspend fun readFiles(paths: List<String>): Map<String, String> = engine.rootShell.readFilesBatch(paths)

    override suspend fun exec(command: String): Boolean = engine.rootShell.exec(command).isSuccess

    override val kernel: String get() = engine.calibrationKernel
    override val device: String get() = engine.calibrationDevice

    override suspend fun writeSysfs(path: String, value: String): Boolean = engine.rootShell.writeSysfs(path, value).isSuccess

    override suspend fun beginCalibrationHold(hw: HardwareSpec, onStartRequest: () -> Unit): Boolean =
        engine.beginCalibrationHold(hw, onStartRequest)

    override fun calibrationHeartbeat() = engine.calibrationHeartbeat()

    override suspend fun endCalibrationHold(): Boolean = engine.endCalibrationHold()

    override fun calibration(): CalibrationProfile? = engine.calibrationStore.find(kernel, device)

    override fun saveCalibration(profile: CalibrationProfile): Boolean {
        engine.calibrationStore.save(profile)
        engine.powerModel.setCalibration(profile.toBase(), fresh = true)
        engine.log(LogLevel.INFO, "Calibration", "Saved ${profile.pointCount} points, idle ${profile.idleMw.toInt()} mW.")
        val prefs = app.getSharedPreferences("calibration", Context.MODE_PRIVATE)
        if (prefs.getBoolean("offeredClear", false)) return false
        prefs.edit().putBoolean("offeredClear", true).apply()
        return true
    }

    override fun removeCalibration() {
        engine.calibrationStore.remove(kernel, device)
        engine.powerModel.setCalibration(null, fresh = false)
    }

    override fun modelStorage(): ModelStorage = engine.powerModel.storageStats().let {
        ModelStorage(it.samples, it.buckets, it.scenarios, it.bytes)
    }

    override fun clearModelSamples() = engine.powerModel.reset()
}
