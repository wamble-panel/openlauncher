package com.openlauncher.app.map

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.Inflater
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Map positions: Web Mercator, in units of 1/4096 of a zoom 14 tile (about half a metre in
 * Egypt), x to the east and y to the south. Doubles, so they are exact anywhere.
 */
object World {
    const val SIZE = 16384.0 * 4096.0
    fun x(lon: Double) = (lon + 180.0) / 360.0 * SIZE
    fun y(lat: Double) = (1.0 - asinh(tan(Math.toRadians(lat))) / PI) / 2.0 * SIZE
    fun lon(x: Double) = x / SIZE * 360.0 - 180.0
    fun lat(y: Double) = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * y / SIZE))))
    /** Units in one metre at a latitude. */
    fun perMetre(lat: Double) = SIZE / (40_075_016.7 * cos(Math.toRadians(lat)))
}

/** One name or symbol of a tile. */
class MapLabel(
    /** Position in world units. */
    val x: Double, val y: Double,
    val type: Int, val kind: Int, val rank: Int,
    /** Direction of the road on the map (degrees, 0 = east, clockwise) and how far it runs straight, in world units. */
    val angle: Float, val straight: Float,
    val local: String, val english: String,
) {
    companion object {
        const val PLACE = 0
        const val ROAD = 1
        const val POI = 2
        const val WATER = 3
        const val SHIELD = 4
    }
}

/** A tile as the graphics chip wants it (8 bytes per vertex, see tools/map/build_draw_tiles.py). */
class TileData(
    val key: Int,
    val areaVertices: ByteBuffer?, val areaIndices: ByteBuffer?, val areaCount: Int,
    val lineVertices: ByteBuffer?, val lineIndices: ByteBuffer?,
    /** Ends of the water lines, tunnels, ground roads and bridges in the line indices. */
    val lineEnds: IntArray,
    val buildingVertices: ByteBuffer?, val buildingIndices: ByteBuffer?, val buildingEnds: IntArray,
    val labels: List<MapLabel>,
) {
    val bytes: Int
        get() = listOf(areaVertices, areaIndices, lineVertices, lineIndices, buildingVertices, buildingIndices).sumOf { it?.capacity() ?: 0 }
}

/** Reader for egypt-map.mmt: tiles cut and triangulated in advance, read straight from the file. */
class MapTiles private constructor(private val buf: MappedByteBuffer, private val count: Int, val zooms: IntArray) {

    /** File position and length of a tile, or -1. */
    private fun find(key: Int): Int {
        var lo = 0
        var hi = count - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val k = buf.getInt(64 + mid * 16)
            when {
                k < key -> lo = mid + 1
                k > key -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    fun has(key: Int) = find(key) >= 0

    /** Reads and unpacks one tile (background thread); null when there is nothing there. */
    fun read(key: Int): TileData? {
        val i = find(key)
        if (i < 0) return null
        val length = buf.getInt(64 + i * 16 + 4)
        val offset = buf.getLong(64 + i * 16 + 8)
        if (length <= 0 || offset < 0 || offset + length > buf.capacity()) return null
        val packed = ByteArray(length)
        buf.duplicate().apply { position(offset.toInt()) }.get(packed)
        val raw = inflate(packed) ?: return null
        return runCatching { unpack(key, raw) }.getOrNull()
    }

    private fun inflate(packed: ByteArray): ByteArray? {
        val inf = Inflater()
        try {
            inf.setInput(packed)
            var out = ByteArray(packed.size * 5)
            var n = 0
            while (!inf.finished()) {
                if (n == out.size) out = out.copyOf(out.size * 2)
                val got = inf.inflate(out, n, out.size - n)
                if (got == 0 && (inf.needsInput() || inf.needsDictionary())) return null
                n += got
                if (n > 32_000_000) return null
            }
            return if (n == out.size) out else out.copyOf(n)
        } catch (e: java.util.zip.DataFormatException) {
            return null
        } finally {
            inf.end()
        }
    }

    private fun unpack(key: Int, a: ByteArray): TileData {
        val b = ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN)
        fun h(i: Int) = b.getInt(i * 4)
        val areaV = h(0); val areaI = h(1); val lineV = h(2); val lineI = h(3)
        val ends = intArrayOf(h(4), h(5), h(6), lineI)
        val bldV = h(7); val bldI = h(8); val labelN = h(9); val textN = h(10)
        var at = 44
        fun section(bytes: Int): Int { val s = at; at += (bytes + 3) and 3.inv(); return s }

        val av = section(areaV * 8); val ai = section(areaI * 2)
        val lv = section(lineV * 8); val li = section(lineI * 2)
        val bv = section(bldV * 8); val bi = section(bldI * 2)
        var buildingEnds = IntArray(0)
        if (bldV > 0) {
            val n = b.getInt(at)
            buildingEnds = IntArray(n) { b.getInt(at + 4 + it * 4) }
            section(4 + n * 4)
        }
        val lb = section(labelN * 20)
        val tx = at
        require(tx + textN <= a.size)

        val level = key ushr 28
        val zoom = zooms[level]
        val scale = (1 shl (14 - zoom)).toDouble()
        val ox = ((key ushr 14) and 0x3FFF) * 4096.0 * scale
        val oy = (key and 0x3FFF) * 4096.0 * scale
        val labels = ArrayList<MapLabel>(labelN)
        for (i in 0 until labelN) {
            val p = lb + i * 20
            val t = tx + b.getInt(p + 12)
            val l1 = b.getShort(p + 16).toInt() and 0xFFFF
            val l2 = b.getShort(p + 18).toInt() and 0xFFFF
            labels += MapLabel(
                ox + b.getShort(p) * scale, oy + b.getShort(p + 2) * scale,
                a[p + 4].toInt(), a[p + 5].toInt() and 0xFF, a[p + 6].toInt() and 0xFF,
                b.getShort(p + 8) / 64f, ((b.getShort(p + 10).toInt() and 0xFFFF) * scale).toFloat(),
                String(a, t, l1, Charsets.UTF_8), String(a, t + l1, l2, Charsets.UTF_8),
            )
        }
        return TileData(
            key,
            vertices(a, av, areaV, 0), indices(a, ai, areaI), areaI,
            vertices(a, lv, lineV, 1), indices(a, li, lineI), ends,
            vertices(a, bv, bldV, 0), indices(a, bi, bldI), buildingEnds,
            labels,
        )
    }

    companion object {
        fun key(level: Int, x: Int, y: Int) = (level shl 28) or (x shl 14) or y

        fun open(file: File): MapTiles? = runCatching {
            if (!file.exists()) return null
            RandomAccessFile(file, "r").use { raf ->
                val size = raf.length()
                if (size < 64 || size > Int.MAX_VALUE) return null
                val map = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
                map.order(ByteOrder.LITTLE_ENDIAN)
                if (map.getInt(0) != 0x31544D4D) return null // "MMT1"
                val n = map.getInt(4)
                val levels = map.getInt(8)
                if (n < 0 || levels !in 1..8 || 64 + 16L * n > size) return null
                MapTiles(map, n, IntArray(levels) { map.getInt(12 + it * 4) })
            }
        }.getOrNull()

        private fun u16(a: ByteArray, i: Int) = (a[i].toInt() and 0xFF) or ((a[i + 1].toInt() and 0xFF) shl 8)

        private fun direct(bytes: ByteArray): ByteBuffer =
            ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).apply { position(0) }

        /**
         * From field by field (x and y as differences) to 8 bytes per vertex. Byte fields come
         * one after the other: four of them for lines, two and a spare pair otherwise.
         */
        private fun vertices(a: ByteArray, from: Int, n: Int, layout: Int): ByteBuffer? {
            if (n == 0) return null
            val out = ByteArray(n * 8)
            var x = 0
            var y = 0
            val ya = from + n * 2
            val f = from + n * 4
            var o = 0
            for (i in 0 until n) {
                x += u16(a, from + i * 2)
                y += u16(a, ya + i * 2)
                out[o] = x.toByte(); out[o + 1] = (x shr 8).toByte()
                out[o + 2] = y.toByte(); out[o + 3] = (y shr 8).toByte()
                out[o + 4] = a[f + i]
                out[o + 5] = a[f + n + i]
                if (layout == 1) out[o + 6] = a[f + 2 * n + i]
                o += 8
            }
            return direct(out)
        }

        private fun indices(a: ByteArray, from: Int, n: Int): ByteBuffer? {
            if (n == 0) return null
            val out = ByteArray(n * 2)
            var v = 0
            for (i in 0 until n) {
                v += u16(a, from + i * 2)
                out[i * 2] = v.toByte(); out[i * 2 + 1] = (v shr 8).toByte()
            }
            return direct(out)
        }
    }
}
