package com.openlauncher.app.util

import android.os.Handler
import android.os.Looper
import android.os.Message
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * MMI's own link to the car, without the vendor apps: it listens to the unit's
 * car library (android.tw.john.TWUtil, part of the system, not an app) and
 * decodes the MCU / CAN-box messages itself. Listen-only for now; it switches
 * itself off if the library refuses a normal app (then the vendor apps stay the
 * source, as before). Message layouts come from the vendor apps' code
 * (see the protocol notes): 0x0501 CAN-box frames, 0x0507 radar, 0x0401 radio.
 */
object CarCore {
    data class CarData(
        val voltage: Float? = null,
        val coolantC: Int? = null,
        val oilLifePct: Int? = null,
        val rangeKm: Int? = null,
        val avgConsumption: Float? = null,
        /** FL, FR, RL, RR in kPa. */
        val tyresKpa: List<Int>? = null,
        /** Bits: 1 FL, 2 FR, 4 RL, 8 RR, 16 trunk, 32 hood. */
        val doors: Int = 0,
        /** A door message has arrived: only then does "all closed" mean anything. */
        val doorsHeard: Boolean = false,
        /** Nearest obstacle in cm, rear and front (null = none). */
        val rearCm: Int? = null,
        val frontCm: Int? = null,
    )

    private const val KEY = 513
    private const val RADIO = 1025
    private const val CANBOX = 1281
    private const val RADAR = 1287
    private const val RADAR_SIDE = 1294
    private const val REVERSE = 40732
    private const val FOREGROUND = 40448 // 0x9E00: which vendor screen is in front
    private const val SOURCE = 40465 // 0x9E11: audio source requests
    private const val SOURCE_NOW = 769 // what the speakers play now; 8 = Bluetooth, 0 = Android
    private const val DOORS = 1285
    private const val VOLUME = 515
    private const val RADIO_PRESET = 1026 // 0x0402: preset entries
    private const val RADIO_RDS = 1028    // 0x0404: RDS flags, PTY
    private const val RADIO_TEXT = 1029   // 0x0405: radio text
    private const val RADIO_CMD = 40449   // 0x9E01: next / previous / seek from the car's buttons
    private val IDS = shortArrayOf(
        KEY.toShort(), RADIO.toShort(), CANBOX.toShort(), RADAR.toShort(), RADAR_SIDE.toShort(), REVERSE.toShort(),
        FOREGROUND.toShort(), SOURCE.toShort(), VOLUME.toShort(), SOURCE_NOW.toShort(),
    )
    // The radio's own messages, as the vendor radio app opens them, so MMI is the whole radio.
    private val RADIO_IDS = shortArrayOf(RADIO_PRESET.toShort(), RADIO_RDS.toShort(), RADIO_TEXT.toShort(), RADIO_CMD.toShort())
    // The sound chip's settings and the firmware text that says which chip it is.
    private val SOUND_IDS = shortArrayOf(SoundChip.AUDIO.toShort(), SoundChip.VERSION.toShort())

    // Speed, lights, battery, … and climate, as the vendor's car info and climate apps open them.
    private val INFO_IDS = (CarBus.IDS + ClimateBus.STATE + ClimateBus.FITTED + DOORS).map { it.toShort() }.toShortArray()

    /** What the tuner reports: the real frequency, RDS name and text, seek / stereo state, its presets. */
    data class RadioState(
        val am: Boolean = false,
        val freq: Float = 0f,
        val ps: String? = null,
        val text: String? = null,
        val pty: Int = 0,
        val seeking: Boolean = false,
        val stereo: Boolean = false,
        val local: Boolean = false,
        /** The tuner's own preset memory: index to (frequency, RDS name). */
        val presets: Map<Int, Pair<Float, String?>> = emptyMap(),
    )
    private val _radio = MutableStateFlow(RadioState())
    val radio: StateFlow<RadioState> = _radio

    /** Last button from the car (dash panel, steering wheel, knobs): press type and code. */
    data class CarKey(val code: Int, val press: Int, val at: Long)
    private val _lastKey = MutableStateFlow<CarKey?>(null)
    val lastKey: StateFlow<CarKey?> = _lastKey
    // Every press in order: a StateFlow drops the in-between steps of a fast knob turn.
    private val _keys = kotlinx.coroutines.flow.MutableSharedFlow<CarKey>(extraBufferCapacity = 32)
    val keys: kotlinx.coroutines.flow.SharedFlow<CarKey> = _keys
    private var keysLogged = 0

    private val _data = MutableStateFlow(CarData())
    val data: StateFlow<CarData> = _data
    private val _active = MutableStateFlow(false)
    /** True once the car library has accepted MMI. */
    val active: StateFlow<Boolean> = _active
    var status = "Not started"
        private set

    private var tw: Any? = null

    fun start() {
        if (tw != null) return
        runCatching {
            val cls = Class.forName("android.tw.john.TWUtil")
            val util = cls.getConstructor().newInstance()
            // Everything first; if the library refuses, with less and less, down to the original set.
            val open = cls.getMethod("open", ShortArray::class.java)
            var opened = -1
            for (ids in listOf(IDS + RADIO_IDS + SOUND_IDS + INFO_IDS, IDS + RADIO_IDS + SOUND_IDS, IDS + RADIO_IDS, IDS)) {
                opened = open.invoke(util, ids) as Int
                if (opened == 0) break
            }
            if (opened != 0) { status = "Car library refused (open $opened)"; return }
            val handler = object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(m: Message) = runCatching { onMessage(m) }.let { }
            }
            cls.getMethod("start").invoke(util)
            cls.getMethod("addHandler", String::class.java, Handler::class.java).invoke(util, "mmi-core", handler)
            tw = util
            _active.value = true
            status = "Connected"
            TwBridge.log("CarCore: connected to the car library")
            askInfo()
        }.onFailure { e ->
            val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
            status = "Blocked: ${cause.javaClass.simpleName}"
            TwBridge.log("CarCore: car library not usable ($cause)")
        }
    }

    /** The values that are otherwise only sent when they change. */
    private fun askInfo() {
        for (id in intArrayOf(CarBus.CONFIG, CarBus.LIGHTS, ClimateBus.FITTED, ClimateBus.STATE, CarBus.OUTSIDE, DOORS, SOURCE_NOW, VOLUME)) write(id, 255)
        write(CarBus.SPEED, 0, 0)
        // Trip values and total distance from the CAN box, as the vendor's file for this car asks them.
        main.postDelayed({ if (CarProfile.gmFrames) canBoxWrite(0x90, byteArrayOf(0x4A, 0)) }, 1500)
        main.postDelayed({ if (CarProfile.gmFrames) canBoxWrite(0x90, byteArrayOf(0x7D, 4)) }, 1800)
    }

    /** Speed and engine speed all the time, or only now and then. */
    fun streamSpeed(on: Boolean) = write(CarBus.SPEED, if (on) 3 else 0, 0)

    private var handbrakeWired = false
    /** Speed or engine speed has come straight from the car: the vendor's Car Info Service is not needed for them. */
    @Volatile var infoHeard = false
        private set

    private fun info(m: Message, b: ByteArray?) {
        CarBus.handbrakeWired(m.what, b)?.let { handbrakeWired = it }
        CarInfoLink.direct { now ->
            CarBus.decode(m.what, m.arg1, m.arg2, b, now, handbrakeWired)?.also {
                if (m.what == CarBus.SPEED) it.speedKmh?.let { v -> LiveSpeed.heard(v) }
                if (m.what == CarBus.SPEED && (it.speedKmh != null || it.rpm != null)) infoHeard = true
                if (m.what == CarBus.VOLTAGE && _data.value.voltage == null) it.voltage?.let { v -> CarWarnings.reading(WarningRules.Kind.BATTERY, v) }
            }
        }
    }

    /**
     * Sends a command to the car (MCU) through the library, only when the library
     * accepted MMI. Used for the radio and the reverse-mute setting, with the same
     * commands the vendor apps send. Returns false when not available.
     */
    private var writeMethod: java.lang.reflect.Method? = null
    fun write(what: Int, arg1: Int, arg2: Int): Boolean {
        val util = tw ?: return false
        return runCatching {
            val m = writeMethod ?: util.javaClass.getMethod("write", Int::class.java, Int::class.java, Int::class.java).also { writeMethod = it }
            m.invoke(util, what, arg1, arg2)
            true
        }.getOrDefault(false)
    }

    /** The short form, used for questions ("send me your settings"). */
    fun write(what: Int, arg1: Int): Boolean {
        val util = tw ?: return false
        return runCatching {
            util.javaClass.getMethod("write", Int::class.java, Int::class.java).invoke(util, what, arg1)
            true
        }.getOrElse { write(what, arg1, 0) }
    }

    private val objectMethods = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Method>()

    /** A command with data: bytes or text. */
    fun writeObject(what: Int, arg1: Int, arg2: Int, data: Any): Boolean {
        val util = tw ?: return false
        return runCatching {
            val int = Int::class.javaPrimitiveType
            val m = objectMethods.getOrPut(data.javaClass) {
                util.javaClass.methods.first {
                    val p = it.parameterTypes
                    it.name == "write" && p.size == 4 && p.take(3).all { t -> t == int } && p[3].isAssignableFrom(data.javaClass)
                }
            }
            m.invoke(util, what, arg1, arg2, data)
            true
        }.getOrElse { e -> TwBridge.log("Car library write $what failed: $e"); false }
    }

    /** Sends a frame with data to the CAN box, as the vendor's car settings app does. */
    fun canBoxWrite(id: Int, data: ByteArray): Boolean = writeObject(CANBOX, id, data.size, data)

    // Radio straight to the MCU, without opening the vendor radio app.
    private const val SOURCE_REQUEST = 40465 // 0x9E11
    private const val RADIO_SOURCE = 1

    fun radioSource(): Boolean { aux = false; return write(SOURCE_REQUEST, 192, RADIO_SOURCE) }

    /** MMI has the speakers on the AUX input (sound only; the original AUX app also shows a picture). */
    @Volatile var aux = false
        private set

    /** As the original AUX app: 7 on opening it, 135 on leaving. */
    fun setAux(on: Boolean): Boolean {
        if (on == aux) return true
        val sent = if (on) write(769, 192, 7) else write(SOURCE_REQUEST, 192, 135)
        if (sent) aux = on
        return sent
    }
    fun radioTune(am: Boolean, freq: Float): Boolean =
        if (am) write(1026, 130, freq.toInt()) else write(1026, 128, Math.round(freq * 100))
    /** As the original radio's arrows: 0 is up, 1 is down. */
    fun radioSeek(up: Boolean): Boolean = write(RADIO, 1, if (up) 0 else 1)

    /** What the speakers play, as the car last said (-1 = not said yet). */
    @Volatile private var source = -1

    /** Gives the speakers back to Android sound (CarPlay, USB) when they are on Bluetooth. */
    fun leaveBluetooth() { if (source == BtModel.SOURCE_BT) write(SOURCE_NOW, 192, 0) }

    /** The MCU's reverse attenuation: 0 = keep music while reversing, 1 = mute. */
    fun setReverseMute(mute: Boolean): Boolean = write(260, 2, if (mute) 1 else 0)

    private fun be16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun update(change: (CarData) -> CarData) { _data.value = change(_data.value) }

    // The first few frames of each kind go to mmi-twlog.txt, to check the Astra's exact layouts.
    private val seen = HashMap<Long, Int>()

    private fun onMessage(m: Message) {
        val b = m.obj as? ByteArray
        // Speed carries its value in arg1; the CAN box's 0x4A and 0x7D hold several pages each.
        val sub = when {
            m.what == CarBus.SPEED -> 0L
            m.what == CANBOX && (m.arg1 == 0x4A || m.arg1 == 0x7D) && b != null && b.isNotEmpty() -> (m.arg1 or (u(b, 0) shl 8)).toLong()
            else -> m.arg1.toLong() and 0xFFFFFFFFL
        }
        val kind = (m.what.toLong() shl 32) or sub
        if (m.what == KEY) {
            // Every button press is logged (capped), so each panel button's code can be mapped.
            val key = CarKey(m.arg2, m.arg1, System.currentTimeMillis())
            _lastKey.value = key
            knob.onKey(key.code, key.press, android.os.SystemClock.elapsedRealtime())
            _keys.tryEmit(key)
            if (keysLogged++ < 400) TwBridge.log("CARKEY code=${m.arg2} press=${m.arg1}")
        }
        val n = seen.getOrDefault(kind, 0)
        if (m.what != KEY && n < 3 && seen.size < 200) {
            seen[kind] = n + 1
            TwBridge.log("CAR what=${m.what} arg1=${m.arg1} arg2=${m.arg2} obj=" + (b?.joinToString(" ") { "%02X".format(it) } ?: m.obj?.toString().orEmpty()))
        }
        when (m.what) {
            CANBOX -> if (b != null && b.isNotEmpty()) canBox(m.arg1, b)
            RADAR -> if (b != null && b.size >= 20) {
                val rear = (10..13).map { u(b, it) }.filter { it > 0 }.minOrNull()
                val front = (15..18).map { u(b, it) }.filter { it > 0 }.minOrNull()
                update { it.copy(rearCm = rear, frontCm = front) }
            }
            SoundChip.AUDIO -> if (b != null) SoundChip.onState(b)
            SoundChip.VERSION -> if (m.arg1 == 0) (m.obj as? String)?.let { SoundChip.onVersion(it) }
            SOURCE_NOW -> source = m.arg1
            VOLUME -> CarVolume.heard(m.arg1, m.arg2)
            DOORS -> if (b != null && b.isNotEmpty()) doors(u(b, 0))
            RADIO -> radio(m)
            RADIO_PRESET -> {
                val idx = m.arg1 and 0xFF
                val f = m.arg2
                if (f > 0 && idx < 30) {
                    val freq = freqOf(f)
                    _radio.value = _radio.value.let { it.copy(presets = it.presets + (idx to (freq to (m.obj as? String)?.trim()?.takeIf { s -> s.isNotEmpty() }))) }
                }
            }
            RADIO_TEXT -> (m.obj as? String)?.trim()?.let { t -> _radio.value = _radio.value.copy(text = t.takeIf { it.isNotEmpty() }) }
            RADIO_RDS -> _radio.value = _radio.value.copy(pty = m.arg2 and 0xFF)
            RADIO_CMD -> radioCommand(m.arg1)
            ClimateBus.STATE -> if (b != null) ClimateBus.decode(b)?.let { Climate.plainForm = true; Climate.onCar(it) }
            in CarBus.IDS -> info(m, b)
            REVERSE -> TwBridge.onReverseFromCore(m.arg1 != 0)
        }
    }

    /** Raise GM CAN-box frames (0x0501, arg1 = frame id). */
    private fun canBox(id: Int, b: ByteArray) {
        // Only on the cars these decoders were made for (CarProfile): on any other car the
        // same frame numbers mean something else, and the Car Info Service has its data.
        if (id == 0x24) { if (!CarProfile.raiseDoors) return } else if (!CarProfile.gmFrames) return
        when (id) {
            CarSettingsModel.VALUES_A, CarSettingsModel.VALUES_B, CarSettingsModel.SUPPORTED -> CarSettings.onFrame(id, b)
            0x32 -> fuelLog(b)
            0x4A -> when (u(b, 0)) {
                1 -> if (b.size >= 6) {
                    val kpa = (2..5).map { i -> u(b, i) * 4 }
                    // Four zeros: a car without tyre sensors, not four flat tyres.
                    update { it.copy(tyresKpa = kpa.takeIf { t -> t.any { p -> p > 0 } }) }
                    kpa.forEachIndexed { i, p -> CarWarnings.reading(WarningRules.Kind.TYRE, p.toFloat(), i) }
                }
                2 -> if (b.size >= 5) {
                    val range = be16(b, 1)
                    update { it.copy(rangeKm = range.takeIf { r -> r != 0xFFFF && r != 255 }, avgConsumption = be16(b, 3).takeIf { a -> a != 255 && a != 0xFFFF }?.times(0.1f)) }
                    CarWarnings.reading(WarningRules.Kind.RANGE, _data.value.rangeKm?.toFloat())
                }
                4 -> if (b.size >= 6) {
                    val coolant = u(b, 1) - 40
                    val volts = be16(b, 4) * 0.1f
                    update { it.copy(coolantC = coolant, oilLifePct = u(b, 2), voltage = volts) }
                    CarWarnings.reading(WarningRules.Kind.COOLANT, coolant.toFloat())
                    CarWarnings.reading(WarningRules.Kind.BATTERY, volts)
                }
            }
            0x03 -> if (!Climate.plainForm) ClimateBus.decodeGm(b)?.let { Climate.onCar(it) }
            0x24 -> doors(u(b, 0))
            0x14, 0x38 -> GmDoors.decode(id, b)?.let { d -> update { it.copy(doors = CarProfile.mapDoors(d), doorsHeard = true) } }
            0x7D -> CarBus.odometer(b)?.let { km -> CarInfoLink.direct { it.copy(odometer = km.toFloat()) } }
            // Its first byte is the trip's average speed, never the speed now.
            0x68 -> if (b.size >= 3) update {
                it.copy(rangeKm = be16(b, 1).takeIf { r -> r != 0xFFFF } ?: it.rangeKm)
            }.also { CarWarnings.reading(WarningRules.Kind.RANGE, _data.value.rangeKm?.toFloat()) }
        }
    }

    /** Door bits, the same in the unit's own door message and the box's: 6 FL, 7 FR, 4 RL, 5 RR, 3 boot, 2 bonnet. */
    private fun doors(v: Int) {
        var doors = 0
        if (v and 0x40 != 0) doors = doors or 1
        if (v and 0x80 != 0) doors = doors or 2
        if (v and 0x10 != 0) doors = doors or 4
        if (v and 0x20 != 0) doors = doors or 8
        if (v and 0x08 != 0) doors = doors or 16
        if (v and 0x04 != 0) doors = doors or 32
        update { it.copy(doors = CarProfile.mapDoors(doors), doorsHeard = true) }
    }

    // Engine speed, then a number that looks like the fuel flow. Logged with the speed twice a
    // minute, to find out its unit from real drives before MMI shows it.
    private var fuelLogged = 0
    private var fuelLoggedAt = 0L
    private fun fuelLog(b: ByteArray) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (b.size < 4 || fuelLogged >= 60 || (fuelLogged > 0 && now - fuelLoggedAt < 30_000)) return
        fuelLogged++
        fuelLoggedAt = now
        val d = _data.value
        TwBridge.log("FUEL rpm=${be16(b, 0)} flow=${be16(b, 2)} speed=${CarInfoLink.info.value.speedKmh} avg=${d.avgConsumption}")
    }

    /** Radio status (0x0401): arg1 1 = band, 2 = frequency (+ station name in obj). */
    private var am = false
    private fun freqOf(f: Int): Float = if (am) f.toFloat() else if (f > 2000) f / 100f else f / 10f

    private fun radio(m: Message) {
        when (m.arg1) {
            0 -> {
                // Status bits (as the vendor radio reads them): 7 storing stations, 4 stereo, 3 local.
                val b = m.arg2
                _radio.value = _radio.value.copy(seeking = b and 0x80 != 0, stereo = b and 0x10 != 0, local = b and 0x08 != 0)
            }
            1 -> {
                am = m.arg2 == 2
                _radio.value = _radio.value.copy(am = am)
            }
            2 -> {
                val f = m.arg2
                if (f <= 0) return
                val freq = freqOf(f)
                val ps = (m.obj as? String)?.trim()?.takeIf { it.isNotEmpty() }
                // A new station: its old radio text no longer applies.
                val changed = kotlin.math.abs(freq - _radio.value.freq) > 0.01f
                _radio.value = _radio.value.copy(am = am, freq = freq, ps = ps, text = if (changed) null else _radio.value.text)
                TwBridge.onRadioFromCore(am, freq, ps)
            }
            3 -> _radio.value = _radio.value.copy(pty = m.arg2 and 0xFF)
        }
    }

    /**
     * The car's own radio buttons (sent by the car service to whoever is the radio):
     * 3 next favourite, 4 previous favourite, 9 seek up, 10 seek down. Only answered
     * when the vendor radio app is gone, so the two never both act.
     */
    private fun radioCommand(cmd: Int) {
        if (vendorRadioPresent) return
        // The car service turns knob steps into radio commands too, on any page. While MMI's
        // screens are in front they already use the knob (highlight, or tuning on Radio), so
        // that echo must not also change the station. It can arrive just before the key
        // itself: decide a moment later.
        if (screensInFront) main.postDelayed({ if (!knobEcho()) runRadioCommand(cmd) }, 100)
        else runRadioCommand(cmd)
    }

    private fun runRadioCommand(cmd: Int) {
        when (cmd) {
            3, 4 -> TwBridge.radioNextFavourite(cmd == 3)
            9 -> TwBridge.radioSeek(true)
            10 -> TwBridge.radioSeek(false)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val knob = KnobArbiter()

    /** MMI's screens (new or classic) are in front. Set by the activities. */
    @Volatile var screensInFront = false

    /** True when a command or media key arriving now is only the echo of a knob turn. */
    fun knobEcho(): Boolean = knob.isEcho(android.os.SystemClock.elapsedRealtime())

    /** True while the vendor radio app is installed and enabled. */
    @Volatile var vendorRadioPresent = true

    // More of the tuner, as the vendor radio app sends it.
    /** Scans the band and fills the tuner's own memory with the strong stations (MMI's favourites stay). */
    fun radioScan(): Boolean = write(RADIO, 0, 0)
    fun radioSetBand(am: Boolean): Boolean = write(RADIO, 5, if (am) 2 else 0)
    fun radioToggleLocal(): Boolean = write(RADIO, 4, if (_radio.value.local) 0 else 1)

    fun doorsText(doors: Int): String? {
        if (doors == 0) return null
        val names = listOfNotNull(
            "Front left".takeIf { doors and 1 != 0 }, "Front right".takeIf { doors and 2 != 0 },
            "Rear left".takeIf { doors and 4 != 0 }, "Rear right".takeIf { doors and 8 != 0 },
            "Boot".takeIf { doors and 16 != 0 }, "Bonnet".takeIf { doors and 32 != 0 },
        )
        return names.joinToString(", ") + if (names.size == 1) " open" else " open"
    }
}
