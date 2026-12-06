package app.roomeq.android.core.fit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * The high-pass model against an independent evaluation of Music Assistant's cascade (Python, written from server 2.10.15
 * helpers/dsp.py:231-243 and the cookbook biquad of _pass_biquad_params; complex frequency response of the sections at the stream rate).
 * Stated limit: 0.01 dB from 10 Hz to 20 kHz at 44.1 and 48 kHz.
 */
class HighPassModelTest {
    private class Ref(val rate: Int, val slope: Int, val f0: Double, val db: DoubleArray)

    private val freqs = doubleArrayOf(10.0, 20.0, 30.0, 40.0, 60.0, 80.0, 120.0, 200.0, 1000.0, 3000.0, 5000.0, 8000.0, 20000.0)
    private val refs = listOf(
        Ref(44100, 12, 40.0, doubleArrayOf(-24.09938, -12.30452, -6.19146, -3.0103, -0.78286, -0.26328, -0.05328, -0.00694, -1e-05, -0.0, -0.0, -0.0, -0.0)),
        Ref(44100, 24, 40.0, doubleArrayOf(-48.16495, -24.0994, -10.40951, -3.0103, -0.16623, -0.01693, -0.00066, -1e-05, -0.0, -0.0, -0.0, 0.0, 0.0)),
        Ref(44100, 24, 80.0, doubleArrayOf(-72.24757, -48.16522, -34.07952, -24.09961, -10.40962, -3.0103, -0.16621, -0.00284, -0.0, -0.0, -0.0, -0.0, 0.0)),
        Ref(44100, 12, 5000.0, doubleArrayOf(-108.71601, -96.6748, -89.63114, -84.63357, -77.58986, -72.59223, -65.54834, -56.67365, -28.69247, -9.8396, -3.0103, -0.46738, -4e-05)),
        Ref(44100, 24, 5000.0, doubleArrayOf(-217.43202, -193.34961, -179.26228, -169.26714, -155.17972, -145.18445, -131.09668, -113.34728, -57.37319, -18.78549, -3.0103, -0.05571, -0.0)),
        Ref(48000, 12, 40.0, doubleArrayOf(-24.09937, -12.30452, -6.19146, -3.0103, -0.78286, -0.26328, -0.05328, -0.00694, -1e-05, -0.0, -0.0, -0.0, -0.0)),
        Ref(48000, 24, 40.0, doubleArrayOf(-48.16494, -24.09939, -10.4095, -3.0103, -0.16623, -0.01693, -0.00066, -1e-05, -0.0, 0.0, -0.0, -0.0, 0.0)),
        Ref(48000, 24, 80.0, doubleArrayOf(-72.24751, -48.16516, -34.07947, -24.09957, -10.4096, -3.0103, -0.16622, -0.00284, -0.0, -0.0, -0.0, -0.0, 0.0)),
        Ref(48000, 12, 5000.0, doubleArrayOf(-108.5949, -96.5537, -89.51003, -84.51247, -77.46877, -72.47115, -65.4273, -56.55272, -28.57611, -9.76882, -3.0103, -0.49024, -0.0003)),
        Ref(48000, 24, 5000.0, doubleArrayOf(-217.18981, -193.10739, -179.02007, -169.02493, -154.93753, -144.94229, -130.8546, -113.10543, -57.14016, -18.62951, -3.0103, -0.06158, -0.0))
    )

    @Test fun matchesTheMusicAssistantCascadeWithin001Db() {
        for (r in refs) {
            val got = HighPassModel.responseDb(freqs, r.slope, r.f0, r.rate.toDouble())
            for (i in freqs.indices) assertEquals(r.db[i], got[i], 0.01, "slope ${r.slope} f0 ${r.f0} rate ${r.rate} at ${freqs[i]} Hz")
        }
    }

    @Test fun sectionQsAreButterworth() {
        assertEquals(listOf(0.7071), HighPassModel.sectionQs(12).map { Math.round(it * 1e4) / 1e4 })
        assertEquals(listOf(0.5412, 1.3066), HighPassModel.sectionQs(24).map { Math.round(it * 1e4) / 1e4 })
    }

    @Test fun cornerIsMinus3DbAndSlopeIsSteeper() {
        val f = doubleArrayOf(40.0, 20.0)
        val a = HighPassModel.responseDb(f, 12, 40.0, 48_000.0)
        val b = HighPassModel.responseDb(f, 24, 40.0, 48_000.0)
        assertEquals(-3.0103, a[0], 0.01); assertEquals(-3.0103, b[0], 0.01)
        assertEquals(9.29, a[0] - a[1], 0.05)      // -3.01 dB at the corner, -12.30 dB an octave below (approaches 12 dB/octave)
        assertEquals(21.09, b[0] - b[1], 0.05)    // -3.01 and -24.10 dB
    }
}
