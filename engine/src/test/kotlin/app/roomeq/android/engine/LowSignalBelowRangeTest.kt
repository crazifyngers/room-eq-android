package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.fit.HighPassModel
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.HighPass
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * v0.3.3: low signal below the speaker's range (a 24 dB/oct high-pass at 40 Hz here) is outside the fit range by design: no "left out of
 * the fit" note, no low-SNR finding, no re-measure advice. Noise inside the range is still reported. Host only, synthetic data.
 */
class LowSignalBelowRangeTest {
    private val grid = LogGrid.forSampleRate(48_000)
    private val hp = HighPass(24, 40.0)

    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f); val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }
    private fun speaker(f: Double, rollHz: Double = 25.0) = -30.0 + resonance(f, 100.0, 7.0, 5.0) + resonance(f, 2400.0, -4.0, 3.0) - 10 * log10(1 + (rollHz / f).pow(4))

    /** One spot; SNR is 40 dB except [snrAt] says otherwise. */
    private fun spot(h: HighPass?, rollHz: Double = 25.0, snrAt: (Double) -> Double): PositionResult {
        val hpDb = h?.let { HighPassModel.responseDb(grid, it.slopeDb, it.frequencyHz, 48_000.0) } ?: DoubleArray(grid.size)
        val base = DoubleArray(grid.size) { speaker(grid[it], rollHz) + hpDb[it] }
        val snr = DoubleArray(grid.size) { snrAt(grid[it]) }
        val sweeps = (0 until 3).map { SweepResult(FrequencyResponse(grid, base.copyOf(), snr.copyOf()), 48_000, 0, 0.3, 100) }
        val sp = SpotAverage.average(sweeps)
        return PositionResult("Spot 1", true, MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L, highPass = h)
    }

    private fun settings(h: HighPass?) = SessionSettings("p1", "Test speaker", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT, highPass = h)
    private val belowRange = { f: Double -> if (f < 35.0) 3.0 else 40.0 }

    @Test fun lowSignalBelowTheHighPassIsNotAProblem() {
        val s = settings(hp); val p = spot(hp, snrAt = belowRange)
        val c = SessionMath.combine(listOf(p), s)
        assertFalse(c.remeasureMlp, c.remeasureReasons.toString())
        val o = SessionMath.fit(c, s, null)
        assertTrue(o.fitLowHz >= 40.0 - 1e-6, "fit range starts at ${o.fitLowHz}")
        assertNull(o.exclusionNote, "no 'left out of the fit' note: ${o.exclusionNote}")
        assertTrue(o.notes.any { it.contains("outside the fit range") && it.contains("high-pass") }, o.notes.toString())
        val r = SpotQuality.report(p, s, SessionMath.rangeHz(null), "The speaker")
        assertTrue(r.lowSnr.isEmpty(), r.lowSnr.toString())
        assertTrue(SpotQuality.ranges(p, s.distortionLimits, hp).none { it.isSnr })
        assertTrue(SessionFile.qualityJson(p, s.distortionLimits, hp).isEmpty())
    }

    @Test fun theHighPassMovesTheEdgeAndNothingElseDoes() {
        // a response that is flat down to 20 Hz (no roll-off of its own), weak below 35 Hz: only the stored high-pass explains it
        val p = spot(null, rollHz = 5.0, snrAt = belowRange)
        val limits = settings(null).distortionLimits
        assertTrue(SpotQuality.ranges(p, limits, null).any { it.isSnr }, "without a high-pass the weak part is real")
        assertTrue(SpotQuality.ranges(p, limits, hp).none { it.isSnr })
        assertEquals(40.0, SpotQuality.snrLowEdgeHz(p, hp), 1e-9)
    }

    @Test fun theLowEdgeFollowsTheMeasuredRollOffEvenWithoutAHighPass() {
        // a natural roll-off at 50 Hz (-6 dB near 38 Hz), signal-poor below 30 Hz
        val p = spot(null, rollHz = 50.0) { f -> if (f < 30.0) 3.0 else 40.0 }
        val s = settings(null)
        val o = SessionMath.fit(SessionMath.combine(listOf(p), s), s, null)
        assertNull(o.exclusionNote, o.exclusionNote)
        assertTrue(SpotQuality.ranges(p, s.distortionLimits).none { it.isSnr && it.hiHz < 30.0 })
    }

    @Test fun realNoiseInsideTheRangeIsStillReported() {
        val s = settings(hp); val p = spot(hp) { f -> if (f < 35.0) 3.0 else if (f in 500.0..4000.0) 5.0 else 40.0 }
        val c = SessionMath.combine(listOf(p), s)
        assertTrue(c.remeasureMlp, "genuine noise over a third of the range asks for a re-measure")
        val o = SessionMath.fit(c, s, null)
        val note = o.exclusionNote
        assertNotNull(note); assertFalse(note!!.contains("20") && note.contains("35"), note)
        val ranges = SpotQuality.ranges(p, s.distortionLimits, hp).filter { it.isSnr }
        assertTrue(ranges.isNotEmpty()); assertTrue(ranges.all { it.loHz >= 40.0 }, ranges.map { it.loHz }.toString())
        assertTrue(SpotQuality.report(p, s, SessionMath.rangeHz(null), "The speaker").lowSnr.isNotEmpty())
    }
}
