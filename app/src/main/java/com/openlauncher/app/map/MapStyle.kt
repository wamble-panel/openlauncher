package com.openlauncher.app.map

/** Colours and widths of the map. The order of the kinds is the one of tools/map/build_draw_tiles.py. */
class MapStyle(
    val background: Int,
    val haze: Int,
    /** sand, farmland, built, industrial, military, cemetery, school, hospital, grass, park, wood, wetland, pitch, airport, parking, plaza, water */
    val areas: IntArray,
    /** stream … border, see [Line] */
    val lines: IntArray,
    val casings: IntArray,
    val roof: Int, val wall: Int,
    val route: Int, val routeEdge: Int, val routeDone: Int,
    val placeText: Int, val streetText: Int, val waterText: Int, val poiText: Int, val halo: Int,
    val shield: Int,
    val dark: Boolean,
) {
    object Line {
        const val STREAM = 0
        const val CANAL = 1
        const val RIVER = 2
        const val PATH = 3
        const val RAIL = 4
        const val SERVICE = 5
        const val MINOR = 6
        const val TERTIARY = 7
        const val SECONDARY = 8
        const val PRIMARY = 9
        const val TRUNK = 10
        const val MOTORWAY = 11
        const val FIRST_LINK = 12
        const val RUNWAY = 17
        const val BORDER = 18
        const val COUNT = 19
    }

    companion object {
        private const val NONE = 0

        val NIGHT = MapStyle(
            background = 0x10151C, haze = 0x0A0E13,
            areas = intArrayOf(
                0x14181C, 0x121C1A, 0x141A22, 0x171B22, 0x181A1F, 0x15201C, 0x1A1E29, 0x261C24,
                0x13231D, 0x142A20, 0x132820, 0x14252A, 0x17302A, 0x1B212C, 0x181E28, 0x1A212B, 0x0C2A44,
            ),
            lines = intArrayOf(
                0x0C2A44, 0x0C2A44, 0x0C2A44, 0x28323E, 0x2B3340, 0x26313E, 0x303D4C, 0x3B4B5D, 0x4A5D72, 0x5B7088, 0x8A7446, 0xB58A3C,
                0x3B4B5D, 0x4A5D72, 0x5B7088, 0x8A7446, 0xB58A3C, 0x2A3240, 0x5A5F6C,
            ),
            casings = intArrayOf(
                NONE, NONE, NONE, NONE, NONE, 0x0C1016, 0x0B0F15, 0x0A0E14, 0x0A0E14, 0x0A0E14, 0x1C1608, 0x1E1606,
                0x0A0E14, 0x0A0E14, 0x0A0E14, 0x1C1608, 0x1E1606, NONE, NONE,
            ),
            roof = 0x222B37, wall = 0x2B3645,
            route = 0x2F9BFF, routeEdge = 0x0A4A94, routeDone = 0x4A5563,
            placeText = 0xF2F5F8, streetText = 0xC9D3DF, waterText = 0x5E9BD0, poiText = 0xA9B6C6, halo = 0x0B0F14,
            shield = 0x2E6B45, dark = true,
        )

        val DAY = MapStyle(
            background = 0xEFF1F3, haze = 0xDDE6EE,
            areas = intArrayOf(
                0xF6EFDD, 0xE6EED7, 0xEBEDF0, 0xE3E5EA, 0xE6E2DF, 0xDCE6D8, 0xEDE8DB, 0xF7E3E3,
                0xD5EBCB, 0xC5E6BB, 0xBADDB0, 0xD0E6DC, 0xB9E0BC, 0xE0E4EE, 0xE6E9EE, 0xF4F5F7, 0x9CCDF2,
            ),
            lines = intArrayOf(
                0x9CCDF2, 0x9CCDF2, 0x9CCDF2, 0xD9D3C8, 0xB9BEC8, 0xFFFFFF, 0xFFFFFF, 0xFFFFFF, 0xFFFFFF, 0xFFF2B8, 0xFFD978, 0xFFB95C,
                0xFFFFFF, 0xFFFFFF, 0xFFF2B8, 0xFFD978, 0xFFB95C, 0xD2D8E4, 0x9A9FAB,
            ),
            casings = intArrayOf(
                NONE, NONE, NONE, NONE, NONE, 0xD8DCE2, 0xD0D5DC, 0xC3C9D2, 0xB9C0CA, 0xDDBE62, 0xDD9F3C, 0xD98325,
                0xC3C9D2, 0xB9C0CA, 0xDDBE62, 0xDD9F3C, 0xD98325, NONE, NONE,
            ),
            roof = 0xDFE3E8, wall = 0xCBD1D9,
            route = 0x1F7BFF, routeEdge = 0x0B4FB8, routeDone = 0xA9B4C2,
            placeText = 0x1C2530, streetText = 0x465262, waterText = 0x2F6FA8, poiText = 0x55606F, halo = 0xFFFFFF,
            shield = 0x2C8A53, dark = false,
        )

        /** Real width in metres of each kind of line, and the least it is drawn at in pixels. */
        private val METRES = floatArrayOf(3f, 9f, 24f, 2.5f, 3f, 6f, 9f, 12f, 15f, 17f, 20f, 24f, 9f, 10f, 11f, 12f, 13f, 40f, 0f)
        private val PIXELS = floatArrayOf(1f, 1.6f, 2.5f, 1.2f, 1.4f, 1.6f, 2.6f, 4f, 5f, 6f, 7f, 8f, 3f, 3.5f, 4f, 4.6f, 5f, 3f, 2f)

        /**
         * Half width of a kind in metres at [mpp] metres per pixel. [ui] is the size of things on
         * this screen. Seen from far away roads thin out, and the small ones disappear.
         */
        fun halfWidth(kind: Int, mpp: Double, ui: Float): Float {
            val far = when {
                mpp < 3.5 -> 1f
                mpp < 12 -> 0.75f
                mpp < 50 -> 0.55f
                else -> 0.42f
            }
            val hide = when (kind) {
                Line.PATH, Line.STREAM -> mpp > 1.6
                Line.SERVICE -> mpp > 3.0
                Line.RAIL -> mpp > 12
                Line.MINOR -> mpp > 7.5
                else -> false
            }
            if (hide) return 0f
            return maxOf(METRES[kind], (PIXELS[kind] * ui * far * mpp).toFloat()) / 2f
        }
    }
}
