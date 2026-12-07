package app.roomeq.android.core.loudness

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/**
 * K-weighting of ITU-R BS.1770-4 (Annex 1, the weighting behind LUFS / LKFS) for any sample rate.
 *
 * BS.1770-4 tabulates the two biquads for 48 kHz only (stage 1 "pre-filter", a high shelf of about +4 dB above about 1.5 kHz;
 * stage 2 "RLB", a 2nd-order high-pass near 38 Hz). For other rates the coefficients are re-derived from the analog prototype
 * (f0, Q, gain) by the bilinear transform, as BrechtDeMan/loudness.py, pyloudnorm (`pyloudnorm/iirfilter.py`) and libebur128
 * (`filter.c`, `ebur128_init_filter`) do. The prototype values below are the ones those projects fit to the 48 kHz table:
 *  - shelf: f0 = 1681.9744509555319 Hz, Q = 0.7071752369554196, gain = 3.999843853973347 dB, with the shelf's band gain
 *    Vb = Vh^0.4996667741545416 (Vh = 10^(gain/20));
 *  - high-pass: f0 = 38.13547087613982 Hz, Q = 0.5003270373253953; numerator [1, -2, 1] as in the standard (not divided by a0).
 * With K = tan(pi f0 / fs), a0 = 1 + K/Q + K^2:
 *  shelf  b = [(Vh + Vb K/Q + K^2), 2 (K^2 - Vh), (Vh - Vb K/Q + K^2)] / a0, a = [1, 2 (K^2 - 1)/a0, (1 - K/Q + K^2)/a0];
 *  RLB    b = [1, -2, 1],                                                a = [1, 2 (K^2 - 1)/a0, (1 - K/Q + K^2)/a0].
 * At 48 kHz this reproduces the BS.1770-4 table (b0 = 1.53512485958697, b1 = -2.69169618940638, b2 = 1.19839281085285,
 * a1 = -1.69065929318241, a2 = 0.73248077421585; RLB a1 = -1.99004745483398, a2 = 0.99007225036621); KWeightingTest checks that.
 *
 * Loudness of a mono signal per BS.1770-4 eq. 2: L = -0.691 + 10 log10(z), z = mean square of the K-weighted signal ([loudnessLkfs]).
 */
object KWeighting {
    /** One biquad section, a0 = 1: y[n] = b0 x[n] + b1 x[n-1] + b2 x[n-2] - a1 y[n-1] - a2 y[n-2]. */
    data class Section(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        /** |H(e^{j w})|^2 at normalised angular frequency [w] = 2 pi f / fs. */
        fun powerResponse(w: Double): Double {
            val c1 = cos(w); val s1 = sin(w); val c2 = cos(2 * w); val s2 = sin(2 * w)
            val nr = b0 + b1 * c1 + b2 * c2; val ni = -(b1 * s1 + b2 * s2)
            val dr = 1.0 + a1 * c1 + a2 * c2; val di = -(a1 * s1 + a2 * s2)
            return (nr * nr + ni * ni) / (dr * dr + di * di)
        }
    }

    const val SHELF_HZ = 1681.9744509555319
    const val SHELF_Q = 0.7071752369554196
    const val SHELF_GAIN_DB = 3.999843853973347
    private const val SHELF_VB_EXPONENT = 0.4996667741545416
    const val RLB_HZ = 38.13547087613982
    const val RLB_Q = 0.5003270373253953
    /** BS.1770-4 eq. 2 constant. */
    const val LKFS_OFFSET_DB = -0.691

    private fun check(rate: Int) =
        require(rate >= 8_000) { "sample rate $rate Hz is too low for K-weighting (need the shelf below Nyquist)" }

    /** Stage 1: the high shelf ("pre-filter") for [rate]. */
    fun stage1(rate: Int): Section {
        check(rate)
        val k = tan(PI * SHELF_HZ / rate)
        val vh = 10.0.pow(SHELF_GAIN_DB / 20.0)
        val vb = vh.pow(SHELF_VB_EXPONENT)
        val a0 = 1.0 + k / SHELF_Q + k * k
        return Section(
            (vh + vb * k / SHELF_Q + k * k) / a0, 2.0 * (k * k - vh) / a0, (vh - vb * k / SHELF_Q + k * k) / a0,
            2.0 * (k * k - 1.0) / a0, (1.0 - k / SHELF_Q + k * k) / a0,
        )
    }

    /** Stage 2: the RLB high-pass for [rate]. */
    fun stage2(rate: Int): Section {
        check(rate)
        val k = tan(PI * RLB_HZ / rate)
        val a0 = 1.0 + k / RLB_Q + k * k
        return Section(1.0, -2.0, 1.0, 2.0 * (k * k - 1.0) / a0, (1.0 - k / RLB_Q + k * k) / a0)
    }

    /** Both stages in signal order. */
    fun sections(rate: Int): List<Section> = listOf(stage1(rate), stage2(rate))

    /** The K-weighted copy of [samples] (zero initial state, transposed direct form II, both stages). */
    fun filter(samples: DoubleArray, rate: Int): DoubleArray {
        var x = samples
        for (s in sections(rate)) {
            val y = DoubleArray(x.size)
            var z1 = 0.0; var z2 = 0.0
            for (i in x.indices) {
                val v = x[i]
                val o = s.b0 * v + z1
                z1 = s.b1 * v - s.a1 * o + z2
                z2 = s.b2 * v - s.a2 * o
                y[i] = o
            }
            x = y
        }
        return x
    }

    /**
     * (a) Time domain: mean square of the K-weighted [samples] (BS.1770-4 z_i for one channel with weight 1), ungated.
     * The first [settleSeconds] are filtered but left out of the mean so the filters' start-up does not count (the 38 Hz
     * high-pass needs about 0.1 s).
     */
    fun kWeightedMeanSquare(samples: DoubleArray, rate: Int, settleSeconds: Double = 0.2): Double {
        val y = filter(samples, rate)
        val skip = minOf((settleSeconds * rate).toInt(), y.size / 2)
        require(y.size - skip > 0) { "no samples" }
        var acc = 0.0
        for (i in skip until y.size) acc += y[i] * y[i]
        return acc / (y.size - skip)
    }

    /** BS.1770-4 eq. 2 for one channel: -0.691 + 10 log10(meanSquare). */
    fun loudnessLkfs(kWeightedMeanSquare: Double): Double = LKFS_OFFSET_DB + 10.0 * log10(kWeightedMeanSquare)

    /** (b) Analytic |K(f)|^2 (power gain of both stages) at [freqHz] for [rate]; 1.0 means 0 dB. */
    fun powerResponse(freqHz: Double, rate: Int): Double {
        val w = 2.0 * PI * freqHz / rate
        var p = 1.0
        for (s in sections(rate)) p *= s.powerResponse(w)
        return p
    }

    /** [powerResponse] for many frequencies, with the sections computed once. */
    fun powerResponse(freqHz: DoubleArray, rate: Int): DoubleArray {
        val secs = sections(rate)
        return DoubleArray(freqHz.size) { i ->
            val w = 2.0 * PI * freqHz[i] / rate
            var p = 1.0
            for (s in secs) p *= s.powerResponse(w)
            p
        }
    }

    fun responseDb(freqHz: Double, rate: Int): Double = 10.0 * log10(powerResponse(freqHz, rate))
}
