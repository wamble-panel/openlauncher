package com.openlauncher.app.map

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.openlauncher.app.service.NavigationService
import com.openlauncher.app.util.CarLocation
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class CameraAlert(val distanceM: Double, val limit: Int, val user: Boolean)

data class NavState(
    val destination: Place? = null,
    val route: Route? = null,
    val calculating: Boolean = false,
    val rerouting: Boolean = false,
    val message: String? = null,
    val next: Maneuver? = null,
    val following: Maneuver? = null,
    val distanceToNextM: Double = 0.0,
    val remainingM: Double = 0.0,
    val remainingS: Double = 0.0,
    val arrived: Boolean = false,
    val speedLimit: Int = 0,
    val speedKmh: Float = 0f,
    val overspeed: Boolean = false,
    val camera: CameraAlert? = null,
    val course: Float = 0f,
    val voiceOn: Boolean = true,
    val routingAvailable: Boolean = false,
    /** Name of the road the car is on. */
    val road: String = "",
    /** The road is one of the Interior Ministry's radar roads ([RadarRoads]). */
    val radarRoad: Boolean = false,
)

/**
 * Process-wide guidance: keeps following the route, speaking and warning while
 * the driver is on another MMI page. Fed with GPS fixes from the home screen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object NavigationEngine {
    private val _state = MutableStateFlow(NavState())
    val state: StateFlow<NavState> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val worker = Dispatchers.Default.limitedParallelism(1)

    private var context: Context? = null
    @Volatile private var graph: RoutingGraph? = null
    @Volatile private var planner: RoutePlanner? = null
    // Route searches have their own thread: guidance, speed limit and camera warnings carry
    // on with every GPS fix while a new route is being worked out.
    private val router = Dispatchers.Default.limitedParallelism(1)
    // Goes up with every new destination and with Stop: a route search still running for
    // an older request gives up instead of keeping the route worker busy.
    @Volatile private var request = 0
    private var cameras: List<SpeedCamera> = emptyList()
    @Volatile private var cameraWatch: CameraWatch? = null
    /** Goes up when the cameras change (map symbols). */
    @Volatile var camerasVersion = 0
        private set

    /** Keeps the car on its road between the fixes; the map asks it for every frame. */
    val tracker = CarTracker().apply { carSpeed = { com.openlauncher.app.util.LiveSpeed.mps() } }
    private var routeRoads: Set<Int> = emptySet()
    private var routeRoadsOf: Route? = null

    private var lastLat = Double.NaN
    private var lastLon = Double.NaN
    private var progressIndex = 0
    private var offRouteFixes = 0
    private var rerouteAfter = 0L
    private var limitSeen = 0
    private var limitSeenTimes = 0
    private var limitShown = 0
    private val overspeedWatch = OverspeedWatch()
    private var roadShown = -1
    private var roadName = ""
    private var radarRoad = false
    private var savedPlaceAt = 0L
    private var savedLat = Double.NaN
    private var savedLon = 0.0
    private val spokenStage = HashMap<Int, Int>()
    /** Cameras already announced on this pass, with the time they were last ahead. */
    private val announcedCameras = HashMap<Int, Long>()
    private var arrivalSpoken = false
    private var awaitingFix = false

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    /** Warnings the driver can switch off in Navigation settings. */
    @Volatile
    var overspeedBeep = true
        private set
    @Volatile
    var cameraAlerts = true
        private set

    /** Voice prompt health, shown on the System check page. */
    @Volatile
    var voiceStatus: String = "Not started"
        private set
    private var tone: ToneGenerator? = null

    fun init(ctx: Context) {
        if (context != null) return
        val app = ctx.applicationContext
        context = app
        val navPrefs = app.getSharedPreferences("mmi_nav", Context.MODE_PRIVATE)
        val voice = navPrefs.getBoolean("voice", true)
        overspeedBeep = navPrefs.getBoolean("overspeed_beep", true)
        cameraAlerts = navPrefs.getBoolean("camera_alerts", true)
        _state.update { it.copy(voiceOn = voice) }
        scope.launch(worker) { loadData() }
        // Same GPS listener as the home screen; the navigation service keeps it
        // running while another app is in front.
        scope.launch(worker) {
            CarLocation.get(app).location.filterNotNull()
                // Satellite counts repeat the same position: only real fixes count (off-route, camera).
                .distinctUntilChangedBy { it.timestamp }.collect { update(it) }
        }
        voiceStatus = "Starting…"
        tts = TextToSpeech(app) { status ->
            if (status != TextToSpeech.SUCCESS) {
                voiceStatus = "No text-to-speech engine — install Speech Services by Google"
            } else {
                val t = tts ?: return@TextToSpeech
                var result = t.setLanguage(Locale.US)
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) result = t.setLanguage(Locale.ENGLISH)
                voiceStatus = if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    "Engine ${t.defaultEngine} has no English voice"
                } else "Ready (${t.defaultEngine})"
                t.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) = Unit
                    override fun onDone(id: String?) = releaseFocus()
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) = releaseFocus()
                })
                ttsReady = true
            }
        }
    }

    /** Nearest road to a point (for road memory), or null without routing data. */
    fun snapRoad(lat: Double, lon: Double, heading: Float?, maxMeters: Double = 25.0): Snap? =
        runCatching { graph?.snap(lat, lon, heading, maxMeters) }.getOrNull()

    /** The road network (for the map), once loaded. */
    val roads: RoutingGraph? get() = graph

    /** Re-open map files after an import. */
    fun reloadData() {
        scope.launch(worker) { loadData() }
    }

    private fun loadData() {
        val ctx = context ?: return
        graph = RoutingGraph.open(MapData.routing(ctx))
        planner = null
        val list = ArrayList<SpeedCamera>()
        runCatching {
            SQLiteDatabase.openDatabase(MapData.safety(ctx).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT lat, lon, maxspeed, direction FROM cameras", null).use { c ->
                    while (c.moveToNext()) list += SpeedCamera(c.getDouble(0), c.getDouble(1), c.getInt(2), false, degrees(c.getString(3)))
                }
            }
        }
        list += userCameras(ctx)
        setCameras(list)
        tracker.reset()
        _state.update { it.copy(routingAvailable = graph != null) }
    }

    private fun degrees(text: String?): Float? = text?.trim()?.toFloatOrNull()?.let { ((it % 360f) + 360f) % 360f }

    private fun setCameras(list: List<SpeedCamera>) {
        cameras = list
        cameraWatch = graph?.let { g -> runCatching { CameraWatch(g, list) }.getOrNull() }
        camerasVersion++
    }

    /** Cameras around a place, one per spot, for the map: lat, lon. */
    fun camerasNear(lat: Double, lon: Double, radiusM: Double): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        for (c in cameras) {
            if (abs(c.lat - lat) > radiusM / 111_000 || distanceMeters(lat, lon, c.lat, c.lon) > radiusM) continue
            if (out.none { distanceMeters(it.first, it.second, c.lat, c.lon) < 60 }) out += c.lat to c.lon
        }
        return out
    }

    /** Where the car was last, also from before the unit was switched off: lat, lon, or null. */
    fun lastPlace(ctx: Context): DoubleArray? {
        if (!lastLat.isNaN()) return doubleArrayOf(lastLat, lastLon)
        val p = ctx.getSharedPreferences("mmi_nav", Context.MODE_PRIVATE).getString("last_place", null)?.split(',') ?: return null
        val lat = p.getOrNull(0)?.toDoubleOrNull() ?: return null
        val lon = p.getOrNull(1)?.toDoubleOrNull() ?: return null
        return doubleArrayOf(lat, lon)
    }

    private fun userCameras(ctx: Context): List<SpeedCamera> =
        ctx.getSharedPreferences("mmi_nav", Context.MODE_PRIVATE).getString("user_cameras", "")!!
            .split(';').mapNotNull { entry ->
                val p = entry.split(',')
                if (p.size < 2) null else runCatching { SpeedCamera(p[0].toDouble(), p[1].toDouble(), p.getOrNull(2)?.toInt() ?: 0, true, degrees(p.getOrNull(3))) }.getOrNull()
            }

    /** Saves a camera at the current position. */
    fun markCamera(): Boolean {
        val ctx = context ?: return false
        if (lastLat.isNaN()) return false
        val prefs = ctx.getSharedPreferences("mmi_nav", Context.MODE_PRIVATE)
        val limit = _state.value.speedLimit
        val course = _state.value.course
        val entry = "%.6f,%.6f,%d,%.0f".format(Locale.US, lastLat, lastLon, limit, course)
        val existing = prefs.getString("user_cameras", "")!!
        prefs.edit().putString("user_cameras", if (existing.isEmpty()) entry else "$existing;$entry").apply()
        scope.launch(worker) { setCameras(cameras + SpeedCamera(lastLat, lastLon, limit, true, course)) }
        return true
    }

    fun setOverspeedBeep(on: Boolean) {
        overspeedBeep = on
        context?.getSharedPreferences("mmi_nav", Context.MODE_PRIVATE)?.edit()?.putBoolean("overspeed_beep", on)?.apply()
    }

    fun setCameraAlerts(on: Boolean) {
        cameraAlerts = on
        context?.getSharedPreferences("mmi_nav", Context.MODE_PRIVATE)?.edit()?.putBoolean("camera_alerts", on)?.apply()
    }

    fun setVoice(on: Boolean) {
        context?.getSharedPreferences("mmi_nav", Context.MODE_PRIVATE)?.edit()?.putBoolean("voice", on)?.apply()
        if (!on) tts?.stop()
        _state.update { it.copy(voiceOn = on) }
    }

    fun stop() {
        request++
        context?.let { NavigationService.stop(it) }
        // No prompt after the guidance has ended, and the music gets its volume back.
        tts?.stop()
        releaseFocus()
        scope.launch(worker) {
            spokenStage.clear()
            arrivalSpoken = false
            awaitingFix = false
            progressIndex = 0
            _state.update {
                it.copy(destination = null, route = null, calculating = false, rerouting = false, message = null,
                    next = null, following = null, arrived = false, distanceToNextM = 0.0, remainingM = 0.0, remainingS = 0.0)
            }
        }
    }

    /** Plans a route from the last GPS fix. Without routing data it falls back to a direct line. */
    fun navigateTo(place: Place) {
        val mine = ++request
        context?.let { NavigationService.start(it) }
        scope.launch(worker) { if (mine == request) navigateNow(place) }
    }

    private fun navigateNow(place: Place) {
        spokenStage.clear()
        arrivalSpoken = false
        progressIndex = 0
        awaitingFix = false
        _state.update { it.copy(destination = place, route = null, calculating = true, rerouting = false, message = null, arrived = false, next = null) }
        if (graph == null) loadData()
        when {
            graph == null -> _state.update { it.copy(calculating = false, message = "Routing data not imported — showing direct line") }
            lastLat.isNaN() -> {
                awaitingFix = true
                _state.update { it.copy(calculating = false, message = "Waiting for GPS to plan the route") }
            }
            else -> firstRoute(place, _state.value.course.takeIf { _state.value.speedKmh > 5f })
        }
    }

    private fun firstRoute(place: Place, heading: Float?) = findRoute(place, heading) { route ->
        progressIndex = 0
        offRouteFixes = 0
        _state.update {
            it.copy(route = route, calculating = false, message = if (route == null) "No road route found — showing direct line" else null)
        }
        route?.maneuvers?.firstOrNull()?.let { if (it.type == ManeuverType.DEPART) speak(it.spokenText) }
    }

    /**
     * Searches from the last position on the route thread; [done] runs back on the guidance
     * thread, unless Stop or another destination came in the meantime.
     */
    private fun findRoute(place: Place, heading: Float?, done: (Route?) -> Unit) {
        val g = graph ?: return done(null)
        val mine = request
        val lat = lastLat
        val lon = lastLon
        scope.launch(router) {
            if (mine != request) return@launch
            val route = plan(g, lat, lon, heading, place, mine)
            kotlinx.coroutines.withContext(worker) { if (mine == request) done(route) }
        }
    }

    private fun plan(g: RoutingGraph, lat: Double, lon: Double, heading: Float?, place: Place, mine: Int): Route? {
        val start = g.snap(lat, lon, heading, 400.0) ?: return null
        val end = g.snap(place.lat, place.lon, null, 3000.0) ?: return null
        val p = planner?.takeIf { it.graph === g } ?: RoutePlanner(g).also { planner = it }
        return runCatching { p.plan(start, end, heading, cancelled = { request != mine }) }.getOrNull()
    }

    private fun update(fix: com.openlauncher.app.util.LocationData) {
        val lat = fix.latitude
        val lon = fix.longitude
        val speedMps = fix.speedMps
        lastLat = lat
        lastLon = lon
        val now = android.os.SystemClock.uptimeMillis()
        if (awaitingFix) {
            awaitingFix = false
            val dest = _state.value.destination
            if (graph != null && dest != null) {
                _state.update { it.copy(calculating = true) }
                firstRoute(dest, null)
            }
        }
        val speedKmh = speedMps * 3.6f
        val s = _state.value
        var next = s.next
        var following = s.following
        var distNext = s.distanceToNextM
        var remaining = s.remainingM
        var remainingS = s.remainingS
        var arrived = s.arrived
        val route = s.route
        var routeM = -1.0
        var offset = Double.MAX_VALUE
        var routeIndex = 0
        if (route != null && !arrived) project(route, lat, lon).let { (i, along, off) -> routeIndex = i; routeM = along; offset = off }
        if (route !== routeRoadsOf) {
            routeRoadsOf = route
            routeRoads = route?.pieces?.mapTo(HashSet()) { it.useg } ?: emptySet()
        }
        val roads = routeRoads
        tracker.onFix(
            now, lat, lon, speedMps.toDouble(), fix.courseDeg, fix.accuracy, graph,
            onRoute = { it in roads }, routeM = if (offset < 40) routeM else -1.0,
        )
        val match = tracker.match
        val course = tracker.pose(now)?.course ?: s.course

        if (route != null && !arrived) {
            val along = routeM
            progressIndex = routeIndex
            // Off the route: away from it, or for some fixes surely on another road beside it.
            val beside = match != null && match.fixes >= 3 && match.useg !in roads && offset > 18 && speedMps > 3
            if (offset > 50.0 || beside) offRouteFixes++ else offRouteFixes = 0
            if (offRouteFixes >= 3 && !s.rerouting && android.os.SystemClock.elapsedRealtime() >= rerouteAfter) {
                offRouteFixes = 0
                reroute(course.takeIf { speedKmh > 5f })
            }
            val mi = route.maneuvers.indexOfFirst { it.alongM > along + 5.0 }
            next = route.maneuvers.getOrNull(mi)
            following = route.maneuvers.getOrNull(mi + 1)
            distNext = (next?.alongM ?: route.lengthM) - along
            remaining = (route.lengthM - along).coerceAtLeast(0.0)
            remainingS = (route.durationS - route.timeAt(along)).coerceAtLeast(0.0)
            // While a new route is being worked out, the old one's turns are not read out.
            if (next != null && mi >= 0 && !_state.value.rerouting) announce(mi, next, distNext, speedMps)
            if (remaining < 30.0) {
                arrived = true
                if (!arrivalSpoken) {
                    arrivalSpoken = true
                    speak("You have arrived at your destination")
                }
            }
        }

        val limit = speedLimit(match)
        if (match != null && match.useg != roadShown) {
            roadShown = match.useg
            val names = graph?.names(match.useg)
            roadName = names?.display ?: ""
            radarRoad = RadarRoads.has(names, lon)
        }
        val camera = if (cameraAlerts) cameraAhead(match, speedMps, now) else null
        if (overspeedWatch.update(now, speedKmh, limit) && overspeedBeep) beep()
        val overspeed = overspeedWatch.over

        // For a map that is there at once the next time, before the first satellite.
        if (now - savedPlaceAt > 20_000 && (savedLat.isNaN() || distanceMeters(savedLat, savedLon, lat, lon) > 15)) {
            savedPlaceAt = now; savedLat = lat; savedLon = lon
            context?.getSharedPreferences("mmi_nav", Context.MODE_PRIVATE)?.edit()?.putString("last_place", "%.6f,%.6f".format(Locale.US, lat, lon))?.apply()
        }

        _state.update {
            it.copy(
            next = next, following = following, distanceToNextM = distNext, remainingM = remaining,
            remainingS = remainingS, arrived = arrived, speedLimit = limit, speedKmh = speedKmh,
            overspeed = overspeed, camera = camera, course = course, road = if (match != null) roadName else "", radarRoad = match != null && radarRoad,
            )
        }
    }

    private fun reroute(heading: Float?) {
        val dest = _state.value.destination ?: return
        if (graph == null) return
        _state.update { it.copy(rerouting = true) }
        speak("Recalculating")
        findRoute(dest, heading) { route ->
            offRouteFixes = 0
            if (route != null) {
                spokenStage.clear()
                progressIndex = 0
            } else {
                // No other way found: keep the route and the place on it, and look again later
                // instead of saying "Recalculating" every few seconds.
                rerouteAfter = android.os.SystemClock.elapsedRealtime() + 20_000
            }
            _state.update { it.copy(route = route ?: it.route, rerouting = false) }
        }
    }

    /** Nearest point on the route around the last known progress: (point index, along metres, offset metres). */
    private fun project(route: Route, lat: Double, lon: Double): Triple<Int, Double, Double> {
        val n = route.lat.size
        val from = (progressIndex - 3).coerceAtLeast(0)
        val to = (progressIndex + 120).coerceAtMost(n - 2)
        val cosLat = cos(Math.toRadians(lat))
        var bestIdx = progressIndex.coerceIn(0, (n - 2).coerceAtLeast(0))
        var bestT = 0.0
        var bestD = Double.MAX_VALUE
        for (i in from..to) {
            val ax = (route.lon[i] - lon) * cosLat * 111320.0
            val ay = (route.lat[i] - lat) * 111320.0
            val bx = (route.lon[i + 1] - lon) * cosLat * 111320.0
            val by = (route.lat[i + 1] - lat) * 111320.0
            val dx = bx - ax
            val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 > 0) ((-ax * dx - ay * dy) / len2).coerceIn(0.0, 1.0) else 0.0
            val px = ax + t * dx
            val py = ay + t * dy
            val d = sqrt(px * px + py * py)
            if (d < bestD) {
                bestD = d; bestIdx = i; bestT = t
            }
        }
        if (n < 2) return Triple(0, 0.0, 0.0)
        val along = route.cumDist[bestIdx] + (route.cumDist[bestIdx + 1] - route.cumDist[bestIdx]) * bestT
        return Triple(bestIdx, along, bestD)
    }

    private fun announce(index: Int, m: Maneuver, distance: Double, speedMps: Float) {
        if (m.type == ManeuverType.DEPART) return
        val stage = spokenStage[index] ?: 0
        val far = when {
            speedMps > 22f -> 1500.0
            speedMps > 14f -> 800.0
            else -> 400.0
        }
        val near = maxOf(120.0, speedMps * 9.0)
        val now = maxOf(25.0, speedMps * 3.0)
        when {
            stage < 3 && distance <= now -> { spokenStage[index] = 3; speak(m.spokenText) }
            stage < 2 && distance <= near -> { spokenStage[index] = 2; speak("In ${spokenDistance(distance)}, ${m.spokenText.replaceFirstChar { it.lowercase() }}") }
            stage < 1 && distance <= far && distance > near + 150 -> { spokenStage[index] = 1; speak("In ${spokenDistance(distance)}, ${m.spokenText.replaceFirstChar { it.lowercase() }}") }
        }
    }

    private fun spokenDistance(m: Double): String = when {
        m >= 950 -> {
            val km = (m / 100.0).roundToInt() / 10.0
            if (km == km.toInt().toDouble()) "${km.toInt()} kilometer" + (if (km.toInt() == 1) "" else "s") else "$km kilometers"
        }
        m >= 100 -> "${(m / 50.0).roundToInt() * 50} meters"
        else -> "${(m / 10.0).roundToInt() * 10} meters"
    }

    /** The limit of the road, once two fixes agree on it: no flicker at crossings and beside other roads. */
    private fun speedLimit(match: CarTracker.Match?): Int {
        val g = graph
        val seen = if (match != null && g != null) g.maxspeed(match.useg) else 0
        if (seen == limitSeen) limitSeenTimes++ else { limitSeen = seen; limitSeenTimes = 1 }
        if (limitSeenTimes >= 2) limitShown = seen
        return limitShown
    }

    /** The next camera on the road ahead (measured along the road), announced once per pass. */
    private fun cameraAhead(match: CarTracker.Match?, speedMps: Float, now: Long): CameraAlert? {
        announcedCameras.values.removeAll { now - it > 120_000 }
        val watch = cameraWatch ?: return null
        val path = tracker.path ?: return null
        // The road must be certain: the same one for two fixes.
        if (match == null || match.fixes < 2 || speedMps < 1.4f) return null
        val found = watch.ahead(path, (speedMps * 14.0).coerceIn(300.0, 800.0)) ?: return null
        val known = found.ids.any { it in announcedCameras }
        for (id in found.ids) announcedCameras[id] = now
        if (!known) {
            beep()
            speak(if (found.limit > 0) "Speed camera ahead. Limit ${found.limit}" else "Speed camera ahead")
        }
        return CameraAlert(found.distanceM, found.limit, found.user)
    }

    private fun speak(text: String) {
        val t = tts ?: return
        if (!ttsReady || !_state.value.voiceOn) return
        requestFocus()
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "mmi-nav")
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { }

    @Suppress("DEPRECATION")
    private fun requestFocus() {
        val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
    }

    @Suppress("DEPRECATION")
    private fun releaseFocus() {
        val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        am.abandonAudioFocus(focusListener)
    }

    private fun beep() {
        runCatching {
            val t = tone ?: ToneGenerator(AudioManager.STREAM_MUSIC, 80).also { tone = it }
            t.startTone(ToneGenerator.TONE_PROP_BEEP2, 250)
        }
    }
}
