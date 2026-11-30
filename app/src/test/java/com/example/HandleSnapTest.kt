package com.example

import com.example.service.HandleSnap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandleSnapTest {
    @Test fun snapsToTheNearerEdge() {
        assertEquals(0, HandleSnap.snapX(100, 30, 2400))
        assertEquals(2370, HandleSnap.snapX(1500, 30, 2400))
        assertFalse(HandleSnap.isRight(100, 30, 2400))
        assertTrue(HandleSnap.isRight(1500, 30, 2400))
    }

    @Test fun middleGoesRight() {
        assertEquals(2370, HandleSnap.snapX(1186, 30, 2400))
    }

    @Test fun permilleRoundTrips() {
        val y = HandleSnap.yFromPermille(500, 230, 1080)
        assertEquals(425, y)
        assertEquals(500, HandleSnap.yPermille(y, 230, 1080))
        assertEquals(0, HandleSnap.yPermille(-50, 230, 1080))
        assertEquals(1000, HandleSnap.yPermille(5000, 230, 1080))
    }
}
