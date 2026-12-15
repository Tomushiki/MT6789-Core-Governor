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

import com.example.root.FastReadCore
import com.example.root.FastWriteProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FastWriteProtocolTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun readRequestCarriesTheCountAndEveryPath() {
        val line = FastWriteProtocol.encodeReadRequest(listOf("/proc/stat", "/sys/a"))
        assertEquals("R\t2\t/proc/stat\t/sys/a\n", line)
        assertTrue(line.endsWith("\n"))
    }

    @Test
    fun readReplyRoundTripsMultiLineAndTabbedValues() {
        val values = listOf("cpu  1 2\ncpu0 3 4\n", "plain", "a\tb")
        val reply = FastWriteProtocol.parseReadReply(FastWriteProtocol.encodeReadReply(0, values))
        assertEquals(0, reply?.code)
        assertEquals(values, reply?.values)
    }

    @Test
    fun readReplyHasOneValuePerPath() {
        val values = listOf("", "x", "")
        val reply = FastWriteProtocol.parseReadReply(FastWriteProtocol.encodeReadReply(0, values))
        assertEquals(3, reply?.values?.size)
        assertEquals("", reply?.values?.get(0))
        assertEquals("", reply?.values?.get(2))
    }

    @Test
    fun otherLinesAreNotReadReplies() {
        assertNull(FastWriteProtocol.parseReadReply("CGW:0"))
        assertNull(FastWriteProtocol.parseReadReply("CGW:READY"))
        assertNull(FastWriteProtocol.parseReadReply("garbage"))
    }

    @Test
    fun canReadChecksCountAndSeparators() {
        assertFalse(FastWriteProtocol.canRead(emptyList()))
        assertFalse(FastWriteProtocol.canRead(List(FastWriteProtocol.MAX_READ_PATHS + 1) { "/sys/$it" }))
        assertFalse(FastWriteProtocol.canRead(listOf("/sys/bad\tpath")))
        assertTrue(FastWriteProtocol.canRead(listOf("/proc/stat", "/sys/a")))
    }

    @Test
    fun fastReadCoreReturnsOneValuePerPathAndEmptyForMissingFiles() {
        val file = temp.newFile("node")
        file.writeText("1234\n")
        val core = FastReadCore()
        val values = core.read(listOf(file.absolutePath, file.absolutePath + ".missing"))
        assertEquals(2, values.size)
        assertEquals("1234\n", values[0])
        assertEquals("", values[1])
    }
}
