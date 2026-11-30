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

import com.example.governor.ThermalSensorSelector
import com.example.model.ThermalSensorSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalSensorSelectorTest {
    private fun sensor(idx: Int, category: String, label: String = category) = ThermalSensorSpec(
        id = "thermal_zone$idx",
        label = label,
        path = "/sys/class/thermal/thermal_zone$idx/temp",
        category = category,
        divisorToCelsius = 1000f,
        initialTempC = 42f
    )

    @Test
    fun autoPickPrefersCpuAndGpuZonesInOrder() {
        val sensors = listOf(
            sensor(0, "Skin"),
            sensor(1, "SoC"),
            sensor(2, "CPU"),
            sensor(3, "CPU"),
            sensor(4, "GPU")
        )
        val cpu = ThermalSensorSelector.selectCpuSensor(sensors, null)
        val gpu = ThermalSensorSelector.selectGpuSensor(sensors, null)

        assertEquals("/sys/class/thermal/thermal_zone2/temp", cpu?.path)
        assertEquals("/sys/class/thermal/thermal_zone4/temp", gpu.sensor?.path)
        assertFalse(gpu.isSocFallback)
    }

    @Test
    fun autoPickGpuFallsBackToSocAndMarksFlag() {
        val sensors = listOf(
            sensor(0, "Skin"),
            sensor(1, "CPU"),
            sensor(2, "SoC")
        )
        val gpu = ThermalSensorSelector.selectGpuSensor(sensors, null)
        assertEquals("/sys/class/thermal/thermal_zone2/temp", gpu.sensor?.path)
        assertTrue(gpu.isSocFallback)
    }

    @Test
    fun explicitSelectionOverridesAutoPickEvenForOtherCategories() {
        val sensors = listOf(
            sensor(0, "Skin"),
            sensor(1, "CPU"),
            sensor(2, "SoC"),
            sensor(3, "GPU")
        )
        val cpu = ThermalSensorSelector.selectCpuSensor(sensors, "/sys/class/thermal/thermal_zone0/temp")
        val gpuCustomSkin = ThermalSensorSelector.selectGpuSensor(sensors, "/sys/class/thermal/thermal_zone0/temp")
        val gpuCustomSoc = ThermalSensorSelector.selectGpuSensor(sensors, "/sys/class/thermal/thermal_zone2/temp")

        assertEquals("/sys/class/thermal/thermal_zone0/temp", cpu?.path)
        assertEquals("/sys/class/thermal/thermal_zone0/temp", gpuCustomSkin.sensor?.path)
        assertFalse(gpuCustomSkin.isSocFallback)
        assertEquals("/sys/class/thermal/thermal_zone2/temp", gpuCustomSoc.sensor?.path)
        assertTrue(gpuCustomSoc.isSocFallback)
    }

    @Test
    fun missingOrEmptySensorsReturnNullSafely() {
        assertNull(ThermalSensorSelector.selectCpuSensor(emptyList(), null))
        val gpuEmpty = ThermalSensorSelector.selectGpuSensor(emptyList(), null)
        assertNull(gpuEmpty.sensor)
        assertFalse(gpuEmpty.isSocFallback)

        val sensors = listOf(sensor(0, "CPU"))
        assertNull(ThermalSensorSelector.selectCpuSensor(sensors, "/nonexistent/path"))
    }
}
