/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.example.service

import android.content.Context
import com.example.governor.MemSetup
import com.example.governor.MemoryTuning
import com.example.governor.SwapPriorityMode

/** Saved memory setup (ZRAM, swap file, priority, kernel tunables) and the apply-on-boot switch. */
object MemoryStore {
    private const val PREFS = "coregovernor_memory"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun applyOnBoot(c: Context): Boolean = p(c).getBoolean("boot", false)
    fun setApplyOnBoot(c: Context, v: Boolean) { p(c).edit().putBoolean("boot", v).apply() }

    fun mode(c: Context): SwapPriorityMode =
        runCatching { SwapPriorityMode.valueOf(p(c).getString("mode", "ZRAM_FIRST")!!) }.getOrDefault(SwapPriorityMode.ZRAM_FIRST)

    fun saveMode(c: Context, m: SwapPriorityMode) { p(c).edit().putString("mode", m.name).apply() }
    fun saveZram(c: Context, mb: Int, alg: String) { p(c).edit().putInt("zram_mb", mb).putString("zram_alg", alg).apply() }
    fun saveSwapFile(c: Context, path: String, mb: Int) { p(c).edit().putString("swap_path", path).putInt("swap_mb", mb).apply() }
    fun saveVm(c: Context, v: IntArray) {
        p(c).edit().putString("vm", v.joinToString(",")).apply()
    }

    fun load(c: Context): MemSetup {
        val sp = p(c)
        val vm = sp.getString("vm", null)?.split(',')?.mapNotNull { it.toIntOrNull() }?.toIntArray()?.takeIf { it.size == 5 }
        return MemSetup(
            zramMb = if (sp.contains("zram_mb")) sp.getInt("zram_mb", 0) else null,
            zramAlg = sp.getString("zram_alg", "") ?: "",
            swapPath = sp.getString("swap_path", null),
            swapMb = if (sp.contains("swap_mb")) sp.getInt("swap_mb", 0) else null,
            mode = mode(c),
            vm = vm
        )
    }
}

object MemoryBoot {
    /** Called from BootReceiver on a real boot. Runs on its own thread with its own `su`, never blocks the receiver. */
    fun maybeApply(context: Context, log: (String) -> Unit) {
        if (!MemoryStore.applyOnBoot(context)) return
        val setup = MemoryStore.load(context)
        val script = if (setup.isEmpty) null else MemoryTuning.bootScript(setup)
        if (script == null) {
            log("Memory: apply-on-boot is on but there is no saved setup.")
            return
        }
        Thread {
            try {
                Thread.sleep(15_000L) // let the ROM's own zram/swap init finish first
                val pr = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
                val out = pr.inputStream.bufferedReader().readText().trim()
                val code = pr.waitFor()
                log("Memory: saved setup applied at boot, exit $code ${out.take(100)}")
            } catch (t: Throwable) {
                log("Memory: boot apply failed: ${t.message}")
            }
        }.start()
    }
}
