package com.openlauncher.app.util

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** One drive. Fuel is an estimate: distance x the average consumption the car showed. */
data class Trip(
    val start: Long, val end: Long, val metres: Double = 0.0, val movingMs: Long = 0,
    val maxKmh: Int = 0, val per100: Float? = null,
) {
    val km get() = metres / 1000
    val averageKmh get() = if (movingMs < 1000) 0.0 else metres / (movingMs / 1000.0) * 3.6
    val litres get() = per100?.let { km * it / 100 }

    fun text() = "$start,$end,$metres,$movingMs,$maxKmh,${per100 ?: ""}"

    companion object {
        fun fromText(s: String): Trip? = runCatching {
            val p = s.split(",")
            Trip(p[0].toLong(), p[1].toLong(), p[2].toDouble(), p[3].toLong(), p[4].toInt(), p[5].toFloatOrNull())
        }.getOrNull()
    }
}

/**
 * Cuts driving into trips: one starts at 10 km/h and ends after ten minutes standing
 * still (or switched off). Shorter than 500 m is not kept.
 */
class TripRecorder(var current: Trip? = null) {
    private var lastTick = 0L
    private var lastSpeed = 0f

    /** [wall]: the clock; [tick]: time that never jumps. Returns a trip that just ended. */
    fun feed(wall: Long, tick: Long, mps: Float, per100: Float?): Trip? {
        val dt = if (lastTick == 0L) 0L else tick - lastTick
        var done: Trip? = null
        current?.let { c ->
            // Standing since the last movement. The clock may jump when the GPS sets it: any
            // step that big ends the trip too.
            if (kotlin.math.abs(wall - c.end) > PAUSE_MS) {
                done = c.takeIf { it.metres >= 500 }
                current = null
            }
        }
        val c = current
        if (c == null) {
            if (mps >= START_MPS) current = Trip(wall, wall, maxKmh = (mps * 3.6f).toInt(), per100 = per100)
        } else if (mps > MOVING_MPS || lastSpeed > MOVING_MPS) {
            // After a gap longer than a tunnel nothing is known about the way in between.
            val step = if (dt in 1..60_000) dt else 0
            current = c.copy(
                end = wall,
                metres = c.metres + (mps + lastSpeed) / 2.0 * step / 1000,
                movingMs = c.movingMs + step,
                maxKmh = maxOf(c.maxKmh, (mps * 3.6f).toInt()),
                per100 = per100 ?: c.per100,
            )
        }
        lastTick = tick
        lastSpeed = mps
        return done
    }

    private companion object {
        const val PAUSE_MS = 600_000L
        const val START_MPS = 2.8f
        const val MOVING_MPS = 0.8f
    }
}

/** Records every drive on the unit (nothing leaves it) and keeps the last 50. */
object TripLog {
    private const val KEEP = 50
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var recorder: TripRecorder? = null
    private var trips: List<Trip> = emptyList()
    private var savedAt = 0L

    private fun prefs(c: Context) = c.getSharedPreferences("mmi_trips", Context.MODE_PRIVATE)

    fun start(context: Context) {
        if (recorder != null) return
        val c = context.applicationContext
        val r = TripRecorder(prefs(c).getString("current", null)?.let { Trip.fromText(it) })
        recorder = r
        trips = prefs(c).getString("trips", null)?.lines()?.mapNotNull { Trip.fromText(it) }.orEmpty()
        CarLocation.acquire(c, "trips")
        scope.launch {
            CarLocation.get(c).location.collect { l ->
                val tick = android.os.SystemClock.elapsedRealtime()
                val per100 = CarCore.data.value.avgConsumption?.takeIf { it > 0f && it < 50f }
                val done = r.feed(System.currentTimeMillis(), tick, l?.speedMps ?: return@collect, per100)
                if (done != null) trips = (listOf(done) + trips).take(KEEP)
                if (done != null || tick - savedAt > 20_000) {
                    savedAt = tick
                    prefs(c).edit().putString("current", r.current?.text()).putString("trips", trips.joinToString("\n") { it.text() }).apply()
                }
            }
        }
    }

    private fun map(t: Trip) = mapOf(
        "start" to t.start, "end" to t.end, "km" to t.km, "minutes" to t.movingMs / 60_000.0,
        "average" to t.averageKmh, "max" to t.maxKmh, "litres" to t.litres,
    )

    fun get(c: Context): Map<String, Any?> = mapOf(
        "now" to recorder?.current?.let { map(it) },
        "trips" to trips.map { map(it) },
        "price" to prefs(c).getFloat("price", 0f).toDouble(),
        "carTrips" to (CarProfile.gmFrames && CarCore.active.value),
    )

    fun setPrice(c: Context, price: Float) = prefs(c).edit().putFloat("price", price.coerceIn(0f, 100f)).apply()

    fun clear(c: Context) {
        trips = emptyList()
        prefs(c).edit().remove("trips").apply()
    }
}
