package app.roomeq.android.engine

import app.roomeq.android.core.analysis.Deconvolve
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.Stimulus
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.fit.Biquad
import org.junit.jupiter.api.Test
import java.util.Random
import kotlin.math.pow

/**
 * Timing of the per-sweep analysis on the host ("before" numbers are from the code path kept below as
 * [legacy]). Prints one line per stage; asserts nothing about time. Run: `./gradlew :engine:test --tests '*AnalysisBenchTest*' -i`.
 */
class AnalysisBenchTest {
    private val fs = 48_000
    val sweep = Stimulus.logSweep(fs, 5.0)

    /** The buffer the engine analyses: 5.4 s of room noise, then the room-filtered sweep, 1.5 s tail, as float32 like the mic. */
    fun capture(seed: Long = 3, preSec: Double = 5.4): Pair<DoubleArray, DoubleArray> {
        var x = sweep.signal.copyOf()
        for (b in listOf(
            Band(BandType.PEAK, 48.0, 9.0, 4.0), Band(BandType.PEAK, 115.0, 6.0, 3.0), Band(BandType.PEAK, 230.0, -5.0, 2.0),
            Band(BandType.HIGH_SHELF, 8000.0, 2.0, 0.7071), Band(BandType.LOW_PASS, 19000.0, 0.0, 0.7071),
        )) x = filter(x, b)
        val rnd = Random(seed)
        val noise = 10.0.pow(-72.0 / 20)
        val pre = (preSec * fs).toInt()
        val n = DoubleArray(pre + x.size + (1.5 * fs).toInt()) { rnd.nextGaussian() * noise }
        val g = 10.0.pow(-25.0 / 20)
        for (i in x.indices) n[pre + i] += x[i] * g
        val rec = DoubleArray(n.size) { n[it].toFloat().toDouble() }
        return rec to rec.copyOfRange(0, (3.0 * fs).toInt())
    }

    private fun filter(x: DoubleArray, b: Band): DoubleArray {
        val c = Biquad.coefficients(b, fs.toDouble())
        val b0 = c.b0 / c.a0; val b1 = c.b1 / c.a0; val b2 = c.b2 / c.a0; val a1 = c.a1 / c.a0; val a2 = c.a2 / c.a0
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        return DoubleArray(x.size) { i ->
            val y = b0 * x[i] + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x[i]; y2 = y1; y1 = y; y
        }
    }

    @Test fun `time the analysis of one sweep`() {
        val (rec, pre) = capture()
        val t = ArrayList<Long>()
        repeat(4) { val t0 = System.nanoTime(); Deconvolve.analyse(rec, sweep, pre, null); t += (System.nanoTime() - t0) / 1_000_000 }
        // the legacy path below ([legacy]) on this machine and this capture: [2912, 2957, 3422, 3349] ms (analyse + the second noise-floor deconvolution of silence())
        println("BENCH v0.2.7 analyse per sweep ms (run 1 cold): $t")
        val grid = LogGrid.forSampleRate(fs)
        fun ms(label: String, f: () -> Unit) { val t0 = System.nanoTime(); f(); println("BENCH   $label: ${(System.nanoTime() - t0) / 1_000_000} ms") }
        lateinit var dd: Pair<Deconvolve.Deconvolved, Deconvolve.Deconvolved>
        ms("deconvolveWithHarmonics (recording; cached inverse spectrum)") { dd = Deconvolve.deconvolveWithHarmonics(rec, sweep) }
        val ir = dd.first.fundamental(sweep, app.roomeq.android.core.analysis.WindowSettings())
        ms("magnitudeDb exact (fundamental; v0.2.6 used this)") { Deconvolve.magnitudeDb(ir, grid) }
        ms("magnitudeDbFast (fundamental; v0.2.7)") { Deconvolve.magnitudeDbFast(ir, grid) }
        lateinit var nd: Pair<Deconvolve.Deconvolved, Deconvolve.Deconvolved>
        ms("noiseDeconvolvedWithHarmonics (3 s pre-roll)") { nd = Deconvolve.noiseDeconvolvedWithHarmonics(pre, sweep) }
        ms("noiseFloorDb windows (3 s)") { Deconvolve.noiseFloorDb(nd.first, pre.size, sweep, grid) }
        ms("second noise-floor deconvolution of the whole silence (v0.2.6 silence(); gone in v0.2.7)") { Deconvolve.noiseFloorDb(rec.copyOfRange(0, (5.3 * fs).toInt()), sweep, grid) }
    }
}
