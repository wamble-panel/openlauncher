package com.openlauncher.app.util

import android.content.Context
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Packs the unit's car software for study: every app that came with the unit or belongs
 * to its makers, the car libraries, and a map of what each app offers (screens, services,
 * broadcasts). [DevUpload] packs and sends it one small zip at a time and notes what has
 * arrived, so nothing is packed or sent twice. Google's apps, web engines, theme overlays and apps the driver
 * installed are left out: nothing to learn there, and they are most of the size.
 */
object CarAppsExport {
    private val MAKERS = listOf("com.tw.", "com.dofun.", "com.zjinnova.", "com.unisound.", "com.szchoiceway.", "com.hcn.", "cn.cardoor.")
    private val LEAVE_OUT = listOf(
        "com.google.", "com.android.vending", "com.android.chrome", "com.android.webview", "com.facebook.",
        "android.overlay.", "android.auto_generated_rro", "com.android.theme.", "com.android.internal.", "com.openlauncher.",
    )

    /** Whether [pkg] is worth sending; [preinstalled] = it is part of the unit's system. */
    fun wanted(pkg: String, preinstalled: Boolean): Boolean = when {
        MAKERS.any { pkg.startsWith(it) } -> true
        LEAVE_OUT.any { pkg.startsWith(it) } -> false
        else -> preinstalled
    }

    private fun apps(context: Context): List<android.content.pm.ApplicationInfo> =
        context.packageManager.getInstalledApplications(0)
            .filter { wanted(it.packageName, it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0) }
            // The makers' own apps first: a send that is cut short has brought the best part.
            .sortedWith(compareBy({ a -> MAKERS.none { a.packageName.startsWith(it) } }, { it.packageName }))

    /** What every sent app offers: screens, services, broadcasts, providers, permissions. */
    private fun functions(context: Context, apps: List<android.content.pm.ApplicationInfo>): String = buildString {
        val pm = context.packageManager
        fun list(kind: String, items: Array<out android.content.pm.ComponentInfo>?) = items?.forEach {
            append("  ").append(kind).append(' ').append(it.name)
            if (it.exported) append("  [open to other apps]")
            if (!it.enabled) append("  [off]")
            append('\n')
        }
        apps.forEach { ai ->
            append("\n==== ").append(ai.packageName).append(" · ").append(ai.loadLabel(pm)).append(" · ").append(ai.sourceDir).append('\n')
            // Asked for one kind at a time: a big app's full answer can be too large for one call.
            fun info(flag: Int) = runCatching { pm.getPackageInfo(ai.packageName, flag or android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS) }.getOrNull()
            info(0)?.let { append("  version ").append(it.versionName).append('\n') }
            list("screen", info(android.content.pm.PackageManager.GET_ACTIVITIES)?.activities)
            list("service", info(android.content.pm.PackageManager.GET_SERVICES)?.services)
            list("receiver", info(android.content.pm.PackageManager.GET_RECEIVERS)?.receivers)
            list("provider", info(android.content.pm.PackageManager.GET_PROVIDERS)?.providers)
            info(android.content.pm.PackageManager.GET_PERMISSIONS)?.requestedPermissions?.forEach { append("  uses ").append(it).append('\n') }
        }
    }

    /** Loose files: the per-car data names CarInfoService uses for this car. */
    private val EXTRA_FILES = listOf(
        "/system/etc/CarServiceTheme.apk",
        "/system_tw/etc/CarServiceTheme.apk",
        "/sdcard/.ResourcePicture/Apk/CarServiceTheme.apk",
        // How this car's climate messages are laid out, and which car the unit is set to.
        "/system/etc/AirConditionTheme.apk",
        "/system_tw/etc/AirConditionTheme.apk",
        "/sdcard/.ResourcePicture/Apk/AirConditionTheme.apk",
        "/sdcard/.CarChoose",
        // The system side of the car library and the knob / key handling.
        "/system/framework/framework.jar",
        "/system/framework/services.jar",
    )
    // One zip holds about this much: small enough for GitHub, and little to redo after a break.
    internal const val PART_LIMIT = 15L * 1024 * 1024

    fun dir(context: Context) = File(context.filesDir, "reports").apply { mkdirs() }

    /** Native libraries the TW apps and services load. */
    private fun nativeLibs(): List<File> =
        listOf("/system/lib", "/system/lib64", "/vendor/lib", "/vendor/lib64", "/data/tw").map(::File)
            .flatMap { d -> d.listFiles()?.toList().orEmpty() }
            .filter { it.isFile && it.canRead() && it.name.endsWith(".so") && it.name.contains("tw", ignoreCase = true) && it.length() < 8L * 1024 * 1024 }

    /** A file, or one numbered piece of a big one. [state] changes when the file does. */
    class Piece(val entry: String, val file: File, val offset: Long, val length: Long, val state: String) {
        /** Its line in the list of what has already been sent. */
        val receipt: String get() = "$entry\t$state"
    }

    /** [file] in pieces of at most [limit] bytes; a small file is one piece under its own name. */
    internal fun pieces(path: String, file: File, firmware: String, limit: Long = PART_LIMIT): List<Piece> {
        val size = file.length()
        // Files of the system image often all carry the same date: the firmware's version tells them apart.
        val state = "$size:${file.lastModified()}:$firmware"
        if (size <= limit) return listOf(Piece(path, file, 0, size, state))
        return (0..(size - 1) / limit).map { i ->
            Piece("$path.%03d".format(java.util.Locale.US, i), file, i * limit, minOf(limit, size - i * limit), state)
        }
    }

    /** The pieces still to send, grouped into zips of about [limit] bytes, in order. */
    internal fun parts(all: List<Piece>, sent: Set<String>, limit: Long = PART_LIMIT): List<List<Piece>> {
        val out = ArrayList<ArrayList<Piece>>()
        var size = 0L
        for (p in all) {
            if (p.receipt in sent) continue
            if (out.isEmpty() || size + p.length > limit) { out += ArrayList<Piece>(); size = 0 }
            out.last() += p
            size += p.length
        }
        return out
    }

    /**
     * Writes one zip with a manifest (path, bytes, SHA-256 of each piece) and returns the pieces
     * that could not be read. Apps are already compressed, so they are only wrapped; the rest
     * gets the quickest compression. The zip is opened again and must hold what was written.
     */
    internal fun writePart(zip: File, pieces: List<Piece>): List<Piece> {
        val unreadable = ArrayList<Piece>()
        val manifest = StringBuilder("MMI export manifest (path, bytes, sha256)\n")
        var entries = 0
        ZipOutputStream(zip.outputStream().buffered(64 * 1024)).use { z ->
            val buf = ByteArray(64 * 1024)
            for (p in pieces) {
                val input = runCatching { java.io.RandomAccessFile(p.file, "r").also { it.seek(p.offset) } }.getOrNull()
                if (input == null) { unreadable += p; continue }
                input.use {
                    z.setLevel(if (p.file.name.endsWith(".apk")) java.util.zip.Deflater.NO_COMPRESSION else java.util.zip.Deflater.BEST_SPEED)
                    z.putNextEntry(ZipEntry(p.entry))
                    val sha = java.security.MessageDigest.getInstance("SHA-256")
                    var left = p.length
                    while (left > 0) {
                        val n = it.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) throw java.io.IOException("${p.entry} ended early")
                        z.write(buf, 0, n)
                        sha.update(buf, 0, n)
                        left -= n
                    }
                    z.closeEntry()
                    entries++
                    manifest.append(p.entry).append('\t').append(p.length).append('\t')
                        .append(sha.digest().joinToString("") { b -> "%02x".format(b) }).append('\n')
                }
            }
            z.putNextEntry(ZipEntry("manifest.txt"))
            z.write(manifest.toString().toByteArray())
            z.closeEntry()
            entries++
        }
        val found = ZipFile(zip).use { it.size() }
        if (found != entries) throw java.io.IOException("${zip.name}: $found of $entries entries readable")
        return unreadable
    }

    /** What the firmware build needs to know (partitions, boot services) and what each app offers. */
    fun writeReports(context: Context) {
        val out = dir(context)
        runCatching { File(out, "mmi-system.txt").writeText(systemReport()) }
        runCatching { File(out, "mmi-functions.txt").writeText(functions(context, apps(context))) }
    }

    /** Everything worth sending, the makers' own apps first. */
    fun collect(context: Context): List<Piece> {
        val firmware = android.os.Build.VERSION.INCREMENTAL.orEmpty()
        val files = ArrayList<Pair<String, File>>()
        apps(context).forEach { ai ->
            runCatching {
                val apks = listOf(ai.sourceDir) + (ai.splitSourceDirs?.toList() ?: emptyList())
                apks.forEachIndexed { i, p -> files += "apps/${ai.packageName}${if (i == 0) "" else ".split$i"}.apk" to File(p) }
                // Preinstalled apps often keep their code beside the APK in oat/<arch>/.
                File(ai.sourceDir).parentFile?.let { File(it, "oat") }?.walkTopDown()?.filter { it.isFile && it.canRead() }
                    ?.forEach { files += "apps/${ai.packageName}/oat/${it.parentFile?.name}/${it.name}" to it }
            }
        }
        EXTRA_FILES.map(::File).filter { it.isFile && it.canRead() }.forEach { f ->
            files += "files" + f.path to f
        }
        // The car library's native side, if readable.
        nativeLibs().filter { it.name.contains("twutil", ignoreCase = true) || it.name.startsWith("libtw") }
            .forEach { files += "lib/${it.parentFile?.name}/${it.name}" to it }
        // ZLink's saved CarPlay / Android Auto pairings and settings. Its APK is already
        // among the apps; its data lives in /data/data, so only a rooted unit can add it.
        packZLinkData(context)?.let { files += "zlink/zlink-data.tar" to it }
        return files.distinctBy { it.first }.flatMap { (path, file) -> pieces(path, file, firmware) }
    }

    /**
     * ZLink's own saved data (/data/data/com.zjinnova.zlink): CarPlay / Android Auto
     * pairings and settings, tarred into the cache for the export. Only root can read
     * /data/data, so this is null on a non-rooted unit (the APK still goes in the export).
     */
    private fun packZLinkData(context: Context): File? {
        if (!Root.available()) return null
        val tar = File(context.cacheDir, "zlink-data.tar")
        val ok = Root.run(
            "tar -cf '${tar.absolutePath}' -C /data/data ${PhoneLink.PKG} 2>/dev/null; chmod 644 '${tar.absolutePath}'",
            requireSuccess = false,
        ) != null
        return if (ok && tar.isFile && tar.length() > 0) tar else { tar.delete(); null }
    }

    /**
     * Facts about the unit's system for building MMI's firmware: build properties,
     * partitions and mounts, CPU / memory, which services start at boot (init .rc
     * files) and which apps are preinstalled where. No personal data.
     */
    private fun systemReport(): String = buildString {
        fun section(title: String, body: () -> String) {
            append("\n==== ").append(title).append(" ====\n")
            append(runCatching(body).getOrElse { "(not readable: ${it.message})" }).append('\n')
        }
        for (f in listOf("/system/build.prop", "/vendor/build.prop", "/product/build.prop", "/odm/etc/build.prop")) {
            section(f) { File(f).readLines().filter { !it.contains("serial", true) && !it.contains("fingerprint", true) }.joinToString("\n") }
        }
        for (f in listOf("/proc/partitions", "/proc/mounts", "/proc/cpuinfo", "/proc/meminfo", "/proc/version", "/proc/cmdline")) {
            section(f) { File(f).readText().lines().filter { !it.contains("serial", true) }.joinToString("\n") }
        }
        section("/dev/block/by-name") {
            listOf("/dev/block/by-name", "/dev/block/platform").map(::File).flatMap { d -> d.walkTopDown().maxDepth(3).toList() }
                .joinToString("\n") { it.path + (runCatching { " -> " + it.canonicalPath }.getOrDefault("")) }
        }
        // Hardware mappings for the reverse-camera handshake: the reverse-gear trigger
        // (sysfs), the sound-card and USB device nodes, and the live unix sockets.
        // /proc/net/unix usually needs root, so it may read back "(not readable)".
        section("/sys/class/car_reverse") {
            File("/sys/class/car_reverse").walkTopDown().maxDepth(2)
                .joinToString("\n") { it.path + runCatching { " -> " + it.canonicalPath }.getOrDefault("") }
        }
        for (dir in listOf("/dev/snd", "/dev/bus/usb")) {
            section(dir) { File(dir).walkTopDown().maxDepth(3).joinToString("\n") { it.path } }
        }
        section("/proc/net/unix") { File("/proc/net/unix").readText() }
        for (dir in listOf("/system/etc/init", "/vendor/etc/init", "/system/etc/init/hw", "/odm/etc/init", "/product/etc/init")) {
            File(dir).listFiles()?.filter { it.name.endsWith(".rc") }?.sortedBy { it.name }?.forEach { rc ->
                section(rc.path) { rc.readText() }
            }
        }
        section("init.*.rc in /") { File("/").listFiles()?.filter { it.name.endsWith(".rc") }?.joinToString("\n") { it.name + "\n" + runCatching { it.readText() }.getOrDefault("(not readable)") } ?: "" }
        for (dir in listOf("/system/app", "/system/priv-app", "/vendor/app", "/vendor/priv-app", "/product/app", "/product/priv-app", "/system/framework")) {
            section(dir) { File(dir).listFiles()?.sortedBy { it.name }?.joinToString("\n") { it.name } ?: "(empty)" }
        }
        section("native libraries named tw / mcu / can / bt") {
            listOf("/system/lib", "/system/lib64", "/vendor/lib", "/vendor/lib64").map(::File)
                .flatMap { d -> d.listFiles()?.toList().orEmpty() }
                .filter { f -> listOf("tw", "mcu", "can", "bt", "goc", "uart", "audio").any { f.name.contains(it, true) } }
                .joinToString("\n") { "${it.path} ${it.length()}" }
        }
    }
}
