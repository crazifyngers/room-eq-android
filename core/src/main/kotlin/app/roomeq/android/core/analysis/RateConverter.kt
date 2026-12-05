package app.roomeq.android.core.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v0.3.1: band-limited sample-rate conversion between two rates (Kaiser-windowed sinc, [HALF] taps a side, kernel in input samples),
 * for a capture made at another rate than the test sound (the moving-mic analyser needs the capture at the played rate, because its
 * FFT length must be exactly one period of the played noise).
 *
 * Kaiser window, beta [BETA] (about 80 dB stop band) over 2 x [HALF] = 128 taps: the transition band is about (A - 8) / (2.285 x 128)
 * rad/sample = 0.04 of the input rate wide (Oppenheim and Schafer, Discrete-Time Signal Processing, 3rd ed., eq. 7.62-7.63). The cut-off
 * is set half a transition band below the lower Nyquist frequency, so the stop band starts at the lower rate's Nyquist: flat to about
 * 20.1 kHz for 48 <-> 44.1 kHz. Own choices: [HALF], [BETA], the cut-off rule. The existing [Resample] (clock-offset correction, step near 1)
 * is left as it is so 48 kHz results do not change.
 */
class RateConverter(val inRate: Int, val outRate: Int) {
    /** Input samples per output sample. */
    val step: Double = inRate.toDouble() / outRate
    /** Cut-off as a fraction of the input rate. */
    val cutoff: Double = (min(inRate, outRate) / 2.0 - TRANSITION * inRate / 2.0) / inRate
    private val table = DoubleArray(HALF * STEPS + 2) { j -> Resample.kernelWith(j.toDouble() / STEPS, HALF.toDouble(), cutoff, BETA) }

    private fun tap(t: Double): Double {
        val u = abs(t) * STEPS
        val j = u.toInt()
        if (j >= HALF * STEPS) return 0.0
        val f = u - j
        return table[j] * (1 - f) + table[j + 1] * f
    }

    /** out[k] = x(start + k * step x [stretch]) for k in 0 until [n]; samples outside [x] count as zero. */
    fun segment(x: DoubleArray, start: Double, n: Int, stretch: Double = 1.0): DoubleArray {
        val st = step * stretch
        return DoubleArray(n) { k -> at(x, 0L, start + k * st) }
    }

    /** All of [x] at [outRate]. */
    fun convert(x: DoubleArray): DoubleArray = segment(x, 0.0, floor((x.size - 1) / step).toInt() + 1)

    /** x(t) with x[0] at absolute input index [x0]. */
    private fun at(x: DoubleArray, x0: Long, t: Double): Double {
        val i0 = floor(t).toLong()
        val frac = t - i0
        var s = 0.0
        val lo = max(-HALF + 1L, x0 - i0); val hi = min(HALF.toLong(), x0 + x.size - 1 - i0)
        var o = lo
        while (o <= hi) { s += x[(i0 + o - x0).toInt()] * tap(frac - o); o++ }
        return s
    }

    /**
     * Streaming use: [feed] the capture in pieces, get back every output sample whose input taps have all arrived. The output is the same
     * as [convert] over the whole capture (tested), so chunk boundaries do not matter.
     */
    inner class Stream {
        private var buf = DoubleArray(0)
        private var buf0 = 0L          // absolute input index of buf[0]
        private var received = 0L      // input samples fed so far
        private var k = 0L             // next output index
        fun feed(x: DoubleArray, offset: Int = 0, length: Int = x.size - offset): DoubleArray {
            val nb = DoubleArray(buf.size + length)
            buf.copyInto(nb); System.arraycopy(x, offset, nb, buf.size, length)
            buf = nb; received += length
            var m = 0
            while (floor((k + m) * step).toLong() + HALF <= received - 1) m++
            val out = DoubleArray(m)
            for (j in 0 until m) { out[j] = at(buf, buf0, k * step); k++ }
            // keep what the next output still needs
            val keepFrom = max(buf0, floor(k * step).toLong() - HALF)
            if (keepFrom > buf0) { buf = buf.copyOfRange((keepFrom - buf0).toInt(), buf.size); buf0 = keepFrom }
            return out
        }
    }

    companion object {
        const val HALF = 64
        const val BETA = 8.0
        private const val STEPS = 512
        /** Transition band width as a fraction of the input rate (see the class doc). */
        const val TRANSITION = 0.04
    }
}
