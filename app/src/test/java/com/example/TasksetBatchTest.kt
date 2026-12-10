package com.example

import com.example.governor.GameThreadLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TasksetBatchTest {
    @Test
    fun scriptKeepsOrderAndMarksEachTid() {
        val cmds = listOf("taskset -p c0 201", "taskset -p 38 202", "taskset -p c0 203")
        val script = GameThreadLogic.buildTasksetBatchScript(listOf(201, 202, 203), cmds)
        val i1 = script.indexOf("taskset -p c0 201")
        val i2 = script.indexOf("taskset -p 38 202")
        val i3 = script.indexOf("taskset -p c0 203")
        assertTrue(i1 in 0 until i2 && i2 < i3)
        assertTrue(script.contains("echo __CGT_OK_201"))
        assertTrue(script.contains("echo __CGT_OK_203"))
    }

    @Test
    fun parseReadsOnlySuccessMarkersAndToleratesCrlfAndNoise() {
        val out = "__CGT_OK_201\r\nnoise\r\n__CGT_OK_203\n__CGT_OK_x\n  __CGT_OK_205  \n"
        assertEquals(setOf(201, 203, 205), GameThreadLogic.parseTasksetBatchOk(out))
    }

    @Test
    fun emptyOutputMeansNothingApplied() {
        assertTrue(GameThreadLogic.parseTasksetBatchOk("").isEmpty())
    }
}
