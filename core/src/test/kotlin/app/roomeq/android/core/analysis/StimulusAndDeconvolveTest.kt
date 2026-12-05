package app.roomeq.android.core.analysis

import app.roomeq.android.core.io.WavFormat
import app.roomeq.android.core.io.WavIo
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

class StimulusAndDeconvolveTest {
    private val fs = 48000
    private val sweep = Stimulus.logSweep(fs)
    private val grid = LogGrid.forSampleRate(fs)

    @Test fun sweepShape() {
        assertEquals(fs * 5 + fs / 2 + fs, sweep.signal.size)
        assertEquals(10.0, sweep.fStartHz); assertEquals(24000.0, sweep.fEndHz)
        val pk = sweep.signal.maxOf { abs(it) }
        assertEquals(-12.0, 20 * log10(pk), 0.05)
        assertTrue(sweep.signal.take(sweep.preSamples).all { it == 0.0 })
    }

    @Test fun pinkIsPeriodicWithLowCrest() {
        val t0 = System.nanoTime()
        val p = Stimulus.periodicPink(fs)
        val sec = (System.nanoTime() - t0) / 1e9
        val crest = Stimulus.crestFactorDb(p)
        println("PN synth ${"%.1f".format(sec)} s, crest factor ${"%.2f".format(crest)} dB, peak ${"%.2f".format(20 * log10(p.maxOf { abs(it) }))} dBFS")
        assertTrue(crest in 1.8..3.0, "crest $crest")
        assertEquals(-12.0, 20 * log10(p.maxOf { abs(it) }), 0.05)
        val tiled = Stimulus.tilePeriodic(p, fs, 3.0, fadeSec = 0.0)
        for (i in p.size until tiled.size) assertEquals(p[i % p.size], tiled[i], 0.0)
        // spectrum: exactly 1/sqrt(k) in band, nothing below 10 Hz
        val re = p.copyOf(); val im = DoubleArray(p.size)
        Fft.of(p.size).forward(re, im)
        fun mag(k: Int) = sqrt(re[k] * re[k] + im[k] * im[k])
        val hz = fs.toDouble() / p.size
        assertTrue(mag((5 / hz).toInt()) < 1e-9 * mag(1000))
        val k1 = (100 / hz).toInt(); val k2 = (1600 / hz).toInt() // 4 octaves
        assertEquals(10 * log10(k2.toDouble() / k1), 20 * log10(mag(k1) / mag(k2)), 0.01) // power -3 dB/oct => |X| ~ 1/sqrt(k)
    }

    @Test fun wavRoundTrip() {
        val x = DoubleArray(1000) { 0.25 * kotlin.math.sin(it * 0.1) }
        for (f in WavFormat.values()) {
            val w = WavIo.decode(WavIo.encode(x, 48000, f))
            assertEquals(48000, w.sampleRate); assertEquals(1000, w.frames)
            val tol = when (f) { WavFormat.PCM16 -> 1e-4; WavFormat.PCM24 -> 1e-6; else -> 1e-7 }
            for (i in x.indices) assertEquals(x[i], w.channels[0][i], tol)
        }
    }

    private val room = TestRoom(
        listOf(Biquad.peaking(48000.0, 60.0, 4.0, 9.0), Biquad.peaking(48000.0, 200.0, 2.0, -7.0), Biquad.lowShelf(48000.0, 120.0, 4.0),
            Biquad.peaking(48000.0, 1500.0, 1.5, 4.0), Biquad.peaking(48000.0, 3000.0, 2.0, -8.0), Biquad.peaking(48000.0, 9000.0, 1.0, 5.0)),
        delaySamples = 523, gain = 0.3,
    )

    @Test fun deconvolutionRecoversMagnitude() {
        val rec = room.play(sweep.signal)
        val r = Deconvolve.measure(rec, sweep, grid = grid)
        val err = maxAbsError(grid, r.response.levelDb, 25.0, 18000.0) { room.magDb(it, 48000.0) }
        val err2 = maxAbsError(grid, r.response.levelDb, 100.0, 10000.0) { room.magDb(it, 48000.0) }
        println("deconvolve max |error| 25 Hz-18 kHz = ${"%.3f".format(err)} dB; 100 Hz-10 kHz = ${"%.3f".format(err2)} dB; delay=${r.directDelaySamples}")
        val w = grid.indices.filter { grid[it] in 25.0..18000.0 }.maxBy { abs(r.response.levelDb[it] - room.magDb(grid[it], 48000.0)) }
        println("  worst at ${grid[w]} Hz")
        for (f in listOf(12.0, 16.0, 20.0, 25.0, 30.0)) { val i = grid.indices.minBy { abs(grid[it] - f) }; println("  f=%.1f meas=%.2f true=%.2f".format(grid[i], r.response.levelDb[i], room.magDb(grid[i], 48000.0))) }
        assertTrue(err < 0.5, "error $err dB")
        assertEquals((sweep.preSamples + 523).toDouble(), r.directDelaySamples.toDouble(), 40.0) // peak of a biquad IR is within a few samples of the delay
    }

    @Test fun harmonicDistortionIsRejected() {
        val rec = room.play(sweep.signal).map { it + 0.4 * it * it + 0.2 * it * it * it }.toDoubleArray()
        val r = Deconvolve.measure(rec, sweep, grid = grid)
        val err = maxAbsError(grid, r.response.levelDb, 30.0, 8000.0) { room.magDb(it, 48000.0) }
        println("with 2nd+3rd harmonic distortion: max |error| 30 Hz-8 kHz = ${"%.3f".format(err)} dB")
        assertTrue(err < 0.5, "error $err dB")
    }

    @Test fun snrFollowsNoiseLevel() {
        val clean = room.play(sweep.signal)
        fun snrMid(sigma: Double): Double {
            val rec = DoubleArray(clean.size) { clean[it] } .let { c -> val n = gaussianNoise(c.size, sigma, 1); DoubleArray(c.size) { c[it] + n[it] } }
            val pre = gaussianNoise(fs, sigma, 2)
            val r = Deconvolve.measure(rec, sweep, preRoll = pre, grid = grid)
            val s = r.response.snrDb!!
            return grid.indices.filter { grid[it] in 500.0..2000.0 }.map { s[it] }.average()
        }
        val a = snrMid(1e-3); val b = snrMid(1e-4)
        println("SNR @500-2k: sigma 1e-3 -> ${"%.1f".format(a)} dB, 1e-4 -> ${"%.1f".format(b)} dB")
        assertEquals(20.0, b - a, 2.0)
        assertTrue(a > 10 && b > 30)
    }

    @Test fun firstArrivalNotLaterThanPeak() {
        val rec = room.play(sweep.signal)
        val ir = Deconvolve.impulseResponse(rec, sweep, mode = DirectMode.FIRST_ARRIVAL)
        val ir2 = Deconvolve.impulseResponse(rec, sweep, mode = DirectMode.PEAK)
        assertTrue(ir.delaySamples <= ir2.delaySamples)
    }
}
