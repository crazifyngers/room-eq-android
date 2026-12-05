package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.sqrt

/** v0.2.8 usable-range rule on synthetic responses (the real-data numbers are in the engine's UsableRangeRealDataTest). */
class UsableRangeTest {
    private val f = LogGrid.forSampleRate(48_000).let { g -> DoubleArray(g.size) { g[it] } }
    private val room = { hz: Double -> -40.0 + 3.0 * kotlin.math.sin(2 * Math.PI * log2(hz) / 2.3) }
    private fun hp(hz: Double, fc: Double): Double { val w2 = (hz / fc) * (hz / fc); return 20 * log10(w2 / sqrt((w2 - 1) * (w2 - 1) + w2 / 0.5)) }   // 2nd order, Q 0.707
    private fun lp(hz: Double, fc: Double): Double { val w2 = (hz / fc) * (hz / fc); return 20 * log10(1 / sqrt((1 - w2) * (1 - w2) + w2 / 0.5)) }
    private fun notch(hz: Double, f0: Double, depth: Double, q: Double): Double { val x = ln(hz / f0) / ln(2.0) / ((1 / q) / 2.355); return -depth * exp(-0.5 * x * x) }
    private fun find(g: (Double) -> Double) = UsableRange.find(f, DoubleArray(f.size) { g(f[it]) })!!

    @Test fun `a high-pass puts the limit at its -6 dB point and the judged range half an octave above`() {
        val r = find { room(it) + hp(it, 40.0) }
        // 2nd-order Butterworth: -3 dB at 40 Hz, -6 dB near 30 Hz (room ripple moves it a little)
        assertTrue(r.lfMinus6Hz in 25.0..36.0, "${r.lfMinus6Hz}")
        assertEquals(r.lfMinus6Hz * sqrt(2.0), r.lfHz, r.lfHz * 1e-5)
        assertTrue(r.contains(r.lfHz * 1.01) && !r.contains(r.lfMinus6Hz))
    }

    @Test fun `v0_3_1 a treble roll-off does not limit the range at the top (no top rule)`() {
        // v0.2.8-v0.3.0 cut judging half an octave below the -6 dB point of a top roll-off (here ~6 kHz); it was removed on request: the
        // top of the judged range is the top of the data, and the SNR and the calibration range limit judging there instead
        for (fc in listOf(4000.0, 8000.0, 14000.0)) {
            val r = find { room(it) + hp(it, 40.0) + lp(it, fc) }
            assertEquals(f.last(), r.hfHz, 1e-9, "low-pass at $fc Hz")
            assertTrue(r.hfMinus6Hz.isNaN())
            assertTrue(r.contains(15_000.0) && r.contains(f.last()))
            assertTrue(r.lfMinus6Hz in 25.0..36.0, "the low end is unchanged: ${r.lfMinus6Hz}")
        }
    }

    @Test fun `a response that is flat to the ends is not cut off`() {
        val r = find(room)
        assertEquals(f[0], r.lfHz, 1e-9); assertEquals(f.last(), r.hfHz, 1e-9)
    }

    @Test fun `a null above the roll-off cannot move the limit down, and only a null on the shoulder moves it up`() {
        val base = find { room(it) + hp(it, 40.0) }
        var down = 0; var worst = 0.0
        for (f0 in listOf(30.0, 36.0, 45.0, 55.0, 70.0, 90.0)) for (depth in listOf(10.0, 15.0, 25.0)) for (q in listOf(3.0, 6.0, 10.0)) {
            val x = find { room(it) + hp(it, 40.0) + notch(it, f0, depth, q) }.lfMinus6Hz
            if (log2(x / base.lfMinus6Hz) < -0.05) down++
            worst = maxOf(worst, log2(x / base.lfMinus6Hz))
        }
        assertEquals(0, down)
        assertTrue(worst < 1.0, "worst shift up $worst oct")
    }

    @Test fun `a sealed 40 Hz speaker with a 20 dB null at 64 Hz is not read as rolling off at 66 Hz`() {
        val r = find { room(it) + hp(it, 40.0) + notch(it, 64.0, 20.0, 6.0) }
        assertTrue(r.lfMinus6Hz < 45.0, "${r.lfMinus6Hz}")
    }

    @Test fun `no data between 100 Hz and 2 kHz gives no range`() {
        val g = DoubleArray(20) { 20.0 + it }   // 20-39 Hz only
        assertNull(UsableRange.find(g, DoubleArray(20) { -40.0 }))
        assertNotNull(find(room))
    }
}
