package com.openlauncher.app.util

import android.content.Context
import android.media.AudioManager

/**
 * The volume the driver hears. On a TS10 unit Android's own volume is held at full and the
 * real one lives in the car's controller (message 515); on any other unit it is Android's.
 */
object CarVolume {
    /** What the car reports: level, highest level, muted. */
    data class Level(val now: Int, val max: Int, val muted: Boolean = false)

    @Volatile private var car: Level? = null

    /** From the car library. The top bit is a flag in both numbers (muted; do not show the bar). */
    fun heard(arg1: Int, arg2: Int) { decode(arg1, arg2)?.let { car = it } }

    fun decode(arg1: Int, arg2: Int): Level? {
        val now = arg1 and Int.MAX_VALUE
        val max = arg2 and Int.MAX_VALUE
        return if (max in 1..100 && now in 0..max) Level(now, max, arg1 < 0) else null
    }

    private fun audio(c: Context) = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun get(c: Context): Level = car ?: audio(c).let {
        Level(it.getStreamVolume(AudioManager.STREAM_MUSIC), it.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1))
    }

    fun set(c: Context, level: Int) {
        val own = car
        if (own == null) {
            runCatching { audio(c).setStreamVolume(AudioManager.STREAM_MUSIC, level, 0) }
            return
        }
        val to = level.coerceIn(0, own.max)
        // Kept at once: a fast swipe asks for the next step before the car has answered.
        if (CarCore.write(515, 1, to)) car = own.copy(now = to)
    }
}
