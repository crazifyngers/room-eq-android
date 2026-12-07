package app.roomeq.android.core.loudness

import app.roomeq.android.core.analysis.MicCal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

class LoudnessMeterTest {
    private fun noise(rate: Int, seconds: Double, seed: Long, amp: Double = 0.1): DoubleArray {
        val r = Random(seed); return DoubleArray((rate * seconds).toInt()) { amp * r.nextGaussian() }
    }

    @Test fun threeDbGainChangeReadsThreeDbAtSeveralRates() {
        for (rate in listOf(44_100, 48_000, 96_000)) {
            val m = LoudnessMeter(60.0, 12_000.0)
            val x = noise(rate, 8.0, 1)
            val g = Math.pow(10.0, 3.0 / 20.0)
            val a = m.measure(x, rate).levelDb
            val b = m.measure(DoubleArray(x.size) { x[it] * g }, rate).levelDb
            assertEquals(3.0, b - a, 0.05)
        }
    }

    @Test fun differentNoiseRealisationsAgreeWithinTheirInterval() {
        val rate = 48_000
        val m = LoudnessMeter(60.0, 12_000.0)
        val a = m.measure(noise(rate, 20.0, 11), rate)
        val b = m.measure(noise(rate, 20.0, 12, amp = 0.1 * Math.pow(10.0, 3.0 / 20.0)), rate)
        assertEquals(3.0, b.levelDb - a.levelDb, 0.1)
    }

    @Test fun standardErrorShrinksWithDuration() {
        val rate = 48_000
        val m = LoudnessMeter(200.0, 400.0)   // narrow band: large block-to-block spread
        val short = m.measure(noise(rate, 5.0, 4), rate)
        val long = m.measure(noise(rate, 40.0, 4), rate)
        assertTrue(long.standardErrorDb < short.standardErrorDb / 2.0, "${long.standardErrorDb} vs ${short.standardErrorDb}")
        assertTrue(short.halfWidth95Db > short.standardErrorDb)
        assertTrue(short.secondsNeededFor(0.1) > short.durationSeconds || short.halfWidth95Db <= 0.1)
        assertTrue(long.secondsNeededFor(0.05) > long.secondsNeededFor(0.1))
    }

    @Test fun secondsNeededMeetsTheTarget() {
        val rate = 44_100
        val m = LoudnessMeter(200.0, 400.0)
        val need = m.measure(noise(rate, 5.0, 8), rate).secondsNeededFor(0.1)
        val again = m.measure(noise(rate, need, 9), rate)
        assertEquals(0.1, again.halfWidth95Db, 0.04)
    }

    @Test fun bandLimitExcludesOutOfBandTones() {
        for (rate in listOf(44_100, 96_000)) {
            val m = LoudnessMeter(100.0, 2_000.0)
            val x = noise(rate, 6.0, 5)
            val withTone = DoubleArray(x.size) { x[it] + 0.5 * sin(2 * PI * 5_000.0 * it / rate) }
            assertEquals(m.measure(x, rate).levelDb, m.measure(withTone, rate).levelDb, 0.05)
            val inBand = DoubleArray(x.size) { x[it] + 0.5 * sin(2 * PI * 1_000.0 * it / rate) }
            assertTrue(m.measure(inBand, rate).levelDb > m.measure(x, rate).levelDb + 3.0)
        }
    }

    @Test fun micCalibrationIsSubtracted() {
        val rate = 48_000
        val x = noise(rate, 5.0, 6)
        val plain = LoudnessMeter(100.0, 8_000.0).measure(x, rate).levelDb
        val cal = MicCal(doubleArrayOf(20.0, 20_000.0), doubleArrayOf(6.0, 6.0))
        assertEquals(plain - 6.0, LoudnessMeter(100.0, 8_000.0, cal).measure(x, rate).levelDb, 0.01)
    }

    @Test fun matchesTheTimeDomainKWeightedLevel() {
        val rate = 48_000
        val x = PinkNoise.generate(rate, 1.0, 30.0, 8_000.0, seed = 2L)
        val tiled = DoubleArray(x.size * 6) { x[it % x.size] }
        val ms = KWeighting.kWeightedMeanSquare(tiled, rate, settleSeconds = 1.0)
        val level = LoudnessMeter(20.0, 12_000.0).measure(tiled, rate).levelDb
        assertEquals(10 * Math.log10(ms), level, 0.1)
    }

    @Test fun refusesShortRecordingsAndBandsAboveNyquist() {
        assertThrows(IllegalArgumentException::class.java) { LoudnessMeter(100.0, 2_000.0).measure(DoubleArray(1000), 48_000) }
        assertThrows(IllegalArgumentException::class.java) { LoudnessMeter(100.0, 30_000.0).measure(noise(48_000, 3.0, 1), 48_000) }
    }

    @Test fun tQuantileMatchesTables() {
        assertEquals(2.228, LoudnessMeter.tQuantile975(10.0), 0.02)
        assertEquals(2.086, LoudnessMeter.tQuantile975(20.0), 0.01)
        assertEquals(2.042, LoudnessMeter.tQuantile975(30.0), 0.005)
        assertEquals(1.984, LoudnessMeter.tQuantile975(100.0), 0.003)
    }
}
