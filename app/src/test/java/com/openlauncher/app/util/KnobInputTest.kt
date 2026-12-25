package com.openlauncher.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KnobInputTest {
    // ── One turn, one action ──

    @Test fun `a command right after a knob turn is its echo`() {
        val k = KnobArbiter()
        assertFalse(k.isEcho(0))
        k.onKey(5, 1, 1000)
        assertTrue(k.isEcho(1000))
        assertTrue(k.isEcho(1799))
        assertFalse(k.isEcho(1800))
    }

    @Test fun `a real button after a turn is obeyed`() {
        val k = KnobArbiter()
        k.onKey(5, 1, 1000)
        k.onKey(40, 1, 1100)
        assertFalse(k.isEcho(1150))
    }

    @Test fun `knob press and button release do not end the echo`() {
        val k = KnobArbiter()
        k.onKey(6, 1, 1000)
        k.onKey(66, 1, 1050)
        k.onKey(40, 0, 1060)
        assertTrue(k.isEcho(1100))
    }

    // ── Spin ──

    @Test fun `slow turning is one channel per step`() {
        val s = SpinGauge()
        repeat(20) { assertEquals(1, s.steps(true, it * 150L)) }
    }

    @Test fun `a fast spin speeds up and turning back is exact again`() {
        val s = SpinGauge()
        val n = (0..6).map { s.steps(true, it * 40L) }
        assertEquals(listOf(1, 1, 1, 1, 3, 3, 3), n)
        assertEquals(-1, s.steps(false, 280))
    }

    // ── Band ──

    @Test fun `hundreds of steps never drift`() {
        var f = 87.5f
        repeat(205) { f = RadioBand.step(false, f, 1) }
        assertEquals(108.0f, f, 0f)
        repeat(205) { f = RadioBand.step(false, f, -1) }
        assertEquals(87.5f, f, 0f)
    }

    @Test fun `the ends join up without being skipped`() {
        assertEquals(108.0f, RadioBand.step(false, 107.9f, 3), 0f)
        assertEquals(87.5f, RadioBand.step(false, 108.0f, 3), 0f)
        assertEquals(108.0f, RadioBand.step(false, 87.5f, -1), 0f)
        assertEquals(1602f, RadioBand.step(true, 1593f, 1), 0f)
        assertEquals(531f, RadioBand.step(true, 1602f, 1), 0f)
    }

    // ── Dial hold ──

    @Test fun `late reports of passed stations do not move the dial`() {
        val h = DialHold()
        h.want(false, 98.8f, 0)
        assertFalse(h.accept(false, 98.6f, null, 100))
        assertFalse(h.accept(false, 98.7f, null, 150))
        assertTrue(h.accept(false, 98.8f, "Nile", 200))
        assertNull(h.missed(DialHold.HOLD_MS))
    }

    @Test fun `where the tuner really stopped wins in the end`() {
        val h = DialHold()
        h.want(false, 98.8f, 0)
        assertFalse(h.accept(false, 98.6f, "Mix", 300))
        assertNull(h.missed(DialHold.HOLD_MS - 1))
        assertEquals(DialHold.Station(false, 98.6f, "Mix"), h.missed(DialHold.HOLD_MS))
        assertTrue(h.accept(false, 101.1f, null, 5000))
    }

    @Test fun `seeking lets every report through`() {
        val h = DialHold()
        h.want(false, 98.8f, 0)
        h.clear()
        assertTrue(h.accept(false, 99.9f, null, 10))
    }

    @Test fun `only the original radio's answer to the knob is undone`() {
        fun undo(turned: Boolean = true, menu: Boolean = true, other: Boolean = true, seek: Long = 60_000) =
            StrayStation.undo(turned, menu, other, seek)
        assertTrue(undo())
        assertFalse(undo(turned = false)) // a steering-wheel button
        assertFalse(undo(menu = false))   // the Radio page, or another app in front
        assertFalse(undo(other = false))
        assertFalse(undo(seek = 2_000))   // the driver's own seek still running
    }
}
