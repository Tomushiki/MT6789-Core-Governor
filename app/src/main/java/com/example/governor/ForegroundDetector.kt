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

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.example.root.RootShell
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val DUMPSYS_FOCUS_PKG_REGEX = Regex("""([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)/""")

class ForegroundDetector(
    private val context: Context,
    private val rootShell: RootShell,
    /** v9.3.1: wall-clock time of the last touch (0 = none), used for the 250 ms usage gap. */
    private val touchTimeProvider: () -> Long = { 0L }
) {
    private val detectLock = Mutex()
    @Volatile private var lastKnownPackage: String = ""
    @Volatile private var lastRootFallbackCheckMs: Long = 0L
    @Volatile private var lastUsageQueryEndMs: Long = 0L
    @Volatile private var lastForegroundChangeMs: Long = 0L
    @Volatile private var screenInteractive: Boolean = true

    private companion object {
        const val USAGE_QUERY_STEADY_GAP_MS = 1_000L
        const val USAGE_QUERY_BURST_GAP_MS = 500L
        const val CHANGE_BURST_WINDOW_MS = 5_000L
        const val ROOT_FALLBACK_BURST_MS = 500L
        const val ROOT_FALLBACK_STEADY_MS = 1_500L
    }
    @Volatile private var cachedUsagePermission: Boolean? = null
    @Volatile private var lastUsagePermissionCheckRt: Long = 0L

    /** v6.1.8: stop foreground probes entirely while the screen is off; reset throttles on wake. */
    fun setScreenInteractive(on: Boolean) {
        if (on == screenInteractive) return
        screenInteractive = on
        if (on) {
            lastRootFallbackCheckMs = 0L
            lastUsageQueryEndMs = 0L
            lastForegroundChangeMs = System.currentTimeMillis()
        }
    }

    fun hasUsageStatsPermission(forceRefresh: Boolean = false): Boolean {
        val nowRt = SystemClock.elapsedRealtime()
        val cached = cachedUsagePermission
        if (!forceRefresh && cached != null && nowRt - lastUsagePermissionCheckRt < 5_000L) {
            return cached
        }
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        val granted = mode == AppOpsManager.MODE_ALLOWED
        cachedUsagePermission = granted
        lastUsagePermissionCheckRt = nowRt
        return granted
    }

    suspend fun detectForegroundPackage(nowMs: Long): String = detectLock.withLock {
        if (!screenInteractive) return@withLock lastKnownPackage
        val usagePermitted = hasUsageStatsPermission()
        val burst = lastKnownPackage.isBlank() || (lastForegroundChangeMs > 0L &&
            nowMs >= lastForegroundChangeMs && nowMs - lastForegroundChangeMs < CHANGE_BURST_WINDOW_MS)
        val usageGapMs = ForegroundQueryPolicy.usageGapMs(nowMs, burst, touchTimeProvider())
        // v5.0.2: a usage-stats query is a binder call; faster control ticks reuse the last answer.
        if (usagePermitted && lastKnownPackage.isNotBlank() &&
            lastUsageQueryEndMs > 0L && nowMs >= lastUsageQueryEndMs && nowMs - lastUsageQueryEndMs < usageGapMs
        ) {
            return@withLock lastKnownPackage
        }
        if (usagePermitted) {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            if (usm != null) {
                val queryStartMs = if (lastUsageQueryEndMs > 0L) {
                    maxOf(lastUsageQueryEndMs - 1_000L, nowMs - 8_000L)
                } else {
                    nowMs - 8_000L
                }
                try {
                    val events = usm.queryEvents(queryStartMs, nowMs)
                    lastUsageQueryEndMs = nowMs
                    val event = UsageEvents.Event()
                    var latestPkg = ""
                    var latestTime = 0L
                    while (events.hasNextEvent()) {
                        events.getNextEvent(event)
                        @Suppress("DEPRECATION")
                        val isForegroundEvent = event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                            event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                        if (isForegroundEvent && event.timeStamp >= latestTime) {
                            latestTime = event.timeStamp
                            latestPkg = event.packageName.orEmpty()
                        }
                    }
                    if (latestPkg.isNotBlank()) {
                        if (latestPkg != lastKnownPackage) {
                            lastKnownPackage = latestPkg
                            lastForegroundChangeMs = nowMs
                        }
                        return@withLock lastKnownPackage
                    }
                    // With Usage Access a quiet window is normal (the foreground app did not change).
                    // Keep the cached package instead of falling back to dumpsys every tick.
                    if (lastKnownPackage.isNotBlank()) return@withLock lastKnownPackage
                } catch (_: Throwable) {
                    lastUsageQueryEndMs = nowMs
                }
            }
        }

        val fallbackIntervalMs = if (burst) ROOT_FALLBACK_BURST_MS else ROOT_FALLBACK_STEADY_MS
        // Root shell fallback (throttled so dumpsys doesn't add overhead)
        if (nowMs - lastRootFallbackCheckMs >= fallbackIntervalMs && rootShell.isRootAvailable) {
            lastRootFallbackCheckMs = nowMs
            val res = rootShell.exec(
                "dumpsys window displays 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | tail -n 2"
            )
            if (res.isSuccess && res.stdout.isNotBlank()) {
                val match = DUMPSYS_FOCUS_PKG_REGEX.find(res.stdout)
                val pkg = match?.groupValues?.getOrNull(1)
                if (!pkg.isNullOrBlank()) {
                    if (pkg != lastKnownPackage) {
                        lastKnownPackage = pkg
                        lastForegroundChangeMs = nowMs
                    }
                }
            }
        }
        lastKnownPackage
    }
}
