package com.example

import com.example.governor.VmTunables
import org.junit.Assert.*
import org.junit.Test

class VmTunablesTest {
    @Test
    fun parsesAndFilters() {
        val m = VmTunables.parse("watermark_scale_factor=15\nswappiness=50\nlowmem_reserve_ratio=256\t32\t0\n")
        assertEquals("15", m["watermark_scale_factor"])
        assertEquals("256 32 0", m["lowmem_reserve_ratio"])
        assertNull(m["swappiness"])
    }

    /** procfs sysctls return one chunk: a shell `read` gets only the first character. */
    @Test
    fun readsWholeValue() {
        assertTrue(VmTunables.READ_SCRIPT.contains("cat "))
        assertFalse(VmTunables.READ_SCRIPT.contains("read -r"))
    }

    @Test
    fun rejectsUnsafeInput() {
        assertNull(VmTunables.writeScript("watermark_scale_factor", "1; reboot"))
        assertNull(VmTunables.writeScript("../x", "1"))
        assertNull(VmTunables.writeScript("panic_on_oom", "1"))
    }
}
