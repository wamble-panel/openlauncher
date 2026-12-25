package com.openlauncher.app.util

import kotlin.math.abs
import kotlin.math.roundToInt

// The rules behind the car's knob, free of Android so they can be unit-tested
// (KnobInputTest). Times are milliseconds from any clock that never jumps.

/**
 * One knob turn, one action. The car's software repeats each turn as a radio command and
 * as a fake next / previous-track key; this tells such an echo from a real button.
 */
class KnobArbiter(private val echoMs: Long = 800) {
    private var turnedAt: Long? = null

    fun onKey(code: Int, press: Int, at: Long) {
        when {
            code in TURN -> turnedAt = at
            // Another button since then: what follows belongs to that button. The knob's own
            // press and any button being released don't count.
            press == 1 && code !in PRESS -> turnedAt = null
        }
    }

    fun isEcho(at: Long): Boolean = turnedAt?.let { at - it in 0 until echoMs } == true

    companion object {
        /** Big knob 6 / 5, side 19 / 21. */
        val TURN = setOf(5, 6, 19, 21)
        val PRESS = setOf(66, 37)
    }
}

/**
 * The unit's original radio app also answers the knob, on any page and whatever is in front.
 * Tells whether a new station came from it, so MMI can go back to the driver's station.
 */
object StrayStation {
    /** A seek reports stations for this long, and those are wanted. */
    const val SEEK_MS = 15_000L

    fun undo(knobTurned: Boolean, menuInFront: Boolean, otherRadioApp: Boolean, sinceSeekMs: Long): Boolean =
        knobTurned && menuInFront && otherRadioApp && sinceSeekMs > SEEK_MS
}

/** How many channels one knob step moves: one normally, more once a fast spin is under way. */
class SpinGauge {
    private var lastAt: Long? = null
    private var lastUp = false
    private var run = 0

    /** Signed channels for a step at [at]. */
    fun steps(up: Boolean, at: Long): Int {
        val fast = up == lastUp && lastAt?.let { at - it in 0..FAST_MS } == true
        run = if (fast) run + 1 else 0
        lastAt = at
        lastUp = up
        val n = if (run >= FAST_RUN) 3 else 1
        return if (up) n else -n
    }

    private companion object {
        const val FAST_MS = 70L
        const val FAST_RUN = 4
    }
}

/** Channel arithmetic in whole channels, so 0.1 MHz steps never drift. */
object RadioBand {
    fun step(am: Boolean, freq: Float, steps: Int): Float =
        if (am) 531f + 9f * move(((freq - 531f) / 9f).roundToInt(), steps, 119)
        else (875 + move((freq * 10f).roundToInt() - 875, steps, 205)) / 10f

    /** Stops at the end of the band; one more step from there goes to the other end. */
    private fun move(from: Int, steps: Int, last: Int): Int = when {
        from >= last && steps > 0 -> 0
        from <= 0 && steps < 0 -> last
        else -> (from + steps).coerceIn(0, last)
    }
}

/** Keeps the dial where the driver put it until the tuner has caught up. */
class DialHold {
    data class Station(val am: Boolean, val freq: Float, val name: String?)

    private var want: Station? = null
    private var until = 0L
    private var skipped: Station? = null

    fun want(am: Boolean, freq: Float, at: Long) {
        want = Station(am, freq, null)
        until = at + HOLD_MS
        skipped = null
    }

    fun clear() {
        want = null
        skipped = null
    }

    /** False for a report of some other station while the wanted one is still on its way. */
    fun accept(am: Boolean, freq: Float, name: String?, at: Long): Boolean {
        val w = want ?: return true
        if (at >= until) {
            clear()
            return true
        }
        if (w.am == am && abs(w.freq - freq) < 0.05f) {
            skipped = null
            return true
        }
        skipped = Station(am, freq, name)
        return false
    }

    /** Once the hold is over: where the tuner really ended up, if not where it was sent. */
    fun missed(at: Long): Station? {
        if (at < until) return null
        return skipped.also { clear() }
    }

    companion object {
        const val HOLD_MS = 700L
    }
}
