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
import com.example.governor.ArtPrefs
import com.example.governor.KswapdPrefs
import com.example.governor.KswapdRelief
import com.example.governor.LmkPrefs
import com.example.governor.LmkSettings
import com.example.governor.MemSetup
import com.example.governor.MemoryTuning
import com.example.governor.SwapPriorityMode
import com.example.governor.ZswapSetup

/** Saved memory setup (ZRAM, swap file, priority, kernel tunables) and the apply-on-boot switch. */
object MemoryStore {
    private const val PREFS = "coregovernor_memory"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun applyOnBoot(c: Context): Boolean = p(c).getBoolean("boot", false)
    fun setApplyOnBoot(c: Context, v: Boolean) { p(c).edit().putBoolean("boot", v).apply(); syncRelief(c) }

    fun mode(c: Context): SwapPriorityMode =
        runCatching { SwapPriorityMode.valueOf(p(c).getString("mode", "ZRAM_FIRST")!!) }.getOrDefault(SwapPriorityMode.ZRAM_FIRST)

    fun saveMode(c: Context, m: SwapPriorityMode) { p(c).edit().putString("mode", m.name).apply() }
    fun saveZram(c: Context, mb: Int, alg: String) { p(c).edit().putInt("zram_mb", mb).putString("zram_alg", alg).apply() }
    fun saveSwapFile(c: Context, path: String, mb: Int) { p(c).edit().putString("swap_path", path).putInt("swap_mb", mb).apply() }
    fun saveVm(c: Context, v: IntArray) {
        p(c).edit().putString("vm", v.joinToString(",")).apply()
    }

    /** v5.4.0: which cores the memory daemons (kswapd, kcompactd) are pinned to. mask null = never set / reset. */
    fun kswapd(c: Context): KswapdPrefs {
        val sp = p(c)
        val mask = sp.getInt("ks_mask", 0).takeIf { it in 1..MemoryTuning.MAX_CPU_MASK }
        return KswapdPrefs(
            mask, sp.getBoolean("ks_kcompactd", true), sp.getBoolean("ks_keep", true),
            sp.getInt("ks_relief", 50).coerceIn(0, KswapdRelief.MAX_RELIEF_PCT)
        )
    }

    /**
     * v5.4.1: hands the saved core choice to the engine's throttle-relief state. Relief only counts while the pin is
     * really kept (the keep-pinned switch or apply-on-boot is on), so a pin that is never re-applied after a reboot
     * cannot leave a cluster un-throttled for no reason.
     */
    fun syncRelief(c: Context) {
        val k = kswapd(c)
        val m = k.mask
        if (m != null && (k.keep || applyOnBoot(c))) KswapdRelief.set(MemoryTuning.cpusOfMask(m), k.relief)
        else KswapdRelief.clear()
    }

    fun saveKswapd(c: Context, v: KswapdPrefs) {
        val e = p(c).edit()
        if (v.mask == null) e.remove("ks_mask") else e.putInt("ks_mask", v.mask)
        e.putBoolean("ks_kcompactd", v.kcompactd).putBoolean("ks_keep", v.keep).putInt("ks_relief", v.relief).apply()
        syncRelief(c)
    }

    /** v5.4.3: where ART compile processes (dex2oat) may run. mask null = never set / reset. */
    fun art(c: Context): ArtPrefs {
        val sp = p(c)
        val mask = sp.getInt("art_mask", 0).takeIf { it in 1..MemoryTuning.MAX_CPU_MASK }
        return ArtPrefs(mask, sp.getBoolean("art_keep", true))
    }

    fun saveArt(c: Context, v: ArtPrefs) {
        val e = p(c).edit()
        if (v.mask == null) e.remove("art_mask") else e.putInt("art_mask", v.mask)
        e.putBoolean("art_keep", v.keep)
        // 5.4.2 leftovers (property backups) are no longer used.
        e.remove("art_threads").remove("art_orig")
        e.apply()
    }

    /** v5.6.0: saved zswap settings, or null when none were ever applied (or they were forgotten). */
    fun zswap(c: Context): ZswapSetup? {
        val sp = p(c)
        if (!sp.contains("zs_enabled")) return null
        fun tri(key: String): Boolean? = when (sp.getInt(key, -1)) {
            1 -> true
            0 -> false
            else -> null
        }
        return ZswapSetup(
            enabled = sp.getBoolean("zs_enabled", true),
            compressor = sp.getString("zs_comp", "") ?: "",
            zpool = sp.getString("zs_pool", "") ?: "",
            maxPoolPercent = sp.getInt("zs_max", 20).coerceIn(1, 90),
            acceptThresholdPercent = sp.getInt("zs_acc", 90).coerceIn(1, 100),
            sameFilled = tri("zs_same"),
            nonSameFilled = tri("zs_nonsame"),
            writeback = tri("zs_wb")
        )
    }

    fun saveZswap(c: Context, v: ZswapSetup) {
        fun enc(b: Boolean?): Int = if (b == null) -1 else if (b) 1 else 0
        p(c).edit()
            .putBoolean("zs_enabled", v.enabled)
            .putString("zs_comp", v.compressor)
            .putString("zs_pool", v.zpool)
            .putInt("zs_max", v.maxPoolPercent)
            .putInt("zs_acc", v.acceptThresholdPercent)
            .putInt("zs_same", enc(v.sameFilled))
            .putInt("zs_nonsame", enc(v.nonSameFilled))
            .putInt("zs_wb", enc(v.writeback))
            .apply()
    }

    fun clearZswap(c: Context) {
        p(c).edit().remove("zs_enabled").remove("zs_comp").remove("zs_pool").remove("zs_max")
            .remove("zs_acc").remove("zs_same").remove("zs_nonsame").remove("zs_wb").apply()
    }

    /** v5.6.1: lmkd thresholds chosen in the Memory tab, and whether they are kept applied. */
    fun lmk(c: Context): LmkPrefs {
        val sp = p(c)
        val d = LmkSettings.STOCK
        val settings = LmkSettings(
            partialMs = sp.getInt("lmk_partial", d.partialMs),
            completeMs = sp.getInt("lmk_complete", d.completeMs),
            swapLowPct = sp.getInt("lmk_swap", d.swapLowPct),
            swapUtilMaxPct = sp.getInt("lmk_swap_util", d.swapUtilMaxPct),
            thrashingLimit = sp.getInt("lmk_thrashing", d.thrashingLimit),
            downgradePressure = sp.getInt("lmk_downgrade", d.downgradePressure),
            killTimeoutMs = sp.getInt("lmk_kill_timeout", d.killTimeoutMs),
            lowKb = sp.getInt("lmk_low", d.lowKb),
            mediumKb = sp.getInt("lmk_medium", d.mediumKb),
            killHeaviestTask = sp.getBoolean("lmk_kill_heaviest", d.killHeaviestTask)
        ).normalized()
        return LmkPrefs(settings, sp.getBoolean("lmk_active", false))
    }

    fun saveLmk(c: Context, v: LmkPrefs) {
        p(c).edit()
            .putInt("lmk_partial", v.settings.partialMs)
            .putInt("lmk_complete", v.settings.completeMs)
            .putInt("lmk_swap", v.settings.swapLowPct)
            .putInt("lmk_swap_util", v.settings.swapUtilMaxPct)
            .putInt("lmk_thrashing", v.settings.thrashingLimit)
            .putInt("lmk_downgrade", v.settings.downgradePressure)
            .putInt("lmk_kill_timeout", v.settings.killTimeoutMs)
            .putInt("lmk_low", v.settings.lowKb)
            .putInt("lmk_medium", v.settings.mediumKb)
            .putBoolean("lmk_kill_heaviest", v.settings.killHeaviestTask)
            .putBoolean("lmk_active", v.active)
            .apply()
    }

    fun load(c: Context): MemSetup {
        val sp = p(c)
        val vm = sp.getString("vm", null)?.split(',')?.mapNotNull { it.toIntOrNull() }?.toIntArray()?.takeIf { it.size == 5 }
        val ks = kswapd(c)
        return MemSetup(
            zramMb = if (sp.contains("zram_mb")) sp.getInt("zram_mb", 0) else null,
            zramAlg = sp.getString("zram_alg", "") ?: "",
            swapPath = sp.getString("swap_path", null),
            swapMb = if (sp.contains("swap_mb")) sp.getInt("swap_mb", 0) else null,
            mode = mode(c),
            vm = vm,
            kswapdMask = ks.mask,
            pinKcompactd = ks.kcompactd,
            zswap = zswap(c)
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

/**
 * v5.4.0: keeps kswapd/kcompactd where the user put them. The kernel moves kswapd back to every core whenever a CPU
 * comes online again (hotplug), so a one-time pin can silently undo itself; this re-applies it once a minute while
 * the screen is on, and right after the service starts.
 */
object KswapdKeeper {
    private const val FIRST_DELAY_MS = 20_000L
    private const val PERIOD_MS = 60_000L

    suspend fun run(
        context: Context,
        exec: suspend (String) -> Int,
        screenOn: () -> Boolean,
        log: (String) -> Unit
    ) {
        kotlinx.coroutines.delay(FIRST_DELAY_MS)
        var lastFailed = false
        while (true) {
            val prefs = MemoryStore.kswapd(context)
            val mask = prefs.mask
            if (mask != null && prefs.keep && screenOn()) {
                // Subshell: the script uses `exit`, which would otherwise close the shared root shell.
                val script = MemoryTuning.kswapdScript(mask, prefs.kcompactd)?.let { "(\n$it)" }
                if (script != null) {
                    val code = try { exec(script) } catch (t: Throwable) { -1 }
                    if (code != 0 && !lastFailed) log("Memory: could not keep kswapd on its cores (exit $code).")
                    lastFailed = code != 0
                }
            }
            kotlinx.coroutines.delay(PERIOD_MS)
        }
    }
}

/**
 * v5.4.3: process monitor for ART compiles. While it is on and cores are chosen, it looks for dex2oat / odrefresh
 * processes and moves each one (all threads) onto the chosen cores. No system property is touched, so there is
 * nothing to set up again after a reboot. The check is one cheap read of /proc/<pid>/comm: every 2 s while a
 * compile is running (to catch helpers it starts), every 5 s with the screen on, every 15 s with the screen off
 * (the nightly background compile). It sleeps through the idle checks without logging.
 */
object ArtWatcher {
    private const val FIRST_DELAY_MS = 15_000L
    private const val BUSY_MS = 2_000L
    private const val IDLE_ON_MS = 5_000L
    private const val IDLE_OFF_MS = 15_000L

    suspend fun run(
        context: Context,
        exec: suspend (String) -> Int,
        screenOn: () -> Boolean,
        log: (String) -> Unit
    ) {
        kotlinx.coroutines.delay(FIRST_DELAY_MS)
        var wasBusy = false
        while (true) {
            val prefs = MemoryStore.art(context)
            val mask = prefs.mask
            var next = if (screenOn()) IDLE_ON_MS else IDLE_OFF_MS
            if (mask != null && prefs.keep) {
                val script = MemoryTuning.artPinScript(mask)
                if (script != null) {
                    val code = try { exec(script) } catch (t: Throwable) { -1 }
                    val busy = code == MemoryTuning.ART_FOUND_EXIT
                    if (busy) next = BUSY_MS
                    if (busy && !wasBusy) log("Memory: compile process found, kept on cores ${MemoryTuning.cpusOfMask(mask).sorted().joinToString(",")}.")
                    wasBusy = busy
                }
            } else wasBusy = false
            kotlinx.coroutines.delay(next)
        }
    }
}
