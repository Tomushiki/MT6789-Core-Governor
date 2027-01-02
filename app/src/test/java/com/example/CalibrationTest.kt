package com.example

import com.example.benchmark.CalProblem
import com.example.benchmark.CalibrationProfile
import com.example.benchmark.CalibrationRules
import com.example.benchmark.CalibrationStore
import com.example.benchmark.OppSample
import com.example.governor.CalPoint
import com.example.governor.CalibratedBase
import com.example.governor.CalibratedCurve
import com.example.governor.PowerModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CalibrationTest {
    private val points = listOf(OppSample(500, 500, 200f, 10), OppSample(1000, 1000, 500f, 10), OppSample(2000, 1800, 1400f, 10))
    private fun profile(kernel: String = "k", err: Float = 10f) =
        CalibrationProfile(kernel, "d", 1L, "10.1.0", false, 900f, mapOf("cpu_0" to points), err)

    @Test fun curveInterpolatesAndNeverFalls() {
        val c = CalibratedCurve(listOf(CalPoint(1000, 500f), CalPoint(2000, 1500f), CalPoint(1500, 400f)))
        assertEquals(500f, c.at(1500).first, 0.1f)
        assertEquals(1000f, c.at(1750).first, 0.1f)
        assertEquals(250f, c.at(500).first, 0.1f)
        assertTrue(c.at(2400).first >= 1500f)
        assertTrue(c.at(2400).second < c.at(2000).second)
    }

    @Test fun spreadKeepsBothEnds() {
        assertEquals(listOf(0, 5, 10, 15), CalibrationRules.spread((0..15).toList()))
        assertEquals(listOf(1, 2), CalibrationRules.spread(listOf(1, 2)))
    }

    @Test fun clampedClocksAreMarked() {
        assertEquals(1, profile().clampedCount)
    }

    @Test fun performancePerClock() {
        val list = listOf(OppSample(500, 500, 200f, 10, 100f), OppSample(1000, 1000, 500f, 10, 200f))
        assertEquals(200f, profile().copy(components = mapOf("cpu_0" to list)).perGhz("cpu_0"), 0.1f)
        assertTrue(profile().perGhz("cpu_0").isNaN())
    }

    @Test fun validation() {
        val expected = mapOf("cpu_0" to 16)
        assertNull(CalibrationRules.validate(profile(), expected))
        assertEquals(CalProblem.COMBINED_MISMATCH, CalibrationRules.validate(profile(err = 150f), expected))
        assertEquals(CalProblem.TOO_FEW_POINTS, CalibrationRules.validate(profile(), mapOf("gpu" to 40)))
    }

    @Test fun storeRoundTripAndLimits() {
        val file = File.createTempFile("cal", ".json").apply { delete() }
        val store = CalibrationStore(file)
        repeat(7) { store.save(profile("k$it")) }
        assertNull(store.find("k0", "d"))
        assertEquals(points, store.find("k6", "d")!!.components["cpu_0"])
        assertTrue(store.sizeBytes() <= CalibrationStore.MAX_FILE_BYTES)
        store.remove("k6", "d")
        assertNull(store.find("k6", "d"))
        file.delete()
    }

    @Test fun modelUsesCalibrationOnlyWhenPresent() {
        val model = PowerModel(File.createTempFile("pmodel", ".json").apply { delete() })
        val before = model.predictPowerMw("cpu_0", 1000, 100f, "idle")
        model.setCalibration(CalibratedBase(900f, mapOf("cpu_0" to profile().toBase().curves.getValue("cpu_0"))), fresh = true)
        val after = model.predictPowerMw("cpu_0", 1000, 100f, "idle")
        assertEquals(500f, after.first, 1f)
        assertTrue(after.second >= 60f)
        model.setCalibration(null, fresh = false)
        assertEquals(before, model.predictPowerMw("cpu_0", 1000, 100f, "idle"))
    }

    @Test
    fun perWattUsesTheWholeClusterAndNeedsTheCoreCount() {
        assertEquals(1200f, OppSample(1000, 1000, 500f, 10, 100f, 6).perWatt, 0.01f)
        assertTrue(OppSample(1000, 1000, 500f, 10, 100f).perWatt.isNaN())
    }

    @Test
    fun measuredHalfLoadShapesPartLoad() {
        val base = CalibratedBase(500f, emptyMap(), mapOf("gpu" to 0.4f))
        assertEquals(0.4f, base.loadShare("gpu", 0.5f), 0.001f)
        assertEquals(1f, base.loadShare("gpu", 1f), 0.001f)
        assertEquals(0.59f, base.loadShare("cpu_0", 0.5f), 0.001f)
    }
}
