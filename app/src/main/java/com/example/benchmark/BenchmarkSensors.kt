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
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.PowerManager
import com.example.governor.SensorFreshness
import com.example.governor.SysfsParsers
import com.example.governor.ThermalSensorSelector
import com.example.model.HardwareSpec
import com.example.model.PowerPolarity

data class BenchSample(val env: BenchEnv, val watts: Float, val clocksMhz: Map<String, Int>)

/** One real reading of temperatures, clocks and battery power. */
class BenchmarkSensors(context: Context, private val host: BenchmarkHost) {
    private val app = context.applicationContext
    private val gate = SensorFreshness.Gate()

    suspend fun sample(hw: HardwareSpec): BenchSample {
        val cfg = host.config()
        val cpu = ThermalSensorSelector.selectCpuSensor(hw.thermalSensors, cfg.selectedCpuTempSensorPath)
        val gpu = ThermalSensorSelector.selectGpuSensor(hw.thermalSensors, cfg.selectedGpuTempSensorPath).sensor
        val values = host.readFiles(paths(hw, listOfNotNull(cpu?.path, gpu?.path)))
        val now = System.currentTimeMillis()
        fun temp(path: String?, divisor: Float): Float {
            val raw = path?.let { values[it] }
            if (path == null || raw.isNullOrBlank()) return Float.NaN
            return gate.observe(path, raw, divisor, now)?.tempC ?: Float.NaN
        }
        val battery = batteryIntent()
        val env = phoneState(battery).copy(
            cpuC = temp(cpu?.path, cpu?.divisorToCelsius ?: 1f),
            gpuC = temp(gpu?.path, gpu?.divisorToCelsius ?: 1f)
        )
        return BenchSample(env, watts(hw, values, battery), clocks(hw, values))
    }

    private fun devfreqCur(hw: HardwareSpec): String? = hw.gpu.devfreqNodePath?.let { "$it/cur_freq" }

    private fun paths(hw: HardwareSpec, temps: List<String>): List<String> {
        val out = ArrayList(temps)
        hw.cpuPolicies.forEach { out.add("${it.path}/scaling_cur_freq") }
        hw.gpu.gpufreqStatusPath?.let { out.add(it) }
        devfreqCur(hw)?.let { out.add(it) }
        hw.batteryPower.currentPath?.let { out.add(it) }
        hw.batteryPower.voltagePath?.let { out.add(it) }
        return out.distinct()
    }

    private fun clocks(hw: HardwareSpec, values: Map<String, String>): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (p in hw.cpuPolicies) {
            val khz = values["${p.path}/scaling_cur_freq"]?.trim()?.toLongOrNull() ?: continue
            out["cpu${p.policyId}"] = (khz / 1000L).toInt()
        }
        val status = hw.gpu.gpufreqStatusPath?.let { values[it] }
        val gpuKhz = status?.let { SysfsParsers.parseGpufreqStatus(it, hw.gpu.oppTable).freqKhz }
            ?: devfreqCur(hw)?.let { values[it]?.trim()?.toLongOrNull()?.div(1000L) }
        if (gpuKhz != null && gpuKhz > 0L) out["gpu"] = (gpuKhz / 1000L).toInt()
        return out
    }

    /** Whole-phone draw from the battery (screen included); NaN when not reported. */
    private fun watts(hw: HardwareSpec, values: Map<String, String>, battery: Intent?): Float {
        var current = hw.batteryPower.currentPath?.let { values[it]?.trim()?.toLongOrNull() }
        var voltage = hw.batteryPower.voltagePath?.let { values[it]?.trim()?.toLongOrNull() }
        var scale = host.config().powerThrottle.unitScale
        if (current == null || voltage == null) {
            val bm = app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val ua = bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0L
            val mv = battery?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
            if (ua == 0L || ua == Long.MIN_VALUE || mv <= 0) return Float.NaN
            current = ua
            voltage = mv * 1000L
            scale = com.example.model.PowerUnitScale.UA_UV
        }
        val w = SysfsParsers.computePowerReading(
            rawCurrent = current, rawVoltage = voltage, unitScale = scale, polarity = PowerPolarity.AUTO_ABS,
            bmStatus = BatteryManager.BATTERY_STATUS_DISCHARGING
        ).dischargeWatts
        return if (w > 0f) w else Float.NaN
    }

    private fun batteryIntent(): Intent? = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun phoneState(battery: Intent?): BenchEnv {
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val tenths = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val max = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        return BenchEnv(
            batteryC = if (tenths == Int.MIN_VALUE) Float.NaN else tenths / 10f,
            batteryPct = if (level >= 0 && max > 0) level * 100 / max else -1,
            plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
            interactive = power.isInteractive,
            inCall = audio.mode != AudioManager.MODE_NORMAL
        )
    }

    fun screenOn(): Boolean = (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
}
