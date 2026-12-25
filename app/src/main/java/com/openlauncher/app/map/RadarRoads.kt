package com.openlauncher.app.map

/**
 * The 13 roads Egypt's Interior Ministry put under its new speed radars (its lists of 11 and
 * 18 December 2026). The ministry names roads, not places, so MMI shows a quiet sign on them and
 * keeps the spoken warnings for cameras whose place is known.
 *
 * The names are those of OpenStreetMap's Egypt data. Service roads ("Side ...") are not meant.
 */
object RadarRoads {
    private val roads = listOf(
        "Middle Ring Road",
        "(The )?Regional (Ring )?Road",
        "26th of July Axis",
        "Cairo, Ismailia Desert Road", "Ismailia, Port Said Road",
        "Cairo, (Al )?Suez Road", "Al Cairo Al Suez Road",
        "Shobra - Banha Al Hor Road",
        "Cairo, Alexandria Agricultural Road",
        "Cairo, Alexandria Desert Road",
        "Wadi Al Natroun, Al Alamein Road",
        "(Al|El) Dabaa Cairo Road", "(Al|El)[ -]Dabaa Axis", "Rou?d (Al|El) Farag Axis",
        "Cairo, Belbes Desert Road",
        "Alexandria, Marsa Matrouh Road",
        "Al Qattamya, Ain Sokhna Road", "Al Ein Al Sokhna Road",
    ).joinToString("|").toRegex(RegexOption.IGNORE_CASE)

    /** The coast road is meant only from Alexandria west to Matrouh; its name goes on to the east. */
    private val coast = Regex("International Coastal (New )?Road", RegexOption.IGNORE_CASE)
    private const val ALEXANDRIA = 29.9

    fun has(name: RoadName?, lon: Double): Boolean {
        val n = name?.english?.trim() ?: return false
        return roads.matches(n) || (lon < ALEXANDRIA && coast.matches(n))
    }
}
