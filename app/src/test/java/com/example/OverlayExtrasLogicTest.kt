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

package com.example

import com.example.service.FlagshipHudMath
import com.example.service.FpsSparklineBuffer
import com.example.service.GameRemoteEndpoint
import com.example.service.OverlayExtrasLogic
import com.example.service.PingColorTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayExtrasLogicTest {

    @Test
    fun pingTierClassificationMatchesThresholds() {
        assertEquals(PingColorTier.UNKNOWN, OverlayExtrasLogic.classifyPingTier(-1))
        assertEquals(PingColorTier.GOOD, OverlayExtrasLogic.classifyPingTier(1))
        assertEquals(PingColorTier.GOOD, OverlayExtrasLogic.classifyPingTier(59))
        assertEquals(PingColorTier.WARN, OverlayExtrasLogic.classifyPingTier(60))
        assertEquals(PingColorTier.WARN, OverlayExtrasLogic.classifyPingTier(119))
        assertEquals(PingColorTier.HIGH, OverlayExtrasLogic.classifyPingTier(120))
        assertEquals(PingColorTier.HIGH, OverlayExtrasLogic.classifyPingTier(280))
    }

    @Test
    fun formatPingAndJitterHandlesMissingAndCompact() {
        assertEquals("-- ms", OverlayExtrasLogic.formatPingText(-1, 5, compact = false))
        assertEquals("42ms", OverlayExtrasLogic.formatPingText(42, 7, compact = true))
        assertEquals("42ms ±7", OverlayExtrasLogic.formatPingText(42, 7, compact = false))
        assertEquals("42ms", OverlayExtrasLogic.formatPingText(42, -1, compact = false))

        assertEquals(6, OverlayExtrasLogic.computeJitterMs(30f, 38f, 6.2f))
        assertEquals(8, OverlayExtrasLogic.computeJitterMs(30f, 38f, null))
        assertEquals(-1, OverlayExtrasLogic.computeJitterMs(-1f, 38f, null))
    }

    @Test
    fun ssSocketParserPicksMatchingUidAndExtractsKernelRttAndTraffic() {
        val sampleSs = """
            Netid State      Recv-Q Send-Q Local Address:Port   Peer Address:Port  Process
            ESTAB 0          0      192.168.1.50:49100   104.18.2.10:443       uid:10245 ino:111
                 cubic rtt:42.5/4.2 mss:1400 bytes_acked:12000 bytes_received:45000
            ESTAB 0          0      192.168.1.50:49101   198.51.100.8:7001     uid:10245 ino:112
                 cubic rtt:28.1/1.9 mss:1400 bytes_acked:540000 bytes_received:1200000
            ESTAB 0          0      192.168.1.50:49102   8.8.8.8:443           uid:10099 ino:113
                 cubic rtt:12.0/1.0 bytes_acked:9999999
        """.trimIndent()

        val parsed = OverlayExtrasLogic.parseSsSockets(sampleSs, "TCP", targetUid = 10245, requireEstablished = true)
        assertEquals(2, parsed.size)
        val best = OverlayExtrasLogic.pickBusiestEndpoint(parsed)
        assertNotNull(best)
        assertEquals("198.51.100.8", best!!.ip)
        assertEquals(7001, best.port)
        assertEquals(28.1f, best.kernelRttMs!!, 0.01f)
        assertEquals(1.9f, best.kernelRttVarMs!!, 0.01f)
    }

    @Test
    fun procNetAndConntrackFallbackDecodesEndpointsAndUdpTraffic() {
        // 198.51.100.8 -> 0x086433C6 (little-endian host word) on port 7001 -> 0x1B59
        val procTcp = """
              sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 3201A8C0:BF68 086433C6:1B59 01 00000000:00000000 00:00000000 00000000 10245        0 12345
               1: 0100007F:BF69 0100007F:1F90 01 00000000:00000000 00:00000000 00000000 10245        0 12346
        """.trimIndent()
        val tcpList = OverlayExtrasLogic.parseProcNetEndpoints(procTcp, isIpv6 = false, targetUid = 10245, requireEstablished = true)
        assertEquals(1, tcpList.size)
        assertEquals(49000, tcpList[0].first)
        assertEquals("198.51.100.8", tcpList[0].second)
        assertEquals(7001, tcpList[0].third)

        // ::ffff:203.0.113.5 -> 0000000000000000FFFF0000057100CB, port 0x4E20 (20000)
        val procUdp6 = """
              sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 00000000000000000000000000000000:C350 0000000000000000FFFF0000057100CB:4E20 07 00000000:00000000 00:00000000 00000000 10245        0 99
        """.trimIndent()
        val udpList = OverlayExtrasLogic.parseProcNetEndpoints(procUdp6, isIpv6 = true, targetUid = 10245, requireEstablished = false)
        assertEquals(1, udpList.size)
        assertEquals(50000, udpList[0].first)
        assertEquals("203.0.113.5", udpList[0].second)
        assertEquals(20000, udpList[0].third)

        val conntrack = """
            ipv4 2 udp 17 29 src=192.168.1.50 dst=203.0.113.5 sport=50000 dport=20000 packets=400 bytes=240000 src=203.0.113.5 dst=192.168.1.50 sport=20000 dport=50000 packets=410 bytes=320000
            ipv4 2 udp 17 29 src=192.168.1.50 dst=8.8.8.8 sport=53000 dport=53 packets=2 bytes=140
        """.trimIndent()
        val udpEndpoints = OverlayExtrasLogic.parseConntrackUdpEndpoints(
            conntrackOutput = conntrack,
            gameUdpLocalPorts = setOf(50000),
            candidateIps = setOf("203.0.113.5")
        )
        assertEquals(1, udpEndpoints.size)
        assertEquals("203.0.113.5", udpEndpoints[0].ip)
        assertEquals(20000, udpEndpoints[0].port)
        assertEquals(240000L, udpEndpoints[0].trafficScore)

        val ssTi = """
            ESTAB 0 0 192.168.1.50:49000 198.51.100.8:7001
                 cubic rtt:51.4/6.8 mss:1400
        """.trimIndent()
        val rtt = OverlayExtrasLogic.parseSsRttForEndpoint(ssTi, "198.51.100.8", 7001)
        assertNotNull(rtt)
        assertEquals(51.4f, rtt!!.first, 0.01f)
        assertEquals(6.8f, rtt.second!!, 0.01f)
    }

    @Test
    fun nonRoutableIpsAndIcmpParsingWorkCorrectly() {
        assertFalse(OverlayExtrasLogic.isRoutableRemoteIp("0.0.0.0"))
        assertFalse(OverlayExtrasLogic.isRoutableRemoteIp("127.0.0.1"))
        assertFalse(OverlayExtrasLogic.isRoutableRemoteIp("::1"))
        assertFalse(OverlayExtrasLogic.isRoutableRemoteIp("fe80::1"))
        assertFalse(OverlayExtrasLogic.isRoutableRemoteIp("224.0.0.251"))
        assertTrue(OverlayExtrasLogic.isRoutableRemoteIp("::ffff:104.18.2.10"))

        assertEquals(38.4f, OverlayExtrasLogic.parseIcmpPingMs("64 bytes from 1.1.1.1: icmp_seq=1 ttl=57 time=38.4 ms")!!, 0.01f)
        assertEquals(0.85f, OverlayExtrasLogic.parseIcmpPingMs("64 bytes from 1.1.1.1: icmp_seq=1 ttl=57 time<0.85 ms")!!, 0.01f)
        assertNull(OverlayExtrasLogic.parseIcmpPingMs("100% packet loss"))
    }

    @Test
    fun procMemInfoParsesUsedTotalAndPctAccurately() {
        val memInfo = """
            MemTotal:        8388608 kB
            MemFree:          524288 kB
            MemAvailable:    2097152 kB
            Buffers:          131072 kB
            Cached:          1048576 kB
        """.trimIndent()
        val ram = OverlayExtrasLogic.parseProcMemInfo(memInfo)
        assertEquals(8192, ram.totalMb)
        assertEquals(6144, ram.usedMb)
        assertEquals(75, ram.usedPct)
        assertEquals("75%", OverlayExtrasLogic.formatRamCompact(ram))
        assertEquals("6.0/8.0G (75%)", OverlayExtrasLogic.formatRamUsedTotal(ram))
    }

    @Test
    fun fpsSparklineRingBufferMaintainsChronologicalOrderAndOnePctLow() {
        val buf = FpsSparklineBuffer(60)
        // Push 70 samples: 1..70 so oldest 10 (1..10) are overwritten, remaining 11..70
        for (i in 1..70) {
            buf.add(i.toFloat())
        }
        assertEquals(60, buf.size())
        assertEquals(11f, buf.minSample, 0.01f)
        assertEquals(70f, buf.maxSample, 0.01f)
        assertEquals(11f, buf.onePctLow, 0.01f)

        val out = FloatArray(60)
        val n = buf.copyChronological(out)
        assertEquals(60, n)
        assertEquals(11f, out[0], 0.01f)
        assertEquals(70f, out[59], 0.01f)

        buf.reset()
        assertEquals(0, buf.size())
        assertEquals(-1f, buf.onePctLow, 0.01f)
    }

    @Test
    fun flagshipHudMathFormatsFrequenciesBatteryTimeNetSpeedAndSegments() {
        assertEquals("1.33" to "GHz", FlagshipHudMath.formatCpuGhz(1_330_000L))
        assertEquals("--" to "GHz", FlagshipHudMath.formatCpuGhz(0L))
        assertEquals("342" to "MHz", FlagshipHudMath.formatGpuMhz(342_000L))
        assertEquals("--" to "MHz", FlagshipHudMath.formatGpuMhz(-1L))

        assertEquals("--", FlagshipHudMath.formatTimeRemaining(-1))
        assertEquals("45m", FlagshipHudMath.formatTimeRemaining(45))
        assertEquals("2.5h", FlagshipHudMath.formatTimeRemaining(150))

        assertEquals("0.50 KB/S", FlagshipHudMath.formatNetSpeedBytesPerSec(512L))
        assertEquals("1.50 MB/S", FlagshipHudMath.formatNetSpeedBytesPerSec(1572864L))

        assertEquals(0, FlagshipHudMath.activeSegments(0, 20))
        assertEquals(1, FlagshipHudMath.activeSegments(1, 20))
        assertEquals(10, FlagshipHudMath.activeSegments(50, 20))
        assertEquals(20, FlagshipHudMath.activeSegments(100, 20))
    }

    @Test
    fun busiestEndpointPrefersHigherTrafficThenKernelRttThenTcp() {
        val a = GameRemoteEndpoint("1.1.1.1", 443, "UDP", trafficScore = 5000L)
        val b = GameRemoteEndpoint("2.2.2.2", 443, "TCP", trafficScore = 5000L, kernelRttMs = 30f)
        val c = GameRemoteEndpoint("3.3.3.3", 80, "UDP", trafficScore = 9000L)
        assertEquals(c, OverlayExtrasLogic.pickBusiestEndpoint(listOf(a, b, c)))
        assertEquals(b, OverlayExtrasLogic.pickBusiestEndpoint(listOf(a, b)))
    }

    @Test
    fun flagshipAutoUnits_switchToGhzAtOneThousandMhz() {
        assertEquals("1.70" to "GHz", FlagshipHudMath.formatGpuMhz(1_700_000L))
        assertEquals("1.00" to "GHz", FlagshipHudMath.formatGpuMhz(1_000_000L))
        assertEquals("999" to "MHz", FlagshipHudMath.formatGpuMhz(999_000L))
        assertEquals("800" to "MHz", FlagshipHudMath.formatCpuGhz(800_000L))
        assertEquals("1.00" to "GHz", FlagshipHudMath.formatCpuGhz(1_000_000L))
        assertEquals("1.70GHz", FlagshipHudMath.formatFreqMhzText(1700L))
        assertEquals("342MHz", FlagshipHudMath.formatFreqMhzText(342L))
    }

    @Test
    fun pickGameEndpoint_prefersGameUdpOverWebTcpAndSticks() {
        val cdn = GameRemoteEndpoint("8.8.4.4", 443, "TCP", 9_000_000L, kernelRttMs = 12f)
        val lan = GameRemoteEndpoint("192.168.1.1", 53, "UDP", 99_000_000L)
        val tcpGame = GameRemoteEndpoint("34.10.10.10", 9000, "TCP", 5_000L)
        val udpGame = GameRemoteEndpoint("34.20.20.20", 7777, "UDP", 1L)
        assertEquals(udpGame, OverlayExtrasLogic.pickGameEndpoint(listOf(cdn, lan, tcpGame, udpGame)))
        assertEquals(cdn, OverlayExtrasLogic.pickGameEndpoint(listOf(cdn, lan)))
        val other = GameRemoteEndpoint("34.30.30.30", 7778, "UDP", 500L)
        assertEquals(udpGame, OverlayExtrasLogic.pickGameEndpoint(listOf(udpGame, other), "UDP:34.20.20.20:7777"))
        assertEquals(null, OverlayExtrasLogic.pickGameEndpoint(listOf(lan)))
    }

    @Test
    fun medianMs_ignoresSingleSpike() {
        assertEquals(40f, OverlayExtrasLogic.medianMs(listOf(40f, 41f, 300f, 39f, 40f), -1f), 0.01f)
        assertEquals(-1f, OverlayExtrasLogic.medianMs(emptyList(), -1f), 0.01f)
    }
}

class GamePortHintsTest {
    private fun ep(ip: String, port: Int, proto: String, score: Long) =
        com.example.service.GameRemoteEndpoint(ip, port, proto, score)

    @org.junit.Test fun codmDocumentedUdpRangeOutranksBusierUdp() {
        val voice = ep("34.1.1.1", 9000, "UDP", 900_000L)
        val match = ep("34.2.2.2", 7600, "UDP", 1_000L)
        val pkg = "com.activision.callofduty.shooter"
        org.junit.Assert.assertEquals(match, com.example.service.OverlayExtrasLogic.pickGameEndpoint(listOf(voice, match), "", pkg))
        // an unknown game keeps the old behaviour (busiest UDP)
        org.junit.Assert.assertEquals(voice, com.example.service.OverlayExtrasLogic.pickGameEndpoint(listOf(voice, match), "", "com.netease.newspike"))
        // it moves off a sticky non-hinted endpoint once the documented one appears
        org.junit.Assert.assertEquals(match, com.example.service.OverlayExtrasLogic.pickGameEndpoint(listOf(voice, match), "UDP:34.1.1.1:9000", pkg))
    }

    @org.junit.Test fun icmpMedianUsesAllReplies() {
        val out = "64 bytes from 1.2.3.4: icmp_seq=1 ttl=50 time=120 ms\n64 bytes from 1.2.3.4: icmp_seq=2 ttl=50 time=300 ms\n64 bytes from 1.2.3.4: icmp_seq=3 ttl=50 time=130.5 ms\n"
        org.junit.Assert.assertEquals(130.5f, com.example.service.OverlayExtrasLogic.parseIcmpPingMedianMs(out)!!, 0.01f)
        org.junit.Assert.assertNull(com.example.service.OverlayExtrasLogic.parseIcmpPingMedianMs("no reply"))
    }
}
