package com.openlauncher.app.util

/**
 * What the unit's Bluetooth module says and what has to be answered, without any Android
 * code so it can be tested. Message numbers and meanings: docs/VENDOR-APPS.md.
 */
class BtModel {
    data class Contact(val name: String, val number: String)
    /** [type]: "in", "out" or "missed", as MMI's call list shows them. */
    data class LogCall(val type: String, val name: String, val number: String)
    data class Device(val address: String, val name: String)

    /** One message: [text] and [text2] are its strings, when it has any. */
    data class Msg(val what: Int, val arg1: Int = 0, val arg2: Int = 0, val text: String? = null, val text2: String? = null)

    enum class Topic { LINK, CALL, TRACK, PHONE }
    sealed class Out {
        data class Send(val what: Int, val arg1: Int, val arg2: Int = 0, val text: String? = null) : Out()
        data class Ring(val on: Boolean) : Out()
        data class Changed(val topic: Topic) : Out()
    }

    var connected = false; private set
    var address: String? = null; private set
    var phoneName: String? = null; private set
    var signal: Int? = null; private set
    var battery: Int? = null; private set

    /** 0 none, 1 incoming, 2 talking, 3 dialling, 4 ringing at the other end. */
    var call = 0; private set
    var callNumber: String? = null; private set
    var callName: String? = null; private set

    var playing = false; private set
    var title = ""; private set
    var artist = ""; private set
    var positionMs = 0; private set
    var durationMs = 0; private set
    /** The car's audio source now; [SOURCE_BT] is Bluetooth. */
    var source = -1; private set

    var ownName: String? = null; private set
    var searching = false; private set
    private val contactMap = LinkedHashMap<String, Contact>()
    private val callList = ArrayList<LogCall>()
    private val pairedMap = LinkedHashMap<String, Device>()
    private val foundMap = LinkedHashMap<Int, Device>()
    val contacts: List<Contact> get() = contactMap.values.toList()
    val calls: List<LogCall> get() = callList.toList()
    val paired: List<Device> get() = pairedMap.values.toList()
    /** Phones found by the search, by the number the module connects them with. */
    val found: Map<Int, Device> get() = foundMap.toMap()

    fun on(m: Msg): List<Out> {
        val out = ArrayList<Out>()
        when (m.what) {
            DEVICE -> device(m, out)
            HANDS_FREE -> link(m.arg1 == 2, out)
            LINK -> link(m.arg1 in 3..6, out)
            CALL -> call(m, out)
            RINGTONE -> {
                if (m.arg1 != 0) out += Out.Send(770, 2)
                out += Out.Ring(m.arg1 != 0)
            }
            PLAYING -> {
                playing = m.arg1 != 0
                toCluster(out)
                out += Out.Changed(Topic.TRACK)
            }
            SONG -> {
                title = m.text.orEmpty().trim()
                artist = m.text2.orEmpty().substringBeforeLast("-#").trim()
                positionMs = 0
                durationMs = 0
                toCluster(out)
                out += Out.Changed(Topic.TRACK)
            }
            TIME -> {
                positionMs = m.arg1 and Int.MAX_VALUE
                durationMs = m.arg2
                out += Out.Changed(Topic.TRACK)
            }
            PHONE_STATE -> if (connected) {
                signal = m.arg1
                battery = m.arg2
                out += Out.Send(CAR_STATUS, 16, (m.arg1 shl 4) or m.arg2)
                out += Out.Changed(Topic.PHONE)
            }
            SOURCE -> source(m.arg1, out)
            KEY -> key(m, out)
            CONTACT -> {
                // Each list starts again at entry 0: the phone's own and the SIM card's.
                if (m.arg1 == 0) contactMap.clear()
                val number = m.text?.trim().orEmpty()
                if (number.isNotEmpty()) {
                    val name = m.text2?.trim().orEmpty().ifEmpty { number }
                    contactMap["$name|$number"] = Contact(name, number)
                }
            }
            CALL_LIST -> {
                if (m.arg1 and 0xFFFFFF == 0) callList.clear()
                val flags = m.arg1 ushr 24
                logCall(if (flags and 1 == 0) "out" else if (flags and 2 != 0) "in" else "missed", m.text2, m.text)
            }
            CALL_LIST_NEW -> {
                // The first character of the name says which list the call is from.
                val type = when (m.text2?.firstOrNull()) { '4' -> "out"; '5' -> "in"; '6' -> "missed"; else -> null }
                if (type != null) logCall(type, m.text2?.drop(1), m.text)
            }
            FOUND -> if (m.arg1 == 0) searching = false else m.text?.let {
                foundMap[m.arg1] = Device(it, m.text2?.takeIf { n -> n.isNotBlank() } ?: it)
            }
            OWN_NAME -> ownName = m.text?.trim()?.takeIf { it.isNotEmpty() }
        }
        return out
    }

    /** Before asking for the call lists again. */
    fun clearCalls() = callList.clear()

    fun startSearch() {
        foundMap.clear()
        searching = true
    }

    fun nameFor(number: String?): String? {
        val n = number.orEmpty().filter(Char::isDigit).takeLast(9)
        if (n.length < 5) return null
        return contactMap.values.firstOrNull { it.number.filter(Char::isDigit).takeLast(9) == n }?.name
    }

    private fun logCall(type: String, name: String?, number: String?) {
        val n = number?.trim().orEmpty()
        if (n.isNotEmpty()) callList += LogCall(type, name?.trim().orEmpty().ifEmpty { nameFor(n) ?: n }, n)
    }

    private fun device(m: Msg, out: MutableList<Out>) {
        val mac = m.text?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (m.arg1 == 0) address = mac
        val name = m.text2?.trim()?.takeIf { it.isNotEmpty() }
        if (m.arg1 == 1) pairedMap[mac] = Device(mac, name ?: mac)
        if (mac == address && name != null) {
            phoneName = name
            out += Out.Changed(Topic.PHONE)
        }
    }

    private fun link(on: Boolean, out: MutableList<Out>) {
        if (on == connected) return
        connected = on
        out += Out.Send(3, if (on) 1 else 2)
        out += Out.Send(CAR_STATUS, 16, if (on) 2 else 0)
        if (!on) {
            if (call != 0) {
                out += Out.Send(CAR_STATUS, 0)
                out += Out.Ring(false)
            }
            call = 0
            callNumber = null
            callName = null
            address = null
            phoneName = null
            signal = null
            battery = null
            playing = false
            title = ""
            artist = ""
            contactMap.clear()
            callList.clear()
            out += Out.Changed(Topic.CALL)
            out += Out.Changed(Topic.TRACK)
        }
        out += Out.Changed(Topic.LINK)
        out += Out.Changed(Topic.PHONE)
    }

    private fun call(m: Msg, out: MutableList<Out>) {
        if (m.arg1 !in 0..4) return
        call = m.arg1
        if (call == 0) {
            callNumber = null
            callName = null
        } else if (m.text != null) {
            // "++++" is the module's way of saying the number is withheld.
            callNumber = m.text.trim().takeIf { it.isNotEmpty() && it != "++++" }
            callName = m.text2?.trim()?.takeIf { it.isNotEmpty() && it != "++++" } ?: nameFor(callNumber)
        }
        // Tells the car about the call: it mutes the radio and opens the microphone path.
        when (call) {
            0 -> out += Out.Send(CAR_STATUS, 0)
            1 -> out += Out.Send(CAR_STATUS, 1)
            2 -> out += Out.Send(CAR_STATUS, 3)
            3 -> out += Out.Send(CAR_STATUS, 2)
        }
        if (call != 1) out += Out.Ring(false)
        out += Out.Changed(Topic.CALL)
    }

    /** Leaving Bluetooth pauses the phone, coming to it plays; [playing] is what the phone really does. */
    private fun source(to: Int, out: MutableList<Out>) {
        if (to == source) return
        val first = source == -1
        val leaving = source == SOURCE_BT
        source = to
        if (!first && ((leaving && playing) || (to == SOURCE_BT && !playing))) out += Out.Send(MUSIC, 0)
        out += Out.Send(46, if (to == SOURCE_BT) 1 else 0)
    }

    /** The steering wheel's phone buttons; a long press of the green one refuses a call. */
    private fun key(m: Msg, out: MutableList<Out>) {
        if (!connected || call == 0 || (m.arg2 != KEY_PHONE && m.arg2 != KEY_HANG_UP)) return
        val short = m.arg1 == 1
        when {
            call == 1 -> out += Out.Send(PHONE, if (m.arg2 == KEY_PHONE && short) ANSWER else REJECT)
            m.arg2 == KEY_HANG_UP || short -> out += Out.Send(PHONE, HANG_UP)
        }
    }

    private fun toCluster(out: MutableList<Out>) { out += Out.Send(40704, SOURCE_BT, if (playing) 1 else 0, title) }

    companion object {
        // From the module.
        const val DEVICE = 4
        const val HANDS_FREE = 7
        const val LINK = 9
        const val CALL = 11
        const val PLAYING = 21
        const val CONTACT = 24
        const val CALL_LIST = 27
        const val FOUND = 29
        const val OWN_NAME = 31
        const val RINGTONE = 47
        const val SONG = 55
        const val PHONE_STATE = 65
        const val LIST_END = 68
        const val CALL_LIST_NEW = 69
        const val TIME = 71
        // From the car.
        const val KEY = 513
        const val SOURCE = 769
        const val KEY_PHONE = 24
        const val KEY_HANG_UP = 25
        const val SOURCE_BT = 8
        // To the module and the car.
        const val PHONE = 10
        const val HANG_UP = 0
        const val ANSWER = 1
        const val REJECT = 2
        const val DIAL = 3
        const val MUSIC = 20
        const val CAR_STATUS = 1283
    }
}
