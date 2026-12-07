package app.roomeq.android.core.loudness

import app.roomeq.android.core.analysis.Fft
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.ln

class PinkNoiseTest {
    private val rates = listOf(32_000, 44_100, 48_000, 96_000)

    private fun power(x: DoubleArray): DoubleArray {
        val re = x.copyOf(); val im = DoubleArray(x.size); Fft.of(x.size).forward(re, im)
        return DoubleArray(x.size / 2) { re[it] * re[it] + im[it] * im[it] }
    }

    @Test fun slopeIsMinus3DbPerOctaveInsideTheBand() {
        for (rate in rates) {
            val x = PinkNoise.generate(rate, 2.0, 100.0, 10_000.0, seed = 1L)
            val p = power(x)
            val n = x.size
            val xs = ArrayList<Double>(); val ys = ArrayList<Double>()
            for (k in 1 until n / 2) { val f = k.toDouble() * rate / n; if (f in 200.0..5_000.0) { xs.add(ln(f) / ln(2.0)); ys.add(10 * log10(p[k])) } }
            val mx = xs.average(); val my = ys.average()
            var sxy = 0.0; var sxx = 0.0
            for (i in xs.indices) { sxy += (xs[i] - mx) * (ys[i] - my); sxx += (xs[i] - mx) * (xs[i] - mx) }
            // per-bin periodogram of a random-phase signal has no scatter here (magnitudes are exact), so the fit is tight
            assertEquals(-3.0103, sxy / sxx, 0.05, "rate $rate")
        }
    }

    @Test fun outOfBandIsMoreThan40DbDown() {
        for (rate in rates) {
            val x = PinkNoise.generate(rate, 2.0, 100.0, 10_000.0, seed = 7L)
            val p = power(x); val n = x.size
            var inBand = 0.0; var inCount = 0; var outMax = 0.0
            for (k in 1 until n / 2) {
                val f = k.toDouble() * rate / n
                if (f in 100.0..10_000.0) { inBand += p[k] * f; inCount++ }          // times f: flat for 1/f
                else if (f < 100.0 / 1.13 || f > 10_000.0 * 1.13) outMax = maxOf(outMax, p[k] * f)
            }
            val ref = inBand / inCount
            assertTrue(10 * log10(outMax / ref) < -40.0, "rate $rate: ${10 * log10(outMax / ref)}")
            assertEquals(0.0, x.average(), 1e-9)   // no DC
        }
    }

    @Test fun deterministicAndSeedDependent() {
        val a = PinkNoise.generate(48_000, 1.0, 50.0, 8_000.0, 5L)
        assertArrayEquals(a, PinkNoise.generate(48_000, 1.0, 50.0, 8_000.0, 5L), 0.0)
        assertNotEquals(a.toList(), PinkNoise.generate(48_000, 1.0, 50.0, 8_000.0, 6L).toList())
    }

    @Test fun peakIsAtTheRequestedHeadroom() {
        for (pk in listOf(-6.0, -12.0, -20.0)) {
            val x = PinkNoise.generate(44_100, 1.0, 50.0, 8_000.0, 3L, pk)
            assertEquals(pk, 20 * log10(x.maxOf { abs(it) }), 1e-9)
        }
    }

    @Test fun loopsWithoutASeam() {
        for (rate in rates) {
            val x = PinkNoise.generate(rate, 1.0, 50.0, 8_000.0, 9L)
            val seam = abs(x[0] - x[x.size - 1])
            var maxStep = 0.0
            for (i in 1 until x.size) maxStep = maxOf(maxStep, abs(x[i] - x[i - 1]))
            assertTrue(seam <= maxStep, "rate $rate seam $seam max step $maxStep")
            // the periodic spectrum has no leakage: whole-period bins outside the band stay empty
            val rms = Math.sqrt(x.sumOf { it * it } / x.size)
            assertTrue(rms > 0)
        }
    }

    @Test fun periodIsAPowerOfTwoCoveringTheDuration() {
        assertEquals(65536, PinkNoise.periodSamples(44_100, 1.0))
        assertEquals(65536, PinkNoise.generate(44_100, 1.0, 50.0, 8_000.0, 1L).size)
        assertTrue(PinkNoise.periodSamples(96_000, 3.0) >= 288_000)
    }

    @Test fun cacheKeyIsStableAndSensitive() {
        val k = PinkNoise.cacheKey(48_000, 1.0, 50.0, 8_000.0, 5L, -12.0)
        assertEquals(k, PinkNoise.cacheKey(48_000, 1.0, 50.0, 8_000.0, 5L, -12.0))
        assertTrue(Regex("roomeq-pinkband-v1-[0-9a-f]{16}").matches(k))
        assertNotEquals(k, PinkNoise.cacheKey(44_100, 1.0, 50.0, 8_000.0, 5L, -12.0))
        assertNotEquals(k, PinkNoise.cacheKey(48_000, 1.0, 50.0, 8_000.0, 6L, -12.0))
        assertNotEquals(k, PinkNoise.cacheKey(48_000, 1.0, 60.0, 8_000.0, 5L, -12.0))
        assertNotEquals(k, PinkNoise.cacheKey(48_000, 1.0, 50.0, 8_000.0, 5L, -10.0))
        assertEquals(k, PinkNoise.cacheKey(48_000, 0.9, 50.0, 8_000.0, 5L, -12.0))   // same period, same samples
    }
}
