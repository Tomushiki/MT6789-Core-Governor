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
import android.provider.Settings
import com.example.model.GovernorConfig
import com.example.model.LogLevel
import com.example.root.RootOneShot
import com.example.root.RootShell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** What the FramePacer card shows. */
data class FramePacerStatus(
    val enabled: Boolean = false,
    val helperAvailable: Boolean = false,
    val helperMode: String = "not checked",
    val activeThreads: Int = 0,
    val activeNames: List<String> = emptyList(),
    val lastAction: String = "",
    val lastDiagnosis: String = "",
    val lastCause: String = "",
    val lastEventAtMs: Long = 0L,
    val effectiveUclamp: Boolean = false,
    val effectiveAffinity: Boolean = false,
    val preferredCores: Set<Int> = emptySet(),
    val fallbackReason: String = ""
)

/**
 * v9.0.0 FramePacer: experimental, off-by-default, event-driven frame pacing priority controller.
 *
 * Only improves threads that are producing the next frame: nice (lower), per-thread uclamp.min (higher,
 * capped by the thread's own uclamp.max) and optional affinity narrowed to the fastest cores. Every
 * original value is saved before a change and restored on disable, screen off, app switch, sleep,
 * service stop, crash (best effort) and on the next start while the boot ID still matches.
 *
 * All runtime writes go through the bundled framepacer_helper when it can be run as root; when it cannot,
 * only nice priority is changed through the shell (`renice`) and uclamp/affinity stay off.
 */
class FramePacerController(
    context: Context,
    private val shell: RootShell,
    private val log: (LogLevel, String, String) -> Unit,
    private val ownPid: Int,
    private val fpsProvider: () -> Float,
    private val lastTouchMsProvider: () -> Long,
    private val preferredCoresProvider: () -> Set<Int>,
    private val hogPinnedPidsProvider: () -> Set<Int> = { emptySet() },
    private val launcherTargetProvider: () -> ForegroundPriorityLogic.LauncherTarget? = { null }
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(FramePacerLogic.PREF_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()

    private val _status = MutableStateFlow(FramePacerStatus())
    val status: StateFlow<FramePacerStatus> = _status.asStateFlow()

    private var loaded = false
    // Concurrent: the crash hook snapshots it from another thread without taking the coroutine mutex.
    private val saved = ConcurrentHashMap<Int, FramePacerLogic.SavedThread>()
    @Volatile private var bootId: String = ""

    // 0 = unknown, 1 = helper ready, -1 = helper failed (nice-only fallback)
    @Volatile private var helperState = 0
    private var helperFallbackReason = ""

    private var lastFgPkg = ""
    private var lastFgChangeMs = 0L
    private var lastTickMs = 0L
    private var lastScanMs = 0L
    private var lastEffectivenessLogMs = 0L

    private var roleByPid: Map<Int, FramePacerLogic.PidRole> = emptyMap()
    private var previousScan: Map<Int, FramePacerLogic.RawThread> = emptyMap()
    private var cooldownUntil: MutableMap<Int, Long> = HashMap()
    private var lastActiveAtMs: MutableMap<Int, Long> = HashMap()
    private var duty = FramePacerLogic.DutyWindow()

    private var fpsHigh = 0f
    private var fpsHighAtMs = 0L
    private var lastMissAtMs = 0L
    private var lastMissKey = ""

    private var resolvedLauncher: ForegroundPriorityLogic.LauncherTarget? = null
    private var launcherResolvedAtMs = 0L
    private var imePackage = ""
    private var imeResolvedAtMs = 0L

    private var lastCfgForStatus: GovernorConfig? = null
    private var lastAction = ""
    private var lastDiagnosis = ""
    private var lastCause = ""
    private var lastEventAtMs = 0L

    private fun quote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    private fun safeToken(s: String): Boolean =
        s.isNotBlank() && s.length <= 160 && s.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == ':' || it == '-' }

    private fun helperCmd(vararg args: String): String =
        (listOf(FramePacerLogic.HELPER_PATH) + args).joinToString(" ") { quote(it) }

    private suspend fun ensureBootIdLocked(): String {
        if (bootId.isNotBlank()) return bootId
        ensureHelperLocked()
        if (bootId.isNotBlank()) return bootId
        val read = try {
            shell.readFile("/proc/sys/kernel/random/boot_id")
        } catch (_: Throwable) {
            null
        }
        val b = read?.trim().orEmpty()
        if (b.isNotEmpty()) bootId = b
        return bootId
    }

    private suspend fun ensureHelperLocked(): Boolean {
        if (helperState == 1) return true
        if (helperState == -1) return false
        try {
            val assetBytes = appContext.assets.open(FramePacerLogic.HELPER_ASSET).use { it.readBytes() }
            val localFile = File(appContext.filesDir, FramePacerLogic.HELPER_ASSET)
            if (!localFile.exists() || localFile.length() != assetBytes.size.toLong() ||
                !localFile.readBytes().contentEquals(assetBytes)
            ) {
                localFile.writeBytes(assetBytes)
            }
            val src = localFile.absolutePath
            val cmd = "if [ ! -x ${FramePacerLogic.HELPER_PATH} ] || ! cmp -s ${quote(src)} ${FramePacerLogic.HELPER_PATH}; then " +
                "cp ${quote(src)} ${FramePacerLogic.HELPER_PATH} && chmod 755 ${FramePacerLogic.HELPER_PATH}; fi; " +
                helperCmd("probe")
            val res = try {
                shell.exec(cmd)
            } catch (_: Throwable) {
                null
            }
            val line = res?.stdout?.lineSequence()?.map { it.trim() }?.firstOrNull { it.startsWith("P|") }
            val b = line?.substringAfter("boot=", "")?.trim().orEmpty()
            if (line != null && line.startsWith("P|ok")) {
                helperState = 1
                if (b.isNotEmpty() && b != "unknown") bootId = b
                return true
            }
            helperState = -1
            helperFallbackReason = res?.error?.takeIf { it.isNotBlank() }
                ?: res?.stdout?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }
                ?: "helper probe failed"
            log(
                LogLevel.WARN,
                FramePacerLogic.TAG,
                "Native helper unavailable ($helperFallbackReason); falling back to nice-only shell mode (uclamp and affinity stay off)."
            )
            return false
        } catch (e: Throwable) {
            helperState = -1
            helperFallbackReason = e.javaClass.simpleName + ": " + (e.message ?: "")
            log(
                LogLevel.WARN,
                FramePacerLogic.TAG,
                "Native helper unavailable ($helperFallbackReason); falling back to nice-only shell mode (uclamp and affinity stay off)."
            )
            return false
        }
    }

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        val raw = prefs.getStringSet(FramePacerLogic.PREF_SAVED, emptySet()).orEmpty()
        val decoded = FramePacerLogic.decodeSavedSet(raw, bootId)
        for (s in decoded.entries) {
            if (s.pid == ownPid) continue
            saved[s.tid] = s
            FramePacerOwnership.claimPriority(s.tid)
            lastActiveAtMs[s.tid] = s.appliedAtMs
        }
        if (decoded.dropped > 0) {
            log(LogLevel.INFO, FramePacerLogic.TAG, "Dropped ${decoded.dropped} saved record(s) from another boot or malformed.")
        }
    }

    private fun saveLocked() {
        val encoded = saved.values.map { FramePacerLogic.encodeSaved(it) }.toSet()
        prefs.edit().putStringSet(FramePacerLogic.PREF_SAVED, encoded).commit()
    }

    private fun resolveLauncherLocked(nowMs: Long): ForegroundPriorityLogic.LauncherTarget? {
        val fromPinner = try { launcherTargetProvider() } catch (_: Throwable) { null }
        if (fromPinner != null) {
            resolvedLauncher = fromPinner
            launcherResolvedAtMs = nowMs
            return fromPinner
        }
        if (resolvedLauncher != null && nowMs - launcherResolvedAtMs < 180_000L) return resolvedLauncher
        launcherResolvedAtMs = nowMs
        resolvedLauncher = ForegroundPriorityLogic.resolveDefaultLauncher(appContext)
        return resolvedLauncher
    }

    private fun resolveImeLocked(nowMs: Long) {
        if (imePackage.isNotEmpty() && nowMs - imeResolvedAtMs < 300_000L) return
        imeResolvedAtMs = nowMs
        imePackage = try {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                ?.substringBefore('/')?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }.takeIf { safeToken(it) }.orEmpty()
    }

    /** Called from the control tick. [thermalCapPct] and [powerCapPct] are the live cap percentages. */
    suspend fun tick(
        nowMs: Long,
        cfg: GovernorConfig,
        fgPkg: String,
        isGame: Boolean,
        screenInteractive: Boolean,
        sleepSaving: Boolean,
        thermalCapPct: Float,
        powerCapPct: Float,
        gpuLoadPct: Float
    ) = mutex.withLock {
        lastCfgForStatus = cfg
        if (!cfg.framePacerEnabled) {
            if (saved.isNotEmpty()) restoreAllLocked("switched off")
            else publishStatusLocked(cfg)
            return@withLock
        }
        if (!screenInteractive || sleepSaving) {
            if (saved.isNotEmpty()) restoreAllLocked(if (!screenInteractive) "screen off" else "sleep saving")
            else publishStatusLocked(cfg)
            return@withLock
        }

        val helperOk = ensureHelperLocked()
        ensureBootIdLocked()
        loadLocked()

        val fg = fgPkg.trim().takeIf { safeToken(it) }.orEmpty()
        if (fg.isNotEmpty() && fg != lastFgPkg) {
            if (saved.isNotEmpty()) restoreAllLocked("app switch")
            lastFgPkg = fg
            lastFgChangeMs = nowMs
            roleByPid = emptyMap()
            previousScan = emptyMap()
            cooldownUntil.clear()
            fpsHigh = 0f
            fpsHighAtMs = 0L
            lastMissKey = ""
        }

        val deltaMs = if (lastTickMs > 0L) (nowMs - lastTickMs).coerceIn(0L, 2_000L) else 0L
        lastTickMs = nowMs

        val fps = fpsProvider()
        updateFpsHighWater(nowMs, fps)
        val frameMiss = detectMiss(nowMs, fps)
        val touchAge = lastTouchMsProvider().let { if (it > 0L) (nowMs - it).coerceAtLeast(0L) else Long.MAX_VALUE }
        val launchAge = if (lastFgChangeMs > 0L) (nowMs - lastFgChangeMs).coerceAtLeast(0L) else Long.MAX_VALUE
        val launchActive = launchAge in 0..1_500L
        val touchActive = touchAge in 0..1_000L
        val frameActive = fps > 1f
        val capActive = thermalCapPct < 99.5f || powerCapPct < 99.5f

        val preferred = preferredCoresProvider().filter { it in 0..7 }.toSet()
        val ctx = FramePacerLogic.FrameContext(
            nowMs = nowMs,
            foregroundPackage = fg,
            isGame = isGame,
            touchAgeMs = if (touchAge == Long.MAX_VALUE) Long.MAX_VALUE else touchAge,
            launchAgeMs = if (launchAge == Long.MAX_VALUE) Long.MAX_VALUE else launchAge,
            fps = fps,
            targetFps = fpsHigh,
            frameMiss = frameMiss,
            thermalOrPowerCapped = capActive,
            gpuLoadPct = gpuLoadPct,
            thermalCapPct = thermalCapPct,
            powerCapPct = powerCapPct,
            screenInteractive = screenInteractive,
            sleepSaving = sleepSaving,
            preferredCores = preferred,
            affinityEnabled = cfg.framePacerAffinity && helperOk
        )

        val anyBoosted = saved.isNotEmpty()
        val (nextDuty, budgetExceeded) = FramePacerLogic.stepDutyWindow(
            state = duty,
            nowMs = nowMs,
            deltaMs = deltaMs,
            boosted = anyBoosted,
            maxDutyPct = cfg.framePacerDutyPct
        )
        duty = nextDuty

        if (capActive) {
            if (saved.isNotEmpty()) {
                restoreAllLocked("thermal/power cap (${thermalCapPct.toInt()}% / ${powerCapPct.toInt()}%)")
            }
            if (frameMiss) recordDiagnosis(diagnosisForCap(thermalCapPct, powerCapPct, gpuLoadPct))
            publishStatusLocked(cfg)
            return@withLock
        }

        if (cfg.framePacerVerboseLogging) {
            log(
                LogLevel.INFO,
                FramePacerLogic.TAG,
                "tick fg=$fg game=$isGame fps=${"%.1f".format(Locale.US, fps)} high=${
                    "%.1f".format(Locale.US, fpsHigh)
                } touch=${if (touchAge == Long.MAX_VALUE) "none" else "${touchAge}ms"} launch=${
                    if (launchAge == Long.MAX_VALUE) "none" else "${launchAge}ms"
                } active=${saved.size}/${FramePacerLogic.clampMaxThreads(cfg.framePacerMaxThreads)} duty=${
                    duty.activeMs
                }ms/${FramePacerLogic.DUTY_WINDOW_MS}ms cap=${thermalCapPct.toInt()}%/${powerCapPct.toInt()}% gpu=${gpuLoadPct.toInt()}%"
            )
        }

        // Expire boosts whose hold + decay has passed without fresh activity.
        if (saved.isNotEmpty()) {
            val hold = FramePacerLogic.clampHoldMs(cfg.framePacerHoldMs)
            val decay = FramePacerLogic.clampDecayMs(cfg.framePacerDecayMs)
            val now = nowMs
            val expire = saved.values.filter { s ->
                now - (lastActiveAtMs[s.tid] ?: s.appliedAtMs) > hold + decay
            }
            if (expire.isNotEmpty()) {
                restoreRecordsLocked(expire, "hold/decay expired")
            }
        }

        val trigger = touchActive || launchActive || frameActive || (frameMiss && saved.isNotEmpty())
        val scanInterval = if (saved.isNotEmpty()) 450L else 650L
        val shouldScan = (trigger || saved.isNotEmpty()) && (lastScanMs == 0L || nowMs - lastScanMs >= scanInterval)
        if (shouldScan) {
            lastScanMs = nowMs
            scanAndAdjustLocked(
                nowMs = nowMs,
                cfg = cfg,
                fgPkg = fg,
                isGame = isGame,
                ctx = ctx,
                helperOk = helperOk,
                fps = fps,
                frameMiss = frameMiss,
                frameActive = frameActive,
                touchActive = touchActive,
                launchActive = launchActive,
                budgetExceeded = budgetExceeded,
                preferred = preferred,
                gpuLoadPct = gpuLoadPct
            )
        } else if (saved.isEmpty()) {
            publishStatusLocked(cfg)
        }
    }

    private fun updateFpsHighWater(nowMs: Long, fps: Float) {
        if (fps < 5f) return
        if (fpsHigh <= 0f) {
            fpsHigh = fps
            fpsHighAtMs = nowMs
            return
        }
        if (fps > fpsHigh) {
            fpsHigh = fps
            fpsHighAtMs = nowMs
        } else if (nowMs - fpsHighAtMs > 15_000L) {
            // A game may legitimately cap itself to 60/45/30; let the reference decay instead of flagging forever.
            fpsHigh = maxOf(fps, fpsHigh * 0.94f)
            fpsHighAtMs = nowMs
        }
    }

    private fun detectMiss(nowMs: Long, fps: Float): Boolean {
        if (fpsHigh < 20f || fps < 5f) return false
        val miss = fps < fpsHigh * 0.80f
        if (!miss) {
            if (nowMs - lastMissAtMs > 1_500L) lastMissKey = ""
            return false
        }
        if (nowMs - lastMissAtMs < 1_200L) return true
        lastMissAtMs = nowMs
        return true
    }

    private fun diagnosisForCap(thermalCapPct: Float, powerCapPct: Float, gpuLoadPct: Float): FramePacerLogic.MissDiagnosis =
        FramePacerLogic.MissDiagnosis(
            cause = FramePacerLogic.MissCause.THERMAL_POWER_CAP,
            detail = buildString {
                append("thermal cap ${thermalCapPct.toInt()}% / power cap ${powerCapPct.toInt()}%")
                if (gpuLoadPct >= 85f) append(", GPU load ${gpuLoadPct.toInt()}%")
                append(" is holding clocks; priority cannot override it")
            },
            actionUseful = false
        )

    private fun recordDiagnosis(d: FramePacerLogic.MissDiagnosis) {
        val text = d.summary()
        lastDiagnosis = text
        lastCause = d.cause.name
        if (d.cause == FramePacerLogic.MissCause.NONE) return
        val key = "${d.cause}|${d.lateThreadTid}|${d.detail.take(40)}"
        if (key != lastMissKey) {
            lastMissKey = key
            lastEventAtMs = System.currentTimeMillis()
            log(
                if (d.actionUseful) LogLevel.INFO else LogLevel.WARN,
                FramePacerLogic.TAG,
                "Missed frame: $text"
            )
        }
    }

    private suspend fun scanAndAdjustLocked(
        nowMs: Long,
        cfg: GovernorConfig,
        fgPkg: String,
        isGame: Boolean,
        ctx: FramePacerLogic.FrameContext,
        helperOk: Boolean,
        fps: Float,
        frameMiss: Boolean,
        frameActive: Boolean,
        touchActive: Boolean,
        launchActive: Boolean,
        budgetExceeded: Boolean,
        preferred: Set<Int>,
        gpuLoadPct: Float
    ) {
        val scanResult = if (helperOk) scanWithHelperLocked(nowMs, cfg, fgPkg) else scanWithShellLocked(nowMs, cfg, fgPkg)
        val rolePids = scanResult.roles
        val rawThreads = scanResult.threads
        if (rolePids.isNotEmpty()) {
            roleByPid = rolePids
        }
        val threadsByTid = rawThreads.associateBy { it.tid }

        // Drop saved records for threads/processes that vanished or were reused.
        val gone = saved.values.filter { rec ->
            val raw = threadsByTid[rec.tid]
            raw == null || raw.pid != rec.pid || raw.starttime != rec.starttime || raw.comm != rec.comm
        }
        if (gone.isNotEmpty()) {
            // If the whole process is simply not in scan output it may be because helper scan failed; only drop
            // when the process is gone (scan returned some threads and pid absent) or identity differs.
            val scanHadAny = rawThreads.isNotEmpty()
            val toDrop = gone.filter { rec ->
                val raw = threadsByTid[rec.tid]
                raw != null || scanHadAny
            }
            if (toDrop.isNotEmpty()) {
                for (rec in toDrop) {
                    saved.remove(rec.tid)
                    lastActiveAtMs.remove(rec.tid)
                    FramePacerOwnership.releasePriority(rec.tid)
                }
                saveLocked()
            }
        }

        val hogPids = try { hogPinnedPidsProvider() } catch (_: Throwable) { emptySet() }
        val evidenceList = ArrayList<FramePacerLogic.ThreadEvidence>(rawThreads.size)
        for (raw in rawThreads) {
            if (raw.pid == ownPid) continue
            if (raw.pid in hogPids) continue
            val role = roleByPid[raw.pid] ?: continue
            if (role == FramePacerLogic.PidRole.COMPOSER && !scanResult.composerOk) continue
            val prev = previousScan[raw.tid]
            val ev = if (helperOk) {
                FramePacerLogic.evidenceFor(
                    raw = raw,
                    role = role,
                    isGame = isGame,
                    prevCpuMs = prev?.cpuMs,
                    prevWaitUs = prev?.waitUs,
                    windowMs = FramePacerLogic.SCAN_WINDOW_MS
                )
            } else {
                FramePacerLogic.fallbackEvidenceFor(raw, role, isGame)
            }
            evidenceList.add(ev)
        }
        previousScan = rawThreads.associateBy { it.tid }
        if (cfg.framePacerVerboseLogging) {
            val top = FramePacerLogic.rankEvidence(evidenceList).take(6).joinToString("; ") { e ->
                "${e.thread.comm}#${e.thread.tid}(pid=${e.thread.pid},${e.kind},score=${
                    "%.1f".format(Locale.US, e.score)
                },cpu=${
                    "%.1f".format(Locale.US, e.cpuPct)
                }%,wait=${
                    "%.2f".format(Locale.US, e.waitDeltaMs)
                }ms,nice=${e.thread.nice},cpu${e.thread.lastCpu})"
            }
            log(
                LogLevel.INFO,
                FramePacerLogic.TAG,
                "scan ${rawThreads.size} thread(s)${if (frameMiss) " (miss)" else ""}: ${top.ifEmpty { "no candidates" }}"
            )
        }

        val missDiagnosis = if (frameMiss) {
            FramePacerLogic.diagnoseMiss(ctx, evidenceList)
        } else {
            FramePacerLogic.MissDiagnosis(FramePacerLogic.MissCause.NONE)
        }
        if (frameMiss) recordDiagnosis(missDiagnosis)

        val triggerActive = ctx.touchActive || ctx.launchActive || ctx.frameActive
        val lateTid = if (frameMiss && missDiagnosis.actionUseful) missDiagnosis.lateThreadTid else -1

        // Refresh "still active" timestamps for held threads, and ramp additional nice steps toward the aim.
        if (saved.isNotEmpty()) {
            val evByTid = evidenceList.associateBy { it.thread.tid }
            val hold = FramePacerLogic.clampHoldMs(cfg.framePacerHoldMs)
            val decay = FramePacerLogic.clampDecayMs(cfg.framePacerDecayMs)
            var rampWanted = false
            for (rec in saved.values.toList()) {
                val ev = evByTid[rec.tid]
                if (ev == null || ev.thread.pid != rec.pid || ev.thread.starttime != rec.starttime) continue
                val activeNow = (ev.candidate && ev.score >= FramePacerLogic.KEEP_SCORE && (triggerActive || rec.tid == lateTid)) ||
                    (rec.tid == lateTid)
                if (activeNow && !budgetExceeded) {
                    lastActiveAtMs[rec.tid] = nowMs
                    val aimNice = FramePacerLogic.clampDesiredNice(cfg.framePacerNice, cfg.framePacerNiceFloor)
                    val step = FramePacerLogic.clampNiceStep(cfg.framePacerNiceStep)
                    if (FramePacerLogic.nextBoostNice(ev.thread.nice, aimNice, step, cfg.framePacerNiceFloor) < ev.thread.nice) {
                        rampWanted = true
                    }
                } else if (activeNow) {
                    // Duty budget spent: do not extend hold timestamps, so boosts decay on schedule.
                } else {
                    val last = lastActiveAtMs[rec.tid] ?: rec.appliedAtMs
                    if (nowMs - last > hold + decay) {
                        // handled by the caller's expire loop; nothing here
                    }
                }
            }
            if (helperOk && rampWanted) {
                applyRampsLocked(nowMs, cfg, evByTid, saved.values.toList())
            }
        }

        val allowNew = FramePacerLogic.allowNewBoosts(ctx, missDiagnosis, budgetExceeded) &&
            (triggerActive || (frameMiss && missDiagnosis.actionUseful))
        if (!allowNew) {
            publishStatusLocked(cfg)
            return
        }

        val maxThreads = FramePacerLogic.clampMaxThreads(cfg.framePacerMaxThreads)
        val slots = (maxThreads - saved.size).coerceAtLeast(0)
        if (slots == 0) {
            publishStatusLocked(cfg)
            return
        }

        val ranked = FramePacerLogic.rankEvidence(evidenceList)
        val targets = ArrayList<FramePacerLogic.ThreadEvidence>()
        for (ev in ranked) {
            if (targets.size >= slots) break
            if (saved.containsKey(ev.thread.tid)) continue
            if (ev.thread.pid == ownPid) continue
            if (!FramePacerLogic.eligibleForBoost(ev, nowMs, cooldownUntil)) continue
            if (lateTid > 0 && ev.thread.tid == lateTid && !ev.candidate) continue
            targets.add(ev)
        }
        if (targets.isEmpty()) {
            publishStatusLocked(cfg)
            return
        }

        if (helperOk) applyNewBoostsHelperLocked(nowMs, cfg, targets, helperOk, preferred)
        else applyNewBoostsShellLocked(nowMs, cfg, targets)

        // Log boost summary once per event.
        if (targets.isNotEmpty()) {
            val names = targets.joinToString(", ") { "${it.thread.comm}#${it.thread.tid}" }
            lastAction = "Boosted $names"
            lastEventAtMs = System.currentTimeMillis()
        }
        publishStatusLocked(cfg)
    }

    private suspend fun applyRampsLocked(
        nowMs: Long,
        cfg: GovernorConfig,
        evidenceByTid: Map<Int, FramePacerLogic.ThreadEvidence>,
        records: List<FramePacerLogic.SavedThread>
    ) {
        val aimNice = FramePacerLogic.clampDesiredNice(cfg.framePacerNice, cfg.framePacerNiceFloor)
        val step = FramePacerLogic.clampNiceStep(cfg.framePacerNiceStep)
        val preferredMask = FramePacerLogic.coresToMask(preferredCoresProvider())

        data class RampPlan(
            val rec: FramePacerLogic.SavedThread,
            val targetNice: Int,
            val targetUmin: Int,
            val targetMask: Long
        )

        val plans = ArrayList<RampPlan>()
        for (rec in records) {
            val ev = evidenceByTid[rec.tid] ?: continue
            val nextNice = FramePacerLogic.nextBoostNice(ev.thread.nice, aimNice, step, cfg.framePacerNiceFloor)
            if (nextNice >= ev.thread.nice) continue
            val targetUmin = if (cfg.framePacerUclamp) {
                FramePacerLogic.nextBoostUclampMin(ev.thread.uclampMin, ev.thread.uclampMax, cfg.framePacerUclampMin)
            } else ev.thread.uclampMin
            val targetMask = if (cfg.framePacerAffinity && ev.affinityEligible &&
                !FramePacerOwnership.isAffinityOwnedByOther(rec.pid, rec.tid)
            ) FramePacerLogic.nextAffinityMask(ev.thread.affinityMask, preferredMask) else ev.thread.affinityMask
            plans.add(RampPlan(rec, nextNice, targetUmin, targetMask))
        }
        if (plans.isEmpty()) return
        val ops = plans.map { p ->
            "B|${p.rec.pid}|${p.rec.tid}|${p.rec.starttime}|${FramePacerLogic.commToHex(p.rec.comm)}|" +
                "${p.targetNice}|${p.targetUmin}|${FramePacerLogic.formatMaskHex(p.targetMask)}"
        }
        val res = execHelperApplyLocked(ops)
        val parsed = parseApplyOutput(res?.stdout.orEmpty())
        var changed = false
        for (i in plans.indices) {
            val p = plans[i]
            val rec = p.rec
            val out = parsed.byIndex[i] ?: continue
            if (out.kind == 'O') {
                // Claim a value only when the helper's reply matches what we asked for (or the value we
                // already owned). If another controller changed it meanwhile, keep the original so restore
                // reports a skip instead of overwriting someone else's value.
                val claimedNice = when (out.nice) {
                    p.targetNice -> out.nice
                    rec.appliedNice -> rec.appliedNice
                    else -> rec.origNice
                }
                val claimedUmin = when (out.umin) {
                    p.targetUmin -> out.umin
                    rec.appliedUmin -> rec.appliedUmin
                    else -> rec.origUmin
                }
                val claimedMask = when (out.mask) {
                    p.targetMask -> out.mask
                    rec.appliedMask -> rec.appliedMask
                    else -> rec.origMask
                }
                val updated = rec.copy(
                    appliedNice = claimedNice,
                    appliedUmin = claimedUmin,
                    appliedMask = claimedMask
                )
                val noEffectiveChange = updated.appliedNice == updated.origNice &&
                    updated.appliedUmin == updated.origUmin && updated.appliedMask == updated.origMask
                if (noEffectiveChange) {
                    if (saved.remove(rec.tid) != null) {
                        lastActiveAtMs.remove(rec.tid)
                        FramePacerOwnership.releasePriority(rec.tid)
                        changed = true
                    }
                } else if (updated != rec) {
                    saved[rec.tid] = updated
                    changed = true
                }
                if (out.errs.isNotBlank()) {
                    log(LogLevel.WARN, FramePacerLogic.TAG, "Ramp on ${rec.comm}#${rec.tid} partial: ${out.errs}")
                }
            } else if (out.kind == 'X') {
                saved.remove(rec.tid)
                lastActiveAtMs.remove(rec.tid)
                FramePacerOwnership.releasePriority(rec.tid)
                changed = true
            }
        }
        if (changed) saveLocked()
    }

    private suspend fun applyNewBoostsHelperLocked(
        nowMs: Long,
        cfg: GovernorConfig,
        targets: List<FramePacerLogic.ThreadEvidence>,
        helperOk: Boolean,
        preferred: Set<Int>
    ) {
        val aimNice = FramePacerLogic.clampDesiredNice(cfg.framePacerNice, cfg.framePacerNiceFloor)
        val step = FramePacerLogic.clampNiceStep(cfg.framePacerNiceStep)
        val desiredUmin = FramePacerLogic.clampUclampMin(cfg.framePacerUclampMin)
        val preferredMask = FramePacerLogic.coresToMask(preferred)

        class Pending(
            val ev: FramePacerLogic.ThreadEvidence,
            val saved: FramePacerLogic.SavedThread
        )

        val pending = ArrayList<Pending>()
        val ops = ArrayList<String>()
        for (ev in targets) {
            val t = ev.thread
            val nextNice = FramePacerLogic.nextBoostNice(t.nice, aimNice, step, cfg.framePacerNiceFloor)
            val nextUmin = if (helperOk && cfg.framePacerUclamp) {
                FramePacerLogic.nextBoostUclampMin(t.uclampMin, t.uclampMax, desiredUmin)
            } else t.uclampMin
            val affinityAllowed = helperOk && cfg.framePacerAffinity && ev.affinityEligible &&
                !FramePacerOwnership.isAffinityOwnedByOther(t.pid, t.tid) && preferredMask != 0L
            val nextMask = if (affinityAllowed) FramePacerLogic.nextAffinityMask(t.affinityMask, preferredMask) else t.affinityMask
            val changed = nextNice < t.nice || nextUmin > t.uclampMin || nextMask != t.affinityMask
            if (!changed) continue
            val rec = FramePacerLogic.SavedThread(
                bootId = bootId,
                pid = t.pid,
                tid = t.tid,
                starttime = t.starttime,
                comm = t.comm,
                origNice = t.nice,
                origUmin = t.uclampMin,
                origMask = t.affinityMask,
                appliedNice = nextNice,
                appliedUmin = nextUmin,
                appliedMask = nextMask,
                appliedAtMs = nowMs
            )
            saved[t.tid] = rec
            lastActiveAtMs[t.tid] = nowMs
            FramePacerOwnership.claimPriority(t.tid)
            pending.add(Pending(ev, rec))
            ops.add(
                "B|${t.pid}|${t.tid}|${t.starttime}|${FramePacerLogic.commToHex(t.comm)}|" +
                    "$nextNice|$nextUmin|${FramePacerLogic.formatMaskHex(nextMask)}"
            )
        }
        if (pending.isEmpty()) return
        // Persist originals before any runtime write (crash-safe).
        saveLocked()
        if (ops.isEmpty()) return
        val res = execHelperApplyLocked(ops)
        val parsed = parseApplyOutput(res?.stdout.orEmpty())
        var changed = false
        for (i in pending.indices) {
            val p = pending[i]
            val rec = p.saved
            val out = parsed.byIndex[i]
            if (out == null) {
                // No reply: keep the optimistic record so restore can reconcile on the next pass.
                log(LogLevel.WARN, FramePacerLogic.TAG, "No helper reply for ${rec.comm}#${rec.tid}; record kept for restore.")
                continue
            }
            when (out.kind) {
                'O' -> {
                    // Only claim values the helper actually set to our targets; anything else was changed
                    // externally and must not be recorded as ours or restored over.
                    val claimedNice = if (out.nice == rec.appliedNice) out.nice else rec.origNice
                    val claimedUmin = if (out.umin == rec.appliedUmin) out.umin else rec.origUmin
                    val claimedMask = if (out.mask == rec.appliedMask) out.mask else rec.origMask
                    val actual = rec.copy(
                        appliedNice = claimedNice,
                        appliedUmin = claimedUmin,
                        appliedMask = claimedMask
                    )
                    val noEffectiveChange = actual.appliedNice == rec.origNice &&
                        actual.appliedUmin == rec.origUmin && actual.appliedMask == rec.origMask
                    if (noEffectiveChange) {
                        saved.remove(rec.tid)
                        lastActiveAtMs.remove(rec.tid)
                        FramePacerOwnership.releasePriority(rec.tid)
                    } else if (actual != rec) {
                        saved[rec.tid] = actual
                    }
                    changed = true
                    if (out.errs.isNotBlank()) {
                        log(LogLevel.WARN, FramePacerLogic.TAG, "Boost on ${rec.comm}#${rec.tid} partial: ${out.errs}")
                    }
                }
                'X' -> {
                    saved.remove(rec.tid)
                    lastActiveAtMs.remove(rec.tid)
                    FramePacerOwnership.releasePriority(rec.tid)
                    changed = true
                }
            }
        }
        if (changed) saveLocked()
        if (res == null) log(LogLevel.WARN, FramePacerLogic.TAG, "Helper boost command did not return a reply.")
    }

    private suspend fun applyNewBoostsShellLocked(
        nowMs: Long,
        cfg: GovernorConfig,
        targets: List<FramePacerLogic.ThreadEvidence>
    ) {
        // Fallback nice-only path: use the same safe ramp and persist originals first.
        val aimNice = FramePacerLogic.clampDesiredNice(cfg.framePacerNice, cfg.framePacerNiceFloor)
        val step = FramePacerLogic.clampNiceStep(cfg.framePacerNiceStep)
        val reniceOps = ArrayList<FramePacerLogic.GuardedRenice>()
        val pending = ArrayList<FramePacerLogic.SavedThread>()
        for (ev in targets) {
            val t = ev.thread
            val nextNice = FramePacerLogic.nextBoostNice(t.nice, aimNice, step, cfg.framePacerNiceFloor)
            if (nextNice >= t.nice) continue
            val rec = FramePacerLogic.SavedThread(
                bootId = bootId, pid = t.pid, tid = t.tid, starttime = t.starttime, comm = t.comm,
                origNice = t.nice, origUmin = t.uclampMin, origMask = t.affinityMask,
                appliedNice = nextNice, appliedUmin = t.uclampMin, appliedMask = t.affinityMask,
                appliedAtMs = nowMs
            )
            saved[t.tid] = rec
            lastActiveAtMs[t.tid] = nowMs
            FramePacerOwnership.claimPriority(t.tid)
            pending.add(rec)
            // The guarded shell script re-checks starttime + nice right before renice -n INCREMENT.
            reniceOps.add(FramePacerLogic.GuardedRenice(t.tid, t.nice, t.starttime, nextNice - t.nice))
        }
        if (pending.isEmpty()) return
        saveLocked()
        val script = FramePacerLogic.buildGuardedReniceScript(reniceOps)
        val res = if (script.isNotEmpty()) {
            try { shell.exec(script) } catch (_: Throwable) { null }
        } else null
        val ok = FramePacerLogic.parseGuardedReniceOk(res?.stdout.orEmpty())
        var changed = false
        for (i in pending.indices) {
            val rec = pending[i]
            if (rec.tid in ok) {
                // Keep record; expected value matches applied.
            } else if (res != null) {
                // Command ran and this thread was not confirmed: drop optimistic record and ownership.
                saved.remove(rec.tid)
                lastActiveAtMs.remove(rec.tid)
                FramePacerOwnership.releasePriority(rec.tid)
                changed = true
            }
        }
        if (changed) saveLocked()
    }

    private suspend fun execHelperApplyLocked(ops: List<String>): com.example.root.ShellResult? {
        if (ops.isEmpty()) return null
        val b = ensureBootIdLocked()
        val cmd = helperCmd("apply", b) + " " + ops.joinToString(" ") { quote(it) }
        return try {
            shell.exec(cmd)
        } catch (_: Throwable) {
            null
        }
    }

    private data class ApplyOutput(
        val kind: Char,
        val nice: Int = 0,
        val umin: Int = 0,
        val umax: Int = 1024,
        val mask: Long = 0L,
        val errs: String = "",
        val skips: String = ""
    )

    private data class ParsedApply(
        val byIndex: Map<Int, ApplyOutput>,
        val bootMismatch: Boolean
    )

    private fun parseApplyOutput(stdout: String): ParsedApply {
        val map = HashMap<Int, ApplyOutput>()
        var bootMismatch = false
        for (raw in stdout.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("BOOT|mismatch")) {
                bootMismatch = true
                continue
            }
            if (line.startsWith("O|")) {
                val p = line.split('|', limit = 10)
                if (p.size < 7) continue
                val idx = p.getOrNull(1)?.toIntOrNull() ?: continue
                val kind = p.getOrNull(2)?.firstOrNull() ?: continue
                val nice = p.getOrNull(3)?.toIntOrNull() ?: 0
                val umin = p.getOrNull(4)?.toIntOrNull() ?: 0
                val umax = p.getOrNull(5)?.toIntOrNull() ?: 1024
                val mask = FramePacerLogic.parseMaskHex(p.getOrNull(6).orEmpty()) ?: 0L
                val errs = p.getOrNull(7).orEmpty()
                val skips = p.getOrNull(8).orEmpty()
                map[idx] = ApplyOutput(kind, nice, umin, umax, mask, errs, skips)
            } else if (line.startsWith("X|")) {
                val p = line.split('|', limit = 3)
                val idx = p.getOrNull(1)?.toIntOrNull() ?: continue
                if (!map.containsKey(idx)) map[idx] = ApplyOutput('X')
            }
        }
        return ParsedApply(map, bootMismatch)
    }

    private suspend fun restoreRecordsLocked(records: List<FramePacerLogic.SavedThread>, reason: String) {
        if (records.isEmpty()) return
        val currentRecords = records.filter { saved.containsKey(it.tid) }
        if (currentRecords.isEmpty()) return
        val boot = ensureBootIdLocked()
        val helperOk = helperState == 1
        if (boot.isNotBlank() && currentRecords.any { it.bootId != boot }) {
            val stale = currentRecords.filter { it.bootId != boot }
            for (r in stale) {
                saved.remove(r.tid)
                lastActiveAtMs.remove(r.tid)
                FramePacerOwnership.releasePriority(r.tid)
            }
            saveLocked()
            log(LogLevel.INFO, FramePacerLogic.TAG, "$reason: dropped ${stale.size} record(s) from another boot.")
            return
        }
        if (helperOk) {
            val ops = currentRecords.mapIndexed { i, r ->
                // If another controller now owns this thread's or process's affinity, tell the helper
                // to leave the mask alone (flag 1) instead of restoring FramePacer's old mask over it.
                val noAffinity = if (FramePacerOwnership.isAffinityOwnedByOther(r.pid, r.tid)) "1" else "0"
                "R|${r.pid}|${r.tid}|${r.starttime}|${FramePacerLogic.commToHex(r.comm)}|" +
                    "${r.origNice}|${r.origUmin}|${FramePacerLogic.formatMaskHex(r.origMask)}|" +
                    "${r.appliedNice}|${r.appliedUmin}|${FramePacerLogic.formatMaskHex(r.appliedMask)}|$noAffinity"
            }
            val res = execHelperApplyLocked(ops)
            val parsed = parseApplyOutput(res?.stdout.orEmpty())
            if (parsed.bootMismatch) {
                for (r in currentRecords) {
                    saved.remove(r.tid)
                    lastActiveAtMs.remove(r.tid)
                    FramePacerOwnership.releasePriority(r.tid)
                }
                saveLocked()
                log(LogLevel.WARN, FramePacerLogic.TAG, "$reason: boot ID mismatch while restoring; records dropped.")
                return
            }
            var changed = false
            var restoredCount = 0
            var externalSkips = 0
            for ((i, r) in currentRecords.withIndex()) {
                val out = parsed.byIndex[i]
                if (out == null) {
                    log(LogLevel.WARN, FramePacerLogic.TAG, "$reason: no restore reply for ${r.comm}#${r.tid}; kept for retry.")
                    continue
                }
                if (out.kind == 'X') {
                    saved.remove(r.tid)
                    lastActiveAtMs.remove(r.tid)
                    FramePacerOwnership.releasePriority(r.tid)
                    cooldownUntil[r.tid] = System.currentTimeMillis() + FramePacerLogic.DEFAULT_COOLDOWN_MS
                    changed = true
                    continue
                }
                if (out.kind != 'O') continue
                if (out.skips.isNotBlank()) {
                    externalSkips++
                    saved.remove(r.tid)
                    lastActiveAtMs.remove(r.tid)
                    FramePacerOwnership.releasePriority(r.tid)
                    changed = true
                } else if (out.errs.isNotBlank()) {
                    log(LogLevel.WARN, FramePacerLogic.TAG, "$reason: restore of ${r.comm}#${r.tid} failed (${out.errs}); kept for retry.")
                } else {
                    saved.remove(r.tid)
                    lastActiveAtMs.remove(r.tid)
                    FramePacerOwnership.releasePriority(r.tid)
                    cooldownUntil[r.tid] = System.currentTimeMillis() + FramePacerLogic.DEFAULT_COOLDOWN_MS
                    changed = true
                    restoredCount++
                }
            }
            if (changed) saveLocked()
            if (restoredCount > 0) {
                lastAction = "Restored $restoredCount thread(s) ($reason)"
                lastEventAtMs = System.currentTimeMillis()
                log(LogLevel.INFO, FramePacerLogic.TAG, "Restored $restoredCount thread(s) ($reason).")
            }
            if (externalSkips > 0) {
                log(LogLevel.WARN, FramePacerLogic.TAG, "$reason: skipped $externalSkips thread(s) changed by another controller/user.")
            }
        } else {
            restoreFallbackLocked(currentRecords, reason)
        }
    }

    private suspend fun restoreFallbackLocked(records: List<FramePacerLogic.SavedThread>, reason: String) {
        // Nice-only fallback: read current nice via shell scan, then renice back by delta.
        val scanScript = ForegroundPriorityLogic.buildThreadScanScript(records.map { it.pid }.toSet()) ?: return
        val res = try { shell.exec(scanScript) } catch (_: Throwable) { null }
        if (res == null) return
        val parsed = parseFallbackThreads(res.stdout)
        val byTid = parsed.threads.associateBy { it.tid }
        val reniceOps = ArrayList<FramePacerLogic.GuardedRenice>()
        val pendingRecords = ArrayList<FramePacerLogic.SavedThread>()
        var changed = false
        for (r in records) {
            val cur = byTid[r.tid]
            if (cur == null || cur.pid != r.pid || cur.starttime != r.starttime || cur.comm != r.comm) {
                saved.remove(r.tid)
                lastActiveAtMs.remove(r.tid)
                FramePacerOwnership.releasePriority(r.tid)
                changed = true
                continue
            }
            when {
                cur.nice == r.origNice -> {
                    saved.remove(r.tid)
                    lastActiveAtMs.remove(r.tid)
                    FramePacerOwnership.releasePriority(r.tid)
                    cooldownUntil[r.tid] = System.currentTimeMillis() + FramePacerLogic.DEFAULT_COOLDOWN_MS
                    changed = true
                }
                cur.nice != r.appliedNice -> {
                    log(LogLevel.WARN, FramePacerLogic.TAG, "$reason: ${r.comm}#${r.tid} nice changed externally (${cur.nice}); skipped.")
                    saved.remove(r.tid)
                    lastActiveAtMs.remove(r.tid)
                    FramePacerOwnership.releasePriority(r.tid)
                    changed = true
                }
                else -> {
                    reniceOps.add(FramePacerLogic.GuardedRenice(r.tid, cur.nice, r.starttime, r.origNice - cur.nice))
                    pendingRecords.add(r)
                }
            }
        }
        if (reniceOps.isNotEmpty()) {
            val script = FramePacerLogic.buildGuardedReniceScript(reniceOps)
            val exec = if (script.isNotEmpty()) {
                try { shell.exec(script) } catch (_: Throwable) { null }
            } else null
            val ok = FramePacerLogic.parseGuardedReniceOk(exec?.stdout.orEmpty())
            for (r in pendingRecords) {
                if (r.tid in ok) {
                    saved.remove(r.tid)
                    lastActiveAtMs.remove(r.tid)
                    FramePacerOwnership.releasePriority(r.tid)
                    cooldownUntil[r.tid] = System.currentTimeMillis() + FramePacerLogic.DEFAULT_COOLDOWN_MS
                    changed = true
                }
            }
            if (ok.isNotEmpty()) {
                lastAction = "Restored ${ok.size} thread(s) ($reason)"
                lastEventAtMs = System.currentTimeMillis()
                log(LogLevel.INFO, FramePacerLogic.TAG, "Restored ${ok.size} thread(s) ($reason, nice only).")
            }
        }
        if (changed) saveLocked()
    }

    private suspend fun restoreAllLocked(reason: String) {
        if (saved.isEmpty()) return
        val all = saved.values.toList()
        restoreRecordsLocked(all, reason)
        // Keep lastActiveAtMs for any record kept for retry; cooldowns stay to avoid instant re-boost loops.
        previousScan = emptyMap()
        duty = FramePacerLogic.DutyWindow()
    }

    /** Restores every saved original nice / uclamp.min / affinity mask and releases ownership. */
    suspend fun restoreAll(reason: String = "restore all") = mutex.withLock {
        ensureBootIdLocked().let { }
        ensureHelperLocked()
        loadLocked()
        restoreAllLocked(reason)
        publishStatusLocked(lastCfgForStatus)
    }

    /** Startup recovery after a crash or process kill while the same boot is still running. */
    suspend fun recoverOnStartup() = mutex.withLock {
        val boot = ensureBootIdLocked()
        ensureHelperLocked()
        loadLocked()
        if (boot.isNotBlank()) {
            val stale = saved.values.filter { it.bootId != boot }
            if (stale.isNotEmpty()) {
                for (r in stale) {
                    saved.remove(r.tid)
                    lastActiveAtMs.remove(r.tid)
                    FramePacerOwnership.releasePriority(r.tid)
                }
                saveLocked()
                log(LogLevel.INFO, FramePacerLogic.TAG, "Startup recovery dropped ${stale.size} record(s) from another boot.")
            }
        }
        if (saved.isNotEmpty()) {
            log(LogLevel.WARN, FramePacerLogic.TAG, "Startup recovery found ${saved.size} thread(s) from a previous session; restoring.")
            restoreAllLocked("startup recovery")
        }
        publishStatusLocked(lastCfgForStatus)
    }

    /** Called from app-side events (screen off, stop, config toggle) to restore immediately. */
    suspend fun onDisabled(reason: String) = mutex.withLock {
        ensureBootIdLocked()
        ensureHelperLocked()
        loadLocked()
        restoreAllLocked(reason)
        publishStatusLocked(lastCfgForStatus)
    }

    /**
     * Best-effort blocking restore used from the uncaught-exception hook. Only the helper path can run here
     * synchronously; the nice-only fallback is recovered on the next start while the boot ID still matches.
     */
    fun restoreBlockingOnCrash() {
        if (helperState != 1 || saved.isEmpty()) return
        try {
            val records = saved.values.toList()
            if (records.isEmpty()) return
            val ops = records.map { r ->
                val noAffinity = if (FramePacerOwnership.isAffinityOwnedByOther(r.pid, r.tid)) "1" else "0"
                "R|${r.pid}|${r.tid}|${r.starttime}|${FramePacerLogic.commToHex(r.comm)}|" +
                    "${r.origNice}|${r.origUmin}|${FramePacerLogic.formatMaskHex(r.origMask)}|" +
                    "${r.appliedNice}|${r.appliedUmin}|${FramePacerLogic.formatMaskHex(r.appliedMask)}|$noAffinity"
            }
            val boot = bootId
            if (boot.isBlank()) return
            val cmd = helperCmd("apply", boot) + " " + ops.joinToString(" ") { quote(it) }
            RootOneShot.run(cmd, 2_500L)
        } catch (_: Throwable) {
        }
    }

    private data class ScanResult(
        val roles: Map<Int, FramePacerLogic.PidRole>,
        val threads: List<FramePacerLogic.RawThread>,
        val composerOk: Boolean
    )

    private suspend fun scanWithHelperLocked(nowMs: Long, cfg: GovernorConfig, fgPkg: String): ScanResult {
        val launcher = resolveLauncherLocked(nowMs)
        resolveImeLocked(nowMs)
        val args = ArrayList<String>()
        args.add("find")
        args.add(fgPkg)
        args.add(launcher?.packageName.orEmpty())
        args.add(imePackage)
        val findCmd = (listOf(FramePacerLogic.HELPER_PATH) + args).joinToString(" ") { quote(it) }
        val findRes = try { shell.exec(findCmd) } catch (_: Throwable) { null }
        val roles = LinkedHashMap<Int, FramePacerLogic.PidRole>()
        var composerOk = false
        for (raw in findRes?.stdout?.lineSequence().orEmpty()) {
            val line = raw.trim()
            if (!line.startsWith("R|")) continue
            val p = line.split('|', limit = 4)
            if (p.size < 4) continue
            val pid = p[2].toIntOrNull() ?: continue
            if (pid <= 0 || pid == ownPid) continue
            val tag = p[1]
            val name = FramePacerLogic.hexToComm(p[3]).orEmpty().lowercase(Locale.US)
            val role = when (tag) {
                "F" -> FramePacerLogic.PidRole.FG
                "L" -> FramePacerLogic.PidRole.LAUNCHER
                "I" -> FramePacerLogic.PidRole.IME
                "U" -> FramePacerLogic.PidRole.SYSTEMUI
                "S" -> FramePacerLogic.PidRole.SYSTEM_SERVER
                "SF" -> FramePacerLogic.PidRole.SURFACE_FLINGER
                "C" -> {
                    // Strict Composer service name check shared with ForegroundPriority.
                    if (ForegroundPriorityLogic.isHwcProcessName(p[3].let { FramePacerLogic.hexToComm(it).orEmpty() })) {
                        composerOk = true
                        FramePacerLogic.PidRole.COMPOSER
                    } else null
                }
                else -> null
            } ?: continue
            if (pid !in roles) roles[pid] = role
        }
        // Include saved pids in the scan so held threads are observed and gone TIDs are detected.
        for (r in saved.values) if (r.pid > 0 && r.pid != ownPid) {
            if (r.pid !in roles) roles[r.pid] = roleByPid[r.pid] ?: FramePacerLogic.PidRole.FG
        }
        if (roles.isEmpty()) return ScanResult(emptyMap(), emptyList(), composerOk)
        val pids = roles.keys.take(24)
        val scanCmd = (listOf(FramePacerLogic.HELPER_PATH, "scan") + pids.map { it.toString() }).joinToString(" ") { quote(it) }
        val scanRes = try { shell.exec(scanCmd) } catch (_: Throwable) { null }
        val threads = ArrayList<FramePacerLogic.RawThread>()
        for (raw in scanRes?.stdout?.lineSequence().orEmpty()) {
            val line = raw.trim()
            if (!line.startsWith("T|")) continue
            val p = line.split('|')
            if (p.size < 14) continue
            val pid = p[1].toIntOrNull() ?: continue
            val tid = p[2].toIntOrNull() ?: continue
            val comm = FramePacerLogic.hexToComm(p[3]) ?: continue
            val start = p[4].toLongOrNull() ?: continue
            val nice = p[5].toIntOrNull() ?: continue
            val state = p[6].firstOrNull() ?: continue
            val policy = p[7].toIntOrNull() ?: 0
            val umin = p[8].toIntOrNull() ?: 0
            val umax = p[9].toIntOrNull() ?: 1024
            val mask = FramePacerLogic.parseMaskHex(p[10]) ?: 0L
            val cpuMs = p[11].toLongOrNull() ?: 0L
            val waitUs = p[12].toLongOrNull() ?: 0L
            val lastCpu = p[13].toIntOrNull() ?: -1
            threads.add(
                FramePacerLogic.RawThread(
                    pid = pid, tid = tid, comm = comm, starttime = start, nice = nice, state = state,
                    policy = policy, uclampMin = umin, uclampMax = umax, affinityMask = mask,
                    cpuMs = cpuMs, waitUs = waitUs, lastCpu = lastCpu
                )
            )
        }
        return ScanResult(roles.filterKeys { it in pids }, threads, composerOk)
    }

    private suspend fun scanWithShellLocked(nowMs: Long, cfg: GovernorConfig, fgPkg: String): ScanResult {
        // Nice-only fallback: resolve foreground/launcher PIDs through one shell scan.
        val launcher = resolveLauncherLocked(nowMs)
        val fg = fgPkg.takeIf { safeToken(it) }
        val lp = launcher?.processName?.takeIf { safeToken(it) }
        val lpkg = launcher?.packageName?.takeIf { safeToken(it) }
        if (fg == null && lp == null && lpkg == null) return ScanResult(emptyMap(), emptyList(), false)
        val lookup = ForegroundPriorityLogic.buildPidLookupScript(fg, lp, includeHwc = false, launcherPackage = lpkg)
        val roles = LinkedHashMap<Int, FramePacerLogic.PidRole>()
        if (lookup != null) {
            val res = try { shell.exec(lookup) } catch (_: Throwable) { null }
            val parsed = ForegroundPriorityLogic.parsePidLookup(res?.stdout.orEmpty())
            for (pid in parsed.first) if (pid > 0 && pid != ownPid) roles[pid] = FramePacerLogic.PidRole.FG
            for (pid in parsed.second) if (pid > 0 && pid != ownPid) {
                if (pid !in roles) roles[pid] = FramePacerLogic.PidRole.LAUNCHER
            }
        }
        for (r in saved.values) if (r.pid > 0 && r.pid != ownPid) {
            if (r.pid !in roles) roles[r.pid] = roleByPid[r.pid] ?: FramePacerLogic.PidRole.FG
        }
        if (roles.isEmpty()) return ScanResult(emptyMap(), emptyList(), false)
        val pids = roles.keys.take(16)
        val script = ForegroundPriorityLogic.buildThreadScanScript(pids.toSet()) ?: return ScanResult(emptyMap(), emptyList(), false)
        val res = try { shell.exec(script) } catch (_: Throwable) { null }
        val parsed = parseFallbackThreads(res?.stdout.orEmpty())
        return ScanResult(roles, parsed.threads, false)
    }

    private data class FallbackScan(val threads: List<FramePacerLogic.RawThread>)

    private fun parseFallbackThreads(stdout: String): FallbackScan {
        val out = ArrayList<FramePacerLogic.RawThread>()
        for (raw in stdout.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("T|")) continue
            val p = line.split('|', limit = 4)
            if (p.size < 4) continue
            val pid = p[1].toIntOrNull() ?: continue
            val tid = p[2].toIntOrNull() ?: continue
            val st = FramePacerLogic.parseProcStatLine(p[3]) ?: continue
            out.add(
                FramePacerLogic.RawThread(
                    pid = pid, tid = tid, comm = st.comm, starttime = st.starttime, nice = st.nice,
                    state = st.state, policy = st.policy, uclampMin = 0, uclampMax = 1024,
                    affinityMask = 0L, cpuMs = 0L, waitUs = 0L, lastCpu = st.lastCpu
                )
            )
        }
        return FallbackScan(out)
    }

    private fun publishStatusLocked(cfg: GovernorConfig?) {
        val preferred = try { preferredCoresProvider().filter { it in 0..7 }.toSet() } catch (_: Throwable) { emptySet() }
        val names = saved.values.map { "${it.comm}#${it.tid}" }.take(8)
        _status.value = FramePacerStatus(
            enabled = cfg?.framePacerEnabled == true,
            helperAvailable = helperState == 1,
            helperMode = when (helperState) {
                1 -> "root helper (nice + uclamp + affinity)"
                -1 -> "nice-only shell fallback"
                else -> "not checked"
            },
            activeThreads = saved.size,
            activeNames = names,
            lastAction = lastAction,
            lastDiagnosis = lastDiagnosis,
            lastCause = lastCause,
            lastEventAtMs = lastEventAtMs,
            effectiveUclamp = helperState == 1 && cfg?.framePacerUclamp == true,
            effectiveAffinity = helperState == 1 && cfg?.framePacerAffinity == true,
            preferredCores = preferred,
            fallbackReason = helperFallbackReason
        )
    }
}
