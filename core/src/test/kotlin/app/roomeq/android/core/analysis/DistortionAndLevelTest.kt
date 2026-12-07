package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** v0.2.5: harmonic distortion (Farina), the -6 dB compression check, 3 s noise pre-roll, MLP re-measure over the fit range. */
class DistortionAndLevelTest {
    private val fs = 48000
    private val sweep = Stimulus.logSweep(fs)
    private val grid = LogGrid.forSampleRate(fs)

    /**
     * A recording of [sweep] plus exact harmonics: harmonic k of the sweep's phase θ(t) with amplitude c_k x the sweep's own
     * envelope (what Chebyshev terms of a memoryless non-linearity give: 2u^2 -> -cos 2θ, 4u^3-3u -> -sin 3θ), band-limited below
     * 0.45 fs as a real ADC's anti-alias filter would (a digital non-linearity would alias them back in), then [mic] filters, [gain],
     * [delay] samples, [preSec] of noise before and 1.5 s after.
     */
    private fun record(
        c2: Double, c3: Double, noise: Double = 1e-5, seed: Long = 7, gain: Double = 0.5, delay: Int = 300,
        mic: List<Biquad> = emptyList(), preSec: Double = 3.0,
    ): Pair<DoubleArray, DoubleArray> {
        val l = sweep.sweepSeconds / kotlin.math.ln(sweep.fEndHz / sweep.fStartHz)
        var y = DoubleArray(sweep.signal.size) { i ->
            val x = sweep.signal[i]
            val j = i - sweep.preSamples
            if (j < 0 || j >= sweep.sweepSamples) return@DoubleArray x
            val t = j.toDouble() / fs
            val th = 2 * Math.PI * sweep.fStartHz * l * (kotlin.math.exp(t / l) - 1)
            val s = kotlin.math.sin(th)
            val env = if (abs(s) > 1e-3) x / (sweep.peak * s) else 1.0 // fades
            val f = sweep.fStartHz * kotlin.math.exp(t / l)
            fun band(k: Int): Double { val r = k * f / fs; return if (r < 0.40) 1.0 else if (r > 0.45) 0.0 else 0.5 * (1 + kotlin.math.cos(Math.PI * (r - 0.40) / 0.05)) }
            x + sweep.peak * env.coerceIn(0.0, 1.0) * (c2 * band(2) * -kotlin.math.cos(2 * th) + c3 * band(3) * -kotlin.math.sin(3 * th))
        }
        for (b in mic) y = b.process(y)
        val pre = (preSec * fs).toInt()
        val n = gaussianNoise(pre + delay + y.size + (1.5 * fs).toInt(), noise, seed)
        for (i in y.indices) n[pre + delay + i] += gain * y[i]
        return n to n.copyOfRange(0, pre)
    }

    private fun relAt(d: DistortionResult, k: Int, lo: Double, hi: Double): List<Double> {
        val r = d.relativeDb(k)
        return d.freqHz.indices.filter { d.freqHz[it] in lo..hi }.map { r[it] }
    }

    @Test fun knownH2H3AreRecoveredWithinHalfADb() {
        val (rec, pre) = record(c2 = 0.02, c3 = 0.005)
        val a = Deconvolve.analyse(rec.copyOfRange(pre.size, rec.size), sweep, pre)
        val d = a.distortion!!
        val h2 = relAt(d, 2, 50.0, 5000.0); val h3 = relAt(d, 3, 50.0, 5000.0)
        val e2 = 20 * log10(0.02); val e3 = 20 * log10(0.005)
        println("H2 expected %.2f dB: %.2f..%.2f; H3 expected %.2f dB: %.2f..%.2f".format(e2, h2.minOrNull(), h2.maxOrNull(), e3, h3.minOrNull(), h3.maxOrNull()))
        assertTrue(h2.all { it.isFinite() && abs(it - e2) <= 0.5 }, "H2 off: ${h2.maxOf { abs(it - e2) }} dB")
        assertTrue(h3.all { it.isFinite() && abs(it - e3) <= 0.5 }, "H3 off: ${h3.maxOf { abs(it - e3) }} dB")
        // THD = sqrt(2%^2 + 0.5%^2) where H4/H5 are below noise
        val thd = d.thdDb(); val i = d.freqHz.indices.first { d.freqHz[it] >= 500 }
        assertEquals(DistortionResult.db(100 * sqrt(0.02 * 0.02 + 0.005 * 0.005)), thd[i], 0.5)
        // the fundamental itself is still flat (distortion did not leak into the response)
        val f = a.result.response
        val gainDb = 20 * log10(0.5)
        assertTrue(maxAbsError(f.freqHz, f.levelDb, 50.0, 5000.0) { gainDb } < 0.3)
    }

    @Test fun harmonicsUnderTheNoiseAreBelowNoise() {
        // H2 at -100 dB re fundamental with the room noise far higher: never reported, always "below noise"
        val (rec, pre) = record(c2 = 1e-5, c3 = 0.0, noise = 1e-4)
        val d = Deconvolve.analyse(rec.copyOfRange(pre.size, rec.size), sweep, pre).distortion!!
        val idx = d.freqHz.indices.filter { d.freqHz[it] in 30.0..5000.0 }
        val st = idx.map { d.status(2, it) }
        assertTrue(st.all { it == HarmonicStatus.BELOW_NOISE }, "statuses: ${st.groupingBy { it }.eachCount()}")
        assertTrue(idx.all { !d.relativeDb(2)[it].isFinite() })
        // H4/H5 were not added to the first test signal: below noise everywhere
        val (rec2, pre2) = record(c2 = 0.02, c3 = 0.005)
        val d2 = Deconvolve.analyse(rec2.copyOfRange(pre2.size, rec2.size), sweep, pre2).distortion!!
        val ok5 = idx.count { d2.status(5, it) == HarmonicStatus.OK }

        assertEquals(0, ok5, "H5 reported at $ok5 of ${idx.size} points")
    }

    @Test fun calibrationIsAppliedAtTheHarmonicFrequencyAndLimitsTheRange() {
        // the "mic" lifts 2-8 kHz by 6 dB; its calibration file says so (and stops at 5 kHz): H2 at f is read at 2f
        val shelf = Biquad.peaking(fs.toDouble(), 4000.0, 1.0, 6.0)
        val (rec, pre) = record(c2 = 0.02, c3 = 0.0, mic = listOf(shelf))
        val cf = LogGrid.make(10.0, 5000.0, 24)
        val cal = MicCal(cf, DoubleArray(cf.size) { shelf.magDb(cf[it], fs.toDouble()) })
        val d = Deconvolve.analyse(rec.copyOfRange(pre.size, rec.size), sweep, pre, cal).distortion!!
        val h2 = relAt(d, 2, 400.0, 2400.0)
        val e2 = 20 * log10(0.02)
        assertTrue(h2.all { it.isFinite() && abs(it - e2) <= 0.5 }, "H2 with cal off by ${h2.maxOf { abs(it - e2) }}")
        // 2f above the 5 kHz cal range: not reported
        val out = d.freqHz.indices.filter { d.freqHz[it] > 2600.0 && d.freqHz[it] < 10000.0 }
        assertTrue(out.all { d.status(2, it) == HarmonicStatus.OUT_OF_RANGE })
        // 3f above Nyquist without cal: out of range too
        val noCal = Deconvolve.analyse(rec.copyOfRange(pre.size, rec.size), sweep, pre).distortion!!
        assertTrue(noCal.freqHz.indices.filter { noCal.freqHz[it] * 3 >= fs / 2.0 }.all { noCal.status(3, it) == HarmonicStatus.OUT_OF_RANGE })
    }

    @Test fun distortionWarningsNeedANoticeablePartOfTheRange() {
        val n = grid.size
        val fund = DoubleArray(n)
        fun withH2(pctFn: (Double) -> Double) = DistortionResult(
            grid, fund, listOf(DoubleArray(n) { DistortionResult.db(pctFn(grid[it])) }, DoubleArray(n) { -200.0 }),
            listOf(DoubleArray(n) { -150.0 }, DoubleArray(n) { -250.0 }),
        )
        val lim = DistortionLimits()
        // 12 % over 25-45 Hz (> 1/3 octave; over the 10 % bass line): warning; 1 % elsewhere
        val w = Distortion.warnings(withH2 { if (it in 25.0..45.0) 12.0 else 1.0 }, lim, 20.0, 20000.0)
        assertEquals(1, w.size); assertEquals(2, w[0].k); assertTrue(w[0].fromHz < 26 && w[0].toHz > 44)
        // 5 % over only 1/6 octave: silent
        assertTrue(Distortion.warnings(withH2 { if (it in 30.0..33.0) 5.0 else 1.0 }, lim, 20.0, 20000.0).isEmpty())
        // a higher limit as a setting: silent
        assertTrue(Distortion.warnings(withH2 { if (it in 250.0..450.0) 5.0 else 1.0 }, DistortionLimits(h2Pct = 6.0), 20.0, 20000.0).isEmpty())
        // headroom: 1 % H2 against 3 % = 9.5 dB
        val h = Distortion.headroomDb(withH2 { 1.0 }, lim, 20.0, 20000.0)!!
        assertEquals(20 * log10(3.0), h.first, 0.01); assertEquals(2, h.second)
    }

    /** One sweep of [sweep] at [level] through a "speaker" whose bass is [shelfDb] lower, measured with a 3 s pre-roll. */
    private fun measured(level: Double, shelfDb: Double, seed: Long): FrequencyResponse {
        val fil = if (shelfDb != 0.0) listOf(Biquad.lowShelf(fs.toDouble(), 100.0, shelfDb)) else emptyList()
        val room = TestRoom(listOf(Biquad.peaking(fs.toDouble(), 60.0, 4.0, 6.0)) + fil, 200, 0.3 * level)
        val y = room.play(sweep.signal + DoubleArray(fs))
        val pre = 3 * fs
        val rec = gaussianNoise(pre + y.size, 3e-5, seed)
        for (i in y.indices) rec[pre + i] += y[i]
        return Deconvolve.measure(rec.copyOfRange(pre, rec.size), sweep, rec.copyOfRange(0, pre)).response
    }

    @Test fun compressionCheckFiresOnALevelDependentShelfAndNotOnALinearSystem() {
        val q = 10.0.pow(-6.0 / 20)
        val full = measured(1.0, 0.0, 1)
        // linear: the quiet sweep is the same system 6 dB down
        val linear = CompressionCheck.compare(full, measured(q, 0.0, 2), 20.0, 20000.0)
        println("linear: max %.2f dB at %.0f Hz over %d points".format(linear.maxAbsDb, linear.atHz, linear.compared))
        assertFalse(linear.fired); assertTrue(linear.compared > 300)
        // compressing: at full level the bass is held back by 1 dB (the quiet sweep is not)
        val compressedFull = measured(1.0, -1.0, 3)
        val c = CompressionCheck.compare(compressedFull, measured(q, 0.0, 4), 20.0, 20000.0)
        println("compressing: max %.2f dB at %.0f Hz".format(c.maxAbsDb, c.atHz))
        assertTrue(c.fired); assertTrue(c.atHz < 150.0); assertEquals(1.0, c.maxAbsDb, 0.25)
    }

    @Test fun threeSecondPreRollGivesTheSameNoiseFloorWithLowerVariance() {
        val g = LogGrid.make(40.0, 12000.0, 12)
        val trials = 16
        fun floors(sec: Double, seed0: Long) = (0 until trials).map { t ->
            val nf = Deconvolve.noiseFloorDb(gaussianNoise((sec * fs).toInt(), 1e-3, seed0 + t), sweep, g)
            VariableSmoothing.fixedOctave(g, nf, 6.0)
        }
        val one = floors(1.0, 100); val three = floors(3.0, 200)
        fun meanOf(l: List<DoubleArray>) = DoubleArray(g.size) { k -> l.sumOf { it[k] } / l.size }
        // both are power estimates: compare their expected power (a dB mean is biased low by the spread itself)
        fun powerMeanOf(l: List<DoubleArray>) = Deconvolve.powerMeanDb(l)
        fun stdOf(l: List<DoubleArray>): Double {
            val m = meanOf(l)
            return g.indices.map { k -> sqrt(l.sumOf { (it[k] - m[k]) * (it[k] - m[k]) } / (l.size - 1)) }.average()
        }
        val m1 = powerMeanOf(one); val m3 = powerMeanOf(three)
        val bias = g.indices.map { m3[it] - m1[it] }.average()
        val s1 = stdOf(one); val s3 = stdOf(three)
        println("noise floor 3 s - 1 s: mean %.2f dB; std per band 1 s %.2f dB, 3 s %.2f dB".format(bias, s1, s3))
        assertTrue(abs(bias) < 0.5, "mean differs by $bias dB")
        assertTrue(s3 < s1 * 0.85, "3 s std $s3 not below 1 s std $s1")
    }

    @Test fun mlpRemeasureCheckCoversTheBass() {
        fun resp(snrFn: (Double) -> Double) = FrequencyResponse(grid, DoubleArray(grid.size), DoubleArray(grid.size) { snrFn(grid[it]) })
        val mlp = PositionInput("m", resp { if (it < 60.0) 5.0 else 40.0 }, true)
        val others = listOf(PositionInput("a", resp { 40.0 }), PositionInput("b", resp { 40.0 }))
        val r = CombinePositions.combine(listOf(mlp) + others)
        assertTrue(r.remeasureMlp, "bass-only low SNR must ask for a re-measure")
        assertTrue(r.remeasureReasons.any { "fit range" in it })
        // the v0.2.4 scope (100 Hz-5 kHz) missed it
        assertFalse(CombinePositions.combine(listOf(mlp) + others, snrScopeHz = 100.0..5000.0).remeasureMlp)
        // combined SNR: the MLP (weight 2) is used below 60 Hz with 5 dB, the others are fine there (40 dB)
        val c = r.snrDb!!
        val i = grid.indices.first { grid[it] >= 30.0 }
        assertTrue(c[i] in 5.0..12.0, "combined SNR at 30 Hz ${c[i]}")
        assertEquals(40.0, c[grid.indices.first { grid[it] >= 1000.0 }], 0.01)
    }

    @Test fun fastMagnitudeEqualsTheExactOne() {
        val (rec, _) = record(c2 = 0.02, c3 = 0.005, noise = 1e-4)
        val ir = Deconvolve.impulseResponse(rec.copyOfRange(3 * fs, rec.size), sweep)
        val t0 = System.nanoTime(); val a = Deconvolve.magnitudeDb(ir, grid); val t1 = System.nanoTime()
        val b = Deconvolve.magnitudeDbFast(ir, grid); val t2 = System.nanoTime()
        println("magnitude exact %.0f ms, fast %.0f ms".format((t1 - t0) / 1e6, (t2 - t1) / 1e6))
        assertTrue(grid.indices.all { abs(a[it] - b[it]) < 1e-6 }, "max diff ${grid.indices.maxOf { abs(a[it] - b[it]) }} dB")
        val t3 = System.nanoTime()
        Deconvolve.analyse(rec.copyOfRange(3 * fs, rec.size), sweep, rec.copyOfRange(0, 3 * fs))
        println("one sweep with distortion and a 3 s noise floor: %.0f ms".format((System.nanoTime() - t3) / 1e6))
    }

    @Test fun lowSnrRunsAreReportedPerFrequency() {
        val snr = DoubleArray(grid.size) { if (grid[it] in 25.0..45.0) 14.0 else if (grid[it] in 300.0..302.0) 12.0 else 35.0 }
        val runs = SnrCheck.lowRuns(grid, snr, 20.0, 20000.0)
        assertEquals(1, runs.size)
        assertTrue(Regex("25\\.\\d to 4[45]\\.\\d\u00A0Hz").matches(SnrCheck.span(runs[0].fromHz, runs[0].toHz)), SnrCheck.span(runs[0].fromHz, runs[0].toHz))
        assertEquals(14.0, runs[0].minDb)
    }
}
