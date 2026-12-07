package app.roomeq.android.core.loudness

import app.roomeq.android.core.analysis.Fft
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class KWeightingTest {
    private val rate48 = 48_000   // test input: the BS.1770 table is for this rate

    @Test fun reproducesTheBs1770TableAt48k() {
        val s1 = KWeighting.stage1(rate48)
        assertEquals(1.53512485958697, s1.b0, 1e-12)
        assertEquals(-2.69169618940638, s1.b1, 1e-12)
        assertEquals(1.19839281085285, s1.b2, 1e-12)
        assertEquals(-1.69065929318241, s1.a1, 1e-12)
        assertEquals(0.73248077421585, s1.a2, 1e-12)
        val s2 = KWeighting.stage2(rate48)
        assertEquals(1.0, s2.b0, 0.0); assertEquals(-2.0, s2.b1, 0.0); assertEquals(1.0, s2.b2, 0.0)
        assertEquals(-1.99004745483398, s2.a1, 1e-12)
        assertEquals(0.99007225036621, s2.a2, 1e-12)
    }

    @Test fun shapeIsRightAtSeveralRates() {
        for (rate in listOf(44_100, 48_000, 88_200, 96_000)) {
            assertEquals(0.0, KWeighting.responseDb(1000.0, rate), 0.8)           // about +0.7 dB at 1 kHz
            assertEquals(4.0, KWeighting.responseDb(9000.0, rate), 0.35)          // shelf top about +4 dB
            org.junit.jupiter.api.Assertions.assertTrue(KWeighting.responseDb(20.0, rate) < -10.0)
        }
        // the digital shelf must not depend on the rate in the audible band (bilinear warping is small at 1 kHz up to 8 kHz)
        assertEquals(KWeighting.responseDb(2000.0, 96_000), KWeighting.responseDb(2000.0, 48_000), 0.05)
    }

    @Test fun sine997ReadsTheKnownLoudness() {
        for (rate in listOf(44_100, 48_000, 96_000)) {
            val amp = 0.1
            val x = DoubleArray(rate * 3) { amp * sin(2.0 * PI * 997.0 * it / rate) }
            val ms = KWeighting.kWeightedMeanSquare(x, rate)
            val expectedMs = amp * amp / 2.0 * KWeighting.powerResponse(997.0, rate)
            assertEquals(10 * log10(expectedMs), 10 * log10(ms), 0.01)
            assertEquals(-0.691 + 10 * log10(expectedMs), KWeighting.loudnessLkfs(ms), 0.01)
        }
        // BS.1770 calibration anchor: a full-scale 997 Hz sine at 48 kHz measures about -3.01 LKFS
        val rate = rate48
        val x = DoubleArray(rate * 3) { sin(2.0 * PI * 997.0 * it / rate) }
        assertEquals(-3.01, KWeighting.loudnessLkfs(KWeighting.kWeightedMeanSquare(x, rate)), 0.02)
    }

    @Test fun timeDomainAndAnalyticAgreeOnBandLimitedNoise() {
        for (rate in listOf(44_100, 48_000, 96_000)) {
            val n = Fft.nextPow2(rate * 4)
            val rnd = Random(3)
            val re = DoubleArray(n); val im = DoubleArray(n)
            for (k in 1 until n / 2) {
                val f = k.toDouble() * rate / n
                if (f < 30.0 || f > 12_000.0) continue
                val ph = 2 * PI * rnd.nextDouble(); re[k] = kotlin.math.cos(ph); im[k] = sin(ph); re[n - k] = re[k]; im[n - k] = -im[k]
            }
            Fft.of(n).inverse(re, im)
            val x = DoubleArray(n * 3) { re[it % n] }   // periodic: no edge effects but the start-up
            val ms = KWeighting.kWeightedMeanSquare(x, rate, settleSeconds = n.toDouble() / rate)
            // analytic: Parseval on the one period
            val spec = re.copyOf(); val sim = DoubleArray(n); Fft.of(n).forward(spec, sim)
            var acc = 0.0
            for (k in 1 until n / 2) { val f = k.toDouble() * rate / n; acc += 2 * (spec[k] * spec[k] + sim[k] * sim[k]) / n.toDouble() / n * KWeighting.powerResponse(f, rate) }
            assertEquals(10 * log10(acc), 10 * log10(ms), 0.05)
        }
    }
}
