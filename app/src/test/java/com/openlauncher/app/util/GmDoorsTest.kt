package com.openlauncher.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GmDoorsTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun `the Astra's engine speed is never read as doors`() {
        // 907 rpm at idle (from the car's log), then 2048 and 4096 rpm.
        assertNull(GmDoors.decode(0x14, b(0x03, 0x8B)))
        assertNull(GmDoors.decode(0x14, b(0x08, 0x00)))
        assertNull(GmDoors.decode(0x14, b(0x10, 0x00)))
    }

    @Test fun `door frames of other GM boxes still work`() {
        assertEquals(0, GmDoors.decode(0x38, b(0x00)))
        assertEquals(1, GmDoors.decode(0x38, b(0x80)))
        assertEquals(16 or 2, GmDoors.decode(0x14, b(0x48)))
        assertNull(GmDoors.decode(0x38, b()))
    }
}
