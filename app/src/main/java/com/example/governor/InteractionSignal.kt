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

import com.example.model.LogLevel
import com.example.root.RootShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList

private val INTERACTION_NAME_REGEX = Regex("N: Name=\"([^\"]*)\"")
private val INTERACTION_PROP_REGEX = Regex("B: PROP=([0-9a-fA-F]+)")
private val INTERACTION_EVENT_REGEX = Regex("event(\\d+)")
private val INTERACTION_NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
private val INTERACTION_LEADING_NUM_REGEX = Regex("^\\s*(\\d+):")

/**
 * Shared touch "interaction signal" (Smart app profiles, Adaptive refresh rate, adaptive polling wake).
 *
 * v9.3.1 source order:
 *  1. direct /proc/interrupts IRQ counter polling (app reads the file itself, no shell),
 *  2. blocking event stream `su -c exec cat /dev/input/eventN` (auto-restarted if it dies),
 *  3. dedicated-shell polled root read of /proc/interrupts only when no event node exists
 *     (its own RootShell; never the control loop's shell).
 *
 * Callbacks are throttled to at most one per 50 ms while [lastTouchMs] is updated on every event.
 * Listeners are additive and never replace the RefreshRateController's [onTouch] slot.
 */
class InteractionSignal(
    @Suppress("unused") private val rootShell: RootShell,
    private val scope: CoroutineScope,
    private val log: (LogLevel, String, String) -> Unit
) {
    @Volatile var lastTouchMs: Long = 0L
        private set
    @Volatile var source: String = "not started"
        private set

    /** Legacy single-slot callback used by RefreshRateController; never overwritten by additive listeners. */
    @Volatile var onTouch: (() -> Unit)? = null

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val guard = Any()
    private var job: Job? = null
    private var irq = -2
    private var eventNode: String? = null
    private var lastCount = -1L
    private val buf = ByteArray(32768)
    private var raf: RandomAccessFile? = null
    private var eventProc: Process? = null
    private var readerThread: Thread? = null
    @Volatile private var readerDone = false
    private var sourceLogged = false
    private val callbackLock = Any()
    private var lastCallbackAtMs = 0L

    /** Dedicated shell for rare discovery fallback and the no-event-node poll; never the control shell. */
    private val dedicatedShell: RootShell by lazy {
        RootShell().apply { onLog = { msg -> log(LogLevel.INFO, "TouchShell", msg) } }
    }

    fun addOnTouchListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeOnTouchListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun setActive(needed: Boolean, screenOn: Boolean) {
        val want = needed && screenOn
        synchronized(guard) {
            if (want && job == null) {
                sourceLogged = false
                job = scope.launch { run() }
            } else if (!want && job != null) {
                job?.cancel(); job = null
                lastCount = -1L
                closeIo()
            }
        }
    }

    private fun closeIo() {
        try { raf?.close() } catch (_: Throwable) {}
        raf = null
        try { eventProc?.destroy() } catch (_: Throwable) {}
        eventProc = null
        readerThread = null
        readerDone = true
    }

    private fun logSourceOnce() {
        if (sourceLogged) return
        sourceLogged = true
        log(LogLevel.INFO, "Touch", "Touch signal source: $source")
    }

    private fun onTouchEvent() {
        val now = System.currentTimeMillis()
        lastTouchMs = now
        synchronized(callbackLock) {
            if (lastCallbackAtMs > 0L && now >= lastCallbackAtMs && now - lastCallbackAtMs < 50L) return
            lastCallbackAtMs = now
        }
        try { onTouch?.invoke() } catch (_: Throwable) {}
        for (l in listeners) {
            try { l() } catch (_: Throwable) {}
        }
    }

    private suspend fun run() {
        try {
            if (irq == -2) discover()
            val node = eventNode
            // 1. Direct /proc/interrupts polling. Log the source only after the first real read succeeds,
            // so a denied /proc/interrupts does not name "direct" when the event stream/fallback is used.
            if (irq >= 0) {
                val directWorked = pollDirectIrq {
                    source = "IRQ $irq (direct)"
                    logSourceOnce()
                }
                if (directWorked) return
                // Direct read unavailable: fall through to event stream or dedicated-shell polling.
            }
            // 2. Blocking event stream (preferred over any root polling).
            if (node != null) {
                source = "input events ($node)"
                logSourceOnce()
                runEventStream(node)
                return
            }
            // 3. No event node: polled read through a dedicated shell only (never the control shell).
            if (irq >= 0) {
                source = "IRQ $irq (dedicated shell poll)"
                logSourceOnce()
                runDedicatedRootPoll()
                return
            }
            source = "unavailable"
            logSourceOnce()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            source = "unavailable"
            logSourceOnce()
        } finally {
            closeIo()
        }
    }

    /** Direct app read of /proc/interrupts. Returns false when the app cannot read it (switch source). */
    private suspend fun pollDirectIrq(onFirstRead: () -> Unit): Boolean {
        return try {
            var announced = false
            while (scope.isActive) {
                val c = readDirectCount()
                if (c == null) return false
                if (!announced) {
                    announced = true
                    onFirstRead()
                }
                if (c >= 0L) {
                    if (lastCount >= 0L && c != lastCount) onTouchEvent()
                    lastCount = c
                }
                delay(100)
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    private fun readDirectCount(): Long? {
        try {
            var r = raf
            if (r == null) {
                r = RandomAccessFile("/proc/interrupts", "r")
                raf = r
            }
            r.seek(0)
            var total = 0
            while (total < buf.size) {
                val n = r.read(buf, total, buf.size - total)
                if (n <= 0) break
                total += n
            }
            if (total <= 0) return null
            return parseCount(total)
        } catch (_: Throwable) {
            try { raf?.close() } catch (_: Throwable) {}
            raf = null
            return null
        }
    }

    private fun startEventReader(node: String): Boolean {
        try {
            closeEventReaderOnly()
            val p = ProcessBuilder("su", "-c", "exec cat $node").redirectErrorStream(true).start()
            eventProc = p
            readerDone = false
            val t = Thread {
                val b = ByteArray(4096)
                try {
                    val ins = p.inputStream
                    while (true) {
                        val n = ins.read(b)
                        if (n < 0) break
                        if (n > 0) onTouchEvent()
                    }
                } catch (_: Throwable) {
                } finally {
                    readerDone = true
                }
            }
            t.isDaemon = true
            t.name = "CoreGov-TouchEvt"
            t.start()
            readerThread = t
            return true
        } catch (e: Throwable) {
            log(LogLevel.WARN, "Touch", "Touch event reader failed: ${e.message}")
            return false
        }
    }

    private fun closeEventReaderOnly() {
        try { eventProc?.destroy() } catch (_: Throwable) {}
        eventProc = null
        readerThread = null
        readerDone = true
    }

    private suspend fun runEventStream(node: String) {
        while (scope.isActive) {
            val proc = eventProc
            val alive = proc != null && proc.isAlive && !readerDone
            if (!alive) {
                closeEventReaderOnly()
                if (!startEventReader(node)) {
                    // Cannot start the stream: if there is no IRQ fallback, mark unavailable once.
                    source = "unavailable"
                    return
                }
            }
            delay(250)
        }
    }

    /** Dedicated-shell polled root read used only when the touchscreen has no event node. */
    private suspend fun runDedicatedRootPoll() {
        if (!dedicatedShell.ensureSession()) {
            source = "unavailable"
            return
        }
        while (scope.isActive) {
            val text = dedicatedShell.readFile("/proc/interrupts")
            if (text != null) {
                val bytes = text.toByteArray()
                val len = minOf(bytes.size, buf.size)
                System.arraycopy(bytes, 0, buf, 0, len)
                val c = parseCount(len)
                if (c >= 0L) {
                    if (lastCount >= 0L && c != lastCount) onTouchEvent()
                    lastCount = c
                }
            }
            delay(100)
        }
    }

    private suspend fun discover() {
        irq = -1
        try {
            val dev = readText("/proc/bus/input/devices").orEmpty()
            val names = ArrayList<String>()
            for (blockRaw in dev.split("\n\n")) {
                val block = blockRaw.trim()
                if (block.isEmpty()) continue
                val name = INTERACTION_NAME_REGEX.find(block)?.groupValues?.get(1).orEmpty()
                val lower = name.lowercase()
                if (lower.contains("fingerprint") || lower.contains("key") || lower.contains("pwr") ||
                    lower.contains("hall") || lower.contains("headset") || lower.contains("sensor")
                ) continue
                val prop = INTERACTION_PROP_REGEX.find(block)?.groupValues?.get(1)?.toLongOrNull(16) ?: 0L
                val looksTouch = (prop and 2L) != 0L || lower.contains("touch") || lower.contains("tpd") ||
                    lower.contains("ts") && lower.length <= 12
                if (!looksTouch) continue
                names.add(lower)
                if (eventNode == null) {
                    val ev = INTERACTION_EVENT_REGEX.find(block)?.value
                    if (ev != null) eventNode = "/dev/input/$ev"
                }
            }
            val tokens = ArrayList<String>()
            for (n in names) n.split(INTERACTION_NON_ALNUM_REGEX).filter { it.length >= 3 && it != "touch" && it != "screen" && it != "input" }.forEach { tokens.add(it) }
            val generic = listOf("goodix", "gt9", "nvt", "nt36", "novatek", "fts", "focal", "synaptics", "himax", "hx83", "ilitek", "ili", "gsl", "chipone", "icnl", "tcs", "touch", "tpd")
            val ints = readText("/proc/interrupts").orEmpty().lines()
            val skip = listOf("key", "gpio-keys", "fingerprint", "volume", "pwr")
            fun findLine(tok: List<String>): Int {
                for (ln in ints) {
                    val l = ln.lowercase()
                    if (skip.any { l.contains(it) }) continue
                    if (tok.any { l.contains(it) }) {
                        val m = INTERACTION_LEADING_NUM_REGEX.find(l) ?: continue
                        return m.groupValues[1].toInt()
                    }
                }
                return -1
            }
            irq = findLine(tokens)
            if (irq < 0) irq = findLine(generic)
        } catch (_: Throwable) {
            irq = -1
        }
    }

    private suspend fun readText(path: String): String? {
        try {
            val t = File(path).readText()
            if (t.isNotBlank()) return t
        } catch (_: Throwable) {}
        return try {
            dedicatedShell.readFile(path)
        } catch (_: Throwable) {
            null
        }
    }

    /** Allocation-free scan: find the line for [irq] and sum its per-CPU counters. */
    private fun parseCount(len: Int): Long {
        var i = 0
        while (i < len) {
            while (i < len && buf[i] == ' '.code.toByte()) i++
            var num = 0
            var digits = 0
            while (i < len && buf[i] in 48..57) { num = num * 10 + (buf[i] - 48); i++; digits++ }
            if (digits > 0 && i < len && buf[i] == ':'.code.toByte() && num == irq) {
                i++
                var sum = 0L
                while (i < len) {
                    while (i < len && buf[i] == ' '.code.toByte()) i++
                    if (i < len && buf[i] in 48..57) {
                        var v = 0L
                        while (i < len && buf[i] in 48..57) { v = v * 10 + (buf[i] - 48); i++ }
                        sum += v
                    } else break
                }
                return sum
            }
            while (i < len && buf[i] != '\n'.code.toByte()) i++
            i++
        }
        return -1L
    }
}
