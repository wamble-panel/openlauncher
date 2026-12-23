package com.openlauncher.app.util

import com.openlauncher.app.util.CarSettingsModel.State
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarSettingsTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun State.of(key: String) = value(CarSettingsModel.ITEMS.first { it.key == key })

    @Test fun `nothing is shown before the car answers`() {
        CarSettingsModel.ITEMS.forEach { assertNull(State().value(it)) }
    }

    @Test fun `values are read from the car's bits`() {
        // Exit lights 60 s, auto lock on, unlock all doors; lock feedback off, rear wiper on.
        val s = State().with(0x06, b(0x40 or 0x08 or 0x04, 0x60 or 0x08))
        assertEquals(2, s.of("exitLights"))
        assertEquals(1, s.of("autoLock"))
        assertEquals(2, s.of("autoUnlock"))
        assertEquals(3, s.of("lockFeedback"))
        assertEquals(1, s.of("rearWiper"))
        assertEquals(0, s.of("locatorLights"))
        assertNull("in the other frame", s.of("keyReminder"))
    }

    @Test fun `settings the car does not have are left out`() {
        val s = State().with(0x06, b(0xFF, 0xFF)).with(0x1A, b(4, 0x04))
        assertEquals(1, s.of("autoLock"))
        assertNull(s.of("antiLockout"))
        assertEquals("group not reported", 1, s.of("rearWiper"))
    }

    @Test fun `short and unknown values are ignored`() {
        assertNull(State().with(0x06, b(0x08)).of("rearWiper"))
        assertNull("3 is not an unlock option", State().with(0x06, b(0x06, 0)).of("autoUnlock"))
    }

    @Test fun `changes use the vendor's commands`() {
        assertArrayEquals(b(3, 1), CarSettingsModel.change("autoLock", 1))
        assertArrayEquals(b(1, 3), CarSettingsModel.change("exitLights", 3))
        assertNull(CarSettingsModel.change("exitLights", 4))
        assertNull(CarSettingsModel.change("reset", 1))
    }

    @Test fun `no two settings share a command or a bit`() {
        val items = CarSettingsModel.ITEMS
        assertEquals(items.size, items.map { it.command }.toSet().size)
        assertEquals(items.size, items.map { it.group to it.groupBit }.toSet().size)
        val bits = items.flatMap { i -> (0 until i.bits).map { Triple(i.frame, i.byte, i.shift + it) } }
        assertEquals(bits.size, bits.toSet().size)
    }
}
