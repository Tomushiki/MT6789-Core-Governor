package com.example

import com.example.governor.Bottleneck
import com.example.governor.MemoryTuning
import com.example.governor.SwapDev
import com.example.governor.OrchestratorInput
import com.example.governor.ResourceOrchestrator
import com.example.model.EfficiencyMode
import org.junit.Assert.assertEquals
import org.junit.Test

class ResourceOrchestratorTest {
    private fun input(t: Long, fps: Float, cpu: Float, gpu: Float) =
        OrchestratorInput(t, true, cpu, gpu, true, fps, 35f, 42f, true, false, -1f)


    @Test
    fun gpuBoundNeedsThreeTicks() {
        val o = ResourceOrchestrator()
        o.step(input(0, 60f, 50f, 70f), EfficiencyMode.BALANCED)
        var v = Bottleneck.BALANCED
        for (i in 1..3) v = o.step(input(i * 1000L, 40f, 50f, 99f), EfficiencyMode.BALANCED).verdict
        assertEquals(Bottleneck.GPU_BOUND, v)
    }

    @Test
    fun parsesJiffies() {
        assertEquals(60L to 465L, ResourceOrchestrator.cpuJiffies("cpu  10 20 30 400 5 0 0 0 0 0"))
        assertEquals(mapOf(1 to 7L), ResourceOrchestrator.processJiffies("1 (a b) S 1 1 1 1 1 1 1 1 1 1 3 4 0"))
    }

    @Test
    fun backgroundContentionWorksOutsideGames() {
        val o = ResourceOrchestrator()
        var v = Bottleneck.BALANCED
        for (i in 0..3) {
            v = o.step(
                OrchestratorInput(i * 1000L, false, 90f, 10f, true, 0f, 35f, 42f, true, false, 20f, 30f),
                EfficiencyMode.BALANCED
            ).verdict
        }
        assertEquals(Bottleneck.BACKGROUND_CONTENTION, v)
    }

    @Test
    fun writebackGoesToHighestPriorityWithRoom() {
        val zram = SwapDev("/dev/block/zram0", "partition", 4_000_000, 4_000_000, 10)
        val file = SwapDev("/data/swapfile", "file", 2_000_000, 0, 1)
        assertEquals(listOf(file), MemoryTuning.writebackTargets(listOf(zram, file)))
    }
}
