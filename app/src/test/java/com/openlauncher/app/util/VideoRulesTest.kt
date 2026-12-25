package com.openlauncher.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRulesTest {
    @Test fun pictureOnlyWhileStanding() {
        assertFalse(VideoRules.hidden(0, false))
        assertTrue(VideoRules.hidden(8, false))
        assertTrue("still hidden while slowing down", VideoRules.hidden(5, true))
        assertFalse("still shown while creeping", VideoRules.hidden(5, false))
        assertFalse(VideoRules.hidden(2, true))
        assertTrue(VideoRules.hidden(null, true))
    }

    @Test fun times() {
        assertEquals("0:07", VideoRules.time(7_400))
        assertEquals("1:02:03", VideoRules.time(3_723_000))
        assertEquals("0:00", VideoRules.time(-1))
    }
}
