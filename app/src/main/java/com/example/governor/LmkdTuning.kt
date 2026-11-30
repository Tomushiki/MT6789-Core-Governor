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

import android.content.Context
import com.example.model.LogLevel
import com.example.root.RootShell

/** One DeviceConfig flag the tuner writes. */
data class TuneFlag(val ns: String, val key: String, val value: String) {
    val id: String get() = "$ns/$key"
}

/**
 * Pure builders and parsers for the "Relax the low-memory killer" switch. lmkd reads its tuning from the
 * `lmkd_native` DeviceConfig namespace (mirrored to `persist.device_config.lmkd_native.*` properties).
 * Raising the memory-stall thresholds makes lmkd wait for a much longer stall before it starts killing apps.
 */
object LmkdTuning {
    const val NS = "lmkd_native"
    private const val MARK = "__CG_FLAG__"

    /**
     * psi_partial_stall_ms: some tasks stalled on memory for this long inside lmkd's 1 s window (stock 70).
     * psi_complete_stall_ms: all tasks stalled (stock 700; 1000 is the largest the kernel accepts, so stay under).
     * swap_free_low_percentage: kill for low swap only below this much free swap (stock 20, or 10 on low-RAM).
     */
    val RELAX: List<TuneFlag> = listOf(
        TuneFlag(NS, "psi_partial_stall_ms", "250"),
        TuneFlag(NS, "psi_complete_stall_ms", "900"),
        TuneFlag(NS, "swap_free_low_percentage", "8")
    )

    fun propName(f: TuneFlag): String = "persist.device_config.${f.ns}.${f.key}"

    /** One call that prints every flag's current value under a marker line. */
    fun buildReadCommand(flags: List<TuneFlag>): String =
        flags.joinToString("; ") { "echo '$MARK${it.id}'; device_config get ${it.ns} ${it.key} 2>/dev/null" } + "; true"

    /** Flag id -> current value, null when unset. */
    fun parseRead(stdout: String): Map<String, String?> {
        val out = LinkedHashMap<String, String?>()
        var current: String? = null
        for (raw in stdout.lines()) {
            val line = raw.trim()
            if (line.startsWith(MARK)) {
                current = line.substring(MARK.length)
                out[current] = null
            } else if (current != null && out[current] == null) {
                out[current] = ProtectionCommands.parseOriginalSetting(line)
            }
        }
        return out
    }

    fun buildPutCommand(f: TuneFlag): String {
        val v = ProtectionCommands.shellQuote(f.value)
        return "device_config put ${f.ns} ${f.key} $v 2>/dev/null; setprop ${propName(f)} $v 2>/dev/null; true"
    }

    /** Puts [orig] back, or removes the flag when it was not set before. */
    fun buildRestoreCommand(f: TuneFlag, orig: String?): String {
        if (orig == null) {
            return "device_config delete ${f.ns} ${f.key} 2>/dev/null; setprop ${propName(f)} '' 2>/dev/null; true"
        }
        val v = ProtectionCommands.shellQuote(orig)
        return "device_config put ${f.ns} ${f.key} $v 2>/dev/null; setprop ${propName(f)} $v 2>/dev/null; true"
    }

    fun allApplied(read: Map<String, String?>, flags: List<TuneFlag>): Boolean =
        flags.all { read[it.id] == it.value }
}

/**
 * Applies and takes back the lmkd tuning with root. Remembers what each flag held before, so switching off
 * (or stopping the governor) puts the phone's own values back.
 */
class LmkdTuner(
    ctx: Context,
    private val shell: RootShell,
    private val log: (LogLevel, String, String) -> Unit
) {
    data class Result(val applied: Boolean, val changed: Boolean)

    private val prefs = ctx.applicationContext.getSharedPreferences("coregovernor_lmkd_tuning", Context.MODE_PRIVATE)

    private fun savedKey(f: TuneFlag) = "saved_${f.id}"
    private fun origKey(f: TuneFlag) = "orig_${f.id}"

    /** True while some flag still holds our value and the original has to be put back. */
    fun hasSavedState(): Boolean = LmkdTuning.RELAX.any { prefs.getBoolean(savedKey(it), false) }

    /** Makes the phone match [relax]. Needs a working root session. Only touches flags that differ. */
    suspend fun sync(relax: Boolean): Result {
        val flags = LmkdTuning.RELAX
        if (!relax) {
            if (!hasSavedState()) return Result(applied = false, changed = false)
            var changed = false
            for (f in flags) {
                if (!prefs.getBoolean(savedKey(f), false)) continue
                shell.exec(LmkdTuning.buildRestoreCommand(f, prefs.getString(origKey(f), null)))
                prefs.edit().remove(savedKey(f)).remove(origKey(f)).apply()
                changed = true
            }
            if (changed) log(LogLevel.INFO, TAG, "Low-memory killer values restored.")
            return Result(applied = false, changed = changed)
        }

        val read = LmkdTuning.parseRead(shell.exec(LmkdTuning.buildReadCommand(flags)).stdout)
        var changed = false
        for (f in flags) {
            if (read[f.id] == f.value) continue
            if (!prefs.getBoolean(savedKey(f), false)) {
                prefs.edit().putBoolean(savedKey(f), true).putString(origKey(f), read[f.id]).apply()
            }
            shell.exec(LmkdTuning.buildPutCommand(f))
            changed = true
        }
        val after = if (changed) {
            LmkdTuning.parseRead(shell.exec(LmkdTuning.buildReadCommand(flags)).stdout)
        } else {
            read
        }
        val ok = LmkdTuning.allApplied(after, flags)
        if (changed) {
            log(
                if (ok) LogLevel.INFO else LogLevel.WARN, TAG,
                if (ok) "Low-memory killer relaxed." else "Could not set the low-memory killer values."
            )
        }
        return Result(applied = ok, changed = changed)
    }

    private companion object {
        const val TAG = "AppControl"
    }
}
