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
 * app off or on.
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
