package app.roomeq.android.core.loudness

import app.roomeq.android.core.analysis.Fft
import app.roomeq.android.core.analysis.MicCal
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A relative, K-weighted level of a recording, for matching the loudness of EQ presets.
 *
 * Method: the recording is cut into [blockSeconds] blocks (400 ms, overlap [overlap] = 75 %, the BS.1770-4 gating-block geometry).
 * Each block is Hann-windowed, zero-padded to a power of two and Fourier transformed; the one-sided periodogram
 * |X_k|^2 / (Nfft * sum w^2) (folded for 0 < k < Nfft/2, so that the sum over all bins is the block's mean square - Parseval) is
 * multiplied by |K(f)|^2 ([KWeighting.powerResponse], BS.1770-4) and divided by the microphone calibration power 10^(cal(f)/10)
 * (the calibration dB are SUBTRACTED, as [MicCal] documents), and summed over the bins in [loHz, hiHz]. Averaging the block spectra is
 * Welch's method (Welch 1967, IEEE Trans. Audio Electroacoust. 15(2)); the reported level is 10 log10 of that average.
 * It is a level relative to digital full scale of the capture, not a LUFS value: the microphone is calibrated, not the digital path.
 * Only differences between two readings made with the same band and rate mean anything.
 *
 * Repeatability: the spread of the per-block levels (dB) gives the standard error of the mean level. Overlapping Hann blocks are
 * correlated; their power estimates have correlation rho_j^2 with rho_j = sum w[n] w[n + jH] / sum w^2 (Harris 1978, Proc. IEEE
 * 66(1); Heinzel, Ruediger, Schilling 2002, "Spectrum and spectral density estimation by the DFT", sec. 3), so the number of
 * independent blocks is N / (1 + 2 sum_j rho_j^2) (about N / 1.9 at 75 % overlap). The 95 % interval uses the Student t quantile
 * (Abramowitz & Stegun 26.7.5 series) with n_eff - 1 degrees of freedom. The correlation figure is exact for white noise; for other
 * signals it is an approximation.
 */
class LoudnessMeter(
    val loHz: Double,
    val hiHz: Double,
    val micCal: MicCal? = null,
    val blockSeconds: Double = 0.4,
    val overlap: Double = 0.75,
) {
    init {
        require(loHz > 0 && hiHz > loHz) { "band must satisfy 0 < loHz < hiHz" }
        require(blockSeconds > 0 && overlap >= 0 && overlap < 1) { "bad block geometry" }
    }

    /** Result of one [measure]. */
    class Reading(
        /** Welch-averaged, K-weighted, calibrated band level in dB (relative). */
        val levelDb: Double,
        /** Level of every block in dB, in time order. */
        val blockLevelsDb: DoubleArray,
        /** Sample standard deviation of [blockLevelsDb] in dB. */
        val blockSdDb: Double,
        /** Independent-block equivalent of the number of blocks (see the class comment). */
        val effectiveBlocks: Double,
        /** Standard error of [levelDb] in dB. */
        val standardErrorDb: Double,
        /** Half width of the 95 % interval of [levelDb] in dB. */
        val halfWidth95Db: Double,
        val durationSeconds: Double,
        val blockSeconds: Double,
        val hopSeconds: Double,
        /** Variance inflation of the mean from block overlap, 1 + 2 sum rho_j^2. */
        val correlationFactor: Double,
    ) {
        /**
         * Recording length (seconds) at which the 95 % half width is expected to be [halfWidthDb] (default 0.1 dB), taking the block
         * spread seen here as the spread of a longer recording. Never less than 4 blocks.
         */
        fun secondsNeededFor(halfWidthDb: Double = 0.1): Double {
            require(halfWidthDb > 0)
            var nEff = (blockSdDb / halfWidthDb).pow(2) * 3.84   // z = 1.96 start
            repeat(5) {
                val t = tQuantile975(max(nEff - 1.0, 1.0))
                nEff = (t * blockSdDb / halfWidthDb).pow(2)
            }
            val blocks = max(4.0, ceil(nEff * correlationFactor))
            return blockSeconds + (blocks - 1.0) * hopSeconds
        }
    }

    fun measure(samples: DoubleArray, rate: Int): Reading {
        require(rate >= 8_000) { "bad sample rate $rate" }
        val n = (blockSeconds * rate).roundToInt()
        val hop = max(1, (n * (1.0 - overlap)).roundToInt())
        val blocks = if (samples.size < n) 0 else (samples.size - n) / hop + 1
        require(blocks >= 4) { "recording too short: need at least ${((n + 3 * hop).toDouble() / rate)} s for 4 blocks" }
        require(hiHz < rate / 2.0) { "band top $hiHz Hz must be below Nyquist at $rate Hz" }
        val nFft = Fft.nextPow2(n)
        val fft = Fft.of(nFft)
        val win = DoubleArray(n) { 0.5 - 0.5 * cos(2.0 * PI * it / n) }   // periodic Hann
        val sumW2 = win.sumOf { it * it }
        val kLo = max(1, ceil(loHz * nFft / rate).toInt())
        val kHi = minOf(nFft / 2, floor(hiHz * nFft / rate).toInt())
        require(kHi >= kLo) { "no FFT bin inside $loHz..$hiHz Hz" }
        val freqs = DoubleArray(kHi - kLo + 1) { (kLo + it).toDouble() * rate / nFft }
        val kw = KWeighting.powerResponse(freqs, rate)
        val g = DoubleArray(freqs.size) { i ->
            val fold = if (kLo + i == nFft / 2) 1.0 else 2.0
            val cal = micCal?.dbAt(freqs[i]) ?: 0.0
            fold * kw[i] * 10.0.pow(-cal / 10.0) / (nFft * sumW2)
        }
        val re = DoubleArray(nFft); val im = DoubleArray(nFft)
        val levels = DoubleArray(blocks)
        var meanPower = 0.0
        for (b in 0 until blocks) {
            java.util.Arrays.fill(re, 0.0); java.util.Arrays.fill(im, 0.0)
            val s0 = b * hop
            for (i in 0 until n) re[i] = samples[s0 + i] * win[i]
            fft.forward(re, im)
            var p = 0.0
            for (i in g.indices) { val k = kLo + i; p += g[i] * (re[k] * re[k] + im[k] * im[k]) }
            meanPower += p / blocks
            levels[b] = if (p > 0) 10.0 * log10(p) else -300.0
        }
        val mean = levels.average()
        var ss = 0.0
        for (v in levels) ss += (v - mean) * (v - mean)
        val sd = sqrt(ss / (blocks - 1))
        val corr = overlapCorrelationFactor(win, hop)
        val nEff = max(2.0, blocks / corr)
        val se = sd / sqrt(nEff)
        return Reading(
            levelDb = if (meanPower > 0) 10.0 * log10(meanPower) else -300.0,
            blockLevelsDb = levels, blockSdDb = sd, effectiveBlocks = nEff, standardErrorDb = se,
            halfWidth95Db = tQuantile975(nEff - 1.0) * se,
            durationSeconds = samples.size.toDouble() / rate, blockSeconds = n.toDouble() / rate, hopSeconds = hop.toDouble() / rate,
            correlationFactor = corr,
        )
    }

    companion object {
        /** 1 + 2 sum_{j>=1} rho_j^2 for window [w] at hop [hop] (power-estimate correlation of white noise, Heinzel et al. 2002). */
        fun overlapCorrelationFactor(w: DoubleArray, hop: Int): Double {
            val sumW2 = w.sumOf { it * it }
            var acc = 0.0
            var j = 1
            while (j * hop < w.size) {
                var c = 0.0
                for (i in 0 until w.size - j * hop) c += w[i] * w[i + j * hop]
                acc += (c / sumW2).pow(2)
                j++
            }
            return 1.0 + 2.0 * acc
        }

        /**
         * Two-sided 95 % Student t quantile (0.975 point) for [df] degrees of freedom: Abramowitz & Stegun 26.7.5 expansion in 1/df
         * about the normal quantile z = 1.959964 (df is floored at 3; the series is checked against tabulated values in the tests).
         */
        fun tQuantile975(df: Double): Double {
            val d = max(df, 3.0)
            val z = 1.959964
            val z3 = z * z * z; val z5 = z3 * z * z; val z7 = z5 * z * z
            val g1 = (z3 + z) / 4.0
            val g2 = (5 * z5 + 16 * z3 + 3 * z) / 96.0
            val g3 = (3 * z7 + 19 * z5 + 17 * z3 - 15 * z) / 384.0
            return z + g1 / d + g2 / (d * d) + g3 / (d * d * d)
        }
    }
}
