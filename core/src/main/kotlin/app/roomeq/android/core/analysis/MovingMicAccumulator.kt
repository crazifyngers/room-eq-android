package app.roomeq.android.core.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Moving-mic measurement: a real-time analyser over periodic pink noise, REW's DIFFERENT-DEVICE recipe
 * (rtapnsettingsdifferentdevices: Blackman-Harris 7 window, 87.5% overlap, FFT length = PN period, "Forever" power
 * averaging), with Resonalyze's choices (MIT, commit 4de20ec NoiseMeasurement.cs): drop the first 3 periods of capture
 * (Resonalyze drops 3 frames of hop N; here 3 x N samples), cumulative power mean of |FFT|^2, mic calibration applied AFTER accumulation.
 *
 * The response is |Y|^2 / |X_ref|^2 where X_ref is the same windowed analysis applied to the ideal stimulus (rotation-averaged),
 * so the analyser's window smearing cancels and an ideal system reads 0 dB. No clock sync between speaker and mic is needed.
 *
 * Feed capture samples with [feed]; read [response] at any time. UNVERIFIED against REW's own number output.
 */
class MovingMicAccumulator(
    private val period: DoubleArray,
    val sampleRate: Int = 48000,
    val dropInitialPeriods: Int = 3,
    val overlap: Double = 0.875,
    private val grid: DoubleArray = LogGrid.forSampleRate(sampleRate),
) {
    val n: Int = period.size
    val hop: Int = max(1, (n * (1.0 - overlap)).toInt())
    private val fft = Fft.of(n)
    private val window = blackmanHarris7(n)
    private val acc = DoubleArray(n / 2 + 1)
    private val buf = DoubleArray(n)
    private var fill = 0
    private var toDrop = dropInitialPeriods.toLong() * n

    var framesIntegrated: Int = 0; private set
    var clipCount: Int = 0; private set
    var peakAbs: Double = 0.0; private set
    var samplesFed: Long = 0; private set

    /** Reference power per bin, computed lazily: windowed |FFT|^2 of the ideal period averaged over all hop rotations. */
    private val ref: DoubleArray by lazy {
        val rot = max(1, n / hop)
        val out = DoubleArray(n / 2 + 1)
        val re = DoubleArray(n); val im = DoubleArray(n)
        for (r in 0 until rot) {
            for (i in 0 until n) { re[i] = period[(i + r * hop) % n] * window[i]; im[i] = 0.0 }
            fft.forward(re, im)
            for (k in 0..n / 2) out[k] += (re[k] * re[k] + im[k] * im[k]) / rot
        }
        out
    }

    val secondsCaptured: Double get() = samplesFed.toDouble() / sampleRate
    /** Duration of capture covered by integrated frames (first frame start to last frame end). */
    val secondsIntegrated: Double get() = if (framesIntegrated == 0) 0.0 else ((framesIntegrated - 1).toLong() * hop + n).toDouble() / sampleRate

    fun feed(samples: DoubleArray, offset: Int = 0, length: Int = samples.size - offset) {
        for (i in offset until offset + length) {
            val v = samples[i]
            val a = abs(v)
            if (a >= Deconvolve.CLIP_LEVEL) clipCount++
            if (a > peakAbs) peakAbs = a
            samplesFed++
            if (toDrop > 0) { toDrop--; continue }
            buf[fill++] = v
            if (fill == n) {
                processFrame()
                System.arraycopy(buf, hop, buf, 0, n - hop)
                fill = n - hop
            }
        }
    }

    private fun processFrame() {
        val re = DoubleArray(n) { buf[it] * window[it] }
        val im = DoubleArray(n)
        fft.forward(re, im)
        for (k in 0..n / 2) acc[k] += re[k] * re[k] + im[k] * im[k]
        framesIntegrated++
    }

    /** Response on the log grid, power dB. Null before the first frame. [cal] is subtracted after accumulation. */
    fun response(cal: MicCal? = null): FrequencyResponse? {
        if (framesIntegrated == 0) return null
        val binHz = sampleRate.toDouble() / n
        val ratio = DoubleArray(n / 2 + 1) { k -> if (ref[k] > 1e-30) acc[k] / framesIntegrated / ref[k] else 0.0 }
        val half = 2.0.pow(1.0 / (2.0 * LogGrid.DEFAULT_POINTS_PER_OCTAVE))
        val level = DoubleArray(grid.size) { gi ->
            val f = grid[gi]
            val lo = f / half; val hi = f * half
            val k0 = Math.ceil(lo / binHz).toInt(); val k1 = Math.floor(hi / binHz).toInt()
            val p = if (k1 >= k0 && k0 >= 1) {
                var s = 0.0; for (k in k0..min(k1, n / 2)) s += ratio[k]; s / (min(k1, n / 2) - k0 + 1)
            } else {
                val kf = f / binHz; val ka = kf.toInt().coerceIn(1, n / 2 - 1); val t = kf - ka
                ratio[ka] * (1 - t) + ratio[ka + 1] * t
            }
            if (p > 0) 10.0 * log10(p) else -300.0
        }
        val r = FrequencyResponse(grid, level)
        return if (cal != null) cal.apply(r) else r
    }

    companion object {
        /**
         * Per-RTA-band SNR (dB) of a moving-mic [signal] over [noise], where [noise] is the same analysis of a capture with nothing
         * playing (a [MovingMicAccumulator] with no dropped periods, fed the 3 s pre-roll). Both are 1/6-octave power-smoothed, as for
         * sweeps, and calibrated alike, so the calibration cancels.
         */
        fun snrDb(signal: FrequencyResponse, noise: FrequencyResponse): DoubleArray {
            require(signal.size == noise.size) { "signal and noise must share one grid" }
            val s = VariableSmoothing.fixedOctave(signal.freqHz, signal.levelDb, 6.0)
            val n = VariableSmoothing.fixedOctave(noise.freqHz, noise.levelDb, 6.0)
            return DoubleArray(signal.size) { s[it] - n[it] }
        }

        /** 7-term Blackman-Harris (Albrecht 2004 coefficients, periodic form): w(0) ~ 0, w(N/2) = 1. */
        fun blackmanHarris7(n: Int): DoubleArray {
            val a = doubleArrayOf(0.27105140069342, 0.43329793923448, 0.21812299954311, 0.06592544638803, 0.01081174209837, 0.00077658482522, 0.00001388721735)
            return DoubleArray(n) { i ->
                var s = 0.0
                for (k in a.indices) s += (if (k % 2 == 0) 1.0 else -1.0) * a[k] * cos(2.0 * PI * k * i / n)
                s
            }
        }
    }
}
