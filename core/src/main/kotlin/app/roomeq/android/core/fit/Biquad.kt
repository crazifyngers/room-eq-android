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
        val c = DoubleArray(6)
        coefficientsInto(band.type, band.frequency, band.gain, band.q, sampleRate, c)
        return BiquadCoefficients(c[0], c[1], c[2], c[3], c[4], c[5])
    }

    /** The same arithmetic as [coefficients] (which calls this) written into [c] = b0 b1 b2 a0 a1 a2, so the fitter's hot loop makes no objects. */
    fun coefficientsInto(type: BandType, frequency: Double, gain: Double, q: Double, sampleRate: Double, c: DoubleArray) {
        val a = sqrt(Math.pow(10.0, gain / 20.0))
        val w0 = 2.0 * PI * frequency / sampleRate
        val cw = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        when (type) {
            BandType.PEAK -> set(c, 1 + alpha * a, -2 * cw, 1 - alpha * a, 1 + alpha / a, -2 * cw, 1 - alpha / a)
            BandType.LOW_SHELF -> {
                val sa = 2 * sqrt(a) * alpha
                set(c, a * ((a + 1) - (a - 1) * cw + sa), 2 * a * ((a - 1) - (a + 1) * cw), a * ((a + 1) - (a - 1) * cw - sa),
                    (a + 1) + (a - 1) * cw + sa, -2 * ((a - 1) + (a + 1) * cw), (a + 1) + (a - 1) * cw - sa)
            }
            BandType.HIGH_SHELF -> {
                val sa = 2 * sqrt(a) * alpha
                set(c, a * ((a + 1) + (a - 1) * cw + sa), -2 * a * ((a - 1) + (a + 1) * cw), a * ((a + 1) + (a - 1) * cw - sa),
                    (a + 1) - (a - 1) * cw + sa, 2 * ((a - 1) - (a + 1) * cw), (a + 1) - (a - 1) * cw - sa)
            }
            BandType.HIGH_PASS -> set(c, (1 + cw) / 2, -(1 + cw), (1 + cw) / 2, 1 + alpha, -2 * cw, 1 - alpha)
            BandType.LOW_PASS -> set(c, (1 - cw) / 2, 1 - cw, (1 - cw) / 2, 1 + alpha, -2 * cw, 1 - alpha)
            BandType.NOTCH -> set(c, 1.0, -2 * cw, 1.0, 1 + alpha, -2 * cw, 1 - alpha)
        }
    }

    private fun set(c: DoubleArray, b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) {
        c[0] = b0; c[1] = b1; c[2] = b2; c[3] = a0; c[4] = a1; c[5] = a2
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
class EqGrid(val frequencies: DoubleArray, val sampleRate: Double) {
    private val cos1 = DoubleArray(frequencies.size) { cos(2 * PI * frequencies[it] / sampleRate) }
    private val cos2 = DoubleArray(frequencies.size) { cos(4 * PI * frequencies[it] / sampleRate) }

    val size: Int get() = frequencies.size

    fun bandDb(band: Band, out: DoubleArray = DoubleArray(size)): DoubleArray {
        if (!band.enabled) { out.fill(0.0); return out }
        return bandDb(band.type, band.frequency, band.gain, band.q, out)
    }

    /**
     * [bandDb] for a band that is switched on, given as its numbers (no [Band] or coefficient objects made; the same checks as [Band]'s,
     * the same arithmetic, so the values are bit for bit the ones of the Band overload).
     */
    fun bandDb(type: BandType, frequency: Double, gain: Double, q: Double, out: DoubleArray): DoubleArray {
        require(frequency > 0.0 && frequency <= 100_000.0) { "frequency out of range: $frequency" }
        require(q in 0.01..100.0) { "q out of range: $q" }
        require(gain in -60.0..60.0) { "gain out of range: $gain" }
        val c = coefScratch.get()
        Biquad.coefficientsInto(type, frequency, gain, q, sampleRate, c)
        // v0.3.1: Biquad.magnitudeDb with the parts that do not depend on the frequency worked out once per band. Same operations in the
        // same order ((b0^2 + b1^2) + b2^2, then + (2*(b0*b1 + b1*b2))*cos1, then + ((2*b0)*b2)*cos2), so every value is bit for bit
        // the one magnitudeDb gives (BiquadAndExportTest checks it); the fitter calls this hundreds of millions of times per fit.
        val b0 = c[0]; val b1 = c[1]; val b2 = c[2]; val a0 = c[3]; val a1 = c[4]; val a2 = c[5]
        val n0 = b0 * b0 + b1 * b1 + b2 * b2; val n1 = 2 * (b0 * b1 + b1 * b2); val n2 = 2 * b0 * b2
        val d0 = a0 * a0 + a1 * a1 + a2 * a2; val d1 = 2 * (a0 * a1 + a1 * a2); val d2 = 2 * a0 * a2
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
        sumDbInto(bands, total, DoubleArray(size))
        return total
    }

    /** [sumDb] into [total] (cleared first) with [tmp] as the one-band buffer; both at least [size] long. Same sums in the same order. */
    fun sumDbInto(bands: List<Band>, total: DoubleArray, tmp: DoubleArray) {
        java.util.Arrays.fill(total, 0, size, 0.0)
        for (b in bands) if (b.enabled) {
            bandDb(b, tmp)
            for (i in 0 until size) total[i] += tmp[i]
        }
    }

    private companion object {
        val coefScratch: ThreadLocal<DoubleArray> = ThreadLocal.withInitial { DoubleArray(6) }
    }
}

/** Summed EQ helpers and the dense-grid check of the rule: summed EQ <= 0 dB at every frequency. */
object EqCurve {
    fun sumDb(bands: List<Band>, frequencies: DoubleArray, sampleRate: Double): DoubleArray =
        EqGrid(frequencies, sampleRate).sumDb(bands)

    /** The dense check grid: 1/[pointsPerOctave] octave from [fMinHz] to just below Nyquist, plus every band centre. */
    fun verificationGrid(bands: List<Band>, sampleRate: Double, pointsPerOctave: Int = 96, fMinHz: Double = 5.0): DoubleArray {
        val base = LogGrid.create(fMinHz, sampleRate / 2 * 0.999, pointsPerOctave)
        val centres = bandCentres(bands, sampleRate, fMinHz)
        val all = base.copyOf(base.size + centres.size)
        System.arraycopy(centres, 0, all, base.size, centres.size)
        java.util.Arrays.sort(all)
        return all
    }

    private fun bandCentres(bands: List<Band>, sampleRate: Double, fMinHz: Double): DoubleArray {
        var n = 0
        for (b in bands) if (b.frequency > fMinHz && b.frequency < sampleRate / 2) n++
        val out = DoubleArray(n); var k = 0
        for (b in bands) if (b.frequency > fMinHz && b.frequency < sampleRate / 2) out[k++] = b.frequency
        return out
    }

    private class Verify(val grid: EqGrid) { val total = DoubleArray(grid.size); val tmp = DoubleArray(grid.size) }
    private val verifyCache = java.util.concurrent.ConcurrentHashMap<Triple<Double, Int, Double>, EqGrid>()
    private val scratch = ThreadLocal<Array<DoubleArray>>()

    /**
     * Max of the summed EQ (dB) of [bands] over the verification grid (the grid of [verificationGrid]), without building that grid: the 1/96-octave
     * part (its cos tables are made once and shared) and the band centres are evaluated apart and the larger max taken. Every point still gets its
     * sum over the bands in band order, so the value is the one `sumDb(bands, verificationGrid(...)).max()` gives.
     */
    fun maxSummedDb(bands: List<Band>, sampleRate: Double, pointsPerOctave: Int = 96): Double {
        if (bands.none { it.enabled }) return 0.0
        val grid = verifyCache.getOrPut(Triple(sampleRate, pointsPerOctave, 5.0)) { EqGrid(LogGrid.create(5.0, sampleRate / 2 * 0.999, pointsPerOctave), sampleRate) }
        val centres = EqGrid(bandCentres(bands, sampleRate, 5.0), sampleRate)
        val need = maxOf(grid.size, centres.size)
        var sc = scratch.get()
        if (sc == null || sc[0].size < need) { sc = arrayOf(DoubleArray(need), DoubleArray(need)); scratch.set(sc) }
        grid.sumDbInto(bands, sc[0], sc[1])
        var mx = sc[0][0]
        for (i in 1 until grid.size) mx = maxOf(mx, sc[0][i])
        if (centres.size > 0) {
            centres.sumDbInto(bands, sc[0], sc[1])
            for (i in 0 until centres.size) mx = maxOf(mx, sc[0][i])
        }
        return mx
    }
}
