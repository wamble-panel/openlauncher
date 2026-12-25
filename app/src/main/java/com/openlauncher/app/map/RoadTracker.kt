package com.openlauncher.app.map

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The road under the car and the way it goes on: along the route when there is one, otherwise
 * straight on. Distances are metres from the car (behind it: negative).
 */
class RoadPath(
    val usegs: IntArray, val reversed: BooleanArray, val startM: DoubleArray,
    val x: DoubleArray, val y: DoubleArray, val m: DoubleArray,
) {
    val endM: Double get() = m.last()

    private fun index(at: Double): Int {
        var lo = 0
        var hi = m.size - 2
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (m[mid] <= at) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun point(at: Double, out: DoubleArray) {
        val i = index(at)
        val span = m[i + 1] - m[i]
        // Past the end the last piece simply goes on.
        val t = if (span > 1e-6) (at - m[i]) / span else 0.0
        out[0] = x[i] + (x[i + 1] - x[i]) * t
        out[1] = y[i] + (y[i + 1] - y[i]) * t
    }

    companion object {
        /** Follows the road from [alongM] on [useg] for [metres]. Roads for which [onRoute] is true are preferred. */
        fun follow(g: RoutingGraph, useg: Int, reversed: Boolean, alongM: Double, metres: Double, onRoute: (Int) -> Boolean): RoadPath {
            val us = ArrayList<Int>(); val rs = ArrayList<Boolean>(); val ss = ArrayList<Double>()
            var xs = DoubleArray(64); var ys = DoubleArray(64); var ms = DoubleArray(64)
            var n = 0
            fun add(px: Double, py: Double, pm: Double) {
                if (n > 0 && pm - ms[n - 1] < 0.05) return
                if (n == xs.size) { xs = xs.copyOf(n * 2); ys = ys.copyOf(n * 2); ms = ms.copyOf(n * 2) }
                xs[n] = px; ys[n] = py; ms[n] = pm; n++
            }
            var u = useg
            var rev = reversed
            var at = -(if (reversed) g.lengthM(useg) - alongM else alongM)
            while (true) {
                us += u; rs += rev; ss += at
                // Points of this road, spread so that its known length fits exactly.
                val count = g.pointCount(u)
                val len = g.lengthM(u)
                var px = 0.0; var py = 0.0; var sum = 0.0
                val d = DoubleArray(count)
                for (i in 0 until count) {
                    val k = if (rev) count - 1 - i else i
                    val wx = World.x(g.pointLonE6(u, k) / 1e6); val wy = World.y(g.pointLatE6(u, k) / 1e6)
                    if (i > 0) sum += hypot(wx - px, wy - py)
                    d[i] = sum; px = wx; py = wy
                }
                for (i in 0 until count) {
                    val k = if (rev) count - 1 - i else i
                    add(World.x(g.pointLonE6(u, k) / 1e6), World.y(g.pointLatE6(u, k) / 1e6), at + if (sum > 0) d[i] / sum * len else 0.0)
                }
                at += len
                if (at >= metres || us.size >= 200) break
                val next = next(g, u, rev, onRoute)
                if (next < 0) break
                val nu = g.edgeUseg(next); val nr = g.edgeReversed(next)
                if (us.indices.any { us[it] == nu && rs[it] == nr }) break // round in a circle
                u = nu; rev = nr
            }
            if (n < 2) add(xs[0], ys[0] - 1, ms[0] + 0.5)
            return RoadPath(us.toIntArray(), rs.toBooleanArray(), ss.toDoubleArray(), xs.copyOf(n), ys.copyOf(n), ms.copyOf(n))
        }

        /** The edge the car most likely takes at the end of a road, or -1. */
        private fun next(g: RoutingGraph, u: Int, rev: Boolean, onRoute: (Int) -> Boolean): Int {
            val node = if (rev) g.from(u) else g.to(u)
            val n = g.pointCount(u)
            val a = if (rev) 1 else n - 2; val b = if (rev) 0 else n - 1
            val arriving = bearingE6(g.pointLatE6(u, a), g.pointLonE6(u, a), g.pointLatE6(u, b), g.pointLonE6(u, b))
            var best = -1
            var bestCost = Float.MAX_VALUE
            var names: RoadName? = null
            for (e in g.firstEdge(node) until g.endEdge(node)) {
                val v = g.edgeUseg(e)
                if (v == u) continue
                val r = g.edgeReversed(e)
                val c = g.pointCount(v)
                val p = if (r) c - 1 else 0; val q = if (r) c - 2 else 1
                val turn = angleDiff(bearingE6(g.pointLatE6(v, p), g.pointLonE6(v, p), g.pointLatE6(v, q), g.pointLonE6(v, q)), arriving)
                if (onRoute(v)) return e
                if (turn > 100f) continue
                var cost = turn
                // The main road goes on; slip roads and side streets are left aside.
                cost += (g.roadClass(v) - g.roadClass(u)).coerceIn(0, 8) * 6f
                if (g.isLink(v) && !g.isLink(u)) cost += 25f
                val here = names ?: g.names(u).also { names = it }
                if (!here.isEmpty && g.names(v) == here) cost -= 25f
                if (cost < bestCost) { bestCost = cost; best = e }
            }
            return best
        }

        private fun bearingE6(lat1: Int, lon1: Int, lat2: Int, lon2: Int): Float {
            val dy = (lat2 - lat1).toDouble()
            val dx = (lon2 - lon1) * cos(Math.toRadians(lat1 / 1e6))
            return ((Math.toDegrees(atan2(dx, dy)) + 360) % 360).toFloat()
        }
    }
}

/**
 * Where the car is between two GPS fixes. Each fix is put on the road it fits best (near, in the
 * driving direction, connected to the road before); from there the car moves on along that road
 * at its own speed, round bends too, and a new fix is blended in instead of jumping to it.
 */
class CarTracker {
    /** The road the last fixes agree on. */
    class Match(val useg: Int, val reversed: Boolean, val alongM: Double, val offsetM: Double, val fixes: Int)

    private class Track(
        val at: Long, val speed: Double, val path: RoadPath?, val lead: Double,
        val x: Double, val y: Double, val course: Float, val unit: Double,
        val offX: Double, val offY: Double, val offCourse: Float, val routeM: Double,
    )

    @Volatile private var track: Track? = null
    @Volatile var match: Match? = null; private set
    @Volatile var path: RoadPath? = null; private set
    /** The car's own speed (m/s) when it is known more often than the GPS tells it; carries on through tunnels. */
    @Volatile var carSpeed: () -> Double? = { null }

    private var pendingUseg = -1
    private var pendingCount = 0
    private var course = Float.NaN
    private var lastX = Double.NaN
    private var lastY = 0.0

    fun reset() { track = null; match = null; path = null; pendingUseg = -1; course = Float.NaN; lastX = Double.NaN }

    /** A fix at [now] (uptime ms). [gpsCourse] is NaN when unknown. [onRoute] tells the roads of the route. */
    fun onFix(
        now: Long, lat: Double, lon: Double, speed: Double, gpsCourse: Float, accuracy: Float,
        graph: RoutingGraph?, onRoute: (Int) -> Boolean = { false }, routeM: Double = -1.0,
    ) {
        val x = World.x(lon); val y = World.y(lat)
        val unit = World.perMetre(lat)
        // Direction: the receiver's own (from Doppler) when moving, otherwise from the way travelled.
        if (speed > 1.5 && !gpsCourse.isNaN()) { course = gpsCourse; lastX = x; lastY = y }
        else if (lastX.isNaN()) { lastX = x; lastY = y }
        else if (hypot(x - lastX, y - lastY) > max(12.0, accuracy.toDouble()) * unit) {
            course = ((Math.toDegrees(atan2(x - lastX, -(y - lastY))) + 360) % 360).toFloat(); lastX = x; lastY = y
        }
        val shown = pose(now)

        // Standing still: the fixes wander, the car does not.
        if (speed < 0.5 && shown != null && hypot(shown.x - x, shown.y - y) < max(25.0, accuracy * 1.5) * unit) {
            val t = track!!
            track = Track(now, 0.0, null, 0.0, shown.x, shown.y, shown.course, unit, 0.0, 0.0, 0f, t.routeM)
            return
        }

        val m = graph?.let { choose(it, lat, lon, speed, accuracy, onRoute) }
        match = m
        val p = if (m != null) RoadPath.follow(graph, m.useg, m.reversed, m.alongM, max(900.0, speed * 30), onRoute) else null
        path = p
        // A fix is a little old when it arrives.
        val lead = speed * LAG_S
        val at = DoubleArray(2)
        if (p != null) p.point(lead, at) else {
            at[0] = x; at[1] = y
            if (!course.isNaN()) { val r = Math.toRadians(course.toDouble()); at[0] += sin(r) * lead * unit; at[1] -= cos(r) * lead * unit }
        }
        val dir = if (p != null) heading(p, lead) else if (course.isNaN()) shown?.course ?: 0f else course
        var ox = 0.0; var oy = 0.0; var oc = 0f
        if (shown != null && hypot(shown.x - at[0], shown.y - at[1]) < 150 * unit) {
            ox = shown.x - at[0]; oy = shown.y - at[1]
            oc = MapRenderer.angle(dir, shown.course)
        }
        track = Track(now, speed, p, lead, at[0], at[1], dir, unit, ox, oy, oc, routeM)
    }

    /** Position and direction for the map at [now] (uptime ms). Safe from any thread. */
    fun pose(now: Long): CarPose? {
        val t = track ?: return null
        val dt = max(0.0, (now - t.at) / 1000.0)
        val own = if (t.speed > 0) carSpeed() else null
        // Without news the car goes on for a moment; with its own speed also through a tunnel.
        val moved = if (own != null && t.path != null && dt > FIX_S) t.speed * FIX_S + own * (min(dt, TUNNEL_S) - FIX_S) else t.speed * min(dt, 2 * FIX_S)
        val k = exp(-dt / BLEND_S)
        var x: Double; var y: Double; var c: Float
        if (t.path != null) {
            val at = DoubleArray(2)
            val s = min(t.lead + moved, t.path.endM)
            t.path.point(s, at)
            x = at[0]; y = at[1]; c = heading(t.path, s)
        } else {
            val r = Math.toRadians(t.course.toDouble())
            x = t.x + sin(r) * moved * t.unit; y = t.y - cos(r) * moved * t.unit; c = t.course
        }
        x += t.offX * k; y += t.offY * k
        c = (c + (t.offCourse * k).toFloat() + 360f) % 360f
        return CarPose(x, y, c, if (dt < 2 * FIX_S || own != null) t.speed else 0.0, if (t.routeM >= 0) t.routeM + t.lead + moved else -1.0)
    }

    private fun heading(p: RoadPath, s: Double): Float {
        val a = DoubleArray(2); val b = DoubleArray(2)
        p.point(max(s - 4, p.m[0]), a); p.point(max(s + 6, p.m[0] + 1), b)
        return ((Math.toDegrees(atan2(b[0] - a[0], -(b[1] - a[1]))) + 360) % 360).toFloat()
    }

    private fun choose(g: RoutingGraph, lat: Double, lon: Double, speed: Double, accuracy: Float, onRoute: (Int) -> Boolean): Match? {
        val reach = (accuracy * 1.5).coerceIn(30.0, 60.0)
        val before = match
        val road = path
        var best: Snap? = null; var bestCost = Double.MAX_VALUE; var bestRev = false
        var same: Snap? = null; var sameCost = Double.MAX_VALUE; var sameRev = false
        for (s in g.candidates(lat, lon, reach)) {
            val u = s.useg
            for (rev in BOTH) {
                if (rev && !g.backwardAllowed(u) || !rev && !g.forwardAllowed(u)) continue
                val dir = if (rev) (s.bearing + 180f) % 360f else s.bearing
                var cost = s.distanceM
                if (!course.isNaN()) {
                    val a = angleDiff(dir, course)
                    if (speed > 3 && a > 100) continue
                    cost += if (speed > 3) max(0f, a - 20f) * 0.6 else a * 0.1
                }
                if (g.roadClass(u) >= 13) cost += 6
                if (onRoute(u)) cost -= 8
                // The road the car was on, or the one it leads to, before one that only lies near.
                val connected = road != null && road.usegs.indices.any { road.usegs[it] == u && road.reversed[it] == rev && road.startM[it] < max(60.0, speed * 4) }
                if (connected) {
                    cost -= 10
                    if (cost < sameCost) { sameCost = cost; same = s; sameRev = rev }
                }
                if (cost < bestCost) { bestCost = cost; best = s; bestRev = rev }
            }
        }
        val b = best ?: run { pendingUseg = -1; return null }
        val c = same
        // Another road, not connected to this one: only when two fixes in a row say so.
        if (c != null && c !== b && c.useg != b.useg) {
            if (pendingUseg == b.useg) pendingCount++ else { pendingUseg = b.useg; pendingCount = 1 }
            if (pendingCount < 2 && sameCost - bestCost < 25) return Match(c.useg, sameRev, c.alongM, c.distanceM, (before?.fixes ?: 0) + 1)
        }
        pendingUseg = -1
        val connected = c != null && c.useg == b.useg
        return Match(b.useg, bestRev, b.alongM, b.distanceM, if (connected) (before?.fixes ?: 0) + 1 else 1)
    }

    private companion object {
        val BOTH = booleanArrayOf(false, true)
        const val LAG_S = 0.25
        const val FIX_S = 1.25
        const val TUNNEL_S = 90.0
        const val BLEND_S = 0.55
    }
}

/** A speed camera from the map data or marked by the driver. [direction]: degrees, or null. */
class SpeedCamera(val lat: Double, val lon: Double, val limit: Int, val user: Boolean, val direction: Float? = null)

/**
 * Speed cameras tied to their road. Only one that lies on the road ahead counts, measured along
 * the road: not one on the street next to it, the other carriageway or a road underneath.
 */
class CameraWatch(private val g: RoutingGraph, cameras: List<SpeedCamera>) {
    private class Placed(val id: Int, val useg: Int, val alongM: Double, val forward: Boolean, val backward: Boolean, val limit: Int, val user: Boolean)
    class Ahead(val ids: List<Int>, val distanceM: Double, val limit: Int, val user: Boolean)

    private val byRoad = HashMap<Int, MutableList<Placed>>()
    var placed = 0; private set

    init { cameras.forEachIndexed { i, c -> place(i, c) } }

    private fun place(id: Int, c: SpeedCamera) {
        val near = g.candidates(c.lat, c.lon, 45.0).map { it to it.distanceM + if (!c.user && g.roadClass(it.useg) >= 11) 15.0 else 0.0 }
        val first = near.minOfOrNull { it.second } ?: return
        placed++
        for ((s, cost) in near) {
            if (cost > first + 5) continue
            var forward = true; var backward = true
            if (c.direction != null) {
                // The map gives the way a camera looks: towards the traffic it measures. One marked
                // by the driver keeps the driving direction.
                val a = angleDiff(s.bearing, if (c.user) c.direction else (c.direction + 180f) % 360f)
                if (a in 60f..120f) continue
                forward = a < 90; backward = a > 90
            }
            byRoad.getOrPut(s.useg) { ArrayList() } += Placed(id, s.useg, s.alongM, forward, backward, c.limit, c.user)
        }
    }

    /** The next camera within [reachM] on this road. Several at one spot are one. */
    fun ahead(path: RoadPath, reachM: Double): Ahead? {
        val found = ArrayList<Pair<Double, Placed>>()
        for (i in path.usegs.indices) {
            if (path.startM[i] > reachM + SPOT_M) break
            for (p in byRoad[path.usegs[i]] ?: continue) {
                if (if (path.reversed[i]) !p.backward else !p.forward) continue
                val d = path.startM[i] + if (path.reversed[i]) g.lengthM(p.useg) - p.alongM else p.alongM
                if (d > 0 && d < reachM + SPOT_M) found += d to p
            }
        }
        val first = found.minByOrNull { it.first } ?: return null
        if (first.first > reachM) return null
        val spot = found.filter { it.first - first.first < SPOT_M }
        return Ahead(spot.map { it.second.id }.distinct(), first.first, spot.maxOf { it.second.limit }, spot.any { it.second.user })
    }

    /** The cameras on one road (tests). */
    internal fun on(useg: Int): List<Int> = byRoad[useg]?.map { it.id } ?: emptyList()

    private companion object { const val SPOT_M = 120.0 }
}

/** The speed limit warning: after a few seconds over it, and not again and again. */
class OverspeedWatch {
    private var since = 0L
    private var lastBeep = Long.MIN_VALUE / 2
    var over = false; private set

    /** Returns true when it is time to beep. */
    fun update(now: Long, speedKmh: Float, limit: Int): Boolean {
        val margin = if (over) 2f else 5f
        if (limit <= 0 || speedKmh <= limit + margin) { since = 0L; over = false; return false }
        if (since == 0L) since = now
        if (now - since < 3000) return false
        val start = !over
        over = true
        if (start && now - lastBeep > 60_000) { lastBeep = now; return true }
        return false
    }
}
