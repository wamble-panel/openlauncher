package com.openlauncher.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarBusTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun d(what: Int, a1: Int = 0, a2: Int = 0, o: ByteArray? = null, now: CarInfo = CarInfo(), wired: Boolean = true) =
        CarBus.decode(what, a1, a2, o, now, wired)

    @Test fun speedAndEngine() {
        val i = d(CarBus.SPEED, 6549, 2310)!!
        assertEquals(65, i.speedKmh)
        assertEquals(2310, i.rpm)
        // "No value" keeps what was known.
        assertEquals(65, d(CarBus.SPEED, 65535, 800, now = i)!!.speedKmh)
        assertNull(d(CarBus.SPEED, 65535, 65535))
    }

    @Test fun lightsHandbrakeIndicators() {
        assertTrue(d(CarBus.LIGHTS, 1)!!.headlights!!)
        assertNull("a question is not an answer", d(CarBus.LIGHTS, 255))
        assertTrue(d(CarBus.HANDBRAKE, 1)!!.handbrake!!)
        assertNull("wire not in use", d(CarBus.HANDBRAKE, 0, wired = false))
        assertEquals(listOf(0, 1, -1, 2), (0..3).map { d(CarBus.INDICATOR, it)!!.indicator })
        assertEquals(true, CarBus.handbrakeWired(CarBus.CONFIG, b(0, 1)))
        assertEquals(false, CarBus.handbrakeWired(CarBus.CONFIG, b(9, 0)))
        assertNull(CarBus.handbrakeWired(CarBus.LIGHTS, b(0, 1)))
    }

    @Test fun batteryOutsideSteering() {
        // 0x0573 = 13.95 V.
        assertEquals(14.0f, d(CarBus.VOLTAGE, 0, 0, b(0x05, 0x73))!!.voltage!!, 0.06f)
        assertNull(d(CarBus.VOLTAGE, 0, 0, b(0x85, 0x73)))
        assertEquals(-3f, d(CarBus.OUTSIDE, 0, 0, b(0, -3))!!.outsideC!!, 0f)
        assertNull(d(CarBus.OUTSIDE, 0, 0, b(0, 127)))
        // 100 of 400, and the same to the other side.
        assertEquals(180, d(CarBus.STEERING, 0, 0, b(100, 0, 0x90, 1))!!.steering)
        assertEquals(300, d(CarBus.STEERING, 0, 0, b(-100, 0xFF, 0x90, 1))!!.steering)
        assertNull(d(CarBus.STEERING, 0, 0, b(100, 0, 0, 0)))
    }

    @Test fun shortOrOtherMessagesSayNothing() {
        for (w in CarBus.IDS) if (w !in listOf(CarBus.LIGHTS, CarBus.HANDBRAKE, CarBus.INDICATOR, CarBus.SPEED)) assertNull(d(w, 0, 0, b(1)))
        assertNull(d(1281, 1, 1, b(1, 2, 3)))
    }

    @Test fun odometer() {
        assertEquals(145_678, CarBus.odometer(b(4, 0x0E, 0x39, 0x02)))
        // The frames in the Astra's log are other pages.
        assertNull(CarBus.odometer(b(0x08, 0xF6, 0xFF)))
        assertNull(CarBus.odometer(b(0x0A, 0xFC, 0x23)))
        assertNull(CarBus.odometer(b(4, 0, 0, 0)))
    }

    @Test fun climate() {
        val a = ClimateBus.decode(b(0xCC, 0x63, 17, 47, 0x80))!!
        assertTrue(a.on && a.ac && a.auto && a.dual && a.frontDefrost && a.rightHi)
        assertFalse(a.recirculation || a.rearDefrost)
        assertEquals(3, a.fan)
        assertEquals(3, a.airflow)
        assertEquals(22f, a.left!!, 0f)
        assertNull(a.right)
        assertTrue(ClimateBus.decode(b(0x80, 0x21, 0, 9, 0))!!.leftLo)
        assertEquals(20f, ClimateBus.decode(b(0x80, 1, 9, 9, 1))!!.left!!, 0.1f)
        assertNull("not a climate message", ClimateBus.decode(b(1, 2, 200, 3, 4)))
        assertNull(ClimateBus.decode(b(0, 0, 0, 0, 0)))
        assertNull(ClimateBus.decode(b(0x80, 1)))
    }

    @Test fun climateOfTheCanBox() {
        val a = ClimateBus.decodeGm(b(0x53, 4, 11, 29, 0))!!
        assertTrue(a.on && a.ac && a.rearDefrost && a.dual)
        assertFalse(a.recirculation || a.frontDefrost)
        assertEquals(3, a.fan)
        assertEquals(3, a.airflow)
        assertEquals(22f, a.left!!, 0f)
        assertEquals(16f, a.right!!, 0f)
        assertEquals(17f, ClimateBus.decodeGm(b(1, 5, 1, 28, 0))!!.left!!, 0f)
        assertEquals(30.5f, ClimateBus.decodeGm(b(1, 5, 1, 28, 0))!!.right!!, 0f)
        assertTrue(ClimateBus.decodeGm(b(1, 5, 0, 30, 0))!!.let { it.leftLo && it.rightHi })
        assertNull(ClimateBus.decodeGm(b(1, 40, 5, 5, 0)))
        assertNull(ClimateBus.decodeGm(b(0, 0, 0, 0, 0)))
    }
}
