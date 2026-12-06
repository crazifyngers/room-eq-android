package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.core.fit.HighPassModel
import app.roomeq.android.core.fit.LegacyRate
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.HighPass
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The EQ model runs at the session's own sample rate: the same measurement fitted at 44.1, 48 and 96 kHz uses that rate's biquads
 * everywhere (fit, predicted response, 0 dB check, high-pass model, target), the rate is stored in the session file, and a file with
 * none reads as the labelled fallback [LegacyRate.HZ].
 */
class EqRateTest {
    private val pid = "up_test1"
    private val rates = listOf(44_100.0, 48_000.0, 96_000.0)
    private val hp = HighPass(24, 40.0)

    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f); val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }
    private fun speaker(f: Double) = -30.0 + resonance(f, 100.0, 7.0, 5.0) + resonance(f, 180.0, 4.0, 4.0) + resonance(f, 2400.0, -4.0, 3.0) +
        resonance(f, 9000.0, 5.0, 2.0) - 10 * log10(1 + (25.0 / f).pow(4))

    private fun settings(rate: Double) = SessionSettings(pid, "Living Room", BuiltInTargets.harman2013(rate), combineMode = CombineMode.SEAT, highPass = hp, eqRateHz = rate)

    private fun fitAt(rate: Double): Triple<FitOutcome, SessionSettings, DoubleArray> {
        val s = settings(rate)
        val grid = LogGrid.forSampleRate(rate.toInt())
        val hpDb = HighPassModel.responseDb(grid, hp.slopeDb, hp.frequencyHz, rate)
        val base = DoubleArray(grid.size) { speaker(grid[it]) + hpDb[it] }
        val sweeps = (0 until 3).map { SweepResult(FrequencyResponse(grid, base.copyOf(), DoubleArray(grid.size) { 40.0 }), rate.toInt(), 0, 0.3, 100) }
        val sp = SpotAverage.average(sweeps)
        val pos = PositionResult("Spot 1", true, MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L, highPass = hp)
        return Triple(SessionMath.fit(SessionMath.combine(listOf(pos), s), s, null), s, grid)
    }

    @Test fun theFitConfigFollowsTheSessionRate() {
        for (r in rates) assertEquals(r, SessionMath.fitConfig(settings(r)).sampleRate)
    }

    @Test fun theSameFitAtEachRateUsesThatRatesBiquadsAndStaysAtOrBelowZero() {
        val outcomes = rates.associateWith { fitAt(it) }
        for ((r, t) in outcomes) {
            val (o, s, _) = t
            assertTrue(o.bands.isNotEmpty(), "$r Hz: no bands")
            assertTrue(o.summedEqMaxDb <= 0.0, "$r Hz: fit's own summed max ${o.summedEqMaxDb}")
            // checked independently, on the fine grid, at the session's rate
            assertTrue(EqCurve.maxSummedDb(o.bands, r) <= 0.0, "$r Hz: summed EQ above 0 dB")
            // the predicted EQ curve shown is that rate's biquads
            val eq = EqCurve.sumDb(o.bands, o.freqHz, s.eqRateHz)
            for (i in o.freqHz.indices step 7) assertEquals(eq[i], o.eqDb[i], 1e-9, "$r Hz at ${o.freqHz[i]}")
            // the high-pass model is that rate's
            val hpHere = SessionMath.highPassDb(doubleArrayOf(40.0, 80.0, 20_000.0), s)
            val direct = HighPassModel.responseDb(doubleArrayOf(40.0, 80.0, 20_000.0), 24, 40.0, r)
            for (i in hpHere.indices) assertEquals(direct[i], hpHere[i], 1e-9)
        }
    }

    @Test fun theSameBandsRespondDifferentlyNearTwentyKhzAtEachRate() {
        val bands = listOf(Band(BandType.PEAK, 8_000.0, -4.0, 1.0), Band(BandType.HIGH_SHELF, 5_000.0, -3.0, 0.7))
        val at20k = rates.map { EqCurve.sumDb(bands, doubleArrayOf(20_000.0), it)[0] }
        assertTrue(abs(at20k[0] - at20k[1]) > 0.05, "44.1 vs 48 kHz at 20 kHz: ${at20k[0]} vs ${at20k[1]}")
        assertTrue(abs(at20k[1] - at20k[2]) > 0.05, "48 vs 96 kHz at 20 kHz: ${at20k[1]} vs ${at20k[2]}")
        for (r in rates) assertTrue(EqCurve.maxSummedDb(bands, r) <= 0.0)
        // the Harman target is built at the rate too
        val h = rates.map { BuiltInTargets.harman2013(it).db(20_000.0) }
        assertTrue(abs(h[0] - h[2]) > 0.05, "Harman target near 20 kHz: $h")
    }

    @Test fun theRateIsStoredInTheSessionFileAndAFileWithoutOneReadsAsTheFallback() {
        for (r in rates) {
            val t = 1L
            val s = SavedSession("s-$r", t, t, "v", 5, pid, "Living Room", "?", MeasureKind.RAW, SessionStatus.ENDED, settings(r))
            val text = SessionFile.encode(s)
            assertTrue(text.contains("\"eq_rate_hz\":${r}"), "rate stored")
            assertEquals(r, SessionFile.decode(text).settings.eqRateHz)
            // the Harman target of the stored session is the one at its rate
            assertEquals(BuiltInTargets.harman2013(r).db(20_000.0), SessionFile.decode(text).settings.target.db(20_000.0), 1e-12)
        }
        // an older file: no eq_rate_hz and no high-pass rate
        val s = SavedSession("s-old", 1L, 1L, "v", 5, pid, "Living Room", "?", MeasureKind.RAW, SessionStatus.ENDED, settings(44_100.0).copy(highPass = null))
        val old = SessionFile.encode(s).replace("\"eq_rate_hz\":44100.0", "\"x\":0")
        assertEquals(LegacyRate.HZ, SessionFile.decode(old).settings.eqRateHz)
        // a pre-0.3.2 file that has the rate only inside its high-pass keeps it
        val s2 = SavedSession("s-hp", 1L, 1L, "v", 5, pid, "Living Room", "?", MeasureKind.RAW, SessionStatus.ENDED, settings(96_000.0))
        val old2 = SessionFile.encode(s2).replace("\"eq_rate_hz\":96000.0", "\"x\":0")
        assertEquals(96_000.0, SessionFile.decode(old2).settings.eqRateHz)
    }
}
