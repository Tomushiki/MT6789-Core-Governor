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

import com.example.model.ColorMatrixConfig
import com.example.service.ColorMatrixMath
import com.example.service.ColorPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorMatrixMathTest {
    private val eps = 0.0001f

    @Test fun defaultsAreIdentity() {
        val c = ColorMatrixConfig()
        assertTrue(ColorMatrixMath.isIdentity(c))
        val m = ColorMatrixMath.matrix(c)
        for (i in 0 until 16) assertEquals(if (i % 5 == 0) 1f else 0f, m[i], eps)
        assertEquals(ColorMatrixMath.resetCommand(), ColorMatrixMath.command(c))
    }

    @Test fun zeroSaturationGivesLumaRows() {
        val m = ColorMatrixMath.matrix(ColorMatrixConfig(saturationPct = 0))
        for (row in 0..2) {
            assertEquals(0.2126f, m[0 * 4 + row], eps)
            assertEquals(0.7152f, m[1 * 4 + row], eps)
            assertEquals(0.0722f, m[2 * 4 + row], eps)
        }
    }

    @Test fun contrastScalesAroundMidGrey() {
        val m = ColorMatrixMath.matrix(ColorMatrixConfig(contrastPct = 150))
        assertEquals(1.5f, m[0], eps)
        assertEquals(-0.25f, m[12], eps) // 0.5 * (1 - 1.5)
        // mid grey 0.5 stays 0.5
        assertEquals(0.5f, m[0] * 0.5f + m[12], eps)
    }

    @Test fun brightnessAddsAnOffset() {
        val m = ColorMatrixMath.matrix(ColorMatrixConfig(brightnessPct = 50))
        assertEquals(0.15f, m[12], eps)
        assertEquals(0.15f, m[14], eps)
    }

    @Test fun warmthRaisesRedAndLowersBlue() {
        val warm = ColorMatrixMath.matrix(ColorMatrixConfig(warmth = 100))
        assertTrue(warm[0] > 1f)
        assertTrue(warm[10] < 1f)
        val cool = ColorMatrixMath.matrix(ColorMatrixConfig(warmth = -100))
        assertTrue(cool[0] < 1f)
        assertTrue(cool[10] > 1f)
    }

    @Test fun channelGainsScaleTheirRow() {
        val m = ColorMatrixMath.matrix(ColorMatrixConfig(greenPct = 120))
        assertEquals(1.2f, m[5], eps)
        assertEquals(1f, m[0], eps)
    }

    @Test fun commandHasSixteenFloats() {
        val cmd = ColorMatrixMath.command(ColorMatrixConfig(contrastPct = 120))
        assertTrue(cmd.startsWith("service call SurfaceFlinger 1015 i32 1 "))
        assertEquals(16, cmd.split(" f ").size - 1)
        assertFalse(cmd.contains(","))
    }

    @Test fun presetsHaveUniqueIdsAndOffIsIdentity() {
        val ids = ColorPresets.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val off = ColorPresets.apply(ColorPresets.all.first(), ColorMatrixConfig(enabled = true))
        assertTrue(ColorMatrixMath.isIdentity(off))
        assertFalse(off.enabled)
        assertTrue(ColorPresets.all.size >= 15)
    }

    @Test fun applyingAPresetEnablesAndKeepsGameOnly() {
        val sharp = ColorPresets.byId("sharp")!!
        val r = ColorPresets.apply(sharp, ColorMatrixConfig(gameOnly = false))
        assertTrue(r.enabled)
        assertFalse(r.gameOnly)
        assertEquals(sharp.contrast, r.contrastPct)
        assertFalse(ColorMatrixMath.isIdentity(r))
    }

    @Test fun method2IsTheTranspose() {
        val m = ColorMatrixMath.matrix(ColorMatrixConfig(contrastPct = 150, saturationPct = 130))
        val t = ColorMatrixMath.layoutFor(m, 2)
        for (r in 0..3) for (c in 0..3) assertEquals(m[c * 4 + r], t[r * 4 + c], eps)
        assertEquals(m[12], t[3], eps)
    }

    @Test fun method3DropsTheOffsets() {
        val m = ColorMatrixMath.matrix(ColorMatrixConfig(contrastPct = 150, brightnessPct = 20))
        val n = ColorMatrixMath.layoutFor(m, 3)
        assertEquals(0f, n[12], eps)
        assertEquals(0f, n[13], eps)
        assertEquals(0f, n[14], eps)
        assertEquals(m[0], n[0], eps)
        assertEquals(1f, n[15], eps)
    }

    @Test fun method1KeepsTheMatrix() {
        val m = ColorMatrixMath.matrix(ColorMatrixConfig(contrastPct = 150))
        assertTrue(m.contentEquals(ColorMatrixMath.layoutFor(m, 1)))
    }

    @Test fun commandFollowsTheMethod() {
        val a = ColorMatrixMath.command(ColorMatrixConfig(contrastPct = 150, method = 1))
        val b = ColorMatrixMath.command(ColorMatrixConfig(contrastPct = 150, method = 3))
        assertFalse(a == b)
    }

    @Test fun safestMethodIsTheDefaultAndTheWarningStartsUnread() {
        val d = ColorMatrixConfig()
        assertEquals(3, d.method)
        assertFalse(d.warned)
        assertFalse(d.enabled)
        assertTrue(d.gameOnly)
    }

    @Test fun applyingAPresetKeepsTheMethodAndTheWarningFlag() {
        val r = ColorPresets.apply(ColorPresets.byId("vivid")!!, ColorMatrixConfig(method = 2, warned = true))
        assertEquals(2, r.method)
        assertTrue(r.warned)
    }
}
