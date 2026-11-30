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

import com.example.model.GameHudConfig
import com.example.service.GameHudMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameHudMathTest {
    @Test fun windowAlphaIsCappedOnAndroid12Plus() {
        assertEquals(0.8f, GameHudMath.windowAlpha(31), 0.0001f)
        assertEquals(1f, GameHudMath.windowAlpha(30), 0.0001f)
    }

    @Test fun layerAlphaCompensatesForTheWindowAlpha() {
        // 40 % on screen through a 0.8 window needs a 50 % colour: 127 of 255.
        assertEquals(127, GameHudMath.layerAlpha(40f, 0.8f))
        assertEquals(255, GameHudMath.layerAlpha(100f, 0.8f))
        assertEquals(0, GameHudMath.layerAlpha(0f, 0.8f))
        assertEquals(102, GameHudMath.layerAlpha(40f, 1f))
    }

    @Test fun warmthScalesToItsMaximum() {
        assertEquals(0f, GameHudMath.warmthEffectivePct(0), 0.0001f)
        assertEquals(GameHudMath.WARMTH_MAX_EFFECTIVE_PCT, GameHudMath.warmthEffectivePct(100), 0.0001f)
        assertEquals(GameHudMath.WARMTH_MAX_EFFECTIVE_PCT, GameHudMath.warmthEffectivePct(500), 0.0001f)
    }

    @Test fun filterHasNoEffectUntilALayerIsRaised() {
        val d = GameHudConfig()
        assertFalse(d.hasFilterEffect)
        assertTrue(d.copy(filterDimPct = 10).hasFilterEffect)
        assertTrue(d.copy(filterWarmthPct = 1).hasFilterEffect)
        assertTrue(d.copy(filterTintPct = 5).hasFilterEffect)
    }

    @Test fun hudIsOffByDefault() {
        val d = GameHudConfig()
        assertFalse(d.crosshairEnabled)
        assertFalse(d.filterEnabled)
    }

    @Test fun filterAndCrosshairTogetherStayUnderTheTouchBlockLimit() {
        val f = GameHudMath.filterWindowAlpha(34)
        val c = GameHudMath.crosshairWindowAlpha(34)
        org.junit.Assert.assertTrue(GameHudMath.combinedOpacity(f, c) <= 0.8f)
        assertEquals(1f, GameHudMath.filterWindowAlpha(30), 0.0001f)
    }

    @Test fun combinedOpacityAddsLikeAndroid() {
        assertEquals(0.7f, GameHudMath.combinedOpacity(0.4f, 0.5f), 0.0001f)
        assertEquals(0f, GameHudMath.combinedOpacity(), 0.0001f)
    }
}
