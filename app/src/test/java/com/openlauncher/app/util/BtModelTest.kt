package com.openlauncher.app.util

import com.openlauncher.app.util.BtModel.Msg
import com.openlauncher.app.util.BtModel.Out
import com.openlauncher.app.util.BtModel.Out.Send
import com.openlauncher.app.util.BtModel.Topic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BtModelTest {
    private fun connected() = BtModel().apply {
        on(Msg(BtModel.HANDS_FREE, 2))
        on(Msg(BtModel.DEVICE, 0, 0, "AABB", "My phone"))
    }

    @Test fun `phone connects once, however often the module says so`() {
        val m = BtModel()
        val first = m.on(Msg(BtModel.HANDS_FREE, 2))
        assertTrue(first.contains(Out.Changed(Topic.LINK)))
        assertTrue(first.contains(Send(BtModel.CAR_STATUS, 16, 2)))
        assertEquals(emptyList<Out>(), m.on(Msg(BtModel.LINK, 5)))
        m.on(Msg(BtModel.DEVICE, 0, 0, "AABB", "My phone"))
        assertEquals("My phone", m.phoneName)
    }

    @Test fun `incoming call rings, is answered and ends, and the car hears each step`() {
        val m = connected()
        m.on(Msg(BtModel.CONTACT, 0, 0, "0100 123 4567", "Mum"))
        assertTrue(m.on(Msg(BtModel.CALL, 1, 0, "+201001234567", null)).contains(Send(BtModel.CAR_STATUS, 1)))
        assertEquals("Mum", m.callName)
        assertTrue(m.on(Msg(BtModel.RINGTONE, 1)).contains(Out.Ring(true)))
        val talking = m.on(Msg(BtModel.CALL, 2, 0, "+201001234567", null))
        assertTrue(talking.contains(Send(BtModel.CAR_STATUS, 3)) && talking.contains(Out.Ring(false)))
        assertTrue(m.on(Msg(BtModel.CALL, 0)).contains(Send(BtModel.CAR_STATUS, 0)))
        assertNull(m.callNumber)
    }

    @Test fun `losing the phone during a call frees the car's sound`() {
        val m = connected()
        m.on(Msg(BtModel.CALL, 2, 0, "123456", "A"))
        val out = m.on(Msg(BtModel.LINK, 0))
        assertTrue(out.contains(Send(BtModel.CAR_STATUS, 0)) && out.contains(Out.Ring(false)))
        assertEquals(0, m.call)
        assertFalse(m.connected)
    }

    @Test fun `steering wheel buttons answer, refuse and hang up`() {
        val m = connected()
        fun key(code: Int, press: Int = 1) = m.on(Msg(BtModel.KEY, press, code))
        assertEquals(emptyList<Out>(), key(BtModel.KEY_PHONE))
        m.on(Msg(BtModel.CALL, 1, 0, "123456", null))
        assertEquals(listOf<Out>(Send(BtModel.PHONE, BtModel.ANSWER)), key(BtModel.KEY_PHONE))
        assertEquals(listOf<Out>(Send(BtModel.PHONE, BtModel.REJECT)), key(BtModel.KEY_PHONE, 2))
        assertEquals(listOf<Out>(Send(BtModel.PHONE, BtModel.REJECT)), key(BtModel.KEY_HANG_UP))
        m.on(Msg(BtModel.CALL, 2, 0, "123456", null))
        assertEquals(listOf<Out>(Send(BtModel.PHONE, BtModel.HANG_UP)), key(BtModel.KEY_HANG_UP))
        assertEquals(emptyList<Out>(), key(21)) // the knob
    }

    @Test fun `changing source pauses and resumes the phone, never the other way round`() {
        val m = connected()
        fun toggles(to: Int) = m.on(Msg(BtModel.SOURCE, to)).count { it == Send(BtModel.MUSIC, 0) }
        assertEquals(0, toggles(1)) // the first report is only news
        assertEquals(1, toggles(BtModel.SOURCE_BT))
        m.on(Msg(BtModel.PLAYING, 1))
        assertEquals(1, toggles(1))
        assertEquals(0, toggles(BtModel.SOURCE_BT)) // the phone still reports playing
        m.on(Msg(BtModel.PLAYING, 0))
        assertEquals(0, toggles(1))
    }

    @Test fun `song, artist and album`() {
        val m = connected()
        m.on(Msg(BtModel.SONG, 0, 0, "Song", "Artist-#Album"))
        m.on(Msg(BtModel.TIME, 61_000, 180_000))
        assertEquals(listOf("Song", "Artist", 61_000, 180_000), listOf(m.title, m.artist, m.positionMs, m.durationMs))
        m.on(Msg(BtModel.SONG, 0, 0, "Next", null))
        assertEquals("", m.artist)
        assertEquals(0, m.positionMs)
    }

    @Test fun `phone book restarts with entry 0, SIM entries are added`() {
        val m = connected()
        m.on(Msg(BtModel.CONTACT, 0, 0, "111111", "A"))
        m.on(Msg(BtModel.CONTACT, 1, 0, "222222", "B"))
        m.on(Msg(BtModel.CONTACT, 1 shl 24, 0, "333333", "Sim"))
        assertEquals(3, m.contacts.size)
        m.on(Msg(BtModel.CONTACT, 0, 0, "111111", "A"))
        assertEquals(1, m.contacts.size)
    }

    @Test fun `call lists of both module generations`() {
        val m = connected()
        m.on(Msg(BtModel.CALL_LIST, 0, 0, "1", "Out"))
        m.on(Msg(BtModel.CALL_LIST, (3 shl 24) or 1, 0, "2", "In"))
        m.on(Msg(BtModel.CALL_LIST, (1 shl 24) or 2, 0, "3", "Missed"))
        assertEquals(listOf("out", "in", "missed"), m.calls.map { it.type })
        m.clearCalls()
        m.on(Msg(BtModel.CALL_LIST_NEW, 0, 0, "1", "4Out"))
        m.on(Msg(BtModel.CALL_LIST_NEW, 0, 0, "2", "5In"))
        m.on(Msg(BtModel.CALL_LIST_NEW, 0, 0, "3", "6"))
        assertEquals(listOf("out Out", "in In", "missed 3"), m.calls.map { "${it.type} ${it.name}" })
    }

    @Test fun `search results keep the module's numbers`() {
        val m = BtModel()
        m.startSearch()
        m.on(Msg(BtModel.FOUND, 1, 0, "AA", "One"))
        m.on(Msg(BtModel.FOUND, 2, 0, "BB", ""))
        assertEquals("BB", m.found[2]?.name)
        assertTrue(m.searching)
        m.on(Msg(BtModel.FOUND, 0))
        assertFalse(m.searching)
    }
}
