package app.roomeq.android.core.fit

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Parametric EQ band types, named and serialised exactly as Music Assistant's
 * `ParametricEQBandType` (music-assistant-models 1.1.205, music_assistant_models/dsp.py:54-63),
 * which is the models version pinned by MA server 2.10.8.
 */
enum class BandType(val maName: String, val hasGain: Boolean) {
    PEAK("peak", true),
    LOW_SHELF("low_shelf", true),
    HIGH_SHELF("high_shelf", true),
    HIGH_PASS("high_pass", false),
    LOW_PASS("low_pass", false),
    NOTCH("notch", false);

    companion object {
        fun fromMaName(name: String): BandType =
            entries.firstOrNull { it.maName == name } ?: throw IllegalArgumentException("Unknown band type '$name'")
    }
}

/** One PEQ band, with the same fields and meaning as MA's `ParametricEQBand` (channel is always ALL here). */
data class Band(
    val type: BandType,
    val frequency: Double,
    val gain: Double,
    val q: Double,
    val enabled: Boolean = true,
) {
    init {
        require(frequency > 0.0 && frequency <= 100_000.0) { "frequency out of range: $frequency" }
        require(q in 0.01..100.0) { "q out of range: $q" }
        require(gain in -60.0..60.0) { "gain out of range: $gain" }
    }
}

/** Normalised-by-nothing biquad coefficients `b0 b1 b2 / a0 a1 a2` exactly as MA passes them to ffmpeg `biquad=`. */
data class BiquadCoefficients(
    val b0: Double, val b1: Double, val b2: Double,
    val a0: Double, val a1: Double, val a2: Double,
)

/**
 * RBJ Audio-EQ-Cookbook biquads, matching Music Assistant 2.10.8 byte for byte in formula:
 * music_assistant/helpers/dsp.py at tag 2.10.8 (commit 59468f8), lines 114-175 (peak, low/high shelf, notch)
 * and 279-300 (`_pass_biquad_params`, high/low pass). MA uses `A = sqrt(10^(gain/20))`, `w0 = 2*pi*f0/fs`
 * with fs = the stream's sample rate, and `alpha = sin(w0)/(2*Q)` for EVERY type, shelves included
 * (so a shelf's "Q" is the cookbook Q, not the shelf-slope S; Q = 0.7071 is S = 1, the steepest
 * shelf without overshoot). Gain is ignored by high/low pass and notch, as in MA.
 */
object Biquad {
    fun coefficients(band: Band, sampleRate: Double): BiquadCoefficients {
        val a = sqrt(Math.pow(10.0, band.gain / 20.0))
        val w0 = 2.0 * PI * band.frequency / sampleRate
        val cw = cos(w0)
        val alpha = sin(w0) / (2.0 * band.q)
        return when (band.type) {
            BandType.PEAK -> BiquadCoefficients(
                1 + alpha * a, -2 * cw, 1 - alpha * a,
                1 + alpha / a, -2 * cw, 1 - alpha / a,
            )
            BandType.LOW_SHELF -> {
                val sa = 2 * sqrt(a) * alpha
                BiquadCoefficients(
                    a * ((a + 1) - (a - 1) * cw + sa), 2 * a * ((a - 1) - (a + 1) * cw), a * ((a + 1) - (a - 1) * cw - sa),
                    (a + 1) + (a - 1) * cw + sa, -2 * ((a - 1) + (a + 1) * cw), (a + 1) + (a - 1) * cw - sa,
                )
            }
            BandType.HIGH_SHELF -> {
                val sa = 2 * sqrt(a) * alpha
                BiquadCoefficients(
                    a * ((a + 1) + (a - 1) * cw + sa), -2 * a * ((a - 1) + (a + 1) * cw), a * ((a + 1) + (a - 1) * cw - sa),
                    (a + 1) - (a - 1) * cw + sa, 2 * ((a - 1) - (a + 1) * cw), (a + 1) - (a - 1) * cw - sa,
                )
            }
            BandType.HIGH_PASS -> BiquadCoefficients(
                (1 + cw) / 2, -(1 + cw), (1 + cw) / 2,
                1 + alpha, -2 * cw, 1 - alpha,
            )
            BandType.LOW_PASS -> BiquadCoefficients(
                (1 - cw) / 2, 1 - cw, (1 - cw) / 2,
                1 + alpha, -2 * cw, 1 - alpha,
            )
            BandType.NOTCH -> BiquadCoefficients(
                1.0, -2 * cw, 1.0,
                1 + alpha, -2 * cw, 1 - alpha,
            )
        }
    }

    /** Magnitude in dB of one band at [frequency] Hz. */
    fun magnitudeDb(band: Band, frequency: Double, sampleRate: Double): Double {
        val w = 2.0 * PI * frequency / sampleRate
        return magnitudeDb(coefficients(band, sampleRate), cos(w), cos(2 * w))
    }

    /** |H|^2 from precomputed cos(w), cos(2w): |b0 + b1 z^-1 + b2 z^-2|^2 on the unit circle. */
    internal fun magnitudeDb(c: BiquadCoefficients, cos1: Double, cos2: Double): Double {
        val num = c.b0 * c.b0 + c.b1 * c.b1 + c.b2 * c.b2 + 2 * (c.b0 * c.b1 + c.b1 * c.b2) * cos1 + 2 * c.b0 * c.b2 * cos2
        val den = c.a0 * c.a0 + c.a1 * c.a1 + c.a2 * c.a2 + 2 * (c.a0 * c.a1 + c.a1 * c.a2) * cos1 + 2 * c.a0 * c.a2 * cos2
        return 10.0 * log10(maxOf(num, 1e-300) / den)
    }
}

/** A frequency grid with cos(w), cos(2w) precomputed so many bands can be evaluated cheaply. */
class EqGrid(val frequencies: DoubleArray, val sampleRate: Double = 48_000.0) {
    private val cos1 = DoubleArray(frequencies.size) { cos(2 * PI * frequencies[it] / sampleRate) }
    private val cos2 = DoubleArray(frequencies.size) { cos(4 * PI * frequencies[it] / sampleRate) }

    val size: Int get() = frequencies.size

    fun bandDb(band: Band, out: DoubleArray = DoubleArray(size)): DoubleArray {
        if (!band.enabled) { out.fill(0.0); return out }
        val c = Biquad.coefficients(band, sampleRate)
        // v0.3.1: Biquad.magnitudeDb with the parts that do not depend on the frequency worked out once per band. Same operations in the
        // same order ((b0^2 + b1^2) + b2^2, then + (2*(b0*b1 + b1*b2))*cos1, then + ((2*b0)*b2)*cos2), so every value is bit for bit
        // the one magnitudeDb gives (BiquadAndExportTest checks it); the fitter calls this hundreds of millions of times per fit.
        val n0 = c.b0 * c.b0 + c.b1 * c.b1 + c.b2 * c.b2; val n1 = 2 * (c.b0 * c.b1 + c.b1 * c.b2); val n2 = 2 * c.b0 * c.b2
        val d0 = c.a0 * c.a0 + c.a1 * c.a1 + c.a2 * c.a2; val d1 = 2 * (c.a0 * c.a1 + c.a1 * c.a2); val d2 = 2 * c.a0 * c.a2
        val c1 = cos1; val c2 = cos2
        for (i in 0 until size) {
            val num = n0 + n1 * c1[i] + n2 * c2[i]
            val den = d0 + d1 * c1[i] + d2 * c2[i]
            out[i] = 10.0 * log10(maxOf(num, 1e-300) / den)
        }
        return out
    }

    /** Summed EQ magnitude (dB) of all enabled bands. */
    fun sumDb(bands: List<Band>): DoubleArray {
        val total = DoubleArray(size)
        val tmp = DoubleArray(size)
        for (b in bands) if (b.enabled) {
            bandDb(b, tmp)
            for (i in total.indices) total[i] += tmp[i]
        }
        return total
    }
}

/** Summed EQ helpers and the dense-grid check of the rule: summed EQ <= 0 dB at every frequency. */
object EqCurve {
    fun sumDb(bands: List<Band>, frequencies: DoubleArray, sampleRate: Double = 48_000.0): DoubleArray =
        EqGrid(frequencies, sampleRate).sumDb(bands)

    /** The dense check grid: 1/[pointsPerOctave] octave from [fMinHz] to just below Nyquist, plus every band centre. */
    fun verificationGrid(bands: List<Band>, sampleRate: Double = 48_000.0, pointsPerOctave: Int = 96, fMinHz: Double = 5.0): DoubleArray {
        val base = LogGrid.create(fMinHz, sampleRate / 2 * 0.999, pointsPerOctave)
        val centres = bands.map { it.frequency }.filter { it > fMinHz && it < sampleRate / 2 }
        return (base.toList() + centres).sorted().toDoubleArray()
    }

    /** Max of the summed EQ (dB) on the 1/96-octave verification grid. */
    fun maxSummedDb(bands: List<Band>, sampleRate: Double = 48_000.0, pointsPerOctave: Int = 96): Double {
        if (bands.none { it.enabled }) return 0.0
        return sumDb(bands, verificationGrid(bands, sampleRate, pointsPerOctave), sampleRate).max()
    }
}
