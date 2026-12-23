package com.openlauncher.app.util

import android.os.Handler
import android.os.Looper

/**
 * The car's own comfort settings (door locking, lights, wipers), as the vendor's
 * "Car Settings" app handles them on the Raise GM box:
 * - ask: frame 0x90 with [frame, 0]; the box answers with frames 0x06 and 0x0A (the
 *   values, packed in bits) and 0x1A ([group, bits]: which settings this car has);
 * - change: frame 0x83 with [command, value]; MMI then asks again, so the page always
 *   shows what the car says, never what was tapped.
 * Remote start, driver aids and the factory reset are left to the vendor app.
 */
object CarSettingsModel {
    const val VALUES_A = 0x06
    const val VALUES_B = 0x0A
    const val SUPPORTED = 0x1A
    const val ASK = 0x90
    const val CHANGE = 0x83

    private val ON_OFF = listOf("Off", "On")

    data class Item(
        val key: String, val label: String, val command: Int,
        /** Where the car says it has this setting: group and bit of frame 0x1A. */
        val group: Int, val groupBit: Int,
        /** Where its value is. */
        val frame: Int, val byte: Int, val shift: Int, val bits: Int = 1,
        val options: List<String> = ON_OFF,
    )

    val ITEMS = listOf(
        Item("autoLock", "Lock doors when driving off", 3, 4, 2, VALUES_A, 0, 3),
        Item("autoUnlock", "Unlock doors when parked", 4, 4, 1, VALUES_A, 0, 1, 2, listOf("Off", "Driver door", "All doors")),
        Item("antiLockout", "Prevent locking with a door open", 2, 4, 0, VALUES_A, 0, 4),
        Item("delayedLock", "Delayed door lock", 5, 4, 3, VALUES_A, 0, 0),
        Item("remoteUnlock", "Remote key unlocks", 8, 5, 2, VALUES_A, 1, 4, 1, listOf("Driver door", "All doors")),
        Item("relock", "Lock again if no door is opened", 15, 5, 3, VALUES_B, 0, 4),
        Item("unlockLights", "Flash lights when unlocking", 6, 5, 0, VALUES_A, 1, 7),
        Item("lockFeedback", "Signal when locking", 7, 5, 1, VALUES_A, 1, 5, 2, listOf("Lights", "Lights + horn", "Horn", "Off")),
        Item("keyReminder", "Key left in car reminder", 13, 5, 5, VALUES_B, 0, 6),
        Item("exitLights", "Lights stay on after leaving", 1, 3, 1, VALUES_A, 0, 5, 2, listOf("Off", "30 s", "60 s", "120 s")),
        Item("locatorLights", "Lights on when unlocking", 0, 3, 0, VALUES_A, 0, 7),
        Item("rearWiper", "Rear wiper in reverse", 9, 2, 0, VALUES_A, 1, 3),
        Item("rainWiper", "Rain-sensing wipers", 26, 2, 6, VALUES_B, 1, 4),
        Item("mirrorFold", "Fold mirrors automatically", 91, 2, 4, VALUES_B, 2, 1),
        Item("mirrorTilt", "Tilt mirror in reverse", 19, 2, 5, VALUES_B, 3, 5),
        Item("personal", "Settings per driver", 14, 2, 1, VALUES_B, 0, 5),
    )

    /** What the car has said so far. */
    data class State(val values: Map<Int, ByteArray> = emptyMap(), val groups: Map<Int, Int> = emptyMap()) {
        fun with(frame: Int, b: ByteArray): State = when {
            frame == SUPPORTED && b.size >= 2 -> copy(groups = groups + ((b[0].toInt() and 0xFF) to (b[1].toInt() and 0xFF)))
            (frame == VALUES_A || frame == VALUES_B) && b.isNotEmpty() -> copy(values = values + (frame to b.copyOf()))
            else -> this
        }

        /** The value the car reports, or null: not reported, or not on this car. */
        fun value(i: Item): Int? {
            val supported = groups[i.group]
            if (supported != null && supported shr i.groupBit and 1 == 0) return null
            val b = values[i.frame]?.getOrNull(i.byte) ?: return null
            return (b.toInt() and 0xFF shr i.shift and ((1 shl i.bits) - 1)).takeIf { it < i.options.size }
        }
    }

    /** The bytes that set [key] to option [value], or null when there is no such option. */
    fun change(key: String, value: Int): ByteArray? {
        val i = ITEMS.firstOrNull { it.key == key } ?: return null
        if (value !in i.options.indices) return null
        return byteArrayOf(i.command.toByte(), value.toByte())
    }
}

object CarSettings {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var state = CarSettingsModel.State()
    private var askedAt = 0L

    /** From CarCore: a frame of the GM box. */
    fun onFrame(id: Int, b: ByteArray) { state = state.with(id, b) }

    private fun ask() {
        listOf(CarSettingsModel.VALUES_A, CarSettingsModel.VALUES_B, CarSettingsModel.SUPPORTED).forEachIndexed { n, f ->
            main.postDelayed({ CarCore.canBoxWrite(CarSettingsModel.ASK, byteArrayOf(f.toByte(), 0)) }, n * 40L)
        }
    }

    /** For the page: the settings this car reports. Asks the car, at most every 5 s. */
    fun get(): Map<String, Any?> {
        val now = android.os.SystemClock.elapsedRealtime()
        val usable = CarProfile.gmFrames && CarCore.active.value
        if (usable && (askedAt == 0L || now - askedAt > 5_000)) { askedAt = now; ask() }
        val s = state
        return mapOf(
            "usable" to usable,
            "items" to if (!usable) emptyList() else CarSettingsModel.ITEMS.mapNotNull { i ->
                s.value(i)?.let { v -> mapOf("key" to i.key, "label" to i.label, "value" to v, "options" to i.options) }
            },
        )
    }

    fun set(key: String, value: Int): Boolean {
        if (!CarProfile.gmFrames) return false
        val sent = CarCore.canBoxWrite(CarSettingsModel.CHANGE, CarSettingsModel.change(key, value) ?: return false)
        main.postDelayed({ ask() }, 300)
        return sent
    }

    /** Resets the car's own trip counter 1 or 2, as the vendor's fuel page does. */
    fun resetTrip(n: Int): Boolean {
        if (!CarProfile.gmFrames || n !in 1..2) return false
        return CarCore.canBoxWrite(CarSettingsModel.CHANGE, byteArrayOf(96, n.toByte()))
    }

    /** Buttons of the original Opel radio (frame 0xC6): pressed, then let go. */
    private val PANEL = mapOf("ok" to 1, "settings" to 2, "bc" to 3, "left" to 4, "right" to 5)

    fun panelKey(name: String): Boolean {
        val v = PANEL[name] ?: return false
        if (!CarProfile.gmFrames) return false
        val sent = CarCore.canBoxWrite(0xC6, byteArrayOf(v.toByte()))
        main.postDelayed({ CarCore.canBoxWrite(0xC6, byteArrayOf(0)) }, 150)
        return sent
    }
}
