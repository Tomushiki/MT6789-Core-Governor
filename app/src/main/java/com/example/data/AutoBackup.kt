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

package com.example.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.example.root.RootShell
import com.example.service.AutosaveReceiver
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * v7.5.0 autosave: a periodic snapshot of every setting and calibration the app has learned, so a wipe, a bad
 * update or a reinstall can never lose them.
 *
 * What is saved (one small zip):
 *  - the app's own data files (config, presets, power model, battery model/history/wear, app profiles, rating,
 *    Stutter Hunter baseline, App Control lists, appearance image, ...), see [shouldBackupFile];
 *  - the user-facing SharedPreferences (appearance, language, memory setup, lmkd tuning, sensor pin, HUD colour,
 *    battery truth profile, ...), see [PREF_ALLOWLIST].
 * Runtime-only state (boot guard counters, frozen-app state, pending game-extras restore, saved nice values) is
 * deliberately left out so a restore can never bring back stale "something is half-applied" state.
 *
 * Where it goes: always `filesDir/autosave/`, and when root is available also a copy in
 * `/sdcard/CoreGovernor/autosave/`, which survives an uninstall or "clear data".
 *
 * Restore is staged and applied at the next app start (see [applyPendingRestore]) so the running governor cannot
 * overwrite the restored files from memory.
 */
object AutoBackup {
    private const val TAG = "AutoBackup"

    const val DEFAULT_INTERVAL_HOURS = 12

    /** Intervals offered in the UI (hours). */
    val INTERVAL_CHOICES_HOURS: IntArray = intArrayOf(1, 2, 3, 6, 12, 24, 48, 72, 168)

    /** How many autosave/manual snapshots are kept (oldest are removed). */
    const val KEEP = 10
    private const val KEEP_PRE_RESTORE = 3

    const val EXTERNAL_DIR = "/sdcard/CoreGovernor/autosave"
    private const val INTERNAL_DIR_NAME = "autosave"
    private const val PENDING_NAME = "pending_restore.zip"
    private const val NAME_PREFIX = "CoreGovernor-"
    private const val FORMAT = 1
    private const val MAX_FILE_BYTES = 24L * 1024 * 1024
    private const val MIRROR_TIMEOUT_MS = 8_000L

    private const val PREFS = "coregovernor_autosave"
    private const val K_ENABLED = "enabled"
    private const val K_HOURS = "interval_hours"
    private const val K_LAST_MS = "last_run_ms"
    private const val K_LAST_OK = "last_ok"
    private const val K_LAST_NOTE = "last_note"
    private const val K_LAST_MIRROR = "last_mirror"
    private const val K_LAST_HASH = "last_hash"
    private const val K_LAST_FILE = "last_file"

    const val MIRROR_NONE = 0
    const val MIRROR_OK = 1
    const val MIRROR_FAILED = 2
    const val MIRROR_NO_ROOT = 3

    /** Preference files that are saved. A non-null set limits the save to those keys. */
    val PREF_ALLOWLIST: Map<String, Set<String>?> = mapOf(
        "coregovernor_ui" to null,
        "coregovernor_locale" to null,
        "coregovernor_memory" to null,
        "coregovernor_lmkd_tuning" to null,
        "coregovernor_sensor_pin" to null,
        "battery_truth" to null,
        "rating_history" to null,
        "hud_color" to null,
        "hud_touch" to null,
        // v11.2.0: Scheduler card choices. The "apply did not settle" guard flag stays behind.
        "sched_tunables_v1" to setOf("cass", "boost"),
        // v8.4: these two were missing, so VM tunables and Charge sleep guard were never autosaved.
        "vm_tunables_v2" to null,
        "charge_guard" to null,
        "coregovernor_autosave" to setOf("enabled", "interval_hours"),
        "update_checker" to setOf("auto_check", "include_prereleases"),
        "coregovernor_boot" to setOf("restore_last_state"),
        // v9.0.0 FramePacer saved originals (records from another boot are dropped on load).
        "frame_pacer" to null,
        // v9.1.0 Foreground priority saved originals (records from another boot are dropped on load).
        "foreground_priority" to null
    )

    private val DENY_FILE_NAMES = setOf("refresh_original.json")
    private val ALLOWED_EXTENSIONS = setOf("json", "csv", "bak", "jpg", "jpeg", "png", "webp")

    // ---- Pure rules (unit-tested) ----

    /** Whether a top-level file in `filesDir` belongs in a snapshot. */
    fun shouldBackupFile(name: String): Boolean {
        if (name.isEmpty() || name.startsWith(".")) return false
        if (name in DENY_FILE_NAMES) return false
        if (name.endsWith(".tmp")) return false
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in ALLOWED_EXTENSIONS
    }

    fun clampIntervalHours(hours: Int): Int = hours.coerceIn(INTERVAL_CHOICES_HOURS.first(), INTERVAL_CHOICES_HOURS.last())

    /** Snap to the nearest offered choice (used by the slider). */
    fun nearestChoiceIndex(hours: Int): Int {
        var best = 0
        var bestDiff = Int.MAX_VALUE
        for (i in INTERVAL_CHOICES_HOURS.indices) {
            val d = kotlin.math.abs(INTERVAL_CHOICES_HOURS[i] - hours)
            if (d < bestDiff) { best = i; bestDiff = d }
        }
        return best
    }

    /**
     * Delay until the next run. Never sooner than 60 s (no tight loops), never later than one interval
     * (a wrong clock cannot push the next run far away).
     */
    fun nextDelayMs(lastRunMs: Long, nowMs: Long, intervalHours: Int): Long {
        val interval = clampIntervalHours(intervalHours) * 3_600_000L
        if (lastRunMs <= 0L) return 60_000L
        return (lastRunMs + interval - nowMs).coerceIn(60_000L, interval)
    }

    /** `yyyyMMdd-HHmmss` embedded in a backup name, or null. */
    fun timestampOfName(name: String): String? =
        Regex("(\\d{8}-\\d{6})").find(name)?.groupValues?.get(1)

    fun isBackupName(name: String): Boolean = name.startsWith(NAME_PREFIX) && name.endsWith(".zip")

    // ---- Settings ----

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(K_ENABLED, true)

    fun intervalHours(ctx: Context): Int =
        clampIntervalHours(prefs(ctx).getInt(K_HOURS, DEFAULT_INTERVAL_HOURS))

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(K_ENABLED, enabled).apply()
        reschedule(ctx)
    }

    fun setIntervalHours(ctx: Context, hours: Int) {
        prefs(ctx).edit().putInt(K_HOURS, clampIntervalHours(hours)).apply()
        reschedule(ctx)
    }

    data class Status(
        val enabled: Boolean,
        val intervalHours: Int,
        val lastRunMs: Long,
        val lastOk: Boolean,
        val lastNote: String,
        val lastMirror: Int,
        val lastFile: String
    )

    fun status(ctx: Context): Status {
        val p = prefs(ctx)
        return Status(
            enabled = isEnabled(ctx),
            intervalHours = intervalHours(ctx),
            lastRunMs = p.getLong(K_LAST_MS, 0L),
            lastOk = p.getBoolean(K_LAST_OK, true),
            lastNote = p.getString(K_LAST_NOTE, "") ?: "",
            lastMirror = p.getInt(K_LAST_MIRROR, MIRROR_NONE),
            lastFile = p.getString(K_LAST_FILE, "") ?: ""
        )
    }

    // ---- Scheduling ----

    private fun alarmIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx.applicationContext, AutosaveReceiver::class.java).setAction(AutosaveReceiver.ACTION_RUN)
        return PendingIntent.getBroadcast(
            ctx.applicationContext, 7401, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Arms (or cancels) the next autosave. Safe to call any time; one alarm is ever pending. */
    fun reschedule(ctx: Context) {
        try {
            val am = ctx.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = alarmIntent(ctx)
            am.cancel(pi)
            if (!isEnabled(ctx)) return
            val delay = nextDelayMs(prefs(ctx).getLong(K_LAST_MS, 0L), System.currentTimeMillis(), intervalHours(ctx))
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + delay, pi)
        } catch (t: Throwable) {
            Log.w(TAG, "reschedule failed: ${t.message}")
        }
    }

    /** True when enabled and a full interval has passed since the last run. */
    fun isDue(ctx: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isEnabled(ctx)) return false
        val last = prefs(ctx).getLong(K_LAST_MS, 0L)
        if (last <= 0L) return true
        if (last > nowMs) return false
        return nowMs - last >= intervalHours(ctx) * 3_600_000L
    }

    // ---- Settings inside the JSON export (v8.4) ----

    /** Preference files that travel in the JSON export. Learned data about one phone stays out. */
    private val EXPORT_PREFS = PREF_ALLOWLIST.keys - setOf("battery_truth", "rating_history")

    /** Keys that record this phone's original values or live state; importing them elsewhere would be wrong. */
    fun isExportKey(pref: String, key: String): Boolean {
        val only = PREF_ALLOWLIST[pref]
        if (only != null && key !in only) return false
        return when (pref) {
            "vm_tunables_v2" -> !key.startsWith("orig.")
            "coregovernor_lmkd_tuning" -> !key.startsWith("saved_") && !key.startsWith("orig_")
            else -> true
        }
    }

    fun exportSettings(ctx: Context): JSONObject {
        val out = JSONObject()
        for (name in EXPORT_PREFS) {
            val all = prefsToJson(ctx, name, PREF_ALLOWLIST[name])
            val kept = JSONObject()
            all.keys().forEach { k -> if (isExportKey(name, k)) kept.put(k, all.get(k)) }
            if (kept.length() > 0) out.put(name, kept)
        }
        return out
    }

    /** Merges exported settings over the current ones; keys the export does not carry are left alone. */
    fun importSettings(ctx: Context, settings: JSONObject) {
        for (name in EXPORT_PREFS) {
            val obj = settings.optJSONObject(name) ?: continue
            val kept = JSONObject()
            obj.keys().forEach { k -> if (isExportKey(name, k)) kept.put(k, obj.get(k)) }
            try {
                restorePrefs(ctx.applicationContext, name, PREF_ALLOWLIST[name], kept, clear = false)
            } catch (t: Throwable) {
                Log.w(TAG, "import of $name failed: ${t.message}")
            }
        }
        reschedule(ctx)
    }

    // ---- Snapshot ----

    private fun internalDir(ctx: Context): File =
        File(ctx.applicationContext.filesDir, INTERNAL_DIR_NAME).also { it.mkdirs() }

    private fun encodePref(v: Any?): JSONObject? = when (v) {
        is Boolean -> JSONObject().put("t", "b").put("v", v)
        is Int -> JSONObject().put("t", "i").put("v", v)
        is Long -> JSONObject().put("t", "l").put("v", v)
        is Float -> if (v.isNaN() || v.isInfinite()) null else JSONObject().put("t", "f").put("v", v.toDouble())
        is String -> JSONObject().put("t", "s").put("v", v)
        is Set<*> -> {
            val arr = JSONArray()
            v.forEach { if (it is String) arr.put(it) }
            JSONObject().put("t", "set").put("v", arr)
        }
        else -> null
    }

    private fun prefsToJson(ctx: Context, name: String, only: Set<String>?): JSONObject {
        val all = ctx.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE).all
        val out = JSONObject()
        for ((k, v) in all) {
            if (only != null && k !in only) continue
            val enc = encodePref(v) ?: continue
            out.put(k, enc)
        }
        return out
    }

    private class Entry(val name: String, val bytes: ByteArray)

    private fun collectEntries(ctx: Context): List<Entry> {
        val app = ctx.applicationContext
        val list = ArrayList<Entry>()
        val files = app.filesDir.listFiles()?.filter { it.isFile && shouldBackupFile(it.name) }?.sortedBy { it.name }.orEmpty()
        for (f in files) {
            if (f.length() > MAX_FILE_BYTES) continue
            try {
                list.add(Entry("files/" + f.name, f.readBytes()))
            } catch (t: Throwable) {
                Log.w(TAG, "skip ${f.name}: ${t.message}")
            }
        }
        for ((name, only) in PREF_ALLOWLIST.entries.sortedBy { it.key }) {
            val obj = try { prefsToJson(app, name, only) } catch (_: Throwable) { null } ?: continue
            if (obj.length() == 0) continue
            list.add(Entry("prefs/$name.json", obj.toString().toByteArray(Charsets.UTF_8)))
        }
        return list
    }

    private fun contentHash(entries: List<Entry>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (e in entries) {
            md.update(e.name.toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update(e.bytes)
            md.update(0)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun buildZip(ctx: Context, entries: List<Entry>, kind: String): ByteArray {
        val versionName = try {
            val app = ctx.applicationContext
            app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: ""
        } catch (_: Throwable) { "" }
        val manifest = JSONObject()
            .put("format", FORMAT)
            .put("kind", kind)
            .put("app", ctx.applicationContext.packageName)
            .put("appVersion", versionName)
            .put("createdAt", System.currentTimeMillis())
            .put("entries", entries.size)
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(manifest.toString().toByteArray(Charsets.UTF_8))
            z.closeEntry()
            for (e in entries) {
                z.putNextEntry(ZipEntry(e.name))
                z.write(e.bytes)
                z.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    private fun prune(dir: File, kindMarker: String, keep: Int) {
        val files = dir.listFiles()?.filter { isBackupName(it.name) && it.name.contains(kindMarker) }.orEmpty()
        files.sortedByDescending { it.name.substringAfter(kindMarker) }.drop(keep).forEach { it.delete() }
    }

    private fun pruneAll(dir: File) {
        // autosave + manual share one retention pool; pre-restore snapshots have their own small one.
        val files = dir.listFiles()?.filter { isBackupName(it.name) && !it.name.contains("-prerestore-") }.orEmpty()
        files.sortedByDescending { timestampOfName(it.name) ?: "" }.drop(KEEP).forEach { it.delete() }
        prune(dir, "-prerestore-", KEEP_PRE_RESTORE)
    }

    data class RunResult(val ok: Boolean, val skippedUnchanged: Boolean, val fileName: String?, val mirror: Int, val note: String)

    /**
     * Takes one snapshot. [kind] is "autosave", "manual" or "prerestore". A scheduled run whose content is identical
     * to the previous one is skipped, so old good snapshots are not pushed out by identical copies.
     * Blocking: call from a worker thread. [shell] is reused when given, otherwise a short-lived root shell is used.
     */
    @Synchronized
    fun runNow(ctx: Context, kind: String = "autosave", shell: RootShell? = null): RunResult {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        return try {
            val entries = collectEntries(app)
            if (entries.isEmpty()) {
                return record(app, now, RunResult(false, false, null, MIRROR_NONE, "nothing to save yet"), null)
            }
            val hash = contentHash(entries)
            val p = prefs(app)
            if (kind == "autosave" && hash == p.getString(K_LAST_HASH, null) && p.getString(K_LAST_FILE, "")!!.isNotEmpty()) {
                return record(app, now, RunResult(true, true, p.getString(K_LAST_FILE, ""), p.getInt(K_LAST_MIRROR, MIRROR_NONE), "unchanged since the last save"), hash)
            }
            val bytes = buildZip(app, entries, kind)
            val dir = internalDir(app)
            val name = "$NAME_PREFIX$kind-${stamp()}.zip"
            val tmp = File(dir, "$name.tmp")
            tmp.writeBytes(bytes)
            val target = File(dir, name)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
            pruneAll(dir)
            val mirror = if (kind == "prerestore") MIRROR_NONE else mirrorExternal(app, target, shell)
            record(app, now, RunResult(true, false, name, mirror, "saved ${entries.size} items"), hash)
        } catch (t: Throwable) {
            Log.w(TAG, "backup failed", t)
            record(app, now, RunResult(false, false, null, MIRROR_NONE, t.message ?: t.javaClass.simpleName), null)
        }
    }

    private fun record(ctx: Context, now: Long, r: RunResult, hash: String?): RunResult {
        val e = prefs(ctx).edit()
            .putLong(K_LAST_MS, now)
            .putBoolean(K_LAST_OK, r.ok)
            .putString(K_LAST_NOTE, r.note)
            .putInt(K_LAST_MIRROR, r.mirror)
        if (r.ok && r.fileName != null) e.putString(K_LAST_FILE, r.fileName)
        if (hash != null && r.ok) e.putString(K_LAST_HASH, hash)
        e.apply()
        return r
    }

    private inline fun <T> withShell(shell: RootShell?, block: (RootShell) -> T): T {
        if (shell != null) return block(shell)
        val own = RootShell()
        try {
            return block(own)
        } finally {
            try { runBlocking { own.close() } } catch (_: Throwable) {}
        }
    }

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun mirrorExternal(ctx: Context, file: File, shell: RootShell?): Int {
        return try {
            withShell(shell) { sh ->
                val res = runBlocking {
                    withTimeoutOrNull(MIRROR_TIMEOUT_MS) {
                        if (!sh.ensureSession()) return@withTimeoutOrNull -1
                        val cmd = buildString {
                            append("mkdir -p ${q(EXTERNAL_DIR)} && cp ${q(file.absolutePath)} ${q(EXTERNAL_DIR + "/" + file.name)}")
                            // keep the newest KEEP copies (names carry a sortable timestamp)
                            append(" && ( ls -1 ${q(EXTERNAL_DIR)} | grep '^${NAME_PREFIX}.*\\.zip\$' | sort -r | tail -n +${KEEP + 1} | while read f; do rm -f ${q(EXTERNAL_DIR)}/\"\$f\"; done; true )")
                        }
                        if (sh.exec(cmd).isSuccess) 1 else 0
                    }
                }
                when (res) {
                    1 -> MIRROR_OK
                    -1 -> MIRROR_NO_ROOT
                    else -> MIRROR_FAILED
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "mirror failed: ${t.message}")
            MIRROR_FAILED
        }
    }

    // ---- Listing ----

    data class BackupEntry(val name: String, val sizeBytes: Long, val timestamp: String, val externalOnly: Boolean)

    /** Internal snapshots plus (when root works) snapshots that exist only in the external folder. */
    fun listBackups(ctx: Context, shell: RootShell? = null): List<BackupEntry> {
        val out = LinkedHashMap<String, BackupEntry>()
        internalDir(ctx).listFiles()?.filter { isBackupName(it.name) }?.forEach {
            out[it.name] = BackupEntry(it.name, it.length(), timestampOfName(it.name) ?: "", false)
        }
        try {
            withShell(shell) { sh ->
                runBlocking {
                    withTimeoutOrNull(MIRROR_TIMEOUT_MS) {
                        if (!sh.ensureSession()) return@withTimeoutOrNull
                        val r = sh.exec("ls -1 ${q(EXTERNAL_DIR)} 2>/dev/null")
                        r.stdout.lineSequence().map { it.trim() }.filter { isBackupName(it) }.forEach { n ->
                            if (n !in out) out[n] = BackupEntry(n, -1L, timestampOfName(n) ?: "", true)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out.values.sortedByDescending { it.timestamp }
    }

    // ---- Restore ----

    private fun readZipEntries(bytes: ByteArray): Map<String, ByteArray>? {
        return try {
            val map = LinkedHashMap<String, ByteArray>()
            ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
                var e = zin.nextEntry
                var total = 0L
                while (e != null) {
                    if (!e.isDirectory) {
                        val data = zin.readBytes()
                        total += data.size
                        if (total > 256L * 1024 * 1024) return null
                        map[e.name] = data
                    }
                    e = zin.nextEntry
                }
            }
            val manifest = map["manifest.json"] ?: return null
            if (JSONObject(String(manifest, Charsets.UTF_8)).optInt("format", 0) != FORMAT) return null
            map
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Stages [name] to be restored at the next app start. Takes a "prerestore" snapshot of the current state first.
     * Blocking. Returns true when staged; the caller then has to close the app (see [killSelf]).
     */
    @Synchronized
    fun stageRestore(ctx: Context, name: String, shell: RootShell? = null): Boolean {
        if (!isBackupName(name) || name.contains('/')) return false
        val app = ctx.applicationContext
        val dir = internalDir(app)
        var src = File(dir, name)
        var fetched: File? = null
        if (!src.isFile) {
            val tmpCopy = File(dir, "fetch_$name.tmp")
            val ok = try {
                withShell(shell) { sh ->
                    runBlocking {
                        withTimeoutOrNull(MIRROR_TIMEOUT_MS * 2) {
                            if (!sh.ensureSession()) return@withTimeoutOrNull false
                            val c = "cp ${q(EXTERNAL_DIR + "/" + name)} ${q(tmpCopy.absolutePath)} && " +
                                "chown \$(stat -c %u ${q(dir.absolutePath)}):\$(stat -c %g ${q(dir.absolutePath)}) ${q(tmpCopy.absolutePath)} && " +
                                "chmod 600 ${q(tmpCopy.absolutePath)}; restorecon ${q(tmpCopy.absolutePath)} 2>/dev/null; true"
                            sh.exec(c)
                            tmpCopy.isFile && tmpCopy.length() > 0
                        } ?: false
                    }
                }
            } catch (_: Throwable) { false }
            if (!ok) { tmpCopy.delete(); return false }
            src = tmpCopy
            fetched = tmpCopy
        }
        val bytes = try { src.readBytes() } catch (_: Throwable) { fetched?.delete(); return false }
        fetched?.delete()
        if (readZipEntries(bytes) == null) return false
        runNow(app, "prerestore", shell)
        val pending = File(dir, PENDING_NAME)
        val tmp = File(dir, "$PENDING_NAME.tmp")
        return try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(pending)) { pending.writeBytes(bytes); tmp.delete() }
            true
        } catch (_: Throwable) {
            tmp.delete()
            false
        }
    }

    fun hasPendingRestore(ctx: Context): Boolean = File(internalDir(ctx), PENDING_NAME).isFile

    /**
     * Applies a staged restore. Called first thing in `Application.onCreate`, before any store has read its data.
     * Returns the number of items restored (0 when nothing was staged).
     */
    fun applyPendingRestore(ctx: Context): Int {
        val app = ctx.applicationContext
        val pending = File(File(app.filesDir, INTERNAL_DIR_NAME), PENDING_NAME)
        if (!pending.isFile) return 0
        val bytes = try { pending.readBytes() } catch (_: Throwable) { null }
        pending.delete()
        val entries = bytes?.let { readZipEntries(it) } ?: return 0
        var n = 0
        for ((name, data) in entries) {
            try {
                if (name.startsWith("files/")) {
                    val fn = name.removePrefix("files/")
                    if (fn.contains('/') || !shouldBackupFile(fn)) continue
                    val target = File(app.filesDir, fn)
                    val tmp = File(app.filesDir, "$fn.restore.tmp")
                    tmp.writeBytes(data)
                    if (!tmp.renameTo(target)) { target.writeBytes(data); tmp.delete() }
                    n++
                } else if (name.startsWith("prefs/") && name.endsWith(".json")) {
                    val pn = name.removePrefix("prefs/").removeSuffix(".json")
                    if (!PREF_ALLOWLIST.containsKey(pn)) continue
                    restorePrefs(app, pn, PREF_ALLOWLIST[pn], JSONObject(String(data, Charsets.UTF_8)))
                    n++
                }
            } catch (t: Throwable) {
                Log.w(TAG, "restore of $name failed: ${t.message}")
            }
        }
        return n
    }

    private fun restorePrefs(ctx: Context, name: String, only: Set<String>?, obj: JSONObject, clear: Boolean = true) {
        val sp = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
        val e = sp.edit()
        if (only == null && clear) e.clear()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (only != null && k !in only) continue
            val o = obj.optJSONObject(k) ?: continue
            when (o.optString("t")) {
                "b" -> e.putBoolean(k, o.getBoolean("v"))
                "i" -> e.putInt(k, o.getInt("v"))
                "l" -> e.putLong(k, o.getLong("v"))
                "f" -> e.putFloat(k, o.getDouble("v").toFloat())
                "s" -> e.putString(k, o.getString("v"))
                "set" -> {
                    val arr = o.getJSONArray("v")
                    val s = HashSet<String>()
                    for (i in 0 until arr.length()) s.add(arr.getString(i))
                    e.putStringSet(k, s)
                }
            }
        }
        e.commit()
    }

    /** Ends the app process so the staged restore is applied on the next start. */
    fun killSelf() {
        android.os.Process.killProcess(android.os.Process.myPid())
    }
}
