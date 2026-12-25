package com.openlauncher.app.map

/** Map symbols on a 24 x 24 grid, drawn white on a coloured disc. Only the commands M, L, C and Z. */
object MapIcons {
    private fun ring(x: Int, y: Int, r: Double): String {
        val k = r * 0.5523
        return "M ${x - r} $y C ${x - r} ${y - k} ${x - k} ${y - r} $x ${y - r} C ${x + k} ${y - r} ${x + r} ${y - k} ${x + r} $y " +
            "C ${x + r} ${y + k} ${x + k} ${y + r} $x ${y + r} C ${x - k} ${y + r} ${x - r} ${y + k} ${x - r} $y Z "
    }

    private const val FUEL = "M 5 4 L 14 4 L 14 20 L 5 20 Z M 7 6 L 7 10 L 12 10 L 12 6 Z M 15 7 L 17 5 L 20 8 L 20 17 C 20 19.5 16 19.5 16 17 L 16 13 L 15 13 L 15 11 L 18 11 L 18 17 L 18.4 17 L 18.4 9 Z"
    private const val PARKING = "M 7 4 L 13 4 C 19 4 19 13.5 13 13.5 L 10 13.5 L 10 20 L 7 20 Z M 10 7 L 10 10.7 L 13 10.7 C 15.2 10.7 15.2 7 13 7 Z"
    private const val CROSS = "M 9.5 4 L 14.5 4 L 14.5 9.5 L 20 9.5 L 20 14.5 L 14.5 14.5 L 14.5 20 L 9.5 20 L 9.5 14.5 L 4 14.5 L 4 9.5 L 9.5 9.5 Z"
    private const val SHIELD = "M 12 3 L 19 6 L 19 12 C 19 16.5 16 19.5 12 21 C 8 19.5 5 16.5 5 12 L 5 6 Z"
    private const val CRESCENT = "M 15 4 C 6.5 1.5 1.5 12 7.5 18 C 11 21.5 16.5 20.5 18.5 17 C 13.5 18.5 9.5 15 9.8 10.8 C 10 7.5 12 5 15 4 Z M 17 7 L 18 9.4 L 20.5 9.6 L 18.6 11.2 L 19.2 13.7 L 17 12.3 L 14.8 13.7 L 15.4 11.2 L 13.5 9.6 L 16 9.4 Z"
    private const val CHURCH = "M 10.5 3 L 13.5 3 L 13.5 7.5 L 18 7.5 L 18 10.5 L 13.5 10.5 L 13.5 21 L 10.5 21 L 10.5 10.5 L 6 10.5 L 6 7.5 L 10.5 7.5 Z"
    private const val BAG = "M 5 8 L 8 8 C 8 2.5 16 2.5 16 8 L 19 8 L 20 20 L 4 20 Z M 10 8 L 14 8 C 14 5 10 5 10 8 Z"
    private const val PLANE = "M 12 2.5 C 13 2.5 13.5 3.5 13.5 5 L 13.5 9 L 21 14 L 21 16 L 13.5 13.6 L 13.5 18 L 16 20 L 16 21.5 L 12 20.4 L 8 21.5 L 8 20 L 10.5 18 L 10.5 13.6 L 3 16 L 3 14 L 10.5 9 L 10.5 5 C 10.5 3.5 11 2.5 12 2.5 Z"
    private const val TRAIN = "M 7 3 L 17 3 C 18.5 3 19 4 19 5.5 L 19 14 C 19 16 18 17 16.5 17 L 18.5 20.5 L 16 20.5 L 15 18.5 L 9 18.5 L 8 20.5 L 5.5 20.5 L 7.5 17 C 6 17 5 16 5 14 L 5 5.5 C 5 4 5.5 3 7 3 Z M 7 6 L 7 11 L 17 11 L 17 6 Z"
    private const val MUSEUM = "M 12 3 L 21 8 L 21 10 L 3 10 L 3 8 Z M 5 11 L 7.5 11 L 7.5 17 L 5 17 Z M 10.7 11 L 13.3 11 L 13.3 17 L 10.7 17 Z M 16.5 11 L 19 11 L 19 17 L 16.5 17 Z M 3 18 L 21 18 L 21 20.5 L 3 20.5 Z"
    private const val STAR = "M 12 3 L 14.6 9 L 21 9.6 L 16.2 13.8 L 17.6 20.2 L 12 16.9 L 6.4 20.2 L 7.8 13.8 L 3 9.6 L 9.4 9 Z"
    private const val CAP = "M 12 4 L 23 9.5 L 12 15 L 1 9.5 Z M 6 13.5 L 12 16.5 L 18 13.5 L 18 17 C 15 20 9 20 6 17 Z"
    private const val BED = "M 3 6 L 5 6 L 5 13 L 11 13 L 11 8 L 18 8 C 20 8 21 9 21 11 L 21 18 L 19 18 L 19 15.5 L 5 15.5 L 5 18 L 3 18 Z M 6 10.5 C 6 7.7 10 7.7 10 10.5 C 10 12.6 6 12.6 6 10.5 Z"
    private const val FILM = "M 3 5 L 21 5 L 21 19 L 3 19 Z M 10 8.5 L 10 15.5 L 16 12 Z"
    private const val FOOD = "M 6 3 L 7.3 3 L 7.3 9 L 8.4 9 L 8.4 3 L 9.7 3 L 9.7 10 C 9.7 11.6 9 12 8.8 12 L 8.8 21 L 6.9 21 L 6.9 12 C 6.5 12 6 11.6 6 10 Z M 17.5 3 L 17.5 21 L 15.5 21 L 15.5 14 L 13.5 14 C 13.5 8 14.5 4 17.5 3 Z"
    private const val CUP = "M 4 7 L 17 7 L 17 9 L 18.5 9 C 22 9 22 15 18.5 15 L 16.6 15 C 16 17 14.5 18 13 18 L 8 18 C 5.5 18 4 16 4 14 Z M 17 11 L 17 13 L 18.3 13 C 19.4 13 19.4 11 18.3 11 Z M 4 19.5 L 17 19.5 L 17 21 L 4 21 Z"
    private const val BOLT = "M 14 2.5 L 5 13.5 L 11 13.5 L 9.5 21.5 L 19 10 L 13 10 Z"
    private val CAMERA = "M 3 7 L 7 7 L 8.5 4.5 L 15.5 4.5 L 17 7 L 21 7 L 21 19 L 3 19 Z " + ring(12, 13, 4.2) + ring(12, 13, 2.2)
    private const val BUMP = "M 2 17 L 5 17 C 7.5 17 8 8 12 8 C 16 8 16.5 17 19 17 L 22 17 L 22 19.5 L 2 19.5 Z"
    private const val POTHOLE = "M 2 7 L 7 7 C 9 7 8.5 14 12 14 C 15.5 14 15 7 17 7 L 22 7 L 22 18 L 2 18 Z"
    private const val FLAG = "M 6 3 L 8 3 L 8 4.5 L 19 4.5 L 16 9 L 19 13.5 L 8 13.5 L 8 21.5 L 6 21.5 Z"

    fun path(kind: Int): String = when (kind) {
        0 -> FUEL; 1 -> PARKING; 2 -> CROSS; 3 -> SHIELD; 4 -> CRESCENT; 5 -> CHURCH; 6 -> BAG; 7 -> PLANE; 8 -> TRAIN
        9 -> MUSEUM; 10, 11 -> STAR; 12 -> CAP; 13 -> BED; 14 -> FILM; 15 -> FOOD; 16 -> CUP; 17 -> BOLT
        MapScene.PIN_CAMERA -> CAMERA; MapScene.PIN_BUMP -> BUMP; MapScene.PIN_POTHOLE -> POTHOLE
        else -> FLAG
    }
}
