package app.roomeq.android.core.fit

import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.core.target.TargetLevel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.log10
import kotlin.math.pow

class FitFixesTest {
    private val fs = 48_000.0

    /** A low shelf and a wide low peak whose sum is above 0 dB below the old 5 Hz grid end and at DC, but not between 5 Hz and Nyquist. */
    private val reproBands = listOf(
        Band(BandType.LOW_SHELF, 40.0, 0.47, 0.7071),
        Band(BandType.PEAK, 30.0, -3.0, 0.4),
    )

    @Test
    fun `check grid catches a boost below 5 Hz and at DC`() {
        val max = EqCurve.maxSummedDb(reproBands, fs)
        assertTrue(max > 0.4, "max $max")
        val grid = EqCurve.verificationGrid(reproBands, fs)
        assertEquals(0.0, grid.first(), 0.0)
        assertTrue(grid[1] <= 0.5 + 1e-9)
        assertEquals(max, EqCurve.sumDb(reproBands, grid, fs).max(), 1e-9)
        // DC magnitude from the coefficients
        val dc = reproBands.sumOf {
            val c = Biquad.coefficients(it, fs)
            20 * log10((c.b0 + c.b1 + c.b2) / (c.a0 + c.a1 + c.a2))
        }
        assertEquals(dc, EqCurve.sumDb(reproBands, doubleArrayOf(0.0), fs)[0], 1e-9)
    }

    @Test
    fun `fitter result never has a sum above 0 dB at DC or below 5 Hz`() {
        val grid = SyntheticRoom.GRID
        val room = SyntheticRoom().highPass(25.0, 2).resonance(40.0, -6.0, 3.0).resonance(80.0, 5.0, 2.0)
        val measured = room.evaluate(grid)
        val target = TargetLevel.alignedTargetDb(grid, measured, BuiltInTargets.FLAT)
        val r = PeqFitter(FitConfig(sampleRate = fs)).fit(grid, measured, target, FitRange.of(15.0, 20_000.0))
        val low = doubleArrayOf(0.0, 0.1, 0.5, 1.0, 2.0, 3.0, 4.0, 4.9)
        for (v in EqCurve.sumDb(r.bands, low, fs)) assertTrue(v <= 0.0, "sum $v dB below 5 Hz")
        assertTrue(r.summedEqMaxDb <= 0.0)
    }

    @Test
    fun `refine never adds a shelf an end that is switched off`() {
        val grid = SyntheticRoom.GRID
        val measured = DoubleArray(grid.size) { i -> val x = (grid[i] / 120.0).pow(2); 20 * log10((10.0.pow(7.0 / 20) + x) / (1 + x)) }
        val target = TargetLevel.alignedTargetDb(grid, measured, BuiltInTargets.FLAT)
        val one = listOf(Band(BandType.PEAK, 8_000.0, -0.5, 2.0))
        val withEq = DoubleArray(grid.size) { measured[it] + EqCurve.sumDb(one, grid, fs)[it] }
        val on = PeqFitter(FitConfig(sampleRate = fs, maxFilters = 4)).refine(grid, withEq, target, one, maxNewFilters = 3)
        assertTrue(on.bands.any { it.type == BandType.LOW_SHELF }, "control: a shelf is added when allowed: ${on.bands}")
        val off = PeqFitter(FitConfig(sampleRate = fs, maxFilters = 4, allowLowShelf = false, allowHighShelf = false))
            .refine(grid, withEq, target, one, maxNewFilters = 3)
        assertTrue(off.bands.size > 1, "refine still adds peaks: ${off.bands}")
        assertTrue(off.bands.none { it.type == BandType.LOW_SHELF || it.type == BandType.HIGH_SHELF }, "bands ${off.bands}")
    }
}
