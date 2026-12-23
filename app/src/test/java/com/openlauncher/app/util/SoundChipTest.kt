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
}
