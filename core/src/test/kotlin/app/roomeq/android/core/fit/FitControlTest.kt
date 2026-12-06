package app.roomeq.android.core.fit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicLong

/** v0.2.7: progress, Cancel, "Use the best fit so far" and the optional time limit of [PeqFitter.search]. */
class FitControlTest {
    private val c = FitGolden.exampleRoom()
    private fun fitter() = PeqFitter(FitConfig(sampleRate = 48_000.0))

    private fun assertValid(s: FitSearchResult) {
        for (o in s.all + s.chosen + s.chosenGoal) assertTrue(o.result.summedEqMaxDb <= 0.0, "summed EQ above 0 dB")
        assertTrue(s.chosen.bands.size <= 10)
    }

    @Test
    fun `no control gives the same result as before and records how long it took`() {
        val s = fitter().search(c.f, c.measured, c.target, c.range)
        assertNull(s.stop)
        assertTrue(s.durationMs > 100, "duration ${s.durationMs}")
    }

    @Test
    fun `progress reports run from searching to widening, with the filter counts`() {
        val seen = java.util.Collections.synchronizedList(mutableListOf<FitProgress>())
        val ctl = FitControl()
        val s = fitter().search(c.f, c.measured, c.target, c.range, null, ctl) { seen += it }
        assertNull(s.stop)
        val search = seen.filter { it.phase == FitPhase.SEARCH }
        val widen = seen.filter { it.phase == FitPhase.WIDEN }
        assertTrue(search.isNotEmpty() && widen.isNotEmpty())
        assertTrue(search.all { it.n in 1..10 && it.maxFilters == 10 })
        assertTrue(search.any { it.n >= 8 }, "never got past 7 filters: ${search.map { it.n }.distinct()}")
        assertTrue(widen.all { it.widenStep in 1..it.widenTotal })
        // phases never go back: no search report after the first widening one
        assertTrue(seen.dropWhile { it.phase == FitPhase.SEARCH }.none { it.phase == FitPhase.SEARCH })
        val six = search.first { it.n == 6 }
        val t = six.copy(fraction = Double.NaN).text(42_000)
        assertEquals("Fitting: ${six.structure.label.replaceFirstChar { it.lowercase() }}, 6 of 10 filters · 0:42", t)
        assertEquals("Fitting: peaks only, 9 filters · widening filter 3 of 7 · 1:05", FitProgress(FitPhase.WIDEN, FitStructure.PEAKS, 9, 10, 3, 7).text(65_000))
        // v0.3.1: every report carries a done fraction that never goes back and ends in the widening share; with it the text has an estimate
        val fr = seen.map { it.fraction }
        assertTrue(fr.all { it in 0.0..1.0 }, "$fr")
        assertTrue(widen.all { it.fraction >= 1 - FitProgress.WIDEN_SHARE - 1e-12 }, "${widen.map { it.fraction }}")
        assertTrue(search.all { it.fraction <= 1 - FitProgress.WIDEN_SHARE + 1e-12 })
        assertEquals("Fitting: peaks only, 9 filters · widening filter 3 of 7 · 1:30 · about 0:30 left",
            FitProgress(FitPhase.WIDEN, FitStructure.PEAKS, 9, 10, 3, 7, fraction = 0.75).text(90_000))
        assertNull(FitProgress(FitPhase.SEARCH, FitStructure.PEAKS, 1, 10, fraction = 0.01).remainingMs(5_000), "no estimate before 5 % is done")
    }

    @Test
    fun `cancel stops the search within one second and nothing is returned`() {
        val ctl = FitControl()
        var failure: Throwable? = null
        var stoppedAt = 0L
        val th = Thread {
            try { fitter().search(c.f, c.measured, c.target, c.range, null, ctl) }
            catch (e: Throwable) { failure = e; stoppedAt = System.nanoTime() }
        }
        th.start()
        Thread.sleep(700)
        val cancelAt = System.nanoTime()
        ctl.cancel()
        th.join(5000)
        assertTrue(failure is FitCancelled, "got $failure")
        assertTrue((stoppedAt - cancelAt) / 1_000_000 < 1000, "took ${(stoppedAt - cancelAt) / 1_000_000} ms to stop")
    }

    @Test
    fun `cancel also works while widening`() {
        val ctl = FitControl()
        val t0 = AtomicLong()
        try {
            fitter().search(c.f, c.measured, c.target, c.range, null, ctl) { p -> if (p.phase == FitPhase.WIDEN && t0.get() == 0L) { t0.set(System.nanoTime()); ctl.cancel() } }
            fail<Unit>("returned a fit")
        } catch (e: FitCancelled) {
            assertTrue((System.nanoTime() - t0.get()) / 1_000_000 < 1000)
        }
    }

    @Test
    fun `use the best fit so far during the search picks from the fits done and skips widening`() {
        val ctl = FitControl()
        val widenReports = java.util.concurrent.atomic.AtomicInteger()
        val s = fitter().search(c.f, c.measured, c.target, c.range, null, ctl) { p ->
            if (p.phase == FitPhase.SEARCH && p.n >= 4) ctl.finishNow()
            if (p.phase == FitPhase.WIDEN) widenReports.incrementAndGet()
        }
        assertValid(s)
        val stop = s.stop!!
        assertTrue(stop.searchedUpToN in 3..6, "searched up to ${stop.searchedUpToN}")
        assertTrue(!stop.byTimeLimit)
        assertTrue(!stop.wideningPartial, "widening should not have started")
        assertEquals(0, widenReports.get())
        assertEquals(s.chosenBeforeBroadQ.bands, s.chosen.bands, "no widening happened")
        assertTrue(s.all.maxOf { it.n } < 10)
        assertEquals("Stopped early: searched up to ${stop.searchedUpToN} filters; widening not done", stop.text())
    }

    @Test
    fun `use the best fit so far during widening keeps what was widened and says partly done`() {
        val ctl = FitControl()
        val s = fitter().search(c.f, c.measured, c.target, c.range, null, ctl) { p -> if (p.phase == FitPhase.WIDEN && p.widenStep == 2) ctl.finishNow() }
        assertValid(s)
        val stop = s.stop!!
        assertTrue(stop.wideningPartial)
        assertEquals(10, s.all.maxOf { it.n }, "the search itself had finished")
        assertTrue(stop.text().endsWith("widening partly done"), stop.text())
        // fewer peaks widened than a full pass: the result is no broader than the full pass
        val full = fitter().search(c.f, c.measured, c.target, c.range)
        assertTrue(s.chosen.bands.sumOf { it.q } >= full.chosen.bands.sumOf { it.q } - 1e-9)
    }

    @Test
    fun `finish now before anything ran still returns a valid result quickly`() {
        val ctl = FitControl().also { it.finishNow() }
        val t0 = System.nanoTime()
        val s = fitter().search(c.f, c.measured, c.target, c.range, null, ctl)
        assertValid(s)
        assertNotNull(s.stop)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 3000)
    }

    @Test
    fun `time limit ends the search like the button, by a fake clock`() {
        val clock = AtomicLong(0)
        val ctl = FitControl(timeLimitMs = 5_000) { clock.get() }
        // every progress report is "a second later"
        val s = fitter().search(c.f, c.measured, c.target, c.range, null, ctl) { clock.addAndGet(1_000) }
        assertValid(s)
        val stop = s.stop!!
        assertTrue(stop.byTimeLimit && ctl.timedOut)
        assertTrue(stop.text().startsWith("Stopped early (time limit): searched up to"), stop.text())
    }

    @Test
    fun `time limit is honoured on the real clock`() {
        val ctl = FitControl(timeLimitMs = 1_000)
        val t0 = System.nanoTime()
        val s = fitter().search(c.f, c.measured, c.target, c.range, null, ctl)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertValid(s)
        assertNotNull(s.stop)
        assertTrue(ms < 1_000 + 2_500, "took $ms ms with a 1 s limit")
        // no limit: wait for the search (the default)
        assertNull(FitControl().timeLimitMs)
    }

    @Test
    fun `a time limit longer than the search changes nothing`() {
        val ctl = FitControl(timeLimitMs = 600_000)
        val a = FitGolden.fingerprint(fitter().search(c.f, c.measured, c.target, c.range, null, ctl))
        assertEquals(FitGolden.sortedBlocks(FitGoldenTest::class.java.getResourceAsStream("/golden-example-room.txt")!!.bufferedReader().readText()), FitGolden.sortedBlocks(a))
    }
}
