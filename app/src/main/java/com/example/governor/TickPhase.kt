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

package com.example.governor

/**
 * v5.2.7: the steps of one control tick, as the watchdog reports them (pure, no Android dependencies).
 *
 * Only a tick that waits on a root command can be freed by killing the su session. A tick stuck anywhere else
 * (a binder call, a lock) is left alone, because killing su then only makes the next command start a new session.
 */
object TickPhase {
    const val IDLE = "idle"
    const val START = "start"
    const val ROOT_READ = "root read"
    const val FOREGROUND = "foreground"
    const val COMPUTE = "compute"
    const val POWER = "power and temperature"
    const val SMOOTH_GATE = "smooth limit gate"
    const val SMART_PROFILE = "smart profiles"
    const val CPU_WRITE = "cpu clocks"
    const val GPU_WRITE = "gpu clocks"
    const val RAM_PIN = "ram pin"
    const val TELEMETRY = "telemetry"
    const val THREAD_CTL = "thread controller"

    /** v6.0.0: every measured step in execution order (the profiler keeps one average per entry). */
    val ORDER = listOf(
        START,
        ROOT_READ,
        FOREGROUND,
        COMPUTE,
        POWER,
        SMOOTH_GATE,
        SMART_PROFILE,
        CPU_WRITE,
        GPU_WRITE,
        RAM_PIN,
        TELEMETRY,
        THREAD_CTL
    )

    /** Steps that wait on a root command or a root write, so killing the su sessions can free them. */
    private val rootSteps = setOf(ROOT_READ, FOREGROUND, CPU_WRITE, GPU_WRITE, RAM_PIN)

    fun waitsOnRootCommand(phase: String): Boolean = phase in rootSteps

    /** A finished step that took this long is worth a log line (the idle gap between ticks is never a step). */
    const val SLOW_STEP_MS = 800L

    fun isSlowStep(phase: String, tookMs: Long): Boolean = phase != IDLE && phase.isNotEmpty() && tookMs >= SLOW_STEP_MS
}
