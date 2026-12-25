package com.openlauncher.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneLinkModelTest {
    @Test fun readsEveryModeTheUnitKnows() {
        val k = PhoneLinkState.Kind.entries.associateWith { ArrayList<String>() }
        for (m in listOf("carplay_wired", "carplay_wireless", "ios_carplay", "auto_wired", "auto_wireless", "airplay_wired", "android_mirror_wired", "android_mirror_wireless"))
            k.getValue(PhoneLinkState.kindOf(m)) += m
        assertEquals(3, k.getValue(PhoneLinkState.Kind.CARPLAY).size)
        assertEquals(2, k.getValue(PhoneLinkState.Kind.ANDROID_AUTO).size)
        assertEquals(3, k.getValue(PhoneLinkState.Kind.MIRROR).size)
        assertEquals(PhoneLinkState.Kind.UNKNOWN, PhoneLinkState.kindOf(null))
    }

    @Test fun soundOrACallProvesALinkMadeBeforeMmiStarted() {
        for (s in listOf("MAIN_AUDIO_START", "MAIN_AUDIO_STOP", "ALT_AUDIO_START", "PHONE_CALL_ON")) assertTrue(s, PhoneLinkState().after(s, null).connected)
        assertFalse(PhoneLinkState().after("MAIN_PAGE_SHOW", null).connected)
    }

    @Test fun keepsTheModeAndForgetsAllWhenThePhoneGoes() {
        val on = PhoneLinkState().after("CONNECTED", "carplay_wireless").after("MAIN_AUDIO_START", null).after("PHONE_CALL_ON", "")
        assertEquals("carplay_wireless", on.mode)
        assertTrue(on.audio && on.inCall)
        val paused = on.after("PHONE_CALL_OFF", null).after("MAIN_AUDIO_STOP", null)
        assertTrue(!paused.audio && !paused.inCall && paused.hadAudio)
        assertEquals(PhoneLinkState(heard = true), on.after("DISCONNECT", "carplay_wireless"))
    }

    @Test fun opensByItselfOnlyWhenItIsWelcome() {
        val r = AutoOpenRule()
        assertTrue(r.mayOpen(0))
        r.onLost(100_000)
        assertFalse(r.mayOpen(110_000))
        assertTrue(r.mayOpen(121_000))
        r.onLeft(200_000)
        assertFalse(r.mayOpen(250_000))
        assertTrue(r.mayOpen(260_000))
    }
}
