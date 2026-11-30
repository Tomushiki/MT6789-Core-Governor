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

import com.example.governor.FpsDaemon
import com.example.governor.LmkdDaemon
import com.example.governor.LmkdProtocol
import com.example.governor.ProtectionCommands
import com.example.root.FastWriterMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * v5.0.3: the three root helpers are started by class name from a root shell, so R8 never sees a call to their
 * main(). This test keeps proguard-rules.pro, the class names the app uses as text, and the real classes in step.
 */
class HelperEntryPointsTest {

    private fun rulesText(): String {
        val candidates = listOf(File("proguard-rules.pro"), File("app/proguard-rules.pro"))
        val f = candidates.firstOrNull { it.isFile }
        assertNotNull("proguard-rules.pro not found from ${File(".").absolutePath}", f)
        return f!!.readText()
    }

    private val helpers: List<Pair<String, Class<*>>> = listOf(
        "com.example.root.FastWriterMain" to FastWriterMain::class.java,
        "com.example.governor.LmkdDaemon" to LmkdDaemon::class.java,
        "com.example.governor.FpsDaemon" to FpsDaemon::class.java
    )

    @Test
    fun helperClassNamesMatchTheNamesTheAppLaunchesAndMatches() {
        assertEquals("com.example.root.FastWriterMain", FastWriterMain::class.java.name)
        assertEquals(LmkdProtocol.DAEMON_CLASS, LmkdDaemon::class.java.name)
        assertEquals(ProtectionCommands.FPS_DAEMON_ARG, FpsDaemon::class.java.name)
    }

    @Test
    fun everyHelperHasAPublicStaticMain() {
        for ((name, cls) in helpers) {
            val m = cls.getMethod("main", Array<String>::class.java)
            assertTrue("$name.main must be static", Modifier.isStatic(m.modifiers))
            assertTrue("$name.main must be public", Modifier.isPublic(m.modifiers))
        }
    }

    @Test
    fun everyHelperIsKeptByTheRulesFile() {
        val rules = rulesText()
        for ((name, _) in helpers) {
            assertTrue("$name is not kept in proguard-rules.pro", rules.contains("-keep class $name {"))
        }
        assertTrue(
            "main(String[]) must be kept for the helpers",
            Regex("public static void main\\(java\\.lang\\.String\\[\\]\\);").findAll(rules).count() >= helpers.size
        )
    }

    @Test
    fun renamingStaysOff() {
        val rules = rulesText()
        assertTrue(
            "-dontobfuscate must stay: settings store enum names and classes are looked up by name",
            rules.lines().any { it.trim() == "-dontobfuscate" }
        )
    }
}
