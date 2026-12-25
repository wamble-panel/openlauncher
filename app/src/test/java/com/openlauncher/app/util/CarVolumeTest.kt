package com.openlauncher.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarVolumeTest {
    @Test fun readsLevelMuteAndHighest() {
        assertEquals(CarVolume.Level(12, 40), CarVolume.decode(12, 40))
        assertEquals(CarVolume.Level(12, 40, true), CarVolume.decode(12 or Int.MIN_VALUE, 40 or Int.MIN_VALUE))
    }

    @Test fun refusesWhatCannotBeAVolume() {
        assertNull(CarVolume.decode(12, 0))
        assertNull(CarVolume.decode(41, 40))
        assertNull(CarVolume.decode(5, 65535))
    }
}
