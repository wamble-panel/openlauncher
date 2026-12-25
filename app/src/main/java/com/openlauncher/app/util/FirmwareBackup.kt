package com.openlauncher.app.util

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/** What belongs in the backup and what a good copy looks like. No Android here, so it is tested. */
object BackupPlan {
    data class Part(val name: String, val device: String, val bytes: Long)

    /** The driver's own data, and what is empty or cannot be read. */
    private val LEFT_OUT = setOf("UDISK", "cache", "mmcblk0", "mmcblk0rpmb")

    /** [links]: partition name to device path; [table]: the text of /proc/partitions. */
    fun parts(links: Map<String, String>, table: String): List<Part> {
        val size = table.lines().mapNotNull { l ->
            val f = l.trim().split(Regex("\\s+"))
            if (f.size == 4) f[2].toLongOrNull()?.let { f[3] to it * 1024 } else null
        }.toMap()
        return links.filterKeys { it !in LEFT_OUT && Regex("[A-Za-z0-9_]+").matches(it) }
            .mapNotNull { (name, dev) -> size[dev.substringAfterLast('/')]?.let { Part(name, dev, it) } }
            .sortedBy { it.bytes }
    }

    /** What the copy must start with, where that is known: a file of zeros is not a backup. */
    fun looksRight(name: String, head: ByteArray): Boolean {
        fun at(i: Int, vararg v: Int) = head.size >= i + v.size && v.indices.all { head[i + it] == v[it].toByte() }
        return when (name) {
            "boot", "recovery" -> at(0, 'A'.code, 'N'.code, 'D'.code, 'R'.code, 'O'.code, 'I'.code, 'D'.code, '!'.code)
            "vbmeta", "vbmeta_system", "vbmeta_vendor" -> at(0, 'A'.code, 'V'.code, 'B'.code, '0'.code)
            "super" -> at(4096, 0x67, 0x44, 0x6C, 0x61)
            "system_tw", "twupdate", "twdataconfig" -> at(1080, 0x53, 0xEF)
            "dtbo" -> at(0, 0xD7, 0xB7, 0xAB, 0x1E)
            else -> true
        }
    }
}

/**
 * Copies the unit's original firmware to a USB stick, partition by partition: the way back
 * before anything is ever flashed, and the base MMI's own firmware is built from. Only reads
 * the unit. Works through the unit's command runner, so only after [UnitCommand.test] has
 * shown that it takes commands from MMI with full rights.
 */
object FirmwareBackup {
    data class State(val running: Boolean = false, val text: String? = null, val done: Boolean = false)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(c: Context) {
        if (_state.value.running) return
        _state.value = State(running = true, text = "Looking at the unit…")
        val app = c.applicationContext
        scope.launch {
            _state.value = runCatching { State(done = true, text = copy(app)) }
                .getOrElse { State(text = it.message ?: "It did not work ($it)") }
            TwBridge.log("FirmwareBackup: ${_state.value.text}")
        }
    }

    private fun parts(): List<BackupPlan.Part> {
        val links = File("/dev/block/by-name").list().orEmpty().associateWith { runCatching { File("/dev/block/by-name/$it").canonicalPath }.getOrDefault("") }
        return BackupPlan.parts(links, File("/proc/partitions").readText())
    }

    private suspend fun copy(c: Context): String {
        if (UnitCommand.uid(c) != 0) error("Run the unit command test first. It must answer with full rights.")
        val parts = parts()
        if (parts.none { it.name == "system_tw" } || parts.none { it.name == "boot" }) error("The unit did not show its partitions. Nothing was copied.")
        val stick = File("/storage").listFiles()?.firstOrNull { it.name != "emulated" && it.name != "self" && it.usableSpace > 0 }
            ?: error("Insert a USB stick first.")
        val total = parts.sumOf { it.bytes }
        if (stick.usableSpace < total + (100L shl 20)) error("The stick needs ${(total shr 20) + 100} MB free.")
        // A name of its own: an earlier backup is never written over.
        val name = "MMI-original-firmware-" + java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
        val seen = File(stick, name)

        // The command runner may know the stick by another path than MMI does: the smallest partition finds out.
        val roots = listOf(stick.path, "/mnt/media_rw/${stick.name}")
        val root = roots.firstOrNull { r ->
            UnitCommand.makeFolder(c, "$r/$name")
            arrived(File(seen, "${parts[0].name}.img"), parts[0], 8) { UnitCommand.copyPartition(c, parts[0], "$r/$name/${parts[0].name}.img") }
        } ?: error("The unit could not write to the stick. Try one formatted as FAT32 or exFAT.")

        val list = StringBuilder()
        var before = 0L
        for ((i, p) in parts.withIndex()) {
            val f = File(seen, "${p.name}.img")
            val at = before
            val ok = arrived(f, p, 60, { now -> say("${i + 1} of ${parts.size}: ${p.name}, ${((at + now) * 100 / total)} %") }) {
                if (i > 0) UnitCommand.copyPartition(c, p, "$root/$name/${p.name}.img")
            }
            if (!ok) error("Stopped at ${p.name}: the copy is not complete. The unit itself was not changed.")
            say("${i + 1} of ${parts.size}: checking ${p.name}")
            val head = ByteArray(8192)
            RandomAccessFile(f, "r").use { it.read(head) }
            if (!BackupPlan.looksRight(p.name, head)) error("${p.name} does not look like the original. The backup cannot be used.")
            list.append(sha256(f)).append("  ").append(p.name).append(".img\n")
            before += p.bytes
        }
        File(seen, "SHA256SUMS.txt").writeText(list.toString())
        File(seen, "READ-ME.txt").writeText(
            "The original firmware of this unit, copied by MMI.\nKeep it safe and private: it belongs to this one unit and can hold its serial numbers and settings.\n" +
                "Your own data (partition UDISK) is not in it.\n",
        )
        UnitCommand.sync(c)
        return "Saved: ${parts.size} partitions, ${total shr 20} MB, folder $name. Copy it to a computer as well."
    }

    private fun say(t: String) { _state.value = State(running = true, text = t) }

    /** Runs [command] and waits until [f] has the full size; gives up after [patience] seconds without growth. */
    private suspend fun arrived(f: File, p: BackupPlan.Part, patience: Int, tell: (Long) -> Unit = {}, command: () -> Unit): Boolean {
        command()
        var last = -1L
        var still = 0
        while (still < patience) {
            val now = f.length()
            if (now == p.bytes) return true
            if (now > last) { last = now; still = 0 } else still++
            tell(now)
            delay(1000)
        }
        return false
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s ->
            val b = ByteArray(1 shl 20)
            while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
