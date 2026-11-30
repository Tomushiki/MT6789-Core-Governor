package com.example

import com.example.root.parseBatchOutput
import com.example.root.parseBatchOutputByLines
import org.junit.Assert.assertEquals
import org.junit.Test

/** The single-pass batch parser must give exactly what the original line-by-line parser gave. */
class RootShellBatchParseTest {
    private val b = "__CGB_abc_"
    private val e = "__CGE_abc_"

    private fun block(idx: Int, body: String) = "${b}$idx\n$body\n\n${e}$idx"

    private fun same(stdout: String, paths: List<String>) {
        assertEquals(
            parseBatchOutputByLines(stdout, paths, b, e),
            parseBatchOutput(stdout, paths, b, e)
        )
    }

    @Test
    fun matchesReferenceOnTypicalOutput() {
        val paths = listOf("/proc/stat", "/a/gov", "/a/min", "/a/max")
        val out = listOf(
            block(0, "cpu  1 2 3\ncpu0 4 5 6\ncpu1 7 8 9"),
            block(1, "powersave"),
            block(2, "  900000 "),
            block(3, "2200000")
        ).joinToString("\n")
        same(out, paths)
        assertEquals("powersave", parseBatchOutput(out, paths, b, e)["/a/gov"])
        assertEquals("900000", parseBatchOutput(out, paths, b, e)["/a/min"])
    }

    @Test
    fun matchesReferenceOnEmptyMissingAndBadIndex() {
        val paths = listOf("/x", "/y", "/z")
        same(block(0, "") + "\n" + block(2, "7"), paths)
        same("${b}9\nignored\n${e}9\n" + block(1, "ok"), paths)
        same("${b}x\nbad\n${e}x", paths)
        same("", paths)
        same("noise only\nno markers", paths)
    }

    @Test
    fun matchesReferenceWithCarriageReturnsAndNoTrailingNewline() {
        val paths = listOf("/x", "/y")
        same("${b}0\r\nhello\r\n\r\n${e}0\r\n${b}1\r\nworld\r\n\r\n${e}1", paths)
        same("${b}0\nonly\n${e}0", paths)
    }
}
