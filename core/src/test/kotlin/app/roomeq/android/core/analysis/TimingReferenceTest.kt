package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v0.2.7 timing reference: detection, clock offset and correction on simulated captures.
 *
 * The capture is built ANALYTICALLY: the played file is a closed-form signal (two 5-20 kHz log chirps and the 10 Hz-24 kHz log sweep, with
 * their fades), so the mic's samples are the formula evaluated at t = (n - delay) / ratio for any sub-sample delay and clock ratio. No
 * resampler is involved in making the test data, so the app's resampler is checked against the truth, not against itself.
 */
class TimingReferenceTest {
    private val fs = 48_000
    private val sweep = Stimulus.logSweep(fs)
    private val layout = TimingReference.layout(sweep)
    private val grid = LogGrid.forSampleRate(fs)

    /** The played file at fractional sample index [u] (same formulas and fades as the generators). */
    private fun played(u: Double): Double {
        val peak = sweep.peak
        fun chirp(v: Double): Double {
            val n = layout.reference.size
            if (v < 0 || v > n - 1) return 0.0
            val l = (n.toDouble() / fs) / ln(TimingReference.F2_HZ / TimingReference.F1_HZ)
            val fade = (TimingReference.FADE_SEC * fs)
            var x = sin(2 * PI * TimingReference.F1_HZ * l * (exp(v / fs / l) - 1))
            if (v < fade) x *= 0.5 * (1 - cos(PI * v / fade))
            if (v > n - 1 - fade) x *= 0.5 * (1 - cos(PI * (n - 1 - v) / fade))
            return x * peak
        }
        fun sw(v: Double): Double {
            val n = sweep.sweepSamples
            if (v < 0 || v > n - 1) return 0.0
            val l = 5.0 / ln(sweep.fEndHz / sweep.fStartHz)
            var x = sin(2 * PI * sweep.fStartHz * l * (exp(v / fs / l) - 1))
            val fi = 0.1 * fs; val fo = 0.01 * fs
            if (v < fi) x *= 0.5 * (1 - cos(PI * v / fi))
            if (v > n - 1 - fo) x *= 0.5 * (1 - cos(PI * (n - 1 - v) / fo))
            return x * peak
        }
        return chirp(u - layout.ref1Start) + sw(u - layout.sweepSignalStart - sweep.preSamples) + chirp(u - layout.ref2Start)
    }

    private class Sim(val capture: DoubleArray, val noise: DoubleArray, val ref1At: Double, val ppm: Double)

    /**
     * A capture: [preSec] of room noise, then the file arriving [delay] samples later (fractional) at clock ratio 1 + [ppm] (mic samples
     * per played sample), through a mild room with one reflection, scaled by [gainDb], plus white noise and optional tones.
     */
    private fun simulate(
        ppm: Double, delay: Double, gainDb: Double = -20.0, noiseDbfs: Double? = null, tones: List<Pair<Double, Double>> = emptyList(),
        refs: Boolean = true, seed: Long = 7, lowPassHz: Double? = null,
    ): Sim {
        val r = 1 + ppm * 1e-6
        val pre = 3 * fs
        val n = pre + (delay + layout.signal.size * r).toInt() + fs
        val start = pre + delay
        var y = DoubleArray(n) { i ->
            val u = (i - start) / r
            if (!refs && (u < layout.sweepSignalStart || u >= layout.ref2Start)) 0.0 else played(u)
        }
        val room = listOf(Biquad.peaking(fs.toDouble(), 100.0, 2.0, 6.0), Biquad.peaking(fs.toDouble(), 1000.0, 1.0, -3.0)) +
            (lowPassHz?.let { f -> List(8) { lowPass(f) } } ?: emptyList())
        for (b in room) y = b.process(y)
        val refl = 150 // a 3.1 ms reflection at -10 dB
        val z = DoubleArray(n) { i -> y[i] + if (i >= refl) 0.316 * y[i - refl] else 0.0 }
        val g = 10.0.pow(gainDb / 20)
        val rnd = Random(seed)
        val sigma = noiseDbfs?.let { 10.0.pow(it / 20) } ?: 0.0
        val out = DoubleArray(n) { i ->
            var v = z[i] * g + sigma * rnd.nextGaussian()
            for ((f, db) in tones) v += sqrt(2.0) * 10.0.pow(db / 20) * sin(2 * PI * f * i / fs)
            v
        }
        return Sim(out, out.copyOfRange(0, pre), start + layout.ref1Start * r, ppm)
    }

    /** RBJ second-order low-pass (Q 0.7071): eight of them make a subwoofer-like speaker. */
    private fun lowPass(f0: Double): Biquad {
        val w0 = 2 * PI * f0 / fs; val al = sin(w0) / (2 * 0.7071); val c = cos(w0); val a0 = 1 + al
        return Biquad((1 - c) / 2 / a0, (1 - c) / a0, (1 - c) / 2 / a0, -2 * c / a0, (1 - al) / a0)
    }

    private fun detect(s: Sim): ReferenceHit? {
        val nr = TimingReference.noiseLevel(s.noise, layout.reference)
        return TimingReference.detect(s.capture, 3 * fs, 3 * fs + 3 * fs, layout.reference, nr)
    }

    @Test fun `layout follows REW's reference and keeps the sweep unchanged`() {
        assertEquals((0.7 * fs).toInt(), layout.reference.size)
        assertEquals(-12.0, 20 * log10(layout.reference.maxOf { abs(it) }), 0.05)
        // the sweep part of the file is the v1 played signal, sample for sample
        for (i in sweep.signal.indices) assertEquals(sweep.signal[i], layout.signal[layout.sweepSignalStart + i], 0.0)
        assertEquals((0.5 * fs).toInt(), layout.ref1Start)
        assertEquals(((0.5 + 0.7 + 0.5) * fs).roundToInt(), layout.sweepSignalStart)
        assertEquals(((0.7 + 0.5 + 6.5 + 0.5) * fs).roundToInt(), layout.spacing)
        assertEquals(9.9, layout.durationSec, 1e-9)
        // the two references are silent outside their 5-20 kHz band (fades only leak a little)
        val ref = layout.reference.copyOf(65536); val im = DoubleArray(65536)
        Fft.of(65536).forward(ref, im)
        fun db(f: Double): Double { val k = (f / fs * 65536).toInt(); return 10 * log10(ref[k] * ref[k] + im[k] * im[k]) }
        assertTrue(db(1000.0) < db(10_000.0) - 40, "reference energy at 1 kHz")
    }

    @Test fun `detection within a sample and clock offset to 0_1 ppm with latency jitter and +-100 ppm`() {
        val rnd = Random(3)
        var worstPos = 0.0; var worstPpm = 0.0
        for (ppm in listOf(-100.0, -37.5, 0.0, 12.0, 100.0)) for (rep in 0 until 2) {
            val delay = 2_000 + rnd.nextDouble() * 60_000   // jitter: 42 ms to 1.29 s, fractional
            val s = simulate(ppm, delay, gainDb = -63.0, noiseDbfs = -83.0, seed = 11L + rep)
            val a = TimingReference.align(s.capture, layout, requireNotNull(detect(s)), TimingReference.noiseLevel(s.noise, layout.reference))
            val hit = a.first; val c = requireNotNull(a.clock)
            assertEquals(abs(ppm) > TimingReference.CORRECT_ABOVE_PPM, a.corrected)
            worstPos = maxOf(worstPos, abs(hit.position - s.ref1At)); worstPpm = maxOf(worstPpm, abs(c.ppm - ppm))
            assertTrue(hit.scoreDb > 30, "score ${hit.scoreDb}")
            assertTrue(hit.corr > 0.5, "shape ${hit.corr}")
        }
        println("timing reference: worst position error ${"%.3f".format(worstPos)} samples, worst clock error ${"%.3f".format(worstPpm)} ppm")
        assertTrue(worstPos < 1.0, "position error $worstPos samples")
        assertTrue(worstPpm < 0.1, "ppm error $worstPpm")
    }

    @Test fun `robust to a quiet room's noise and an interfering tone in the reference band`() {
        // an export: signal about -71 dBFS at the mic, noise about -83 dBFS. A steady 10 kHz whine as loud as the signal, and a 1 kHz hum.
        val s = simulate(+63.0, 30_123.4, gainDb = -63.0, noiseDbfs = -83.0, tones = listOf(10_000.0 to -71.0, 1_000.0 to -65.0))
        val sig = 20 * log10(sqrt(s.capture.sliceArray((s.ref1At + layout.segmentOffset).toInt() until (s.ref1At + layout.segmentOffset + sweep.signal.size).toInt()).let { a -> a.sumOf { it * it } / a.size }))
        println("simulated sweep level at the mic ${"%.1f".format(sig)} dBFS (with the tones)")
        val a = TimingReference.align(s.capture, layout, requireNotNull(detect(s)), TimingReference.noiseLevel(s.noise, layout.reference))
        val hit = a.first; val c = requireNotNull(a.clock)
        println("with tones: position error ${"%.3f".format(hit.position - s.ref1At)} samples, score ${"%.1f".format(hit.scoreDb)} dB, clock ${"%.3f".format(c.ppm)} ppm (true 63)")
        assertTrue(abs(hit.position - s.ref1At) < 1.0)
        assertTrue(abs(c.ppm - 63.0) < 0.2)
    }

    @Test fun `no reference gives null, also when the speaker cannot play high frequencies`() {
        val none = simulate(0.0, 5_000.0, gainDb = -40.0, noiseDbfs = -83.0, refs = false)
        assertNull(detect(none), "file without references")
        val sub = simulate(0.0, 5_000.0, gainDb = -40.0, noiseDbfs = -83.0, lowPassHz = 1_000.0)
        assertNull(detect(sub), "speaker without highs")
        // the measurement sweep's own 5-20 kHz stretch is not taken for a reference (search window over the whole file)
        val nr = TimingReference.noiseLevel(none.noise, layout.reference)
        val m = TimingReference.matchedFilter(none.capture, 3 * fs, none.capture.size - layout.reference.size, layout.reference)
        println("no references: matched-filter peak ${"%.1f".format(20 * log10(m.maxOf { abs(it) } / nr))} dB above the noise")
        assertNull(TimingReference.detect(none.capture, 3 * fs, none.capture.size - layout.reference.size, layout.reference, nr), "sweep taken for a reference")
        // silence only
        val quiet = simulate(0.0, 5_000.0, gainDb = -200.0, noiseDbfs = -83.0)
        assertNull(detect(quiet))
    }

    @Test fun `reference 1 found but reference 2 missing gives no clock estimate`() {
        val s = simulate(40.0, 5_000.0, gainDb = -40.0, noiseDbfs = -83.0)
        val cut = s.capture.copyOfRange(0, (s.ref1At + layout.spacing * 0.9).toInt())
        val hit = requireNotNull(TimingReference.detect(cut, 3 * fs, 6 * fs, layout.reference, TimingReference.noiseLevel(s.noise, layout.reference)))
        assertNull(TimingReference.clock(cut, hit, layout.spacing, layout.reference, 0.0, fs))
    }

    @Test fun `after correction the high frequencies match the no-drift case within 0_1 dB`() {
        fun response(s: Sim, correct: Boolean): Pair<FrequencyResponse, TimingReference.Aligned> {
            val hit = detect(s)!!
            val a = TimingReference.align(s.capture, layout, hit, TimingReference.noiseLevel(s.noise, layout.reference), if (correct) TimingReference.CORRECT_ABOVE_PPM else 1e9)
            return Deconvolve.analyse(a.segment, sweep, null, null, grid, distortion = false).result.response to a
        }
        val (ref, a0) = response(simulate(0.0, 12_345.25, noiseDbfs = null), true)
        assertTrue(!a0.corrected, "no drift: nothing to correct (measured ${a0.clock?.ppm} ppm)")
        var worstCorr = 0.0; var worstRaw = 0.0
        for (ppm in listOf(+100.0, -100.0)) {
            val s = simulate(ppm, 8_765.6, noiseDbfs = null)
            val (fixed, a) = response(s, true)
            assertTrue(a.corrected)
            val (raw, _) = response(s, false)
            for (i in grid.indices) if (grid[i] in 2_000.0..20_000.0) {
                worstCorr = maxOf(worstCorr, abs(fixed.levelDb[i] - ref.levelDb[i]))
                worstRaw = maxOf(worstRaw, abs(raw.levelDb[i] - ref.levelDb[i]))
            }
        }
        println("2-20 kHz vs no drift: corrected max ${"%.4f".format(worstCorr)} dB, uncorrected max ${"%.4f".format(worstRaw)} dB")
        assertTrue(worstCorr < 0.1, "corrected $worstCorr dB")
    }

    @Test fun `every sweep starts at the same t=0 relative to its reference`() {
        // Two captures with different latencies: the deconvolved direct sound lands on the same index of the analysed stretch.
        fun direct(delay: Double): Int {
            val s = simulate(25.0, delay, noiseDbfs = -90.0)
            val a = TimingReference.align(s.capture, layout, detect(s)!!, TimingReference.noiseLevel(s.noise, layout.reference))
            return Deconvolve.analyse(a.segment, sweep, null, null, grid, distortion = false).result.directDelaySamples
        }
        assertEquals(direct(3_000.3), direct(41_777.8))
    }

    @Test fun `resampler is flat to 20 kHz and a unit step is a pure shift`() {
        // a sum of tones at 1, 10, 19.5 kHz shifted by 0.37 samples equals the formula shifted by 0.37 samples
        val f = listOf(1_000.0, 10_000.0, 19_500.0)
        val x = DoubleArray(20_000) { i -> f.sumOf { sin(2 * PI * it * i / fs) } }
        val y = Resample.segment(x, 5_000.37, 1.0, 5_000)
        var err = 0.0
        for (k in y.indices) err = maxOf(err, abs(y[k] - f.sumOf { sin(2 * PI * it * (5_000.37 + k) / fs) }))
        assertTrue(err < 2e-3, "error $err (of amplitude 3)") // -63 dB re one tone
    }

    @Test fun `resampler keeps 20 kHz flat at 44100 and 48000`() {
        for (rate in listOf(44_100.0, 48_000.0)) {
            val x = DoubleArray(8_000) { i -> sin(2 * PI * 20_000.0 * i / rate) }
            for (frac in listOf(0.0, 0.37, 0.5)) {
                val y = Resample.segment(x, 2_000 + frac, 1.0, 2_000, Resample.cutoffFor(rate))
                val amp = sqrt(2 * y.sumOf { it * it } / y.size) // RMS: the sampled peaks of a 20 kHz tone depend on the phase
                assertEquals(0.0, 20 * log10(amp), 0.2, "rate $rate frac $frac amplitude $amp")
            }
        }
        assertEquals(Resample.CUTOFF, Resample.cutoffFor(48_000.0), 0.0)
    }

    // ---------------------------------------------------------------- v0.3.5.5: the clock offset from two paths
    /**
     * A capture whose references meet different rooms: reference 1 is mostly a reflection ([refl1] at +[delay] samples), reference 2
     * mostly the direct sound. No clock offset, no lost sample. The strongest peaks and the cross-correlation of the two references then
     * both follow the stronger path and measure a spacing [delay] samples too short.
     */
    private fun twoRooms(delay: Int, direct1: Double, refl1: Double, direct2: Double, refl2: Double): Sim {
        val pre = 3 * fs
        val start = pre + 20_000
        val n = start + layout.signal.size + fs
        val x = DoubleArray(n)
        val gain = 10.0.pow(-63.0 / 20)
        for (i in layout.signal.indices) {
            val inRef2 = i >= layout.sweepSignalStart + sweep.signal.size
            val (a, b) = if (inRef2) direct2 to refl2 else direct1 to refl1
            x[start + i] += a * gain * layout.signal[i]
            if (start + i + delay < n) x[start + i + delay] += b * gain * layout.signal[i]
        }
        val rnd = Random(5)
        val sigma = 10.0.pow(-83.0 / 20)
        for (i in x.indices) x[i] += sigma * rnd.nextGaussian()
        return Sim(x, x.copyOfRange(0, pre), (start + layout.ref1Start).toDouble(), 0.0)
    }

    @Test fun `a reflection stronger in one reference than in the other fools the cross-correlation, the first arrivals do not`() {
        val delay = 65   // 1.35 ms, 0.46 m of path: -165.5 ppm over the 8.2 s spacing, the size of the -165.9 ppm that rejected a complete capture
        val s = twoRooms(delay, direct1 = 0.35, refl1 = 1.0, direct2 = 1.0, refl2 = 0.35)
        val nr = TimingReference.noiseLevel(s.noise, layout.reference)
        val hit = requireNotNull(detect(s))
        val c = requireNotNull(TimingReference.measureClock(s.capture, layout, hit, nr))
        println("two rooms: cross-correlation ${"%.1f".format(c.ppm)} ppm, strongest peaks ${"%.1f".format(c.peakPpm)} ppm, first arrivals ${"%.1f".format(c.firstArrivalPpm)} ppm (true 0)")
        assertTrue(c.ppm < -150 && c.ppm > -180, "cross-correlation ${c.ppm}")
        assertTrue(abs(c.peakPpm - c.ppm) < 20, "strongest peaks ${c.peakPpm}")
        assertTrue(abs(c.firstArrivalPpm!!) < 10, "first arrivals ${c.firstArrivalPpm}")
        assertTrue(abs(c.firstArrivalSpacing!! - c.spacing) > TimingReference.SPACING_AGREE_SAMPLES, "the two spacings disagree")
    }

    @Test fun `for good captures the first arrivals give the same clock offset as the cross-correlation`() {
        val rnd = Random(9)
        var worst = 0.0
        for (ppm in listOf(-100.0, -37.5, 0.0, 12.0, 28.0, 100.0)) {
            val s = simulate(ppm, 2_000 + rnd.nextDouble() * 60_000, gainDb = -63.0, noiseDbfs = -83.0, seed = 21L + ppm.toInt())
            val nr = TimingReference.noiseLevel(s.noise, layout.reference)
            val c = requireNotNull(TimingReference.measureClock(s.capture, layout, requireNotNull(detect(s)), nr))
            val d = abs(c.firstArrivalSpacing!! - c.spacing)
            worst = maxOf(worst, d)
            assertTrue(d < TimingReference.SPACING_AGREE_SAMPLES / 2, "$ppm ppm: spacings differ by $d samples")
        }
        println("good captures: worst disagreement between the two spacings ${"%.2f".format(worst)} samples (limit ${TimingReference.SPACING_AGREE_SAMPLES})")
    }
}
