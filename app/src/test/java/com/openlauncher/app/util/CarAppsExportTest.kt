package com.openlauncher.app.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Package names as the owner's unit reported them. */
class CarAppsExportTest {
    @Test fun `every car app goes, also when updated or installed later`() {
        for (p in listOf("com.tw.service", "com.tw.core", "com.tw.bt", "com.tw.radio", "com.tw.keypad", "com.dofun.carsetting", "com.zjinnova.zlink"))
            assertTrue(p, CarAppsExport.wanted(p, preinstalled = false))
        for (p in listOf("com.android.systemui", "com.allwinnertech.packageoverride", "com.ms.ms2160", "com.huawei.hisight"))
            assertTrue(p, CarAppsExport.wanted(p, preinstalled = true))
    }

    @Test fun `Google, overlays, MMI and the driver's own apps stay out`() {
        for (p in listOf("com.google.android.gms", "com.android.chrome", "com.facebook.katana", "android.overlay.sysbar_1280x720", "com.android.theme.color.black", "com.openlauncher.app"))
            assertFalse(p, CarAppsExport.wanted(p, preinstalled = true))
        assertFalse(CarAppsExport.wanted("com.whatsapp", preinstalled = false))
    }
}
