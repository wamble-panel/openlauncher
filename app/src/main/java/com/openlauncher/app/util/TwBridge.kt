package com.openlauncher.app.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Talks to the TS10 car apps (com.tw.*) the way their own launcher and voice
 * assistant do, with plain broadcasts any app may send and receive:
 * - Bluetooth audio only reaches the speakers while the car's source is
 *   Bluetooth; [acquireBluetoothAudio] asks com.tw.service / com.tw.bt for it.
 * - Bluetooth song info: GET_ID3_INFO once, then SEND_ID3_INFO on every change.
 * - Bluetooth music control: com.tw.launcher.btmsg (msg codes below).
 * - Calls: SEND_CALL_INFO (state, callName, callNumber), AIOS_ACCEPT/REJECT/DIAL.
 * Every message is also logged to reports/mmi-twlog.txt.
 */
object TwBridge {
    enum class CallState { NONE, INCOMING, OUTGOING, ACTIVE }

    data class Call(val state: CallState, val number: String?, val name: String?, val since: Long)
    data class BtTrack(val title: String, val artist: String, val playing: Boolean, val positionMs: Int = 0, val durationMs: Int = 0)

    // com.tw.launcher.btmsg "msg" codes (com.tw.bt).
    private const val BT_TOGGLE = 1
    private const val BT_NEXT = 3
    private const val BT_PREV = 4
    private const val BT_PLAY = 5 // plays only if paused
    private const val BT_PAUSE = 6 // pauses only if playing

    private const val ID3 = "com.unisound.intent.action.SEND_ID3_INFO"
    private const val CALL = "com.unisound.intent.action.SEND_CALL_INFO"
    // Sent by com.tw.service whenever reverse gear or a call changes; extras "reverse" and "call".
    private const val MUTE = "com.unisound.intent.action.DO_MUTE"
    private const val UNMUTE = "com.unisound.intent.action.DO_UNMUTE"

    private val ACTIONS = listOf(
        ID3, CALL, MUTE, UNMUTE, "com.tw.bt_phone_info", "com.unisound.intent.action.SEND_PAIR_INFO", "com.tw.radio.state", "com.tw.radio.av", "com.tw.bt.av.play",
        "com.android.bt.connected", "com.android.bt.disconnected", "com.tw.launcher.theme", "com.tw.launcher.dvrinfo",
        "action.bt.AIOS_INCOMING_RINGING", "action.bt.AIOS_INCOMING_OFFHOOK", "action.bt.AIOS_INCOMING_IDLE",
        "action.bt.AIOS_OUTGOING_RINGING", "action.bt.AIOS_OUTGOING_OFFHOOK", "action.bt.AIOS_OUTGOING_IDLE",
        "action.hicar.onconnect", "action.hicar.ondisconnect",
    )

    private val _call = MutableStateFlow(Call(CallState.NONE, null, null, 0L))
    val call: StateFlow<Call> = _call
    private val _btTrack = MutableStateFlow<BtTrack?>(null)
    val btTrack: StateFlow<BtTrack?> = _btTrack
    private val _phoneConnected = MutableStateFlow<Boolean?>(null)
    val phoneConnected: StateFlow<Boolean?> = _phoneConnected
    /** The connected phone: name, battery and signal (0-5 as the Bluetooth module reports them). */
    data class Phone(val name: String? = null, val battery: Int? = null, val signal: Int? = null)
    private val _phone = MutableStateFlow(Phone())
    val phone: StateFlow<Phone> = _phone

    private val _reversing = MutableStateFlow(false)
    /** True while reverse gear is engaged (the car service's own signal). */
    val reversing: StateFlow<Boolean> = _reversing
    private var playingBeforeReverse = false

    private val log = ArrayDeque<String>()
    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    /** The song counts as playing while its position keeps moving (no play-state broadcast exists). */
    private var lastProgressAt = 0L
    private val stalled = Runnable { _btTrack.value?.let { if (it.playing) _btTrack.value = it.copy(playing = false) } }

    /** Whether this unit runs the TS10 car apps at all. */
    val available: Boolean get() = runCatching { app.packageManager.getPackageInfo("com.tw.bt", 0); true }.getOrDefault(false)

    fun init(context: Context) {
        app = context.applicationContext
        record("==== MMI started ${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())} ====")
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = handle(intent)
        }
        runCatching {
            ContextCompat.registerReceiver(app, receiver, IntentFilter().apply { ACTIONS.forEach(::addAction) }, ContextCompat.RECEIVER_EXPORTED)
        }
        // Current state: is a phone connected, what's playing, is a call on.
        send(Intent("action.adapter.status.request"))
        send(Intent("com.unisound.intent.action.GET_ID3_INFO"))
        send(Intent("com.unisound.intent.action.GET_CALL_INFO"))
        send(Intent("com.unisound.intent.action.GET_MUTE"))
        if (available) radioLast().let { (am, f) -> publishRadio(am, f) }
        applyCallWindow()
    }

    // ── Vendor call bubble: com.tw.bt hides its call windows while it believes
    // HiCar is connected, so MMI sets that flag and shows its own call bar.
    // Side effect: the steering wheel's answer/reject keys go to the HiCar app then.
    fun mmiCallBar(): Boolean = prefs().getBoolean("mmi_call_bar", true)
    fun setMmiCallBar(on: Boolean) {
        prefs().edit().putBoolean("mmi_call_bar", on).apply()
        applyCallWindow()
    }

    private fun applyCallWindow() {
        if (!available) return
        send(Intent(if (mmiCallBar()) "action.hicar.onconnect" else "action.hicar.ondisconnect"))
    }

    /** CarPlay / Android Auto is up: the same flag stops the Bluetooth assistant from starting beside the phone's own. */
    fun phoneLinked() { if (available) send(Intent("action.hicar.onconnect")) }

    /**
     * A phone connected over Bluetooth: its audio goes to the car, as the vendor launcher does.
     * Wireless CarPlay and Android Auto begin the same way, and taking the speakers then would
     * silence them: wait, and leave it when one of them has come up.
     */
    private val takeBluetooth = Runnable {
        if (_phoneConnected.value == true && !PhoneLink.status.value.let { it.connected && it.heard }) acquireBluetoothAudio(play = false)
    }
    private fun takeBluetoothSoon() {
        main.removeCallbacks(takeBluetooth)
        main.postDelayed(takeBluetooth, if (PhoneLink.installed(app)) 8000 else 0)
    }

    private fun prefs() = app.getSharedPreferences("mmi_car", Context.MODE_PRIVATE)

    /** Keep music playing (unmuted) while reversing instead of the car's automatic mute. */
    fun keepMusicInReverse(): Boolean = prefs().getBoolean("keep_music_reverse", false)
    fun setKeepMusicInReverse(on: Boolean) {
        prefs().edit().putBoolean("keep_music_reverse", on).apply()
        // With Car Core, change the MCU's own reverse-mute setting (the real cause).
        if (CarCore.active.value) CarCore.setReverseMute(!on)
    }

    private fun musicPlaying(): Boolean =
        com.openlauncher.app.service.MediaListenerService.nowPlaying.value?.isPlaying == true || _btTrack.value?.playing == true ||
            PhoneLink.status.value.audio

    private fun onReverse(on: Boolean) {
        if (on == _reversing.value) return
        _reversing.value = on
        if (on) {
            playingBeforeReverse = musicPlaying()
            // Optional: undo the car's reverse mute so music carries on.
            if (keepMusicInReverse()) main.postDelayed({ send(Intent("com.unisound.unicar.action.unmute")) }, 300)
        } else if (playingBeforeReverse) {
            playingBeforeReverse = false
            // Out of reverse: carry on with whatever was playing.
            main.postDelayed({
                // Not into a call that came in meanwhile.
                if (!musicPlaying() && _call.value.state == CallState.NONE && !PhoneLink.status.value.inCall) {
                    val controller = com.openlauncher.app.service.MediaListenerService.nowPlaying.value?.controller
                    // Play-if-paused only: re-requesting the Bluetooth source would toggle play/pause again.
                    if (controller != null) controller.transportControls.play() else btMusic(BT_PLAY)
                }
            }, 1200)
        }
    }

    /**
     * Makes the car play Bluetooth audio (its source switches to Bluetooth). The
     * vendor launcher does this when its Bluetooth music page opens; without it
     * the phone's music never reaches the speakers. The switch itself toggles
     * play/pause, so a "play if paused" follows once it has settled.
     */
    fun acquireBluetoothAudio(play: Boolean = true) {
        if (BtLink.active) BtLink.acquire() else send(Intent("net.easyconn.a2dp.acquire").putExtra("bluetoothName", "MMI"))
        if (play) main.postDelayed({ btMusic(BT_PLAY) }, 1500)
    }

    fun btPlay() { acquireBluetoothAudio(play = true) }
    fun btPause() = btMusic(BT_PAUSE)
    fun btToggle() = if (_btTrack.value?.playing == true) btPause() else btPlay()
    fun btNext() = btMusic(BT_NEXT)
    fun btPrev() = btMusic(BT_PREV)

    private fun btMusic(code: Int) {
        if (!BtLink.active) return send(Intent("com.tw.launcher.btmsg").putExtra("msg", code))
        when (code) {
            BT_TOGGLE -> BtLink.toggle()
            BT_NEXT -> BtLink.next()
            BT_PREV -> BtLink.previous()
            BT_PLAY -> BtLink.play()
            BT_PAUSE -> BtLink.pause()
        }
    }

    // ── Radio: com.tw.service tunes on com.unisound.unicar.broadcast.action (it also
    // switches the car's source to radio); next/prev act on the current source.
    // There is no broadcast of the tuned frequency, so MMI shows what it last tuned.
    private val _radio = MutableStateFlow<com.openlauncher.app.model.HardwareRadioState?>(null)
    val radio: StateFlow<com.openlauncher.app.model.HardwareRadioState?> = _radio

    private fun radioPrefs() = app.getSharedPreferences("mmi_radio", Context.MODE_PRIVATE)

    private fun publishRadio(am: Boolean, freq: Float, note: String? = null) {
        _radio.value = com.openlauncher.app.model.HardwareRadioState(
            band = if (am) "AM" else "FM",
            freq = if (am) freq.toInt().toString() else "%.1f".format(Locale.US, freq),
            stationName = note, canTune = true,
        )
    }

    /** Real tuner state from the car library (MMI Car Core): frequency and station name. */
    fun onRadioFromCore(am: Boolean, freq: Float, name: String?) {
        val now = android.os.SystemClock.elapsedRealtime()
        // While the driver is dialling, the tuner still reports stations already passed:
        // taking those over would throw the dial back.
        if (!dialHold.accept(am, freq, name, now)) return
        if (strayStation(am, freq)) return
        takeStation(am, freq, name)
    }

    private fun takeStation(am: Boolean, freq: Float, name: String?) {
        radioPrefs().edit().putBoolean("am", am).putFloat(if (am) "am_freq" else "fm_freq", freq).apply()
        publishRadio(am, freq, name)
    }

    fun onReverseFromCore(on: Boolean) = onReverse(on)

    fun radioLast(): Pair<Boolean, Float> {
        val am = radioPrefs().getBoolean("am", false)
        return am to radioPrefs().getFloat(if (am) "am_freq" else "fm_freq", if (am) 1170f else 98.5f)
    }

    /** Tunes [freq] (MHz on FM, kHz on AM) and makes radio the car's source. */
    fun radioTune(am: Boolean, freq: Float) {
        main.removeCallbacks(dialSend)
        val f = if (am) freq.coerceIn(531f, 1602f) else freq.coerceIn(87.5f, 108f)
        aim(am, f)
        sendTune(am, f)
    }

    // The dial: the screen follows every knob step at once; the car gets the newest
    // frequency at most every DIAL_GAP_MS, and always the last one.
    private const val DIAL_GAP_MS = 120L
    private val dialHold = DialHold()
    private val spin = SpinGauge()
    private var tuneSentAt = 0L
    private val dialSend = Runnable { radioLast().let { (am, f) -> sendTune(am, f) } }
    private val dialSettle = Runnable {
        dialHold.missed(android.os.SystemClock.elapsedRealtime())?.let { takeStation(it.am, it.freq, it.name) }
    }

    /** Shows and remembers [f] as the station wanted, before the tuner confirms it. */
    private fun aim(am: Boolean, f: Float) {
        dialHold.want(am, f, android.os.SystemClock.elapsedRealtime())
        main.removeCallbacks(dialSettle)
        main.postDelayed(dialSettle, DialHold.HOLD_MS + 20)
        radioPrefs().edit().putBoolean("am", am).putFloat(if (am) "am_freq" else "fm_freq", f).apply()
        publishRadio(am, f)
    }

    private fun sendTune(am: Boolean, f: Float) {
        tuneSentAt = android.os.SystemClock.elapsedRealtime()
        UsbMusic.pause() // radio takes over the speakers
        // Direct to the MCU when MMI Car Core is allowed: no vendor radio app pops up.
        if (CarCore.active.value && CarCore.radioSource() && CarCore.radioTune(am, f)) return
        send(
            Intent("com.unisound.unicar.broadcast.action")
                .putExtra("type", if (am) "am" else "fm")
                .putExtra("freq", if (am) f.toInt().toString() else "%.1f".format(Locale.US, f)),
        )
    }

    /**
     * One knob step: 0.1 MHz on FM, 9 kHz on AM, more per step in a fast spin, and round
     * from one end of the band to the other.
     */
    fun radioStep(up: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        val (am, last) = radioLast()
        aim(am, RadioBand.step(am, last, spin.steps(up, now)))
        main.removeCallbacks(dialSend)
        val wait = tuneSentAt + DIAL_GAP_MS - now
        if (wait <= 0) dialSend.run() else main.postDelayed(dialSend, wait)
    }

    // For mmi-twlog.txt: the station changed right after a knob turn and MMI did not ask
    // for it, so some other app on the unit is answering the knob.
    private var strayLogged = 0
    private var seekAt = -StrayStation.SEEK_MS
    private fun strayStation(am: Boolean, freq: Float): Boolean {
        val (wasAm, was) = radioLast()
        if (wasAm == am && kotlin.math.abs(was - freq) < 0.05f) return false
        val turned = CarCore.knobEcho()
        val undo = StrayStation.undo(
            knobTurned = turned, menuInFront = CarCore.screensInFront && !KnobTarget.radio,
            otherRadioApp = CarCore.vendorRadioPresent, sinceSeekMs = android.os.SystemClock.elapsedRealtime() - seekAt,
        )
        if (turned && strayLogged++ < 20) {
            log("KNOB station moved $was -> $freq, not by MMI (vendor radio enabled: ${CarCore.vendorRadioPresent}, put back: $undo)")
        }
        // Only the tuner is set back: whatever is playing (phone, USB) stays the source.
        if (undo) {
            aim(wasAm, was)
            CarCore.radioTune(wasAm, was)
        }
        return undo
    }

    fun radioResume() = radioLast().let { (am, f) -> radioTune(am, f) }
    fun radioBand(am: Boolean) = radioTune(am, radioPrefs().getFloat(if (am) "am_freq" else "fm_freq", if (am) 1170f else 98.5f))

    /** Seek: the car finds the next station itself (the new frequency shows on the car's display). */
    fun radioSeek(up: Boolean) {
        main.removeCallbacks(dialSend)
        dialHold.clear()
        seekAt = android.os.SystemClock.elapsedRealtime()
        if (!(CarCore.active.value && CarCore.radioSeek(up))) {
            send(Intent("com.unisound.unicar.broadcast.action").putExtra("type", if (up) "next" else "prev"))
        }
        radioLast().let { (am, f) -> publishRadio(am, f, if (up) "Seeking up…" else "Seeking down…") }
    }

    /** Next / previous favourite (car buttons, knob press-and-turn): MMI's favourites, else the tuner's. */
    fun radioNextFavourite(next: Boolean) {
        val (am, f) = radioLast()
        val list = radioPresets().filter { it > 0f }.ifEmpty { CarCore.radio.value.presets.toSortedMap().values.map { it.first } }
        if (list.isEmpty()) { radioSeek(next); return }
        val i = list.indexOfFirst { kotlin.math.abs(it - f) < 0.05f }
        val target = list[if (i < 0) 0 else (i + if (next) 1 else -1 + list.size) % list.size]
        radioTune(target > 200f, target)
    }

    fun radioPresets(): List<Float> = radioPrefs().getString("presets", "")!!.split(',').mapNotNull { it.toFloatOrNull() }
    fun radioSavePreset(slot: Int, freq: Float) {
        val list = radioPresets().toMutableList()
        while (list.size <= slot) list += 0f
        list[slot] = freq
        radioPrefs().edit().putString("presets", list.joinToString(",")).apply()
    }

    /** Asks the vendor Bluetooth app to answer, end or place a call. */
    fun answer() {
        if (PhoneLink.ownsCall()) PhoneLink.function(app, PhoneLink.ANSWER)
        else if (BtLink.active) BtLink.answer() else send(Intent("action.intent.AIOS_ACCEPT"))
    }
    fun hangUp() {
        if (PhoneLink.ownsCall()) return PhoneLink.function(app, PhoneLink.HANG_UP)
        if (BtLink.active) BtLink.hangUp() else send(Intent("action.intent.AIOS_REJECT"))
        // The driver ended it: if the module never confirms, leave the call screen anyway.
        // (A call that really goes on brings it back with its next message.)
        val c = _call.value
        main.postDelayed({ if (_call.value === c) endCall("hung up, no confirmation") }, 5000)
    }

    private val noAnswer = Runnable { if (_call.value.state == CallState.INCOMING || _call.value.state == CallState.OUTGOING) endCall("ringing over 90 s") }

    private fun endCall(why: String) {
        if (_call.value.state == CallState.NONE) return
        record("call screen closed: $why")
        _call.value = Call(CallState.NONE, null, null, 0L)
    }

    /** After every call message: a call still ringing after 90 s has ended without saying so. */
    private fun watchCall() {
        main.removeCallbacks(noAnswer)
        val st = _call.value.state
        if (st == CallState.INCOMING || st == CallState.OUTGOING) main.postDelayed(noAnswer, 90_000)
    }
    fun dial(number: String) {
        if (BtLink.active) BtLink.dial(number) else send(Intent("action.intent.AIOS_DIAL").putExtra("number", number))
    }

    /** News from the Bluetooth module while MMI does the original Bluetooth app's job. */
    fun onBluetooth(topic: BtModel.Topic, m: BtModel) {
        when (topic) {
            BtModel.Topic.LINK -> {
                _phoneConnected.value = m.connected
                if (m.connected) takeBluetoothSoon() else endCall("phone disconnected")
                record("BT phone ${if (m.connected) "connected" else "disconnected"}")
            }
            BtModel.Topic.PHONE -> _phone.value = Phone(m.phoneName, m.battery, m.signal)
            BtModel.Topic.TRACK -> _btTrack.value =
                if (m.title.isEmpty()) null else BtTrack(m.title, m.artist, m.playing, m.positionMs, m.durationMs)
            BtModel.Topic.CALL -> {
                val was = _call.value
                val state = when (m.call) {
                    1 -> CallState.INCOMING
                    2 -> CallState.ACTIVE
                    3, 4 -> CallState.OUTGOING
                    else -> CallState.NONE
                }
                _call.value = if (state == CallState.NONE) Call(state, null, null, 0L)
                else Call(state, m.callNumber, m.callName, if (was.state == state) was.since else System.currentTimeMillis())
                watchCall()
            }
        }
    }

    private fun send(intent: Intent) {
        runCatching { app.sendBroadcast(intent) }
    }

    private fun describe(extras: Bundle?): String = runCatching {
        extras?.keySet()?.joinToString(", ") { k -> "$k=${extras.get(k)}".take(200) } ?: ""
    }.getOrDefault("?")

    private fun text(extras: Bundle?, key: String): String? =
        extras?.get(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    private fun handle(intent: Intent) {
        val action = intent.action ?: return
        val extras = intent.extras
        // Position updates arrive every second while playing: logged only on a song change.
        if (action != ID3 || text(extras, "musicTitle") != _btTrack.value?.title) record("$action  ${describe(extras)}")
        val now = System.currentTimeMillis()
        when (action) {
            ID3 -> {
                val title = text(extras, "musicTitle") ?: return
                val position = extras?.getInt("musicProgress", 0) ?: 0
                val previous = _btTrack.value
                val moving = previous != null && previous.title == title && position != previous.positionMs
                if (moving) lastProgressAt = now
                _btTrack.value = BtTrack(
                    title, text(extras, "musicArtist") ?: "",
                    playing = moving || (previous?.playing == true && now - lastProgressAt < 3000),
                    positionMs = position, durationMs = extras?.getInt("musicDuration", 0) ?: 0,
                )
                main.removeCallbacks(stalled)
                main.postDelayed(stalled, 3000)
            }
            CALL -> {
                val number = text(extras, "callNumber")
                val name = text(extras, "callName")
                _call.value = when (extras?.getInt("state", 0) ?: 0) {
                    1 -> Call(CallState.INCOMING, number, name, now)
                    2 -> _call.value.let { Call(CallState.ACTIVE, number ?: it.number, name ?: it.name, if (it.state == CallState.ACTIVE) it.since else now) }
                    3 -> Call(CallState.OUTGOING, number, name, now)
                    else -> Call(CallState.NONE, null, null, 0L)
                }
            }
            "action.bt.AIOS_INCOMING_RINGING" -> _call.value = Call(CallState.INCOMING, text(extras, "number"), text(extras, "name"), now)
            "action.bt.AIOS_OUTGOING_RINGING" -> if (_call.value.state == CallState.NONE) _call.value = Call(CallState.OUTGOING, null, null, now)
            "action.bt.AIOS_INCOMING_OFFHOOK", "action.bt.AIOS_OUTGOING_OFFHOOK" ->
                _call.value = _call.value.let { if (it.state == CallState.ACTIVE) it else it.copy(state = CallState.ACTIVE, since = now) }
            "action.bt.AIOS_INCOMING_IDLE", "action.bt.AIOS_OUTGOING_IDLE" -> _call.value = Call(CallState.NONE, null, null, 0L)
            "com.android.bt.connected" -> {
                val was = _phoneConnected.value
                _phoneConnected.value = true
                if (was != true) takeBluetoothSoon()
                applyCallWindow()
                send(Intent("com.unisound.intent.action.GET_ID3_INFO"))
                // Ask the Bluetooth module who it is and how its battery / signal are.
                send(Intent("com.unisound.intent.action.GET_PAIR_INFO"))
                send(Intent("com.unisound.intent.action.GET_BATTARY_INFO"))
            }
            "com.android.bt.disconnected" -> { _phoneConnected.value = false; _btTrack.value = null; _phone.value = Phone(); endCall("phone disconnected") }
            "com.unisound.intent.action.SEND_PAIR_INFO" -> text(extras, "pairName")?.let { n -> _phone.value = _phone.value.copy(name = n) }
            "com.tw.bt_phone_info" -> _phone.value = _phone.value.copy(
                battery = extras?.getInt("power", -1)?.takeIf { it >= 0 } ?: _phone.value.battery,
                signal = extras?.getInt("singal", -1)?.takeIf { it >= 0 } ?: _phone.value.signal,
            )
            MUTE, UNMUTE -> extras?.let {
                if (it.containsKey("reverse")) onReverse(it.getInt("reverse", 0) != 0)
                // The car service's own "call running" flag: 0 means no call. Trust it once
                // the call has had a few seconds to start (its first message can lag).
                if (it.containsKey("call") && it.getInt("call", 0) == 0 && now - _call.value.since > 4000) endCall("car service says no call")
            }
        }
        watchCall()
    }

    /** Adds a line to mmi-twlog.txt (used by the car-library probe too). */
    fun log(line: String) = record(line)

    private fun record(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(log) {
            log.addLast("$stamp  $line")
            while (log.size > 300) log.removeFirst()
            unsaved.append(stamp).append("  ").append(line).append('\n')
        }
        // Written at most every 10 s, not on every line: the unit's eMMC is slow and
        // every rewrite of the file costs a stall and flash wear.
        if (!flushQueued) {
            flushQueued = true
            main.postDelayed(::flushLog, 10_000)
        }
    }

    @Volatile private var flushQueued = false

    /** Lines not yet in the file. */
    private val unsaved = StringBuilder()
    private val saving = Any()

    /**
     * Adds the new lines to the log file right away, on this thread (before sending reports).
     * The file carries on after a restart, so a drive's readings are still there later.
     */
    fun flushLogNow() {
        flushQueued = false
        synchronized(saving) {
            val text = synchronized(log) { unsaved.toString().also { unsaved.setLength(0) } }
            runCatching { LogFile.append(File(app.filesDir, "reports").apply { mkdirs() }, text) }
        }
    }

    /** Writes the new lines in the background. */
    fun flushLog() {
        flushQueued = false
        Thread { flushLogNow() }.start()
    }

    fun recent(): List<String> = synchronized(log) { log.toList() }
}
