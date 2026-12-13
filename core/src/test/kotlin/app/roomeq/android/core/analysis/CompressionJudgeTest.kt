package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.log2
import kotlin.math.sin

/** v0.2.7: the compression decision from sweep 1, 1b (repeat, mic not moved) and 1c (6 dB quieter), on synthetic responses. */
class CompressionJudgeTest {
    private val grid = LogGrid.forSampleRate(48_000)
    private fun resp(snr: Double = 40.0, f: (Double) -> Double) = FrequencyResponse(grid, DoubleArray(grid.size) { f(grid[it]) }, DoubleArray(grid.size) { snr })
    /** A room-like curve: some bass modes and a dip. */
    private val room = { hz: Double -> -20.0 + 4.0 * sin(2 * PI * log2(hz) / 2.3) }
    private fun judge(full: FrequencyResponse, repeat: FrequencyResponse, quiet: FrequencyResponse) = CompressionCheck.judge(full, repeat, quiet, 20.0, 20_000.0)

    @Test fun `a 2 dB bass compression is flagged`() {
        val full = resp { room(it) - (if (it < 100.0) 2.0 else 0.0) }
        val repeat = resp { room(it) - (if (it < 100.0) 2.0 else 0.0) + 0.1 }
        val quiet = resp { room(it) - 6.0 }                     // 6 dB quieter, linear
        val c = judge(full, repeat, quiet)
        println("2 dB bass compression: ${c.status} max %.2f dB at %.0f Hz, repeat up to %.2f dB".format(c.maxAbsDb, c.atHz, c.maxRepeatDb))
        assertEquals(CompressionStatus.COMPRESSES, c.status); assertTrue(c.fired)
        assertTrue(c.atHz < 100.0 && c.maxAbsDb in 1.5..2.2, "${c.maxAbsDb} at ${c.atHz}")
        // diff is negative where the full-level sweep is lower
        val i = grid.indices.first { grid[it] >= 50.0 }
        assertTrue(c.diffDb[i] < -1.5, "diff ${c.diffDb[i]}")
        assertTrue(c.repeatDb!![i] in 0.05..0.2)
    }

    @Test fun `a linear speaker with a repeatable mic is fine`() {
        val c = judge(resp(f = room), resp { room(it) + 0.05 }, resp { room(it) - 6.0 })
        assertEquals(CompressionStatus.OK, c.status); assertFalse(c.fired)
        assertTrue(c.maxAbsDb < 0.1)
    }

    @Test fun `a plus and minus 1 dB ripple with a 1 dB repeat is not flagged`() {
        // the full sweep is 1 dB above and below the quiet one in turns (one octave per cycle); 1b is 1 dB off sweep 1 everywhere
        val ripple = { hz: Double -> 1.0 * sin(2 * PI * log2(hz)) }
        val full = resp { room(it) + ripple(it) }
        val repeat = resp { room(it) + ripple(it) + 1.0 }
        val c = judge(full, repeat, resp { room(it) - 6.0 })
        println("ripple: ${c.status} largest |diff| %.2f dB, repeat up to %.2f dB".format(c.maxAbsDb, c.maxRepeatDb))
        assertEquals(1.0, c.maxRepeatDb, 1e-6)
        assertEquals(CompressionStatus.OK, c.status)
    }

    @Test fun `a repeat above 1 dB says the result is not reliable, also when the shape looks compressed`() {
        val full = resp { room(it) - (if (it < 100.0) 2.0 else 0.0) }
        val c = judge(full, resp { room(it) - (if (it < 100.0) 2.0 else 0.0) + 1.5 }, resp { room(it) - 6.0 })
        assertEquals(CompressionStatus.NOT_RELIABLE, c.status); assertFalse(c.fired)
        assertEquals(1.5, c.maxRepeatDb, 1e-6)
        assertEquals("The mic moved or the room changed between sweeps; the compression result is not reliable", c.decisionText())
        // and without any shape change at all
        assertEquals(CompressionStatus.NOT_RELIABLE, judge(resp(f = room), resp { room(it) + 1.5 }, resp { room(it) - 6.0 }).status)
    }

    @Test fun `a bass compression is not claimed when the treble repeats badly (the mic moved)`() {
        val full = resp { room(it) - (if (it < 100.0) 2.0 else 0.0) }
        val repeat = resp { room(it) - (if (it < 100.0) 2.0 else 0.0) + (if (it > 3000.0) 1.8 else 0.0) }
        assertEquals(CompressionStatus.NOT_RELIABLE, judge(full, repeat, resp { room(it) - 6.0 }).status)
    }

    @Test fun `a full sweep that comes out higher is not compression, and a narrow dip is ignored`() {
        // quiet lifted by 6 dB is LOWER than the full one by 2 dB in the bass: diff positive: not compression
        val c = judge(resp { room(it) + (if (it < 100.0) 2.0 else 0.0) }, resp { room(it) + (if (it < 100.0) 2.0 else 0.0) }, resp { room(it) - 6.0 })
        assertEquals(CompressionStatus.OK, c.status)
        // a dip of 2 dB less than a sixth of an octave wide: under the 1/3 octave a flag needs (and the smoothing takes most of it)
        val n = judge(resp { room(it) - (if (it in 700.0..780.0) 2.0 else 0.0) }, resp(f = room), resp { room(it) - 6.0 })
        assertEquals(CompressionStatus.OK, n.status, "narrow dip: max ${n.maxAbsDb} at ${n.atHz}")
    }

    @Test fun `points under 20 dB SNR are not compared`() {
        val noisy = resp(snr = 12.0) { room(it) - 2.0 }
        val c = judge(noisy, noisy, resp { room(it) - 6.0 })
        assertEquals(0, c.compared); assertEquals(CompressionStatus.OK, c.status)
    }

    @Test fun `results that were not run read as not judged or skipped`() {
        val a = CompressionResult.notRun(CompressionStatus.NOT_JUDGED)
        assertFalse(a.fired); assertEquals("No repeat sweep, so compression was not judged", a.decisionText())
        val b = CompressionResult.notRun(CompressionStatus.SKIPPED)
        assertEquals("Compression check skipped in Refine because this app's fit is on; a raw measurement checks it", b.decisionText())
        assertEquals(CompressionStatus.SKIPPED, CompressionStatus.of("skipped"))
    }

    // ---- v0.2.8: judged only inside the speaker's usable range, and the report says the worst drop

    @Test fun `a compression below the speaker's roll-off is not judged`() {
        // the speaker is 6 dB down at about 33 Hz; below 33 Hz the full sweep comes out 3 dB under the quiet one (a driver at its limit)
        fun hp(hz: Double): Double { val w2 = (hz / 40.0) * (hz / 40.0); return 20 * kotlin.math.log10(w2 / kotlin.math.sqrt((w2 - 1) * (w2 - 1) + w2 / 0.5)) }
        val base = { hz: Double -> room(hz) + hp(hz) }
        val full = resp { base(it) - (if (it < 33.0) 3.0 else 0.0) }
        val repeat = resp { base(it) - (if (it < 33.0) 3.0 else 0.0) + 0.05 }
        val quiet = resp { base(it) - 6.0 }
        val range = UsableRange.find(full.freqHz, full.levelDb)!!
        val without = CompressionCheck.judge(full, repeat, quiet, 20.0, 20_000.0)
        val with = CompressionCheck.judge(full, repeat, quiet, 20.0, 20_000.0, range = range)
        println("roll-off: without range ${without.status}; with range ${with.status}, judged ${with.judgedLoHz}-${with.judgedHiHz}")
        assertEquals(CompressionStatus.COMPRESSES, without.status)
        assertEquals(CompressionStatus.OK, with.status)
        assertTrue(with.judgedLoHz >= range.lfHz - 1e-9 && with.diffDb[grid.indices.first { grid[it] > 20.0 }].isNaN())
        assertTrue(with.rangeText()!!.contains("rolling off"), with.rangeText())
    }

    @Test fun `a compression inside the range is still flagged and reported as the worst drop`() {
        val full = resp { room(it) - (if (it in 200.0..400.0) 2.0 else 0.0) }
        val c = CompressionCheck.judge(full, resp { room(it) - (if (it in 200.0..400.0) 2.0 else 0.0) + 0.05 }, resp { room(it) - 6.0 }, 20.0, 20_000.0,
            range = UsableRange.find(full.freqHz, full.levelDb))
        assertEquals(CompressionStatus.COMPRESSES, c.status)
        assertTrue(c.atHz in 200.0..400.0 && c.maxAbsDb in 1.5..2.2, "${c.maxAbsDb} at ${c.atHz}")
        assertTrue(c.worstMarginDb > 0.5, "${c.worstMarginDb}")
        assertTrue(c.worstDropText()!!.startsWith("worst drop 2"), c.worstDropText())
    }

    @Test fun `a rise is not reported as the worst drop`() {
        val c = judge(resp { room(it) + (if (it < 100.0) 2.0 else 0.0) }, resp { room(it) + (if (it < 100.0) 2.0 else 0.0) }, resp { room(it) - 6.0 })
        assertEquals(CompressionStatus.OK, c.status)
        assertTrue(c.maxAbsDb < 0.2, "${c.maxAbsDb}")
    }
}
