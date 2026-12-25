package com.openlauncher.app.ui.screen

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openlauncher.app.map.CameraAlert
import com.openlauncher.app.map.HazardType
import com.openlauncher.app.map.ManeuverType
import com.openlauncher.app.map.MapData
import com.openlauncher.app.map.MapInstaller
import com.openlauncher.app.map.MapScene
import com.openlauncher.app.map.NavMapView
import com.openlauncher.app.map.NavState
import com.openlauncher.app.map.NavigationEngine
import com.openlauncher.app.map.Place
import com.openlauncher.app.map.RoadMemory
import com.openlauncher.app.map.Sun
import com.openlauncher.app.map.distanceMeters
import com.openlauncher.app.map.formatDistance
import com.openlauncher.app.util.CarInfoLink
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val Card = Color(0xF2151B22)
private val CardSoft = Color(0xFF242D38)
private val Accent = Color(0xFF2F9BFF)
private val Soft = Color(0xFFA9B6C6)
private val CardShape = RoundedCornerShape(22.dp)

/** Metres from the top to the bottom of the screen: close in town and before a turn, wide at speed. */
internal fun autoSpan(speedKmh: Float, toTurnM: Double?): Double {
    val base = when {
        speedKmh < 25 -> 420.0
        speedKmh < 100 -> 420.0 + (speedKmh - 25) / 75 * 780
        else -> 1200.0 + (speedKmh - 100).coerceAtMost(40f) * 10
    }
    // Before a turn the crossing comes closer, never the other way round.
    return if (toTurnM != null && toTurnM < 350) minOf(base, 260.0 + toTurnM) else base
}

/** The map with everything on it. */
@Composable
internal fun NavMap(
    // False while a full-screen panel covers the map: it stops drawing until shown again.
    active: Boolean,
    here: LatLng?,
    nav: NavState,
    metric: Boolean,
    onOpenDestination: () -> Unit,
    onSearch: () -> Unit,
    onPick: (Place) -> Unit,
    onOpenPage: (String) -> Unit,
    onEnd: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("mmi_nav", Context.MODE_PRIVATE) }
    // 0 = tilted, 1 = flat with the driving direction up, 2 = north up.
    var view by remember { mutableIntStateOf(prefs.getInt("map_view", if (prefs.getBoolean("north_up", false)) 2 else 0)) }
    var menu by remember { mutableStateOf(false) }
    var following by remember { mutableStateOf(true) }
    var zoom by remember { mutableDoubleStateOf(1.0) }
    var toast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toast) { if (toast != null) { delay(2200); toast = null } }

    val map = remember { NavMapView(context) }
    val install by MapInstaller.state.collectAsStateWithLifecycle()
    LaunchedEffect(map, install.finished) { map.open(MapData.picture(context)) }
    LaunchedEffect(map) {
        val start = NavigationEngine.lastPlace(context) ?: doubleArrayOf(30.0444, 31.2357)
        map.startAt(start[0], start[1])
        map.scene.car = NavigationEngine.tracker::pose
    }
    map.onPan = { following = false }
    map.onZoom = { f -> zoom = (zoom * f).coerceIn(0.25, 400.0) }
    map.onPick = { lat, lon ->
        onPick(Place(-System.currentTimeMillis(), "Point on the map", "Point on the map", "", "place:point", lat, lon, 0))
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, map) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> map.onResume()
                Lifecycle.Event.ON_PAUSE -> map.onPause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        // The car's own speed while the map is open: it glides on without satellites.
        CarInfoLink.stream(true)
        onDispose {
            lifecycle.removeObserver(observer)
            map.onPause()
            CarInfoLink.stream(false)
        }
    }

    // Zoom with speed in steps of 10 km/h, so it does not breathe all the time.
    val step = (nav.speedKmh / 10).roundToInt() * 10f
    val turn = if (nav.route != null && nav.next != null) (nav.distanceToNextM / 50).roundToInt() * 50.0 else null
    LaunchedEffect(step, turn, zoom, following) {
        map.scene.spanMeters = (autoSpan(if (following) step else 0f, if (following) turn else null) * zoom).coerceIn(120.0, 900_000.0)
        map.wake()
    }
    LaunchedEffect(following, view) {
        map.scene.following = following
        map.scene.northUp = view == 2
        map.scene.tilted = view == 0
        map.wake()
    }
    // Back to the car half a minute after the last touch while driving.
    LaunchedEffect(following, nav.speedKmh > 15) {
        if (!following && nav.speedKmh > 15) { delay(30_000); following = true }
    }
    // Starting guidance always brings the camera back onto the car.
    LaunchedEffect(nav.route != null, nav.destination) { if (nav.route != null) { following = true; zoom = 1.0 } }
    LaunchedEffect(here, nav.course, nav.speedKmh) { map.wake() }
    LaunchedEffect(nav.route, nav.destination, if (nav.route == null) here else null) {
        val d = nav.destination
        map.scene.route = nav.route
        map.scene.destination = d?.let { doubleArrayOf(it.lat, it.lon) }
        map.scene.direct = if (nav.route == null && d != null && here != null) doubleArrayOf(here.latitude, here.longitude, d.lat, d.lon) else null
        map.wake()
    }
    // Colours: the driver's choice, otherwise by the sun.
    var night by remember { mutableStateOf(true) }
    LaunchedEffect(here == null) {
        val mode = context.getSharedPreferences("mmi_prefs", Context.MODE_PRIVATE)
        while (true) {
            val at = NavigationEngine.lastPlace(context) ?: doubleArrayOf(30.0444, 31.2357)
            night = when (mode.getInt("day_night", 0)) { 1 -> false; 2 -> true; else -> Sun.isNight(at[0], at[1], System.currentTimeMillis()) }
            map.scene.night = night
            map.wake()
            delay(60_000)
        }
    }
    // Cameras and bumps within a few kilometres.
    val spots by RoadMemory.version.collectAsStateWithLifecycle()
    LaunchedEffect(spots, NavigationEngine.camerasVersion, here?.let { (it.latitude * 50).roundToInt() to (it.longitude * 50).roundToInt() }) {
        val at = here ?: NavigationEngine.lastPlace(context)?.let { LatLng(it[0], it[1]) } ?: return@LaunchedEffect
        map.scene.pins = NavigationEngine.camerasNear(at.latitude, at.longitude, 6000.0).map { Triple(it.first, it.second, MapScene.PIN_CAMERA) } +
            RoadMemory.confirmedSpots().filter { distanceMeters(at.latitude, at.longitude, it.first, it.second) < 4000 }
                .map { Triple(it.first, it.second, if (it.third) MapScene.PIN_BUMP else MapScene.PIN_POTHOLE) }
        map.wake()
    }

    val covered = remember { mutableStateMapOf<String, androidx.compose.ui.geometry.Rect>() }
    val card: (String) -> Modifier = { name ->
        Modifier.onGloballyPositioned { c ->
            val r = c.boundsInRoot()
            // Only a card that really moved: every write here draws the page again.
            if (covered[name] != r) covered[name] = r
        }
    }
    LaunchedEffect(covered.toMap(), nav.destination != null, following) {
        map.scene.covered = covered.filterKeys { it != "turn" || nav.destination != null }.values.map { floatArrayOf(it.left, it.top, it.right, it.bottom) }
        // The car sits right of the turn card, so the road ahead stays free.
        map.scene.anchorX = if (nav.destination != null) 0.18f else 0f
        map.wake()
    }

    Box(Modifier.fillMaxSize().background(if (night) Color(0xFF10151C) else Color(0xFFEFF1F3))) {
        AndroidView(factory = { map }, update = { it.active = active }, modifier = Modifier.fillMaxSize())

        // ── Top left: the next turn, or where to? ────────────────────────────
        Column(Modifier.align(Alignment.TopStart).padding(20.dp).width(430.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(64.dp).clip(CardShape).background(Card).pressable { onOpenPage("home") }, contentAlignment = Alignment.Center) {
                    MmiLineIcon(MmiLine.HOME, Color.White, Modifier.size(32.dp))
                }
                Row(
                    Modifier.weight(1f).height(64.dp).then(card("search")).clip(CardShape).background(Card).pressable(onSearch).padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MmiLineIcon(MmiLine.SEARCH, Soft, Modifier.size(28.dp))
                    Spacer(Modifier.width(14.dp))
                    Text("Where to?", color = Color.White, fontFamily = MmiFont, fontSize = 24.sp, modifier = Modifier.weight(1f))
                    Box(Modifier.size(48.dp).pressable(onOpenDestination), contentAlignment = Alignment.Center) {
                        MmiLineIcon(MmiLine.STAR, Color.White, Modifier.size(28.dp))
                    }
                }
            }
            if (nav.destination != null) TurnCard(nav, here, metric, card("turn"))
        }

        // ── Right: view, zoom, menu ──────────────────────────────────────────
        Column(
            Modifier.align(Alignment.CenterEnd).padding(end = 20.dp).then(card("buttons")),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MapButton({ view = (view + 1) % 3; prefs.edit().putInt("map_view", view).apply(); following = true }) {
                Text(when (view) { 0 -> "3D"; 1 -> "2D"; else -> "N" }, color = Color.White, fontFamily = MmiFont, fontWeight = FontWeight.Medium, fontSize = 24.sp)
            }
            Column(Modifier.clip(CardShape).background(Card)) {
                Box(Modifier.size(68.dp).pressable { zoom = (zoom / 1.6).coerceAtLeast(0.25) }, contentAlignment = Alignment.Center) { MmiLineIcon(MmiLine.PLUS, Color.White, Modifier.size(34.dp)) }
                Box(Modifier.size(68.dp).pressable { zoom = (zoom * 1.6).coerceAtMost(400.0) }, contentAlignment = Alignment.Center) { MmiLineIcon(MmiLine.MINUS, Color.White, Modifier.size(34.dp)) }
            }
            MapButton({ menu = !menu }, menu) { MmiLineIcon(MmiLine.DOTS, Color.White, Modifier.size(34.dp)) }
        }

        // ── Bottom ───────────────────────────────────────────────────────────
        Row(
            Modifier.align(Alignment.BottomStart).padding(20.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (here != null) SpeedCard(nav, metric, card("speed"))
            if (nav.destination != null) TripCard(nav, here, metric, onEnd, card("trip"))
        }
        val road = nav.road
        AnimatedVisibility(
            visible = following && road.isNotEmpty() && nav.destination == null,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp), enter = fadeIn(tween(200)), exit = fadeOut(tween(200)),
        ) {
            Text(
                road, color = Color.White, fontFamily = MmiFont, fontWeight = FontWeight.Medium, fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 420.dp).then(card("road")).clip(RoundedCornerShape(50)).background(Card).padding(horizontal = 24.dp, vertical = 12.dp),
            )
        }
        AnimatedVisibility(
            visible = !following, modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp), enter = fadeIn(tween(150)), exit = fadeOut(tween(150)),
        ) {
            Row(
                Modifier.height(64.dp).clip(RoundedCornerShape(50)).background(Accent).pressable { following = true; zoom = 1.0 }.padding(horizontal = 26.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MmiLineIcon(MmiLine.LOCATE, Color.White, Modifier.size(28.dp))
                Spacer(Modifier.width(12.dp))
                Text("Back to the car", color = Color.White, fontFamily = MmiFont, fontWeight = FontWeight.Medium, fontSize = 22.sp)
            }
        }

        // ── Warnings and messages ────────────────────────────────────────────
        var last by remember { mutableStateOf<CameraAlert?>(null) }
        if (nav.camera != null) last = nav.camera
        AnimatedVisibility(
            visible = nav.camera != null, modifier = Modifier.align(Alignment.TopEnd).padding(20.dp),
            enter = fadeIn(tween(200)) + slideInVertically { -it / 2 }, exit = fadeOut(tween(300)),
        ) { last?.let { CameraCard(it, nav.speedKmh, metric) } }

        if (!MapData.picture(context).exists()) PictureMissing(Modifier.align(Alignment.Center))
        else if (here == null) Text(
            "Looking for satellites. This is where the car was last.", color = Color.White, fontFamily = MmiFont, fontSize = 18.sp,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp).clip(RoundedCornerShape(50)).background(Card).padding(horizontal = 22.dp, vertical = 12.dp),
        )

        if (menu) MarkMenu(nav, Modifier.align(Alignment.CenterEnd).padding(end = 104.dp)) { toast = it; menu = false }
        toast?.let {
            Text(
                it, color = Color.White, fontFamily = MmiFont, fontSize = 20.sp,
                modifier = Modifier.align(Alignment.Center).clip(CardShape).background(Card).padding(horizontal = 26.dp, vertical = 16.dp),
            )
        }
    }
}

@Composable
private fun MapButton(onClick: () -> Unit, on: Boolean = false, content: @Composable () -> Unit) {
    Box(Modifier.size(68.dp).clip(CardShape).background(if (on) Accent else Card).pressable(onClick), contentAlignment = Alignment.Center) { content() }
}

/** Arrow, distance and street of the next turn, and the one after it when it follows closely. */
@Composable
private fun TurnCard(nav: NavState, here: LatLng?, metric: Boolean, modifier: Modifier) {
    val destination = nav.destination ?: return
    val next = nav.next
    val busy = nav.rerouting || nav.calculating
    Column(modifier.fillMaxWidth().clip(CardShape).background(Card)) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            val type = when { nav.arrived -> ManeuverType.ARRIVE; next != null -> next.type; else -> ManeuverType.STRAIGHT }
            if (nav.route != null) ManeuverGlyph(type, next?.exit ?: 0, Color.White, Modifier.size(84.dp))
            else MmiLineIcon(MmiLine.NAV_ARROW, Accent, Modifier.size(64.dp))
            Spacer(Modifier.width(20.dp))
            Column {
                Text(
                    when {
                        nav.arrived -> "Arrived"
                        busy && nav.route == null -> "Finding the way"
                        next != null -> formatDistance(nav.distanceToNextM, metric)
                        else -> here?.let { formatDistance(distanceMeters(it.latitude, it.longitude, destination.lat, destination.lon), metric) } ?: "--"
                    },
                    color = Color.White, fontFamily = MmiFont, fontWeight = FontWeight.Medium, fontSize = 42.sp, maxLines = 1,
                )
                Text(
                    when {
                        nav.rerouting -> "Finding a new way"
                        nav.message != null -> nav.message
                        next != null && !nav.arrived -> next.road.display.ifEmpty { next.text }
                        else -> destination.title
                    },
                    color = Soft, fontFamily = MmiFont, fontSize = 22.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 27.sp,
                )
            }
        }
        // The last 300 metres as a bar that empties.
        if (next != null && !nav.arrived && nav.distanceToNextM < 300) {
            val left by animateFloatAsState((nav.distanceToNextM / 300).toFloat().coerceIn(0f, 1f), tween(900), label = "turn")
            Box(Modifier.fillMaxWidth().height(5.dp).background(CardSoft)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth().graphicsLayer { scaleX = left; transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f) }.background(Accent))
            }
        }
        val then = nav.following
        if (then != null && next != null && !nav.arrived && then.alongM - next.alongM < 250) {
            Row(Modifier.fillMaxWidth().background(CardSoft).padding(horizontal = 24.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Then", color = Soft, fontFamily = MmiFont, fontSize = 20.sp)
                Spacer(Modifier.width(14.dp))
                ManeuverGlyph(then.type, then.exit, Color.White, Modifier.size(36.dp))
            }
        }
    }
}

@Composable
private fun SpeedCard(nav: NavState, metric: Boolean, modifier: Modifier) {
    val k = if (metric) 1f else 1.609f
    Row(
        modifier.height(92.dp).clip(CardShape).background(if (nav.overspeed) Color(0xF2A81E1E) else Card).padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.widthIn(min = 74.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("${(nav.speedKmh / k).roundToInt()}", color = Color.White, fontFamily = MmiFont, fontWeight = FontWeight.Medium, fontSize = 42.sp, lineHeight = 44.sp)
            Text(if (metric) "km/h" else "mph", color = if (nav.overspeed) Color.White else Soft, fontFamily = MmiFont, fontSize = 16.sp, lineHeight = 18.sp)
        }
        if (nav.speedLimit > 0) SpeedLimitSign((nav.speedLimit / k).roundToInt(), Modifier.size(66.dp))
        // Only a quiet sign: the ministry says which roads have radars, not where on them.
        if (nav.radarRoad) Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            MmiLineIcon(MmiLine.CAMERA, Color(0xFFFFB74D), Modifier.size(34.dp))
            Text("Radar road", color = if (nav.overspeed) Color.White else Soft, fontFamily = MmiFont, fontSize = 16.sp, lineHeight = 18.sp, maxLines = 1)
        }
    }
}

/** Arrival time, time left, distance, and the end button. */
@Composable
private fun TripCard(nav: NavState, here: LatLng?, metric: Boolean, onEnd: () -> Unit, modifier: Modifier) {
    val d = nav.destination ?: return
    val left = if (nav.route != null) nav.remainingM else here?.let { distanceMeters(it.latitude, it.longitude, d.lat, d.lon) }
    val seconds = if (nav.route != null) nav.remainingS else null
    Row(modifier.height(92.dp).clip(CardShape).background(Card).padding(start = 24.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Fact(seconds?.let { formatEta(it) } ?: "--:--", "arrival")
        Spacer(Modifier.width(28.dp))
        Fact(seconds?.let { formatDuration(it) } ?: "--", "left")
        Spacer(Modifier.width(28.dp))
        Fact(left?.let { formatDistance(it, metric) } ?: "--", "distance")
        Spacer(Modifier.width(24.dp))
        Box(Modifier.size(64.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xFFD93A3A)).pressable(onEnd), contentAlignment = Alignment.Center) {
            MmiLineIcon(MmiLine.CLOSE, Color.White, Modifier.size(32.dp))
        }
    }
}

@Composable
private fun Fact(value: String, label: String) {
    Column {
        Text(value, color = Color.White, fontFamily = MmiFont, fontWeight = FontWeight.Medium, fontSize = 30.sp, lineHeight = 34.sp, maxLines = 1)
        Text(label, color = Soft, fontFamily = MmiFont, fontSize = 16.sp, lineHeight = 18.sp)
    }
}

@Composable
private fun CameraCard(cam: CameraAlert, speedKmh: Float, metric: Boolean) {
    val over = cam.limit > 0 && speedKmh > cam.limit + 3
    Row(
        Modifier.clip(CardShape).background(if (over) Color(0xF2A81E1E) else Card).padding(horizontal = 22.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Box(Modifier.size(56.dp).clip(CircleShape).background(Color(0xFFD32F2F)), contentAlignment = Alignment.Center) {
            MmiLineIcon(MmiLine.CAMERA, Color.White, Modifier.size(32.dp))
        }
        Column {
            Text(formatDistance(cam.distanceM, metric), color = Color.White, fontFamily = MmiFont, fontWeight = FontWeight.Medium, fontSize = 32.sp, lineHeight = 36.sp)
            Text(if (cam.user) "Your camera" else "Speed camera", color = if (over) Color.White else Soft, fontFamily = MmiFont, fontSize = 18.sp)
        }
        if (cam.limit > 0) SpeedLimitSign(if (metric) cam.limit else (cam.limit / 1.609f).roundToInt(), Modifier.size(60.dp))
    }
}

/** Units that still have the map without the ready-made picture. */
@Composable
private fun PictureMissing(modifier: Modifier) {
    val context = LocalContext.current
    val install by MapInstaller.state.collectAsStateWithLifecycle()
    Column(modifier.width(520.dp).clip(CardShape).background(Card).padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("The new map needs one file", color = Color.White, fontFamily = MmiFont, fontWeight = FontWeight.Medium, fontSize = 26.sp)
        Spacer(Modifier.height(8.dp))
        Text(
            when {
                install.running -> "${install.source}: ${install.doneBytes shr 20} of ${install.totalBytes shr 20} MB"
                install.error != null -> install.error!!
                else -> "About 95 MB, once. Connect the screen to Wi-Fi or your phone's hotspot. Guidance and search work without it."
            },
            color = Soft, fontFamily = MmiFont, fontSize = 19.sp, lineHeight = 25.sp,
        )
        Spacer(Modifier.height(20.dp))
        if (install.running) Box(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(CardSoft)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(install.fraction).clip(CircleShape).background(Accent))
        } else Box(
            Modifier.fillMaxWidth().height(62.dp).clip(CardShape).background(Accent).pressable { MapInstaller.download(context) }, contentAlignment = Alignment.Center,
        ) { Text("Download", color = Color.White, fontFamily = MmiFont, fontWeight = FontWeight.Medium, fontSize = 22.sp) }
    }
}

/** Voice on or off, and marking what is on the road right here. */
@Composable
private fun MarkMenu(nav: NavState, modifier: Modifier, done: (String) -> Unit) {
    Column(modifier.width(330.dp).clip(CardShape).background(Card).padding(10.dp)) {
        MenuRow(if (nav.voiceOn) MmiLine.SPEAKER else MmiLine.MUTE, if (nav.voiceOn) "Voice is on" else "Voice is off") { NavigationEngine.setVoice(!nav.voiceOn) }
        MenuRow(MmiLine.CAMERA, "Speed camera here") { done(if (NavigationEngine.markCamera()) "Camera saved" else "No position yet") }
        MenuRow(MmiLine.BUMP, "Speed bump here") { done(if (RoadMemory.markHere(HazardType.BUMP)) "Speed bump saved" else "No position yet") }
        MenuRow(MmiLine.BUMP, "Pothole here") { done(if (RoadMemory.markHere(HazardType.POTHOLE)) "Pothole saved" else "No position yet") }
        MenuRow(MmiLine.STAR, "That jolt was real") { done(if (RoadMemory.confirmLast()) "Saved" else "No jolt noticed yet") }
    }
}

@Composable
private fun MenuRow(icon: MmiLine, text: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(62.dp).clip(RoundedCornerShape(16.dp)).pressable(onClick).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        MmiLineIcon(icon, Color.White, Modifier.size(28.dp))
        Spacer(Modifier.width(16.dp))
        Text(text, color = Color.White, fontFamily = MmiFont, fontSize = 21.sp)
    }
}
