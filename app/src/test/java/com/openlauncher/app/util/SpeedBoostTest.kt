package com.openlauncher.app.util

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeedBoostTest {
    @Test fun `one step per 30 km per hour, up to the limit`() {
        assertEquals(0, speedBoost(20f, 0, 3))
        assertEquals(1, speedBoost(30f, 0, 3))
        assertEquals(3, speedBoost(140f, 0, 3))
        assertEquals(0, speedBoost(140f, 3, 0))
        assertEquals(0, speedBoost(0f, 3, 3))
    }

    @Test fun `a steady speed around a step does not move the volume`() {
        var b = 0
        val seen = listOf(60f, 59f, 61f, 58f, 60f, 57f).map { b = speedBoost(it, b, 4); b }
        assertEquals(List(6) { 2 }, seen)
        assertEquals(1, speedBoost(54f, 2, 4))
    }
}
