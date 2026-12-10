package app.roomeq.android.core.loudness

import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LevelPredictionTest {
    private fun change(bands: List<Band>, pre: Double = 0.0) = LevelPrediction.changeDb(bands, pre, 48_000, 40.0, 16_000.0)

    @Test fun `no filters change nothing and a preamp changes the level by exactly the preamp`() {
        assertEquals(0.0, change(emptyList()), 1e-9)
        assertEquals(-3.0, change(emptyList(), -3.0), 1e-9)
    }

    @Test fun `a peak boost raises the predicted level and a cut lowers it, by less than the peak gain`() {
        val up = change(listOf(Band(BandType.PEAK, 1000.0, 6.0, 1.0)))
        val down = change(listOf(Band(BandType.PEAK, 1000.0, -6.0, 1.0)))
        assertTrue(up in 0.5..4.0, "up $up"); assertTrue(down in -4.0..-0.5, "down $down")
    }

    @Test fun `a high shelf boost over most of the band is close to its gain`() {
        val d = change(listOf(Band(BandType.HIGH_SHELF, 100.0, 6.0, 0.7071)))
        assertTrue(d in 4.5..6.0, "shelf $d")
    }

    @Test fun `a disabled band does nothing`() {
        assertEquals(0.0, change(listOf(Band(BandType.PEAK, 1000.0, 6.0, 1.0, enabled = false))), 1e-9)
    }

    @Test fun `identical levels with a predicted difference are called unchanged, a matching change is trusted`() {
        // predicted 0, -2.5, +1.2 against Uncorrected; measured all equal: not trustworthy
        assertEquals(LevelPrediction.Verdict.UNCHANGED, LevelPrediction.judge(listOf(0.0, -2.5, 1.2), listOf(0.0, 0.05, -0.1)))
        // measured follows the prediction
        assertEquals(LevelPrediction.Verdict.TRUSTWORTHY, LevelPrediction.judge(listOf(0.0, -2.5, 1.2), listOf(0.0, -2.4, 1.0)))
        // the filters should not differ by 1 dB: equal levels are expected
        assertEquals(LevelPrediction.Verdict.TRUSTWORTHY, LevelPrediction.judge(listOf(0.0, 0.4), listOf(0.0, 0.0)))
        // a big predicted spread needs a real change, not just 0.3 dB
        assertEquals(LevelPrediction.Verdict.UNCHANGED, LevelPrediction.judge(listOf(0.0, -8.0), listOf(0.0, -0.3)))
        assertEquals(LevelPrediction.Verdict.TRUSTWORTHY, LevelPrediction.judge(listOf(0.0, -8.0), listOf(0.0, -3.0)))
    }

    @Test fun `a measured change far from the predicted one is listed for a note`() {
        assertEquals(listOf(1), LevelPrediction.disagreeing(listOf(0.0, -2.0), listOf(0.0, -9.0)))
        assertTrue(LevelPrediction.disagreeing(listOf(0.0, -2.0), listOf(0.0, -3.5)).isEmpty())
    }
}
