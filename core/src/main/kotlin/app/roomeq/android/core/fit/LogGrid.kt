package app.roomeq.android.core.fit

import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.pow

/** Log-spaced frequency grids and log-frequency interpolation. */
object LogGrid {
    /** Points from [fMin] to [fMax] (both included) spaced 1/[pointsPerOctave] octave apart (last step may be shorter). */
    fun create(fMin: Double, fMax: Double, pointsPerOctave: Int): DoubleArray {
        require(fMin > 0 && fMax > fMin && pointsPerOctave > 0)
        val octaves = ln(fMax / fMin) / ln(2.0)
        val n = ceil(octaves * pointsPerOctave - 1e-9).toInt()
        val out = DoubleArray(n + 1) { fMin * 2.0.pow(it.toDouble() / pointsPerOctave) }
        out[n] = fMax
        return out
    }

    /** Linear interpolation of [ys] over ln(f); values outside [xs] are held at the end values. [xs] ascending. */
    fun interpolate(xs: DoubleArray, ys: DoubleArray, x: Double): Double {
        require(xs.size == ys.size && xs.isNotEmpty())
        if (x <= xs[0]) return ys[0]
        if (x >= xs[xs.size - 1]) return ys[ys.size - 1]
        var lo = 0
        var hi = xs.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (xs[mid] <= x) lo = mid else hi = mid
        }
        val t = ln(x / xs[lo]) / ln(xs[hi] / xs[lo])
        return ys[lo] + t * (ys[hi] - ys[lo])
    }

    fun interpolate(xs: DoubleArray, ys: DoubleArray, at: DoubleArray): DoubleArray =
        DoubleArray(at.size) { interpolate(xs, ys, at[it]) }
}

/**
 * Smoothing hook. The analysis owns the real variable smoother; the fitter takes whatever is plugged in
 * here and assumes [NONE] means "input is already smoothed".
 */
fun interface ResponseSmoother {
    fun smooth(frequencies: DoubleArray, db: DoubleArray): DoubleArray

    companion object {
        val NONE = ResponseSmoother { _, db -> db.copyOf() }
    }
}
