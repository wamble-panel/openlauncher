package com.openlauncher.app.util

/**
 * What ZLink's messages mean, and when its screen may open by itself. No Android here,
 * so it is tested. Status names: docs/VENDOR-APPS.md.
 */
data class PhoneLinkState(
    val connected: Boolean = false,
    /** ZLink's own word for the connection, e.g. "carplay_wireless". */
    val mode: String? = null,
    val inCall: Boolean = false,
    /** The phone's music (or call sound) is running through ZLink. */
    val audio: Boolean = false,
    /** The phone has played something in this session: play / pause belongs to it. */
    val hadAudio: Boolean = false,
    /** ZLink has said something since MMI started. Until then nobody knows whether a phone is connected. */
    val heard: Boolean = false,
) {
    enum class Kind { CARPLAY, ANDROID_AUTO, MIRROR, UNKNOWN }

    val kind: Kind get() = kindOf(mode)
    val label: String get() = when (kind) {
        Kind.CARPLAY -> "Apple CarPlay"
        Kind.ANDROID_AUTO -> "Android Auto"
        Kind.MIRROR -> "Phone screen"
        Kind.UNKNOWN -> "Phone"
    }

    /** The state after a message, or this one when the message says nothing about it. */
    fun after(status: String, newMode: String?): PhoneLinkState {
        val m = newMode?.takeIf { it.isNotBlank() } ?: mode
        return when (status) {
            "CONNECTED" -> copy(connected = true, mode = m, heard = true)
            "DISCONNECT" -> PhoneLinkState(heard = true)
            // Sound and calls only exist with a phone: also proof of a link made before MMI started.
            "PHONE_CALL_ON" -> copy(connected = true, mode = m, inCall = true, heard = true)
            "PHONE_CALL_OFF" -> copy(connected = true, mode = m, inCall = false, heard = true)
            "MAIN_AUDIO_START" -> copy(connected = true, mode = m, audio = true, hadAudio = true, heard = true)
            "MAIN_AUDIO_STOP" -> copy(connected = true, mode = m, audio = false, heard = true)
            "ALT_AUDIO_START", "ALT_AUDIO_STOP" -> copy(connected = true, mode = m, heard = true)
            else -> copy(mode = m, heard = true)
        }
    }

    companion object {
        fun kindOf(mode: String?): Kind {
            val s = mode.orEmpty().lowercase()
            return when {
                "mirror" in s || s.startsWith("airplay") -> Kind.MIRROR
                "carplay" in s -> Kind.CARPLAY
                s.startsWith("auto") || "android_auto" in s -> Kind.ANDROID_AUTO
                else -> Kind.UNKNOWN
            }
        }
    }
}

/** Opens the phone's screen when it connects, but not over what the driver has just chosen. */
class AutoOpenRule {
    private var leftAt = NEVER
    private var lostAt = NEVER

    /** The driver went back to MMI while the phone stayed connected. */
    fun onLeft(now: Long) { leftAt = now }
    fun onLost(now: Long) { lostAt = now }

    /** A short drop is the same drive, and somebody who has just left does not want it back. */
    fun mayOpen(now: Long): Boolean = now - leftAt >= LEFT_MS && now - lostAt >= DROP_MS

    private companion object {
        const val NEVER = Long.MIN_VALUE / 2
        const val LEFT_MS = 60_000L
        const val DROP_MS = 20_000L
    }
}
