package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * v0.3.1: the FFT does two radix-2 stages per pass over the data. It must be bit for bit the FFT of v0.3.0 (one stage per pass), whose
 * loop is copied here as the reference, for every size the app uses (2^1 to 2^20), both directions, with signed zeros and
 * non-finite values in the input too.
 */
class FftTest {
    /** The v0.3.0 transform, unchanged. */
    private fun reference(re: DoubleArray, im: DoubleArray, sign: Double) {
        val size = re.size
        val cosTable = DoubleArray(size / 2) { cos(2.0 * PI * it / size) }
        val sinTable = DoubleArray(size / 2) { sin(2.0 * PI * it / size) }
        val bits = Integer.numberOfTrailingZeros(size)
        for (i in 0 until size) {
            val j = if (bits == 0) 0 else Integer.reverse(i) ushr (32 - bits)
            if (j > i) { val tr = re[i]; re[i] = re[j]; re[j] = tr; val ti = im[i]; im[i] = im[j]; im[j] = ti }
        }
        var len = 2
        while (len <= size) {
            val half = len / 2; val step = size / len
            var start = 0
            while (start < size) {
                var t = 0
                for (k in 0 until half) {
                    val wr = cosTable[t]; val wi = sign * sinTable[t]
                    val a = start + k; val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                    t += step
                }
                start += len
            }
            len *= 2
        }
    }

    private fun sameBits(a: DoubleArray, b: DoubleArray) = a.indices.all { a[it].toBits() == b[it].toBits() }

    @Test fun `two stages per pass is bit-identical to the v0_3_0 FFT for 2^1 to 2^20`() {
        val rnd = Random(11)
        for (k in 1..20) {
            val n = 1 shl k
            val re0 = DoubleArray(n) { rnd.nextGaussian() }; val im0 = DoubleArray(n) { if (k % 3 == 0) 0.0 else rnd.nextGaussian() }
            if (n >= 8) { re0[1] = -0.0; im0[2] = -0.0; re0[3] = 0.0 }   // signed zeros on purpose
            for (sign in listOf(-1.0, 1.0)) {
                val ar = re0.copyOf(); val ai = im0.copyOf(); val br = re0.copyOf(); val bi = im0.copyOf()
                if (sign < 0) Fft.of(n).forward(ar, ai) else Fft.of(n).inverse(ar, ai)
                reference(br, bi, sign)
                assertTrue(sameBits(ar, br) && sameBits(ai, bi), "2^$k sign $sign differs")
            }
        }
    }

    @Test fun `non-finite input gives the same bits too`() {
        val n = 1 shl 9
        val re = DoubleArray(n) { it * 0.25 }; val im = DoubleArray(n)
        re[7] = Double.POSITIVE_INFINITY; im[11] = Double.NaN
        val ar = re.copyOf(); val ai = im.copyOf(); val br = re.copyOf(); val bi = im.copyOf()
        Fft.of(n).forward(ar, ai); reference(br, bi, -1.0)
        assertTrue(sameBits(ar, br) && sameBits(ai, bi))
    }

    @Test fun `the wrapped convolution equals the full one inside its valid range and is zero outside`() {
        val rnd = Random(5)
        val a = DoubleArray(400_000) { rnd.nextGaussian() }
        val b1 = DoubleArray(200_000) { rnd.nextGaussian() * 1e-3 }; val b2 = DoubleArray(200_000) { rnd.nextGaussian() * 1e-3 }
        val (c, h) = Fft.convolveTwo(a, b1, b2)
        val w = Fft.convolveTwoWrapped(a, b1, b2)
        assertEquals(c.size, w.c.size)
        assertEquals(1 shl 19, w.validTo)
        assertEquals(c.size - (1 shl 19), w.validFrom)
        var worst = 0.0; var scale = 0.0
        for (i in w.validFrom until w.validTo) { worst = maxOf(worst, abs(c[i] - w.c[i]), abs(h[i] - w.h[i])); scale = maxOf(scale, abs(c[i])) }
        println("wrapped vs full convolution: max |diff| $worst (largest value $scale)")
        assertTrue(worst <= scale * 1e-12, "$worst")
        assertTrue((0 until w.validFrom).all { w.c[it] == 0.0 } && (w.validTo until c.size).all { w.c[it] == 0.0 })
    }

    @Test fun `a window that reaches outside the computed part throws, so the analysis falls back to the full FFT`() {
        val c = DoubleArray(100)
        val d = Deconvolve.Deconvolved(c, 50, 60, 48_000, validFrom = 20, validTo = 90)
        d.segment(60, 30, 25)   // 30..85: inside
        assertThrows(Deconvolve.OutsideWrappedRange::class.java) { d.segment(60, 41, 0) }
        assertThrows(Deconvolve.OutsideWrappedRange::class.java) { d.segment(60, 0, 30) }
        assertThrows(Deconvolve.OutsideWrappedRange::class.java) { d.shifted(-35).segment(25, 10, 0) }
    }
}
