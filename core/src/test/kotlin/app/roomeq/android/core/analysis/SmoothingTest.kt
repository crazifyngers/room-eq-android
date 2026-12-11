package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

class SmoothingTest {
    private val law = SmoothingLaw.DEFAULT

    @Test fun widthLaw() {
        assertEquals(1.0 / 48, law.widthOct(20.0), 1e-12)
        assertEquals(1.0 / 48, law.widthOct(100.0), 1e-12)
        assertEquals(1.0 / 6, law.widthOct(1000.0), 1e-12)
        assertEquals(1.0 / 3, law.widthOct(10000.0), 1e-12)
        assertEquals(1.0 / 3, law.widthOct(20000.0), 1e-12)
        // piecewise linear in log10 f: geometric midpoints are arithmetic midpoints of the octave fraction
        assertEquals((1.0 / 48 + 1.0 / 6) / 2, law.widthOct(sqrt(100.0 * 1000.0)), 1e-12)
        assertEquals((1.0 / 6 + 1.0 / 3) / 2, law.widthOct(sqrt(1000.0 * 10000.0)), 1e-12)
        assertEquals(0.0, VariableSmoothing.sigmaOct(1.0, WidthDefinition.RECTANGLE_EQUIVALENT) - 1 / sqrt(12.0), 1e-12)
        assertEquals(1.0 / 2.3548200450309493, VariableSmoothing.sigmaOct(1.0, WidthDefinition.FWHM), 1e-9)
    }

    private fun kernelSigma(f0: Double, def: WidthDefinition, width: (Double) -> Double): Double {
        // power impulse on a fine log grid: smoothed power is the kernel; measure its std in octaves
        val g = LogGrid.make(f0 / 4, f0 * 4, 960)
        val i0 = g.indices.minBy { kotlin.math.abs(g[it] / f0 - 1.0) }
        val db = DoubleArray(g.size) { -200.0 }; db[i0] = 0.0
        val out = VariableSmoothing.smoothWith(g, db, def, width)
        // The impulse smears over neighbours; to read the kernel use the symmetric pair response: K(d) = out at the impulse's neighbours is
        // evaluated from each point's own kernel, so evaluate the weight each point gives the impulse.
        var sw = 0.0; var s2 = 0.0
        for (j in g.indices) {
            val p = 10.0.pow(out[j] / 10.0)
            val d = kotlin.math.ln(g[j] / g[i0]) / kotlin.math.ln(2.0)
            sw += p; s2 += p * d * d
        }
        return sqrt(s2 / sw)
    }

    @Test fun kernelSigmaMatchesDefinitionAt100Hz1kHz10kHz() {
        for (f in listOf(100.0, 1000.0, 10000.0)) {
            val w = law.widthOct(f)
            val s = kernelSigma(f, WidthDefinition.RECTANGLE_EQUIVALENT) { law.widthOct(it) }
            assertEquals(w / sqrt(12.0), s, 0.06 * w / sqrt(12.0), "sigma at $f Hz")
            val s2 = kernelSigma(f, WidthDefinition.FWHM) { law.widthOct(it) }
            assertEquals(w / 2.3548, s2, 0.06 * w / 2.3548, "FWHM sigma at $f Hz")
        }
    }

    @Test fun energyAverageAndEdges() {
        val g = LogGrid.make(20.0, 20000.0, 48)
        val flat = DoubleArray(g.size) { -3.0 }
        val sm = VariableSmoothing.smooth(g, flat, law)
        for (v in sm) assertEquals(-3.0, v, 1e-9) // flat stays flat, edges renormalised
        // a +-10 dB alternating pattern averages in power, not dB: mean power of 0 and -10 dB lands between, near 10log10((1+0.1)/2)
        val alt = DoubleArray(g.size) { if (it % 2 == 0) 0.0 else -10.0 }
        val fx = VariableSmoothing.fixedOctave(g, alt, 1.0)
        val mid = fx[g.size / 2]
        assertEquals(10 * log10((1 + 0.1) / 2), mid, 0.3)
        // a narrow peak in the treble is broader-averaged than the same peak in the bass
        val pk = DoubleArray(g.size) { 0.0 }; pk[g.indices.minBy { kotlin.math.abs(g[it] - 100) }] = 12.0
        val pk2 = DoubleArray(g.size) { 0.0 }; pk2[g.indices.minBy { kotlin.math.abs(g[it] - 8000) }] = 12.0
        val lowAfter = VariableSmoothing.smooth(g, pk, law).max(); val highAfter = VariableSmoothing.smooth(g, pk2, law).max()
        assertTrue(lowAfter > highAfter)
    }

    private fun DoubleArray.max() = this.maxOrNull()!!

    @Test fun singlePointIsReturnedUnchanged() {
        assertArrayEquals(doubleArrayOf(-3.5), VariableSmoothing.fixedOctave(doubleArrayOf(1000.0), doubleArrayOf(-3.5), 6.0), 0.0)
    }
}
