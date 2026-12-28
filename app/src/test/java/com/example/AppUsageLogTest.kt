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

import com.example.governor.AppUsageLog
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class AppUsageLogTest {

    private val ids = intArrayOf(0, 6)

    @Test fun averagesByTimeAndSurvivesReload() {
        val file = File.createTempFile("usage", ".tsv")
        file.delete()
        val log = AppUsageLog(file)
        val t = 1_000L * AppUsageLog.BUCKET_MS
        log.record(t, "a", ids, floatArrayOf(0f, 0f), 2, 0f)
        log.record(t + 1_000L, "a", ids, floatArrayOf(20f, 40f), 2, 10f)
        log.record(t + 4_000L, "a", ids, floatArrayOf(60f, 80f), 2, 50f)
        val row = log.query(t + 4_000L, 1).single()
        assertEquals(4_000L, row.foregroundMs)
        assertEquals(50f, row.cpuPct[0].second, 0.01f)
        assertEquals(70f, row.cpuPct[1].second, 0.01f)
        assertEquals(40f, row.gpuPct!!, 0.01f)
        log.flush()
        val reloaded = AppUsageLog(file).also { it.load() }
        assertEquals(row, reloaded.query(t + 4_000L, 1).single())
        file.delete()
    }

    @Test fun gapsAreSkippedAndOldDataLeavesTheWindow() {
        val log = AppUsageLog(File("unused"))
        val t = 1_000L * AppUsageLog.BUCKET_MS
        log.record(t, "a", ids, floatArrayOf(1f, 1f), 2, -1f)
        log.record(t + 60_000L, "a", ids, floatArrayOf(1f, 1f), 2, -1f)
        assertEquals(0, log.query(t + 60_000L, 24).size)
        log.record(t + 61_000L, "a", ids, floatArrayOf(1f, 1f), 2, -1f)
        assertEquals(null, log.query(t + 61_000L, 24).single().gpuPct)
        assertEquals(0, log.query(t + 2 * 3_600_000L, 1).size)
    }
}
