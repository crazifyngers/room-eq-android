package app.roomeq.android.core.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v0.2.7: the measurement sweep with an acoustic timing reference before it and a second one after it, as one played file.
 *
 * Layout (samples at [sampleRate]):
 *   lead silence | reference 1 | gap | [sweep.signal] (its own 0.5 s pre-silence, the 5 s log sweep, 1.0 s post-silence) | end gap |
 *   reference 2 | tail.
 *
 * Sources:
 *  - REW, Making measurements (https://roomeqwizard.com/help/help_en-GB/html/makingmeasurements.html): "The timing signal is a sweep
 *    from 5 kHz to 20 kHz lasting about 700 ms"; for file playback "The sweep file must include the acoustic timing reference signal".
 *  - REW, Analysis preferences (https://roomeqwizard.com/help/help_en-GB/html/analysis.html): "If this option [Adjust clock with
 *    acoustic ref] is selected an additional timing reference signal is played at at the end of the sweep and the time between the
 *    timing reference signals is used to calculate any clock adjustment required to match the input and output device clock rates."
 *    That is why there is a second reference: the clock ratio is the measured spacing of the two over the spacing in the file.
 *  - Bryan, Kolar, Abel, "Impulse response measurements in the presence of clock drift", AES 129 (2010),
 *    https://njb.github.io/research/AES129_ClockDrift.pdf: marker times by peak interpolation, drift as a time-scale, corrected
 *    by windowed-sinc resampling.
 *
 * Own design choices (not from REW, which does not document them): the reference is a LOG sweep with 5 ms raised-cosine fades at the
 * sweep's own peak level; the gaps (0.5 s); detection by matched filter with a windowed-sinc sub-sample peak; the spacing measured by
 * cross-correlating the two received references' matched-filter outputs (both carry the same room response, so a strong reflection
 * cannot make the two detections pick different paths); the detection threshold and the correction threshold below.
 */
class ReferencedSweep(
    val sweep: SweepStimulus,
    /** One timing reference as played (5-20 kHz, ~0.7 s, faded, at the sweep's peak level). */
    val reference: DoubleArray,
    val leadSamples: Int,
    val gapSamples: Int,
    val endGapSamples: Int,
    val tailSamples: Int,
) {
    val sampleRate: Int get() = sweep.sampleRate
    val ref1Start: Int get() = leadSamples
    /** Where [SweepStimulus.signal] (with its pre-silence) starts in [signal]. */
    val sweepSignalStart: Int get() = leadSamples + reference.size + gapSamples
    val ref2Start: Int get() = sweepSignalStart + sweep.signal.size + endGapSamples
    /** Reference 1 start to reference 2 start, in file samples. */
    val spacing: Int get() = ref2Start - ref1Start
    /** Reference 1 start to the start of the analysed stretch (the sweep's own pre-silence): the same t=0 for every sweep. */
    val segmentOffset: Int get() = sweepSignalStart - ref1Start

    val signal: DoubleArray by lazy {
        val out = DoubleArray(ref2Start + reference.size + tailSamples)
        reference.copyInto(out, ref1Start)
        sweep.signal.copyInto(out, sweepSignalStart)
        reference.copyInto(out, ref2Start)
        out
    }
    val durationSec: Double get() = signal.size.toDouble() / sampleRate
}

/** Where a timing reference was found in a capture. */
class ReferenceHit(
    /** Sub-sample index in the capture where the reference's first sample arrived. */
    val position: Double,
    /** Matched-filter peak over the matched-filter output's RMS on room noise alone (dB). */
    val scoreDb: Double,
    /** +1, or -1 when the speaker or mic inverts polarity. */
    val polarity: Int,
    /** Share of the matched filter's energy within 3 ms of the peak, out of +-100 ms (0-1; see [TimingReference.detect]). */
    val corr: Double = 1.0,
)

/** The two references' spacing in the capture and the clock offset it gives. */
class ClockEstimate(
    val second: ReferenceHit,
    /** Measured spacing (capture samples), from the cross-correlation of the two references' matched-filter outputs. */
    val spacing: Double,
    /** Capture samples per played sample. */
    val ratio: Double,
    /** The file's spacing of the two references (played samples). */
    val nominal: Int = 0,
    /**
     * Spacing of the two references' FIRST arrivals (capture samples; null when either could not be found). A reflection never
     * arrives before the direct sound, so this does not move when a reflection is stronger in one reference than in the other,
     * which the strongest-peak positions and the cross-correlation can both follow (own design).
     */
    val firstArrivalSpacing: Double? = null,
    /** Where reference 1's strongest peak was found (capture samples). */
    val firstPosition: Double = 0.0,
) {
    /** Positive: the mic's clock runs fast relative to the speaker's (more samples recorded for the same played stretch). */
    val ppm: Double get() = (ratio - 1.0) * 1e6
    /** Spacing of the two references' strongest peaks (the detections), capture samples. */
    val peakSpacing: Double get() = second.position - firstPosition
    /** The clock offset the first arrivals' spacing gives (ppm), or null. */
    val firstArrivalPpm: Double? get() = if (nominal > 0) firstArrivalSpacing?.let { (it / nominal - 1.0) * 1e6 } else null
    /** The clock offset the strongest peaks' spacing gives (ppm). */
    val peakPpm: Double get() = if (nominal > 0) (peakSpacing / nominal - 1.0) * 1e6 else 0.0
}

object TimingReference {
    const val F1_HZ = 5_000.0
    const val F2_HZ = 20_000.0
    const val SECONDS = 0.7
    const val FADE_SEC = 0.005
    const val LEAD_SEC = 0.5
    const val GAP_SEC = 0.5
    const val END_GAP_SEC = 0.5
    const val TAIL_SEC = 0.5

    /**
     * A reference counts as found when its matched-filter peak is this far above the matched filter's RMS on room noise (own choice).
     * Gaussian noise passes 10 sigma (20 dB) with a probability far under 1e-20 per sample; a reference at typical levels (sweep ~ -71
     * dBFS at the mic, noise ~ -83 dBFS) scores 50-60 dB because the 0.7 s chirp has a time-bandwidth product of about 10,000.
     */
    const val MIN_SCORE_DB = 20.0
    /** Smallest share of the matched filter's energy near its peak that counts as the reference (own choice; see [detect]). */
    const val MIN_CORR = 0.1
    /** Largest clock offset searched for. Real devices differ by tens of ppm (Bryan et al.: 17-33 ppm); beyond this is not a clock. */
    const val MAX_PPM = 500.0
    /**
     * Correction (resampling) is applied when |offset| is above this (own choice). The uncorrected slip over the 5 s sweep is
     * offset x 240,000 samples: 0.12 samples at 0.5 ppm, i.e. under 18 degrees of phase at 20 kHz and under 2 degrees at 2 kHz, and a
     * magnitude change far below 0.01 dB. The estimate itself is good to about 0.05 ppm (TimingReferenceTest), so 0.5 ppm is well
     * above its noise.
     */
    const val CORRECT_ABOVE_PPM = 0.5
    /** A first arrival counts from this share of the reference's strongest peak (amplitude, -12 dB; own choice). */
    const val FIRST_ARRIVAL_FRACTION = 0.25
    /**
     * Two spacings (cross-correlation and first arrivals) agree when they are within this many capture samples (own choice: 16 samples
     * = 0.33 ms, about 40 ppm of the 8.2 s spacing; the session's sweeps scatter by a few samples, a lost stretch or a mispicked
     * path by 30 or more).
     */
    const val SPACING_AGREE_SAMPLES = 16.0

    /** The 5-20 kHz log sweep, [SECONDS] long, with [FADE_SEC] raised-cosine fades, scaled to [peak]. */
    fun chirp(sampleRate: Int, peak: Double): DoubleArray {
        val n = (SECONDS * sampleRate).roundToInt()
        val dur = n.toDouble() / sampleRate
        val l = dur / ln(F2_HZ / F1_HZ)
        val fade = (FADE_SEC * sampleRate).roundToInt()
        return DoubleArray(n) { i ->
            val t = i.toDouble() / sampleRate
            var v = sin(2.0 * PI * F1_HZ * l * (exp(t / l) - 1.0))
            if (i < fade) v *= 0.5 * (1 - cos(PI * i / fade))
            if (i >= n - fade) v *= 0.5 * (1 - cos(PI * (n - 1 - i) / fade))
            v * peak
        }
    }

    fun layout(sweep: SweepStimulus): ReferencedSweep {
        val fs = sweep.sampleRate
        fun s(sec: Double) = (sec * fs).roundToInt()
        return ReferencedSweep(sweep, chirp(fs, sweep.peak), s(LEAD_SEC), s(GAP_SEC), s(END_GAP_SEC), s(TAIL_SEC))
    }

    /**
     * Matched filter: out[i] = sum_k x[from + i + k] * ref[k] for i in 0 until (to - from), i.e. the reference's correlation with the
     * capture when the reference starts at sample from + i. Samples past the end of [x] count as zero.
     */
    fun matchedFilter(x: DoubleArray, from: Int, to: Int, ref: DoubleArray): DoubleArray {
        val a = max(0, from); val b = min(x.size, to + ref.size)
        if (b <= a) return DoubleArray(max(0, to - from))
        val seg = x.copyOfRange(a, b)
        val rev = DoubleArray(ref.size) { ref[ref.size - 1 - it] }
        val c = Fft.convolve(seg, rev)  // c[j] = sum_k seg[j - k] rev[k] = sum_k seg[j - (n-1) + k'] ref[k']
        val out = DoubleArray(max(0, to - from))
        for (i in out.indices) {
            val j = (from + i - a) + ref.size - 1
            out[i] = if (j in c.indices) c[j] else 0.0
        }
        return out
    }

    /** RMS of the matched filter over room noise alone (the pre-roll): the scale of [ReferenceHit.scoreDb]. */
    fun noiseLevel(noise: DoubleArray, ref: DoubleArray): Double {
        if (noise.size < ref.size * 2) return 0.0
        val m = matchedFilter(noise, 0, noise.size - ref.size, ref)
        var s = 0.0
        for (v in m) s += v * v
        return sqrt(s / m.size)
    }

    /**
     * The strongest arrival of [ref] starting in [from, to) of [x], or null when none is [MIN_SCORE_DB] above [noiseRms] (the matched
     * filter's RMS on room noise; when 0 or unknown, the median absolute value of the matched filter in the window is used instead).
     */
    fun detect(
        x: DoubleArray, from: Int, to: Int, ref: DoubleArray, noiseRms: Double, minScoreDb: Double = MIN_SCORE_DB, minCorr: Double = MIN_CORR,
    ): ReferenceHit? {
        val lo = max(0, from); val hi = min(to, x.size - ref.size / 2)
        if (hi - lo < 4) return null
        val m = matchedFilter(x, lo, hi, ref)
        // The arrival is the peak of the matched filter's ENVELOPE (magnitude of its analytic signal), not of its 12 kHz carrier: a room
        // or speaker that shifts the phase in the 5-20 kHz band moves the carrier's highest cycle by whole periods (about 4 samples),
        // but not the envelope, which sits at the band's group delay.
        val (re, im) = analytic(m)
        var best = 0
        for (i in m.indices) if (re[i] * re[i] + im[i] * im[i] > re[best] * re[best] + im[best] * im[best]) best = i
        val scale = if (noiseRms > 0) noiseRms else median(m.map { abs(it) }) * 1.4826
        val peak = sqrt(re[best] * re[best] + im[best] * im[best])
        val score = if (scale > 0) 20 * log10(peak / scale) else 200.0
        if (!(score >= minScoreDb)) return null
        // Shape check (own design): how much of the matched filter's energy (above the noise) sits within 3 ms of the peak, out of
        // +-100 ms. A received reference is one sharp peak plus the room's reflections (most rooms: 0.3-0.9). The 5-20 kHz part of
        // the measurement sweep itself runs at another rate and only smears over about 0.2 s (under 0.05), although it can be loud
        // enough to pass the score.
        val rate = ref.size / SECONDS
        val w1 = (0.003 * rate).toInt(); val w2 = (0.100 * rate).toInt()
        val nb2 = if (noiseRms > 0) 2 * noiseRms * noiseRms else 0.0
        var inner = 0.0; var outer = 0.0
        for (k in -w2..w2) {
            val i = best + k
            if (i !in m.indices) continue
            val e = max(0.0, re[i] * re[i] + im[i] * im[i] - nb2)
            outer += e; if (k in -w1..w1) inner += e
        }
        val corr = if (outer > 0) inner / outer else 0.0
        if (corr < minCorr) return null
        val pol = if (re[best] >= 0) 1 else -1
        val t = SubSample.maximize(best) { u -> val a = SubSample.at(re, u); val b = SubSample.at(im, u); a * a + b * b }
        return ReferenceHit(lo + t, score, pol, corr)
    }

    /** The analytic signal of [x] (FFT, negative frequencies zeroed): real part [x], imaginary part its Hilbert transform. */
    fun analytic(x: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val n = Fft.nextPow2(maxOf(2, x.size * 2))
        val re = x.copyOf(n); val im = DoubleArray(n)
        val fft = Fft.of(n)
        fft.forward(re, im)
        for (k in 1 until n / 2) { re[k] *= 2; im[k] *= 2 }
        for (k in n / 2 + 1 until n) { re[k] = 0.0; im[k] = 0.0 }
        fft.inverse(re, im)
        return DoubleArray(x.size) { re[it] / n } to DoubleArray(x.size) { im[it] / n }
    }

    /**
     * The second reference and the clock ratio. [first] is reference 1 in [x]; [nominal] the spacing in the file. The spacing is the
     * peak of the cross-correlation of the matched-filter output around reference 1 with the one around reference 2 (own design, see
     * the class doc), searched within +-[MAX_PPM]. Null when reference 2 is missing or not [minScoreDb] above the noise.
     */
    fun clock(
        x: DoubleArray, first: ReferenceHit, nominal: Int, ref: DoubleArray, noiseRms: Double, sampleRate: Int,
        minScoreDb: Double = MIN_SCORE_DB,
    ): ClockEstimate? {
        val span = (nominal * MAX_PPM * 1e-6).toInt() + 4
        val p1 = first.position.roundToInt()
        val w = (0.010 * sampleRate).toInt()  // 10 ms of room response around each reference's direct arrival
        val guard = 32                   // room for the sub-sample interpolation
        if (p1 + nominal + span + w + guard + ref.size > x.size) return null
        val hit2 = detect(x, p1 + nominal - span, p1 + nominal + span + 1, ref, noiseRms, minScoreDb) ?: return null
        val a = p1 - w - span - guard
        val b = p1 + nominal + span + w + guard
        if (a < 0) return null
        val m = matchedFilter(x, a, b, ref)
        val c1 = p1 - a
        // R(d) = sum_k m[c1 + k] m[c1 + d + k], k in -w..w; d around nominal
        val d0 = nominal - span - guard
        val r = DoubleArray(2 * (span + guard) + 1) { j ->
            val d = d0 + j
            var s = 0.0
            for (k in -w..w) {
                val i1 = c1 + k; val i2 = c1 + d + k
                if (i1 in m.indices && i2 in m.indices) s += m[i1] * m[i2]
            }
            s
        }
        var best = guard
        for (j in guard until r.size - guard) if (r[j] > r[best]) best = j
        val spacing = d0 + SubSample.peak(r, best)
        val ratio = spacing / nominal
        if (abs(ratio - 1) * 1e6 > MAX_PPM) return null
        val e1 = firstArrival(x, first.position, ref, noiseRms); val e2 = firstArrival(x, hit2.position, ref, noiseRms)
        return ClockEstimate(hit2, spacing, ratio, nominal, if (e1 != null && e2 != null) e2 - e1 else null, first.position)
    }

    /**
     * Where the reference first arrives near [pos] (the position of its strongest peak): the first point within 10 ms before the
     * peak where the matched filter's envelope reaches [FIRST_ARRIVAL_FRACTION] of the peak (and 10 sigma of the room noise), taken
     * to the top of that pulse and refined to a sub-sample position. Null when no such point is found.
     */
    fun firstArrival(x: DoubleArray, pos: Double, ref: DoubleArray, noiseRms: Double): Double? {
        val rate = ref.size / SECONDS
        val w = (0.010 * rate).toInt()
        val p = pos.roundToInt()
        val lo = max(0, p - w); val hi = min(x.size - ref.size / 2, p + 9)
        if (hi - lo < 16) return null
        val m = matchedFilter(x, lo, hi, ref)
        val (re, im) = analytic(m)
        val env = DoubleArray(m.size) { sqrt(re[it] * re[it] + im[it] * im[it]) }
        var top = 0
        for (i in env.indices) if (env[i] > env[top]) top = i
        val thr = max(FIRST_ARRIVAL_FRACTION * env[top], 10 * noiseRms)
        var i = 0
        while (i < env.size && env[i] < thr) i++
        if (i >= env.size) return null
        // the top of this pulse: its main lobe is a few samples wide, so the highest point within 8 samples after the crossing
        var j = i
        for (k in i..min(env.size - 1, i + 8)) if (env[k] > env[j]) j = k
        i = j
        val t = SubSample.maximize(i) { u -> val a = SubSample.at(re, u); val b = SubSample.at(im, u); a * a + b * b }
        return lo + t
    }

    /** A capture placed by its timing references: [segment] is the stretch to deconvolve (the sweep's own pre-silence, sweep, post-silence). */
    class Aligned(
        val segment: DoubleArray,
        val first: ReferenceHit,
        val clock: ClockEstimate?,
        /** True when the capture was resampled by the clock ratio (|offset| above [CORRECT_ABOVE_PPM]). */
        val corrected: Boolean,
        /** Capture index of the segment's first sample (sub-sample). */
        val segmentStart: Double,
    )

    /**
     * Cuts the analysed stretch out of [rec] from reference 1 ([first]) and the file layout: it starts [ReferencedSweep.segmentOffset]
     * played samples after reference 1's arrival (so every sweep has the same t=0 relative to its reference) and, when the clock offset
     * is above [correctAbovePpm], is resampled by the measured ratio. Without a second reference the offset is unknown and nothing is
     * corrected.
     */
    fun align(rec: DoubleArray, layout: ReferencedSweep, first: ReferenceHit, noiseRms: Double, correctAbovePpm: Double = CORRECT_ABOVE_PPM): Aligned =
        alignWith(rec, layout, first, measureClock(rec, layout, first, noiseRms), correctAbovePpm)

    /** The second reference and the clock ratio of a capture whose first reference is [first] (null: the second was not found). */
    fun measureClock(rec: DoubleArray, layout: ReferencedSweep, first: ReferenceHit, noiseRms: Double): ClockEstimate? =
        clock(rec, first, layout.spacing, layout.reference, noiseRms, layout.sampleRate)

    /**
     * [align] with the clock already measured. [ratioOverride] (capture samples per played sample) replaces the measured ratio when
     * the caller judged the measured one unreliable and took the first arrivals' spacing instead (see [ClockEstimate.firstArrivalPpm]).
     */
    fun alignWith(
        rec: DoubleArray, layout: ReferencedSweep, first: ReferenceHit, clock: ClockEstimate?, correctAbovePpm: Double = CORRECT_ABOVE_PPM,
        ratioOverride: Double? = null,
    ): Aligned {
        val r = ratioOverride ?: clock?.ratio ?: 1.0
        val corrected = (clock != null || ratioOverride != null) && abs((r - 1.0) * 1e6) > correctAbovePpm
        val hit = if (corrected) refine(rec, first, layout.reference, r, layout.sampleRate.toDouble()) else first
        val start = hit.position + layout.segmentOffset * r
        val seg = Resample.segment(rec, start, if (corrected) r else 1.0, layout.sweep.signal.size, Resample.cutoffFor(layout.sampleRate.toDouble()))
        return Aligned(seg, hit, clock, corrected, start)
    }

    /**
     * Reference 1 found again after undoing the clock offset around it. A log chirp that is stretched by a clock offset matches the
     * template best a little early or late (a stretch of a log sweep is close to a time shift of L ln(1 + e), L = 0.7 s / ln 4): about
     * 4 samples at 100 ppm. Both references move by the same amount, so the spacing (and the ppm) is unaffected, but t=0 is not: so
     * the stretch around reference 1 is resampled to the speaker's clock and reference 1 is located there once more.
     */
    private fun refine(rec: DoubleArray, first: ReferenceHit, ref: DoubleArray, ratio: Double, sampleRate: Double): ReferenceHit {
        val margin = 2_000
        val a = first.position - margin
        val local = Resample.segment(rec, a, ratio, ref.size + 2 * margin, Resample.cutoffFor(sampleRate))
        val hit = detect(local, margin - 64, margin + 65, ref, 0.0, minScoreDb = Double.NEGATIVE_INFINITY, minCorr = 0.0) ?: return first
        return ReferenceHit(a + hit.position * ratio, first.scoreDb, hit.polarity, first.corr)
    }

    private fun median(v: List<Double>): Double {
        if (v.isEmpty()) return 0.0
        val s = v.sorted(); return s[s.size / 2]
    }
}

/** Band-limited sub-sample peak of a sampled signal (Kaiser-windowed sinc interpolation). */
object SubSample {
    private const val HALF = 16

    /** Value of [g] at fractional index [t] by windowed-sinc interpolation (16 taps a side). */
    fun at(g: DoubleArray, t: Double): Double {
        val i0 = kotlin.math.floor(t).toInt()
        var s = 0.0
        for (i in i0 - HALF + 1..i0 + HALF) {
            if (i < 0 || i >= g.size) continue
            s += g[i] * Resample.kernel(t - i, HALF.toDouble(), 0.5)
        }
        return s
    }

    /** The maximum of [g] near the integer maximum [i], to about 1e-4 sample (grid search, then golden section). */
    fun peak(g: DoubleArray, i: Int): Double = maximize(i) { at(g, it) }

    /** The maximum of the smooth function [f] within one sample of [i] (1/16-sample grid, then golden section). */
    fun maximize(i: Int, f: (Double) -> Double): Double {
        var bestT = i.toDouble(); var bestV = f(bestT)
        var t = i - 1.0
        while (t <= i + 1.0) { val v = f(t); if (v > bestV) { bestV = v; bestT = t }; t += 1.0 / 16 }
        var a = bestT - 1.0 / 16; var b = bestT + 1.0 / 16
        val gr = (sqrt(5.0) - 1) / 2
        var c = b - gr * (b - a); var d = a + gr * (b - a)
        var fc = f(c); var fd = f(d)
        repeat(40) {
            if (fc > fd) { b = d; d = c; fd = fc; c = b - gr * (b - a); fc = f(c) }
            else { a = c; c = d; fc = fd; d = a + gr * (b - a); fd = f(d) }
        }
        return (a + b) / 2
    }
}

/** Band-limited resampling of a capture (Kaiser-windowed sinc). */
object Resample {
    /** Taps on each side. */
    const val HALF = 32
    /** Cut-off as a fraction of the sample rate (11/24: 22 kHz at a 48 kHz capture); flat (well under 0.01 dB) to 20 kHz at that rate. */
    const val CUTOFF = 11.0 / 24.0
    /** Cut-off in Hz that [cutoffFor] aims for: the passband stays flat to 20 kHz with this transition (checked at 44.1 kHz and above). */
    private const val CUTOFF_HZ = 22_000.0
    /** Highest cut-off fraction (just under Nyquist) so the window's transition still fits. */
    private const val CUTOFF_MAX = 0.499

    /** Cut-off fraction for a capture at [sampleRate]: [CUTOFF_HZ] (never lower than [CUTOFF]), so 20 kHz passes flat at 44.1 kHz too. */
    fun cutoffFor(sampleRate: Double): Double = maxOf(CUTOFF, minOf(CUTOFF_MAX, CUTOFF_HZ / sampleRate))
    private const val BETA = 8.0
    private const val STEPS = 512
    private val tables = java.util.concurrent.ConcurrentHashMap<Double, DoubleArray>()
    private fun tableFor(cutoff: Double): DoubleArray =
        tables.getOrPut(cutoff) { DoubleArray(HALF * STEPS + 2) { j -> kernel(j.toDouble() / STEPS, HALF.toDouble(), cutoff) } }

    /** Kaiser-windowed sinc with [half] taps a side and cut-off [fc] (fraction of the sample rate), at offset [t] samples. */
    fun kernel(t: Double, half: Double, fc: Double): Double {
        val at = abs(t)
        if (at >= half) return 0.0
        val x = 2 * fc * t
        val sinc = if (abs(x) < 1e-12) 1.0 else sin(PI * x) / (PI * x)
        val r = at / half
        return 2 * fc * sinc * besselI0(BETA * sqrt(1 - r * r)) / besselI0(BETA)
    }

    /** [kernel] with its own Kaiser [beta] (v0.3.1, [RateConverter]). */
    fun kernelWith(t: Double, half: Double, fc: Double, beta: Double): Double {
        val at = abs(t)
        if (at >= half) return 0.0
        val x = 2 * fc * t
        val sinc = if (abs(x) < 1e-12) 1.0 else sin(PI * x) / (PI * x)
        val r = at / half
        return 2 * fc * sinc * besselI0(beta * sqrt(1 - r * r)) / besselI0(beta)
    }

    private fun besselI0(x: Double): Double {
        var s = 1.0; var t = 1.0; var k = 1
        while (k < 50) { t *= (x / (2 * k)) * (x / (2 * k)); s += t; if (t < 1e-17 * s) break; k++ }
        return s
    }

    private fun tap(table: DoubleArray, t: Double): Double {
        val u = abs(t) * STEPS
        val j = u.toInt()
        if (j >= HALF * STEPS) return 0.0
        val f = u - j
        return table[j] * (1 - f) + table[j + 1] * f
    }

    /**
     * out[k] = x(start + k * step) for k in 0 until [n], band-limited to [cutoff] (fraction of the sample rate, see [cutoffFor]); samples outside [x] are zero. With step = the
     * capture's clock ratio this undoes the clock offset; with step = 1 it is a pure (sub-sample) shift.
     */
    fun segment(x: DoubleArray, start: Double, step: Double, n: Int, cutoff: Double = CUTOFF): DoubleArray {
        val table = tableFor(cutoff)
        val out = DoubleArray(n)
        for (k in 0 until n) {
            val t = start + k * step
            val i0 = kotlin.math.floor(t).toInt()
            val frac = t - i0
            var s = 0.0
            val lo = max(-HALF + 1, -i0); val hi = min(HALF, x.size - 1 - i0)
            for (o in lo..hi) s += x[i0 + o] * tap(table, frac - o)
            out[k] = s
        }
        return out
    }
}
