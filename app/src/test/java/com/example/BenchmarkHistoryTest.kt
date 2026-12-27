package com.example

import com.example.benchmark.AbortReason
import com.example.benchmark.BenchKind
import com.example.benchmark.BenchMode
import com.example.benchmark.BenchRun
import com.example.benchmark.BenchmarkHistory
import com.example.benchmark.TestResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BenchmarkHistoryTest {
    private fun run(t: Long) = BenchRun(
        t, BenchMode.UNTHROTTLED, true, AbortReason.CPU_TEMP, "5.10", "phone", "10.1.0", 1,
        listOf(TestResult("gpu", BenchKind.GPU, "", 250f, mapOf("gpu" to 1000), Float.NaN, 70f, 65f, true))
    )

    @Test
    fun roundTripKeepsMissingValuesMissing() {
        val back = BenchmarkHistory.decode(BenchmarkHistory.encode(listOf(run(5L)))).single()
        assertEquals(AbortReason.CPU_TEMP, back.abort)
        assertTrue(back.ignoredSafety)
        assertTrue(back.results.single().watts.isNaN())
        assertEquals(1000, back.results.single().clocksMhz["gpu"])
    }

    @Test
    fun keepsOnlyTheNewestFiftyWithinTheSizeLimit() {
        val file = File.createTempFile("bench", ".json").apply { delete() }
        val history = BenchmarkHistory(file)
        for (i in 1..60) history.add(run(i.toLong()))
        val runs = history.load()
        assertEquals(BenchmarkHistory.MAX_RUNS, runs.size)
        assertEquals(60L, runs.first().startedMs)
        assertTrue(history.sizeBytes() <= BenchmarkHistory.MAX_FILE_BYTES)
        history.clear()
        assertTrue(history.load().isEmpty())
    }

    @Test
    fun damagedTextGivesNothing() {
        assertTrue(BenchmarkHistory.decode("not json").isEmpty())
        assertTrue(BenchmarkHistory.decode("[{}]").isEmpty())
    }

    @Test
    fun combinedResultHasNoScorePerWatt() {
        val r = TestResult("combined", BenchKind.CPU_GPU, "0,1", 100f, emptyMap(), 5f, 70f, 65f, true, 250f)
        org.junit.Assert.assertTrue(r.perWatt.isNaN())
    }

    @Test
    fun totalAddsEveryScoreOfAFinishedRun() {
        val r = TestResult("combined", BenchKind.CPU_GPU, "0,1", 100f, emptyMap(), 5f, 70f, 65f, true, 250f)
        val run = com.example.benchmark.BenchRun(
            1L, com.example.benchmark.BenchMode.UNTHROTTLED, false, null, "k", "d", "11.0.0", 2, listOf(r)
        )
        org.junit.Assert.assertEquals(1581.14f, run.totalScore, 0.1f)
        org.junit.Assert.assertTrue(run.copy(results = emptyList()).totalScore.isNaN())
    }

    @Test
    fun unverifiedTestsAreRejected() {
        val rules = com.example.benchmark.BenchmarkRules
        val peak = com.example.benchmark.GpuPeak.values()
        org.junit.Assert.assertEquals(peak[2], rules.gpuPeak(null, 1000, 1000))
        org.junit.Assert.assertEquals(peak[3], rules.gpuPeak(false, 1000, 1000))
        org.junit.Assert.assertEquals(peak[3], rules.gpuPeak(true, 1000, 800))
        org.junit.Assert.assertEquals(peak[1], rules.gpuPeak(true, 1000, 990))
        val loose = TestResult("combined", BenchKind.CPU_GPU, "0,1", 100f, emptyMap(), 5f, 70f, 65f, false, 250f)
        org.junit.Assert.assertTrue(!loose.verified)
    }
}
