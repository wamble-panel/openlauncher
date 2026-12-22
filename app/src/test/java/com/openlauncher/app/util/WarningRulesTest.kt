package com.openlauncher.app.util

import com.openlauncher.app.util.WarningRules.Kind.BATTERY
import com.openlauncher.app.util.WarningRules.Kind.COOLANT
import com.openlauncher.app.util.WarningRules.Kind.TYRE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WarningRulesTest {
    private val r = WarningRules()

    /** One reading a second, as the car sends them. */
    private fun feed(kind: WarningRules.Kind, value: Float, from: Int, to: Int, wheel: Int = -1) =
        (from..to).any { r.reading(kind, value, it * 1000L, wheel) }

    @Test fun `the owner's car as logged gives no warning`() {
        feed(COOLANT, 102f, 0, 600)
        feed(BATTERY, 14.1f, 0, 600)
        for (w in 0..3) feed(TYRE, 0f, 0, 600, w)
        assertTrue(r.active.isEmpty())
    }

    @Test fun `overheating warns after ten seconds, once, and ends when cooled`() {
        assertFalse(feed(COOLANT, 120f, 0, 9))
        assertTrue(r.reading(COOLANT, 120f, 10_000))
        assertFalse(feed(COOLANT, 121f, 11, 60))
        assertFalse(feed(COOLANT, 115f, 61, 70))
        assertEquals(1, r.active.size)
        assertTrue(r.reading(COOLANT, 110f, 71_000))
        assertTrue(r.active.isEmpty())
    }

    @Test fun `starting the engine is not a weak battery`() {
        feed(BATTERY, 9.8f, 0, 5)
        feed(BATTERY, 14.2f, 6, 200)
        assertTrue(r.active.isEmpty())
    }

    @Test fun `a gap in the readings starts the wait again`() {
        r.reading(BATTERY, 11.5f, 0)
        assertFalse(r.reading(BATTERY, 11.5f, 8 * 3600_000L))
        assertTrue(r.active.isEmpty())
    }

    @Test fun `each tyre warns on its own, heat comes first`() {
        feed(TYRE, 160f, 0, 30, wheel = 2)
        feed(TYRE, 230f, 0, 30, wheel = 0)
        feed(COOLANT, 125f, 0, 10)
        assertEquals(listOf(COOLANT to -1, TYRE to 2), r.active.map { it.kind to it.wheel })
    }

    @Test fun `tyre units`() {
        assertEquals(230f, CarWarnings.kpa(2.3f, "Bar")!!, 0.1f)
        assertEquals(220.6f, CarWarnings.kpa(32f, "PSI")!!, 0.1f)
        assertNull(CarWarnings.kpa(2.3f, null))
    }
}
