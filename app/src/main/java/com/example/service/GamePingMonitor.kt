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

import android.content.Context
import android.os.Build
import com.example.governor.GovernorEngine
import com.example.model.GovernorMode
import com.example.model.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Shared single-coroutine monitor for Phase 2's active game-server Ping reading.
 * Runs at most once every 3 seconds ONLY while:
 * - overlayShowPing is enabled
 * - a configured game is in the foreground (GAME mode + foregroundPackage in gamePackages)
 * - the screen is interactive
 * - at least one consumer UI (Overlay or Flagship Quick HUD) is visible.
 * Cancelled immediately otherwise.
 */
class GamePingMonitor(
    context: Context,
    private val engine: GovernorEngine,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val screenInteractive = MutableStateFlow(true)
    private val consumers = MutableStateFlow<Set<String>>(emptySet())

    private val _snapshot = MutableStateFlow(PingSnapshot())
    val snapshot: StateFlow<PingSnapshot> = _snapshot.asStateFlow()

    private var watchJob: Job? = null
    private var pingJob: Job? = null
    private var lastUidPkg: String = ""
    private var lastUid: Int = -1
    private var lastRttMs: Float = -1f
    private var lastEndpointKey: String = ""
    private var lastDiagKey: String = ""
    private val recentRtt = ArrayDeque<Float>()

    fun start() {
        if (watchJob?.isActive == true) return
        watchJob = scope.launch(Dispatchers.Main.immediate) {
            combine(
                engine.config.map { it.overlayShowPing to it.gamePackages }.distinctUntilChanged(),
                engine.telemetry.map { Triple(it.isRunning, it.activeMode, it.foregroundPackage) }.distinctUntilChanged(),
                screenInteractive,
                consumers
            ) { (showPing, games), (running, mode, fgPkg), interactive, activeConsumers ->
                val activeGame = running && interactive && (showPing || "gt" in activeConsumers) &&
                    activeConsumers.isNotEmpty() &&
                    mode == GovernorMode.GAME &&
                    fgPkg.isNotBlank() &&
                    fgPkg in games
                if (activeGame) fgPkg else ""
            }.distinctUntilChanged().collect { activePkg ->
                if (activePkg.isNotEmpty()) {
                    startPolling(activePkg)
                } else {
                    stopPolling()
                }
            }
        }
    }

    fun setScreenInteractive(interactive: Boolean) {
        screenInteractive.value = interactive
    }

    fun setConsumerActive(tag: String, active: Boolean) {
        val cur = consumers.value
        val next = if (active) cur + tag else cur - tag
        if (next != cur) consumers.value = next
    }

    fun stop() {
        watchJob?.cancel()
        watchJob = null
        stopPolling()
    }

    private fun startPolling(pkg: String) {
        pingJob?.cancel()
        lastRttMs = -1f
        lastEndpointKey = ""
        recentRtt.clear()
        pingJob = scope.launch(Dispatchers.IO) {
            var pollCount = 0L
            while (isActive) {
                val snap = sampleOnce(pkg, pollCount)
                pollCount++
                _snapshot.value = snap
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopPolling() {
        pingJob?.cancel()
        pingJob = null
        lastRttMs = -1f
        lastEndpointKey = ""
        recentRtt.clear()
        if (_snapshot.value != PingSnapshot()) {
            _snapshot.value = PingSnapshot()
        }
    }

    private fun resolveUid(pkg: String): Int {
        if (pkg == lastUidPkg && lastUid >= 0) return lastUid
        return try {
            val pm = appContext.packageManager
            val uid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                pm.getPackageUid(pkg, 0)
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0).uid
            }
            lastUidPkg = pkg
            lastUid = uid
            uid
        } catch (_: Throwable) {
            -1
        }
    }

    private suspend fun sampleOnce(pkg: String, pollCount: Long): PingSnapshot {
        val uid = resolveUid(pkg)
        if (uid < 0) return PingSnapshot()

        // 1. Primary fast probe via ss (TCP & UDP with UID and internal info)
        val ssRes = engine.scanShell.exec(SS_PROBE_CMD)
        val ssOut = ssRes.stdout
        val tcpMarker = "===SS_UDP==="
        val splitIdx = ssOut.indexOf(tcpMarker)
        val ssTcpOut = if (splitIdx >= 0) ssOut.substring(0, splitIdx) else ssOut
        val ssUdpOut = if (splitIdx >= 0) ssOut.substring(splitIdx + tcpMarker.length) else ""

        val candidates = ArrayList<GameRemoteEndpoint>(4)
        candidates += OverlayExtrasLogic.parseSsSockets(ssTcpOut, "TCP", uid, requireEstablished = true)
        val ssUdpCandidates = OverlayExtrasLogic.parseSsSockets(ssUdpOut, "UDP", uid, requireEstablished = false)
        candidates += ssUdpCandidates

        // 2. Fallback to /proc/net/tcp + /proc/net/udp + nf_conntrack if ss omitted uid or returned no TCP ESTAB.
        // v6.1.8: UDP conntrack fallback only every Nth poll (not every 3 s poll) to cut root-shell round-trips.
        val udpFallbackDue = ssUdpCandidates.isNotEmpty() &&
            pollCount % UDP_FALLBACK_EVERY_N_POLLS == 0L
        if (candidates.isEmpty() || udpFallbackDue) {
            val procOut = engine.scanShell.exec(PROC_NET_FALLBACK_CMD).stdout
            val procTcp4 = sectionBetween(procOut, "===TCP4===", "===TCP6===")
            val procTcp6 = sectionBetween(procOut, "===TCP6===", "===UDP4===")
            val procUdp4 = sectionBetween(procOut, "===UDP4===", "===UDP6===")
            val procUdp6 = sectionBetween(procOut, "===UDP6===", "===CONN===")
            val conntrack = sectionAfter(procOut, "===CONN===")

            if (candidates.none { it.protocol == "TCP" }) {
                val procTcps = OverlayExtrasLogic.parseProcNetEndpoints(procTcp4, false, uid, true) +
                    OverlayExtrasLogic.parseProcNetEndpoints(procTcp6, true, uid, true)
                for ((_, ip, port) in procTcps) {
                    val rttPair = OverlayExtrasLogic.parseSsRttForEndpoint(ssTcpOut, ip, port)
                    candidates += GameRemoteEndpoint(
                        ip = ip,
                        port = port,
                        protocol = "TCP",
                        trafficScore = 2L,
                        kernelRttMs = rttPair?.first,
                        kernelRttVarMs = rttPair?.second
                    )
                }
            }

            val procUdps = OverlayExtrasLogic.parseProcNetEndpoints(procUdp4, false, uid, requireEstablished = false) +
                OverlayExtrasLogic.parseProcNetEndpoints(procUdp6, true, uid, requireEstablished = false)
            val udpPorts = HashSet<Int>(procUdps.size + 4).apply {
                procUdps.forEach { if (it.first > 0) add(it.first) }
            }
            val udpIps = HashSet<String>(candidates.size + procUdps.size).apply {
                ssUdpCandidates.forEach { add(it.ip) }
                procUdps.forEach { add(it.second) }
            }
            val conntrackUdp = OverlayExtrasLogic.parseConntrackUdpEndpoints(conntrack, udpPorts, udpIps)
            if (conntrackUdp.isNotEmpty()) {
                candidates += conntrackUdp
            } else {
                for ((_, ip, port) in procUdps) {
                    candidates += GameRemoteEndpoint(ip = ip, port = port, protocol = "UDP", trafficScore = 1L)
                }
            }
        }

        val best = OverlayExtrasLogic.pickGameEndpoint(candidates, lastEndpointKey, pkg) ?: return PingSnapshot()
        val endpointKey = "${best.protocol}:${best.ip}:${best.port}"
        if (endpointKey != lastEndpointKey) {
            lastRttMs = -1f
            lastEndpointKey = endpointKey
            recentRtt.clear()
        }

        var rttMs: Float? = best.kernelRttMs
        val rttVarMs: Float? = best.kernelRttVarMs
        var source = if (rttMs != null) "kernel" else ""

        if (rttMs == null) {
            val fb = measureFallbackRttMs(best.ip, best.port)
            rttMs = fb?.first
            source = fb?.second.orEmpty()
        }
        // v7.4: one log line per endpoint/method change, so a wrong ping can be traced to the connection it measured.
        val diagKey = "$endpointKey/$source"
        if (diagKey != lastDiagKey) {
            lastDiagKey = diagKey
            // v7.5.1: the real ports this game shows, so a verified port range can be added to GamePortHints.
            engine.log(
                LogLevel.INFO,
                "Ping",
                "candidates for $pkg: " + candidates.sortedByDescending { it.trafficScore }.take(6).joinToString("; ") {
                    "${it.protocol} ${it.ip}:${it.port} score=${it.trafficScore}"
                }
            )
            engine.log(
                LogLevel.INFO,
                "Ping",
                "endpoint ${best.protocol} ${best.ip}:${best.port} via ${source.ifEmpty { "none" }} " +
                    "(candidates=${candidates.size}, rtt=${rttMs?.let { String.format("%.0f", it) } ?: "n/a"} ms)"
            )
        }
        if (rttMs == null || !rttMs.isFinite() || rttMs < 0f) {
            return PingSnapshot(protocol = best.protocol, remoteHost = best.ip)
        }

        val jitter = OverlayExtrasLogic.computeJitterMs(lastRttMs, rttMs, rttVarMs)
        lastRttMs = rttMs
        // v5.1.6: show the median of the last few samples so one slow reply does not make the number jump.
        recentRtt.addLast(rttMs)
        while (recentRtt.size > 5) recentRtt.removeFirst()
        val rounded = OverlayExtrasLogic.medianMs(recentRtt, rttMs).roundToInt().coerceAtLeast(1)
        return PingSnapshot(
            pingMs = rounded,
            jitterMs = jitter,
            protocol = best.protocol,
            remoteHost = best.ip,
            colorTier = OverlayExtrasLogic.classifyPingTier(rounded)
        )
    }

    /** Returns the RTT in ms and how it was measured ("icmp" or "tcp-connect"). */
    private suspend fun measureFallbackRttMs(ip: String, port: Int): Pair<Float, String>? {
        // Short ICMP ping first (1 packet, 1s timeout), then TCP connect fallback if ICMP is blocked.
        // v7.5.1: three quick packets and the median (one packet was often an outlier; the game's own ping is smoothed).
        val multiOut = engine.scanShell.exec("ping -c 3 -W 1 -i 0.2 $ip 2>/dev/null").stdout
        OverlayExtrasLogic.parseIcmpPingMedianMs(multiOut)?.let { return it to "icmp" }
        val icmpOut = engine.scanShell.exec("ping -c 1 -W 1 $ip 2>/dev/null").stdout
        OverlayExtrasLogic.parseIcmpPingMs(icmpOut)?.let { return it to "icmp" }

        if (port <= 0) return null
        return try {
            val t0 = System.nanoTime()
            Socket().use { sock ->
                sock.connect(InetSocketAddress(ip, port), 1000)
            }
            ((System.nanoTime() - t0) / 1_000_000f).takeIf { it in 0.1f..2000f }?.let { it to "tcp-connect" }
        } catch (_: Throwable) {
            null
        }
    }

    private fun sectionBetween(src: String, startMarker: String, endMarker: String): String {
        val s = src.indexOf(startMarker)
        if (s < 0) return ""
        val contentStart = s + startMarker.length
        val e = src.indexOf(endMarker, contentStart)
        return if (e < 0) src.substring(contentStart) else src.substring(contentStart, e)
    }

    private fun sectionAfter(src: String, marker: String): String {
        val s = src.indexOf(marker)
        return if (s < 0) "" else src.substring(s + marker.length)
    }

    private fun Float.roundToInt(): Int = kotlin.math.round(this).toInt()

    companion object {
        private const val POLL_INTERVAL_MS = 3000L
        private const val UDP_FALLBACK_EVERY_N_POLLS = 3L
        private const val SS_PROBE_CMD =
            "(ss -tine 2>/dev/null || ss -ti 2>/dev/null); echo '===SS_UDP==='; (ss -uine 2>/dev/null || ss -ui 2>/dev/null)"
        private const val PROC_NET_FALLBACK_CMD =
            "echo '===TCP4==='; cat /proc/net/tcp 2>/dev/null; " +
                "echo '===TCP6==='; cat /proc/net/tcp6 2>/dev/null; " +
                "echo '===UDP4==='; cat /proc/net/udp 2>/dev/null; " +
                "echo '===UDP6==='; cat /proc/net/udp6 2>/dev/null; " +
                "echo '===CONN==='; (cat /proc/net/nf_conntrack 2>/dev/null || cat /proc/net/ip_conntrack 2>/dev/null) | head -n 80"
    }
}
