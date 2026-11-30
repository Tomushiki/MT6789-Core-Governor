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

import com.example.root.ControlLoopWriter
import com.example.root.FastWriteTransport
import com.example.root.ShellResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ControlLoopWriterTest {

    private class FakeTransport(
        override val isReady: Boolean = true,
        override val isDisabled: Boolean = false,
        private val onWrite: suspend (List<Pair<String, String>>) -> IntArray?
    ) : FastWriteTransport {
        var started = 0
        var stopped = 0
        override fun startAsync() { started++ }
        override suspend fun write(writes: List<Pair<String, String>>): IntArray? = onWrite(writes)
        override fun stop() { stopped++ }
    }

    @Test
    fun coalescesRapidWritesToNewestValueAndPreservesOrder() {
        val gate = CountDownLatch(1)
        val firstStarted = CountDownLatch(1)
        val done = CountDownLatch(2)
        val written = CopyOnWriteArrayList<List<Pair<String, String>>>()

        val transport = FakeTransport { writes ->
            written.add(writes)
            if (written.size == 1) {
                firstStarted.countDown()
                gate.await(2, TimeUnit.SECONDS)
            }
            done.countDown()
            IntArray(writes.size) { 0 }
        }

        val writer = ControlLoopWriter(
            channelTag = "ControlCpuTest",
            fastWriter = transport,
            fallbackWriteOrdered = { writes -> writes.map { ShellResult(0, "") } },
            onLog = { _, _, _ -> }
        )

        writer.start()
        writer.submit("cpu_pin:/p0", listOf("/p0/scaling_max_freq" to "1000", "/p0/scaling_min_freq" to "1000"))
        assertTrue(firstStarted.await(2, TimeUnit.SECONDS))

        // Rapidly replace pending value for the same policy before the first write completes.
        writer.submit("cpu_pin:/p0", listOf("/p0/scaling_min_freq" to "800", "/p0/scaling_max_freq" to "800"))
        writer.submit("cpu_pin:/p0", listOf("/p0/scaling_max_freq" to "1600", "/p0/scaling_min_freq" to "1600"))

        gate.countDown()
        assertTrue(done.await(2, TimeUnit.SECONDS))

        assertEquals(2, written.size)
        assertEquals(listOf("/p0/scaling_max_freq" to "1600", "/p0/scaling_min_freq" to "1600"), written[1])
        assertTrue(writer.stats().coalesced >= 1)
        writer.shutdown()
    }

    @Test
    fun fallsBackToShellOnHelperNullAndStopsCleanly() {
        val fallbackCalls = CopyOnWriteArrayList<List<Pair<String, String>>>()
        val done = CountDownLatch(1)
        var callIndex = 0
        val transport = FakeTransport { writes ->
            callIndex++
            if (callIndex == 1) null else IntArray(writes.size) { 0 }
        }

        val writer = ControlLoopWriter(
            channelTag = "ControlGpuTest",
            fastWriter = transport,
            fallbackWriteOrdered = { writes ->
                fallbackCalls.add(writes)
                writes.map { ShellResult(0, "") }
            },
            onLog = { _, _, _ -> }
        )

        writer.start()
        writer.submit("gpu", listOf("/proc/gpufreqv2/fix_target_opp_index" to "10")) { outcome ->
            assertTrue(outcome.succeeded)
            assertTrue(outcome.usedFallback)
            done.countDown()
        }
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(1, fallbackCalls.size)

        writer.stop()
        assertEquals(1, transport.stopped)
        assertNull(writer.submit("gpu", listOf("/proc/gpufreqv2/fix_target_opp_index" to "5")))
        assertFalse(writer.isPendingOrInFlight("gpu"))
        writer.shutdown()
    }

    @Test
    fun skipsStaleFallbackWhenNewerWriteArrives() {
        val firstHelperStarted = CountDownLatch(1)
        val releaseFirstHelper = CountDownLatch(1)
        val newerDone = CountDownLatch(1)
        val fallbackValues = CopyOnWriteArrayList<String>()
        val helperCalls = CopyOnWriteArrayList<String>()

        val transport = FakeTransport { writes ->
            val v = writes.first().second
            helperCalls.add(v)
            if (helperCalls.size == 1) {
                firstHelperStarted.countDown()
                releaseFirstHelper.await(2, TimeUnit.SECONDS)
                null // force fallback consideration for stale write
            } else {
                IntArray(writes.size) { 0 }
            }
        }

        val writer = ControlLoopWriter(
            channelTag = "ControlGpuStaleTest",
            fastWriter = transport,
            fallbackWriteOrdered = { writes ->
                fallbackValues.add(writes.first().second)
                writes.map { ShellResult(0, "") }
            },
            onLog = { _, _, _ -> }
        )

        writer.start()
        writer.submit("gpu", listOf("/proc/gpufreqv2/fix_target_opp_index" to "10"))
        assertTrue(firstHelperStarted.await(2, TimeUnit.SECONDS))

        // Submit newer OPP while first helper call is blocked and about to return null.
        writer.submit("gpu", listOf("/proc/gpufreqv2/fix_target_opp_index" to "3")) { outcome ->
            assertTrue(outcome.succeeded)
            assertFalse(outcome.usedFallback)
            newerDone.countDown()
        }
        releaseFirstHelper.countDown()

        assertTrue(newerDone.await(2, TimeUnit.SECONDS))
        assertTrue(fallbackValues.isEmpty())
        assertEquals(listOf("10", "3"), helperCalls.toList())
        writer.shutdown()
    }
}
