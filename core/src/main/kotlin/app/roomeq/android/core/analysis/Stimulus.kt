package app.roomeq.android.core.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A generated log sweep with everything needed to deconvolve a recording of it.
 * [signal] is what is played (pre silence + faded sweep + post silence, peak scaled); [inverse] is the Farina inverse
 * filter, scaled so that deconvolving the played signal itself gives unit gain in 500 Hz-2 kHz.
 */
class SweepStimulus(
    val sampleRate: Int,
    val fStartHz: Double,
    val fEndHz: Double,
    val sweepSamples: Int,
    val preSamples: Int,
    val postSamples: Int,
    val peak: Double,
    val signal: DoubleArray,
    val inverse: DoubleArray,
) {
    val durationSec: Double get() = signal.size.toDouble() / sampleRate
    val sweepSeconds: Double get() = sweepSamples.toDouble() / sampleRate

    /** Time lag (seconds) before the direct sound at which the k-th harmonic's distortion image appears: T ln(k) / ln(f2/f1). */
    fun harmonicLagSec(k: Int): Double = sweepSeconds * ln(k.toDouble()) / ln(fEndHz / fStartHz)

    /**
     * The inverse filter with raised-cosine tapers over its top and bottom [HARMONIC_TAPER_OCTAVES] (v0.2.5, distortion only). The
     * plain inverse starts abruptly at f2; that click puts energy at frequency F a time L ln(f2/F) before the direct sound, which is
     * exactly harmonic k's window at k*f = f2/k (H3 at 8 kHz, H5 at 4.8 kHz for f2 = 24 kHz). Tapered, harmonics are read cleanly
     * up to f2 x 2^(-1/3). The fundamental keeps the plain inverse, so responses are unchanged.
     */
    val harmonicInverse: DoubleArray by lazy {
        val l = sweepSeconds / ln(fEndHz / fStartHz)
        val m = (l * ln(2.0) * HARMONIC_TAPER_OCTAVES * sampleRate).toInt().coerceAtMost(inverse.size / 4)
        val out = inverse.copyOf()
        for (i in 0 until m) { val g = 0.5 * (1 - kotlin.math.cos(PI * i / m)); out[i] *= g; out[out.size - 1 - i] *= g }
        out
    }

    /** Highest frequency a harmonic is reported at: the top of the untapered part of [harmonicInverse]. */
    val harmonicTopHz: Double get() = fEndHz * Math.pow(2.0, -HARMONIC_TAPER_OCTAVES)

    companion object { const val HARMONIC_TAPER_OCTAVES = 1.0 / 3 }
}

/** Test and measurement signal generators. */
object Stimulus {
    const val DEFAULT_RATE = 48000
    const val DEFAULT_PEAK_DBFS = -12.0
    const val PINK_LOW_HZ = 10.0
    const val PINK_HIGH_HZ = 28_300.0
    const val PINK_DEFAULT_PERIOD = 65536
    const val PINK_DEFAULT_ITERATIONS = 150
    const val PINK_PHASE_SEED = 42L

    fun dbfsToPeak(dbfs: Double) = Math.pow(10.0, dbfs / 20.0)

    /**
     * Exponential (log) sweep f(t) = f1 exp(t/L), L = T / ln(f2/f1), with raised-cosine fades on the sweep itself,
     * [preSilenceSec]/[postSilenceSec] of silence around it, scaled to [peakDbfs]. The Farina inverse filter is built from the
     * UNFADED sweep (time-reversed, amplitude falling 6 dB/octave), so the fades only shape the extreme band edges.
     */
    fun logSweep(
        sampleRate: Int = DEFAULT_RATE,
        durationSec: Double = 5.0,
        fStartHz: Double = 10.0,
        fEndHz: Double = min(24000.0, sampleRate / 2.0),
        fadeInSec: Double = 0.1,
        fadeOutSec: Double = 0.01,
        preSilenceSec: Double = 0.5,
        postSilenceSec: Double = 1.0,
        peakDbfs: Double = DEFAULT_PEAK_DBFS,
    ): SweepStimulus {
        require(fEndHz <= sampleRate / 2.0 + 1e-9 && fStartHz > 0 && fEndHz > fStartHz && durationSec > 0)
        val n = (durationSec * sampleRate).toInt()
        val l = durationSec / ln(fEndHz / fStartHz)
        val peak = dbfsToPeak(peakDbfs)
        val raw = DoubleArray(n) { i ->
            val t = i.toDouble() / sampleRate
            sin(2.0 * PI * fStartHz * l * (exp(t / l) - 1.0))
        }
        val faded = raw.copyOf()
        val fi = (fadeInSec * sampleRate).toInt().coerceAtMost(n / 2)
        val fo = (fadeOutSec * sampleRate).toInt().coerceAtMost(n / 2)
        for (i in 0 until fi) faded[i] *= 0.5 * (1 - cos(PI * i / fi))
        for (i in 0 until fo) faded[n - 1 - i] *= 0.5 * (1 - cos(PI * i / fo))
        // inverse: reversed raw sweep with a 6 dB/oct falling envelope (starts at 1 where f = f2)
        val inv = DoubleArray(n) { i -> raw[n - 1 - i] * exp(-(i.toDouble() / sampleRate) / l) }
        // scale: deconvolving faded*peak with inv gives |H| = 1 averaged over 500 Hz-2 kHz
        val nfft = Fft.nextPow2(2 * n)
        val sr = faded.copyOf(nfft); val si = DoubleArray(nfft)
        val ir = inv.copyOf(nfft); val ii = DoubleArray(nfft)
        val fft = Fft.of(nfft)
        fft.forward(sr, si); fft.forward(ir, ii)
        var sum = 0.0; var cnt = 0
        for (k in 1 until nfft / 2) {
            val f = k.toDouble() * sampleRate / nfft
            if (f in 500.0..2000.0) {
                val pr = sr[k] * ir[k] - si[k] * ii[k]; val pi = sr[k] * ii[k] + si[k] * ir[k]
                sum += sqrt(pr * pr + pi * pi); cnt++
            }
        }
        val c = 1.0 / (sum / cnt)
        for (i in 0 until n) inv[i] *= c / peak // the played signal is faded*peak, so divide the scale by peak
        val pre = (preSilenceSec * sampleRate).toInt(); val post = (postSilenceSec * sampleRate).toInt()
        val signal = DoubleArray(pre + n + post)
        for (i in 0 until n) signal[pre + i] = faded[i] * peak
        return SweepStimulus(sampleRate, fStartHz, fEndHz, n, pre, post, peak, signal, inv)
    }

    /**
     * One period of periodic pink noise, a Kotlin port of Resonalyze (MIT, DIMOSUS, commit 4de20ec)
     * PeriodicNoiseSynthesis.Synthesize + NoiseSignal.SynthesizePinkPeriod: bin magnitudes 1/sqrt(k) for
     * [lowHz]..min([highHz], fs/2) (exactly flat power-per-octave... i.e. -3 dB/oct), seeded random phases, [iterations]
     * clip-and-restore passes keeping the lowest crest factor found, then scaled to [peakDbfs] (Resonalyze uses 0.25 = -12 dBFS).
     * The seed phases use java.util.Random(42) (Resonalyze uses .NET Random(42)), so the waveform differs but the method is the same.
     */
    fun periodicPink(
        sampleRate: Int = DEFAULT_RATE,
        period: Int = PINK_DEFAULT_PERIOD,
        lowHz: Double = PINK_LOW_HZ,
        highHz: Double = PINK_HIGH_HZ,
        iterations: Int = PINK_DEFAULT_ITERATIONS,
        peakDbfs: Double = DEFAULT_PEAK_DBFS,
    ): DoubleArray {
        val half = period / 2
        val hi = min(highHz, sampleRate / 2.0)
        val mags = DoubleArray(half + 1) { k ->
            val f = k.toDouble() * sampleRate / period
            if (k >= 1 && f >= lowHz && f <= hi) 1.0 / sqrt(k.toDouble()) else 0.0
        }
        val x = synthesize(mags, period, iterations)
        var pk = 0.0
        for (v in x) pk = max(pk, abs(v))
        val s = if (pk > 0) dbfsToPeak(peakDbfs) / pk else 1.0
        return DoubleArray(period) { x[it] * s }
    }

    fun crestFactorDb(x: DoubleArray): Double = 20.0 * log10(crest(x))

    /** Repeat [period] to [seconds], with an optional short raised-cosine fade at the very start and end (breaks periodicity only there). */
    fun tilePeriodic(period: DoubleArray, sampleRate: Int, seconds: Double, fadeSec: Double = 0.05): DoubleArray {
        val n = (seconds * sampleRate).toInt()
        val out = DoubleArray(n) { period[it % period.size] }
        val f = (fadeSec * sampleRate).toInt().coerceAtMost(n / 2)
        for (i in 0 until f) { val g = 0.5 * (1 - cos(PI * i / f)); out[i] *= g; out[n - 1 - i] *= g }
        return out
    }

    // ---- Resonalyze PeriodicNoiseSynthesis port ----
    private fun synthesize(mags: DoubleArray, length: Int, iterations: Int): DoubleArray {
        val rnd = java.util.Random(PINK_PHASE_SEED)
        val phases = DoubleArray(length / 2 + 1)
        for (k in 1 until phases.size) phases[k] = rnd.nextDouble() * 2.0 * PI
        var best = render(mags, phases, length)
        var bestCrest = crest(best)
        var current = best
        val fft = Fft.of(length)
        val re = DoubleArray(length); val im = DoubleArray(length)
        for (it in 0 until iterations) {
            val r = rms(current)
            val ceiling = r * max(1.2, crest(current) * 0.9)
            for (i in 0 until length) { re[i] = current[i].coerceIn(-ceiling, ceiling); im[i] = 0.0 }
            fft.forward(re, im)
            for (k in 1..length / 2) phases[k] = atan2(im[k], re[k])
            current = render(mags, phases, length)
            val c = crest(current)
            if (c < bestCrest) { bestCrest = c; best = current }
        }
        return best
    }

    private fun render(mags: DoubleArray, phases: DoubleArray, length: Int): DoubleArray {
        val re = DoubleArray(length); val im = DoubleArray(length)
        for (k in 1..length / 2) {
            val m = mags[k]
            if (!(m > 0)) continue
            if (k == length - k) { re[k] = if (cos(phases[k]) >= 0) m else -m; continue }
            val a = m * cos(phases[k]); val b = m * sin(phases[k])
            re[k] = a; im[k] = b; re[length - k] = a; im[length - k] = -b
        }
        Fft.of(length).inverse(re, im)
        return re
    }

    private fun rms(x: DoubleArray): Double { var s = 0.0; for (v in x) s += v * v; return sqrt(s / x.size) }
    private fun crest(x: DoubleArray): Double { val r = rms(x); var p = 0.0; for (v in x) p = max(p, abs(v)); return if (r > 0) p / r else 1.0 }
}
