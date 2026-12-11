package app.roomeq.android.core.analysis

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** How a smoothing "width" w (in octaves) maps to the Gaussian kernel. */
enum class WidthDefinition {
    /** sigma = w / sqrt(12): the Gaussian has the variance of a rectangular window of width w (default). */
    RECTANGLE_EQUIVALENT,
    /** FWHM = w: sigma = w / (2 sqrt(2 ln 2)). */
    FWHM,
}

/**
 * Smoothing width law: octave fraction piecewise-linear in log10(f) through three anchors
 * (lowOct for f <= lowHz, midOct at midHz, highOct for f >= highHz). Defaults 1/48 oct <= 100 Hz, 1/6 oct at 1 kHz,
 * 1/3 oct >= 10 kHz, the three anchor values REW documents for "Var" smoothing. The interpolation between anchors is OUR
 * construction, not REW's (REW's is not published): label it "variable smoothing".
 */
data class SmoothingLaw(
    val lowHz: Double = 100.0, val midHz: Double = 1000.0, val highHz: Double = 10000.0,
    val lowOct: Double = 1.0 / 48, val midOct: Double = 1.0 / 6, val highOct: Double = 1.0 / 3,
) {
    fun widthOct(f: Double): Double {
        if (f <= lowHz) return lowOct
        if (f >= highHz) return highOct
        return if (f <= midHz) {
            lowOct + (midOct - lowOct) * (log10(f) - log10(lowHz)) / (log10(midHz) - log10(lowHz))
        } else {
            midOct + (highOct - midOct) * (log10(f) - log10(midHz)) / (log10(highHz) - log10(midHz))
        }
    }

    /** The same law with every width multiplied by [k] (1.0 = identical, 2.0 = twice as wide / smoother, 0.5 = finer). */
    fun scaled(k: Double): SmoothingLaw = if (k == 1.0) this else copy(lowOct = lowOct * k, midOct = midOct * k, highOct = highOct * k)

    companion object { val DEFAULT = SmoothingLaw() }
}

/**
 * Energy (power) smoothing with a Gaussian kernel in log2(f): for each point the average of 10^(dB/10) weighted by
 * exp(-d^2/(2 sigma^2)) over points within +-3 sigma (d in octaves), weights multiplied by the local log-spacing so
 * any ascending grid works; weights are renormalised by what exists, which handles the edges.
 * When sigma is much smaller than the grid spacing the output equals the input (nothing to average).
 */
object VariableSmoothing {
    fun sigmaOct(widthOct: Double, def: WidthDefinition): Double = when (def) {
        WidthDefinition.RECTANGLE_EQUIVALENT -> widthOct / sqrt(12.0)
        WidthDefinition.FWHM -> widthOct / (2.0 * sqrt(2.0 * ln(2.0)))
    }

    /** Smooth [levelDb] (power dB) with the width law. Returns power dB. */
    fun smooth(
        freqHz: DoubleArray, levelDb: DoubleArray,
        law: SmoothingLaw = SmoothingLaw.DEFAULT,
        definition: WidthDefinition = WidthDefinition.RECTANGLE_EQUIVALENT,
    ): DoubleArray = smoothWith(freqHz, levelDb, definition) { law.widthOct(it) }

    /** Fixed 1/N-octave smoothing, e.g. `fixedOctave(f, db, 6)` for 1/6 octave. */
    fun fixedOctave(
        freqHz: DoubleArray, levelDb: DoubleArray, fraction: Double,
        definition: WidthDefinition = WidthDefinition.RECTANGLE_EQUIVALENT,
    ): DoubleArray = smoothWith(freqHz, levelDb, definition) { 1.0 / fraction }

    fun smoothWith(
        freqHz: DoubleArray, levelDb: DoubleArray, definition: WidthDefinition, widthOct: (Double) -> Double,
    ): DoubleArray {
        val n = freqHz.size
        require(levelDb.size == n)
        if (n == 0) return DoubleArray(0)
        if (n == 1) return doubleArrayOf(levelDb[0])
        val l2 = DoubleArray(n) { ln(freqHz[it]) / ln(2.0) }
        val p = DoubleArray(n) { 10.0.pow(levelDb[it] / 10.0) }
        val dl = DoubleArray(n) { i ->
            val a = if (i == 0) l2[1] - l2[0] else l2[i] - l2[i - 1]
            val b = if (i == n - 1) l2[n - 1] - l2[n - 2] else l2[i + 1] - l2[i]
            if (n == 1) 1.0 else 0.5 * (a + b)
        }
        val out = DoubleArray(n)
        for (i in 0 until n) {
            val sigma = max(sigmaOct(widthOct(freqHz[i]), definition), 1e-9)
            val reach = 3.0 * sigma
            var sw = 0.0; var sp = 0.0
            var j = i
            while (j >= 0 && l2[i] - l2[j] <= reach) { val d = (l2[j] - l2[i]) / sigma; val w = exp(-0.5 * d * d) * dl[j]; sw += w; sp += w * p[j]; j-- }
            j = i + 1
            while (j < n && l2[j] - l2[i] <= reach) { val d = (l2[j] - l2[i]) / sigma; val w = exp(-0.5 * d * d) * dl[j]; sw += w; sp += w * p[j]; j++ }
            out[i] = 10.0 * log10(sp / sw)
        }
        return out
    }

}
