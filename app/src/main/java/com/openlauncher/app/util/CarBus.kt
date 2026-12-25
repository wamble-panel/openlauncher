package com.openlauncher.app.util

/** Car values that do not depend on the CAN box's own frames (speed, lights, battery, …). */
data class CarInfo(
    val speedKmh: Int? = null,
    val rpm: Int? = null,
    val voltage: Float? = null,
    val outsideC: Float? = null,
    /** 0 full left … 240 straight … 480 full right, as the unit draws its parking lines. */
    val steering: Int? = null,
    val handbrake: Boolean? = null,
    val headlights: Boolean? = null,
    /** -1 left, 1 right, 2 hazard, 0 off. */
    val indicator: Int = 0,
    val odometer: Float? = null,
    val range: Float? = null,
    val avgFuel: Float? = null,
    val instantFuel: Float? = null,
    /** FL, FR, RL, RR as the car reports them, with [tyreUnit]. */
    val tyres: List<Float?> = listOf(null, null, null, null),
    val tyreUnit: String? = null,
)

/**
 * The messages the unit sends in the same form for every car: speed, engine speed, lights,
 * handbrake, indicators, steering, battery and outside temperature. The vendor's Car Info
 * Service only passes them on; MMI reads them itself. No Android code here, so it is tested.
 */
object CarBus {
    const val CONFIG = 267
    const val LIGHTS = 516
    const val HANDBRAKE = 517
    const val INDICATOR = 524
    const val STEERING = 1286
    const val STEERING_ALT = 34054
    const val OUTSIDE = 1288
    const val SPEED = 1291
    const val VOLTAGE = 1292
    val IDS = intArrayOf(CONFIG, LIGHTS, HANDBRAKE, INDICATOR, STEERING, STEERING_ALT, OUTSIDE, SPEED, VOLTAGE)

    private const val NONE = 65535
    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun s16(b: ByteArray, low: Int) = (b[low + 1].toInt() shl 8) or u(b, low)

    /** Whether the handbrake wire is in use, from the unit's own settings (267); null when not said. */
    fun handbrakeWired(what: Int, b: ByteArray?): Boolean? = if (what == CONFIG && b != null && b.size > 1) b[1].toInt() != 0 else null

    /** [now] with what this message says, or null when it says nothing usable. */
    fun decode(what: Int, arg1: Int, arg2: Int, b: ByteArray?, now: CarInfo, handbrakeWired: Boolean): CarInfo? = when (what) {
        LIGHTS -> if (arg1 in 0..1) now.copy(headlights = arg1 == 1) else null
        HANDBRAKE -> if (handbrakeWired) now.copy(handbrake = arg1 == 1) else null
        INDICATOR -> when (arg1) {
            0 -> now.copy(indicator = 0)
            1 -> now.copy(indicator = 1)
            2 -> now.copy(indicator = -1)
            3 -> now.copy(indicator = 2)
            else -> null
        }
        STEERING, STEERING_ALT -> if (b != null && b.size >= 4) {
            val max = s16(b, 2)
            if (max == 0) null else now.copy(steering = (240 - s16(b, 0) * 240 / max).coerceIn(0, 480))
        } else null
        OUTSIDE -> if (b != null && b.size >= 2 && b[1] > -40 && b[1] < 80) now.copy(outsideC = b[1].toFloat()) else null
        // Speed in hundredths of a km/h, engine speed in turns a minute.
        SPEED -> {
            val speed = if (arg1 in 0 until NONE) arg1 / 100 else null
            val rpm = if (arg2 in 0 until NONE) arg2 else null
            if (speed == null && rpm == null) null else now.copy(speedKmh = speed ?: now.speedKmh, rpm = rpm ?: now.rpm)
        }
        // Hundredths of a volt; the top bit means "no value".
        VOLTAGE -> if (arg1 == 0 && b != null && b.size >= 2 && b[0] >= 0) now.copy(voltage = Math.round((u(b, 0) * 256 + u(b, 1)) / 10f) / 10f) else null
        else -> null
    }

    /** Total distance in km from the CAN box's 0x7D page 4 (low byte first). */
    fun odometer(b: ByteArray): Int? =
        if (b.size >= 4 && u(b, 0) == 4) (u(b, 1) or (u(b, 2) shl 8) or (u(b, 3) shl 16)).takeIf { it in 1..1_999_999 } else null
}

/**
 * The climate message (1289), when the unit's own firmware decodes the car's climate. Which
 * functions the car has comes with 1290. The vendor's climate app uses this form for some
 * cars only; for others it needs a layout file, so MMI uses it only when it arrives.
 */
object ClimateBus {
    const val STATE = 1289
    const val FITTED = 1290

    data class Air(
        val on: Boolean, val ac: Boolean, val recirculation: Boolean, val auto: Boolean, val dual: Boolean,
        val fan: Int,
        /** 0 none, 1 down, 2 face, 3 down and face, 4 down and up, 5 up, 6 face and up, 7 all. */
        val airflow: Int,
        val left: Float?, val leftLo: Boolean, val leftHi: Boolean,
        val right: Float?, val rightLo: Boolean, val rightHi: Boolean,
        val frontDefrost: Boolean, val rearDefrost: Boolean,
    )

    private const val HI = 47
    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun bit(b: ByteArray, i: Int, n: Int) = u(b, i) shr n and 1 == 1

    /** Null when it is too short or holds a value no climate has. */
    fun decode(b: ByteArray): Air? {
        if (b.size < 5 || u(b, 2) > HI || u(b, 3) > HI || b.take(5).all { it.toInt() == 0 }) return null
        val fahrenheit = bit(b, 4, 0)
        fun temp(v: Int): Float? = if (v == 0 || v == HI) null else if (fahrenheit) ((59 + v) - 32) / 1.8f else 13.5f + v * 0.5f
        val up = bit(b, 1, 7)
        val face = bit(b, 1, 6)
        val down = bit(b, 1, 5)
        val airflow = when {
            up && face && down -> 7
            face && up -> 6
            down && up -> 4
            down && face -> 3
            up -> 5
            face -> 2
            down -> 1
            else -> 0
        }
        val l = u(b, 2)
        val r = u(b, 3)
        return Air(
            bit(b, 0, 7), bit(b, 0, 6), bit(b, 0, 5), bit(b, 0, 3), bit(b, 0, 2), u(b, 1) and 0x0F, airflow,
            temp(l), l == 0, l == HI, temp(r), r == 0, r == HI, bit(b, 4, 7), bit(b, 4, 6),
        )
    }

    /** The same from the CAN box's own frame 0x03 (GM). It has no switch of its own: no fan is off. */
    fun decodeGm(b: ByteArray): Air? {
        if (b.size < 5 || u(b, 1) > 9 || u(b, 2) > 30 || u(b, 3) > 30 || b.take(5).all { it.toInt() == 0 }) return null
        fun temp(v: Int): Float? = when (v) { 0, 30 -> null; 29 -> 16f; else -> 16.5f + v * 0.5f }
        val airflow = when (u(b, 1)) { 1, 9 -> 7; 2, 7 -> 5; 3 -> 1; 4 -> 3; 5 -> 2; 6 -> 6; 8 -> 4; else -> 0 }
        val fan = u(b, 0) and 7
        val l = u(b, 2)
        val r = u(b, 3)
        return Air(
            fan > 0, bit(b, 0, 6), bit(b, 0, 5), auto = false, dual = l != r, fan, airflow,
            temp(l), l == 0, l == 30, temp(r), r == 0, r == 30, frontDefrost = false, rearDefrost = bit(b, 0, 4),
        )
    }
}

/** The car's own speed with the time it came, for the map: many times a second and without satellites. */
object LiveSpeed {
    @Volatile private var kmh = 0
    @Volatile private var at = 0L

    fun heard(speedKmh: Int, now: Long = System.nanoTime()) { kmh = speedKmh; at = now }

    /** Metres a second, or null when nothing came for a second and a half. */
    fun mps(now: Long = System.nanoTime()): Double? = if (at != 0L && now - at < 1_500_000_000L) kmh / 3.6 else null
}
