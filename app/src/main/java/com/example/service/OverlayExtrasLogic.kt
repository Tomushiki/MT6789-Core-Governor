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

package com.example.service

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class PingColorTier {
    GOOD,
    WARN,
    HIGH,
    UNKNOWN
}

data class GameRemoteEndpoint(
    val ip: String,
    val port: Int,
    val protocol: String,
    val trafficScore: Long,
    val kernelRttMs: Float? = null,
    val kernelRttVarMs: Float? = null
)

data class PingSnapshot(
    val pingMs: Int = -1,
    val jitterMs: Int = -1,
    val protocol: String = "",
    val remoteHost: String = "",
    val colorTier: PingColorTier = PingColorTier.UNKNOWN
)

data class RamUsageInfo(
    val totalMb: Int = 0,
    val usedMb: Int = 0,
    val usedPct: Int = 0
)

/**
 * Pure logic for Phase 2 overlay extras (ping socket parsing, jitter, /proc/meminfo,
 * zero-allocation FPS sparkline ring buffer) and Phase 3 Flagship HUD formatting.
 */
object OverlayExtrasLogic {
    // Compiled once: the ping parser runs on every ping sample for the game overlay.
    private val PING_TIME_REGEX = Regex("""time[=<]([0-9]+(?:\.[0-9]+)?)\s*ms""", RegexOption.IGNORE_CASE)
    private val UID_REGEX = Regex("""\buid:(\d+)\b""")
    private val RTT_REGEX = Regex("""\brtt:([0-9]+(?:\.[0-9]+)?)(?:/([0-9]+(?:\.[0-9]+)?))?""")
    private val BYTES_ACKED_REGEX = Regex("""\bbytes_acked:(\d+)""")
    private val BYTES_RECV_REGEX = Regex("""\bbytes_received:(\d+)""")
    private val BYTES_SENT_REGEX = Regex("""\bbytes_sent:(\d+)""")
    private val SEGS_OUT_REGEX = Regex("""\bsegs_out:(\d+)""")
    private val SEGS_IN_REGEX = Regex("""\bsegs_in:(\d+)""")
    private val CONNTRACK_DST_REGEX = Regex("""\bdst=([^\s]+)""")
    private val CONNTRACK_SPORT_REGEX = Regex("""\bsport=(\d+)""")
    private val CONNTRACK_DPORT_REGEX = Regex("""\bdport=(\d+)""")
    private val CONNTRACK_BYTES_REGEX = Regex("""\bbytes=(\d+)""")
    private val CONNTRACK_PKTS_REGEX = Regex("""\bpackets=(\d+)""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    fun classifyPingTier(pingMs: Int): PingColorTier = when {
        pingMs < 0 -> PingColorTier.UNKNOWN
        pingMs < 60 -> PingColorTier.GOOD
        pingMs < 120 -> PingColorTier.WARN
        else -> PingColorTier.HIGH
    }

    fun formatPingText(pingMs: Int, jitterMs: Int = -1, compact: Boolean = false): String {
        if (pingMs < 0) return "-- ms"
        return if (!compact && jitterMs >= 0) "${pingMs}ms ±$jitterMs" else "${pingMs}ms"
    }

    fun computeJitterMs(prevRttMs: Float, curRttMs: Float, kernelRttVarMs: Float?): Int {
        if (kernelRttVarMs != null && kernelRttVarMs.isFinite() && kernelRttVarMs >= 0f) {
            return kernelRttVarMs.roundToInt().coerceAtLeast(0)
        }
        if (prevRttMs >= 0f && prevRttMs.isFinite() && curRttMs >= 0f && curRttMs.isFinite()) {
            return abs(curRttMs - prevRttMs).roundToInt()
        }
        return -1
    }

    fun normalizeIp(rawIp: String): String {
        var s = rawIp.trim().removePrefix("[").removeSuffix("]")
        val zoneIdx = s.indexOf('%')
        if (zoneIdx > 0) s = s.substring(0, zoneIdx)
        if (s.startsWith("::ffff:", ignoreCase = true)) {
            s = s.substring(7)
        }
        return s
    }

    fun isRoutableRemoteIp(rawIp: String): Boolean {
        val ip = normalizeIp(rawIp)
        if (ip.isEmpty()) return false
        if (ip == "0.0.0.0" || ip == "::" || ip == "::1" || ip == "*") return false
        if (ip.startsWith("127.")) return false
        if (ip.startsWith("169.254.")) return false
        val low = ip.lowercase(Locale.US)
        if (low.startsWith("fe80:") || low.startsWith("ff")) return false
        // Filter IPv4 multicast 224.0.0.0 - 239.255.255.255
        val firstOctet = ip.substringBefore('.').toIntOrNull()
        if (firstOctet != null && (firstOctet in 224..239)) return false
        return true
    }

    /** Parses `host:port` or `[ipv6]:port` peer token from `ss`. */
    fun parseHostPort(token: String): Pair<String, Int>? {
        val t = token.trim()
        if (t.isEmpty() || t == "*:*" || t == "*:*") return null
        val lastColon = t.lastIndexOf(':')
        if (lastColon <= 0 || lastColon == t.length - 1) return null
        val hostPart = normalizeIp(t.substring(0, lastColon))
        val portPart = t.substring(lastColon + 1).toIntOrNull() ?: return null
        if (portPart <= 0 || !isRoutableRemoteIp(hostPart)) return null
        return hostPart to portPart
    }

    /**
     * Parses `ss -tine` or `ss -uine` output and returns candidate remote endpoints owned by [targetUid].
     */
    fun parseSsSockets(
        ssOutput: String,
        protocol: String,
        targetUid: Int,
        requireEstablished: Boolean = true
    ): List<GameRemoteEndpoint> {
        if (ssOutput.isBlank() || targetUid < 0) return emptyList()
        val results = mutableListOf<GameRemoteEndpoint>()
        // v6.1.8: single pass with one-line lookahead (no intermediate line list).
        val iterator = ssOutput.lineSequence().iterator()
        var pending: String? = null
        while (true) {
            val line = pending ?: if (iterator.hasNext()) iterator.next() else break
            pending = null
            if (line.isBlank() || line.startsWith("Netid") || line.startsWith("State")) continue
            if (line[0].isWhitespace()) continue
            var nextInfo = ""
            if (iterator.hasNext()) {
                val nextLine = iterator.next()
                if (nextLine.isNotEmpty() && nextLine[0].isWhitespace()) {
                    nextInfo = nextLine
                } else {
                    pending = nextLine
                }
            }

            val tokens = line.trim().split(WHITESPACE_REGEX)
            if (tokens.size < 4) continue
            val state = tokens[0]
            if (requireEstablished && !state.equals("ESTAB", ignoreCase = true) && !state.equals("ESTABLISHED", ignoreCase = true)) {
                continue
            }
            val combined = if (nextInfo.isEmpty()) line else "$line $nextInfo"
            val uid = UID_REGEX.find(combined)?.groupValues?.get(1)?.toIntOrNull()
            if (uid != targetUid) continue

            // ss -t/-u header columns: State Recv-Q Send-Q Local Peer ...
            val peerToken = when {
                tokens.size >= 5 && tokens[1].toLongOrNull() != null && tokens[2].toLongOrNull() != null -> tokens[4]
                tokens.size >= 4 -> tokens[3]
                else -> ""
            }
            val hostPort = parseHostPort(peerToken)
            if (hostPort != null) {
                val rttMatch = RTT_REGEX.find(combined)
                val rttMs = rttMatch?.groupValues?.get(1)?.toFloatOrNull()
                val rttVarMs = rttMatch?.groupValues?.getOrNull(2)?.toFloatOrNull()
                val bytesAcked = BYTES_ACKED_REGEX.find(combined)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val bytesRecv = BYTES_RECV_REGEX.find(combined)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val bytesSent = BYTES_SENT_REGEX.find(combined)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val segsOut = SEGS_OUT_REGEX.find(combined)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val segsIn = SEGS_IN_REGEX.find(combined)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val score = maxOf(bytesAcked + bytesRecv, bytesSent + bytesRecv, (segsOut + segsIn) * 64L, 1L)
                results += GameRemoteEndpoint(
                    ip = hostPort.first,
                    port = hostPort.second,
                    protocol = protocol,
                    trafficScore = score,
                    kernelRttMs = rttMs,
                    kernelRttVarMs = rttVarMs
                )
            }
        }
        return results
    }

    /**
     * Parses `/proc/net/tcp`, `/proc/net/tcp6`, `/proc/net/udp`, or `/proc/net/udp6`
     * for sockets belonging to [targetUid]. Returns list of `(localPort, remoteIp, remotePort)`.
     */
    fun parseProcNetEndpoints(
        procOutput: String,
        isIpv6: Boolean,
        targetUid: Int,
        requireEstablished: Boolean = true
    ): List<Triple<Int, String, Int>> {
        if (procOutput.isBlank() || targetUid < 0) return emptyList()
        val out = mutableListOf<Triple<Int, String, Int>>()
        for (rawLine in procOutput.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("sl")) continue
            val cols = line.split(WHITESPACE_REGEX)
            if (cols.size < 8) continue
            val stateHex = cols[3]
            if (requireEstablished && stateHex != "01") continue
            val uid = cols[7].toIntOrNull() ?: continue
            if (uid != targetUid) continue

            val localPort = cols[1].substringAfter(':', "").toIntOrNull(16) ?: 0
            val remHex = cols[2]
            val colonIdx = remHex.indexOf(':')
            if (colonIdx <= 0) continue
            val ipHex = remHex.substring(0, colonIdx)
            val portHex = remHex.substring(colonIdx + 1)
            val remPort = portHex.toIntOrNull(16) ?: continue
            if (remPort <= 0) continue
            val remIp = if (isIpv6) decodeProcIpv6(ipHex) else decodeProcIpv4(ipHex)
            if (remIp != null && isRoutableRemoteIp(remIp)) {
                out += Triple(localPort, normalizeIp(remIp), remPort)
            }
        }
        return out
    }

    private fun decodeProcIpv4(hex: String): String? {
        if (hex.length != 8) return null
        val v = hex.toLongOrNull(16) ?: return null
        // Kernel prints IPv4 in host byte order (little-endian on ARM/ARM64/x86 Android).
        val b0 = (v and 0xFFL).toInt()
        val b1 = ((v shr 8) and 0xFFL).toInt()
        val b2 = ((v shr 16) and 0xFFL).toInt()
        val b3 = ((v shr 24) and 0xFFL).toInt()
        return "$b0.$b1.$b2.$b3"
    }

    private fun decodeProcIpv6(hex: String): String? {
        if (hex.length != 32) return null
        // Check for IPv4-mapped ::ffff:AABBCCDD -> 00000000 00000000 FFFF0000 <le-ipv4>
        val w0 = hex.substring(0, 8)
        val w1 = hex.substring(8, 16)
        val w2 = hex.substring(16, 24).uppercase(Locale.US)
        val w3 = hex.substring(24, 32)
        if (w0 == "00000000" && w1 == "00000000" && (w2 == "FFFF0000" || w2 == "0000FFFF")) {
            return decodeProcIpv4(w3)
        }
        val words = Array(4) { idx ->
            val chunk = hex.substring(idx * 8, idx * 8 + 8)
            val v = chunk.toLongOrNull(16) ?: return null
            val hi = (((v and 0xFFL) shl 8) or ((v shr 8) and 0xFFL)).toInt()
            val lo = ((((v shr 16) and 0xFFL) shl 8) or ((v shr 24) and 0xFFL)).toInt()
            String.format(Locale.US, "%x:%x", hi, lo)
        }
        return words.joinToString(":")
    }

    /**
     * Parses `/proc/net/nf_conntrack` to find the busiest UDP remote endpoint matching the game's
     * local UDP source ports or already-known candidate remote IPs.
     */
    fun parseConntrackUdpEndpoints(
        conntrackOutput: String,
        gameUdpLocalPorts: Set<Int>,
        candidateIps: Set<String>
    ): List<GameRemoteEndpoint> {
        if (conntrackOutput.isBlank()) return emptyList()
        if (gameUdpLocalPorts.isEmpty() && candidateIps.isEmpty()) return emptyList()
        val byEndpoint = LinkedHashMap<Pair<String, Int>, Long>()
        for (line in conntrackOutput.lineSequence()) {
            if (!line.contains("udp", ignoreCase = true)) continue
            val dst = normalizeIp(CONNTRACK_DST_REGEX.find(line)?.groupValues?.get(1).orEmpty())
            val dport = CONNTRACK_DPORT_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (!isRoutableRemoteIp(dst) || dport <= 0) continue
            val sport = CONNTRACK_SPORT_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            if (sport !in gameUdpLocalPorts && dst !in candidateIps) continue
            val bytes = CONNTRACK_BYTES_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val pkts = CONNTRACK_PKTS_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val score = maxOf(bytes, pkts * 64L, 1L)
            val key = dst to dport
            byEndpoint[key] = (byEndpoint[key] ?: 0L) + score
        }
        return byEndpoint.entries.map { (k, score) ->
            GameRemoteEndpoint(ip = k.first, port = k.second, protocol = "UDP", trafficScore = score)
        }
    }

    /** Parses `ss -ti` output to find kernel `rtt`/`rttvar` for `[remoteIp]:[remotePort]`. */
    fun parseSsRttForEndpoint(ssTiOutput: String, remoteIp: String, remotePort: Int): Pair<Float, Float?>? {
        if (ssTiOutput.isBlank() || remoteIp.isBlank()) return null
        val targetIp = normalizeIp(remoteIp)
        val lines = ssTiOutput.lineSequence().toList()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val nextInfo = if (i + 1 < lines.size && lines[i + 1].isNotEmpty() && lines[i + 1][0].isWhitespace()) {
                i++
                lines[i]
            } else ""
            if (line.contains(targetIp) && (remotePort <= 0 || line.contains(":$remotePort"))) {
                val combined = "$line $nextInfo"
                val m = RTT_REGEX.find(combined)
                val rtt = m?.groupValues?.get(1)?.toFloatOrNull()
                if (rtt != null) {
                    val rttVar = m.groupValues.getOrNull(2)?.toFloatOrNull()
                    return rtt to rttVar
                }
            }
            i++
        }
        return null
    }

    /** Picks the single busiest remote endpoint (prefers TCP if tied on equal low scores, otherwise highest bytes). */
    fun pickBusiestEndpoint(candidates: List<GameRemoteEndpoint>): GameRemoteEndpoint? {
        if (candidates.isEmpty()) return null
        return candidates.maxWithOrNull(
            compareBy<GameRemoteEndpoint> { it.trafficScore }
                .thenBy { if (it.kernelRttMs != null) 1 else 0 }
                .thenBy { if (it.protocol == "TCP") 1 else 0 }
        )
    }

    /**
     * v5.1.6: how likely an endpoint is the real game server. 0 = never (LAN/loopback/multicast, DNS, NTP, mDNS, DHCP),
     * 1 = web/background traffic (80/443/8080/8443, push 5228-5230, STUN 3478: CDNs, analytics, ads, voice),
     * 2 = anything else (game servers normally live on high custom ports).
     */
    fun endpointTier(e: GameRemoteEndpoint): Int {
        val ip = normalizeIp(e.ip)
        if (ip.isBlank() || !isRoutableRemoteIp(ip)) return 0
        // Private LAN / carrier-NAT ranges are your own router or gateway, never the game server.
        val o = ip.split('.')
        if (o.size == 4) {
            val a = o[0].toIntOrNull() ?: -1
            val b = o[1].toIntOrNull() ?: -1
            if (a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 100 && b in 64..127)) return 0
        }
        val low = ip.lowercase(Locale.US)
        if (low.startsWith("fc") || low.startsWith("fd")) return 0
        return when (e.port) {
            53, 67, 68, 123, 853, 1900, 5353 -> 0
            80, 443, 8080, 8443, 5228, 5229, 5230, 3478 -> 1
            else -> 2
        }
    }

    /**
     * v5.1.6: picks the game's server instead of just the connection with the most lifetime bytes (that was usually a
     * CDN/analytics TCP socket, so the ping looked random). Highest tier wins; inside it real-time UDP beats TCP, then
     * traffic. It also sticks to the endpoint it already locked on to (while it is still there and of the same protocol)
     * so the reading does not jump between servers every poll.
     */
    fun pickGameEndpoint(
        candidates: List<GameRemoteEndpoint>,
        previousKey: String = "",
        gamePackage: String = ""
    ): GameRemoteEndpoint? {
        val usable = candidates.filter { endpointTier(it) > 0 }
        if (usable.isEmpty()) return null
        val bestTier = usable.maxOf { endpointTier(it) }
        val top = usable.filter { endpointTier(it) == bestTier }
        val best = top.maxWithOrNull(
            // v7.5.1: a port the publisher documents for this game's match traffic outranks everything else.
            compareBy<GameRemoteEndpoint> { if (GamePortHints.isMatchPort(gamePackage, it.protocol, it.port)) 1 else 0 }
                .thenBy { if (it.protocol == "UDP") 1 else 0 }
                .thenBy { it.trafficScore }
                .thenBy { if (it.kernelRttMs != null) 1 else 0 }
        ) ?: return null
        val prev = top.firstOrNull { "${it.protocol}:${it.ip}:${it.port}" == previousKey }
        val prevHinted = prev != null && GamePortHints.isMatchPort(gamePackage, prev.protocol, prev.port)
        val bestHinted = GamePortHints.isMatchPort(gamePackage, best.protocol, best.port)
        return if (prev != null && prev.protocol == best.protocol && (prevHinted || !bestHinted)) prev else best
    }

    /** Median of the samples (robust against a single spike); returns [fallback] when empty. */
    fun medianMs(samples: Collection<Float>, fallback: Float): Float {
        if (samples.isEmpty()) return fallback
        val sorted = samples.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
    }

    /** Parses `ping -c 1` stdout (`time=38.4 ms`) into milliseconds. */
    fun parseIcmpPingMs(pingOutput: String): Float? {
        val m = PING_TIME_REGEX.find(pingOutput)
        return m?.groupValues?.get(1)?.toFloatOrNull()
    }

    /** v7.5.1: median of every `time=` value in a multi-packet `ping` output, or null when none replied. */
    fun parseIcmpPingMedianMs(pingOutput: String): Float? {
        val all = PING_TIME_REGEX
            .findAll(pingOutput).mapNotNull { it.groupValues[1].toFloatOrNull() }.toList()
        if (all.isEmpty()) return null
        return medianMs(all, all.first())
    }

    /** Parses `/proc/meminfo` text (stops scanning once required keys are collected). */
    fun parseProcMemInfo(memInfoText: String): RamUsageInfo {
        var totalKb = -1L
        var availKb = -1L
        var freeKb = 0L
        var buffersKb = 0L
        var cachedKb = 0L
        for (line in memInfoText.lineSequence()) {
            when {
                line.startsWith("MemTotal:") -> totalKb = extractKb(line)
                line.startsWith("MemAvailable:") -> availKb = extractKb(line)
                line.startsWith("MemFree:") -> freeKb = extractKb(line)
                line.startsWith("Buffers:") -> buffersKb = extractKb(line)
                line.startsWith("Cached:") -> cachedKb = extractKb(line)
            }
            if (totalKb > 0L && availKb >= 0L) break
        }
        if (totalKb <= 0L) return RamUsageInfo()
        val effectiveAvailKb = if (availKb >= 0L) availKb else (freeKb + buffersKb + cachedKb)
        val usedKb = (totalKb - effectiveAvailKb).coerceIn(0L, totalKb)
        val totalMb = (totalKb / 1024L).toInt()
        val usedMb = (usedKb / 1024L).toInt()
        val usedPct = ((usedKb * 100f) / totalKb.toFloat()).roundToInt().coerceIn(0, 100)
        return RamUsageInfo(totalMb = totalMb, usedMb = usedMb, usedPct = usedPct)
    }

    private fun extractKb(line: String): Long {
        val colon = line.indexOf(':')
        if (colon < 0) return -1L
        var i = colon + 1
        val n = line.length
        while (i < n && !line[i].isDigit()) i++
        var valKb = 0L
        var any = false
        while (i < n && line[i].isDigit()) {
            valKb = valKb * 10L + (line[i] - '0')
            any = true
            i++
        }
        return if (any) valKb else -1L
    }

    fun formatRamCompact(info: RamUsageInfo): String =
        if (info.totalMb <= 0) "--%" else "${info.usedPct}%"

    fun formatRamUsedTotal(info: RamUsageInfo): String {
        if (info.totalMb <= 0) return "--"
        val usedGb = info.usedMb / 1024f
        val totalGb = info.totalMb / 1024f
        return String.format(Locale.US, "%.1f/%.1fG (%d%%)", usedGb, totalGb, info.usedPct)
    }
}

/**
 * Fixed-capacity ring buffer for FPS sparkline rendering with zero per-frame allocations.
 */
class FpsSparklineBuffer(val capacity: Int = 60) {
    private val samples = FloatArray(capacity)
    private val scratch = FloatArray(capacity)
    private var head = 0
    private var count = 0

    var minSample: Float = 0f
        private set
    var maxSample: Float = 0f
        private set
    var onePctLow: Float = -1f
        private set

    fun add(fps: Float) {
        if (!fps.isFinite() || fps < 0f) return
        samples[head] = fps
        head = (head + 1) % capacity
        if (count < capacity) count++
        recomputeStats()
    }

    private fun recomputeStats() {
        if (count == 0) {
            minSample = 0f
            maxSample = 0f
            onePctLow = -1f
            return
        }
        var lo = Float.MAX_VALUE
        var hi = 0f
        for (i in 0 until count) {
            val v = samples[i]
            if (v < lo) lo = v
            if (v > hi) hi = v
            scratch[i] = v
        }
        // Small insertion sort on <=60 floats directly inside pre-allocated scratch array (0 allocations).
        for (i in 1 until count) {
            val key = scratch[i]
            var j = i - 1
            while (j >= 0 && scratch[j] > key) {
                scratch[j + 1] = scratch[j]
                j--
            }
            scratch[j + 1] = key
        }
        val idx = ((count - 1) * 0.01f).toInt().coerceIn(0, count - 1)
        minSample = if (lo == Float.MAX_VALUE) 0f else lo
        maxSample = hi
        onePctLow = scratch[idx]
    }

    /** Copies chronological samples (oldest -> newest) into [dest] and returns copied count. */
    fun copyChronological(dest: FloatArray): Int {
        val n = minOf(count, dest.size)
        if (n <= 0) return 0
        val start = if (count < capacity) 0 else head
        for (i in 0 until n) {
            dest[i] = samples[(start + i) % capacity]
        }
        return n
    }

    fun size(): Int = count

    fun reset() {
        head = 0
        count = 0
        minSample = 0f
        maxSample = 0f
        onePctLow = -1f
    }
}

object FlagshipHudMath {
    /** v5.1.6: auto unit. 1 GHz and above shows GHz; below that MHz (a CPU rarely goes there, but it is handled). */
    fun formatCpuGhz(khz: Long): Pair<String, String> {
        if (khz <= 0L) return "--" to "GHz"
        if (khz < 1_000_000L) return "${khz / 1000L}" to "MHz"
        return String.format(Locale.US, "%.2f", khz / 1_000_000f) to "GHz"
    }

    /** v5.1.6: auto unit. 1000 MHz and above shows GHz (1.70 GHz) instead of 1700 MHz. */
    fun formatGpuMhz(khz: Long): Pair<String, String> {
        if (khz <= 0L) return "--" to "MHz"
        if (khz >= 1_000_000L) return String.format(Locale.US, "%.2f", khz / 1_000_000f) to "GHz"
        return "${khz / 1000L}" to "MHz"
    }

    /** Compact text for overlays that show value + unit in one string, e.g. "1.70GHz" or "342MHz". */
    fun formatFreqMhzText(mhz: Long): String {
        if (mhz <= 0L) return "--"
        return if (mhz >= 1000L) String.format(Locale.US, "%.2fGHz", mhz / 1000f) else "${mhz}MHz"
    }

    fun formatTimeRemaining(minutes: Int): String = when {
        minutes < 0 -> "--"
        minutes < 60 -> "${minutes}m"
        else -> String.format(Locale.US, "%.1fh", minutes / 60f)
    }

    fun formatNetSpeedBytesPerSec(bytesPerSec: Long): String {
        val b = bytesPerSec.coerceAtLeast(0L)
        return if (b >= 1024L * 1024L) {
            String.format(Locale.US, "%.2f MB/S", b / (1024f * 1024f))
        } else {
            String.format(Locale.US, "%.2f KB/S", b / 1024f)
        }
    }

    fun activeSegments(pct: Int, totalSegments: Int): Int {
        if (totalSegments <= 0) return 0
        val clamped = pct.coerceIn(0, 100)
        if (clamped == 0) return 0
        return ((clamped / 100f) * totalSegments).roundToInt().coerceIn(1, totalSegments)
    }
}

/**
 * v7.5.1: ports a game's publisher documents for its match traffic. Only publisher-documented ports are listed here:
 * community port lists for mobile games (router/QoS forums) are unverified and differ per region, so they are not used.
 * An empty entry means "not documented": the endpoint is then chosen from what the phone actually shows (see the
 * `Ping candidates` log line, which records the real ports so a verified entry can be added).
 *
 * Sources: Activision Support, "Ports Used for Call of Duty Games" - Call of Duty: Mobile (Android / iOS):
 * TCP 80, 443, 65010 (lobby), 65050 (chat); UDP 7500-8000.
 */
object GamePortHints {
    private val UDP_MATCH_PORTS: Map<String, List<IntRange>> = mapOf(
        "com.activision.callofduty.shooter" to listOf(7500..8000)
    )

    fun isMatchPort(gamePackage: String, protocol: String, port: Int): Boolean {
        if (gamePackage.isEmpty() || protocol != "UDP") return false
        return UDP_MATCH_PORTS[gamePackage]?.any { port in it } == true
    }
}
