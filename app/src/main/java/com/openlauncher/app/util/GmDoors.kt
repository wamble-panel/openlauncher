package com.openlauncher.app.util

/**
 * Doors from the GM boxes' frames 0x14 / 0x38: b0 bit7 FL, bit6 FR, bit5 RL, bit4 RR,
 * bit3 trunk. Returns MMI's door bits (1 FL, 2 FR, 4 RL, 8 RR, 16 trunk), or null when
 * the frame does not carry doors.
 *
 * The owner's Astra J sends 0x14 with two bytes, and those are the engine speed: they
 * equal the first two bytes of 0x32 (03 8B = 907 rpm) in every logged pair. Read as
 * doors, 2048 rpm and up would say "Boot open" and 4096 rpm "Rear right open".
 */
object GmDoors {
    fun decode(id: Int, b: ByteArray): Int? {
        if (b.isEmpty() || (id == 0x14 && b.size == 2)) return null
        val v = b[0].toInt()
        var doors = 0
        if (v and 0x80 != 0) doors = doors or 1
        if (v and 0x40 != 0) doors = doors or 2
        if (v and 0x20 != 0) doors = doors or 4
        if (v and 0x10 != 0) doors = doors or 8
        if (v and 0x08 != 0) doors = doors or 16
        return doors
    }
}
