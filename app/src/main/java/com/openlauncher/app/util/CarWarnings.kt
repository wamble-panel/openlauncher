package com.openlauncher.app.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Warnings from the car's own readings: engine too hot, a tyre low, battery low, little
 * fuel left. A warning needs the reading to stay bad for a while, with fresh readings
 * still arriving, and is given once: it only comes back after the reading was good again.
 *
 * The limits come from the owner's Astra J: its coolant is normally around 102 °C, and
 * without tyre sensors it reports 0 for every tyre.
 */
class WarningRules {
    enum class Kind { COOLANT, TYRE, BATTERY, RANGE }

    /** [wheel]: 0 FL, 1 FR, 2 RL, 3 RR for tyres, else -1. Values: °C, kPa, volts, km. */
    data class Warning(val kind: Kind, val value: Float, val wheel: Int = -1)

    private class Rule(val holdMs: Long, val possible: ClosedFloatingPointRange<Float>, val bad: (Float) -> Boolean, val good: (Float) -> Boolean)

    private val rules = mapOf(
        Kind.COOLANT to Rule(10_000, -30f..150f, { it >= 118f }, { it <= 112f }),
        Kind.TYRE to Rule(30_000, 20f..500f, { it < 180f }, { it >= 200f }),
        // Starting the engine pulls the voltage down for seconds, never for a minute.
        Kind.BATTERY to Rule(60_000, 6f..18f, { it < 11.8f }, { it >= 12.3f }),
        Kind.RANGE to Rule(60_000, 1f..1500f, { it < 50f }, { it >= 80f }),
    )

    private class Track { var since: Long? = null; var lastAt = 0L; var on = false }
    private val tracks = HashMap<Pair<Kind, Int>, Track>()
    private val on = LinkedHashMap<Pair<Kind, Int>, Warning>()

    /** Warnings on now, the most serious first. */
    val active: List<Warning> get() = on.values.sortedBy { it.kind }

    /** Takes one reading; true when [active] changed. Impossible values (no sensor) are ignored. */
    fun reading(kind: Kind, value: Float, at: Long, wheel: Int = -1): Boolean {
        val rule = rules.getValue(kind)
        if (value !in rule.possible) return false
        val id = kind to wheel
        val t = tracks.getOrPut(id) { Track() }
        // After a gap (car asleep) the waiting starts again.
        if (at - t.lastAt > GAP_MS) t.since = null
        t.lastAt = at
        if (t.on) {
            if (!rule.good(value)) return false
            t.on = false
            t.since = null
            on.remove(id)
            return true
        }
        if (!rule.bad(value)) {
            t.since = null
            return false
        }
        val since = t.since ?: at.also { t.since = it }
        if (at - since < rule.holdMs) return false
        t.on = true
        on[id] = Warning(kind, value, wheel)
        return true
    }

    private companion object { const val GAP_MS = 120_000L }
}

/** The running warnings, fed by [CarCore] and [CarInfoLink]. */
object CarWarnings {
    private val rules = WarningRules()
    private val _active = MutableStateFlow<List<WarningRules.Warning>>(emptyList())
    val active: StateFlow<List<WarningRules.Warning>> = _active

    @Synchronized
    fun reading(kind: WarningRules.Kind, value: Float?, wheel: Int = -1) {
        if (value == null) return
        if (rules.reading(kind, value, android.os.SystemClock.elapsedRealtime(), wheel)) {
            _active.value = rules.active
            TwBridge.log("WARNINGS " + rules.active.joinToString { "${it.kind}${if (it.wheel >= 0) it.wheel else ""}=${it.value}" }.ifEmpty { "none" })
        }
    }

    /** Pressure in kPa from the car service's value and unit; null when the unit is unknown. */
    fun kpa(value: Float?, unit: String?): Float? = when {
        value == null || unit == null -> null
        unit.contains("bar", true) -> value * 100f
        unit.contains("psi", true) -> value * 6.895f
        unit.contains("kpa", true) -> value
        else -> null
    }
}
