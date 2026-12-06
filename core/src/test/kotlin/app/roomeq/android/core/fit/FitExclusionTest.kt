package app.roomeq.android.core.fit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow

/** v0.2.5: points with combined SNR < 10 dB are excluded from the fit. */
class FitExclusionTest {
    private val grid = LogGrid.create(10.0, 24_000.0, 48)
    private fun bump(f: Double, f0: Double, oct: Double, db: Double) = db * exp(-0.5 * (log2(f / f0) / oct).pow(2))

    /** A response with a big peak at 40 Hz (in the "noisy" region), a peak at 150 Hz and a dip at 1.2 kHz. */
    private fun response(noisyBass: (Double) -> Double = { 0.0 }) = DoubleArray(grid.size) { i ->
        val f = grid[i]
        bump(f, 40.0, 0.15, 9.0) + bump(f, 150.0, 0.2, 7.0) - bump(f, 1200.0, 0.3, 4.0) + (if (f in 30.0..55.0) noisyBass(f) else 0.0)
    }
    private val target = DoubleArray(grid.size)
    private val excluded = BooleanArray(grid.size) { grid[it] in 30.0..55.0 }
    private val fitter = PeqFitter(FitConfig(sampleRate = 48_000.0))

    @Test fun excludedPointsAreRemovedAndNoFilterIsCentredOnThem() {
        val free = fitter.search(grid, response(), target, FitRange(20.0, 20_000.0))
        // without exclusion the fit corrects the 40 Hz peak
        assertTrue(free.chosen.bands.any { it.frequency in 30.0..55.0 }, "expected a filter near 40 Hz without exclusion: ${free.chosen.bands}")

        val ex = fitter.search(grid, response(), target, FitRange(20.0, 20_000.0), excluded)
        for (o in ex.all + ex.chosen + ex.best) for (b in o.bands) if (b.type == BandType.PEAK) {
            assertTrue(b.frequency !in 30.0..55.0, "peak centred on excluded points: $b")
        }
        assertTrue(ex.chosen.bands.any { it.frequency in 120.0..190.0 }, "150 Hz peak still corrected: ${ex.chosen.bands}")
        // the residual figures do not count the excluded points: the uncorrected +9 dB at 40 Hz is not the max
        assertTrue(ex.chosen.result.residualMaxDb < 5.0, "max ${ex.chosen.result.residualMaxDb}")

        // removed: whatever the data is on excluded points, the fit is the same
        val ex2 = fitter.search(grid, response { f -> 12.0 * kotlin.math.sin(ln(f) * 40) }, target, FitRange(20.0, 20_000.0), excluded)
        assertEquals(ex.chosen.bands, ex2.chosen.bands)
        assertEquals(ex.best.bands, ex2.best.bands)
        assertEquals(ex.chosen.result.residualRmsDb, ex2.chosen.result.residualRmsDb, 1e-12)
    }

    @Test fun noExclusionMaskIsTheV024Fit() {
        val a = fitter.search(grid, response(), target, FitRange(20.0, 20_000.0))
        val b = fitter.search(grid, response(), target, FitRange(20.0, 20_000.0), BooleanArray(grid.size))
        assertEquals(a.chosen.bands, b.chosen.bands); assertEquals(a.best.bands, b.best.bands)
    }
}
