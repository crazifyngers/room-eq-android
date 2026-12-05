package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

/** v0.2.7 speed-ups of the per-sweep analysis must not change what it computes. */
class AnalysisSpeedTest {
    private val fs = 48_000
    private val sweep = Stimulus.logSweep(fs)
    private val grid = LogGrid.forSampleRate(fs)

    private fun recording(seed: Long): DoubleArray {
        val n = gaussianNoise((3.4 * fs).toInt() + sweep.signal.size + (1.5 * fs).toInt(), 1e-5, seed)
        val mic = listOf(Biquad(0.9, 0.1, 0.0, -0.2, 0.05))
        var y = sweep.signal.copyOf(); for (b in mic) y = b.process(y)
        for (i in y.indices) n[(3.4 * fs).toInt() + i] += 0.3 * y[i]
        return n
    }

    @Test fun `magnitudeDbFast matches the exact version within 0_01 dB on a whole sweep`() {
        val rec = recording(11)
        val ir = Deconvolve.deconvolve(rec, sweep).fundamental(sweep, WindowSettings())
        val exact = Deconvolve.magnitudeDb(ir, grid); val fast = Deconvolve.magnitudeDbFast(ir, grid)
        val worst = exact.indices.maxOf { abs(exact[it] - fast[it]) }
        println("magnitudeDbFast vs magnitudeDb: worst %.2e dB over %d points".format(worst, grid.size))
        assertTrue(worst < 0.01, "worst $worst dB")
    }

    @Test fun `analyse returns the response the exact magnitude gives, to 0_01 dB, and the pre-roll's smoothed noise floor`() {
        val rec = recording(12); val pre = rec.copyOfRange(0, (3.0 * fs).toInt())
        val a = Deconvolve.analyse(rec, sweep, pre, null)
        val ir = Deconvolve.deconvolveWithHarmonics(rec, sweep).first.fundamental(sweep, WindowSettings())
        val exact = Deconvolve.magnitudeDb(ir, grid)
        assertTrue(exact.indices.all { abs(exact[it] - a.result.response.levelDb[it]) < 0.01 })
        val nf = a.noiseSmoothedDb!!
        val snr = a.result.response.snrDb!!
        val sm = VariableSmoothing.fixedOctave(grid, a.result.response.levelDb, 6.0)
        // snr = smoothed signal - smoothed noise: the exposed noise floor is exactly what it was computed from
        for (i in grid.indices) assertEquals(sm[i] - nf[i], snr[i], 1e-9)
    }

    @Test fun `the cached inverse-filter transform gives the same convolution bit for bit, again and on another thread`() {
        val rec = recording(13)
        val c0 = Fft.convolve(rec, sweep.inverse); val h0 = Fft.convolve(rec, sweep.harmonicInverse)
        val (c1, h1) = Fft.convolveTwo(rec, sweep.inverse, sweep.harmonicInverse)
        val (c2, h2) = Fft.convolveTwo(rec, sweep.inverse, sweep.harmonicInverse)   // second call: cached transform, reused scratch
        assertArrayEquals(c1, c2, 0.0); assertArrayEquals(h1, h2, 0.0)
        for (i in c0.indices step 997) { assertEquals(c0[i], c1[i], 1e-9); assertEquals(h0[i], h1[i], 1e-9) }
        var other: Pair<DoubleArray, DoubleArray>? = null
        Thread { other = Fft.convolveTwo(rec, sweep.inverse, sweep.harmonicInverse); Fft.releaseScratch() }.also { it.start(); it.join() }
        assertArrayEquals(c1, other!!.first, 0.0)
    }
}
