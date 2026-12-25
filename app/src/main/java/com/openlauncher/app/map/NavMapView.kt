package com.openlauncher.app.map

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.core.graphics.PathParser
import java.io.File
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.math.ceil
import kotlin.math.hypot

/** Names and symbols drawn with Android's own text engine (joined Arabic letters, any language). */
private class AndroidGlyphs : GlyphPainter {
    private val normal = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)

    override fun paint(key: GlyphKey): GlyphImage? {
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.WHITE; textSize = key.sizePx.toFloat(); typeface = if (key.bold) bold else normal
        }
        val w: Int; val h: Int
        val letter: (Canvas) -> Unit; val rim: (Canvas) -> Unit
        if (key.icon >= 0) {
            w = key.sizePx + 4; h = w
            val path = PathParser.createPathFromPathData(MapIcons.path(key.icon)).apply { fillType = Path.FillType.EVEN_ODD }
            val s = key.sizePx * 0.62f / 24f
            rim = { it.drawCircle(w / 2f, h / 2f, key.sizePx / 2f, p) }
            letter = { it.translate(w / 2f - 12 * s, h / 2f - 12 * s); it.scale(s, s); it.drawPath(path, p) }
        } else {
            val plate = key.icon == GlyphKey.PLATE
            val r = if (plate) 7f else key.sizePx * 0.16f
            val m = p.fontMetrics
            w = ceil(p.measureText(key.text) + 2 * r + 2).toInt(); h = ceil(m.descent - m.ascent + (if (plate) 4f else 2 * r)).toInt()
            val y = (h - m.ascent - m.descent) / 2
            letter = { it.drawText(key.text, r + 1, y, p) }
            rim = if (plate) { c -> c.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), 6f, 6f, p) } else { c ->
                c.drawText(key.text, r + 1, y, Paint(p).apply { style = Paint.Style.FILL_AND_STROKE; strokeWidth = 2 * r; strokeJoin = Paint.Join.ROUND })
            }
        }
        if (w <= 0 || h <= 0 || w > 1000) return null
        fun mask(draw: (Canvas) -> Unit): IntArray {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            draw(Canvas(b))
            return IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h); b.recycle() }
        }
        val a = mask(letter); val b = mask(rim)
        val bytes = ByteArray(w * h * 2)
        for (i in a.indices) { bytes[i * 2] = (a[i] ushr 24).toByte(); bytes[i * 2 + 1] = (b[i] ushr 24).toByte() }
        return GlyphImage(w, h, directBytes(bytes.size).apply { put(bytes); position(0) })
    }
}

/**
 * The map on the screen (see [MapRenderer]). It draws on its own thread and only while something
 * moves. The pace fits the chip: every screen refresh when it can, every second one when not,
 * and without the 3D houses if that is still too much. An even pace looks smoother than a fast
 * one that stumbles.
 */
@SuppressLint("ViewConstructor")
class NavMapView(context: Context) : GLSurfaceView(context) {
    private val renderer = MapRenderer(AndroidGlyphs()) { com.openlauncher.app.util.TwBridge.log(it) }
    val scene: MapScene get() = renderer.scene

    /** The driver moved the map away from the car. */
    var onPan: (() -> Unit)? = null
    /** Two fingers changed the zoom by this factor (metres on screen). */
    var onZoom: ((Double) -> Unit)? = null
    /** A long press on a place: lat, lon. */
    var onPick: ((Double, Double) -> Unit)? = null

    @Volatile private var moving = true
    @Volatile private var every = 1
    private var refresh = 0
    private var shown = false
    private var lastFile: String? = null

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(Chooser())
        preserveEGLContextOnPause = true
        setRenderer(Bridge())
        renderMode = RENDERMODE_WHEN_DIRTY
        renderer.requestFrame = { moving = true }
    }

    /** False while a full-screen panel covers the map: nothing is drawn for pixels nobody sees. */
    var active = true
        set(v) { if (field != v) { field = v; if (v) wake() } }

    fun wake() { moving = true }

    /** Opens the map file, also after a new one was installed. */
    fun open(file: File) {
        val stamp = "${file.path} ${file.length()} ${file.lastModified()}"
        if (stamp == lastFile) return
        lastFile = stamp
        renderer.setTiles(MapTiles.open(file))
        wake()
    }

    fun startAt(lat: Double, lon: Double) { renderer.startAt(lat, lon); wake() }

    private val tick = object : Choreographer.FrameCallback {
        override fun doFrame(t: Long) {
            if (!shown) return
            Choreographer.getInstance().postFrameCallback(this)
            if (!active || !moving) return
            if (++refresh % every == 0) requestRender()
        }
    }

    override fun onResume() { super.onResume(); show(true) }
    override fun onPause() { show(false); super.onPause() }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); show(true) }

    private fun show(on: Boolean) {
        if (shown == on) return
        shown = on
        if (on) { moving = true; Choreographer.getInstance().postFrameCallback(tick) }
    }

    override fun onDetachedFromWindow() {
        show(false)
        super.onDetachedFromWindow()
        renderer.dispose()
    }

    // ── Fingers ──────────────────────────────────────────────────────────────

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            if (d.scaleFactor > 0) onZoom?.invoke(1.0 / d.scaleFactor)
            wake()
            return true
        }
    }).apply { isQuickScaleEnabled = false }
    private val press = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onLongPress(e: MotionEvent) {
            if (pinch.isInProgress) return
            val x = e.x; val y = e.y
            queueEvent { renderer.placeAt(x, y)?.let { p -> post { onPick?.invoke(p[0], p[1]) } } }
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { onZoom?.invoke(0.5); wake(); return true }
    })
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        press.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; dragging = false }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> dragging = false
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1 && !pinch.isInProgress) {
                if (!dragging) {
                    if (hypot(e.x - downX, e.y - downY) < 14f * resources.displayMetrics.density) return true
                    dragging = true; lastX = e.x; lastY = e.y
                    if (scene.following) { scene.following = false; onPan?.invoke() }
                }
                renderer.pan(e.x - lastX, e.y - lastY)
                lastX = e.x; lastY = e.y
                wake()
            } else { downX = e.x; downY = e.y }
        }
        return true
    }

    // ── Pace ─────────────────────────────────────────────────────────────────

    private inner class Bridge : Renderer {
        private var last = 0L
        private var frames = 0
        private var late = 0
        private var calm = 0

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) = renderer.onSurfaceCreated()
        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) = renderer.onSurfaceChanged(w, h)
        override fun onDrawFrame(gl: GL10?) {
            // Cleared first: a request that comes while drawing is not lost.
            moving = false
            if (renderer.draw(SystemClock.uptimeMillis())) moving = true
            pace(System.nanoTime())
        }

        /** Counts frames that came more than one refresh late over a few seconds and adapts. */
        private fun pace(now: Long) {
            val gap = (now - last) / 1e6
            last = now
            if (gap > 250) return // stood still in between
            frames++
            if (gap > every * 16.7 + 9) late++
            if (frames < 120) return
            val bad = late > frames * 0.2
            when {
                bad && every == 1 -> every = 2
                bad && renderer.buildings -> renderer.buildings = false
                bad -> calm = 0
                // After a good minute at the slower pace the houses may come back once.
                !renderer.buildings && ++calm == 30 -> renderer.buildings = true
            }
            frames = 0; late = 0
        }
    }

    /** 4x smoothing and a depth buffer when the chip has them, otherwise plainer. */
    private class Chooser : EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
            for ((samples, depth) in listOf(4 to 16, 2 to 16, 0 to 16, 0 to 0)) {
                val want = intArrayOf(
                    EGL10.EGL_RENDERABLE_TYPE, 4, EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                    EGL10.EGL_DEPTH_SIZE, depth, EGL10.EGL_SAMPLE_BUFFERS, if (samples > 0) 1 else 0, EGL10.EGL_SAMPLES, samples, EGL10.EGL_NONE,
                )
                val out = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
                if (egl.eglChooseConfig(display, want, out, 1, n) && n[0] > 0) out[0]?.let { return it }
            }
            throw IllegalArgumentException("No usable OpenGL configuration")
        }
    }
}
