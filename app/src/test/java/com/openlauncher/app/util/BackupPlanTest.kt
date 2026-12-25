package com.openlauncher.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPlanTest {
    private val table = """
        major minor  #blocks  name

         179        0   30539776 mmcblk0
         179        3      32768 mmcblk0p3
         179       13        512 mmcblk0p13
         259        4    1048576 mmcblk0p20
         259        5   24870895 mmcblk0p21
    """.trimIndent()
    private fun dev(n: String) = "/dev/block/$n"

    @Test fun takesTheFirmwareAndLeavesTheDriversData() {
        val p = BackupPlan.parts(
            mapOf("system_tw" to dev("mmcblk0p20"), "UDISK" to dev("mmcblk0p21"), "mmcblk0" to dev("mmcblk0"), "boot" to dev("mmcblk0p3"), "frp" to dev("mmcblk0p13"), "gone" to dev("mmcblk0p99"), "a b" to dev("mmcblk0p3")),
            table,
        )
        assertEquals(listOf("frp", "boot", "system_tw"), p.map { it.name })
        assertEquals(1048576L * 1024, p.last().bytes)
    }

    @Test fun knowsAnEmptyCopy() {
        val zeros = ByteArray(8192)
        for (n in listOf("boot", "recovery", "vbmeta", "super", "system_tw", "dtbo")) assertFalse(n, BackupPlan.looksRight(n, zeros))
        assertTrue(BackupPlan.looksRight("misc", zeros))
        assertTrue(BackupPlan.looksRight("boot", "ANDROID!".toByteArray() + zeros))
        assertTrue(BackupPlan.looksRight("system_tw", zeros.copyOf().also { it[1080] = 0x53; it[1081] = 0xEF.toByte() }))
    }

    @Test fun onlyBuildsHarmlessCopyCommands() {
        val p = BackupPlan.Part("boot", dev("mmcblk0p3"), 1)
        assertEquals("dd if=/dev/block/mmcblk0p3 of=/storage/1A2B-3C4D/MMI-x/boot.img bs=1048576", copyCommand(p, "/storage/1A2B-3C4D/MMI-x/boot.img"))
        // Never writes to the unit's own storage, never takes odd names.
        assertNull(copyCommand(p, "/dev/block/mmcblk0p3"))
        assertNull(copyCommand(p, "/storage/emulated/0/boot.img"))
        assertNull(copyCommand(p, "/storage/1A2B-3C4D/../../dev/block/x.img"))
        assertNull(copyCommand(p, "/storage/1A2B-3C4D/a b.img"))
        assertNull(copyCommand(p.copy(device = "/dev/block/x; rm"), "/storage/1A2B-3C4D/boot.img"))
    }
}
