package com.example

import com.example.root.parseBatchOutput
import com.example.root.parseBatchOutputByLines
import com.example.root.parseNonNegativeIndex
import org.junit.Assert.assertEquals
import org.junit.Test

class BatchIndexParseTest {
    private fun orig(s: String): Int = s.trim().toIntOrNull() ?: -1

    @Test
    fun indexParseMatchesTheOriginalChain() {
        val cases = listOf("0", "12", " 7 ", "\t3", "007", "-3", "+5", "abc", "1a", "", "   ", "2147483647", "2147483648", "99999999999")
        for (c in cases) {
            val got = parseNonNegativeIndex("xx${c}yy", 2, 2 + c.length)
            val exp = orig(c)
            // Negative results are all "no index" to the caller.
            if (exp < 0) assertEquals("case '$c'", true, got < 0) else assertEquals("case '$c'", exp, got)
        }
    }

    @Test
    fun batchParseStillMatchesTheLineParserWithPaddedIndexes() {
        val b = "__CGB_t_"
        val e = "__CGE_t_"
        val out = "${b}0 \nA\n\n${e}0\n${b}1\nB\n\n${e}1\n"
        val paths = listOf("/p/0", "/p/1")
        assertEquals(parseBatchOutputByLines(out, paths, b, e), parseBatchOutput(out, paths, b, e))
    }
}
