package com.openlauncher.app.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Car data from the unit's Car Info Service (com.tw.carinfoservice), the same open
 * service the vendor's CarMate app uses: speed, rpm, battery, outside temperature,
 * steering angle, handbrake, headlights and indicators. Spoken to with plain Binder
 * transactions (no vendor code), see the protocol notes, section 24.
 */
object CarInfoLink {
    private const val SERVICE = "com.tw.carinfoservice.CarServiceAidl"
    private const val CALLBACK = "com.tw.carinfoservice.CarServiceCallBack"

    private val _info = MutableStateFlow(CarInfo())
    val info: StateFlow<CarInfo> = _info
    @Volatile var connected = false
        private set
    private var service: IBinder? = null
    private var bound = false

    // The service calls this for every value; it drops a callback that ever throws, so
    // every code is answered and nothing escapes.
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(CALLBACK)
                return true
            }
            runCatching {
                data.enforceInterface(CALLBACK)
                when (code) {
                    1 -> data.readFloat().let { v ->
                        set { it.copy(voltage = v) }
                        // The CAN box's own values come first; the car service fills in on other cars.
                        if (CarCore.data.value.voltage == null) CarWarnings.reading(WarningRules.Kind.BATTERY, v)
                    }
                    2 -> data.readInt().let { v -> set { it.copy(headlights = v != 0) } }
                    11 -> data.readInt().let { v -> set { it.copy(handbrake = v != 0) } }
                    12 -> if (data.readInt() != 0) set { it.copy(indicator = -1) } else set { if (it.indicator == -1) it.copy(indicator = 0) else it }
                    13 -> if (data.readInt() != 0) set { it.copy(indicator = 1) } else set { if (it.indicator == 1) it.copy(indicator = 0) else it }
                    14 -> if (data.readInt() != 0) set { it.copy(indicator = 2) } else set { if (it.indicator == 2) it.copy(indicator = 0) else it }
                    15 -> data.readInt().let { v -> LiveSpeed.heard(v); set { it.copy(speedKmh = v) } }
                    16 -> data.readInt().let { v -> set { it.copy(rpm = v) } }
                    18 -> data.readFloat().let { v -> set { it.copy(outsideC = v) } }
                    60 -> data.readInt().let { v -> set { it.copy(steering = v) } }
                    // Items for this car (CarServiceTheme): odometer, range, average and
                    // instant fuel use, tyre pressures. -1 means not reported.
                    // (64 is the reading when the service started, sent right after 4: not the total now.)
                    4 -> data.readFloat().takeIf { it >= 0 }.let { v -> set { it.copy(odometer = v) } }
                    5 -> data.readFloat().takeIf { it >= 0 }.let { v ->
                        set { it.copy(range = v) }
                        if (CarCore.data.value.rangeKm == null) CarWarnings.reading(WarningRules.Kind.RANGE, v)
                    }
                    6 -> data.readFloat().takeIf { it >= 0 }.let { v -> set { it.copy(avgFuel = v) } }
                    7 -> data.readFloat().takeIf { it >= 0 }.let { v -> set { it.copy(instantFuel = v) } }
                    37, 38, 39, 40 -> {
                        val v = data.readFloat().takeIf { it >= 0 }
                        val unit = runCatching { data.readString() }.getOrNull()
                        set { it.copy(tyres = it.tyres.toMutableList().also { t -> t[code - 37] = v }, tyreUnit = unit ?: it.tyreUnit) }
                        if (CarCore.data.value.tyresKpa == null) CarWarnings.reading(WarningRules.Kind.TYRE, CarWarnings.kpa(v, unit), code - 37)
                    }
                }
            }
            runCatching { reply?.writeNoException() }
            return true
        }
    }

    private fun set(change: (CarInfo) -> CarInfo) = synchronized(this) { _info.value = change(_info.value) }

    /** What MMI heard from the car itself; the same values the vendor service passes on. */
    internal fun direct(change: (CarInfo) -> CarInfo?) = synchronized(this) { change(_info.value)?.let { _info.value = it } }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder) {
            service = binder
            connected = call(1) { it.writeStrongBinder(callback) }
            // Speed / rpm only stream while a page shows them (see stream()).
            if (streaming) call(47) else call(46)
            call(3)    // send every current value now
            TwBridge.log("CarInfoLink: " + if (connected) "connected" else "register refused")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            connected = false
        }
    }

    private fun call(code: Int, write: (Parcel) -> Unit = {}): Boolean {
        val b = service ?: return false
        val p = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            p.writeInterfaceToken(SERVICE)
            write(p)
            b.transact(code, p, r, 0)
            r.readException()
            true
        } catch (e: Exception) {
            false
        } finally {
            p.recycle(); r.recycle()
        }
    }

    @Volatile private var streaming = false

    /**
     * Speed and rpm many times a second only while a page shows them (Car information,
     * map): otherwise the car service, the binder and MMI would wake for nothing.
     */
    fun stream(on: Boolean) {
        if (streaming == on) return
        streaming = on
        // Without the vendor service MMI asks the car itself, the same way.
        if (!call(if (on) 47 else 46)) CarCore.streamSpeed(on)
    }

    fun start(context: Context) {
        if (bound) return
        bound = runCatching {
            context.applicationContext.bindService(
                Intent("com.tw.carinfoservice.CarService.Bind").setPackage("com.tw.carinfoservice"),
                conn, Context.BIND_AUTO_CREATE,
            )
        }.getOrDefault(false)
        if (!bound) {
            TwBridge.log("CarInfoLink: Car Info Service not there, MMI reads the car itself")
            CarCore.streamSpeed(streaming)
        }
    }
}

/**
 * The vendor's command service (com.tw.service.xt CommandService), open to all apps.
 * MMI uses its "twdata" relay for amplifier settings it cannot send itself (balance,
 * fader, subwoofer, loudness), see the protocol notes, sections 2.5 and 23.5.
 */
object VendorCommand {
    private const val DESCRIPTOR = "com.tw.service.xt.aidl.ITWCommandAidl"
    private const val EXTENDED_INTERFACE = 67
    private var service: IBinder? = null
    private var bound = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder) { service = binder }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
    }

    fun start(context: Context) {
        if (bound) return
        bound = runCatching {
            context.applicationContext.bindService(
                Intent("com.tw.service.xt.CommandService.Bind").setClassName("com.tw.service.xt", "com.tw.service.xt.CommandService"),
                conn, Context.BIND_AUTO_CREATE,
            )
        }.getOrDefault(false)
    }

    val available: Boolean get() = service != null

    fun extended(bundle: Bundle): Boolean {
        val b = service ?: return false
        val p = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            p.writeInterfaceToken(DESCRIPTOR)
            p.writeInt(1)
            bundle.writeToParcel(p, 0)
            b.transact(EXTENDED_INTERFACE, p, r, 0)
            r.readException()
            true
        } catch (e: Exception) {
            false
        } finally {
            p.recycle(); r.recycle()
        }
    }

    /** write(what, type, value) on the MCU; the value travels as the length of a zero array. */
    fun twdata(what: Int, type: Int, value: Int): Boolean = extended(Bundle().apply {
        putString("project", "twdata")
        putInt("what", what)
        putByte("type", type.toByte())
        putByteArray("data", ByteArray(value.coerceIn(0, 255)))
    })
}

/**
 * Balance, fader, subwoofer and loudness on the unit's amplifier (MCU message 257).
 * Index pairs depend on the sound chip: Rohm uses 42 / 43, every other chip 6 / 7
 * (range 0..18, 9 = centre). MMI keeps its own copy of the values, corrected whenever
 * the chip reports what is really set.
 */
object Amplifier {
    private const val AUDIO = 257
    private fun prefs(c: Context) = c.getSharedPreferences("mmi_amp", Context.MODE_PRIVATE)

    /** "rohm", "other", or "auto" (until known: Rohm on TS10S firmware, else other). */
    fun chip(c: Context): String = prefs(c).getString("chip", null) ?: SoundChip.type?.let { if (it == RohmEq.ROHM) "rohm" else "other" } ?: run {
        val v = runCatching {
            @Suppress("PrivateApi")
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "ro.systemtw.version") as String
        }.getOrDefault("")
        if (v.startsWith("TS10S") || v.contains("V13")) "rohm" else "other"
    }

    fun setChip(c: Context, chip: String) = prefs(c).edit().putString("chip", chip).apply()

    fun balance(c: Context) = prefs(c).getInt("balance", 9)
    fun fader(c: Context) = prefs(c).getInt("fader", 9)

    private var sentAt = -10_000L

    /** Where the chip's report holds fader and balance, or null for a chip MMI cannot read. */
    internal fun reported(b: ByteArray, type: Int?): Pair<Int, Int>? {
        val at = when (type) { RohmEq.ROHM -> 42; TwelveBandEq.TYPE -> 6; else -> return null }
        if (b.size < at + 2) return null
        val f = b[at].toInt()
        val x = b[at + 1].toInt()
        return if (f in 0..18 && x in 0..18) f to x else null
    }

    /** The chip's own report: what is really set, also when another app set it. */
    fun heard(b: ByteArray, type: Int?) {
        val c = app ?: return
        // A report from before MMI's own change must not undo it on the screen.
        if (android.os.SystemClock.elapsedRealtime() - sentAt < 1500) return
        val (f, x) = reported(b, type) ?: return
        if (f != fader(c) || x != balance(c)) prefs(c).edit().putInt("balance", x).putInt("fader", f).apply()
    }

    private var app: Context? = null
    fun init(c: Context) { app = c.applicationContext }

    private fun send(index: Int, value: Int): Boolean =
        CarCore.write(AUDIO, index, value) || VendorCommand.twdata(AUDIO, index, value)

    /** x: 0 left … 18 right; y: 0 front … 18 rear. */
    fun setBalanceFader(c: Context, x: Int, y: Int): Boolean {
        val bx = x.coerceIn(0, 18)
        val fy = y.coerceIn(0, 18)
        prefs(c).edit().putInt("balance", bx).putInt("fader", fy).apply()
        sentAt = android.os.SystemClock.elapsedRealtime()
        val rohm = chip(c) == "rohm"
        val a = send(if (rohm) 43 else 7, bx)
        val b = send(if (rohm) 42 else 6, fy)
        return a && b
    }
}

/**
 * The unit's CarPlay / Android Auto engine (ZLink / Tlink5), driven the way the vendor
 * apps drive it: started at power-on, given the call, voice and music keys, and listened to
 * for its connection state. It always runs full screen (its screens cannot be resized), so
 * Home brings MMI back while it stays connected.
 */
object PhoneLink {
    const val PKG = "com.zjinnova.zlink"
    private const val CODE = "com.zjinnova.android.zlink.features"

    private val _status = MutableStateFlow(PhoneLinkState())
    val status: StateFlow<PhoneLinkState> = _status
    private lateinit var app: Context
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val rule = AutoOpenRule()
    /** ZLink's screen was opened and MMI has not been in front since. */
    private var inFront = false
    private fun now() = android.os.SystemClock.elapsedRealtime()
    private fun prefs() = app.getSharedPreferences("mmi_prefs", Context.MODE_PRIVATE)

    fun installed(c: Context) = runCatching { c.packageManager.getPackageInfo(PKG, 0); true }.getOrDefault(false)

    /** Listens first, then starts the background engine, so an early message is not missed. */
    fun startEngine(c: Context) {
        if (!installed(c)) return
        app = c.applicationContext
        listen()
        runCatching {
            app.sendBroadcast(Intent("zjinnova.intent.action.START_ZLINK_SERVICE").setPackage(PKG).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES))
        }
        runCatching {
            app.startForegroundService(Intent("zjinnova.android.intent.action.ZLINK_SERVICE").setComponent(ComponentName(PKG, "$CODE.service.DaemonService")))
        }.onFailure { TwBridge.log("ZLINK service start: $it") }
        runCatching { app.sendBroadcast(Intent("com.zjinnova.zlink.action.POWER_ON").setPackage(PKG)) }
    }

    /** Opens the phone's screen by itself, but never over the reverse camera or a call: after it, if still connected. */
    private fun openWhenSafe(left: Int = 180) {
        if (!_status.value.connected || inFront || left == 0) return
        if (TwBridge.reversing.value || TwBridge.call.value.state != TwBridge.CallState.NONE) main.postDelayed({ openWhenSafe(left - 1) }, 1000)
        else open(app)
    }

    private var listening = false
    private val seen = HashSet<String>()

    private fun listen() {
        if (listening) return
        listening = true
        restore()
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context, i: Intent) {
                val st = i.getStringExtra("status")
                // The first message of each kind goes to the log with all its fields, to learn what this ZLink sends.
                if (seen.size < 40 && seen.add(st ?: "-")) TwBridge.log("ZLINK first $st: " + runCatching {
                    i.extras?.keySet()?.sorted()?.joinToString { k -> "$k=${i.extras?.get(k)}" }
                }.getOrNull())
                if (st != null) onStatus(st, i.getStringExtra("phoneMode") ?: i.getStringExtra("phoneType"))
            }
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                app, receiver, android.content.IntentFilter().apply { addAction(PKG); addAction("com.suding.speedplay") },
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
            )
        }
    }

    private fun onStatus(st: String, mode: String?) {
        val before = _status.value
        val after = before.after(st, mode)
        _status.value = after
        TwBridge.log("ZLINK status=$st mode=$mode")
        if (before.connected != after.connected || before.mode != after.mode) save(after)
        when (st) {
            "CONNECTED" -> {
                // Keeps the Bluetooth assistant quiet beside Siri / Google Assistant.
                TwBridge.phoneLinked()
                main.removeCallbacks(dayNight)
                main.postDelayed(dayNight, 1000)
                if (!before.connected && autoOpen(app) && rule.mayOpen(now())) openWhenSafe()
            }
            "DISCONNECT" -> {
                rule.onLost(now())
                // ZLink's own page would stay in front: back to MMI, unless the phone is there again.
                if (inFront) main.postDelayed({ if (!_status.value.connected && inFront && !TwBridge.reversing.value) showMmi() }, 3000)
            }
            "MAIN_PAGE_SHOW" -> if (!CarCore.screensInFront) inFront = true
            // Wireless CarPlay begins with a Bluetooth connection, which may have taken the speakers.
            "MAIN_AUDIO_START" -> main.postDelayed({ if (_status.value.audio) CarCore.leaveBluetooth() }, 500)
        }
    }

    /** MMI's own screens came to the front. */
    fun onMmiShown() {
        if (inFront && _status.value.connected) rule.onLeft(now())
        inFront = false
    }

    private fun showMmi() {
        inFront = false
        runCatching { app.startActivity(Intent(app, com.openlauncher.app.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** Night or day colours on the phone's screen. The unit only says so when it changes, not when a phone connects. */
    private val dayNight = Runnable {
        if (!_status.value.connected) return@Runnable
        val at = com.openlauncher.app.map.NavigationEngine.lastPlace(app) ?: doubleArrayOf(30.0444, 31.2357)
        val night = com.openlauncher.app.map.Sun.isNight(at[0], at[1], System.currentTimeMillis())
        val action = "com.zjinnova.zlink.action." + if (night) "OUT_DARK_START" else "OUT_DARK_STOP"
        runCatching { app.sendBroadcast(Intent(action).setPackage(PKG)) }
    }

    // ZLink cannot be asked whether a phone is connected. After an MMI restart (an update) the
    // last word still counts, as long as the unit has not started again since.
    private fun boot() = android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
    private fun save(s: PhoneLinkState) =
        prefs().edit().putString("phonelink_last", if (s.connected) "${boot()}|${s.mode.orEmpty()}" else null).apply()
    private fun restore() {
        val last = prefs().getString("phonelink_last", null)?.split('|') ?: return
        if (last.size == 2 && boot() >= 0 && last[0] == boot().toString())
            _status.value = PhoneLinkState(connected = true, mode = last[1].takeIf { it.isNotEmpty() })
    }

    /** Settings › General: open CarPlay / Android Auto by itself when the phone connects. */
    fun autoOpen(c: Context) = c.getSharedPreferences("mmi_prefs", Context.MODE_PRIVATE).getBoolean("phonelink_auto", true)
    fun setAutoOpen(c: Context, on: Boolean) = c.getSharedPreferences("mmi_prefs", Context.MODE_PRIVATE).edit().putBoolean("phonelink_auto", on).apply()

    /** Android lets MMI open a screen while another app is in front only with "Display over other apps". */
    fun mayOpenOverApps(c: Context) = android.provider.Settings.canDrawOverlays(c)

    /** Opens the phone's screen: ZLink goes on to CarPlay or Android Auto by itself. */
    fun open(c: Context): Boolean {
        val i = c.packageManager.getLaunchIntentForPackage(PKG) ?: return false
        return runCatching { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); inFront = true; true }.getOrDefault(false)
    }

    /** A function for the phone: 5 answer, 6 hang up / reject, 1500 voice assistant. */
    fun function(c: Context, code: Int) {
        val launch = c.packageManager.getLaunchIntentForPackage(PKG)?.component ?: return
        val i = Intent(PKG).setPackage(PKG)
            .putExtra("command", "REQ_SPEC_FUNC_CMD")
            .putExtra("specFuncCode", code)
        if (launch.className == "com.suding.speedplay.ui.MainActivity") {
            i.component = ComponentName(PKG, "com.texustek.speedplay.broadcast.VendorBroadcastReceiver")
        }
        runCatching { c.sendBroadcast(i) }
    }
    const val ANSWER = 5
    const val HANG_UP = 6
    const val VOICE = 1500

    /** The call belongs to the linked phone, not to Bluetooth: only one side may be told to answer or end it. */
    fun ownsCall(): Boolean = _status.value.inCall && TwBridge.call.value.state == TwBridge.CallState.NONE

    /** Next, previous, play / pause for the music the phone plays through ZLink. False when it has none. */
    fun mediaKey(code: Int): Boolean {
        val s = _status.value
        if (!s.connected || !(s.audio || s.hadAudio)) return false
        for (action in intArrayOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) runCatching {
            app.sendBroadcast(
                Intent(Intent.ACTION_MEDIA_BUTTON).setComponent(ComponentName(PKG, "$CODE.broadcast.MediaButtonReceiver"))
                    .putExtra(Intent.EXTRA_KEY_EVENT, android.view.KeyEvent(action, code)),
            )
        }
        return true
    }
}
