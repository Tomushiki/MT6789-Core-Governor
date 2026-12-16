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

package com.example.root

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * v4.3 Wire format between the app and the root helper (one request line in, one reply line out).
 * Request: `W<TAB>path<TAB>value`. Reply: `CGW:<code>` (0 = written). The helper also prints `CGW:READY` once.
 * Any other line (su banners, app_process warnings) is ignored by the reader.
 *
 * v6.0.0: the same helper also reads. Request: `R<TAB>count<TAB>path<TAB>path...`.
 * Reply: `CGR:<code><TAB>value<TAB>value...` on one line, so a whole control tick's files cost one pipe round trip
 * instead of a shell command with delimiters. Inside a value a line break becomes [READ_NEWLINE] and a tab becomes
 * [READ_TAB], which keeps the reply on one line without any escaping overhead worth mentioning.
 */
/** Transport contract implemented by [FastWriter] so control-loop channels can isolate and test transports cleanly. */
interface FastWriteTransport {
    val isReady: Boolean
    val isDisabled: Boolean
    fun startAsync()
    suspend fun write(writes: List<Pair<String, String>>): IntArray?
    fun stop()
}

object FastWriteProtocol {
    const val PREFIX = "CGW:"
    const val READY = "CGW:READY"

    /** v6.0.0 read replies start with this, then the code, then tab-separated values. */
    const val READ_PREFIX = "CGR:"
    const val READ_NEWLINE = '\u0001'
    const val READ_TAB = '\u0002'

    /** A request line longer than this is not worth sending (paths are short; this is only a sanity limit). */
    const val MAX_READ_PATHS = 64

    fun encodeRequest(path: String, value: String): String = "W\t$path\t$value\n"

    fun encodeReadRequest(paths: List<String>): String {
        val sb = StringBuilder(32 + paths.size * 48)
        sb.append("R\t").append(paths.size)
        for (p in paths) sb.append('\t').append(p)
        sb.append('\n')
        return sb.toString()
    }

    /** One reply line for [values]. Never contains a raw line break. */
    fun encodeReadReply(code: Int, values: List<String>): String {
        val sb = StringBuilder(32 + values.size * 64)
        sb.append(READ_PREFIX).append(code)
        for (v in values) sb.append('\t').append(encodeValue(v))
        return sb.toString()
    }

    /**
     * Parsed reply, or null when [line] is not a read reply (noise, READY, a write code).
     * The values list can be shorter than requested when the helper refused the whole request (code != 0).
     */
    class ReadReply(val code: Int, val values: List<String>)

    fun parseReadReply(line: String): ReadReply? {
        val t = line.trim('\r', '\n')
        if (!t.startsWith(READ_PREFIX)) return null
        val firstTab = t.indexOf('\t')
        val codeText = if (firstTab < 0) t.substring(READ_PREFIX.length) else t.substring(READ_PREFIX.length, firstTab)
        val code = codeText.toIntOrNull() ?: return null
        val values = ArrayList<String>(4)
        if (firstTab >= 0) {
            // Walk the tabs by hand: a value may be empty, including the last one, and it must still be counted.
            var pos = firstTab + 1
            while (true) {
                val next = t.indexOf('\t', pos)
                values.add(decodeValue(if (next < 0) t.substring(pos) else t.substring(pos, next)))
                if (next < 0) break
                pos = next + 1
            }
        }
        return ReadReply(code, values)
    }

    private fun encodeValue(raw: String): String {
        if (raw.indexOf('\n') < 0 && raw.indexOf('\r') < 0 && raw.indexOf('\t') < 0) return raw
        val sb = StringBuilder(raw.length + 8)
        for (c in raw) {
            when (c) {
                '\n' -> sb.append(READ_NEWLINE)
                '\t' -> sb.append(READ_TAB)
                '\r' -> Unit
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun decodeValue(encoded: String): String {
        if (encoded.indexOf(READ_NEWLINE) < 0 && encoded.indexOf(READ_TAB) < 0) return encoded
        val sb = StringBuilder(encoded.length)
        for (c in encoded) {
            when (c) {
                READ_NEWLINE -> sb.append('\n')
                READ_TAB -> sb.append('\t')
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /** Parsed reply code, or null when [line] is not a reply line (noise, READY). */
    fun parseReply(line: String): Int? {
        val t = line.trim()
        if (!t.startsWith(PREFIX)) return null
        return t.removePrefix(PREFIX).toIntOrNull()
    }

    /** Safe to send? Tabs/newlines in a path or value would break the line format. */
    fun isEncodable(path: String, value: String): Boolean =
        path.none { it == '\t' || it == '\n' || it == '\r' } && value.none { it == '\t' || it == '\n' || it == '\r' }

    /** Safe to ask for in one read request? */
    fun canRead(paths: List<String>): Boolean =
        paths.isNotEmpty() && paths.size <= MAX_READ_PATHS &&
            paths.all { p -> p.isNotEmpty() && p.none { it == '\t' || it == '\n' || it == '\r' } }
}

/**
 * v4.3 The helper's write logic (no Android classes). Keeps one open file per path and writes each new value
 * at offset 0 of the same file, so a write is one syscall instead of a shell round trip.
 * A node that cannot seek (some proc files) is reopened for every write instead, which is always correct.
 */
class FastWriteCore {
    private class Entry(val channel: FileChannel, var seekable: Boolean = true)

    private val openHandles = HashMap<String, Entry>()
    private val reopenEveryTime = HashSet<String>()

    /** @return 0 on success, 1 on failure (the app then falls back to its shell, which also repairs permissions). */
    fun write(path: String, value: String): Int {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (path !in reopenEveryTime) {
            val e = openHandles[path]
            if (e != null) {
                val seeked = try {
                    e.channel.position(0L)
                    true
                } catch (_: Throwable) {
                    false
                }
                if (!seeked) {
                    // Cannot rewind this node: from now on open it fresh for every write.
                    reopenEveryTime.add(path)
                    drop(path)
                } else if (tryWrite(e.channel, bytes)) {
                    return 0
                } else {
                    // Stale handle (CPU went offline, node recreated) or the kernel refused the value.
                    drop(path)
                }
            }
        }
        return freshWrite(path, bytes)
    }

    private fun freshWrite(path: String, bytes: ByteArray): Int {
        val ch = try {
            FileOutputStream(File(path)).channel
        } catch (_: Throwable) {
            return 1
        }
        val ok = tryWrite(ch, bytes)
        if (ok && path !in reopenEveryTime) {
            openHandles[path] = Entry(ch)
        } else {
            try { ch.close() } catch (_: Throwable) {}
        }
        return if (ok) 0 else 1
    }

    private fun tryWrite(ch: FileChannel, bytes: ByteArray): Boolean = try {
        val buf = ByteBuffer.wrap(bytes)
        var guard = 0
        while (buf.hasRemaining() && guard++ < 4) ch.write(buf)
        !buf.hasRemaining()
    } catch (_: Throwable) {
        false
    }

    private fun drop(path: String) {
        openHandles.remove(path)?.let { try { it.channel.close() } catch (_: Throwable) {} }
    }

    fun closeAll() {
        for (p in openHandles.keys.toList()) drop(p)
    }

    val openCount: Int get() = openHandles.size
}

/**
 * v6.0.0 The helper's read logic (no Android classes). Runs as root in the helper process, so it can read the
 * kernels nodes the app itself cannot, and every file is read with a plain open/read/close: no shell, no fork,
 * no delimiter echo. A node that cannot be read comes back as an empty string, which the app treats as "unknown".
 *
 * `/proc/stat` is the one special case: only the `cpu*` lines are used by the governor, so reading stops at the
 * first other line (`intr`) exactly like the shell's built-in read mode does. That keeps the reply small.
 */
class FastReadCore {
    fun read(paths: List<String>): List<String> = paths.map { readOne(it) }

    fun readOne(path: String): String = try {
        if (path == PROC_STAT_PATH) readProcStatCpuLines(path) else File(path).readText()
    } catch (_: Throwable) {
        ""
    }

    private fun readProcStatCpuLines(path: String): String {
        val sb = StringBuilder(512)
        java.io.BufferedReader(java.io.FileReader(path)).use { r ->
            while (true) {
                val line = r.readLine() ?: break
                if (!line.startsWith("cpu")) break
                sb.append(line).append('\n')
            }
        }
        return sb.toString()
    }

    companion object {
        const val PROC_STAT_PATH = "/proc/stat"
    }
}

/**
 * v4.3 Entry point of the root helper. Started by [FastWriter] as
 * `CLASSPATH=<apk> app_process /system/bin com.example.root.FastWriterMain` inside a `su` shell, so it runs as root
 * with the app's own code. It exits when its stdin closes (app died or the governor stopped).
 */
object FastWriterMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val core = FastWriteCore()
        val reader = FastReadCore()
        val out = System.out
        out.println(FastWriteProtocol.READY)
        out.flush()
        val input = System.`in`.bufferedReader()
        try {
            while (true) {
                val line = input.readLine() ?: break
                if (line == "Q") break
                if (line.startsWith("R\t")) {
                    val parts = line.split('\t')
                    val count = parts.getOrNull(1)?.toIntOrNull() ?: -1
                    val paths = if (count in 1..FastWriteProtocol.MAX_READ_PATHS && parts.size == count + 2) {
                        parts.drop(2)
                    } else {
                        emptyList()
                    }
                    if (paths.isEmpty()) {
                        out.println("${FastWriteProtocol.READ_PREFIX}2")
                    } else {
                        // v6.1.8: trim sysfs newlines in the helper process; the app avoids a copy per file per tick.
                        val rawValues = reader.read(paths)
                        val trimmedValues = ArrayList<String>(rawValues.size)
                        for (v in rawValues) trimmedValues.add(v.trim())
                        out.println(FastWriteProtocol.encodeReadReply(0, trimmedValues))
                    }
                    out.flush()
                    continue
                }
                val parts = line.split('\t', limit = 3)
                val code = if (parts.size == 3 && parts[0] == "W") core.write(parts[1], parts[2]) else 2
                out.println("${FastWriteProtocol.PREFIX}$code")
                out.flush()
            }
        } finally {
            core.closeAll()
        }
    }
}
