package com.openlauncher.app.util

import java.io.File

/** MMI's log on disk. It carries on after a restart and never takes more than two files of [LIMIT] bytes. */
object LogFile {
    const val NAME = "mmi-twlog.txt"
    const val OLD = "mmi-twlog-old.txt"
    const val LIMIT = 512L * 1024

    fun append(dir: File, text: String, limit: Long = LIMIT) {
        if (text.isEmpty()) return
        val f = File(dir, NAME)
        if (f.length() > 0 && f.length() + text.length > limit) {
            val old = File(dir, OLD)
            old.delete()
            f.renameTo(old)
        }
        f.appendText(text)
    }
}
