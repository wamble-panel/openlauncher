package com.openlauncher.app.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.hypot

/** Same small town as [RoutePlannerTest]: Tahrir Street runs east-west at 30.0, Nile Road crosses it at 31.01. */
class RoadTrackerTest {
    private val graph = RoutingGraph.open(File(javaClass.classLoader!!.getResource("routing/test.graph")!!.toURI()))!!

    private fun metres(p: CarPose, lat: Double, lon: Double) = hypot(p.x - World.x(lon), p.y - World.y(lat)) / World.perMetre(lat)

    @Test
    fun worldAndBack() {
        assertEquals(31.2357, World.lon(World.x(31.2357)), 1e-9)
        assertEquals(30.0444, World.lat(World.y(30.0444)), 1e-9)
        val a = World.y(30.0) - World.y(30.001)
        assertEquals(111.3, a / World.perMetre(30.0), 0.5)
    }

    @Test
    fun carStaysOnItsRoadBetweenFixes() {
        val t = CarTracker()
        // Driving east at 15 m/s; every fix lies 8 m beside the road.
        for (i in 0..5) t.onFix(i * 1000L, 30.0 + 8 / 111_320.0, 31.002 + i * 15 / 96_400.0, 15.0, 90f, 5f, graph)
        assertNotNull(t.match)
        val a = t.pose(6000)!!
        val b = t.pose(6500)!!
        assertEquals(90f, b.course, 3f)
        assertTrue(b.x > a.x) // moves on
        // On the road, not beside it.
        assertEquals(World.y(30.0), b.y, 3 * World.perMetre(30.0))
    }

    @Test
    fun standsStillWhileTheFixesWander() {
        val t = CarTracker()
        for (i in 0..3) t.onFix(i * 1000L, 30.0, 31.002 + i * 10 / 96_400.0, 10.0, 90f, 5f, graph)
        t.onFix(4000, 30.0, 31.0024, 0.0, Float.NaN, 5f, graph)
        val p = t.pose(4100)!!
        t.onFix(5000, 30.00005, 31.0025, 0.0, Float.NaN, 5f, graph)
        val q = t.pose(9000)!!
        assertEquals(p.x, q.x, 0.01)
        assertEquals(p.y, q.y, 0.01)
        assertEquals(0.0, q.speed, 0.0)
    }

    @Test
    fun stopsWithoutNewsUnlessTheCarTellsItsSpeed() {
        val t = CarTracker()
        for (i in 0..3) t.onFix(i * 1000L, 30.0, 31.002 + i * 10 / 96_400.0, 10.0, 90f, 5f, graph)
        val far = t.pose(20_000)!!
        val later = t.pose(30_000)!!
        assertEquals(far.x, later.x, 0.01)
        t.carSpeed = { 10.0 }
        assertTrue(t.pose(13_000)!!.x - t.pose(8_000)!!.x > 40 * World.perMetre(30.0))
    }

    @Test
    fun onlyCamerasOnTheRoadAheadCount() {
        val t = CarTracker()
        for (i in 0..2) t.onFix(i * 1000L, 30.0, 31.002 + i * 15 / 96_400.0, 15.0, 90f, 5f, graph)
        val path = t.path!!
        // On this road, 300 m on.
        val here = CameraWatch(graph, listOf(SpeedCamera(30.0, 31.0055, 60, false))).ahead(path, 500.0)
        assertNotNull(here)
        assertEquals(300.0, here!!.distanceM, 40.0)
        assertEquals(60, here.limit)
        // Behind the car, on the crossing road, and for the traffic coming the other way.
        assertNull(CameraWatch(graph, listOf(SpeedCamera(30.0, 31.0005, 60, false))).ahead(path, 500.0))
        assertNull(CameraWatch(graph, listOf(SpeedCamera(30.004, 31.01, 60, false))).ahead(path, 2000.0))
        assertNull(CameraWatch(graph, listOf(SpeedCamera(30.0, 31.0055, 60, false, 90f))).ahead(path, 500.0))
        // A camera looks towards the traffic: facing west it measures the cars going east.
        assertNotNull(CameraWatch(graph, listOf(SpeedCamera(30.0, 31.0055, 60, false, 270f))).ahead(path, 500.0))
        // The driver marked one while going east.
        assertNotNull(CameraWatch(graph, listOf(SpeedCamera(30.0, 31.0055, 60, true, 90f))).ahead(path, 500.0))
    }

    @Test
    fun severalCamerasAtOneSpotAreOne() {
        val t = CarTracker()
        for (i in 0..2) t.onFix(i * 1000L, 30.0, 31.002 + i * 15 / 96_400.0, 15.0, 90f, 5f, graph)
        val a = CameraWatch(graph, listOf(SpeedCamera(30.0, 31.0055, 0, false), SpeedCamera(30.00005, 31.0057, 60, false))).ahead(t.path!!, 500.0)!!
        assertEquals(listOf(0, 1), a.ids.sorted())
        assertEquals(60, a.limit)
    }

    @Test
    fun overspeedBeepsOnceAndLate() {
        val w = OverspeedWatch()
        assertFalse(w.update(10_000, 64f, 60)) // inside the margin
        assertFalse(w.update(11_000, 70f, 60))
        assertFalse(w.update(12_000, 70f, 60))
        assertTrue(w.update(14_500, 70f, 60))
        assertFalse(w.update(16_000, 72f, 60))
        assertFalse(w.update(17_000, 55f, 60))
        assertFalse(w.over)
        // Over again shortly after: shown, but no second beep within a minute.
        w.update(18_000, 70f, 60)
        assertFalse(w.update(22_000, 70f, 60))
        assertTrue(w.over)
        assertFalse(w.update(30_000, 200f, 0)) // no limit known
    }

    @Test
    fun sunOverCairo() {
        // 21 June 2026: noon at 10:57 UTC, about 83 degrees high; midnight dark.
        assertEquals(83.4, Sun.elevation(30.04, 31.24, 1_782_039_420_000L), 0.6)
        assertTrue(Sun.isNight(30.04, 31.24, 1_782_039_420_000L + 12 * 3_600_000L))
        assertFalse(Sun.isNight(30.04, 31.24, 1_782_039_420_000L))
    }

    @Test
    fun symbolsAreValidPaths() {
        for (kind in (0..17) + listOf(MapScene.PIN_CAMERA, MapScene.PIN_BUMP, MapScene.PIN_POTHOLE, MapScene.PIN_DESTINATION)) {
            val t = MapIcons.path(kind).trim().split(Regex(" +"))
            var i = 0
            while (i < t.size) {
                val n = when (t[i++]) { "M", "L" -> 2; "C" -> 6; "Z" -> 0; else -> throw AssertionError("kind $kind at ${t[i - 1]}") }
                repeat(n) { t[i++].toDouble() }
            }
        }
    }
}
