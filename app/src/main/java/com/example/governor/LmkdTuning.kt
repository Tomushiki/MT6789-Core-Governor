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
 * v5.6.1: the three lmkd thresholds as one set. [partialMs] and [completeMs] are PSI stall times inside lmkd's
 * one-second window; [swapLowPct] is the free-swap floor below which lmkd may kill for swap pressure.
 */
data class LmkSettings(
    val partialMs: Int = 70,
    val completeMs: Int = 700,
    val swapLowPct: Int = 20
) {
    /** Values lmkd accepts, with a complete stall never shorter than a partial one. */
    fun normalized(): LmkSettings {
        val p = partialMs.coerceIn(MIN_MS, MAX_MS)
        val c = completeMs.coerceIn(MIN_MS, MAX_MS).coerceAtLeast(p)
        return LmkSettings(p, c, swapLowPct.coerceIn(0, 100))
    }

    companion object {
        const val MIN_MS = 10
        const val MAX_MS = 1000

        /** The phone's own values on stock Android. */
        val STOCK = LmkSettings(70, 700, 20)

        /** Wait for a much longer stall: fewer kills, but a longer freeze under real memory pressure. */
        val RELAXED = LmkSettings(250, 900, 8)

        /** Kill earlier and keep more swap free. */
        val AGGRESSIVE = LmkSettings(35, 350, 45)
    }
}

/** v5.6.1: saved lmkd choice. [active] means the values are kept applied; off means the phone's own values are back. */
data class LmkPrefs(val settings: LmkSettings = LmkSettings.STOCK, val active: Boolean = false)

/** lmkd thresholds set on the phone right now (null = not set, so lmkd uses its built-in default). */
data class LmkInfo(
    val available: Boolean = false,
    val partialMs: Int? = null,
    val completeMs: Int? = null,
    val swapLowPct: Int? = null
)

/**
 * Pure builders and parsers for lmkd tuning. lmkd reads its thresholds from the `lmkd_native` DeviceConfig namespace
 * (mirrored to `persist.device_config.lmkd_native.*` properties). Raising the memory-stall thresholds makes lmkd
 * wait for a much longer stall before it starts killing apps; lowering them makes it kill sooner.
 */
object LmkdTuning {
    const val NS = "lmkd_native"
    const val KEY_PARTIAL = "psi_partial_stall_ms"
    const val KEY_COMPLETE = "psi_complete_stall_ms"
    const val KEY_SWAP = "swap_free_low_percentage"

    /** Every threshold this app reads and writes, in display order. */
    val KEYS = listOf(KEY_PARTIAL, KEY_COMPLETE, KEY_SWAP)

    private const val MARK = "__CG_FLAG__"

    /**
     * psi_partial_stall_ms: some tasks stalled on memory for this long inside lmkd's 1 s window (stock 70).
     * psi_complete_stall_ms: all tasks stalled (stock 700; 1000 is the largest the kernel accepts, so stay under).
     * swap_free_low_percentage: kill for low swap only below this much free swap (stock 20, or 10 on low-RAM).
     */
    val RELAX: List<TuneFlag> = flagsFor(LmkSettings.RELAXED)

    /** The three flags for [s], in [KEYS] order. */
    fun flagsFor(s: LmkSettings): List<TuneFlag> {
        val n = s.normalized()
        return listOf(
            TuneFlag(NS, KEY_PARTIAL, n.partialMs.toString()),
            TuneFlag(NS, KEY_COMPLETE, n.completeMs.toString()),
            TuneFlag(NS, KEY_SWAP, n.swapLowPct.toString())
        )
    }

    /** A flag for [key] with no target value: enough for a read or a restore. */
    fun flagFor(key: String): TuneFlag = TuneFlag(NS, key, "")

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

    /**
     * Parses the `key=value` lines of the Memory tab's `##LMK` section. lmkd answers `null` for a flag that was never
     * set; a section that is empty means this ROM has no `device_config` to ask. Null values are kept as null.
     */
    fun parseInfo(lines: List<String>): LmkInfo {
        if (lines.isEmpty()) return LmkInfo()
        val values = HashMap<String, String>()
        for (raw in lines) {
            val i = raw.indexOf('=')
            if (i <= 0) continue
            values[raw.substring(0, i).trim()] = raw.substring(i + 1).trim()
        }
        fun value(key: String): Int? = values[key]?.takeIf { it.isNotEmpty() && it != "null" }?.toIntOrNull()
        return LmkInfo(
            available = true,
            partialMs = value(KEY_PARTIAL),
            completeMs = value(KEY_COMPLETE),
            swapLowPct = value(KEY_SWAP)
        )
    }
}

/**
 * Applies and takes back the lmkd tuning with root. Remembers what each flag held before, so switching the tuning off
 * (or stopping the governor) puts the phone's own values back. Shared by the App Control relax switch and the Memory
 * tab, which both describe where lmkd should be with one [LmkSettings].
 */
class LmkdTuner(
    ctx: Context,
    private val shell: RootShell,
    private val log: (LogLevel, String, String) -> Unit
) {
    data class Result(val applied: Boolean, val changed: Boolean)

    private val prefs = ctx.applicationContext.getSharedPreferences("coregovernor_lmkd_tuning", Context.MODE_PRIVATE)

    private fun savedKey(id: String) = "saved_$id"
    private fun origKey(id: String) = "orig_$id"

    /** True while some flag still holds our value and the original has to be put back. */
    fun hasSavedState(): Boolean =
        LmkdTuning.KEYS.any { prefs.getBoolean(savedKey("${LmkdTuning.NS}/$it"), false) }

    /**
     * Makes the phone match [settings] while [active]; when it is off, the values that were there before the first
     * apply are put back. Only flags that differ are touched.
     */
    suspend fun sync(active: Boolean, settings: LmkSettings): Result {
        val targets = if (active) LmkdTuning.flagsFor(settings) else emptyList()
        val targetById = targets.associateBy { it.id }
        val read = LmkdTuning.parseRead(
            shell.exec(LmkdTuning.buildReadCommand(LmkdTuning.KEYS.map { LmkdTuning.flagFor(it) })).stdout
        )
        var changed = false
        for (key in LmkdTuning.KEYS) {
            val id = "${LmkdTuning.NS}/$key"
            val target = targetById[id]
            val saved = prefs.getBoolean(savedKey(id), false)
            if (target != null) {
                if (read[id] == target.value) continue
                if (!saved) {
                    prefs.edit().putBoolean(savedKey(id), true).putString(origKey(id), read[id]).apply()
                }
                shell.exec(LmkdTuning.buildPutCommand(target))
                changed = true
            } else if (saved) {
                shell.exec(LmkdTuning.buildRestoreCommand(LmkdTuning.flagFor(key), prefs.getString(origKey(id), null)))
                prefs.edit().remove(savedKey(id)).remove(origKey(id)).apply()
                changed = true
            }
        }
        if (!changed) return Result(applied = active, changed = false)

        val ok = if (targets.isEmpty()) {
            true
        } else {
            val after = LmkdTuning.parseRead(shell.exec(LmkdTuning.buildReadCommand(targets)).stdout)
            LmkdTuning.allApplied(after, targets)
        }
        log(
            if (ok) LogLevel.INFO else LogLevel.WARN, TAG,
            when {
                targets.isEmpty() -> "Low-memory killer values restored."
                ok -> {
                    val n = settings.normalized()
                    "Low-memory killer tuned: partial ${n.partialMs} ms, complete ${n.completeMs} ms, swap floor ${n.swapLowPct}%."
                }
                else -> "Could not set the low-memory killer values."
            }
        )
        return Result(applied = ok && targets.isNotEmpty(), changed = true)
    }

    private companion object {
        const val TAG = "AppControl"
    }
}
