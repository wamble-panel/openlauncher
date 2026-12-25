package com.openlauncher.app.util

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Does the whole "firmware-grade" tune-up from inside MMI, using root when the unit
 * has it (su already present — MMI can use root but cannot create it). Everything is
 * what the USB setup script does, so no laptop is needed on a rooted unit. Each step is
 * reversible; [undo] puts it back.
 */
object RootOptimize {
    const val MMI = "com.openlauncher.app"

    /** Vendor apps MMI fully replaces (the "safe" rows of the Vendor apps list). */
    private val SAFE_OFF = listOf(
        "com.dofun.variety", "com.dofun.carassistant.car", "com.dofun.dofunweather.main",
        "com.tw.video", "com.tw.video.theme", "com.dofun.market",
        "com.abupdate.fota_demo_iot", "com.ab2update.fota_demo_iot", "com.tw.bug.report", "com.ms.ms2160",
        // In this order: the first restarts the second.
        "com.tw.coreservice", "com.tw.core",
    )

    data class Status(val rooted: Boolean, val wifiAdbOn: Boolean, val optimized: Boolean)

    fun status(context: Context) = Status(
        rooted = Root.available(),
        wifiAdbOn = runCatching {
            @Suppress("PrivateApi")
            (Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, "service.adb.tcp.port") as String) == "5555"
        }.getOrDefault(false),
        optimized = context.getSharedPreferences("mmi_prefs", Context.MODE_PRIVATE).getBoolean("root_optimized", false),
    )

    /** Runs the tune-up. Returns the lines of what happened, for the screen. */
    suspend fun optimize(context: Context, enableWifiAdb: Boolean): List<String> = withContext(Dispatchers.IO) {
        if (!Root.available()) return@withContext listOf("No root on this unit — nothing changed.")
        val log = ArrayList<String>()
        fun step(label: String, cmd: String) {
            val ok = Root.run(cmd) != null
            log += (if (ok) "✓ " else "✗ ") + label
        }
        step("MMI compiled to native code", "cmd package compile -m speed -f $MMI")
        step("MMI kept as home", "cmd package set-home-activity $MMI/.MainActivity")
        step("MMI kept awake", "dumpsys deviceidle whitelist +$MMI")
        // The vendor's pop-ups go only where MMI has shown that it gets the same news.
        if (Climate.state.value.changedAt > 0) step("Vendor climate pop-up off", "settings put system AIR_POPUP_WINDOW 0")
        if (CarCore.data.value.doorsHeard) step("Vendor door pop-up off", "settings put system SYSTEM_DOOR2 1")
        step("Faster animations", "settings put global window_animation_scale 0.5; settings put global transition_animation_scale 0.5; settings put global animator_duration_scale 0.5")
        step("No idle Wi-Fi/BT scanning", "settings put global wifi_scan_always_enabled 0; settings put global ble_scan_always_enabled 0")
        var disabled = 0
        for (p in SAFE_OFF) if (!UnitCommand.isSpareHome(context, p) && Root.run("pm disable-user --user 0 $p") != null) disabled++
        log += "✓ Disabled $disabled vendor app(s)"
        if (enableWifiAdb) {
            // Turn adb on over the network so a laptop can connect with no cable (adb connect <ip>:5555).
            val ok = Root.run("setprop service.adb.tcp.port 5555; stop adbd; start adbd") != null
            log += (if (ok) "✓ Wi-Fi adb on (port 5555)" else "✗ Wi-Fi adb")
        }
        context.getSharedPreferences("mmi_prefs", Context.MODE_PRIVATE).edit().putBoolean("root_optimized", true).apply()
        log += listOf("", "Done. Restart the unit to finish.")
        log
    }

    suspend fun undo(context: Context): List<String> = withContext(Dispatchers.IO) {
        if (!Root.available()) return@withContext listOf("No root — nothing to undo.")
        val log = ArrayList<String>()
        Root.run("settings put system AIR_POPUP_WINDOW 1; settings put system SYSTEM_DOOR2 0")
        Root.run("settings put global window_animation_scale 1; settings put global transition_animation_scale 1; settings put global animator_duration_scale 1")
        Root.run("settings delete global wifi_scan_always_enabled; settings delete global ble_scan_always_enabled")
        var enabled = 0
        for (p in SAFE_OFF) if (Root.run("pm enable $p") != null) enabled++
        Root.run("cmd package compile --reset $MMI")
        context.getSharedPreferences("mmi_prefs", Context.MODE_PRIVATE).edit().putBoolean("root_optimized", false).apply()
        log += "✓ Restored vendor apps and settings ($enabled app(s)). Restart the unit."
        log
    }
}
