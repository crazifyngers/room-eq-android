package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.log10

/** Distortion rule 2: below 200 Hz an H2 over its limit is a note, unless over 10 % or rising sharply with level. */
class BassH2RuleTest {
    private val grid = LogGrid.forSampleRate(48000)
    private val n = grid.size
    private val lim = DistortionLimits()

    private fun curve(h2: (Double) -> Double, h3: (Double) -> Double = { 0.01 }) = DistortionResult(
        grid, DoubleArray(n),
        listOf(DoubleArray(n) { DistortionResult.db(h2(grid[it])) }, DoubleArray(n) { DistortionResult.db(h3(grid[it])) }),
        listOf(DoubleArray(n) { -150.0 }, DoubleArray(n) { -150.0 }),
    )

    private fun band(lo: Double, hi: Double, inside: Double, outside: Double = 0.5): (Double) -> Double = { if (it in lo..hi) inside else outside }

    @Test fun h2OverItsLimitInTheBassIsANoteNotAWarning() {
        val d = curve(band(70.0, 120.0, 5.4))
        assertTrue(Distortion.warnings(d, lim, 20.0, 20000.0).isEmpty())
        val n = Distortion.notes(d, lim, 20.0, 20000.0)
        assertEquals(1, n.size); assertEquals(5.4, n[0].maxPct, 0.05); assertTrue(n[0].atHz in 70.0..120.0)
        // a note never moves the volume hint: headroom is against the 10 % line
        assertEquals(20 * log10(10.0 / 5.4), Distortion.headroomDb(d, lim, 20.0, 20000.0)!!.first, 0.05)
    }

    @Test fun h2OverTenPercentInTheBassWarns() {
        val d = curve(band(70.0, 120.0, 11.0))
        val w = Distortion.warnings(d, lim, 20.0, 20000.0)
        assertEquals(1, w.size); assertEquals(2, w[0].k); assertEquals(10.0, w[0].limitPct, 1e-9); assertFalse(w[0].risesWithLevel)
        assertTrue(Distortion.notes(d, lim, 20.0, 20000.0).isEmpty())
        assertTrue(Distortion.headroomDb(d, lim, 20.0, 20000.0)!!.first < 0)
    }

    @Test fun h3InTheBassKeepsItsLimit() {
        val d = curve({ 0.5 }, band(40.0, 80.0, 1.2, 0.2))
        val w = Distortion.warnings(d, lim, 20.0, 20000.0)
        assertEquals(listOf(3), w.map { it.k })
    }

    @Test fun h2AboveTwoHundredHertzKeepsItsLimit() {
        val d = curve(band(300.0, 500.0, 3.5))
        val w = Distortion.warnings(d, lim, 20.0, 20000.0)
        assertEquals(1, w.size); assertEquals(3.0, w[0].limitPct, 1e-9)
        assertTrue(Distortion.notes(d, lim, 20.0, 20000.0).isEmpty())
        // the 200 Hz edge: just below is a note, at and above warns
        assertTrue(Distortion.warnings(curve(band(150.0, 190.0, 4.0)), lim, 20.0, 20000.0).isEmpty())
        assertEquals(1, Distortion.warnings(curve(band(210.0, 300.0, 4.0)), lim, 20.0, 20000.0).size)
    }

    @Test fun h2ThatMoreThanDoublesWithLevelWarns() {
        val full = curve(band(70.0, 120.0, 5.0))
        // the -6 dB sweep had 2.0 % (exactly 2x down): not sharp, still a note
        val calm = curve(band(70.0, 120.0, 2.6))
        assertTrue(Distortion.warnings(full, lim, 20.0, 20000.0, calm).isEmpty())
        assertEquals(1, Distortion.notes(full, lim, 20.0, 20000.0, calm).size)
        // 1.5 %: more than 2x: warning
        val sharp = curve(band(70.0, 120.0, 1.5))
        val w = Distortion.warnings(full, lim, 20.0, 20000.0, sharp)
        assertEquals(1, w.size); assertTrue(w[0].risesWithLevel); assertEquals(3.0, w[0].limitPct, 1e-9)
        assertTrue(Distortion.notes(full, lim, 20.0, 20000.0, sharp).isEmpty())
        // it moves the hint: headroom is negative
        assertTrue(Distortion.headroomDb(full, lim, 20.0, 20000.0, sharp)!!.first < 0)
        // no quiet sweep: no rise check
        assertTrue(Distortion.warnings(full, lim, 20.0, 20000.0, null).isEmpty())
    }
}
