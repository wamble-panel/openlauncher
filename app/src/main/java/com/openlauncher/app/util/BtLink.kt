package com.openlauncher.app.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.os.Message
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * MMI as the unit's Bluetooth phone: calls, ringing, phone book, call lists, music and
 * pairing, straight to the Bluetooth module through the car library (channel 8). Only while
 * the original Bluetooth app is off; if the module then stays silent, that app is switched
 * back on by itself, so the car is never left without calls.
 */
object BtLink {
    const val PKG = "com.tw.bt"
    private const val CHANNEL = 8
    private const val SPEED = 115200
    private val IDS = shortArrayOf(262, 267, 274, 513, 515, 769, 1296, 40456.toShort(), 40477.toShort())

    /** Fresh each time the link opens, so nothing from the test is taken for current. */
    var model = BtModel()
        private set
    /** True while MMI does the original Bluetooth app's job. */
    @Volatile var active = false
        private set

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private var tw: Any? = null
    private var heard = 0
    private var ringer: MediaPlayer? = null

    private fun prefs() = app.getSharedPreferences("mmi_btlink", Context.MODE_PRIVATE)
    /** The module has answered MMI once ([test]): only then may the original app be switched off. */
    fun tested(c: Context): Boolean = c.getSharedPreferences("mmi_btlink", Context.MODE_PRIVATE).getBoolean("heard", false)

    /** At start-up: takes over when the original app is installed but switched off. */
    fun init(context: Context) {
        app = context.applicationContext
        val enabled = runCatching { app.packageManager.getApplicationInfo(PKG, 0).enabled }.getOrNull() ?: return
        if (enabled) return
        start()
        main.postDelayed(silent, 90_000)
    }

    /** The module never spoke: give Bluetooth back to the original app. */
    private val silent = Runnable {
        if (active && heard == 0) CoroutineScope(Dispatchers.Main).launch { giveBack("no answer from the Bluetooth module") }
    }

    // ── Taking over and giving back ────────────────────────

    /**
     * Listens on the Bluetooth channel for a few seconds next to the original app, as the
     * unit's own radio and music apps do, and asks only for the unit's Bluetooth name.
     */
    suspend fun test(c: Context): Map<String, Any?> {
        app = c.applicationContext
        if (active) return mapOf("ok" to (heard > 0), "phone" to model.phoneName)
        heard = 0
        val problem = open()
        if (problem != null) return mapOf("ok" to false, "problem" to problem)
        write(30)
        write(8)
        repeat(12) { if (heard < 2) delay(500) }
        val ok = heard > 0
        close()
        if (ok) prefs().edit().putBoolean("heard", true).apply()
        TwBridge.log("BT test: ${if (ok) "answers, $heard messages" else "silent"}")
        return mapOf("ok" to ok, "phone" to model.phoneName)
    }

    /** Switches the original app off and does its job. False when that failed; then nothing has changed. */
    suspend fun takeOver(c: Context): Boolean {
        app = c.applicationContext
        if (!tested(c) || TwBridge.call.value.state != TwBridge.CallState.NONE) return false
        if (!UnitCommand.switchApp(c, PKG, false)) return false
        heard = 0
        start()
        repeat(40) { if (heard == 0) delay(500) }
        if (heard > 0) return true
        giveBack("no answer from the Bluetooth module")
        return false
    }

    suspend fun giveBack(why: String): Boolean {
        TwBridge.log("BT given back to the original app: $why")
        stop()
        val ok = UnitCommand.switchApp(app, PKG, true)
        if (ok) runCatching { app.startService(Intent().setComponent(ComponentName(PKG, "com.tw.bt.ATBluetoothService"))) }
        return ok
    }

    private fun start() {
        if (active) return
        val problem = open()
        if (problem != null) { TwBridge.log("BT not taken over: $problem"); return }
        active = true
        // The questions the original app asks when it starts.
        write(267, 255)
        write(262, 255)
        write(8)
        write(3, 3)
        write(30)
        write(32)
        write(1296, 255)
        write(515, 255)
        write(274, 255)
        write(769, 255)
        TwBridge.log("BT taken over by MMI")
    }

    private fun stop() {
        main.removeCallbacks(silent)
        main.removeCallbacks(askLists)
        ring(false)
        active = false
        close()
    }

    private fun open(): String? {
        if (tw != null) return null
        return runCatching {
            val cls = Class.forName("android.tw.john.TWUtil")
            val int = Int::class.javaPrimitiveType
            val util = cls.getConstructor(int).newInstance(CHANNEL)
            val opened = cls.getMethod("open", ShortArray::class.java, int).invoke(util, IDS, SPEED) as Int
            if (opened != 0) return "refused ($opened)"
            cls.getMethod("start").invoke(util)
            val handler = object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(m: Message) { runCatching { onMessage(m) } }
            }
            cls.getMethod("addHandler", String::class.java, Handler::class.java).invoke(util, "mmi-bt", handler)
            model = BtModel()
            tw = util
            null
        }.getOrElse { e -> ((e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e).javaClass.simpleName }
    }

    private fun close() {
        val util = tw ?: return
        tw = null
        runCatching { util.javaClass.getMethod("removeHandler", String::class.java).invoke(util, "mmi-bt") }
        runCatching { util.javaClass.getMethod("stop").invoke(util) }
        runCatching { util.javaClass.getMethod("close").invoke(util) }
    }

    private var writer: java.lang.reflect.Method? = null
    private fun write(what: Int, arg1: Int = 0, arg2: Int = 0, text: String? = null): Boolean {
        val util = tw ?: return false
        return runCatching {
            val int = Int::class.javaPrimitiveType
            val any = Any::class.java
            val m = writer ?: util.javaClass.getMethod("write", int, int, int, any, any).also { writer = it }
            m.invoke(util, what, arg1, arg2, text, null)
            true
        }.getOrElse { e -> TwBridge.log("BT write $what failed: $e"); false }
    }

    // ── Messages ───────────────────────────────────────────

    private val logged = HashMap<Int, Int>()

    private fun onMessage(m: Message) {
        val msg = toMsg(m)
        // Only the module's own numbers prove it answers; the car's messages come on any channel.
        if (m.what < 256) heard++
        // Numbers only: names, songs and phone numbers stay out of the log.
        val n = logged.getOrDefault(m.what, 0)
        if (n < 4) {
            logged[m.what] = n + 1
            TwBridge.log("BT what=${m.what} arg1=${m.arg1} arg2=${m.arg2} text=${msg.text?.length ?: "-"}/${msg.text2?.length ?: "-"}")
        }
        val out = model.on(msg)
        // While only testing, nothing is sent or shown: the original app is still in charge.
        if (!active) return
        out.forEach(::act)
        // The wheel's phone buttons with the phone on CarPlay / Android Auto and not on Bluetooth: as com.tw.bt does.
        if (m.what == BtModel.KEY && !model.connected && PhoneLink.status.value.connected) when (m.arg2) {
            BtModel.KEY_PHONE -> PhoneLink.function(app, if (m.arg1 == 1) PhoneLink.ANSWER else PhoneLink.HANG_UP)
            BtModel.KEY_HANG_UP -> if (m.arg1 == 1) PhoneLink.function(app, PhoneLink.HANG_UP)
        }
        when (m.what) {
            BtModel.CONTACT -> { main.removeCallbacks(download); main.removeCallbacks(askLists); main.postDelayed(askLists, 3000) }
            BtModel.CALL_LIST, BtModel.CALL_LIST_NEW -> main.removeCallbacks(askNewLists)
            BtModel.LIST_END -> if (list < 2) write(67, ++list)
        }
    }

    private fun toMsg(m: Message): BtModel.Msg {
        val o = m.obj
        return when (o) {
            null -> BtModel.Msg(m.what, m.arg1, m.arg2)
            is String -> BtModel.Msg(m.what, m.arg1, m.arg2, o)
            is ByteArray -> BtModel.Msg(m.what, m.arg1, m.arg2, String(o))
            else -> BtModel.Msg(m.what, m.arg1, m.arg2, field(o, "obj3"), field(o, "obj4"))
        }
    }

    private fun field(o: Any, name: String): String? = runCatching { o.javaClass.getField(name).get(o) as? String }.getOrNull()

    private fun act(o: BtModel.Out) {
        when (o) {
            is BtModel.Out.Send -> write(o.what, o.arg1, o.arg2, o.text)
            is BtModel.Out.Ring -> ring(o.on)
            is BtModel.Out.Changed -> {
                if (o.topic == BtModel.Topic.LINK && model.connected) loadPhone()
                TwBridge.onBluetooth(o.topic, model)
            }
        }
    }

    // ── Phone book and call lists ──────────────────────────

    private var list = 0
    // The stored phone book first; if there is none, ask the phone for it (it may ask the driver).
    private fun loadPhone() {
        write(22, 255)
        write(22, 127)
        main.removeCallbacks(download)
        main.postDelayed(download, 8000)
        main.removeCallbacks(askLists)
        main.postDelayed(askLists, 6000)
    }
    private val download = Runnable { if (active && model.connected && model.contacts.isEmpty()) write(22, 1) }
    // Two generations of the module: the older one sends all calls at once, the newer one list by list.
    private val askLists = Runnable {
        if (active && model.connected) {
            model.clearCalls()
            write(26, 255)
            main.removeCallbacks(askNewLists)
            main.postDelayed(askNewLists, 4000)
        }
    }
    private val askNewLists = Runnable {
        if (active && model.connected && model.calls.isEmpty()) {
            list = 0
            write(67, 0)
        }
    }

    // ── What the driver does ───────────────────────────────

    fun answer() = write(BtModel.PHONE, BtModel.ANSWER)
    fun hangUp() = write(BtModel.PHONE, if (model.call == 1) BtModel.REJECT else BtModel.HANG_UP)
    fun dial(number: String) = write(BtModel.PHONE, BtModel.DIAL, 0, number)

    /** Makes Bluetooth the car's audio source; [BtModel] then starts the phone's music. */
    fun acquire() = write(40465, 192, BtModel.SOURCE_BT)
    fun toggle() = write(BtModel.MUSIC, 0)
    fun next() = write(BtModel.MUSIC, 2)
    fun previous() = write(BtModel.MUSIC, 3)
    fun play() { if (!model.playing) toggle() }
    fun pause() { if (model.playing) toggle() }

    fun search() {
        model.startSearch()
        write(28, 255)
    }
    fun stopSearch() = write(28, 0)

    fun connect(address: String) {
        val n = model.found.entries.firstOrNull { it.value.address == address }?.key
        if (n != null && model.paired.none { it.address == address }) write(28, n) else write(6, 1, 0, address)
    }

    /** The original app's ringtone and loudness: the unit's own ringtone, quietly, until answered. */
    private fun ring(on: Boolean) {
        ringer?.let { r -> runCatching { r.stop() }; runCatching { r.release() } }
        ringer = null
        if (!on) return
        ringer = runCatching {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_RINGTONE) ?: return
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setLegacyStreamType(android.media.AudioManager.STREAM_VOICE_CALL).build())
                setDataSource(app, uri)
                setVolume(0.4f, 0.4f)
                isLooping = true
                prepare()
                start()
            }
        }.getOrNull()
    }
}
