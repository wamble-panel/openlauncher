package com.openlauncher.app.map

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadarRoadsTest {
    private fun has(english: String, lon: Double = 31.2) = RadarRoads.has(RoadName("", english, ""), lon)

    @Test fun theMinistrysRoads() {
        for (n in listOf(
            "Middle Ring Road", "The Regional Ring Road", "26th of July Axis", "Cairo, Ismailia Desert Road", "Ismailia, Port Said Road",
            "Cairo, Suez Road", "Shobra - Banha Al Hor Road", "Cairo, Alexandria Agricultural Road", "Cairo, Alexandria Desert Road",
            "Wadi Al Natroun, Al Alamein Road", "El-Dabaa Axis", "Al Dabaa Cairo Road", "Cairo, Belbes Desert Road",
            "Alexandria, Marsa Matrouh Road", "Al Qattamya, Ain Sokhna Road",
        )) assertTrue(n, has(n))
    }

    @Test fun theCoastRoadOnlyWestOfAlexandria() {
        assertTrue(has("International Coastal Road", 28.5))
        assertTrue(has("International Coastal New Road", 28.9))
        assertFalse(has("International Coastal Road", 31.0))
    }

    @Test fun notTheRoadsBesideThem() {
        for (n in listOf("", "26th July Street", "Side Middle Ring Road", "Side Cairo, Alexandria Desert Road", "Al Suez Street", "Port Said Street",
            "Cairo, Alexandria Agricultural Old Road", "The Ring Road", "Marsa Matrouh, Siwa Road")) assertFalse(n, has(n))
        assertFalse(RadarRoads.has(null, 31.2))
    }
}
