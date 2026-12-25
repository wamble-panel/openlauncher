package com.openlauncher.app.util

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The unit's own command runner (car library message 40730), which the vendor's settings
 * app uses. Not known yet to accept MMI: [test] finds out by copying the runner's own
 * status page into MMI's folder, which changes nothing else and tells what rights it has.
 * Until that worked, nothing else is ever sent. The only other commands switch a vendor
 * app off or on, and copy a partition to a USB stick ([FirmwareBackup]).
 */
object UnitCommand {
    private const val RUN = 40730
    private fun prefs(c: Context) = c.getSharedPreferences("mmi_command", Context.MODE_PRIVATE)

    /** The user number the runner works as (0 = everything allowed), null = not tested or no answer. */
    fun uid(c: Context): Int? = prefs(c).getInt("uid", -1).takeIf { it >= 0 }

    /** Root, system and adb's user may switch apps off. */
    fun canSwitchApps(c: Context) = uid(c) in listOf(0, 1000, 2000)

    fun uidFrom(status: String): Int? = Regex("^Uid:\\s*(\\d+)", RegexOption.MULTILINE).find(status)?.groupValues?.get(1)?.toIntOrNull()

    /** The vendor apps send commands in two forms (3 and 1); [test] finds out which one answers MMI. */
    private fun send(command: String, form: Int) = CarCore.writeObject(RUN, form, 0, command)

    suspend fun test(c: Context): Int? = withContext(Dispatchers.IO) {
        val dir = File(Environment.getExternalStorageDirectory(), "MMI").apply { mkdirs() }
        val out = File(dir, "command-test.txt")
        var uid: Int? = null
        // The second name is the same folder, as system programs see it.
        val paths = listOf(out.path, "/data/media/0/MMI/${out.name}")
        for ((form, path) in listOf(3, 1).flatMap { f -> paths.map { f to it } }) {
            out.delete()
            if (!send("cp /proc/self/status $path", form)) break
            repeat(10) {
                if (uid == null) {
                    delay(200)
                    uid = runCatching { uidFrom(out.readText()) }.getOrNull()
                }
            }
            if (uid != null) {
                prefs(c).edit().putInt("form", form).apply()
                break
            }
        }
        prefs(c).edit().putInt("uid", uid ?: -1).apply()
        TwBridge.log("UnitCommand: test " + (uid?.let { "works, user $it" } ?: "no answer"))
        uid
    }

    fun switchCommand(pkg: String, on: Boolean): String? =
        if (!Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+").matches(pkg)) null
        else if (on) "pm enable $pkg" else "pm disable-user --user 0 $pkg"

    /** The vendor sends file work in form 3. All three only with full rights. */
    private fun sendFile(c: Context, command: String?) = command != null && uid(c) == 0 && send(command, 3)
    fun copyPartition(c: Context, p: BackupPlan.Part, to: String) = sendFile(c, copyCommand(p, to))
    fun makeFolder(c: Context, path: String) = sendFile(c, if (isOnStick("$path/")) "mkdir $path" else null)
    fun sync(c: Context) = sendFile(c, "sync")

    /** [homes] without MMI and Android's own stand-in: is [pkg] the only one left? */
    fun onlySpare(pkg: String, homes: Collection<String>, own: String): Boolean =
        homes.filter { it != own && it != "com.android.settings" }.distinct() == listOf(pkg)

    /** The only other home screen. It must stay: without it nothing opens if MMI ever fails. */
    fun isSpareHome(c: Context, pkg: String): Boolean = runCatching {
        val home = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
        onlySpare(pkg, c.packageManager.queryIntentActivities(home, 0).map { it.activityInfo.packageName }, c.packageName)
    }.getOrDefault(true)

    /** Switches an app off or on; true only when Android then reports it that way. */
    suspend fun switchApp(c: Context, pkg: String, on: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!on && isSpareHome(c, pkg)) return@withContext false
        if (!canSwitchApps(c) || !send(switchCommand(pkg, on) ?: return@withContext false, prefs(c).getInt("form", 3))) return@withContext false
        repeat(20) {
            delay(250)
            if (runCatching { c.packageManager.getApplicationInfo(pkg, 0).enabled }.getOrNull() == on) return@withContext true
        }
        false
    }
}

private fun isOnStick(path: String) = Regex("/(storage|mnt/media_rw)/(?!emulated|self)[A-Za-z0-9-]+/[A-Za-z0-9_./-]*").matches(path) && ".." !in path

/** Reads a partition into a file on a USB stick; null for anything else. */
internal fun copyCommand(p: BackupPlan.Part, to: String): String? =
    if (Regex("/dev/block/mmcblk0[a-z0-9]*").matches(p.device) && isOnStick(to) && to.endsWith(".img")) "dd if=${p.device} of=$to bs=1048576" else null
