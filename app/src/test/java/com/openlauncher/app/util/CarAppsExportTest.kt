package com.openlauncher.app.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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

    private fun temp(name: String, bytes: ByteArray) =
        java.io.File(java.nio.file.Files.createTempDirectory("mmi").toFile(), name).apply { writeBytes(bytes) }

    @Test fun `a big app is cut up, packed, and comes back whole`() {
        val data = java.util.Random(1).bytes(2500)
        val big = CarAppsExport.pieces("apps/big.apk", temp("big.apk", data), "fw1", limit = 1000)
        assertEquals(listOf("apps/big.apk.000", "apps/big.apk.001", "apps/big.apk.002"), big.map { it.entry })
        val gone = CarAppsExport.Piece("apps/gone.apk", java.io.File("/nowhere/gone.apk"), 0, 5, "x")
        val parts = CarAppsExport.parts(big + gone, emptySet(), limit = 1000)
        assertEquals(listOf(1, 1, 2), parts.map { it.size })
        val back = java.io.ByteArrayOutputStream()
        val missed = parts.flatMap { part ->
            val zip = temp("part.zip", ByteArray(0))
            CarAppsExport.writePart(zip, part).also {
                java.util.zip.ZipFile(zip).use { z ->
                    part.forEach { p -> z.getEntry(p.entry)?.let { e -> back.write(z.getInputStream(e).readBytes()) } }
                }
            }
        }
        assertArrayEquals(data, back.toByteArray())
        assertEquals(listOf("apps/gone.apk"), missed.map { it.entry })
    }

    @Test fun `only new and changed files are sent again`() {
        val f = temp("a.apk", ByteArray(10))
        val first = CarAppsExport.pieces("apps/a.apk", f, "fw1")
        val sent = first.map { it.receipt }.toSet()
        assertTrue(CarAppsExport.parts(first, sent).isEmpty())
        assertEquals(1, CarAppsExport.parts(CarAppsExport.pieces("apps/a.apk", f, "fw2"), sent).size)
        f.writeBytes(ByteArray(11))
        assertEquals(1, CarAppsExport.parts(CarAppsExport.pieces("apps/a.apk", f, "fw1"), sent).size)
    }

    private fun java.util.Random.bytes(n: Int) = ByteArray(n).also { nextBytes(it) }
}
