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

import com.example.governor.DeviceProfile
import com.example.model.CpuPolicySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileTest {

    private fun policy(id: Int, cores: List<Int>, freqs: LongArray) = CpuPolicySpec(
        policyId = id,
        name = "policy$id",
        path = "/sys/devices/system/cpu/cpufreq/policy$id",
        relatedCpus = cores,
        availableFreqsKhz = freqs.toList(),
        origGovernor = "schedutil",
        origMinFreqKhz = freqs.first(),
        origMaxFreqKhz = freqs.last()
    )

    @Test
    fun rolesAreRankedByMeasuredTopOpp() {
        val policies = listOf(
            policy(0, (0..5).toList(), longArrayOf(300_000, 1_000_000, 2_000_000)),
            policy(6, listOf(6, 7), longArrayOf(400_000, 1_500_000, 2_200_000))
        )
        val roles = DeviceProfile.describe(policies).clusters.associateBy { it.policyId }
        assertEquals(DeviceProfile.ClusterRole.EFFICIENCY, roles.getValue(0).role)
        assertEquals(DeviceProfile.ClusterRole.PERFORMANCE, roles.getValue(6).role)
        assertEquals(1f, roles.getValue(6).capacityShare, 0.01f)
        assertEquals(2000f / 2200f, roles.getValue(0).capacityShare, 0.01f)
    }

    @Test
    fun singleCoreTopClusterIsPrime() {
        assertEquals(
            DeviceProfile.ClusterRole.PRIME,
            DeviceProfile.roleOf(maxKhz = 3_000_000, cores = 1, topMaxKhz = 3_000_000, clusterCount = 3, sameTopAsAnother = false)
        )
        // Two cores on top are a big cluster, not a prime one.
        assertEquals(
            DeviceProfile.ClusterRole.PERFORMANCE,
            DeviceProfile.roleOf(maxKhz = 3_000_000, cores = 2, topMaxKhz = 3_000_000, clusterCount = 3, sameTopAsAnother = false)
        )
    }

    @Test
    fun tiedTopFrequencyMakesTheWiderClusterEfficiency() {
        assertEquals(
            DeviceProfile.ClusterRole.EFFICIENCY,
            DeviceProfile.roleOf(maxKhz = 2_000_000, cores = 4, topMaxKhz = 2_000_000, clusterCount = 2, sameTopAsAnother = true)
        )
    }

    @Test
    fun singleClusterHasNoInventedRole() {
        val summary = DeviceProfile.describe(listOf(policy(0, (0..7).toList(), longArrayOf(300_000, 2_000_000))))
        assertEquals(DeviceProfile.ClusterRole.UNKNOWN, summary.clusters.single().role)
        assertFalse(summary.hasPrime)
    }

    @Test
    fun irregularLadderIsDetected() {
        assertFalse(DeviceProfile.isIrregularLadder(longArrayOf(300_000, 400_000, 500_000, 600_000).toList()))
        assertTrue(DeviceProfile.isIrregularLadder(longArrayOf(300_000, 400_000, 500_000, 1_000_000).toList()))
        // Fewer than four steps says nothing about the spread.
        assertFalse(DeviceProfile.isIrregularLadder(longArrayOf(300_000, 2_000_000).toList()))
    }

    @Test
    fun thinLadderIsReported() {
        val summary = DeviceProfile.describe(listOf(policy(0, (0..7).toList(), longArrayOf(300_000, 2_000_000))))
        assertEquals(listOf(0), summary.thinLadders)
        assertTrue(summary.notes.any { it.contains("fewer than 4 OPP") })
    }

    @Test
    fun freqLadderMergesEverySource() {
        assertEquals(
            listOf(300_000L, 400_000L, 800_000L, 1_800_000L, 2_000_000L, 2_200_000L),
            DeviceProfile.resolveFreqLadder(
                primary = listOf(400_000, 800_000),
                boost = listOf(1_800_000, 2_000_000),
                hardwareMinKhz = 300_000,
                hardwareMaxKhz = 2_200_000
            )
        )
    }

    @Test
    fun freqLadderDropsEntriesAboveHardwareMax() {
        assertEquals(
            listOf(300_000L, 1_800_000L, 2_000_000L),
            DeviceProfile.resolveFreqLadder(
                primary = listOf(1_800_000, 2_200_000),
                boost = emptyList(),
                hardwareMinKhz = 300_000,
                hardwareMaxKhz = 2_000_000
            )
        )
    }

    @Test
    fun freqLadderKeepsTwoStepsWhenNothingElseIsKnown() {
        assertEquals(
            listOf(300_000L, 2_000_000L),
            DeviceProfile.resolveFreqLadder(emptyList(), emptyList(), 300_000, 2_000_000)
        )
    }

    @Test
    fun capabilitiesComeFromProbedPaths() {
        val caps = DeviceProfile.capabilitiesFrom(setOf("ged", "uclamp", "kgsl"))
        assertTrue(caps.ged)
        assertTrue(caps.uclamp)
        assertTrue(caps.kgsl)
        assertFalse(caps.gpufreqV2)
        assertFalse(caps.kernelThermalEngine)
        assertTrue(caps.summary().contains("GED"))
    }

    @Test
    fun floorBookLearnsOnlyAfterConsistentRefusals() {
        val book = DeviceProfile.FloorBook(confirmCount = 3, confirmWindowMs = 5_000)
        assertFalse(book.noteClamped(0, 1_000_000, 1_000))
        assertFalse(book.noteClamped(0, 1_000_000, 1_400))
        assertTrue(book.noteClamped(0, 1_000_000, 1_800))
        assertEquals(1_000_000, book.learnedFloor(0))
        assertEquals(1_000_000, book.effectiveMin(0, 400_000))
        assertEquals(1_200_000, book.effectiveMin(0, 1_200_000))
    }

    @Test
    fun floorBookForgetsATemporaryClamp() {
        val book = DeviceProfile.FloorBook(confirmCount = 2, confirmWindowMs = 5_000)
        book.noteClamped(1, 1_200_000, 1_000)
        assertTrue(book.noteClamped(1, 1_200_000, 1_200))
        assertEquals(1_200_000, book.learnedFloor(1))
        assertTrue(book.noteAccepted(1, 600_000))
        assertEquals(0L, book.learnedFloor(1))
    }

    @Test
    fun floorBookDoesNotLearnFromAnOldWindow() {
        val book = DeviceProfile.FloorBook(confirmCount = 2, confirmWindowMs = 1_000)
        assertFalse(book.noteClamped(0, 1_000_000, 0))
        assertFalse(book.noteClamped(0, 1_000_000, 2_000))
        assertEquals(0L, book.learnedFloor(0))
    }

    @Test
    fun floorBookExpiresWhenNotReconfirmed() {
        val book = DeviceProfile.FloorBook(confirmCount = 2, confirmWindowMs = 5_000, floorTtlMs = 10_000)
        book.noteClamped(0, 1_000_000, 1_000)
        assertTrue(book.noteClamped(0, 1_000_000, 1_400))
        assertEquals(1_000_000, book.effectiveMin(0, 400_000, 5_000))
        // Still clamped at the floor: the entry is kept alive.
        book.noteClamped(0, 1_000_000, 9_000)
        assertEquals(1_000_000, book.effectiveMin(0, 400_000, 12_000))
        // No re-confirmation for the TTL: forgotten so the loop can retry a lower step once.
        assertEquals(400_000, book.effectiveMin(0, 400_000, 30_000))
        assertEquals(0L, book.learnedFloor(0))
    }
}
