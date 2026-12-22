package com.openlauncher.app.util

import android.content.Context
import android.media.AudioManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Speed-dependent volume: as the car goes faster the music gets a little louder to stay
 * above road noise, and comes back down when it slows. Off / Low / Mid / High add up to
 * 0 / 2 / 3 / 4 volume steps, one step per 30 km/h. Only MMI's own boost is ever undone,
 * so a volume the driver set by hand is kept.
 */
object SpeedVolume {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var app: Context? = null
    @Volatile var level = 0
        private set
    /** Steps asked for at this speed, and those really added (none at full volume or when silent). */
    private var wanted = 0
    private var applied = 0

    fun init(context: Context) {
        if (app != null) return
        val ctx = context.applicationContext
        app = ctx
        level = ctx.getSharedPreferences("mmi_prefs", Context.MODE_PRIVATE).getInt("speed_volume", 0)
        scope.launch {
            CarLocation.get(ctx).location.collect { loc ->
                val kmh = (loc?.speedMps ?: 0f) * 3.6f
                apply(speedBoost(kmh, wanted, intArrayOf(0, 2, 3, 4)[level]))
            }
        }
    }

    fun setLevel(context: Context, value: Int) {
        level = value.coerceIn(0, 3)
        context.getSharedPreferences("mmi_prefs", Context.MODE_PRIVATE).edit().putInt("speed_volume", level).apply()
        if (level == 0) apply(0)
    }

    @Synchronized
    private fun apply(boost: Int) {
        val ctx = app ?: return
        if (boost == wanted) return
        val delta = if (boost > wanted) boost - wanted else boost.coerceAtMost(applied) - applied
        wanted = boost
        if (delta == 0) return
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            // Silent by the driver's choice: stays silent.
            if (now == 0) { applied = 0; return }
            val to = (now + delta).coerceIn(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            if (to != now) audio.setStreamVolume(AudioManager.STREAM_MUSIC, to, 0)
            applied = if (delta > 0) applied + (to - now) else boost
        }
    }
}

/**
 * Volume steps to add at [kmh]: one per 30 km/h up to [max]. A step is only taken back 5 km/h
 * below where it came on, so driving at a steady 60 does not move the volume up and down.
 */
internal fun speedBoost(kmh: Float, current: Int, max: Int): Int {
    val up = (kmh / 30f).toInt()
    val down = ((kmh + 5f) / 30f).toInt()
    return (if (up > current) up else minOf(current, down)).coerceIn(0, max)
}
