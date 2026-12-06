package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.core.fit.HighPassModel
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.HighPass
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * v0.2.8: the fit with the protective high-pass. The measurement contains the filter (it was on for every sweep), so the fit compares it
 * with target x high-pass, starts no lower than the cutoff, and never places a band against the roll-off. Host only.
 */
class HighPassFitTest {
    private val pid = "up_test1"
    private val grid = LogGrid.forSampleRate(48_000)
    private val hp = HighPass(24, 40.0)

    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f); val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }

    /** The speaker + room: a flat -30 dB with a mode at 100 Hz, one at 180 Hz and a dip at 2.4 kHz, and a gentle natural roll-off below 25 Hz. */
    private fun speaker(f: Double) = -30.0 + resonance(f, 100.0, 7.0, 5.0) + resonance(f, 180.0, 4.0, 4.0) + resonance(f, 2400.0, -4.0, 3.0) - 10 * log10(1 + (25.0 / f).pow(4))

    /** What the phone measures with the high-pass [h] on (and [eqDb] applied, for a refine measurement). */
    private fun position(h: HighPass?, extra: DoubleArray? = null): PositionResult {
        val hpDb = h?.let { HighPassModel.responseDb(grid, it.slopeDb, it.frequencyHz, 48_000.0) } ?: DoubleArray(grid.size)
        val base = DoubleArray(grid.size) { speaker(grid[it]) + hpDb[it] + (extra?.get(it) ?: 0.0) }
        val sweeps = (0 until 3).map { SweepResult(FrequencyResponse(grid, base.copyOf(), DoubleArray(grid.size) { 40.0 }), 48_000, 0, 0.3, 100) }
        val sp = SpotAverage.average(sweeps)
        return PositionResult("Spot 1", true, MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L, highPass = h)
    }

    private fun settings(h: HighPass?) = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT, highPass = h)
    private fun fit(h: HighPass?, data: PositionResult = position(h)): FitOutcome {
        val s = settings(h)
        return SessionMath.fit(SessionMath.combine(listOf(data), s), s, null)
    }

    @Test fun theTargetCarriesTheHighPassAndThePredictionContainsIt() {
        val o = fit(hp)
        val i1k = o.freqHz.indices.minBy { abs(o.freqHz[it] - 1000.0) }
        val i20 = o.freqHz.indices.minBy { abs(o.freqHz[it] - 20.0) }
        val hpAt20 = HighPassModel.responseDb(doubleArrayOf(o.freqHz[i20]), 24, 40.0, 48_000.0)[0]
        assertEquals(hpAt20, o.targetDb[i20] - o.targetDb[i1k], 0.3, "target at 20 Hz = flat target + the high-pass's own response")
        assertTrue(o.predictedDb[i20] - o.predictedDb[i1k] < -20.0, "the predicted result keeps the roll-off")
        assertTrue(o.notes.any { it.contains("high-pass") && it.contains("no filter is placed below") }, o.notes.toString())
        assertEquals(hp, o.highPass)
    }

    @Test fun noBandIsPlacedBelowTheCutoffAndNoneFightsTheRollOff() {
        val o = fit(hp)
        assertTrue(o.fitLowHz >= 40.0 - 1e-6, "fit range starts at the cutoff, not below: ${o.fitLowHz}")
        for (b in o.bands) assertTrue(b.frequency >= 40.0, "band at ${b.frequency} Hz")
        // the residual inside the fit range is small: the roll-off was never an error
        assertTrue(o.residualRmsDb < 1.0, "rms ${o.residualRmsDb}")
        assertTrue(o.summedEqMaxDb <= 0.0)
    }

    @Test fun refineOfTheSameDataGivesTheSameBandsAsTheRawFit() {
        val raw = fit(hp)
        assertTrue(raw.bands.isNotEmpty())
        // the phone measures again with the raw fit's EQ on (the high-pass still on)
        val eq = EqCurve.sumDb(raw.bands, grid, 48_000.0)
        val s = settings(hp)
        val refined = SessionMath.refine(SessionMath.combine(listOf(position(hp, eq)), s), s, null, raw.bands)
        assertEquals(raw.bands.size, refined.bands.size)
        // the same correction: the two EQ curves agree within 0.75 dB over the fit range (the optimiser re-converges from its start, so single band
        // parameters can trade off against each other; the curve is what the speaker hears)
        val f = DoubleArray(grid.size) { grid[it] }
        val a = EqCurve.sumDb(raw.bands, f, 48_000.0); val b = EqCurve.sumDb(refined.bands, f, 48_000.0)
        val worst = f.indices.filter { f[it] in 40.0..20_000.0 }.maxOf { abs(a[it] - b[it]) }
        assertTrue(worst < 0.75, "worst difference between the two EQ curves: $worst dB")
        assertTrue(refined.residualRmsDb <= raw.residualRmsDb + 0.1, "refine ${refined.residualRmsDb} vs raw ${raw.residualRmsDb}")
        for (b in refined.bands) assertTrue(b.frequency >= 40.0)
        assertEquals(hp, refined.highPass)
    }

    @Test fun withoutAHighPassNothingChanges() {
        val o = fit(null)
        assertNull(o.highPass)
        assertTrue(o.notes.none { it.contains("high-pass") })
        assertTrue(o.fitLowHz < 40.0)
    }

    @Test fun theModelUsesTheStreamsSampleRate() {
        val f = doubleArrayOf(30.0)
        val a = HighPassModel.responseDb(f, 24, 40.0, 48_000.0)[0]
        val b = HighPassModel.responseDb(f, 24, 40.0, 44_100.0)[0]
        assertNotEquals(a, b, "the biquad is built at the stream's rate, so two rates differ a little")
        assertEquals(a, b, 0.01)
        val s = settings(hp).copy(eqRateHz = 44_100.0)
        assertEquals(b, SessionMath.highPassDb(f, s)[0], 1e-9)
    }

    @Test fun anOldSessionLoadsWithOff() {
        val s = SavedSession("20261204-2-$pid-0001", 1L, 1L, "v0.2.7", 9, pid, "Living Room", "32%", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings(null),
            dspDuring = app.roomeq.android.ma.FakeMaServer.obj(app.roomeq.android.ma.FakeMaServer.LIVING_ROOM_DSP), ourIndexDuring = null)
        s.positions += position(null)
        val text = SessionFile.encode(s)
        assertFalse(text.contains("\"highpass\""), "no key when there is none: the file is what v0.2.7 wrote")
        val back = SessionFile.decode(text)
        assertNull(back.settings.highPass); assertNull(back.positions.single().highPass)
        // and a new one round-trips its setting and the rate
        val s2 = SavedSession("20261204-3-$pid-0001", 1L, 1L, "v0.2.8", 9, pid, "Living Room", "32%", MeasureKind.RAW, SessionStatus.IN_PROGRESS,
            settings(hp).copy(eqRateHz = 44_100.0), dspDuring = s.dspDuring, ourIndexDuring = null).also { it.positions += position(hp) }
        val b2 = SessionFile.decode(SessionFile.encode(s2))
        assertEquals(hp, b2.settings.highPass); assertEquals(44_100.0, b2.settings.eqRateHz); assertEquals(hp, b2.positions.single().highPass)
    }
}
