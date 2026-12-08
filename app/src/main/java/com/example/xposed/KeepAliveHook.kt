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

package com.example.xposed

import com.example.governor.KeepAliveLogic
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * v5.2.1: LSPosed module that keeps the apps chosen in CoreGovernor (App Control priority apps) away from Android's
 * low-memory killing. Scope: "System Framework" only. It runs inside system_server and does two things, only for
 * the listed apps (every other app takes the first early return and is untouched):
 *  1. ProcessList.writeLmkd: every packet to lmkd (single and Android 14+ batch) is rewritten so the rank is never
 *     higher than the wanted one (-800 Favorite, -400 Preferred). Falls back to setOomAdj if writeLmkd is missing.
 *  2. ProcessRecord.killLocked: the system's "cached #" / "empty #" housekeeping kills are skipped.
 *
 * Safety: every hook body is wrapped in try/catch, a missing method only logs, an empty list means the hook does
 * nothing, and creating /data/system/coregovernor_keep.off switches it off at once (no reboot needed).
 */
class KeepAliveHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "android" || !lpparam.isFirstApplication) return
        try {
            install(lpparam.classLoader)
        } catch (t: Throwable) {
            log("install failed: $t")
        }
    }

    private fun install(cl: ClassLoader) {
        var n = 0
        var path = "none"
        try {
            val list = XposedHelpers.findClass("com.android.server.am.ProcessList", cl)
            // Primary: ProcessList.writeLmkd(ByteBuffer, ByteBuffer) sees every packet to lmkd on Android 10-16: the
            // single-process packet (setOomAdj) and the batch packet of Android 14+ (batchSetOomAdj).
            val w = XposedBridge.hookAllMethods(list, "writeLmkd", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        if (!Watcher.active || param.args.isEmpty()) return
                        val buf = param.args[0] as? java.nio.ByteBuffer ?: return
                        val c = KeepAliveLogic.clampPacket(buf) { uid -> Watcher.adjForUid(uid) }
                        if (c > 0) Watcher.clamped.addAndGet(c)
                    } catch (_: Throwable) {
                    }
                }
            }).size
            n += w
            if (w > 0) {
                path = "writeLmkd"
            } else {
                // Fallback for a ROM that renamed writeLmkd: single-process path only (the batch path is missed).
                n += XposedBridge.hookAllMethods(list, "setOomAdj", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            if (!Watcher.active || param.args.size < 3) return
                            val uid = param.args[1] as? Int ?: return
                            val requested = param.args[2] as? Int ?: return
                            val wanted = Watcher.adjForUid(uid) ?: return
                            val next = KeepAliveLogic.clampAdj(requested, wanted)
                            if (next != requested) {
                                param.args[2] = next
                                Watcher.clamped.incrementAndGet()
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }).size
                if (n > 0) path = "setOomAdj (fallback)"
            }
        } catch (t: Throwable) {
            log("ProcessList not hooked: $t")
        }
        Watcher.path = path
        try {
            val rec = XposedHelpers.findClass("com.android.server.am.ProcessRecord", cl)
            n += XposedBridge.hookAllMethods(rec, "killLocked", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        if (!Watcher.active || param.args.isEmpty()) return
                        val reason = param.args[0] as? String ?: return
                        // Overloads: (reason, code, noisy) / (reason, code, sub, noisy) / (reason, desc, code, sub, noisy, async).
                        val ints = param.args.filterIsInstance<Int>()
                        val sub = ints.getOrNull(1) ?: -1
                        if (!KeepAliveLogic.isBlockedKillReason(reason) && !KeepAliveLogic.isBlockedSubReason(sub)) return
                        val uid = uidOf(param.thisObject) ?: return
                        if (Watcher.adjForUid(uid) == null) return
                        param.result = null
                        Watcher.blocked.incrementAndGet()
                    } catch (_: Throwable) {
                    }
                }
            }).size
        } catch (t: Throwable) {
            log("ProcessRecord.killLocked not hooked: $t")
        }
        // v5.2.6: the system compacts frozen/cached apps (their memory is pushed to ZRAM, so Thanos suddenly shows
        // ~30 MB for a game that is still alive and the game then reloads). Skip that for the listed apps only.
        try {
            val co = XposedHelpers.findClass("com.android.server.am.CachedAppOptimizer", cl)
            n += XposedBridge.hookAllMethods(co, "compactApp", compactHook).size
            for (name in listOf("compactAppSome", "compactAppFull", "compactAppPersistent", "compactAppBfgs", "compactNative")) {
                n += XposedBridge.hookAllMethods(co, name, compactHook).size
            }
        } catch (t: Throwable) {
            log("CachedAppOptimizer not hooked: $t")
        }
        log("installed, $n hooks")
        Watcher.start(cl)
    }

    private val compactHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            try {
                if (!Watcher.active) return
                val proc = param.args.firstOrNull { it != null && it.javaClass.name.endsWith("ProcessRecord") } ?: return
                val uid = uidOf(proc) ?: return
                if (Watcher.adjForUid(uid) == null) return
                val rt = (param.method as? java.lang.reflect.Method)?.returnType
                param.result = when (rt) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
                Watcher.noCompact.incrementAndGet()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Background thread: re-reads the list when the file changes and turns package names into app ids (done here,
     * never inside a hook, because the hooks run while the system holds its activity-manager lock).
     */
    private object Watcher {
        @Volatile var active = false
        @Volatile private var byAppId: Map<Int, Int> = emptyMap()
        @Volatile var path = "none"
        val clamped = AtomicInteger()
        val blocked = AtomicInteger()
        val noCompact = AtomicInteger()
        private var started = false
        private var lastMod = -1L
        private var lastResolveMs = 0L
        private var lastWanted: Map<String, Int> = emptyMap()
        private var lastStatus = ""

        fun adjForUid(uid: Int): Int? = byAppId[uid % 100000]

        @Synchronized
        fun start(cl: ClassLoader) {
            if (started) return
            started = true
            Thread({
                while (true) {
                    try { tick(cl) } catch (_: Throwable) {}
                    try { Thread.sleep(2000L) } catch (_: InterruptedException) { return@Thread }
                }
            }, "CoreGovernorKeepAlive").apply { isDaemon = true; start() }
        }

        private fun tick(cl: ClassLoader) {
            if (File(KeepAliveLogic.OFF_PATH).exists()) {
                active = false
                byAppId = emptyMap()
                writeStatus("off (switch file present)")
                return
            }
            val f = File(KeepAliveLogic.CONF_PATH)
            val mod = if (f.exists()) f.lastModified() else 0L
            val now = System.currentTimeMillis()
            val changed = mod != lastMod
            if (changed) {
                lastMod = mod
                lastWanted = if (mod == 0L) emptyMap() else KeepAliveLogic.parse(f.readText())
            }
            // Re-resolve now and then too: an app installed after the list was written gets its id this way.
            if (changed || now - lastResolveMs > 30_000L) {
                lastResolveMs = now
                val resolved = HashMap<Int, Int>()
                val pm = packageManager(cl)
                for ((pkg, adj) in lastWanted) {
                    val uid = try { pm?.let { uidOf(it, pkg) } } catch (_: Throwable) { null } ?: continue
                    resolved[uid % 100000] = adj
                }
                byAppId = resolved
                active = resolved.isNotEmpty()
            }
            writeStatus(
                if (active) "on, path=$path, apps=${byAppId.size} clamped=${clamped.get()} blocked=${blocked.get()} nocompact=${noCompact.get()}"
                else "idle, path=$path (list empty or apps not installed)"
            )
        }

        private fun packageManager(cl: ClassLoader): Any? = try {
            val at = XposedHelpers.findClass("android.app.ActivityThread", cl)
            val thread = XposedHelpers.callStaticMethod(at, "currentActivityThread")
            val ctx = XposedHelpers.callMethod(thread, "getSystemContext")
            XposedHelpers.callMethod(ctx, "getPackageManager")
        } catch (_: Throwable) {
            null
        }

        private fun uidOf(pm: Any, pkg: String): Int? = try {
            XposedHelpers.callMethod(pm, "getPackageUid", pkg, 0) as? Int
        } catch (_: Throwable) {
            null
        }

        private fun writeStatus(text: String) {
            if (text == lastStatus) return
            lastStatus = text
            try {
                val f = File(KeepAliveLogic.STATUS_PATH)
                f.writeText("v5.2.6 $text\n")
                f.setReadable(true, false)
            } catch (_: Throwable) {
            }
        }
    }

    private fun uidOf(proc: Any): Int? = try {
        XposedHelpers.getIntField(proc, "uid")
    } catch (_: Throwable) {
        try {
            val info = XposedHelpers.getObjectField(proc, "info")
            XposedHelpers.getIntField(info, "uid")
        } catch (_: Throwable) {
            null
        }
    }

    private fun log(msg: String) {
        try { XposedBridge.log("CoreGovernor keep-alive: $msg") } catch (_: Throwable) {}
    }
}
