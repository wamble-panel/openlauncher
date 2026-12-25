package com.openlauncher.app.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundChipTest {
    private fun report(mode: Int, level: Int = 14, rate: Int = 1) =
        ByteArray(40).also { b -> b[0] = mode.toByte(); for (i in 1..16) b[i] = level.toByte(); for (i in 17..32) b[i] = 22; b[33] = rate.toByte() }

    private class Rig(saved: String? = null) {
        val sent = ArrayList<Triple<Int, Int, ByteArray?>>()
        var asked = 0
        var store: String? = saved
        val c = ChipControl({ i, v, f -> sent += Triple(i, v, f) }, { asked++ }, saved, { store = it })
    }

    @Test fun flatFilterPassesSoundUnchanged() {
        val b = RohmEq.bytes(48000, 0.0, 2.2, 1000)
        assertArrayEquals(byteArrayOf(0x08, 0, 0, 0), b.copyOf(4))
        assertEquals(6.0, RohmEq.response(DoubleArray(16).also { it[8] = 6.0 }, 48000, 1100.0), 0.01)
    }

    @Test fun fitFollowsEveryPreset() {
        for (rate in listOf(44100, 48000)) for (p in SoundEngine.PRESETS) {
            val levels = RohmEq.fit(p.gains, rate)
            assertTrue(levels.all { it in -12..12 })
            for (hz in RohmEq.CENTRES) {
                val got = RohmEq.response(DoubleArray(16) { levels[it].toDouble() }, rate, hz.toDouble())
                assertEquals("${p.name} at $hz", RohmEq.curveAt(p.gains, hz.toDouble()), got, 1.5)
            }
        }
        assertArrayEquals(IntArray(16), RohmEq.fit(FloatArray(10), 48000))
    }

    @Test fun readsChipType() {
        assertEquals(6, RohmEq.chipType("a-b-c-xyz6q"))
        assertNull(RohmEq.chipType("TS10.2.2"))
        assertNull(RohmEq.chipType(""))
    }

    @Test fun neverTouchesAnotherChipOrAnOddReport() {
        val r = Rig(saved = "1|bad")
        r.c.type = 7
        r.c.onState(report(1))
        assertFalse(r.c.enable())
        r.c.type = 6
        val q = Rig(); q.c.type = 6
        q.c.onState(ByteArray(8)); q.c.onState(report(1, level = 90))
        assertFalse(q.c.enable())
        assertTrue(r.sent.isEmpty() && q.sent.isEmpty())
    }

    @Test fun takesOverOnlyAfterAnAnswerAndRestores() {
        val r = Rig(); r.c.type = 6
        r.c.onState(report(8, level = 20))
        r.c.setCurve(SoundEngine.PRESETS.first { it.name == "Rock" }.gains)
        assertTrue(r.sent.isEmpty())
        assertTrue(r.c.enable())
        assertEquals(listOf(0 to 1), r.sent.map { it.first to it.second })
        assertEquals(1, r.asked)
        r.c.onState(report(1, level = 17))
        assertTrue(r.c.on)
        assertEquals(16, r.sent.count { it.third?.size == 20 })
        r.sent.clear()
        r.c.disable()
        // The hand-set curve is back, then the preset that was playing.
        assertTrue((1..16).all { b -> r.sent.any { it.first == b && it.second == 17 } })
        assertEquals(0 to 8, r.sent.last().let { it.first to it.second })
        assertNull(r.store)
    }

    @Test fun givesUpWithoutAnAnswer() {
        val r = Rig(); r.c.type = 6
        r.c.onState(report(7))
        r.c.enable(); r.c.giveUp()
        assertFalse(r.c.on)
        assertEquals(listOf(0 to 1, 0 to 7), r.sent.map { it.first to it.second })
        assertNull(r.store)
    }

    @Test fun carriesOnAfterRestartAndSendsOnlyChanges() {
        val first = Rig(); first.c.type = 6
        first.c.onState(report(1)); first.c.enable(); first.c.onState(report(1))
        val r = Rig(first.store); r.c.type = 6
        r.c.onState(report(1))
        assertTrue(r.c.on)
        r.sent.clear()
        r.c.setCurve(FloatArray(10))
        assertTrue(r.sent.isEmpty())
        r.c.setCurve(FloatArray(10).also { it[9] = 6f })
        assertTrue(r.sent.size in 1..8)
    }

    // The Astra's own report, from its log.
    private val astra = byteArrayOf(0, 7, 7, 7, 7, 2, 5, 11, 2, 0, 1, 6, 6, 5, 3, 0, 2, 2, 4, 6, 6, 6, 5)

    @Test fun twelveBandChipTakesTheCurveAndGivesItBack() {
        val r = Rig(); r.c.type = 3
        r.c.onState(astra)
        r.c.setCurve(FloatArray(10).also { it[0] = 12f; it[1] = 12f; it[9] = -4f })
        assertTrue(r.sent.isEmpty())
        assertTrue(r.c.enable())
        assertEquals(listOf(0 to 0), r.sent.map { it.first to it.second })
        r.sent.clear()
        r.c.onState(astra)
        assertTrue(r.c.on)
        assertTrue(r.sent.all { it.third == null && (it.first == 0 || it.first in 11..22) && it.second in 0..6 })
        assertEquals(6, r.sent.first { it.first == 11 }.second)
        assertEquals(3, r.sent.first { it.first == 16 }.second)
        assertEquals(1, r.sent.first { it.first == 22 }.second)
        r.sent.clear()
        r.c.disable()
        assertEquals((11..22).map { it to astra[it].toInt() } + (0 to 0), r.sent.map { it.first to it.second })
    }

    @Test fun twelveBandChipIsLeftAloneWhenTheReportLooksOdd() {
        val r = Rig(); r.c.type = 3
        r.c.onState(astra.copyOf(12)); r.c.onState(astra.copyOf().also { it[15] = 40 }); r.c.onState(astra.copyOf().also { it[15] = 7 })
        assertFalse(r.c.enable())
        assertTrue(r.sent.isEmpty())
    }

    @Test fun readsTheRealBalanceAndFader() {
        assertEquals(5 to 11, Amplifier.reported(astra, 3))
        assertNull(Amplifier.reported(astra, 7))
        assertNull(Amplifier.reported(astra.copyOf(7), 3))
        assertEquals(9 to 4, Amplifier.reported(report(1).copyOf(52).also { it[42] = 9; it[43] = 4 }, 6))
    }
}
