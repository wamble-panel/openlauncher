package com.openlauncher.app.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LogFileTest {
    private val dir = Files.createTempDirectory("log").toFile()
    private fun read(name: String) = File(dir, name).takeIf { it.exists() }?.readText()

    @Test fun `a restart adds to the log instead of replacing it`() {
        LogFile.append(dir, "drive\n")
        LogFile.append(dir, "after restart\n")
        assertEquals("drive\nafter restart\n", read(LogFile.NAME))
    }

    @Test fun `a full log is kept once and never grows without end`() {
        for (i in 1..5) LogFile.append(dir, "line $i\n", limit = 14)
        assertEquals("line 5\n", read(LogFile.NAME))
        assertEquals("line 3\nline 4\n", read(LogFile.OLD))
    }
}
