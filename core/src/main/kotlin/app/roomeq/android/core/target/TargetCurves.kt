package app.roomeq.android.core.target

import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.fit.Biquad
import app.roomeq.android.core.fit.LogGrid
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min

/** A target (house) curve: dB relative offsets as a function of frequency. Its absolute level is fitted later. */
interface TargetCurve {
    val name: String
    /** Provenance and anything assumed (shown in the app). */
    val notes: String
    fun db(frequencyHz: Double): Double
    fun evaluate(frequencies: DoubleArray): DoubleArray = DoubleArray(frequencies.size) { db(frequencies[it]) }
}

/** A curve from (frequency, dB) points: linear in log f between points, end values held. */
class TabulatedCurve(
    override val name: String,
    val frequencies: DoubleArray,
    val values: DoubleArray,
    override val notes: String = "",
) : TargetCurve {
    init {
        require(frequencies.size == values.size && frequencies.size >= 2) { "a curve needs at least 2 points" }
        for (i in frequencies.indices) require(frequencies[i] > 0 && values[i].isFinite()) { "bad point $i" }
        for (i in 1 until frequencies.size) require(frequencies[i] > frequencies[i - 1]) { "frequencies must be ascending" }
    }

    override fun db(frequencyHz: Double): Double = LogGrid.interpolate(frequencies, values, frequencyHz)

    /** Same curve shifted so it reads 0 dB at [hz]. */
    fun anchoredAt(hz: Double = 1000.0): TabulatedCurve {
        val off = db(hz)
        return TabulatedCurve(name, frequencies, DoubleArray(values.size) { values[it] - off }, notes)
    }
}

/** Parameters of a REW-style room curve (REW help eqwindow.html / newin5.30.html). */
data class RoomCurveParams(
    val lfRiseStartHz: Double = 200.0,
    val lfRiseEndHz: Double = 20.0,
    val lfRiseDbPerOctave: Double = 1.0,
    val hfFallStartHz: Double = 1000.0,
    val hfFallDbPerOctave: Double = 0.5,
) {
    init {
        require(lfRiseEndHz > 0 && lfRiseStartHz >= lfRiseEndHz && hfFallStartHz > 0)
        require(lfRiseDbPerOctave in -12.0..12.0 && hfFallDbPerOctave in -12.0..12.0) { "REW allows ±12\u00A0dB/oct" }
    }
}

/** The built-in targets. Each `notes` says where it comes from and what is assumed. */
/** Built-in curve names carried a year up to 0.3.5.4; older saved sessions, labels and events still hold them. */
object LegacyNames {
    private val map = listOf("Harman 2013" to "Harman", "B&K 1974" to "B&K")
    /** Every old built-in name in [text] replaced by the current one (whole text, so "Harman 2013 \u00B7 refine pass 1" works). */
    fun migrate(text: String): String = map.fold(text) { t, (old, new) -> t.replace(old, new) }
}

object BuiltInTargets {
    /** The names of [all], for lists that need no curve (the curve itself depends on the session's sample rate). */
    val NAMES: List<String> = listOf("Flat", "Harman", "B&K", "Olive/Toole slope", "Room curve")

    val FLAT: TargetCurve = object : TargetCurve {
        override val name = "Flat"
        override val notes = "0\u00A0dB at every frequency."
        override fun db(frequencyHz: Double) = 0.0
    }

    /**
     * Harman in-room target, consensus approximation (v0.3.1). The Olive/Welti/McMullin AES 2013 target itself is not freely published,
     * so this is our own fit (0.056 dB RMS, 0.11 dB max) of two RBJ shelves to the median of six free approximations: audioheritage
     * "Harman Curve.txt", davidemerson/audio-configurations harman_house_curve.txt (MIT), Julio21-ai "Harman prefered curve.txt",
     * Nono Tuning Tool "Harman", teolbb/curveforge olive_welti_inroom (MIT) and the joachimth/mk3-reference-loudspeaker rule (MIT).
     * They are references only: no data of theirs is copied. Low shelf 100.5 Hz +6.47 dB Q 0.652, high shelf 5607 Hz -4.84 dB Q 0.336,
     * evaluated with the same RBJ shelves Music Assistant uses, at 48 kHz.
     *
     * The name is "Harman" (older saves say "Harman 2013"; [LegacyNames] maps them): saved sessions store the target by name, so a saved Harman curve refitted with this version uses
     * this curve (its stored fit keeps the bands it was fitted with). Before 0.3.1 it was +6.6 dB @105 Hz and -2.4 dB @2.5 kHz, Q 0.7071.
     */
    fun harman2013(sampleRate: Double): TargetCurve = object : TargetCurve {
        private val ls = Band(BandType.LOW_SHELF, 100.5, 6.47, 0.652)
        private val hs = Band(BandType.HIGH_SHELF, 5607.0, -4.84, 0.336)
        override val name = "Harman"
        override val notes = "Harman in-room target, consensus approximation: our fit to the median of six free approximations " +
            "(the 2013 AES target itself is not published). Low shelf +6.47\u00A0dB @100.5\u00A0Hz Q\u00A00.652, high shelf -4.84\u00A0dB @5607\u00A0Hz Q\u00A00.336."
        override fun db(frequencyHz: Double) =
            Biquad.magnitudeDb(ls, min(frequencyHz, sampleRate / 2 * 0.999), sampleRate) +
                Biquad.magnitudeDb(hs, min(frequencyHz, sampleRate / 2 * 0.999), sampleRate)
    }

    /**
     * B&K (Application Note 17-197, Fig. 5): our own digitisation of the graph (+-0.3 dB), 1/3-octave points,
     * dB re 1 kHz (digitised from the published figure).
     */
    val BK_1974: TabulatedCurve = TabulatedCurve(
        "B&K",
        doubleArrayOf(
            20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0, 200.0, 250.0, 315.0, 400.0, 500.0, 630.0,
            800.0, 1000.0, 1250.0, 1600.0, 2000.0, 2500.0, 3150.0, 4000.0, 5000.0, 6300.0, 8000.0, 10000.0, 12500.0,
            16000.0, 20000.0,
        ),
        doubleArrayOf(
            1.77, 1.92, 2.08, 2.15, 2.19, 2.19, 2.15, 2.07, 1.98, 1.85, 1.62, 1.49, 1.34, 1.12, 0.91, 0.59,
            0.30, 0.00, -0.26, -0.72, -0.83, -1.03, -1.39, -1.76, -2.07, -2.46, -2.77, -3.08, -3.47,
            -3.76, -4.06,
        ),
        "B&K Application Note 17-197 (1974) Fig. 5, digitized by us from the scanned graph (+-0.3\u00A0dB); no table was published.",
    )

    /** Olive/Toole: in-room response falling about 1 dB per octave over 20 Hz-20 kHz (Olive, Acoustics Today 18(1) 2022 p.58); 0 dB at 1 kHz. */
    fun oliveToole(dbPerOctave: Double = -1.0): TargetCurve = object : TargetCurve {
        override val name = "Olive/Toole slope"
        override val notes = "Olive 2022 (Acoustics Today 18(1) p.58): falls ~1\u00A0dB/octave from 20\u00A0Hz to 20\u00A0kHz; anchored 0\u00A0dB at 1\u00A0kHz."
        override fun db(frequencyHz: Double) = dbPerOctave * log2(frequencyHz / 1000.0)
    }

    /**
     * REW-style room curve: rises at [RoomCurveParams.lfRiseDbPerOctave] from lfRiseStart down to lfRiseEnd (held below),
     * falls at hfFallDbPerOctave above hfFallStart. Default values are those in REW's help screenshot (UNVERIFIED as REW's defaults).
     */
    fun roomCurve(p: RoomCurveParams = RoomCurveParams()): TargetCurve = object : TargetCurve {
        override val name = "Room curve"
        override val notes = "REW-style: LF rise ${p.lfRiseStartHz}->${p.lfRiseEndHz}\u00A0Hz at ${p.lfRiseDbPerOctave}\u00A0dB/oct, " +
            "HF fall from ${p.hfFallStartHz}\u00A0Hz at ${p.hfFallDbPerOctave}\u00A0dB/oct."
        override fun db(frequencyHz: Double): Double {
            val fl = frequencyHz.coerceIn(p.lfRiseEndHz, p.lfRiseStartHz)
            val lf = p.lfRiseDbPerOctave * log2(p.lfRiseStartHz / fl)
            val hf = -p.hfFallDbPerOctave * log2(max(frequencyHz, p.hfFallStartHz) / p.hfFallStartHz)
            return lf + hf
        }
    }

    fun all(sampleRate: Double): List<TargetCurve> = listOf(FLAT, harman2013(sampleRate), BK_1974, oliveToole(), roomCurve())
}

/**
 * Target level: the target is shifted so its mean over [lowHz, highHz] (300 Hz-3 kHz, as MA's draft target.py) equals the
 * measurement's mean there. Mean is weighted by log-frequency spacing, so any grid works.
 */
object TargetLevel {
    fun offsetDb(frequencies: DoubleArray, measuredDb: DoubleArray, targetDb: DoubleArray, lowHz: Double = 300.0, highHz: Double = 3000.0): Double {
        require(frequencies.size == measuredDb.size && frequencies.size == targetDb.size)
        var sw = 0.0
        var s = 0.0
        for (i in frequencies.indices) {
            val f = frequencies[i]
            if (f < lowHz || f > highHz) continue
            val left = if (i > 0) ln(f / frequencies[i - 1]) else 0.0
            val right = if (i < frequencies.size - 1) ln(frequencies[i + 1] / f) else 0.0
            val w = (left + right) / 2
            s += w * (measuredDb[i] - targetDb[i])
            sw += w
        }
        require(sw > 0) { "measurement has no points between $lowHz and $highHz Hz" }
        return s / sw
    }

    /** Mean of [valuesDb] over [lowHz, highHz], weighted by log-frequency spacing like [offsetDb] (the level of the 0 dB line). */
    fun meanDb(frequencies: DoubleArray, valuesDb: DoubleArray, lowHz: Double = 300.0, highHz: Double = 3000.0): Double {
        require(frequencies.size == valuesDb.size)
        var sw = 0.0
        var s = 0.0
        for (i in frequencies.indices) {
            val f = frequencies[i]
            if (f < lowHz || f > highHz) continue
            val left = if (i > 0) ln(f / frequencies[i - 1]) else 0.0
            val right = if (i < frequencies.size - 1) ln(frequencies[i + 1] / f) else 0.0
            val w = (left + right) / 2
            s += w * valuesDb[i]
            sw += w
        }
        require(sw > 0) { "no points between $lowHz and $highHz Hz" }
        return s / sw
    }

    /** The target evaluated on [frequencies] and moved to the measurement's level. */
    fun alignedTargetDb(frequencies: DoubleArray, measuredDb: DoubleArray, curve: TargetCurve, lowHz: Double = 300.0, highHz: Double = 3000.0): DoubleArray {
        val t = curve.evaluate(frequencies)
        val off = offsetDb(frequencies, measuredDb, t, lowHz, highHz)
        return DoubleArray(t.size) { t[it] + off }
    }
}
