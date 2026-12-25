package com.openlauncher.app.map

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin

/** Height of the sun, for the day and night colours of the map. Good to about half a degree. */
object Sun {
    fun elevation(lat: Double, lon: Double, utcMs: Long): Double {
        val d = utcMs / 86_400_000.0 - 10957.5 // days since 1 January 2000, noon
        val g = Math.toRadians(357.529 + 0.98560028 * d)
        val l = Math.toRadians(280.459 + 0.98564736 * d + 1.915 * sin(g) + 0.020 * sin(2 * g))
        val e = Math.toRadians(23.439 - 0.00000036 * d)
        val ra = kotlin.math.atan2(cos(e) * sin(l), cos(l))
        val dec = asin(sin(e) * sin(l))
        val sidereal = Math.toRadians((280.46061837 + 360.98564736629 * d) % 360.0) + Math.toRadians(lon)
        val h = (sidereal - ra) % (2 * PI)
        val p = Math.toRadians(lat)
        return Math.toDegrees(asin(sin(p) * sin(dec) + cos(p) * cos(dec) * cos(h)))
    }

    /** Dark enough for the night colours. */
    fun isNight(lat: Double, lon: Double, utcMs: Long) = elevation(lat, lon, utcMs) < -3.0
}
