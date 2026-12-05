package app.roomeq.android.core.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Where "time zero" of the impulse response is taken. */
enum class DirectMode {
    /** Largest |h| (REW centres its frequency-dependent window on the peak of the impulse). */
    PEAK,
    /** First sample before the peak (within [Deconvolve.FIRST_ARRIVAL_MAX_PRE_SEC]) that reaches 10% (-20 dB) of the peak. */
    FIRST_ARRIVAL,
}

/**
 * Time window rules turning an impulse response into a magnitude response.
 *
 * Source: REW help "Analysis Preferences" / impulse response windows: a left and right window around the IR peak
 * (REW defaults: left 125 ms, right 500 ms) and then a frequency dependent Gaussian window whose width between its
 * half-amplitude points is `cycles x period` (REW's example is 15 cycles: 150 ms at 100 Hz, 15 ms at 1 kHz, 1.5 ms at 10 kHz).
 * We use that rule (cycles default 15, which is REW's documented example, not a verified REW default) with the base windows
 * as half-Hann tapers over the last 25% of each side (REW's default window type is Tukey 0.25; we only match the taper idea).
 * Bass therefore gets up to 500 ms (the whole room response), treble only a few cycles (direct sound).
 *
 * OUR addition (not REW's, unverified as good practice): below [fdwStartHz] the cycle count grows as cycles x fdwStartHz / f
 * (width ~ 1/f^2), so a high-Q bass mode is not shaved by the Gaussian: with a plain 15-cycle window a Q=4 +9 dB peak at 60 Hz read
 * 0.5 dB low in the unit test. Set fdwStartHz = 0 for REW's plain rule.
 * The left window is also kept shorter than the sweep's 2nd-harmonic distortion image so distortion never enters.
 */
data class WindowSettings(
    val cycles: Double = 15.0,
    val leftSec: Double = 0.125,
    val rightSec: Double = 0.5,
    /** Gaussian is cut at +-[gaussReach] x width (w = 0.002 there). */
    val gaussReach: Double = 1.5,
    val fdwStartHz: Double = 200.0,
) {
    /** Gaussian width (s) between half-amplitude points at [f]. */
    fun widthSec(f: Double): Double = cycles * max(1.0, fdwStartHz / f) / f
}

/** An impulse response with the position of the direct sound (time zero). */
class ImpulseResponse(val sampleRate: Int, val data: DoubleArray, val directIndex: Int, val delaySamples: Int = 0)

object Deconvolve {
    const val CLIP_LEVEL = 0.999
    const val FIRST_ARRIVAL_MAX_PRE_SEC = 0.003

    /**
     * Deconvolve [recording] with the sweep's inverse filter. The returned IR starts [WindowSettings.leftSec] before the direct
     * sound and runs [WindowSettings.rightSec] after it. Distortion products land BEFORE the direct sound, harmonic k at
     * -harmonicLagSec(k), so they fall outside the left window.
     */
    fun impulseResponse(
        recording: DoubleArray, sweep: SweepStimulus,
        window: WindowSettings = WindowSettings(), mode: DirectMode = DirectMode.PEAK,
    ): ImpulseResponse = deconvolve(recording, sweep, mode).fundamental(sweep, window)

    /** The whole deconvolved recording with the direct sound located: the fundamental IR and the harmonic IRs are cut from it. */
    class Deconvolved(
        val conv: DoubleArray, val zero: Int, val direct: Int, val sampleRate: Int,
        /** v0.3.1: the indices of [conv] that hold the convolution (a wrapped FFT leaves a head and a tail it did not compute). */
        val validFrom: Int = 0, val validTo: Int = conv.size,
    ) {
        /** The fundamental IR: [WindowSettings.leftSec] (at most half the 2nd-harmonic lag) before the direct sound, [WindowSettings.rightSec] after. */
        fun fundamental(sweep: SweepStimulus, window: WindowSettings): ImpulseResponse {
            val left = (min(window.leftSec, 0.5 * sweep.harmonicLagSec(2)) * sampleRate).toInt()
            val right = (window.rightSec * sampleRate).toInt()
            return segment(direct, left, right)
        }

        /** The same convolution with time zero moved by [samples] (the noise floor averages several windows). */
        fun shifted(samples: Int) = Deconvolved(conv, zero, direct + samples, sampleRate, validFrom, validTo)

        /**
         * [left] samples before [centre] to [right] samples after it (zeros outside the convolution). Reading a part of the
         * convolution a wrapped FFT did not compute throws [OutsideWrappedRange] ([analyse] then does it again with the full FFT).
         */
        fun segment(centre: Int, left: Int, right: Int): ImpulseResponse {
            val from = centre - left
            val to = centre + right
            if ((validFrom > 0 && to >= 0 && from < validFrom) || (validTo < conv.size && from < conv.size && to >= validTo)) throw OutsideWrappedRange()
            val seg = DoubleArray(left + right + 1) { i -> val k = from + i; if (k in conv.indices) conv[k] else 0.0 }
            return ImpulseResponse(sampleRate, seg, left, centre - zero)
        }
    }

    /** Deconvolve [recording] and find the direct sound (see [impulseResponse]). */
    fun deconvolve(recording: DoubleArray, sweep: SweepStimulus, mode: DirectMode = DirectMode.PEAK): Deconvolved =
        locate(Fft.convolve(recording, sweep.inverse), recording, sweep, mode)

    /** [deconvolve] plus the same recording through [SweepStimulus.harmonicInverse] (one FFT pass for both), same time zero. */
    fun deconvolveWithHarmonics(recording: DoubleArray, sweep: SweepStimulus, mode: DirectMode = DirectMode.PEAK): Pair<Deconvolved, Deconvolved> {
        val (c, h) = Fft.convolveTwo(recording, sweep.inverse, sweep.harmonicInverse)
        val d = locate(c, recording, sweep, mode)
        return d to Deconvolved(h, d.zero, d.direct, d.sampleRate)
    }

    /**
     * v0.3.1: [deconvolveWithHarmonics] through [Fft.convolveTwoWrapped] (half the FFT size for a sweep-length recording). The direct
     * sound is searched in the computed part only; it throws [OutsideWrappedRange] when time zero is not in it, and the IRs cut later
     * throw it when they reach outside it ([analyse] falls back to the full FFT).
     */
    fun deconvolveWithHarmonicsWrapped(recording: DoubleArray, sweep: SweepStimulus, mode: DirectMode = DirectMode.PEAK): Pair<Deconvolved, Deconvolved> {
        val w = Fft.convolveTwoWrapped(recording, sweep.inverse, sweep.harmonicInverse)
        val zero = sweep.inverse.size - 1
        if (zero < w.validFrom) throw OutsideWrappedRange()
        val d = locate(w.c, recording, sweep, mode)
        return Deconvolved(w.c, d.zero, d.direct, d.sampleRate, w.validFrom, w.validTo) to Deconvolved(w.h, d.zero, d.direct, d.sampleRate, w.validFrom, w.validTo)
    }

    /** A wrapped FFT's result was read outside the part it computed (see [Fft.convolveTwoWrapped]). */
    class OutsideWrappedRange : IllegalStateException("read outside the computed part of a wrapped convolution")

    private fun locate(conv: DoubleArray, recording: DoubleArray, sweep: SweepStimulus, mode: DirectMode): Deconvolved {
        require(recording.size > sweep.inverse.size / 4) { "recording too short" }
        val zero = sweep.inverse.size - 1 // conv index of "sweep start aligned with recording start, lag 0"
        var peakIdx = zero; var peakVal = 0.0
        for (i in zero until conv.size) { val a = abs(conv[i]); if (a > peakVal) { peakVal = a; peakIdx = i } }
        val direct = when (mode) {
            DirectMode.PEAK -> peakIdx
            DirectMode.FIRST_ARRIVAL -> {
                val lim = (FIRST_ARRIVAL_MAX_PRE_SEC * sweep.sampleRate).toInt()
                var d = peakIdx
                for (i in max(zero, peakIdx - lim)..peakIdx) if (abs(conv[i]) >= 0.1 * peakVal) { d = i; break }
                d
            }
        }
        return Deconvolved(conv, zero, direct, sweep.sampleRate)
    }

    /**
     * Magnitude response of [ir] on [grid] with the frequency-dependent Gaussian window (see [WindowSettings]); power dB
     * (20 log10 |H|), 0 dB = recorded level equals played level. Direct summation per grid frequency: exact windows, no FFT bins.
     */
    fun magnitudeDb(ir: ImpulseResponse, grid: DoubleArray, window: WindowSettings = WindowSettings()): DoubleArray {
        val fs = ir.sampleRate.toDouble()
        val d = ir.directIndex
        val h = ir.data
        val leftMax = d
        val rightMax = h.size - 1 - d
        return DoubleArray(grid.size) { gi ->
            val f = grid[gi]
            val width = window.widthSec(f) // seconds between half-amplitude points
            val a = ln(2.0) / ((width / 2.0) * (width / 2.0))
            val reachSamples = window.gaussReach * width * fs
            val nl = min(leftMax.toDouble(), reachSamples).toInt()
            val nr = min(rightMax.toDouble(), reachSamples).toInt()
            val w = 2.0 * PI * f / fs
            var re = 0.0; var im = 0.0
            for (k in -nl..nr) {
                val t = k / fs
                val g = exp(-a * t * t)
                val base = if (k >= 0) taper(k, window.rightSec * fs) else taper(-k, window.leftSec * fs)
                val v = h[d + k] * g * base
                val ph = w * k
                re += v * cos(ph); im -= v * sin(ph)
            }
            20.0 * log10(max(sqrt(re * re + im * im), 1e-12))
        }
    }

    /**
     * [magnitudeDb] computed with recurrences instead of a cos, sin and exp per sample (rotating phasor, Gaussian by its ratio
     * recurrence, both reset exactly every [RESYNC] samples): the same sum to ~1e-9 dB, several times faster. v0.2.5 uses it for the
     * noise floors (several windows per sweep) and the harmonics; the fundamental keeps [magnitudeDb], so responses are unchanged.
     */
    fun magnitudeDbFast(ir: ImpulseResponse, grid: DoubleArray, window: WindowSettings = WindowSettings()): DoubleArray {
        val fs = ir.sampleRate.toDouble()
        val d = ir.directIndex
        val h = ir.data
        val leftMax = d
        val rightMax = h.size - 1 - d
        // tapered samples, once per IR: v[k] for k = -leftMax..rightMax at index k + leftMax
        val v = DoubleArray(leftMax + rightMax + 1) { i ->
            val k = i - leftMax
            h[d + k] * (if (k >= 0) taper(k, window.rightSec * fs) else taper(-k, window.leftSec * fs))
        }
        return DoubleArray(grid.size) { gi ->
            val f = grid[gi]
            val width = window.widthSec(f)
            val a = ln(2.0) / ((width / 2.0) * (width / 2.0)) / (fs * fs) // per sample^2
            val reachSamples = window.gaussReach * width * fs
            val nl = min(leftMax.toDouble(), reachSamples).toInt()
            val nr = min(rightMax.toDouble(), reachSamples).toInt()
            val w = 2.0 * PI * f / fs
            val cw = cos(w); val sw = sin(w); val q = exp(-2.0 * a)
            var re = v[leftMax]; var im = 0.0
            // k = 1..nr (phasor e^{-iwk}), then k = -1..-nl (e^{+iw|k|}); same Gaussian both ways
            for (dir in 0..1) {
                val n = if (dir == 0) nr else nl
                val sgn = if (dir == 0) 1 else -1
                var c = 1.0; var s = 0.0; var g = 1.0; var r = exp(-a)
                var k = 1
                while (k <= n) {
                    if (k % RESYNC == 0) {
                        c = cos(w * k); s = sin(w * k); g = exp(-a * k.toDouble() * k); r = exp(-a * (2.0 * k + 1))
                    } else {
                        val c2 = c * cw - s * sw; s = s * cw + c * sw; c = c2
                        g *= r; r *= q
                    }
                    val x = v[leftMax + sgn * k] * g
                    re += x * c; im -= sgn * x * s
                    k++
                }
            }
            20.0 * log10(max(sqrt(re * re + im * im), 1e-12))
        }
    }

    private const val RESYNC = 1024

    private fun taper(k: Int, lenSamples: Double): Double {
        val start = 0.75 * lenSamples
        return when {
            k <= start -> 1.0
            k >= lenSamples -> 0.0
            else -> 0.5 * (1.0 + cos(PI * (k - start) / (0.25 * lenSamples)))
        }
    }

    /**
     * Noise floor on [grid] (power dB, same units as [magnitudeDb]) from a capture of the room with nothing playing (pre-roll):
     * the pre-roll is tiled to cover the sweep's inverse filter plus 2 s, run through the SAME inverse filter and the same window
     * rule, so signal and noise are compared in identical units. Needs at least 0.25 s of pre-roll.
     */
    fun noiseFloorDb(
        preRoll: DoubleArray, sweep: SweepStimulus, grid: DoubleArray, window: WindowSettings = WindowSettings(),
    ): DoubleArray {
        return noiseFloorDb(noiseDeconvolved(preRoll, sweep), preRoll.size, sweep, grid, window)
    }

    /** [noiseFloorDb] from an already deconvolved pre-roll of [preRollSamples] samples. */
    fun noiseFloorDb(n: Deconvolved, preRollSamples: Int, sweep: SweepStimulus, grid: DoubleArray, window: WindowSettings = WindowSettings()): DoubleArray =
        powerMeanDb(noiseWindowOffsets(preRollSamples, sweep.sampleRate).map { magnitudeDbFast(n.shifted(it).fundamental(sweep, window), grid, window) })

    /**
     * v0.2.5: the noise floor is the power mean of the same windowed analysis at [NOISE_WINDOW_STEP_SEC] steps across the pre-roll
     * (a 3 s pre-roll gives 6 windows, 1 s gives 2). One window alone has a few dB of random spread per 1/6 octave at any pre-roll
     * length (the frequency-dependent window is only a few ms long in the treble); averaging windows over a longer pre-roll is what
     * makes the 3 s floor steadier. Offsets in samples from the first window.
     */
    fun noiseWindowOffsets(preRollSamples: Int, fs: Int): List<Int> {
        val step = (NOISE_WINDOW_STEP_SEC * fs).toInt()
        val m = max(1, preRollSamples / step)
        return (0 until m).map { it * step }
    }

    const val NOISE_WINDOW_STEP_SEC = 0.5

    /** Power mean of dB curves of equal length. */
    fun powerMeanDb(curves: List<DoubleArray>): DoubleArray = DoubleArray(curves[0].size) { i ->
        var s = 0.0; for (c in curves) s += 10.0.pow(c[i] / 10.0); 10.0 * log10(s / curves.size)
    }

    /**
     * The pre-roll tiled to cover the inverse filter plus 2 s and deconvolved; its "direct sound" is put 1 s into the fully
     * overlapped region plus the 5th harmonic's lag, so every harmonic window is cut from fully overlapped noise like from a real sweep
     * ([Distortion] uses it for the noise floor at each harmonic).
     */
    fun noiseDeconvolved(preRoll: DoubleArray, sweep: SweepStimulus): Deconvolved {
        val (tiled, zero, direct) = noiseTiled(preRoll, sweep)
        return Deconvolved(Fft.convolve(tiled, sweep.inverse), zero, direct, sweep.sampleRate)
    }

    /** [noiseDeconvolved] through the plain and the [SweepStimulus.harmonicInverse] at once. */
    fun noiseDeconvolvedWithHarmonics(preRoll: DoubleArray, sweep: SweepStimulus): Pair<Deconvolved, Deconvolved> {
        val (tiled, zero, direct) = noiseTiled(preRoll, sweep)
        val (c, h) = Fft.convolveTwo(tiled, sweep.inverse, sweep.harmonicInverse)
        return Deconvolved(c, zero, direct, sweep.sampleRate) to Deconvolved(h, zero, direct, sweep.sampleRate)
    }

    /**
     * v0.3.1: [noiseDeconvolvedWithHarmonics] with the tile cut after the last sample any window reads (the last noise window's right
     * edge; a linear convolution up to an index never depends on input after it, so the cut changes nothing that is read) and through
     * [Fft.convolveTwoWrapped]: 2^19 instead of 2^20 at 48 kHz.
     */
    fun noiseDeconvolvedWithHarmonicsWrapped(preRoll: DoubleArray, sweep: SweepStimulus, window: WindowSettings = WindowSettings()): Pair<Deconvolved, Deconvolved> {
        val (tiled0, zero, direct) = noiseTiled(preRoll, sweep)
        val fs = sweep.sampleRate
        val need = direct + noiseWindowOffsets(preRoll.size, fs).max() + (window.rightSec * fs).toInt() + 2
        val tiled = if (need < tiled0.size) tiled0.copyOf(need) else tiled0
        val w = Fft.convolveTwoWrapped(tiled, sweep.inverse, sweep.harmonicInverse)
        return Deconvolved(w.c, zero, direct, fs, w.validFrom, w.validTo) to Deconvolved(w.h, zero, direct, fs, w.validFrom, w.validTo)
    }

    private fun noiseTiled(preRoll: DoubleArray, sweep: SweepStimulus): Triple<DoubleArray, Int, Int> {
        require(preRoll.size >= sweep.sampleRate / 4) { "pre-roll shorter than 0.25 s" }
        val fs = sweep.sampleRate
        val lag = (sweep.harmonicLagSec(MAX_HARMONIC) * fs).toInt()
        val len = sweep.inverse.size + 2 * fs + lag + preRoll.size
        val zero = sweep.inverse.size - 1
        return Triple(DoubleArray(len) { preRoll[it % preRoll.size] }, zero, zero + fs + lag)
    }

    /** Highest harmonic analysed by [Distortion]. */
    const val MAX_HARMONIC = 5

    /**
     * Full single-sweep analysis: deconvolve, window, magnitude on [grid], optional noise floor from [preRoll] -> per-frequency
     * SNR (smoothed 1/6 oct in power on both sides), optional mic [cal] subtracted.
     */
    fun measure(
        recording: DoubleArray, sweep: SweepStimulus,
        preRoll: DoubleArray? = null, cal: MicCal? = null,
        grid: DoubleArray = LogGrid.forSampleRate(sweep.sampleRate),
        window: WindowSettings = WindowSettings(), mode: DirectMode = DirectMode.PEAK,
    ): SweepResult = analyse(recording, sweep, preRoll, cal, grid, window, mode, distortion = false).result

    /** [measure] plus, when [distortion] is set, the harmonic distortion of the same sweep ([Distortion.analyse]). */
    class SweepAnalysis(
        val result: SweepResult, val distortion: DistortionResult?,
        /** v0.2.7: the pre-roll's noise floor on the grid, 1/6-octave smoothed, mic calibration NOT applied (what the SNR was computed from); null without a pre-roll. */
        val noiseSmoothedDb: DoubleArray? = null,
    )

    fun analyse(
        recording: DoubleArray, sweep: SweepStimulus,
        preRoll: DoubleArray? = null, cal: MicCal? = null,
        grid: DoubleArray = LogGrid.forSampleRate(sweep.sampleRate),
        window: WindowSettings = WindowSettings(), mode: DirectMode = DirectMode.PEAK,
        distortion: Boolean = true,
    ): SweepAnalysis {
        // v0.3.1: half-size FFTs with wrap-around (see Fft.convolveTwoWrapped); if any window would read a part they did not compute,
        // the whole analysis is done again with the full-size FFTs of v0.3.0 (same result as before)
        if (distortion) try { return analyse(recording, sweep, preRoll, cal, grid, window, mode, wrapped = true) } catch (_: OutsideWrappedRange) {}
        return analyse(recording, sweep, preRoll, cal, grid, window, mode, distortion, wrapped = false)
    }

    private fun analyse(
        recording: DoubleArray, sweep: SweepStimulus, preRoll: DoubleArray?, cal: MicCal?, grid: DoubleArray,
        window: WindowSettings, mode: DirectMode, distortion: Boolean = true, wrapped: Boolean,
    ): SweepAnalysis {
        val (dec, decH) = if (distortion) (if (wrapped) deconvolveWithHarmonicsWrapped(recording, sweep, mode) else deconvolveWithHarmonics(recording, sweep, mode))
            else deconvolve(recording, sweep, mode) to null
        val ir = dec.fundamental(sweep, window)
        // v0.2.7: the recurrence version (matches the exact one to ~1e-6 dB, ~10x faster); see DeconvolveSpeedTest
        val mag = magnitudeDbFast(ir, grid, window)
        var snr: DoubleArray? = null; var nSmooth: DoubleArray? = null
        val noisePair = preRoll?.let {
            if (!distortion) noiseDeconvolved(it, sweep) to null
            else if (wrapped) noiseDeconvolvedWithHarmonicsWrapped(it, sweep, window) else noiseDeconvolvedWithHarmonics(it, sweep)
        }
        if (preRoll != null) {
            val noise = noiseFloorDb(noisePair!!.first, preRoll.size, sweep, grid, window)
            val s = VariableSmoothing.fixedOctave(grid, mag, 6.0)
            val n = VariableSmoothing.fixedOctave(grid, noise, 6.0)
            snr = DoubleArray(grid.size) { s[it] - n[it] }; nSmooth = n
        }
        var clipped = 0; var peak = 0.0
        for (v in recording) { val a = abs(v); if (a >= CLIP_LEVEL) clipped++; if (a > peak) peak = a }
        val resp = FrequencyResponse(grid, mag, snr)
        val res = SweepResult(if (cal != null) cal.apply(resp) else resp, sweep.sampleRate, clipped, peak, ir.delaySamples)
        // harmonics are cut from the deconvolution with the tapered inverse (same length, so the direct index is the same)
        val dist = if (decH == null) null else
            Distortion.analyse(decH, sweep, mag, grid, noisePair?.second, cal, window,
                noiseOffsets = preRoll?.let { noiseWindowOffsets(it.size, sweep.sampleRate) } ?: listOf(0))
        return SweepAnalysis(res, dist, nSmooth)
    }
}
