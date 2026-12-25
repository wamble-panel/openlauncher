package com.openlauncher.app.map

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** How a name or symbol is drawn, so it can be drawn once and kept. */
data class GlyphKey(val text: String, val sizePx: Int, val bold: Boolean, val icon: Int = NO_ICON) {
    companion object {
        const val NO_ICON = -1
        /** A road number on its own plate. */
        const val PLATE = -2
    }
}

/** Two bytes per pixel: how much of the letter itself, and how much of the letter with its rim. */
class GlyphImage(val width: Int, val height: Int, val pixels: ByteBuffer)

/** Draws text and symbols. Android's own text engine in the car, so Arabic is joined correctly. */
interface GlyphPainter {
    fun paint(key: GlyphKey): GlyphImage?
}

/** Which names are on the map now, where, and how far they have faded in. No graphics calls here. */
class LabelPlacer(private val ui: Float) {

    class Shown(val label: MapLabel, val key: GlyphKey, val icon: GlyphKey?, val text: Boolean) {
        var alpha = 0f
        var wanted = true
        /** Upside down on the screen: turned round, with some slack so it does not flip back and forth. */
        var flipped = false
    }

    val shown = ArrayList<Shown>()
    private val byLabel = HashMap<MapLabel, Shown>()
    var english = true

    /** Projects a world position to the screen: x, y in pixels (y down), and the distance factor (1 at the car). */
    interface Projection {
        fun project(x: Double, y: Double, out: FloatArray): Boolean
        val width: Int
        val height: Int
        /** Metres per pixel around the car. */
        val metresPerPixel: Double
        val unitsPerMetre: Double
        val bearing: Float
    }

    private val boxes = ArrayList<FloatArray>()
    private val p = FloatArray(3)
    private val q = FloatArray(3)

    private fun nameOf(l: MapLabel) = (if (english) l.english.ifEmpty { l.local } else l.local.ifEmpty { l.english }).trim()

    private fun visible(l: MapLabel, mpp: Double): Boolean = when (l.type) {
        MapLabel.PLACE -> when (l.kind) {
            0 -> true
            1 -> mpp < 150
            2, 3 -> mpp < 32
            4 -> mpp < 5
            else -> mpp < 4
        }
        MapLabel.WATER -> mpp < 200
        MapLabel.SHIELD -> mpp < 60
        MapLabel.ROAD -> when {
            l.kind >= 10 -> mpp < 20
            l.kind >= 8 -> mpp < 9
            l.kind == 7 -> mpp < 4
            else -> mpp < 2.2
        }
        else -> when (l.kind) {
            0, 17 -> mpp < 5      // fuel
            2, 7, 8 -> mpp < 3.2  // hospital, airport, station
            1, 3, 6, 10 -> mpp < 1.7
            else -> mpp < 1.15
        }
    }

    private fun keyOf(l: MapLabel, name: String): GlyphKey = when (l.type) {
        MapLabel.PLACE -> GlyphKey(name, px(intArrayOf(30, 25, 20, 20, 17, 16)[l.kind.coerceIn(0, 5)]), l.kind <= 1)
        MapLabel.ROAD -> GlyphKey(name, px(if (l.kind >= 9) 20 else if (l.kind >= 7) 18 else 16), l.kind >= 9)
        MapLabel.SHIELD -> GlyphKey(name, px(15), true, GlyphKey.PLATE)
        MapLabel.WATER -> GlyphKey(name, px(18), false)
        else -> GlyphKey(name, px(15), false)
    }

    private fun px(size: Int) = (size * ui + 0.5f).toInt()

    /** Rough width before the text has been drawn: enough to plan with. */
    private fun widthOf(k: GlyphKey, size: (GlyphKey) -> IntArray?): Float = size(k)?.get(0)?.toFloat() ?: (k.text.length * k.sizePx * 0.56f)

    /**
     * Chooses the names anew (a few times a second). Names already on the map are taken first,
     * so nothing flickers; then big places before small ones. [size] knows drawn texts.
     */
    fun choose(candidates: List<MapLabel>, view: Projection, blocked: List<FloatArray>, size: (GlyphKey) -> IntArray?) {
        boxes.clear()
        boxes += blocked
        for (s in shown) s.wanted = false
        val mpp = view.metresPerPixel
        val used = HashMap<String, FloatArray>()
        val list = ArrayList<Pair<Float, MapLabel>>()
        for (l in candidates) {
            if (!visible(l, mpp)) continue
            if (!view.project(l.x, l.y, p)) continue
            if (p[0] < -40 || p[1] < -40 || p[0] > view.width + 40 || p[1] > view.height + 40) continue
            // Far up the tilted map only important names; the rest would be a carpet of letters.
            val far = p[2]
            if (far < 0.42f && l.rank > 90) continue
            if (far < 0.6f && l.rank > 160) continue
            val keep = byLabel[l]?.let { it.alpha > 0.05f } == true
            list += (l.rank - (if (keep) 25 else 0) + (1 - far) * 30) to l
        }
        list.sortBy { it.first }
        var count = 0
        for ((_, l) in list) {
            if (count >= MAX) break
            val name = nameOf(l)
            val isPoi = l.type == MapLabel.POI
            if (name.isEmpty() && !isPoi) continue
            val key = keyOf(l, name)
            view.project(l.x, l.y, p)
            val w = if (name.isEmpty()) 0f else widthOf(key, size)
            val h = key.sizePx * 1.3f
            // The same street name again only well away from the first one.
            if (l.type != MapLabel.POI && name.isNotEmpty()) {
                val other = used[name]
                if (other != null && hypot(other[0] - p[0], other[1] - p[1]) < (if (l.type == MapLabel.SHIELD) 420 else 380) * ui) continue
            }
            var text = name.isNotEmpty()
            val icon = if (isPoi) GlyphKey("", px(if (l.kind == 0 || l.kind == 17) 30 else 25), false, l.kind) else null
            if (l.type == MapLabel.ROAD) {
                // The text must fit on the straight part of the street as it looks on the screen.
                val a = screenAngle(l, view) ?: continue
                val lengthPx = l.straight / view.unitsPerMetre / mpp * a[1]
                if (w > lengthPx * 0.92f) continue
                val c = abs(cos(a[0])); val s = abs(sin(a[0]))
                // Covered by small boxes along the text, so a slanted name does not block a whole square.
                val parts = max(1, (w / (h * 1.6f)).toInt())
                val own = ArrayList<FloatArray>(parts)
                var free = true
                for (i in 0 until parts) {
                    val t = ((i + 0.5f) / parts - 0.5f) * w
                    val hw = (w / parts * c + h * s) / 2; val hh = (w / parts * s + h * c) / 2
                    val cx = p[0] + t * cos(a[0]); val cy = p[1] + t * sin(a[0])
                    val b = floatArrayOf(cx - hw, cy - hh, cx + hw, cy + hh)
                    if (hits(b)) { free = false; break }
                    own += b
                }
                if (!free) continue
                boxes += own
            } else if (isPoi) {
                val r = icon!!.sizePx * 0.62f
                val disc = floatArrayOf(p[0] - r, p[1] - r, p[0] + r, p[1] + r)
                if (hits(disc)) continue
                val under = floatArrayOf(p[0] - w / 2, p[1] + r, p[0] + w / 2, p[1] + r + h)
                boxes += disc
                if (text && !hits(under)) boxes += under else text = false
            } else {
                val b = floatArrayOf(p[0] - w / 2 - 5, p[1] - h / 2 - 3, p[0] + w / 2 + 5, p[1] + h / 2 + 3)
                if (hits(b)) continue
                boxes += b
            }
            if (name.isNotEmpty()) used[name] = floatArrayOf(p[0], p[1])
            val old = byLabel[l]
            if (old != null && old.key == key && old.text == text) old.wanted = true
            else {
                val s = Shown(l, key, icon, text)
                if (old != null) { s.alpha = old.alpha; shown.remove(old) }
                byLabel[l] = s
                shown += s
            }
            count++
        }
    }

    private fun hits(b: FloatArray): Boolean {
        for (o in boxes) if (b[0] < o[2] && b[2] > o[0] && b[1] < o[3] && b[3] > o[1]) return true
        return false
    }

    private val angle = FloatArray(2)

    /** Direction of a street on the screen (radians, y down) and how much the tilt shortens it. */
    private fun screenAngle(l: MapLabel, view: Projection): FloatArray? {
        val d = 20.0 * view.unitsPerMetre
        val r = Math.toRadians(l.angle.toDouble())
        val dx = cos(r) * d; val dy = sin(r) * d
        if (!view.project(l.x - dx, l.y - dy, q)) return null
        val x0 = q[0]; val y0 = q[1]
        if (!view.project(l.x + dx, l.y + dy, q)) return null
        val vx = q[0] - x0; val vy = q[1] - y0
        angle[0] = kotlin.math.atan2(vy, vx)
        angle[1] = (hypot(vx, vy) / (40.0 / view.metresPerPixel)).toFloat()
        return angle
    }

    /** Moves the fading on by [dt] seconds. Returns true while something is still fading. */
    fun fade(dt: Float): Boolean {
        var busy = false
        val it = shown.iterator()
        while (it.hasNext()) {
            val s = it.next()
            val to = if (s.wanted) 1f else 0f
            if (s.alpha != to) {
                s.alpha = if (to > s.alpha) min(1f, s.alpha + dt * 5f) else max(0f, s.alpha - dt * 6f)
                busy = true
            }
            if (s.alpha <= 0f && !s.wanted) { it.remove(); if (byLabel[s.label] === s) byLabel.remove(s.label) }
        }
        return busy
    }

    fun clear() { shown.clear(); byLabel.clear() }

    /**
     * Writes the picture corners of a shown name: four corners x, y clockwise from the top left
     * of the image, for an image of [w] x [h] pixels. [icon] = the symbol itself, not its name.
     */
    fun corners(s: Shown, icon: Boolean, w: Int, h: Int, view: Projection, out: FloatArray): Boolean {
        val l = s.label
        if (!view.project(l.x, l.y, p)) return false
        var cx = p[0]; var cy = p[1]
        var c = 1f; var sn = 0f
        if (l.type == MapLabel.ROAD) {
            val a = screenAngle(l, view) ?: return false
            var r = a[0]
            c = cos(r)
            if (s.flipped) { if (c > 0.12f) s.flipped = false } else if (c < -0.12f) s.flipped = true
            if (s.flipped) r += Math.PI.toFloat()
            c = cos(r); sn = sin(r)
        } else {
            if (l.type == MapLabel.POI && !icon) cy += (s.icon?.sizePx ?: 0) * 0.62f + h / 2f - 2
            // Upright text on whole pixels stays sharp.
            cx = Math.round(cx - w / 2f) + w / 2f; cy = Math.round(cy - h / 2f) + h / 2f
        }
        val x = w / 2f; val y = h / 2f
        out[0] = cx - x * c + y * sn; out[1] = cy - x * sn - y * c
        out[2] = cx + x * c + y * sn; out[3] = cy + x * sn - y * c
        out[4] = cx + x * c - y * sn; out[5] = cy + x * sn + y * c
        out[6] = cx - x * c - y * sn; out[7] = cy - x * sn + y * c
        return true
    }

    private companion object { const val MAX = 46 }
}

/** Where each drawn text lies in the one big picture on the graphics chip. */
class GlyphAtlas(val width: Int, val height: Int) {
    class Spot(val x: Int, val y: Int, val w: Int, val h: Int)
    private val spots = HashMap<GlyphKey, Spot>()
    private var x = 1
    private var y = 1
    private var row = 0

    operator fun get(k: GlyphKey): Spot? = spots[k]

    /** Room for a new image, or null when full (then [clear] and start again). */
    fun place(k: GlyphKey, w: Int, h: Int): Spot? {
        if (w + 2 > width) return null
        if (x + w + 1 > width) { x = 1; y += row + 1; row = 0 }
        if (y + h + 1 > height) return null
        return Spot(x, y, w, h).also { spots[k] = it; x += w + 1; row = max(row, h) }
    }

    fun clear() { spots.clear(); x = 1; y = 1; row = 0 }
}

internal fun directBytes(n: Int): ByteBuffer = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder())
