package app.roomeq.android.engine

import app.roomeq.android.core.analysis.Deconvolve
import app.roomeq.android.core.analysis.Resample
import app.roomeq.android.core.analysis.TimingReference
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.fit.Biquad
import app.roomeq.android.engine.serve.StimulusStore
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Random
import kotlin.math.abs
import kotlin.math.pow

/**
 * v0.3.1 speed work: one sweep's whole analysis (timing reference, clock correction, deconvolution, response, SNR, noise floor,
 * harmonics) on a simulated capture, compared with the output of the analysis before the speed changes (main fe7bdb6), written to
 * test resources analysis-golden.txt with ROOMEQ_GOLDEN_WRITE=<dir>. The faster FFT alone is bit-identical (see core FftTest); the
 * 2^19 wrapped deconvolution rounds differently, so this compares every number within [BOUND_DB] and prints the largest difference.
 * ROOMEQ_PERF=1 prints the per-sweep analysis time and the test-sound generator's first run.
 */
class AnalysisGoldenTest {
    private val fs = 48_000

    private fun filter(x: DoubleArray, b: Band): DoubleArray {
        val c = Biquad.coefficients(b, fs.toDouble())
        val b0 = c.b0 / c.a0; val b1 = c.b1 / c.a0; val b2 = c.b2 / c.a0; val a1 = c.a1 / c.a0; val a2 = c.a2 / c.a0
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        return DoubleArray(x.size) { i -> val y = b0 * x[i] + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2; x2 = x1; x1 = x[i]; y2 = y1; y1 = y; y }
    }

    /** A referenced sweep (chirp, sweep, chirp) through a room with modes, reflections and 2nd-order distortion, a 20 ppm slow clock, float32. */
    private class Capture(val rec: DoubleArray, val pre: Int)
    private fun capture(): Capture {
        val ref = StimulusSpec.referenced(fs)
        var x = ref.signal.copyOf()
        for (b in listOf(Band(BandType.PEAK, 48.0, 9.0, 4.0), Band(BandType.PEAK, 115.0, 6.0, 3.0), Band(BandType.PEAK, 230.0, -5.0, 2.0),
            Band(BandType.HIGH_SHELF, 8000.0, 2.0, 0.7071), Band(BandType.LOW_PASS, 19000.0, 0.0, 0.7071))) x = filter(x, b)
        val y = x.copyOf(); for ((d, g) in listOf(240 to 0.3, 700 to 0.2, 1900 to 0.12, 4100 to 0.08)) for (i in d until y.size) y[i] += g * x[i - d]
        val g = 10.0.pow(-25.0 / 20)
        for (i in y.indices) y[i] = y[i] * g + 0.3 * (y[i] * g).pow(2)
        val rnd = Random(3)
        val pre = 3 * fs; val delay = (0.12 * fs).toInt()
        val rec = DoubleArray(pre + delay + y.size + fs / 2) { rnd.nextGaussian() * 10.0.pow(-72.0 / 20) }
        val stretched = Resample.segment(y, 0.0, 1.0 - 20e-6, y.size)
        for (i in y.indices) rec[pre + delay + i] += stretched[i]
        for (i in rec.indices) rec[i] = rec[i].toFloat().toDouble()
        return Capture(rec, pre)
    }

    /** What MeasurementEngine.analyse does with one capture (align at the reference, then Deconvolve.analyse). */
    private fun analyse(c: Capture): Map<String, DoubleArray> {
        val layout = StimulusSpec.referenced(fs)
        val preRoll = c.rec.copyOfRange(0, c.pre)
        val refNoise = TimingReference.noiseLevel(preRoll, layout.reference)
        val hit = TimingReference.detect(c.rec, c.pre, minOf(c.pre + fs + fs / 2, c.rec.size - layout.reference.size), layout.reference, refNoise)!!
        val al = TimingReference.align(c.rec, layout, hit, refNoise)
        val a = Deconvolve.analyse(al.segment, layout.sweep, preRoll, null)
        val out = LinkedHashMap<String, DoubleArray>()
        out["ppm"] = doubleArrayOf(al.clock!!.ppm)
        out["level"] = a.result.response.levelDb
        a.result.response.snrDb?.let { out["snr"] = it }
        a.noiseSmoothedDb?.let { out["noise"] = it }
        a.distortion?.let { d -> for (k in d.harmonics) { out["h$k"] = d.harmonicDb[k - 2]; out["h${k}noise"] = d.noiseDb[k - 2] } }
        return out
    }

    private fun maxDiff(a: DoubleArray, b: DoubleArray): Double {
        if (a.size != b.size) return Double.POSITIVE_INFINITY
        var m = 0.0
        for (i in a.indices) {
            if (a[i].isFinite() && b[i].isFinite()) m = maxOf(m, abs(a[i] - b[i]))
            else if (a[i].toBits() != b[i].toBits() && !(a[i].isNaN() && b[i].isNaN())) return Double.POSITIVE_INFINITY
        }
        return m
    }

    @Test fun `one sweep's analysis matches the analysis before the speed changes`() {
        val now = analyse(capture())
        System.getenv("ROOMEQ_GOLDEN_WRITE")?.let { dir ->
            File(dir).mkdirs()
            File(dir, "analysis-golden.txt").writeText(now.entries.joinToString("\n") { (k, v) -> k + " " + v.joinToString(" ") { it.toString() } })
            return
        }
        val golden = javaClass.getResourceAsStream("/analysis-golden.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() }.associate { l ->
            val p = l.split(' '); p[0] to DoubleArray(p.size - 1) { p[it + 1].toDouble() }
        }
        assertTrue(golden.keys == now.keys, "keys ${golden.keys} vs ${now.keys}")
        val diffs = now.mapValues { (k, v) -> maxDiff(golden.getValue(k), v) }
        println("analysis vs before the speed changes, max |diff| per output (dB; ppm for ppm): " + diffs.entries.joinToString { "${it.key}=%.3e".format(it.value) })
        for ((k, d) in diffs) assertTrue(d <= (if (k == "ppm") 1e-9 else BOUND_DB), "$k differs by $d")
    }

    @Test fun `analysis and generator timing (ROOMEQ_PERF)`() {
        assumeTrue(System.getenv("ROOMEQ_PERF") != null)
        val c = capture()
        analyse(c)
        val t = (1..5).map { val t0 = System.nanoTime(); analyse(c); (System.nanoTime() - t0) / 1_000_000 }
        println("PERF analysis per sweep (align + analyse) cores=${Runtime.getRuntime().availableProcessors()} ms ${t.joinToString()} (median ${t.sorted()[2]})")
        for (rate in listOf(48_000, 44_100)) {
            val g = (1..3).map {
                val dir = Files.createTempDirectory("stim").toFile()
                try { StimulusStore(dir, "perf").ensure(rate).generationSeconds * 1000 } finally { dir.deleteRecursively() }
            }
            println("PERF generator first run at $rate Hz ms ${g.joinToString { "%.0f".format(it) }}")
        }
    }

    companion object { /** The 2^19 wrapped FFT rounds differently from the 2^20 one: measured 1.48e-11 dB worst (H4 level) on this capture, all else <= 1e-11. */
        const val BOUND_DB = 2e-11 }
}
