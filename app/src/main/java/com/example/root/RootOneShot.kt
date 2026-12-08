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

/**
 * v5.1.1: runs one root command in its OWN short-lived `su` process, with a hard time limit.
 *
 * The shared [RootShell] runs one command at a time and has no time limit, so a command that never returns
 * (for example one waiting on a system service that is itself held up by a frozen app) blocks everything queued
 * behind it. Thawing frozen apps must never wait in that queue, so it goes through here instead.
 */
object RootOneShot {
    /** Returns true when the command finished with exit code 0 inside [timeoutMs]. Never throws. */
    fun run(command: String, timeoutMs: Long = 6_000L): Boolean {
        var p: Process? = null
        return try {
            p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            val proc = p
            // Drain the output so the process can never block on a full pipe.
            Thread {
                try {
                    val buf = ByteArray(1024)
                    while (proc.inputStream.read(buf) >= 0) { /* discard */ }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; name = "CoreGov-OneShot"; start() }

            val deadline = System.currentTimeMillis() + timeoutMs
            var code: Int? = null
            while (code == null && System.currentTimeMillis() < deadline) {
                try {
                    code = proc.exitValue()
                } catch (_: IllegalThreadStateException) {
                    Thread.sleep(40L)
                }
            }
            if (code == null) {
                try { proc.destroyForcibly() } catch (_: Throwable) {}
                false
            } else {
                code == 0
            }
        } catch (_: Throwable) {
            try { p?.destroyForcibly() } catch (_: Throwable) {}
            false
        }
    }

    /**
     * v5.2.3: like [run], but returns what the command printed (null when it timed out, failed to start or the
     * output was cut short). Own `su` process with a time limit, so it never waits behind the shared root shell.
     */
    fun runForOutput(command: String, timeoutMs: Long = 2_500L, maxBytes: Int = 1_500_000): String? {
        var p: Process? = null
        return try {
            p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            val proc = p
            val out = java.io.ByteArrayOutputStream()
            val reader = Thread {
                try {
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = proc.inputStream.read(buf)
                        if (n < 0) break
                        if (out.size() < maxBytes) synchronized(out) { out.write(buf, 0, n) }
                    }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; name = "CoreGov-OneShotOut"; start() }

            val deadline = System.currentTimeMillis() + timeoutMs
            var done = false
            while (!done && System.currentTimeMillis() < deadline) {
                try {
                    proc.exitValue()
                    done = true
                } catch (_: IllegalThreadStateException) {
                    Thread.sleep(30L)
                }
            }
            if (!done) {
                try { proc.destroyForcibly() } catch (_: Throwable) {}
                null
            } else {
                reader.join(300L)
                synchronized(out) { out.toString("UTF-8") }
            }
        } catch (_: Throwable) {
            try { p?.destroyForcibly() } catch (_: Throwable) {}
            null
        }
    }
}
