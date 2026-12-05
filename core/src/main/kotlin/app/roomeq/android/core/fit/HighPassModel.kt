package app.roomeq.android.core.fit

import kotlin.math.PI
import kotlin.math.cos

/**
 * v0.2.8: the response of Music Assistant's built-in high-pass filter (a `high_low_pass` DSP filter, mode high_pass), so the fit can
 * compare a measurement that already contains it with the target, and never place a band against its roll-off.
 *
 * Music Assistant builds the filter as a cascade of second-order Butterworth sections (server 2.10.15 helpers/dsp.py:231-243):
 * order = slope / 6, and for section k in 0 until order/2 the pole Q is 1 / (2 cos(pi (2k+1) / (2 order))). Slope 12 is one section
 * (Q 0.7071), slope 24 two (Q 0.5412 and 1.3066). Each section is the cookbook high-pass biquad of [Biquad] (b0 = (1+cos w0)/2 ...,
 * alpha = sin w0 / 2Q) at the STREAM's sample rate [sampleRate], the same maths as `_pass_biquad_params` (dsp.py:279-300).
 */
object HighPassModel {
    val SLOPES = listOf(12, 24)

    /** The section Qs of a [slopeDb] dB/octave Butterworth high-pass, in Music Assistant's order. */
    fun sectionQs(slopeDb: Int): List<Double> {
        require(slopeDb == 12 || slopeDb == 24 || slopeDb == 48) { "slope must be 12, 24 or 48\u00A0dB/octave" }
        val order = slopeDb / 6
        return (0 until order / 2).map { 1.0 / (2.0 * cos(PI * (2 * it + 1) / (2.0 * order))) }
    }

    /** The sections as bands, for [Biquad]. */
    fun bands(slopeDb: Int, frequencyHz: Double): List<Band> = sectionQs(slopeDb).map { Band(BandType.HIGH_PASS, frequencyHz, 0.0, it) }

    /** Magnitude (dB, 0 in the pass band) of the whole filter at each of [frequencies]. */
    fun responseDb(frequencies: DoubleArray, slopeDb: Int, frequencyHz: Double, sampleRate: Double = 48_000.0): DoubleArray =
        EqCurve.sumDb(bands(slopeDb, frequencyHz), frequencies, sampleRate)
}
