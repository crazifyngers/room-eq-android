package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

class MovingMicTest {
    private val fs = 48000
    private val period by lazy { Stimulus.periodicPink(fs) }
    private val filters = listOf(
        Biquad.peaking(48000.0, 80.0, 2.0, 6.0), Biquad.peaking(48000.0, 250.0, 2.0, -6.0), Biquad.lowShelf(48000.0, 150.0, 3.0),
        Biquad.peaking(48000.0, 2000.0, 1.5, 4.0), Biquad.peaking(48000.0, 6000.0, 1.0, -5.0),
    )
    private fun trueDb(f: Double) = filters.sumOf { it.magDb(f, 48000.0) }

    /** Resample x at positions n*(1+eps) with a Kaiser-windowed sinc (32 taps/side), as a mic running on a slightly different clock. */
    private fun resample(x: DoubleArray, eps: Double, outLen: Int): DoubleArray {
        val half = 32; val beta = 9.0
        fun i0(v: Double): Double { var s = 1.0; var t = 1.0; for (k in 1..30) { t *= (v / (2 * k)) * (v / (2 * k)); s += t }; return s }
        val norm = i0(beta)
        return DoubleArray(outLen) { n ->
            val pos = n * (1.0 + eps)
            val c = floor(pos).toInt(); var s = 0.0
            for (j in (c - half + 1)..(c + half)) {
                if (j < 0 || j >= x.size) continue
                val d = pos - j
                val sinc = if (abs(d) < 1e-12) 1.0 else sin(PI * d) / (PI * d)
                val r = d / half
                val w = if (abs(r) >= 1) 0.0 else i0(beta * sqrt(1 - r * r)) / norm
                s += x[j] * sinc * w
            }
            s
        }
    }

    private fun run(eps: Double, seconds: Double): Pair<MovingMicAccumulator, Double> {
        val total = (seconds * fs).toInt()
        val src = Stimulus.tilePeriodic(period, fs, seconds + 1.0, fadeSec = 0.0)
        var y = src; for (f in filters) y = f.process(y)
        val mic = if (eps == 0.0) y.copyOf(total) else resample(y, eps, total)
        val acc = MovingMicAccumulator(period, fs)
        // feed in odd-sized chunks like an audio callback
        var i = 0; while (i < mic.size) { val n = minOf(1000 + (i % 777), mic.size - i); acc.feed(mic, i, n); i += n }
        val r = acc.response()!!
        // compare on the 1/6-octave smoothed curves, 20 Hz - 10 kHz
        val g = r.freqHz
        val meas = VariableSmoothing.fixedOctave(g, r.levelDb, 6.0)
        val truth = VariableSmoothing.fixedOctave(g, DoubleArray(g.size) { trueDb(g[it]) }, 6.0)
        var worst = 0.0; var at = 0.0
        for (k in g.indices) if (g[k] in 20.0..10000.0) { val e = abs(meas[k] - truth[k]); if (e > worst) { worst = e; at = g[k] } }
        println("MMM eps=${eps * 1e6} ppm, ${"%.0f".format(seconds)} s, frames=${acc.framesIntegrated}, integrated=${"%.1f".format(acc.secondsIntegrated)} s: worst 1/6-oct error ${"%.3f".format(worst)} dB at ${"%.0f".format(at)} Hz")
        return acc to worst
    }

    @Test fun periodicSignalNoDrift() {
        val (acc, worst) = run(0.0, 20.0)
        assertTrue(worst < 0.5, "worst $worst")
        assertEquals(0, acc.clipCount); assertTrue(acc.framesIntegrated > 50)
    }

    @Test fun clockDrift20ppmWithin05dB() {
        val (acc, worst) = run(20e-6, 20.0)
        assertTrue(worst < 0.5, "worst $worst")
        assertTrue(acc.secondsIntegrated > 10)
    }

    @Test fun dropsFirstThreePeriodsAndAppliesCalAfter() {
        val acc = MovingMicAccumulator(period, fs)
        assertNull(acc.response())
        val x = Stimulus.tilePeriodic(period, fs, 3.0 * period.size / fs, fadeSec = 0.0)
        acc.feed(x) // exactly 3 periods: all dropped
        assertEquals(0, acc.framesIntegrated)
        val more = Stimulus.tilePeriodic(period, fs, 6.0, fadeSec = 0.0)
        acc.feed(more)
        assertTrue(acc.framesIntegrated >= 1)
        val flat = acc.response()!!
        assertEquals(0.0, flat.levelDb[flat.freqHz.indices.minBy { abs(flat.freqHz[it] - 1000) }], 0.3)
        val cal = MicCal.parse("10 2\n30000 2\n")
        val calibrated = acc.response(cal)!!
        for (k in flat.freqHz.indices) assertEquals(flat.levelDb[k] - 2.0, calibrated.levelDb[k], 1e-9)
    }

    @Test fun clipCountAndWindow() {
        val acc = MovingMicAccumulator(period, fs)
        acc.feed(doubleArrayOf(1.0, -1.0, 0.5))
        assertEquals(2, acc.clipCount); assertEquals(1.0, acc.peakAbs)
        val w = MovingMicAccumulator.blackmanHarris7(1024)
        assertEquals(0.0, w[0], 1e-7); assertEquals(1.0, w[512], 1e-9)
        assertEquals(8192, acc.hop)
    }
}
