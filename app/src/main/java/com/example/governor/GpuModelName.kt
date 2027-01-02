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
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.example.governor

import com.example.root.RootShell

/**
 * Resolves the marketing GPU renderer name (e.g. "Mali-G57 MC2", "Adreno (TM) 610") for the
 * Resource monitor. The universal source is the `GLES:` line SurfaceFlinger prints; the app is a
 * root governor so the dump is read through the existing root shell once and cached by the caller.
 */
object GpuModelName {

    /** One cheap dump filtered to the GLES renderer line. */
    const val COMMAND = "dumpsys SurfaceFlinger 2>/dev/null | grep -i 'GLES:' | head -n 1"

    /**
     * Extracts the renderer token from `GLES: <vendor>, <renderer>, OpenGL ES ...`.
     * The renderer is the last comma segment before the `OpenGL ES` version segment. Pure.
     */
    fun parse(output: String?): String? {
        if (output.isNullOrBlank()) return null
        for (raw in output.lineSequence()) {
            val line = raw.trim()
            val gles = line.indexOf("GLES", ignoreCase = true)
            if (gles < 0) continue
            val colon = line.indexOf(':', gles)
            val body = if (colon >= 0) line.substring(colon + 1) else line.substring(gles + 4)
            val parts = body.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue
            val beforeVersion = parts.takeWhile { !it.startsWith("OpenGL", ignoreCase = true) }
            val renderer = beforeVersion.lastOrNull()
                ?: parts.getOrNull(1)
                ?: parts.firstOrNull()
                ?: continue
            val clean = renderer
                .replace(Regex("""\s+"""), " ")
                .trim()
                .trimEnd('.')
            if (clean.isNotEmpty() && !clean.equals("GLES", ignoreCase = true)) return clean
        }
        return null
    }

    /** Reads the renderer through [shell]; returns null when unavailable so the caller can fall back. */
    suspend fun resolve(shell: RootShell): String? =
        runCatching { parse(shell.exec(COMMAND).stdout) }.getOrNull()
}
