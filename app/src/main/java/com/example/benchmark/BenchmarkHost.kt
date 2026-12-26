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

import com.example.model.GovernorConfig
import com.example.model.HardwareSpec

/** What the benchmark needs from the governor; keeps the runner separate from the engine. */
interface BenchmarkHost {
    val appVersion: String
    suspend fun hardware(): HardwareSpec
    fun config(): GovernorConfig
    fun governorRunning(): Boolean
    /** Stops the governor and waits until the kernel state is restored. False when that did not finish. */
    suspend fun pauseGovernor(): Boolean
    fun resumeGovernor()
    suspend fun readFiles(paths: List<String>): Map<String, String>
    suspend fun exec(command: String): Boolean

    val kernel: String
    val device: String
    suspend fun writeSysfs(path: String, value: String): Boolean
    /** Records the live CPU limits for restore (also after a crash). [onStartRequest] runs if someone starts the governor. */
    suspend fun beginCalibrationHold(hw: HardwareSpec, onStartRequest: () -> Unit): Boolean
    fun calibrationHeartbeat()
    /** Puts clocks back. False when the kernel did not take the old values. */
    suspend fun endCalibrationHold(): Boolean
    fun calibration(): CalibrationProfile?
    /** Stores and applies [profile]. True when the one-time "clear old samples" offer should be shown. */
    fun saveCalibration(profile: CalibrationProfile): Boolean
    fun removeCalibration()
    fun modelStorage(): ModelStorage
    fun clearModelSamples()
}
