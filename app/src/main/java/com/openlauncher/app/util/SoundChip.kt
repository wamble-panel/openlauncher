package com.openlauncher.app.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** One setting for the sound chip: index, value and, on the Rohm, the band's filter. */
class ChipWrite(val index: Int, val value: Int, val filter: ByteArray? = null)

/** What a sound chip reports about itself. */
abstract class ChipState(protected val b: ByteArray) {
    val mode get() = b[0].toInt()
    abstract val custom: Boolean
    open val rate get() = 48000
    fun text() = b.joinToString(",")
}

/** How one kind of sound chip is read and set. */
interface ChipModel {
    /** The mode that plays the hand-set curve. */
    val customMode: Int
    /** Null when it does not look like this chip's report: then MMI must not touch the chip. */
    fun parse(b: ByteArray): ChipState?
    /** The level of each band, 0 = flat, for MMI's ten-band curve. */
    fun levels(g: FloatArray, now: ChipState): IntArray
    fun band(b: Int, level: Int, now: ChipState, first: Boolean): List<ChipWrite>
    /** The hand-set curve as it was. */
    fun back(old: ChipState, now: ChipState): List<ChipWrite>
    fun fromText(s: String): ChipState? = runCatching { parse(s.split(",").map { it.toByte() }.toByteArray()) }.getOrNull()

    companion object {
        fun of(type: Int?): ChipModel? = when (type) { RohmEq.ROHM -> RohmEq; TwelveBandEq.TYPE -> TwelveBandEq; else -> null }
    }
}

/**
 * Sound chip type 3, the one in the Astra's unit: twelve levels at index 11-22 (0..14,
 * 7 = flat), no filter numbers. Mode 0 plays them, modes 1-8 are the vendor's presets.
 * What one step is worth is not written anywhere; 2 dB is usual for this family of chips.
 */
object TwelveBandEq : ChipModel {
    const val TYPE = 3
    const val BANDS = 12
    const val FLAT = 7
    const val STEP_DB = 2f
    private const val FIRST = 11
    /** The vendor's own presets never go further than this. */
    private const val MAX_UP = 6
    private const val MAX_DOWN = 6
    val CENTRES = intArrayOf(60, 80, 100, 120, 500, 1000, 1500, 2000, 7500, 10000, 12000, 15000)

    class State(b: ByteArray) : ChipState(b) {
        fun level(band: Int) = b[FIRST + band].toInt()
        override val custom get() = mode == 0
    }

    override val customMode = 0
    override fun parse(b: ByteArray): State? = b.takeIf {
        it.size >= 23 && it[0] in 0..8 && it[6] in 0..18 && it[7] in 0..18 && (11..22).all { i -> it[i] in 0..14 }
    }?.let { State(it.copyOf(23)) }
    override fun levels(g: FloatArray, now: ChipState) =
        IntArray(BANDS) { (RohmEq.curveAt(g, CENTRES[it].toDouble()) / STEP_DB).roundToInt().coerceIn(-MAX_DOWN, MAX_UP) }
    override fun band(b: Int, level: Int, now: ChipState, first: Boolean) = listOf(ChipWrite(FIRST + b, FLAT + level))
    override fun back(old: ChipState, now: ChipState) = (0 until BANDS).map { ChipWrite(FIRST + it, (old as State).level(it)) }
}

/**
 * The Rohm sound chip's 16-band equaliser, with the vendor EQ app's filter maths:
 * per band a level (0..28, 14 = flat, 1 dB steps) and five filter numbers. Everything
 * the speakers play goes through it, the FM radio too.
 */
object RohmEq : ChipModel {
    const val BANDS = 16
    const val FLAT = 14
    const val MAX_DB = 12
    const val Q = 2.2
    /** The middle one of the three frequencies the vendor app offers per band. */
    val CENTRES = intArrayOf(30, 60, 95, 150, 235, 375, 600, 860, 1100, 1500, 2400, 3800, 6000, 9500, 14000, 17000)

    private fun filter(rate: Int, db: Double, q: Double, hz: Int): DoubleArray {
        val a = 10.0.pow(db / 40)
        val w = 2 * PI * hz / rate
        val alpha = sin(w) * 10.0.pow(abs(db) / 40) / (2 * q)
        val n = 1 + alpha / a
        return doubleArrayOf((1 + alpha * a) / n, -2 * cos(w) / n, (1 - alpha * a) / n, 2 * cos(w) / n, -(1 - alpha / a) / n)
    }

    /** The 20 bytes the chip takes for one band: five numbers, 27 fraction bits each. */
    fun bytes(rate: Int, db: Double, q: Double, hz: Int): ByteArray {
        val out = ByteArray(20)
        filter(rate, db, q, hz).forEachIndexed { i, c ->
            val v = (c * (1 shl 27)).toLong()
            for (k in 0..3) out[i * 4 + k] = (v shr (24 - 8 * k)).toByte()
        }
        return out
    }

    /** What all bands together do at [hz], in dB. */
    fun response(levels: DoubleArray, rate: Int, hz: Double): Double {
        val w = 2 * PI * hz / rate
        var total = 0.0
        for (b in levels.indices) {
            if (levels[b] == 0.0) continue
            val (b0, b1, b2, a1, a2) = filter(rate, levels[b], Q, CENTRES[b])
            val top = hypot(b0 + b1 * cos(w) + b2 * cos(2 * w), b1 * sin(w) + b2 * sin(2 * w))
            val bottom = hypot(1 - a1 * cos(w) - a2 * cos(2 * w), a1 * sin(w) + a2 * sin(2 * w))
            total += 20 * log10(top / bottom)
        }
        return total
    }

    /** MMI's ten bands read at any frequency (straight line between them, log scale). */
    fun curveAt(g: FloatArray, hz: Double): Double {
        val x = (ln(hz / 31.25) / ln(2.0)).coerceIn(0.0, 9.0)
        val i = x.toInt().coerceIn(0, 8)
        return g[i] + (g[i + 1] - g[i]) * (x - i)
    }

    /**
     * The 16 levels (whole dB) whose sum follows MMI's ten-band curve. Neighbouring bands
     * overlap, so copying the curve band by band would come out too strong.
     */
    fun fit(g: FloatArray, rate: Int): IntArray {
        val want = DoubleArray(BANDS) { curveAt(g, CENTRES[it].toDouble()) }
        if (want.all { abs(it) < 0.25 }) return IntArray(BANDS)
        val level = want.copyOf()
        repeat(30) {
            val now = DoubleArray(BANDS) { response(level, rate, CENTRES[it].toDouble()) }
            for (b in 0 until BANDS) level[b] = (level[b] + 0.4 * (want[b] - now[b])).coerceIn(-MAX_DB.toDouble(), MAX_DB.toDouble())
        }
        return IntArray(BANDS) { level[it].roundToInt() }
    }

    /** The chip's own report (message 257): mode, levels, widths (Q x 10), sample rate. */
    class State(b: ByteArray) : ChipState(b) {
        fun level(band: Int) = b[1 + band].toInt()
        fun width(band: Int) = b[17 + band].toInt()
        override val rate get() = if (b[33].toInt() == 0) 44100 else 48000
        /** Modes under 6 are the hand-set curve, the others the vendor's presets. */
        override val custom get() = mode < 6
    }

    override val customMode = 1
    override fun parse(b: ByteArray): State? = b.takeIf {
        it.size >= 34 && it[0] in 0..20 && (1..16).all { i -> it[i] in 0..28 } && (17..32).all { i -> it[i] in 1..100 } && it[33] in 0..1
    }?.let { State(it.copyOf(34)) }
    override fun levels(g: FloatArray, now: ChipState) = fit(g, now.rate)
    override fun band(b: Int, level: Int, now: ChipState, first: Boolean) = listOfNotNull(
        ChipWrite(b + 1, FLAT + level, bytes(now.rate, level.toDouble(), Q, CENTRES[b])),
        if (first) ChipWrite(b + 17, (Q * 10).roundToInt()) else null,
    )
    override fun back(old: ChipState, now: ChipState): List<ChipWrite> = (old as State).let { o ->
        (0 until BANDS).flatMap { b ->
            val db = (o.level(b) - FLAT).toDouble()
            listOf(ChipWrite(b + 1, o.level(b), bytes(now.rate, db, o.width(b) / 10.0, CENTRES[b])), ChipWrite(b + 17, o.width(b)))
        }
    }

    /** Firmware text such as "x-y-z-abc6…": the 4th character of the 4th part is the sound chip. */
    fun chipType(version: String): Int? = version.split("-").getOrNull(3)?.getOrNull(3)?.digitToIntOrNull(16)

    const val ROHM = 6
}

/**
 * Hands the equaliser over to the sound chip and back. Before anything is written, the
 * chip must be a kind MMI knows, have reported its settings, and answer when switched to its
 * hand-set curve. Its levels and widths are saved first, and written back when switched off.
 * The chip does not report the exact frequency of each band, so those come back as the middle
 * one of the vendor app's three: a hand-set vendor curve may return slightly different.
 */
class ChipControl(
    /** Sends one setting: index, value and, for a band, its filter. */
    private val send: (index: Int, value: Int, filter: ByteArray?) -> Unit,
    private val ask: () -> Unit,
    /** "old mode|old hand-set curve"; kept while the chip is in use. */
    private var saved: String?,
    private val save: (String?) -> Unit,
) {
    enum class Phase { OFF, WAITING, ON }

    var type: Int? = null
    private val model get() = ChipModel.of(type)
    var state: ChipState? = null
        private set
    var phase = Phase.OFF
        private set
    private var oldMode = 1
    private var curve = FloatArray(10)
    private var sent: IntArray? = null

    val usable get() = model != null && state != null
    /** The chip does the equalising (or will as soon as it reports after a restart). */
    val on get() = phase == Phase.ON

    fun onState(b: ByteArray) {
        val s = model?.parse(b) ?: return
        val rateChanged = state?.rate.let { it != null && it != s.rate }
        state = s
        when {
            phase == Phase.WAITING && s.custom -> {
                saved = "$oldMode|${s.text()}"
                save(saved)
                begin()
            }
            // After a restart: carry on with the chip, as chosen before.
            phase == Phase.OFF && saved != null -> begin()
            phase == Phase.ON && rateChanged -> push(true)
        }
    }

    private fun begin() {
        val m = model ?: return
        phase = Phase.ON
        send(0, m.customMode, null)
        push(true)
    }

    fun enable(): Boolean {
        val s = state
        if (!usable || s == null) return false
        if (phase != Phase.OFF) return true
        phase = Phase.WAITING
        oldMode = s.mode
        send(0, model!!.customMode, null)
        ask()
        return true
    }

    /** No answer: put the mode back and leave the chip alone. */
    fun giveUp() {
        if (phase != Phase.WAITING) return
        send(0, oldMode, null)
        phase = Phase.OFF
    }

    fun setCurve(g: FloatArray) {
        curve = g.copyOf()
        if (phase == Phase.ON) push(false)
    }

    private fun push(all: Boolean) {
        val s = state ?: return
        val m = model ?: return
        val levels = m.levels(curve, s)
        val before = sent.takeIf { !all }
        for (b in levels.indices) {
            if (before != null && before[b] == levels[b]) continue
            m.band(b, levels[b], s, before == null).forEach { send(it.index, it.value, it.filter) }
        }
        sent = levels
    }

    /** Back to what the chip had before MMI. */
    fun disable() {
        if (phase == Phase.WAITING) return giveUp()
        val mode = saved?.substringBefore('|')?.toIntOrNull()
        val m = model
        val old = saved?.substringAfter('|')?.let { m?.fromText(it) }
        if (phase == Phase.ON && mode != null && old != null && m != null) {
            m.back(old, state ?: old).forEach { send(it.index, it.value, it.filter) }
            send(0, mode, null)
        }
        phase = Phase.OFF
        saved = null
        sent = null
        save(null)
    }
}

/** [ChipControl] connected to the car. Off until switched on in the equaliser page. */
object SoundChip {
    const val AUDIO = 257
    const val VERSION = 266
    private const val ASK = 255
    private val main = Handler(Looper.getMainLooper())
    private var control: ChipControl? = null

    val usable get() = control?.usable == true
    val on get() = control?.on == true
    val type: Int? get() = control?.type

    fun init(c: Context) {
        if (control != null) return
        val p = c.applicationContext.getSharedPreferences("mmi_chip", Context.MODE_PRIVATE)
        control = ChipControl(
            send = { i, v, f -> if (f == null) CarCore.write(AUDIO, i, v) else CarCore.writeObject(AUDIO, i, v, f) },
            ask = { CarCore.write(AUDIO, ASK) },
            saved = p.getString("saved", null),
            save = { s -> p.edit().putString("saved", s).apply() },
        )
        CarCore.write(VERSION, ASK)
        main.postDelayed({ CarCore.write(AUDIO, ASK) }, 300)
    }

    fun onVersion(text: String) {
        control?.type = RohmEq.chipType(text)
        TwBridge.log("SoundChip: type ${control?.type} (firmware $text)")
        // The levels may have come before the type was known.
        CarCore.write(AUDIO, ASK)
    }

    fun onState(b: ByteArray) {
        val was = on
        Amplifier.heard(b, type)
        control?.onState(b)
        if (on != was) SoundEngine.chipChanged()
    }

    private var next = FloatArray(10)
    private val sendCurve = Runnable { control?.setCurve(next) }

    /** The curve to play; sent when the finger rests, not for every step of a drag. */
    fun setCurve(g: FloatArray) {
        next = g.copyOf()
        main.removeCallbacks(sendCurve)
        main.postDelayed(sendCurve, 250)
    }

    fun setOn(want: Boolean): Boolean {
        val k = control ?: return false
        if (!want) {
            k.disable()
            SoundEngine.chipChanged()
            return true
        }
        k.setCurve(SoundEngine.wanted())
        val asked = k.enable()
        main.postDelayed({
            if (k.phase == ChipControl.Phase.WAITING) {
                TwBridge.log("SoundChip: no answer, left as it was")
                k.giveUp()
            }
        }, 2500)
        return asked
    }
}
