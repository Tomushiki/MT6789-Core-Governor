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

import com.example.governor.TickPhase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TickPhaseTest {
    @Test
    fun rootCommandStepsCanBeAborted() {
        assertTrue(TickPhase.waitsOnRootCommand(TickPhase.ROOT_READ))
        assertTrue(TickPhase.waitsOnRootCommand(TickPhase.FOREGROUND))
        assertTrue(TickPhase.waitsOnRootCommand(TickPhase.CPU_WRITE))
        assertTrue(TickPhase.waitsOnRootCommand(TickPhase.GPU_WRITE))
        assertTrue(TickPhase.waitsOnRootCommand(TickPhase.RAM_PIN))
    }

    @Test
    fun otherStepsAreLeftAlone() {
        assertFalse(TickPhase.waitsOnRootCommand(TickPhase.START))
        assertFalse(TickPhase.waitsOnRootCommand(TickPhase.COMPUTE))
        assertFalse(TickPhase.waitsOnRootCommand(TickPhase.TELEMETRY))
        assertFalse(TickPhase.waitsOnRootCommand("idle"))
        assertFalse(TickPhase.waitsOnRootCommand(""))
    }

    @Test
    fun slowStepNeedsARealStepAndEnoughTime() {
        assertTrue(TickPhase.isSlowStep(TickPhase.CPU_WRITE, TickPhase.SLOW_STEP_MS))
        assertFalse(TickPhase.isSlowStep(TickPhase.CPU_WRITE, TickPhase.SLOW_STEP_MS - 1))
        assertFalse(TickPhase.isSlowStep(TickPhase.IDLE, 60_000L))
        assertFalse(TickPhase.isSlowStep("", 60_000L))
    }
}
