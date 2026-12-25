package com.openlauncher.app.map

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/** What the map should show. Written by the screen, read by the drawing thread. */
class MapScene {
    /** Where the car is and which way it points, for a moment in time (uptime ms). */
    @Volatile var car: ((Long) -> CarPose?)? = null
    @Volatile var following = true
    @Volatile var northUp = false
    @Volatile var tilted = true
    /** Metres from the top to the bottom of the screen, around the car. */
    @Volatile var spanMeters = 700.0
    @Volatile var night = true
    @Volatile var english = true
    @Volatile var route: Route? = null
    @Volatile var destination: DoubleArray? = null
    /** Straight line shown while there is no road route: lat, lon, lat, lon. */
    @Volatile var direct: DoubleArray? = null
    /** Cameras and bumps: lat, lon and [PIN_CAMERA], [PIN_BUMP] or [PIN_POTHOLE]. */
    @Volatile var pins: List<Triple<Double, Double, Int>> = emptyList()
    /** The car is drawn this far from the middle: -1 left/bottom … 1 right/top. */
    @Volatile var anchorX = 0f
    @Volatile var anchorY = -0.45f
    /** Parts of the screen under panels, in pixels: no names there. */
    @Volatile var covered: List<FloatArray> = emptyList()

    companion object {
        const val PIN_CAMERA = 100
        const val PIN_BUMP = 101
        const val PIN_POTHOLE = 102
        const val PIN_DESTINATION = 103
    }
}

/** Position in world units, heading in degrees, speed in m/s; [routeM] = metres driven of the route, or -1. */
class CarPose(val x: Double, val y: Double, val course: Float, val speed: Double, val routeM: Double)

/**
 * Draws the map with OpenGL ES 2. Works for a slow chip: tiles arrive ready to draw, all roads
 * of a tile are one call (their colours and widths are looked up on the graphics chip), and the
 * processor only moves the camera and the names.
 */
class MapRenderer(private val painter: GlyphPainter, private val log: (String) -> Unit = {}) : LabelPlacer.Projection {
    val scene = MapScene()
    @Volatile private var tiles: MapTiles? = null
    /** Asks for another frame. */
    var requestFrame: () -> Unit = {}

    // ── Setup ────────────────────────────────────────────────────────────────

    override var width = 1; private set
    override var height = 1; private set
    private var ui = 1f
    private val loader = Executors.newFixedThreadPool(2) { r -> Thread(r, "map-tiles").apply { priority = Thread.MIN_PRIORITY + 1 } }

    fun close() { loader.shutdownNow() }

    fun setTiles(t: MapTiles?) {
        tiles = t
        dropTiles = true
        requestFrame()
    }
    @Volatile private var dropTiles = false

    private class Program(vs: String, fs: String, val log: (String) -> Unit) {
        val id: Int = GLES20.glCreateProgram()
        private val uniforms = HashMap<String, Int>()
        init {
            val ok = IntArray(1)
            for ((type, src) in listOf(GLES20.GL_VERTEX_SHADER to vs, GLES20.GL_FRAGMENT_SHADER to fs)) {
                val s = GLES20.glCreateShader(type)
                GLES20.glShaderSource(s, src)
                GLES20.glCompileShader(s)
                GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
                if (ok[0] == 0) log("Map: shader failed: " + GLES20.glGetShaderInfoLog(s))
                GLES20.glAttachShader(id, s)
            }
            // The same places in every program, so the arrays need setting up only once.
            GLES20.glBindAttribLocation(id, 0, "a_pos")
            GLES20.glBindAttribLocation(id, 1, "a_a")
            GLES20.glBindAttribLocation(id, 2, "a_b")
            GLES20.glBindAttribLocation(id, 3, "a_c")
            GLES20.glLinkProgram(id)
            GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) log("Map: program failed: " + GLES20.glGetProgramInfoLog(id))
        }
        fun u(name: String): Int = uniforms.getOrPut(name) { GLES20.glGetUniformLocation(id, name) }
        fun use() = GLES20.glUseProgram(id)
    }

    private lateinit var areaProgram: Program
    private lateinit var lineProgram: Program
    private lateinit var buildingProgram: Program
    private lateinit var routeProgram: Program
    private lateinit var shapeProgram: Program
    private lateinit var textProgram: Program

    private class GpuTile(val key: Int, val data: TileData) {
        val buffers = IntArray(6)
        var usedAt = 0L
        val lineEnds = data.lineEnds
        val areaCount = data.areaCount
        val buildingEnds = data.buildingEnds
        val labels = data.labels
        val bytes = data.bytes
    }

    private val gpu = HashMap<Int, GpuTile>()
    private val ready = ConcurrentLinkedQueue<Pair<Int, TileData?>>()
    private val waiting = ConcurrentHashMap.newKeySet<Int>()
    private val empty = HashSet<Int>()
    private var atlasTexture = 0
    private var routeBuffer = 0
    private var dynamicBuffer = 0
    private var frame = 0L

    fun onSurfaceCreated() {
        areaProgram = Program(AREA_VS, COLOR_FS, log)
        lineProgram = Program(LINE_VS, COLOR_FS, log)
        buildingProgram = Program(BUILDING_VS, COLOR_FS, log)
        routeProgram = Program(ROUTE_VS, ROUTE_FS, log)
        shapeProgram = Program(SHAPE_VS, SHAPE_FS, log)
        textProgram = Program(TEXT_VS, TEXT_FS, log)
        gpu.clear(); waiting.clear(); empty.clear(); ready.clear()
        val ids = IntArray(2)
        GLES20.glGenBuffers(2, ids, 0)
        routeBuffer = ids[0]; dynamicBuffer = ids[1]
        routeCount = 0; routeBuilt = null; routeOrigin = null
        GLES20.glGenTextures(1, ids, 0)
        atlasTexture = ids[0]
        atlas.clear()
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, atlasTexture)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA, atlas.width, atlas.height, 0, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glDisable(GLES20.GL_DITHER)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    fun onSurfaceChanged(w: Int, h: Int) {
        width = max(1, w); height = max(1, h)
        // Everything on the map was sized for a 720 pixel high screen.
        ui = (height / 720f).coerceIn(0.75f, 2.5f)
        placer = LabelPlacer(ui)
        GLES20.glViewport(0, 0, width, height)
    }

    // ── Camera ───────────────────────────────────────────────────────────────

    private var camX = Double.NaN
    private var camY = 0.0
    private var camBearing = 0f
    private var camSpan = 700.0
    private var camPitch = 0.0
    private var ax = 0f
    private var ay = 0f
    private var lastFrame = 0L
    override var unitsPerMetre = 2.0; private set
    override val metresPerPixel: Double get() = camSpan / height
    override val bearing: Float get() = camBearing
    private val view = DoubleArray(16)

    @Volatile private var panX = 0f
    @Volatile private var panY = 0f
    fun pan(dx: Float, dy: Float) { synchronized(this) { panX += dx; panY += dy } }

    /** Where the map is looking, for picking a place by hand: lat, lon. */
    @Volatile var centre: DoubleArray = doubleArrayOf(0.0, 0.0); private set

    /** Shows this place until the car's position is known. */
    fun startAt(lat: Double, lon: Double) { start = doubleArrayOf(World.x(lon), World.y(lat)) }
    @Volatile private var start: DoubleArray? = null

    /** World to clip space around the camera (row vectors in double: x' = m0 x + m4 y + m8 z + m12). */
    private fun updateView() {
        val s = 1.0 / (metresPerPixel * unitsPerMetre) // pixels per unit at the car
        val b = Math.toRadians(camBearing.toDouble())
        val p = Math.toRadians(camPitch)
        val cb = cos(b); val sb = sin(b); val cp = cos(p); val sp = sin(p)
        val d = 1.5 * height
        // Screen axes: right, up (on the ground: forward) and towards the eye.
        // ground: east = +x, north = -y. right = east*cb - north*sb ... for heading b.
        val rx = cb * s; val ry = sb * s                 // right  = x*cb + y*sb
        val fx = sb * s; val fy = -cb * s                // forward = x*sb - y*cb
        // eye space: X = right, Y = forward*cp + up*sp, Z = -(d + forward*sp - up*cp)
        val f = 3.0 // 2 * 1.5: focal length over half the height
        val aspect = width.toDouble() / height
        val near = d * 0.12; val far = d * 14
        val a = -(far + near) / (far - near); val c = -2 * far * near / (far - near)
        // clip x = f/aspect * X + ax*w, w = -Z
        fun put(col: Int, X: Double, Y: Double, Z: Double, one: Double) {
            val z = Z - d * one
            val w = -z
            view[col * 4] = f / aspect * X + ax * w
            view[col * 4 + 1] = f * Y + ay * w
            view[col * 4 + 2] = a * z + c * one
            view[col * 4 + 3] = w
        }
        put(0, rx, fx * cp, -fx * sp, 0.0)
        put(1, ry, fy * cp, -fy * sp, 0.0)
        // z is in pixels already (heights are scaled where they are used)
        put(2, 0.0, sp, cp, 0.0)
        put(3, 0.0, 0.0, 0.0, 1.0)
    }

    override fun project(x: Double, y: Double, out: FloatArray): Boolean {
        val dx = x - camX; val dy = y - camY
        val w = view[3] * dx + view[7] * dy + view[15]
        if (w <= view[15] * 0.15) return false
        out[0] = ((view[0] * dx + view[4] * dy + view[12]) / w * 0.5 + 0.5).toFloat() * width
        out[1] = (0.5 - (view[1] * dx + view[5] * dy + view[13]) / w * 0.5).toFloat() * height
        out[2] = (view[15] / w).toFloat()
        return true
    }

    /** Where a point on the screen lies on the ground, in world units from the camera; null above the horizon. */
    private fun ground(sx: Double, sy: Double): DoubleArray? {
        // Solve (row0 - sx*row3) . (dx,dy,1) = 0 and the same for y.
        val a0 = view[0] - sx * view[3]; val b0 = view[4] - sx * view[7]; val c0 = view[12] - sx * view[15]
        val a1 = view[1] - sy * view[3]; val b1 = view[5] - sy * view[7]; val c1 = view[13] - sy * view[15]
        val det = a0 * b1 - a1 * b0
        if (abs(det) < 1e-18) return null
        val dx = (-c0 * b1 + c1 * b0) / det
        val dy = (-a0 * c1 + a1 * c0) / det
        if (view[3] * dx + view[7] * dy + view[15] <= 0) return null
        return doubleArrayOf(dx, dy)
    }

    /** The place under a point of the screen: lat, lon (drawing thread only). */
    fun placeAt(x: Float, y: Float): DoubleArray? {
        if (camX.isNaN()) return null
        val g = ground(x * 2.0 / width - 1, 1 - y * 2.0 / height) ?: return null
        return doubleArrayOf(World.lat(camY + g[1]), World.lon(camX + g[0]))
    }

    private val mvp = FloatArray(16)
    /** Matrix for coordinates in steps of [scale] world units from ([ox], [oy]). */
    private fun matrix(ox: Double, oy: Double, scale: Double): FloatArray {
        val dx = ox - camX; val dy = oy - camY
        for (i in 0..3) {
            mvp[i] = (view[i] * scale).toFloat()
            mvp[4 + i] = (view[4 + i] * scale).toFloat()
            mvp[8 + i] = view[8 + i].toFloat()
            mvp[12 + i] = (view[i] * dx + view[4 + i] * dy + view[12 + i]).toFloat()
        }
        return mvp
    }

    // ── A frame ──────────────────────────────────────────────────────────────

    private var pose: CarPose? = null
    private var style = MapStyle.NIGHT

    /** Draws at [now] (uptime ms). Returns true while anything is still moving. */
    fun draw(now: Long): Boolean {
        frame++
        val dt = if (lastFrame == 0L) 0.016 else ((now - lastFrame) / 1000.0).coerceIn(0.0, 0.1)
        lastFrame = now
        val s = scene
        if (dropTiles) { dropTiles = false; freeTiles(); placer.clear() }
        style = if (s.night) MapStyle.NIGHT else MapStyle.DAY
        val bg = rgb(style.background)
        GLES20.glClearColor(bg[0], bg[1], bg[2], 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        val car = s.car?.invoke(now)
        pose = car
        val first = camX.isNaN()
        if (first) {
            val at = car?.let { doubleArrayOf(it.x, it.y) } ?: start ?: return false
            camX = at[0]; camY = at[1]
        }
        unitsPerMetre = World.perMetre(World.lat(camY))
        var moving = moveCamera(car, dt, first)
        updateView()
        centre = doubleArrayOf(World.lat(camY), World.lon(camX))

        val t = tiles
        if (t != null) {
            moving = upload() || moving
            collect(t)
            if (waiting.isNotEmpty()) moving = true
            drawAreas(); drawLines()
        }
        if (t != null) drawBuildings()
        drawRoute(car) // over the houses: it must never be hidden
        drawPins()
        drawCar(car)
        if (t != null || s.pins.isNotEmpty()) moving = drawNames(now, dt.toFloat()) || moving
        return moving || (car != null && car.speed > 0.3)
    }

    private fun moveCamera(car: CarPose?, dt: Double, first: Boolean): Boolean {
        val s = scene
        fun ease(tau: Double) = if (first) 1.0 else 1.0 - exp(-dt / tau)
        var busy = false
        val wantSpan = s.spanMeters
        val before = camSpan
        camSpan *= Math.pow(wantSpan / camSpan, ease(0.28))
        if (abs(camSpan / wantSpan - 1) > 0.002) busy = true else camSpan = wantSpan
        // Flat when looking at a whole city, tilted for driving.
        val tilt = if (!s.tilted || s.northUp) 0.0 else 50.0 * (1.0 - ((camSpan - 1500.0) / 4500.0).coerceIn(0.0, 1.0))
        camPitch += (tilt - camPitch) * ease(0.3)
        if (abs(tilt - camPitch) > 0.05) busy = true else camPitch = tilt
        val wantAy = if (s.northUp || !s.following) 0f else s.anchorY
        val wantAx = if (s.following) s.anchorX else 0f
        ay += (wantAy - ay) * ease(0.3).toFloat(); ax += (wantAx - ax) * ease(0.3).toFloat()
        if (abs(wantAy - ay) > 0.002f || abs(wantAx - ax) > 0.002f) busy = true else { ay = wantAy; ax = wantAx }

        val px: Float; val py: Float
        synchronized(this) { px = panX; py = panY; panX = 0f; panY = 0f }
        if (s.following && car != null) {
            // Back to the car with a glide when it was somewhere else; then locked onto it.
            val far = hypot(car.x - camX, car.y - camY)
            catchUp = if (first || far > 30_000 * unitsPerMetre) 0.0 else if (wasFree) 1.0 else catchUp * exp(-dt / 0.18)
            wasFree = false
            if (catchUp < 0.002) { catchUp = 0.0; camX = car.x; camY = car.y } else {
                camX = car.x + (camX - car.x) * exp(-dt / 0.18); camY = car.y + (camY - car.y) * exp(-dt / 0.18); busy = true
            }
            val want = if (s.northUp) 0f else car.course
            val diff = angle(camBearing, want)
            camBearing = (camBearing + diff * ease(0.32).toFloat() + 360f) % 360f
            if (abs(diff) > 0.1f) busy = true
        } else {
            wasFree = true
            if (s.northUp && camBearing != 0f) {
                camBearing = (camBearing + angle(camBearing, 0f) * ease(0.3).toFloat() + 360f) % 360f
                if (abs(angle(camBearing, 0f)) < 0.1f) camBearing = 0f else busy = true
            }
            if (px != 0f || py != 0f) {
                updateView()
                // The point under the finger stays under it.
                val a = ground(0.0, ay.toDouble()); val b = ground(-2.0 * px / width, ay + 2.0 * py / height)
                if (a != null && b != null) { camX += (b[0] - a[0]).coerceIn(-LIMIT, LIMIT); camY += (b[1] - a[1]).coerceIn(-LIMIT, LIMIT) }
                busy = true
            }
        }
        return busy || before != camSpan
    }
    private var catchUp = 0.0
    private var wasFree = false

    // ── Tiles ────────────────────────────────────────────────────────────────

    private var level = 0
    private val drawList = ArrayList<GpuTile>()

    private fun collect(t: MapTiles) {
        val want = when {
            camSpan < 4200 -> 14
            camSpan < 18_000 -> 12
            camSpan < 80_000 -> 10
            else -> 7
        }
        level = t.zooms.indexOfFirst { it <= want }.coerceAtLeast(0)
        // What the screen covers on the ground.
        var x0 = Double.MAX_VALUE; var y0 = Double.MAX_VALUE; var x1 = -Double.MAX_VALUE; var y1 = -Double.MAX_VALUE
        for ((sx, sy) in CORNERS) {
            val g = ground(sx, sy) ?: continue
            x0 = min(x0, g[0]); x1 = max(x1, g[0]); y0 = min(y0, g[1]); y1 = max(y1, g[1])
        }
        drawList.clear()
        if (x0 > x1) return
        // The level above first: it fills the gaps while the fine tiles are being read.
        val missing = tilesOf(t, level, x0, y0, x1, y1, fine = true)
        if (level + 1 < t.zooms.size) {
            val fineCount = drawList.size
            tilesOf(t, level + 1, x0, y0, x1, y1, fine = false)
            if (missing) { // coarse ones go underneath
                val fine = ArrayList(drawList.subList(0, fineCount))
                val coarse = ArrayList(drawList.subList(fineCount, drawList.size))
                drawList.clear(); drawList += coarse; drawList += fine
            } else while (drawList.size > fineCount) drawList.removeAt(drawList.size - 1)
        }
        // Keep what was used lately, free the rest.
        if (gpu.size > MAX_TILES || gpu.values.sumOf { it.bytes } > MAX_BYTES) {
            for (g in gpu.values.filter { it.usedAt < frame - 2 }.sortedBy { it.usedAt }.take(max(1, gpu.size / 4))) {
                GLES20.glDeleteBuffers(6, g.buffers, 0)
                gpu.remove(g.key)
            }
        }
    }

    /** Adds the loaded tiles of a level to the draw list and asks for the others. True when some are missing. */
    private fun tilesOf(t: MapTiles, level: Int, x0: Double, y0: Double, x1: Double, y1: Double, fine: Boolean): Boolean {
        val size = 4096.0 * (1 shl (14 - t.zooms[level]))
        val cx = floor(camX / size); val cy = floor(camY / size)
        val a = floor((camX + x0) / size).toInt(); val b = floor((camX + x1) / size).toInt()
        val c = floor((camY + y0) / size).toInt(); val d = floor((camY + y1) / size).toInt()
        var missing = false
        val list = ArrayList<IntArray>()
        for (x in a..b) for (y in c..d) if (onScreen(x * size, y * size, size)) list += intArrayOf(x, y)
        // Nearest first: that is what the driver looks at.
        list.sortBy { hypot(it[0] + 0.5 - camX / size, it[1] + 0.5 - camY / size) }
        for ((i, p) in list.withIndex()) {
            if (i >= if (fine) 16 else 6) break
            val k = MapTiles.key(level, p[0], p[1])
            val g = gpu[k]
            if (g != null) { g.usedAt = frame; drawList += g; continue }
            if (k in empty) continue
            missing = true
            if (waiting.size < 6 && waiting.add(k)) {
                runCatching { loader.execute { ready += k to runCatching { t.read(k) }.getOrNull(); requestFrame() } }.onFailure { waiting.remove(k) }
            }
        }
        // The next tile in the driving direction, before it is needed.
        val p = pose
        if (fine && !missing && p != null && p.speed > 3 && waiting.isEmpty()) {
            val ahead = p.speed * 14 * unitsPerMetre + size * 0.4
            val r = Math.toRadians(p.course.toDouble())
            val k = MapTiles.key(level, floor((camX + sin(r) * ahead) / size).toInt(), floor((camY - cos(r) * ahead) / size).toInt())
            if (gpu[k] == null && k !in empty && waiting.add(k)) {
                runCatching { loader.execute { ready += k to runCatching { t.read(k) }.getOrNull() } }.onFailure { waiting.remove(k) }
            }
        }
        return missing && cx >= 0 && cy >= 0
    }

    private val clipX = DoubleArray(4)
    private val clipY = DoubleArray(4)
    private val clipW = DoubleArray(4)

    /** False when a square on the ground is wholly outside one edge of the screen. */
    private fun onScreen(x: Double, y: Double, size: Double): Boolean {
        for (i in 0..3) {
            val dx = x + (if (i and 1 == 1) size else 0.0) - camX
            val dy = y + (if (i and 2 == 2) size else 0.0) - camY
            clipX[i] = view[0] * dx + view[4] * dy + view[12]
            clipY[i] = view[1] * dx + view[5] * dy + view[13]
            clipW[i] = view[3] * dx + view[7] * dy + view[15]
        }
        return !((0..3).all { clipX[it] < -clipW[it] } || (0..3).all { clipX[it] > clipW[it] } ||
            (0..3).all { clipY[it] < -clipW[it] * 1.05 } || (0..3).all { clipY[it] > clipW[it] })
    }

    /** Hands finished tiles to the graphics chip, a little per frame so nothing stutters. */
    private fun upload(): Boolean {
        var budget = 1_500_000
        while (budget > 0) {
            val (key, data) = ready.poll() ?: return false
            waiting.remove(key)
            if (data == null) { empty += key; continue }
            if (gpu.containsKey(key)) continue
            val g = GpuTile(key, data)
            GLES20.glGenBuffers(6, g.buffers, 0)
            fun put(i: Int, target: Int, b: ByteBuffer?) {
                b ?: return
                GLES20.glBindBuffer(target, g.buffers[i])
                GLES20.glBufferData(target, b.capacity(), b, GLES20.GL_STATIC_DRAW)
                budget -= b.capacity()
            }
            put(0, GLES20.GL_ARRAY_BUFFER, data.areaVertices); put(1, GLES20.GL_ELEMENT_ARRAY_BUFFER, data.areaIndices)
            put(2, GLES20.GL_ARRAY_BUFFER, data.lineVertices); put(3, GLES20.GL_ELEMENT_ARRAY_BUFFER, data.lineIndices)
            put(4, GLES20.GL_ARRAY_BUFFER, data.buildingVertices); put(5, GLES20.GL_ELEMENT_ARRAY_BUFFER, data.buildingIndices)
            g.usedAt = frame
            gpu[key] = g
            chooseAt = 0L
        }
        return ready.isNotEmpty()
    }

    private fun freeTiles() {
        for (g in gpu.values) GLES20.glDeleteBuffers(6, g.buffers, 0)
        gpu.clear(); empty.clear()
    }

    private fun tileMatrix(g: GpuTile): FloatArray {
        val scale = tileScale(g)
        return matrix(((g.key ushr 14) and 0x3FFF) * 4096.0 * scale, (g.key and 0x3FFF) * 4096.0 * scale, scale)
    }
    private fun tileScale(g: GpuTile): Double = (1 shl (14 - (tiles?.zooms?.getOrNull(g.key ushr 28) ?: 14))).toDouble()

    // ── Drawing ──────────────────────────────────────────────────────────────

    private fun attributes(second: Int, third: Boolean) {
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_SHORT, false, 8, 0)
        GLES20.glEnableVertexAttribArray(1)
        when (second) {
            0 -> GLES20.glVertexAttribPointer(1, 2, GLES20.GL_UNSIGNED_BYTE, false, 8, 4)
            else -> GLES20.glVertexAttribPointer(1, 2, GLES20.GL_BYTE, false, 8, 4)
        }
        if (third) {
            GLES20.glEnableVertexAttribArray(2)
            GLES20.glVertexAttribPointer(2, 1, GLES20.GL_UNSIGNED_BYTE, false, 8, 6)
        } else GLES20.glDisableVertexAttribArray(2)
        GLES20.glDisableVertexAttribArray(3)
    }

    private fun haze(p: Program) {
        val h = rgb(style.haze)
        GLES20.glUniform4f(p.u("u_haze"), h[0], h[1], h[2], (view[15] * 1.9).toFloat())
    }

    private fun drawAreas() {
        areaProgram.use()
        haze(areaProgram)
        GLES20.glUniform4fv(areaProgram.u("u_color"), style.areas.size, palette(style.areas), 0)
        for (g in drawList) {
            if (g.areaCount == 0) continue
            GLES20.glUniformMatrix4fv(areaProgram.u("u_mvp"), 1, false, tileMatrix(g), 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, g.buffers[0])
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, g.buffers[1])
            attributes(0, false)
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, g.areaCount, GLES20.GL_UNSIGNED_SHORT, 0)
        }
    }

    private val fillWidth = FloatArray(MapStyle.Line.COUNT)
    private val edgeWidth = FloatArray(MapStyle.Line.COUNT)
    private val scaled = FloatArray(MapStyle.Line.COUNT)

    private fun drawLines() {
        val mpp = metresPerPixel
        val edge = (when { mpp < 1.2 -> 1.5; mpp < 6 -> 1.1; else -> 0.7 } * ui * mpp).toFloat()
        for (k in 0 until MapStyle.Line.COUNT) {
            fillWidth[k] = MapStyle.halfWidth(k, mpp, ui)
            edgeWidth[k] = if (style.casings[k] == 0 || fillWidth[k] == 0f) 0f else fillWidth[k] + edge
        }
        lineProgram.use()
        haze(lineProgram)
        GLES20.glUniform1f(lineProgram.u("u_focus"), view[15].toFloat())
        val fill = palette(style.lines); val casing = palette(style.casings)
        // Water lines, tunnels (fills only), roads on the ground, then bridges over them.
        linePass(0, fill, fillWidth, 1f)
        linePass(1, fill, fillWidth, 0.55f)
        linePass(2, casing, edgeWidth, 1f)
        linePass(2, fill, fillWidth, 1f)
        linePass(3, casing, edgeWidth, 1f)
        linePass(3, fill, fillWidth, 1f)
    }

    private fun linePass(group: Int, colors: FloatArray, widths: FloatArray, strength: Float) {
        GLES20.glUniform4fv(lineProgram.u("u_color"), MapStyle.Line.COUNT, colors, 0)
        val bg = rgb(style.background)
        GLES20.glUniform4f(lineProgram.u("u_fade"), bg[0], bg[1], bg[2], 1f - strength)
        for (g in drawList) {
            val from = if (group == 0) 0 else g.lineEnds[group - 1]
            val n = g.lineEnds[group] - from
            if (n <= 0) continue
            val k = (unitsPerMetre / tileScale(g)).toFloat()
            for (i in scaled.indices) scaled[i] = widths[i] * k
            GLES20.glUniform1fv(lineProgram.u("u_width"), scaled.size, scaled, 0)
            GLES20.glUniformMatrix4fv(lineProgram.u("u_mvp"), 1, false, tileMatrix(g), 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, g.buffers[2])
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, g.buffers[3])
            attributes(1, true)
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, n, GLES20.GL_UNSIGNED_SHORT, from * 2)
        }
    }

    /** Off when the chip cannot keep up with the houses as well. */
    @Volatile var buildings = true

    private fun drawBuildings() {
        if (!buildings || camSpan > 1700) return
        val tall = (1.0 - ((camSpan - 1100) / 600).coerceIn(0.0, 1.0)) * (camPitch / 50.0)
        buildingProgram.use()
        haze(buildingProgram)
        val r = rgb(style.roof); val w = rgb(style.wall)
        GLES20.glUniform4f(buildingProgram.u("u_roof"), r[0], r[1], r[2], 1f)
        GLES20.glUniform4f(buildingProgram.u("u_wall"), w[0], w[1], w[2], 1f)
        // Metres to pixels; a bit lower than real, so they do not stand in front of the road.
        GLES20.glUniform1f(buildingProgram.u("u_height"), (tall * 0.75 / metresPerPixel).toFloat())
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthFunc(GLES20.GL_LEQUAL)
        for (g in drawList) {
            if (g.buildingEnds.isEmpty()) continue
            GLES20.glUniformMatrix4fv(buildingProgram.u("u_mvp"), 1, false, tileMatrix(g), 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, g.buffers[4])
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, g.buffers[5])
            var from = 0
            for ((i, end) in g.buildingEnds.withIndex()) {
                GLES20.glEnableVertexAttribArray(0)
                GLES20.glVertexAttribPointer(0, 2, GLES20.GL_SHORT, false, 8, i * BLOCK * 8)
                GLES20.glEnableVertexAttribArray(1)
                GLES20.glVertexAttribPointer(1, 2, GLES20.GL_UNSIGNED_BYTE, false, 8, i * BLOCK * 8 + 4)
                GLES20.glDisableVertexAttribArray(2)
                GLES20.glDrawElements(GLES20.GL_TRIANGLES, end - from, GLES20.GL_UNSIGNED_SHORT, from * 2)
                from = end
            }
        }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
    }

    // ── Route ────────────────────────────────────────────────────────────────

    private var routeBuilt: Any? = null
    private var routeOrigin: DoubleArray? = null
    private var routeCount = 0

    /** Route corners as triangles: x, y (metres from the origin), edge direction, metres along the route. */
    private fun buildRoute(points: List<DoubleArray>) {
        routeCount = 0
        if (points.size < 2) return
        val o = doubleArrayOf(points[0][0], points[0][1])
        val out = FloatArray(points.size * 18 * 5)
        var n = 0
        fun v(x: Double, y: Double, nx: Double, ny: Double, m: Double) {
            out[n++] = (x - o[0]).toFloat(); out[n++] = (y - o[1]).toFloat(); out[n++] = nx.toFloat(); out[n++] = ny.toFloat(); out[n++] = m.toFloat()
        }
        var px = 0.0; var py = 0.0 // side of the piece before
        for (i in 0 until points.size - 1) {
            val a = points[i]; val b = points[i + 1]
            val len = hypot(b[0] - a[0], b[1] - a[1])
            if (len < 0.2) continue
            val nx = -(b[1] - a[1]) / len; val ny = (b[0] - a[0]) / len
            if ((px != 0.0 || py != 0.0) && px * nx + py * ny < 0.9998) {
                // A corner is rounded on both sides; the inner half lies under the line.
                var mx = px + nx; var my = py + ny
                val ml = hypot(mx, my)
                if (ml > 0.05) { mx /= ml; my /= ml } else { mx = py; my = -px }
                for (side in SIDES) {
                    v(a[0], a[1], 0.0, 0.0, a[2]); v(a[0], a[1], px * side, py * side, a[2]); v(a[0], a[1], mx * side, my * side, a[2])
                    v(a[0], a[1], 0.0, 0.0, a[2]); v(a[0], a[1], mx * side, my * side, a[2]); v(a[0], a[1], nx * side, ny * side, a[2])
                }
            }
            v(a[0], a[1], nx, ny, a[2]); v(a[0], a[1], -nx, -ny, a[2]); v(b[0], b[1], nx, ny, b[2])
            v(a[0], a[1], -nx, -ny, a[2]); v(b[0], b[1], -nx, -ny, b[2]); v(b[0], b[1], nx, ny, b[2])
            px = nx; py = ny
        }
        routeOrigin = o
        routeCount = n / 5
        val buf = directBytes(n * 4).asFloatBuffer().put(out, 0, n).apply { position(0) }
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, routeBuffer)
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, n * 4, buf, GLES20.GL_STATIC_DRAW)
    }

    private fun drawRoute(car: CarPose?) {
        val r = scene.route
        val direct = scene.direct
        val source: Any? = r ?: direct
        // A long route is prepared around the car only and again as the car moves on.
        val at = car?.routeM?.takeIf { it >= 0 } ?: 0.0
        val stale = r != null && r.lengthM > ROUTE_PART && abs(at - routePartAt) > ROUTE_PART / 4
        if (source !== routeBuilt || stale) {
            routeBuilt = source
            routePartAt = at
            val pts = ArrayList<DoubleArray>()
            if (r != null) {
                var lastX = 0.0; var lastY = 0.0
                // Seen from far away the whole route counts; close by only the part around the car.
                for (i in r.lat.indices) {
                    val near = abs(r.cumDist[i] - at) < ROUTE_PART
                    val x = World.x(r.lon[i]); val y = World.y(r.lat[i])
                    if (!near && i != 0 && i != r.lat.size - 1 && hypot(x - lastX, y - lastY) < 300 * unitsPerMetre) continue
                    pts += doubleArrayOf(x, y, r.cumDist[i]); lastX = x; lastY = y
                }
            } else if (direct != null) {
                pts += doubleArrayOf(World.x(direct[1]), World.y(direct[0]), 0.0)
                pts += doubleArrayOf(World.x(direct[3]), World.y(direct[2]), 0.0)
            }
            buildRoute(pts)
        }
        val o = routeOrigin ?: return
        if (routeCount == 0 || source == null) return
        val mpp = metresPerPixel
        routeProgram.use()
        GLES20.glUniformMatrix4fv(routeProgram.u("u_mvp"), 1, false, matrix(o[0], o[1], 1.0), 0)
        GLES20.glUniform1f(routeProgram.u("u_focus"), view[15].toFloat())
        GLES20.glUniform1f(routeProgram.u("u_done"), if (r != null) at.toFloat() else -1f)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, routeBuffer)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 20, 0)
        GLES20.glEnableVertexAttribArray(1)
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 20, 8)
        GLES20.glEnableVertexAttribArray(2)
        GLES20.glVertexAttribPointer(2, 1, GLES20.GL_FLOAT, false, 20, 16)
        GLES20.glDisableVertexAttribArray(3)
        val half = max(7.0, (if (mpp < 12) 6.0 else 4.0) * ui * mpp) * unitsPerMetre
        val rim = (if (mpp < 12) 2.2 else 1.4) * ui * mpp * unitsPerMetre
        val thin = if (r == null) 0.45 else 1.0
        fun pass(width: Double, ahead: Int, done: Int) {
            GLES20.glUniform1f(routeProgram.u("u_half"), (width * thin).toFloat())
            val a = rgb(ahead); val d = rgb(done)
            GLES20.glUniform4f(routeProgram.u("u_ahead"), a[0], a[1], a[2], 1f)
            GLES20.glUniform4f(routeProgram.u("u_past"), d[0], d[1], d[2], 1f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, routeCount)
        }
        pass(half + rim, style.routeEdge, style.routeDone)
        pass(half, style.route, style.routeDone)
    }
    private var routePartAt = 0.0

    // ── Car and pins ─────────────────────────────────────────────────────────

    private val shape = directBytes(4 * 4 * 200).asFloatBuffer()

    /**
     * Flat shapes lying on the map: x, y in pixels from ([x], [y]) in the direction of [course],
     * and how far each corner is towards the rim (for the soft round ones).
     */
    private fun shapeDraw(x: Double, y: Double, course: Float, color: Int, alpha: Float, soft: Boolean, pts: FloatArray) {
        shape.clear(); shape.put(pts); shape.flip()
        val s = metresPerPixel * unitsPerMetre * ui
        // Turned with the car and scaled from pixels to world units.
        val r = Math.toRadians(course.toDouble())
        val c = cos(r) * s; val sn = sin(r) * s
        val m = matrix(x, y, 1.0)
        val m2 = FloatArray(16)
        for (i in 0..3) {
            m2[i] = (m[i] * c + m[4 + i] * sn).toFloat()
            m2[4 + i] = (m[i] * sn - m[4 + i] * c).toFloat()
            m2[8 + i] = m[8 + i]; m2[12 + i] = m[12 + i]
        }
        shapeProgram.use()
        GLES20.glUniformMatrix4fv(shapeProgram.u("u_mvp"), 1, false, m2, 0)
        val k = rgb(color)
        GLES20.glUniform4f(shapeProgram.u("u_color"), k[0], k[1], k[2], alpha)
        GLES20.glUniform1f(shapeProgram.u("u_soft"), if (soft) 1f else 0f)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, dynamicBuffer)
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, pts.size * 4, shape, GLES20.GL_STREAM_DRAW)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, 0)
        GLES20.glEnableVertexAttribArray(1)
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 16, 8)
        GLES20.glDisableVertexAttribArray(2)
        GLES20.glDisableVertexAttribArray(3)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, pts.size / 4)
    }

    private fun disc(r: Float): FloatArray = floatArrayOf(
        -r, -r, -1f, -1f, r, -r, 1f, -1f, r, r, 1f, 1f,
        -r, -r, -1f, -1f, r, r, 1f, 1f, -r, r, -1f, 1f,
    )

    private fun arrow(k: Float): FloatArray {
        fun p(x: Float, y: Float) = floatArrayOf(x * k, y * k * (1f + (camPitch / 50.0).toFloat() * 0.45f), 0f, 0f)
        val tip = p(0f, 27f); val l = p(-19f, -20f); val r = p(19f, -20f); val m = p(0f, -11f)
        return tip + r + m + tip + m + l
    }

    private fun drawCar(car: CarPose?) {
        car ?: return
        GLES20.glEnable(GLES20.GL_BLEND)
        shapeDraw(car.x, car.y, 0f, if (style.dark) 0x2F9BFF else 0x1F7BFF, if (style.dark) 0.30f else 0.22f, true, disc(58f))
        shapeDraw(car.x, car.y, car.course, 0x000000, 0.35f, false, arrow(1.42f))
        shapeDraw(car.x, car.y, car.course, 0xFFFFFF, 1f, false, arrow(1.30f))
        shapeDraw(car.x, car.y, car.course, 0x1F7BFF, 1f, false, arrow(0.92f))
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun drawPins() {
        if (scene.pins.isEmpty() && scene.destination == null) return
        // The signs themselves are drawn upright with the names; here only their spot on the ground.
        val d = scene.destination ?: return
        GLES20.glEnable(GLES20.GL_BLEND)
        shapeDraw(World.x(d[1]), World.y(d[0]), 0f, 0xFF3B5C, 0.35f, true, disc(30f))
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    // ── Names ────────────────────────────────────────────────────────────────

    private var placer = LabelPlacer(1f)
    private val atlas = GlyphAtlas(1024, 1024)
    private val painted = ConcurrentLinkedQueue<Pair<GlyphKey, GlyphImage?>>()
    private val painting = ConcurrentHashMap.newKeySet<GlyphKey>()
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "map-names").apply { priority = Thread.MIN_PRIORITY + 1 } }
    private var chooseAt = 0L
    private var atlasFull = false
    private val quad = FloatArray(8)
    private val names = directBytes(MAX_QUADS * 6 * 24)
    private var pinLabels: List<MapLabel> = emptyList()
    private var pinsFrom: Any? = null
    private var pinDest: Any? = null

    private fun glyph(k: GlyphKey): GlyphAtlas.Spot? {
        atlas[k]?.let { return it }
        if (painting.size < 40 && painting.add(k)) {
            runCatching { writer.execute { painted += k to runCatching { painter.paint(k) }.getOrNull(); requestFrame() } }.onFailure { painting.remove(k) }
        }
        return null
    }

    private fun drawNames(now: Long, dt: Float): Boolean {
        // Newly drawn texts into the big picture, a few per frame.
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, atlasTexture)
        for (i in 0 until 6) {
            val (k, img) = painted.poll() ?: break
            painting.remove(k)
            img ?: continue
            val spot = atlas.place(k, img.width, img.height)
            if (spot == null) { atlasFull = true; continue }
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, spot.x, spot.y, spot.w, spot.h, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, img.pixels)
        }
        if (atlasFull && painted.isEmpty()) { atlasFull = false; atlas.clear() }

        if (scene.english != placer.english) { placer.english = scene.english; placer.clear(); chooseAt = 0 }
        if (scene.pins !== pinsFrom || scene.destination !== pinDest) {
            pinsFrom = scene.pins; pinDest = scene.destination
            pinLabels = scene.pins.map { (lat, lon, k) -> MapLabel(World.x(lon), World.y(lat), MapLabel.POI, k, 1, 0f, 0f, "", "") } +
                listOfNotNull(scene.destination?.let { MapLabel(World.x(it[1]), World.y(it[0]), MapLabel.POI, MapScene.PIN_DESTINATION, 0, 0f, 0f, "", "") })
            chooseAt = 0
        }
        if (now >= chooseAt) {
            chooseAt = now + 280
            val list = ArrayList<MapLabel>(pinLabels)
            for (g in drawList) if (g.key ushr 28 == level) list += g.labels
            val blocked = ArrayList(scene.covered)
            pose?.let { c -> val p = FloatArray(3); if (project(c.x, c.y, p)) blocked += floatArrayOf(p[0] - 34 * ui, p[1] - 34 * ui, p[0] + 34 * ui, p[1] + 34 * ui) }
            placer.choose(list, this, blocked) { k -> atlas[k]?.let { intArrayOf(it.w, it.h) } }
        }
        val fading = placer.fade(dt)

        names.clear()
        var quads = 0
        fun add(s: LabelPlacer.Shown, k: GlyphKey, icon: Boolean) {
            val g = glyph(k) ?: return
            if (quads >= MAX_QUADS || !placer.corners(s, icon, g.w, g.h, this, quad)) return
            val l = s.label
            val fill: Int; val rim: Int
            if (icon) { fill = 0xFFFFFF; rim = iconColor(l.kind) }
            else when (l.type) {
                MapLabel.SHIELD -> { fill = 0xFFFFFF; rim = style.shield }
                MapLabel.PLACE -> { fill = style.placeText; rim = style.halo }
                MapLabel.WATER -> { fill = style.waterText; rim = style.halo }
                MapLabel.ROAD -> { fill = style.streetText; rim = style.halo }
                else -> { fill = style.poiText; rim = style.halo }
            }
            val u0 = g.x.toFloat() / atlas.width; val v0 = g.y.toFloat() / atlas.height
            val u1 = (g.x + g.w).toFloat() / atlas.width; val v1 = (g.y + g.h).toFloat() / atlas.height
            for (i in ORDER) {
                names.putFloat(quad[i * 2] / width * 2 - 1).putFloat(1 - quad[i * 2 + 1] / height * 2)
                names.putFloat(if (i == 0 || i == 3) u0 else u1).putFloat(if (i < 2) v0 else v1)
                names.put((fill shr 16).toByte()).put((fill shr 8).toByte()).put(fill.toByte()).put((s.alpha * 255).toInt().toByte())
                names.put((rim shr 16).toByte()).put((rim shr 8).toByte()).put(rim.toByte()).put(0)
            }
            quads++
        }
        for (s in placer.shown) {
            s.icon?.let { add(s, it, true) }
            if (s.text) add(s, s.key, false)
        }
        if (quads > 0) {
            names.flip()
            textProgram.use()
            GLES20.glUniform1i(textProgram.u("u_tex"), 0)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, dynamicBuffer)
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, names.limit(), names, GLES20.GL_STREAM_DRAW)
            GLES20.glEnableVertexAttribArray(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 24, 0)
            GLES20.glEnableVertexAttribArray(1); GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 24, 8)
            GLES20.glEnableVertexAttribArray(2); GLES20.glVertexAttribPointer(2, 4, GLES20.GL_UNSIGNED_BYTE, true, 24, 16)
            GLES20.glEnableVertexAttribArray(3); GLES20.glVertexAttribPointer(3, 4, GLES20.GL_UNSIGNED_BYTE, true, 24, 20)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, quads * 6)
            GLES20.glDisable(GLES20.GL_BLEND)
        }
        return fading || painting.isNotEmpty() || painted.isNotEmpty()
    }

    fun dispose() { close(); writer.shutdownNow() }

    private fun iconColor(kind: Int): Int = when (kind) {
        0, 17 -> 0xF08A24
        2 -> 0xE0474C
        3 -> 0x3C62C9
        4, 5 -> 0x2E9E7A
        6 -> 0xB452C8
        1, 7, 8 -> 0x3F7FE0
        9, 10, 11, 12, 14 -> 0x9A6B3F
        13 -> 0x7A5BD0
        15, 16 -> 0xD9793A
        MapScene.PIN_CAMERA -> 0xD32F2F
        MapScene.PIN_BUMP, MapScene.PIN_POTHOLE -> 0xE09B1B
        MapScene.PIN_DESTINATION -> 0xFF3B5C
        else -> 0x7A8796
    }

    private val palettes = HashMap<IntArray, FloatArray>()
    private fun palette(c: IntArray): FloatArray = palettes.getOrPut(c) {
        FloatArray(c.size * 4).also { o -> c.forEachIndexed { i, v -> val k = rgb(v); o[i * 4] = k[0]; o[i * 4 + 1] = k[1]; o[i * 4 + 2] = k[2]; o[i * 4 + 3] = 1f } }
    }
    private val colors = HashMap<Int, FloatArray>()
    private fun rgb(c: Int): FloatArray = colors.getOrPut(c) { floatArrayOf(((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f) }

    companion object {
        private const val BLOCK = 65532
        private const val MAX_TILES = 40
        private const val MAX_BYTES = 90_000_000
        private const val MAX_QUADS = 120
        private const val ROUTE_PART = 12_000.0
        private const val LIMIT = 4_000_000.0
        private val SIDES = intArrayOf(1, -1)
        private val ORDER = intArrayOf(0, 1, 2, 0, 2, 3)
        private val CORNERS = listOf(-1.0 to -1.0, 1.0 to -1.0, -1.0 to 1.0, 1.0 to 1.0)

        fun angle(a: Float, b: Float) = ((b - a) % 360f + 540f) % 360f - 180f

        private const val HAZE = """
            uniform vec4 u_haze;
            vec4 haze(vec3 c, float w) { return vec4(mix(c, u_haze.rgb, clamp((w - u_haze.a) / (u_haze.a * 1.3), 0.0, 0.85)), 1.0); }
        """
        private const val AREA_VS = """
            uniform mat4 u_mvp; uniform vec4 u_color[17];
            attribute vec2 a_pos; attribute vec2 a_a; varying vec4 v_color;$HAZE
            void main() { gl_Position = u_mvp * vec4(a_pos, 0.0, 1.0); v_color = haze(u_color[int(a_a.x + 0.5)].rgb, gl_Position.w); }
        """
        private const val LINE_VS = """
            uniform mat4 u_mvp; uniform vec4 u_color[19]; uniform float u_width[19]; uniform float u_focus; uniform vec4 u_fade;
            attribute vec2 a_pos; attribute vec2 a_a; attribute float a_b; varying vec4 v_color;$HAZE
            void main() {
                int k = int(a_b + 0.5);
                float w = u_width[k];
                vec4 mid = u_mvp * vec4(a_pos, 0.0, 1.0);
                float far = max(1.0, 1.0 + (mid.w / u_focus - 1.0) * 0.35);
                gl_Position = w > 0.0 ? u_mvp * vec4(a_pos + a_a / 48.0 * w * far, 0.0, 1.0) : vec4(2.0, 2.0, 2.0, 1.0);
                v_color = haze(mix(u_color[k].rgb, u_fade.rgb, u_fade.a), mid.w);
            }
        """
        private const val BUILDING_VS = """
            uniform mat4 u_mvp; uniform vec4 u_roof; uniform vec4 u_wall; uniform float u_height;
            attribute vec2 a_pos; attribute vec2 a_a; varying vec4 v_color;$HAZE
            void main() {
                gl_Position = u_mvp * vec4(a_pos, a_a.x * u_height, 1.0);
                vec3 c = a_a.y > 254.0 ? u_roof.rgb : u_wall.rgb * (a_a.y / 180.0);
                v_color = haze(c, gl_Position.w);
            }
        """
        private const val COLOR_FS = "precision mediump float; varying vec4 v_color; void main() { gl_FragColor = v_color; }"
        private const val ROUTE_VS = """
            uniform mat4 u_mvp; uniform float u_half; uniform float u_focus;
            attribute vec2 a_pos; attribute vec2 a_a; attribute float a_b; varying highp float v_m;
            void main() {
                vec4 mid = u_mvp * vec4(a_pos, 0.0, 1.0);
                float far = max(1.0, 1.0 + (mid.w / u_focus - 1.0) * 0.45);
                gl_Position = u_mvp * vec4(a_pos + a_a * u_half * far, 0.0, 1.0);
                v_m = a_b;
            }
        """
        private const val ROUTE_FS = """
            precision mediump float; uniform vec4 u_ahead; uniform vec4 u_past; uniform highp float u_done; varying highp float v_m;
            void main() { gl_FragColor = v_m < u_done ? u_past : u_ahead; }
        """
        private const val SHAPE_VS = """
            uniform mat4 u_mvp; attribute vec2 a_pos; attribute vec2 a_a; varying vec2 v_r;
            void main() { gl_Position = u_mvp * vec4(a_pos, 0.0, 1.0); v_r = a_a; }
        """
        private const val SHAPE_FS = """
            precision mediump float; uniform vec4 u_color; uniform float u_soft; varying vec2 v_r;
            void main() { float a = u_soft > 0.5 ? 1.0 - smoothstep(0.55, 1.0, length(v_r)) : 1.0; gl_FragColor = vec4(u_color.rgb, u_color.a * a); }
        """
        private const val TEXT_VS = """
            attribute vec2 a_pos; attribute vec2 a_a; attribute vec4 a_b; attribute vec4 a_c;
            varying vec2 v_uv; varying vec4 v_fill; varying vec3 v_rim;
            void main() { gl_Position = vec4(a_pos, 0.0, 1.0); v_uv = a_a; v_fill = a_b; v_rim = a_c.rgb; }
        """
        private const val TEXT_FS = """
            precision mediump float; uniform sampler2D u_tex; varying vec2 v_uv; varying vec4 v_fill; varying vec3 v_rim;
            void main() { vec4 t = texture2D(u_tex, v_uv); gl_FragColor = vec4(mix(v_rim, v_fill.rgb, t.r), max(t.r, t.a) * v_fill.a); }
        """
    }
}
