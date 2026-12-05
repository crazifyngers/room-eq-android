package app.roomeq.android.core.fit

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Synthetic in-room responses with known features. Modes/dips are resonance shapes (|1/(1 + jQ(f/f0 - f0/f))| style),
 * NOT the RBJ biquad the fitter uses, so a perfect fit is not built in.
 */
class SyntheticRoom {
    private val features = mutableListOf<(Double) -> Double>()

    /** Second-order resonance of height [db] (negative for a dip/null) and quality [q] at [f0]. */
    fun resonance(f0: Double, db: Double, q: Double) = apply {
        features += { f ->
            val x = q * (f / f0 - f0 / f)
            val g = 10.0.pow(db / 20.0)
            // sqrt((g^2 + x^2) / (1 + x^2)): g at f0, 1 far away. Not the RBJ shape.
            20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
        }
    }

    /** Speaker roll-off: n-th order Butterworth high-pass at [fc]. */
    fun highPass(fc: Double, order: Int) = apply {
        features += { f -> -10 * log10(1 + (fc / f).pow(2 * order)) }
    }

    /** Linear tilt in dB/octave above [fromHz] (positive = rising treble). */
    fun tilt(fromHz: Double, dbPerOctave: Double) = apply {
        features += { f -> if (f <= fromHz) 0.0 else dbPerOctave * log2(f / fromHz) }
    }

    /** Small deterministic ripple (+-amp dB) so the data is not perfectly smooth. */
    fun ripple(amp: Double = 0.3) = apply {
        features += { f -> amp * (0.6 * sin(2 * PI * 3.1 * log2(f)) + 0.4 * sin(2 * PI * 7.3 * log2(f) + 1.0)) }
    }

    fun offset(db: Double) = apply { features += { db } }

    fun db(f: Double) = features.sumOf { it(f) }
    fun evaluate(freqs: DoubleArray) = DoubleArray(freqs.size) { db(freqs[it]) }

    companion object {
        /** A 1/48-octave measurement grid 15 Hz-20 kHz, like the analysis's output. */
        val GRID: DoubleArray = LogGrid.create(15.0, 20_000.0, 48)

        @Suppress("unused")
        fun maxOf(a: DoubleArray) = a.fold(Double.NEGATIVE_INFINITY) { m, v -> max(m, v) }
    }
}
