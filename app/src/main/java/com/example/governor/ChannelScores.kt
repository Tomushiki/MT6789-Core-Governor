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

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.example.model.HardwareSpec
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Read-only device leaderboard from the public Telegram channel t.me/coregovernorscores.
 * The app reads the channel's public web preview (t.me/s/...), so no bot or token is needed.
 *
 * Post format (one post per device, fields in any order, "|" separated, starts with #cgscore):
 * #cgscore | Score: 78 | Conf: High | Device: Infinix X6833B | SoC: MT6789 | CPU: 2200 MHz |
 * GPU: 1775 MHz | RAM: 8 GB | Android: 15 | ROM: AxionOS | Perf: 70 | Eff: 65 | Power: 80 |
 * Therm: 60 | Idle: 90 | Standby: 75 | Hours: 12.3 | App: 5.4.6
 */
data class ScoreEntry(
    val score: Int,
    val confidence: String = "",
    val device: String = "",
    val soc: String = "",
    val cpuMhz: Int? = null,
    val gpuMhz: Int? = null,
    val ramGb: Int? = null,
    val android: String = "",
    val rom: String = "",
    val parts: Map<String, Int> = emptyMap(),
    val hours: Float? = null,
    val app: String = "",
    /** v5.5.0: stable short device id the posting app generated (see [ChannelScores.deviceId]). */
    val devId: String = "",
    val postId: Long = 0L
) {
    /**
     * v5.5.0: one entry per device. A post that carries a DevID is identified by it even when the
     * hardware line changed (ROM update, differently capped discovery), so a re-upload replaces the
     * old score instead of adding a second device. Old posts without one fall back to the
     * device + SoC + ROM line, which is the closest identity they have.
     */
    val identityKey: String
        get() = when {
            devId.isNotBlank() -> "id:$devId"
            else -> "hw:${device.lowercase(Locale.US)}|${soc.lowercase(Locale.US)}|${rom.lowercase(Locale.US)}"
        }
}

sealed class ChannelState {
    object Idle : ChannelState()
    object Loading : ChannelState()
    data class Loaded(
        val entries: List<ScoreEntry>,
        val fetchedAtMs: Long,
        /** v5.5.0: every parsed post, not only the newest per device, for this device's upload timeline. */
        val allEntries: List<ScoreEntry> = emptyList()
    ) : ChannelState()
    data class Failed(val reason: String) : ChannelState()
}

/** Ranking of the user's own score among the channel entries. */
data class Comparison(val rank: Int, val total: Int, val top: Int, val median: Int, val sameSocAvg: Int?)

object ChannelScores {
    const val CHANNEL = "coregovernorscores"
    const val CHANNEL_URL = "https://t.me/$CHANNEL"
    const val TAG = "#cgscore"
    /** Clipboard label of the ready-to-paste score post. */
    const val CLIP_LABEL = "CoreGovernor score"
    private const val PREVIEW = "https://t.me/s/$CHANNEL"
    private const val MAX_PAGES = 5

    private val HOURS_REGEX = Regex("""\d+(\.\d+)?""")
    private val INT_REGEX = Regex("""\d+""")
    private val POST_REGEX = Regex("""data-post="[^"/]+/(\d+)"""")
    private val POST_TEXT_REGEX = Regex(
        """<div class="tgme_widget_message_text[^"]*"[^>]*>(.*?)</div>""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val HTML_ENTITY_NUM_REGEX = Regex("""&#(\d+);""")
    private val TAG_SPLIT_REGEX = Regex("(?=#cgscore)", RegexOption.IGNORE_CASE)

    /**
     * Where "send my score" takes the user: the score channel itself, opened directly, so there is no
     * share-sheet decision. The post is put on the clipboard at the same time.
     */
    fun submitUrl(): String = CHANNEL_URL

    /** Short keys used in posts for each rating part, in RatingModel order. */
    val PART_KEYS = linkedMapOf(
        "Performance" to "Perf", "Efficiency" to "Eff", "Power draw" to "Power",
        "Thermals" to "Therm", "Idle load" to "Idle", "Standby" to "Standby"
    )

    // ---------- Device hardware fields ----------

    data class DeviceInfo(
        val device: String, val soc: String, val cpuMhz: Int?, val gpuMhz: Int?,
        val ramGb: Int?, val android: String, val rom: String
    )

    fun deviceInfo(ctx: Context, hw: HardwareSpec): DeviceInfo {
        val maker = (Build.MANUFACTURER ?: "").replaceFirstChar { it.titlecase(Locale.US) }
        val model = Build.MODEL ?: "Android"
        val device = if (maker.isNotBlank() && !model.startsWith(maker, true)) "$maker $model" else model
        val soc = (if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null)
            ?.takeIf { it.isNotBlank() && it != Build.UNKNOWN }
            ?: sysProp("ro.board.platform").uppercase(Locale.US).ifBlank { "MT6789" }
        val cpuKhz = hw.cpuPolicies.mapNotNull { it.availableFreqsKhz.maxOrNull() }.maxOrNull()
            ?: readCpuMaxKhz()
        val gpuKhz = (hw.gpu.oppTable.maxOfOrNull { it.freqKhz }
            ?: hw.gpu.availableFreqsKhz.maxOrNull())
        val ram = try {
            val mi = ActivityManager.MemoryInfo()
            (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
            roundRamGb(mi.totalMem)
        } catch (_: Exception) { null }
        return DeviceInfo(
            device = clean(device), soc = clean(soc),
            cpuMhz = cpuKhz?.let { (it / 1000L).toInt() }?.takeIf { it > 0 },
            gpuMhz = gpuKhz?.let { (it / 1000L).toInt() }?.takeIf { it > 0 },
            ramGb = ram, android = Build.VERSION.RELEASE ?: "", rom = clean(romName())
        )
    }

    /** Marketing RAM size: total memory rounded up to the next common size. */
    fun roundRamGb(totalBytes: Long): Int? {
        if (totalBytes <= 0) return null
        val gb = totalBytes / (1024.0 * 1024 * 1024)
        return listOf(2, 3, 4, 6, 8, 12, 16, 24, 32).firstOrNull { gb <= it } ?: Math.ceil(gb).toInt()
    }

    // ---------- Device identity ----------

    /**
     * v5.5.0: stable short id of this device, used in the score post so the app can tell its own
     * score apart and count each device once. Only a truncated hash is published, never the raw
     * source. ANDROID_ID makes it unique per device; the hardware line keeps it stable if that
     * value is unavailable. Volatile facts (current CPU/GPU cap, temperature) are deliberately not
     * part of it, so the id does not change between runs.
     */
    fun deviceId(ctx: Context, info: DeviceInfo): String {
        val androidId = try {
            android.provider.Settings.Secure.getString(
                ctx.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID
            ) ?: ""
        } catch (_: Exception) { "" }
        return deviceIdFrom(
            listOf(androidId, info.device, info.soc, info.ramGb ?: 0).joinToString("|")
        )
    }

    /** Pure part of [deviceId]: 10 hex chars (40 bits) of SHA-256 over the seed. */
    fun deviceIdFrom(seed: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray(Charsets.UTF_8))
        return digest.take(5).joinToString("") { "%02x".format(it) }
    }

    private fun romName(): String {
        val keys = listOf(
            "ro.axion.version" to "AxionOS", "ro.infinity.version" to "Infinity X",
            "ro.lineage.version" to "LineageOS", "ro.evolution.version" to "Evolution X",
            "ro.crdroid.version" to "crDroid", "ro.pixelos.version" to "PixelOS",
            "ro.modversion" to ""
        )
        for ((k, name) in keys) {
            val v = sysProp(k)
            if (v.isNotBlank()) return if (name.isEmpty()) v else name
        }
        return sysProp("ro.build.display.id").ifBlank { Build.DISPLAY ?: "Stock" }.take(32)
    }

    private fun readCpuMaxKhz(): Long? = try {
        (0 until 8).mapNotNull {
            File("/sys/devices/system/cpu/cpu$it/cpufreq/cpuinfo_max_freq").takeIf { f -> f.canRead() }
                ?.readText()?.trim()?.toLongOrNull()
        }.maxOrNull()
    } catch (_: Exception) { null }

    @Suppress("PrivateApi")
    private fun sysProp(key: String): String = try {
        val c = Class.forName("android.os.SystemProperties")
        (c.getMethod("get", String::class.java).invoke(null, key) as? String)?.trim() ?: ""
    } catch (_: Exception) { "" }

    /** Pipes would break the post format. */
    private fun clean(s: String) = s.replace('|', '/').replace('\n', ' ').trim()

    // ---------- Building a post ----------

    fun buildPost(r: RatingResult, d: DeviceInfo, appVersion: String, devId: String = ""): String? {
        val score = r.score ?: return null
        val f = ArrayList<String>()
        f += TAG
        f += "Score: $score"
        f += "Conf: ${r.confidence}"
        f += "Device: ${d.device}"
        f += "SoC: ${d.soc}"
        // v5.5.0: lets the app recognise its own post and count one entry per device.
        if (devId.isNotBlank()) f += "DevID: $devId"
        d.cpuMhz?.let { f += "CPU: $it MHz" }
        d.gpuMhz?.let { f += "GPU: $it MHz" }
        d.ramGb?.let { f += "RAM: $it GB" }
        if (d.android.isNotBlank()) f += "Android: ${d.android}"
        if (d.rom.isNotBlank()) f += "ROM: ${d.rom}"
        for (p in r.parts) {
            val k = PART_KEYS[p.label] ?: continue
            p.score?.let { f += "$k: $it" }
        }
        f += String.format(Locale.US, "Hours: %.1f", r.seconds / 3600f)
        if (appVersion.isNotBlank()) f += "App: $appVersion"
        return f.joinToString(" | ")
    }

    // ---------- Parsing ----------

    /** Parses one "#cgscore | Key: value | ..." line, or null when it isn't a valid score post. */
    fun parseLine(line: String, postId: Long = 0L): ScoreEntry? {
        val idx = line.indexOf(TAG, ignoreCase = true)
        if (idx < 0) return null
        val map = HashMap<String, String>()
        for (seg in line.substring(idx + TAG.length).split('|')) {
            val c = seg.indexOf(':')
            if (c <= 0) continue
            val k = seg.substring(0, c).trim().lowercase(Locale.US)
            val v = seg.substring(c + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
        }
        val score = map["score"]?.let { firstInt(it) }?.takeIf { it in 0..100 } ?: return null
        val parts = LinkedHashMap<String, Int>()
        for ((label, key) in PART_KEYS) {
            map[key.lowercase(Locale.US)]?.let { firstInt(it) }?.takeIf { it in 0..100 }?.let { parts[label] = it }
        }
        return ScoreEntry(
            score = score,
            confidence = map["conf"] ?: "",
            device = map["device"] ?: "",
            soc = map["soc"] ?: "",
            cpuMhz = map["cpu"]?.let { firstInt(it) },
            gpuMhz = map["gpu"]?.let { firstInt(it) },
            ramGb = map["ram"]?.let { firstInt(it) },
            android = map["android"] ?: "",
            rom = map["rom"] ?: "",
            parts = parts,
            hours = map["hours"]?.let { HOURS_REGEX.find(it)?.value?.toFloatOrNull() },
            app = map["app"] ?: "",
            devId = (map["devid"] ?: map["device id"] ?: map["deviceid"] ?: "").lowercase(Locale.US),
            postId = postId
        )
    }

    private fun firstInt(s: String): Int? = INT_REGEX.find(s)?.value?.toIntOrNull()

    /** Splits a t.me/s page into (postId, plain text) for each message. */
    fun parsePage(html: String): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        val starts = POST_REGEX.findAll(html).toList()
        for ((i, m) in starts.withIndex()) {
            val end = if (i + 1 < starts.size) starts[i + 1].range.first else html.length
            val block = html.substring(m.range.first, end)
            val t = POST_TEXT_REGEX.find(block)?.groupValues?.get(1) ?: continue
            out += m.groupValues[1].toLong() to htmlToText(t)
        }
        return out
    }

    fun htmlToText(h: String): String = h
        .replace(BR_REGEX, "\n")
        .replace(HTML_TAG_REGEX, "")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&nbsp;", " ")
        .replace(HTML_ENTITY_NUM_REGEX) { it.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: "" }
        .replace("&amp;", "&")

    /** Every parsed score post, newest first, without per-device de-duplication (upload timeline). */
    fun allEntriesFrom(messages: List<Pair<Long, String>>): List<ScoreEntry> =
        messages.flatMap { (id, text) ->
            // A post may hold the whole line, or wrap it onto several lines: join them back.
            val joined = text.replace('\n', ' ')
            val parts = joined.split(TAG_SPLIT_REGEX)
            parts.mapNotNull { parseLine(it, id) }
        }.sortedByDescending { it.postId }

    /** Every score in a set of messages; newest post per device wins. Sorted best first. */
    fun entriesFrom(messages: List<Pair<Long, String>>): List<ScoreEntry> =
        allEntriesFrom(messages).distinctBy { it.identityKey }.sortedByDescending { it.score }

    /** v5.5.0: this device's own uploads, newest first. The first one is the score that is listed. */
    fun myUploads(allEntries: List<ScoreEntry>, info: DeviceInfo, myDevId: String): List<ScoreEntry> =
        allEntries.filter { isMine(it, info, myDevId) }.sortedByDescending { it.postId }

    /**
     * v5.5.0: whether [e] is this device's own post. The DevID decides when both sides have one;
     * older posts without it fall back to the device + ROM line.
     */
    fun isMine(e: ScoreEntry, info: DeviceInfo, myDevId: String): Boolean {
        if (myDevId.isNotBlank() && e.devId.isNotBlank()) return e.devId.equals(myDevId, true)
        return e.device.equals(info.device, true) && e.rom.equals(info.rom, true)
    }

    fun compare(mine: Int, entries: List<ScoreEntry>, info: DeviceInfo, myDevId: String = ""): Comparison? {
        if (entries.isEmpty()) return null
        val scores = entries.map { it.score }.sortedDescending()
        val rank = scores.count { it > mine } + 1
        val same = entries.filter { it.soc.equals(info.soc, true) }.map { it.score }
        // v5.5.0: when this device's own score is already listed, adding one again made the total
        // one too high ("1 of 2" with a single uploaded device). Count it once.
        val mineListed = entries.any { isMine(it, info, myDevId) }
        return Comparison(
            rank = rank, total = if (mineListed) scores.size else scores.size + 1, top = scores.first(),
            median = scores[scores.size / 2],
            sameSocAvg = if (same.isNotEmpty()) same.average().toInt() else null
        )
    }

    // ---------- Fetching ----------

    /** Reads up to [MAX_PAGES] pages of the channel, newest first. Blocking: call off the main thread. */
    fun fetch(): ChannelState {
        val messages = ArrayList<Pair<Long, String>>()
        var url = PREVIEW
        try {
            for (page in 0 until MAX_PAGES) {
                val html = get(url)
                val msgs = parsePage(html)
                if (msgs.isEmpty()) break
                messages += msgs
                val oldest = msgs.minOf { it.first }
                if (oldest <= 1) break
                url = "$PREVIEW?before=$oldest"
            }
        } catch (e: Exception) {
            if (messages.isEmpty()) return ChannelState.Failed(e.message ?: "Network error")
        }
        if (messages.isEmpty()) return ChannelState.Failed("Channel is empty or not public")
        val all = allEntriesFrom(messages)
        val entries = all.distinctBy { it.identityKey }.sortedByDescending { it.score }
        return ChannelState.Loaded(entries, System.currentTimeMillis(), all)
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 10000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) CoreGovernor")
            c.setRequestProperty("Accept-Language", "en")
            val code = c.responseCode
            if (code != 200) throw java.io.IOException("Telegram returned $code")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}
