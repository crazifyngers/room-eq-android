package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** v0.3.1: rate conversion between a mic rate and a speaker rate keeps tones at their level and frequency, also when fed in pieces. */
class RateConverterTest {
    private fun tone(f: Double, rate: Int, n: Int) = DoubleArray(n) { sin(2 * PI * f * it / rate) * 0.5 }

    /** Level (dB) of [f] in [x] at [rate] by projection on sin/cos over the middle, away from the edges. */
    private fun levelDb(x: DoubleArray, f: Double, rate: Int): Double {
        val a = x.size / 4; val b = 3 * x.size / 4
        var s = 0.0; var c = 0.0
        for (i in a until b) { s += x[i] * sin(2 * PI * f * i / rate); c += x[i] * kotlin.math.cos(2 * PI * f * i / rate) }
        val amp = 2 * sqrt(s * s + c * c) / (b - a)
        return 20 * log10(amp / 0.5)
    }

    @Test fun `48 to 44_1 and 44_1 to 48 and 48 to 96 keep tones from 20 Hz to 20 kHz within 0_01 dB`() {
        for ((inR, outR) in listOf(48_000 to 44_100, 44_100 to 48_000, 48_000 to 96_000, 96_000 to 48_000)) {
            val conv = RateConverter(inR, outR)
            for (f in listOf(20.0, 1_000.0, 10_000.0, 18_000.0, 20_000.0)) {
                val y = conv.convert(tone(f, inR, inR))   // 1 s
                val d = levelDb(y, f, outR)
                assertTrue(abs(d) < 0.01, "$inR -> $outR at $f Hz: $d dB")
            }
        }
    }

    @Test fun `the output has the right length and frequency`() {
        val conv = RateConverter(48_000, 44_100)
        val y = conv.convert(tone(1_000.0, 48_000, 48_000))
        assertTrue(abs(y.size - 44_100) <= 1, "${y.size}")
        // a wrong frequency would project to nearly nothing
        assertTrue(levelDb(y, 1_000.0, 44_100) > -0.01)
        assertTrue(levelDb(y, 1_088.4, 44_100) < -30)
    }

    @Test fun `fed in pieces it gives exactly what it gives in one go`() {
        val x = DoubleArray(30_000) { i -> sin(i * 0.013) * 0.3 + sin(i * 0.9) * 0.1 }
        val conv = RateConverter(48_000, 44_100)
        val whole = conv.convert(x)
        val st = conv.Stream()
        val parts = ArrayList<Double>()
        var i = 0
        val sizes = intArrayOf(1, 7, 480, 4_800, 333, 10_000)
        var k = 0
        while (i < x.size) { val n = minOf(sizes[k++ % sizes.size], x.size - i); parts.addAll(st.feed(x, i, n).toList()); i += n }
        val got = parts.toDoubleArray()
        // the stream holds back the last HALF input samples' outputs (their taps are not all in yet)
        assertTrue(got.size <= whole.size && got.size >= whole.size - RateConverter.HALF - 2, "${got.size} vs ${whole.size}")
        assertArrayEquals(whole.copyOf(got.size), got, 0.0)
    }
}
