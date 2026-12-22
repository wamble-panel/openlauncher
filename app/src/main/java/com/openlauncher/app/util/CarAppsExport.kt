package com.openlauncher.app.util

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Packs the unit's car software for study: every app that came with the unit or belongs
 * to its makers, the car libraries, and a map of what each app offers (screens, services,
 * broadcasts). Zips stay small enough for GitHub and land in MMI's reports folder, which
 * [DevUpload] sends. Google's apps, web engines, theme overlays and apps the driver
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
        "/sdcard/.ResourcePicture/Apk/CarServiceTheme.apk",
        // The system side of the car library and the knob / key handling.
        "/system/framework/framework.jar",
        "/system/framework/services.jar",
    )
    // GitHub's web upload takes files up to 25 MB: parts stay well below that.
    private const val PART_LIMIT = 20L * 1024 * 1024
    private const val CHUNK = 15L * 1024 * 1024

    fun dir(context: Context) = File(context.filesDir, "reports").apply { mkdirs() }

    /** Native libraries the TW apps and services load. */
    private fun nativeLibs(): List<File> =
        listOf("/system/lib", "/system/lib64", "/vendor/lib", "/vendor/lib64", "/data/tw").map(::File)
            .flatMap { d -> d.listFiles()?.toList().orEmpty() }
            .filter { it.isFile && it.canRead() && it.name.endsWith(".so") && it.name.contains("tw", ignoreCase = true) && it.length() < 8L * 1024 * 1024 }

    /** Builds the zips; returns their names, or null if nothing could be read. */
    suspend fun export(context: Context, onProgress: (String) -> Unit): List<String>? = withContext(Dispatchers.IO) {
        val out = dir(context)
        out.listFiles { f -> f.name.startsWith("mmi-car-apps") }?.forEach { it.delete() }
        val apps = apps(context)
        val files = ArrayList<Pair<String, File>>()
        apps.forEach { ai ->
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
        // in PACKAGES; its data lives in /data/data, so only a rooted unit can add it.
        val zlinkData = packZLinkData(context)
        if (zlinkData != null) files += "zlink/zlink-data.tar" to zlinkData
        // What the firmware build needs to know: partitions, boot-time services, build.
        runCatching { File(out, "mmi-system.txt").writeText(systemReport()) }
        runCatching { File(out, "mmi-functions.txt").writeText(functions(context, apps)) }
        if (files.isEmpty()) return@withContext null
        // The zips wait on the unit until they are sent: never fill its storage up.
        val mb = files.sumOf { it.second.length() } / (1024 * 1024)
        val free = out.usableSpace / (1024 * 1024)
        if (free < mb + 200) throw java.io.IOException("needs ${mb + 200} MB free on the unit, there are $free MB")

        val names = ArrayList<String>()
        var part = 0
        var zip: ZipOutputStream? = null
        var current: File? = null
        var entries = 0
        // Every finished zip is opened again and must hold exactly what was written.
        fun closeAndCheck() {
            val z = zip ?: return
            z.close()
            val f = current ?: return
            val found = java.util.zip.ZipFile(f).use { it.size() }
            if (found != entries) throw java.io.IOException("${f.name}: $found of $entries entries readable")
        }
        fun next() {
            closeAndCheck()
            part++
            current = File(out, "mmi-car-apps-$part.zip").also { names += it.name }
            zip = ZipOutputStream(current!!.outputStream().buffered())
            entries = 0
        }
        // A write error stops the export: a half-written entry would leave a broken zip.
        fun add(name: String, write: (java.io.OutputStream) -> Unit) {
            zip!!.putNextEntry(ZipEntry(name))
            write(zip!!)
            zip!!.closeEntry()
            zip!!.flush()
            entries++
        }
        // What went in (size and SHA-256 of each original file) and what could not be read.
        val manifest = StringBuilder("MMI export manifest (path, bytes, sha256)\n")
        val skipped = ArrayList<String>()
        next()
        files.forEachIndexed { i, (path, file) ->
            withContext(Dispatchers.Main) { onProgress("Packing ${i + 1} of ${files.size} ($mb MB)…") }
            val size = file.length()
            if (size > PART_LIMIT) {
                // Too big for one upload: split into numbered pieces, each in its own zip.
                file.inputStream().use { input ->
                    var piece = 0
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (entries > 0) next()
                        var written = 0L
                        var ended = false
                        add("$path.%03d".format(piece)) { o ->
                            while (written < CHUNK) {
                                val n = input.read(buf, 0, minOf(buf.size.toLong(), CHUNK - written).toInt())
                                if (n < 0) { ended = true; break }
                                o.write(buf, 0, n)
                                written += n
                            }
                        }
                        piece++
                        if (ended || written < CHUNK) break
                    }
                }
                next()
            } else {
                // Start a new part when this file would push the current one over the limit.
                val input = runCatching { file.inputStream() }.getOrNull()
                if (input == null) {
                    skipped += path
                    return@forEachIndexed
                }
                if (entries > 0 && current!!.length() + size > PART_LIMIT) next()
                add(path) { o -> input.use { it.copyTo(o) } }
            }
        }
        closeAndCheck()
        files.forEach { (path, file) ->
            if (path !in skipped) manifest.append(path).append('\t').append(file.length()).append('\t')
                .append(runCatching { AppUpdater.sha256(file) }.getOrDefault("?")).append('\n')
        }
        if (skipped.isNotEmpty()) manifest.append("\nNot readable, left out:\n").append(skipped.joinToString("\n")).append('\n')
        File(out, "mmi-export-manifest.txt").writeText(manifest.toString())
        // The raw ZLink tar is now inside the zip parts; don't leave it to upload loose.
        zlinkData?.delete()
        names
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
