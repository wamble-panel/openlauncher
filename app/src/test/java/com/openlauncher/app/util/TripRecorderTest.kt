package com.openlauncher.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TripRecorderTest {
    private fun drive(r: TripRecorder, from: Long, seconds: Int, mps: Float) {
        for (s in 0..seconds) assertNull(r.feed(from + s * 1000L, from + s * 1000L, mps, 7f))
    }

    @Test fun measuresADriveAndEndsItAfterTenMinutes() {
        val r = TripRecorder()
        drive(r, 1_000_000, 600, 20f)
        val done = r.feed(1_000_000 + 1_300_000, 1_000_000 + 1_300_000, 0f, 7f)
        assertEquals(12.0, done!!.km, 0.05)
        assertEquals(72.0, done.averageKmh, 0.5)
        assertEquals(0.84, done.litres!!, 0.01)
        assertNull(r.current)
    }

    @Test fun aRedLightIsTheSameTrip() {
        val r = TripRecorder()
        drive(r, 1_000_000, 100, 10f)
        drive(r, 1_101_000, 120, 0f)
        drive(r, 1_222_000, 100, 10f)
        assertEquals(2.0, r.current!!.km, 0.05)
    }

    @Test fun ignoresParkingAndShortMoves() {
        val r = TripRecorder()
        drive(r, 1_000_000, 60, 1f)
        assertNull(r.current)
        drive(r, 2_000_000, 20, 5f)
        assertNull(r.feed(9_000_000, 9_000_000, 0f, null))
    }

    @Test fun survivesARestart() {
        val r = TripRecorder()
        drive(r, 1_000_000, 100, 20f)
        val t = Trip.fromText(r.current!!.text())
        assertEquals(r.current, t)
        val again = TripRecorder(t)
        assertNull(again.feed(1_150_000, 5_000, 20f, null))
        assertEquals(2.0, again.current!!.km, 0.05)
        assertNotNull(again.feed(9_000_000, 9_000_000, 20f, null))
        assertNull(Trip.fromText("junk"))
    }

    @Test fun theLastSpareHomeScreenIsKept() {
        val own = "com.openlauncher.app"
        assertEquals(true, UnitCommand.onlySpare("com.dofun.variety", listOf(own, "com.dofun.variety", "com.android.settings"), own))
        assertEquals(false, UnitCommand.onlySpare("com.dofun.variety", listOf(own, "com.dofun.variety", "com.android.launcher3"), own))
        assertEquals(false, UnitCommand.onlySpare("com.tw.video", listOf(own, "com.dofun.variety"), own))
    }

    @Test fun commandsAreSafe() {
        assertEquals(0, UnitCommand.uidFrom("Name:\tcp\nUid:\t0\t0\t0\t0\n"))
        assertNull(UnitCommand.uidFrom("nothing"))
        assertEquals("pm disable-user --user 0 com.tw.video", UnitCommand.switchCommand("com.tw.video", false))
        assertNull(UnitCommand.switchCommand("com.tw.video; reboot", false))
    }
}
