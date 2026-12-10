package com.example

import com.example.governor.CpuInfo
import com.example.governor.KswapdRelief
import com.example.governor.MemSetup
import com.example.governor.MemoryTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KswapdPinTest {
    @Test fun maskAndListRoundTrip() {
        assertEquals(0x3f, MemoryTuning.maskOf(setOf(0, 1, 2, 3, 4, 5)))
        assertEquals(setOf(0, 1, 2, 3, 4, 5), MemoryTuning.cpusOfMask(0x3f))
        assertEquals(setOf(0, 1, 2, 6, 7), MemoryTuning.parseCpuList("0-2,6,7"))
        assertEquals("0-2,6-7", MemoryTuning.formatCpuList(setOf(0, 1, 2, 6, 7)))
        assertEquals("", MemoryTuning.formatCpuList(emptySet()))
    }

    @Test fun scriptUsesHexMaskAndRejectsBadMasks() {
        val sc = MemoryTuning.kswapdScript(0x3f, true)!!
        assertTrue(sc.contains("taskset -p 3f "))
        assertTrue(sc.contains("kswapd*|kcompactd*)"))
        assertFalse(MemoryTuning.kswapdScript(0x3f, false)!!.contains("kcompactd"))
        assertNull(MemoryTuning.kswapdScript(0, true))
        assertNull(MemoryTuning.kswapdScript(0x10000, true))
    }

    @Test fun coreGroupsSplitLittleAndBig() {
        val cpus = (0..5).map { CpuInfo(it, 2_000_000) } + listOf(CpuInfo(6, 2_900_000), CpuInfo(7, 2_900_000))
        val g = MemoryTuning.coreGroups(cpus)
        assertEquals(listOf(setOf(0, 1, 2, 3, 4, 5), setOf(6, 7)), g)
    }

    @Test fun parseReadsDaemonsAndCpus() {
        val snap = MemoryTuning.parse("##MEMD\nkswapd0 156 0-5\nkcompactd0 157 0-7\n##CPUS\n1 2000000\n0 2000000\n")
        assertEquals(2, snap.memDaemons.size)
        assertEquals("0-5", snap.memDaemons.first { it.name == "kswapd0" }.cpus)
        assertEquals(listOf(0, 1), snap.cpus.map { it.id })
    }

    @Test fun bootScriptEndsWithPin() {
        assertFalse(MemSetup(kswapdMask = 0x3f).isEmpty)
        val sc = MemoryTuning.bootScript(MemSetup(kswapdMask = 0x3f))!!
        assertTrue(sc.contains("taskset -p 3f "))
    }

    @Test fun reliefRemovesPartOfTheCut() {
        assertEquals(75f, KswapdRelief.relieve(50f, 50), 0.001f)
        assertEquals(84f, KswapdRelief.relieve(20f, 80), 0.001f)
        assertEquals(100f, KswapdRelief.relieve(100f, 50), 0.001f)
        assertEquals(40f, KswapdRelief.relieve(40f, 0), 0.001f)
        assertTrue(KswapdRelief.relieve(63f, 30) >= 63f)
    }

    @Test fun reliefOnlyAppliesToTheClusterWithPinnedCores() {
        KswapdRelief.set(setOf(0, 1, 2, 3, 4, 5), 50)
        assertTrue(KswapdRelief.appliesTo(listOf(0, 1, 2, 3, 4, 5)))
        assertFalse(KswapdRelief.appliesTo(listOf(6, 7)))
        KswapdRelief.set(setOf(0), 0)
        assertFalse(KswapdRelief.appliesTo(listOf(0)))
        KswapdRelief.clear()
        assertFalse(KswapdRelief.appliesTo(listOf(0)))
    }

    @Test fun artPinScriptOnlyPinsRunningCompilesAndSetsNoProperties() {
        val sc = MemoryTuning.artPinScript(0x3f)!!
        assertTrue(sc.contains("taskset -ap 3f "))
        assertTrue(sc.contains("dex2oat*|odrefresh*"))
        assertTrue(sc.contains("exit ${MemoryTuning.ART_FOUND_EXIT}"))
        assertFalse(sc.contains("setprop"))
        assertTrue(sc.startsWith("(") && sc.trimEnd().endsWith(")"))
        assertNull(MemoryTuning.artPinScript(0))
    }

    @Test fun bootScriptNeverTouchesArt() {
        val sc = MemoryTuning.bootScript(MemSetup(kswapdMask = 0x3f))!!
        assertFalse(sc.contains("dex2oat"))
        assertFalse(sc.contains("setprop"))
    }

    @Test fun readKeepsCompileProcessesInDaemonList() {
        val snap = MemoryTuning.parse("##MEMD\ndex2oat64 900 0-5\nkswapd0 42 0-5\n")
        assertTrue(snap.memDaemons.any { it.name == "dex2oat64" })
    }
}
