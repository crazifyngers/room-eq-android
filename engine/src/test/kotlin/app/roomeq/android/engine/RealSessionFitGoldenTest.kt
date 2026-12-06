package app.roomeq.android.engine

import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.FitControl
import app.roomeq.android.core.fit.FitOption
import app.roomeq.android.core.fit.FitRange
import app.roomeq.android.core.fit.FitSearchResult
import app.roomeq.android.core.fit.PeqFitter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * v0.3.1 speed work: the fit of the real example sessions in src/test/resources/sessions must give the same filters TO THE LAST BIT as the fitter before the
 * speed changes. The golden files in test resources (fit-golden/) were written by the fitter of main fe7bdb6 (before part 2) with
 * ROOMEQ_GOLDEN_WRITE=<dir>; every number is printed with Double.toString (exact round trip), so any change in any bit fails.
 *  - Examples 1 and 3: session files, fitted the way the app does (SessionMath.fit on Retune.combine, every spot,
 *    the session's own settings), without a time limit so the search always runs to its end.
 *  - Example 4: an old-format export (not readable as a session), so its exported combined curve, target and SNR
 *    are fitted with the core search and the session's fit numbers (the scratch study's input).
 * v0.3.3: the fit range's low edge is now the speaker's measured low-end roll-off (and the high-pass), so the goldens of examples 1 and 3 were
 * rewritten with that range (an intended change at the low end; example 4's core search is unchanged and its golden is the same).
 * ROOMEQ_PERF=1 also prints the wall time of each fit (single and all threads).
 */
class RealSessionFitGoldenTest {

    private fun d(x: Double) = x.toString()
    private fun bands(b: List<Band>) = b.joinToString(" | ") { "${it.type} ${d(it.frequency)} ${d(it.gain)} ${d(it.q)}" }

    private fun outcome(o: FitOutcome): String = buildString {
        append("bands ").append(bands(o.bands)).append('\n')
        append("summed ").append(d(o.summedEqMaxDb)).append(" rms ").append(d(o.residualRmsDb)).append(" max ").append(d(o.residualMaxDb)).append(" min ").append(d(o.residualMinDb)).append('\n')
        append("option ").append(o.option).append(" wrms ").append(d(o.weightedRmsDb)).append('\n')
        for (a in o.alternatives) append("alt ").append(a.option).append(" wrms ").append(d(a.weightedRmsDb)).append(" ").append(bands(a.bands)).append('\n')
        for (r in o.searchTable) append("row ").append(r.structure).append(" n=").append(r.n).append(" wrms ").append(d(r.weightedRmsDb)).append(" max ").append(d(r.maxDb)).append(" ").append(bands(r.bands)).append('\n')
    }

    private fun search(s: FitSearchResult): String = buildString {
        fun o(k: String, x: FitOption) = append(k).append(' ').append(x.structure.name).append(" n=").append(x.n).append(" wrms ").append(d(x.weightedRmsDb))
            .append(" max ").append(d(x.result.residualMaxDb)).append(" summed ").append(d(x.result.summedEqMaxDb)).append(' ').append(bands(x.bands)).append('\n')
        o("chosen", s.chosen); o("beforeBroad", s.chosenBeforeBroadQ); o("best", s.best); o("goal", s.chosenGoal); o("goalBeforeBroad", s.chosenGoalBeforeBroadQ)
        for (x in s.all) o("all", x)
    }

    /**
     * v0.3.1 (part 3): the built-in "Harman 2013" became the consensus approximation (an intended change of results).
     * These goldens pin the SPEED changes, so they fit with the curve they were written with: the pre-0.3.1 Harman, kept here only for that.
     */
    private val harmanBefore031 = object : app.roomeq.android.core.target.TargetCurve {
        private val ls = Band(app.roomeq.android.core.fit.BandType.LOW_SHELF, 105.0, 6.6, 0.7071)
        private val hs = Band(app.roomeq.android.core.fit.BandType.HIGH_SHELF, 2500.0, -2.4, 0.7071)
        override val name = "Harman 2013"
        override val notes = "pre-0.3.1"
        private val sampleRate = 48_000.0
        override fun db(frequencyHz: Double) = app.roomeq.android.core.fit.Biquad.magnitudeDb(ls, kotlin.math.min(frequencyHz, sampleRate / 2 * 0.999), sampleRate) +
            app.roomeq.android.core.fit.Biquad.magnitudeDb(hs, kotlin.math.min(frequencyHz, sampleRate / 2 * 0.999), sampleRate)
    }

    private fun exampleRoom(name: String, newHarman: Boolean = false): String? {
        val s = Fixtures.session(name) ?: return null
        val st = if (!newHarman && s.settings.target.name == "Harman 2013") s.settings.copy(target = harmanBefore031) else s.settings
        val p = FitParams(st, s.positions.indices.toList())
        return outcome(SessionMath.fit(Retune.combine(s, p), st, s.micCal, FitControl(null)))
    }

    private fun pairs(a: JsonElement): Pair<DoubleArray, DoubleArray> {
        val l = a.jsonArray
        return DoubleArray(l.size) { l[it].jsonArray[0].jsonPrimitive.double } to DoubleArray(l.size) { l[it].jsonArray[1].jsonPrimitive.double }
    }

    private fun legacyInput(): (() -> FitSearchResult)? {
        val text = Fixtures.text("example-room-4-legacy.json") ?: return null
        val r = Json.parseToJsonElement(text).jsonObject["result"]!!.jsonObject
        val (hz, lvl) = pairs(r["combined"]!!); val (_, target) = pairs(r["target"]!!); val (_, snr) = pairs(r["combined_snr_db"]!!)
        val excl = BooleanArray(hz.size) { snr[it] < 10.0 }
        val cfg = app.roomeq.android.core.fit.FitConfig(sampleRate = 48_000.0, maxFilters = 10, maxBoostDb = 5.0, flatnessDb = 1.5, shelfMaxCutDb = 15.0, shelfMaxBoostDb = 5.0, rmsToleranceDb = 0.3, maxWorseDb = 1.0, maxWorseGoalDb = 1.5)
        return { PeqFitter(cfg, SessionMath.smootherFor(1.0)).search(hz, lvl, target, FitRange(40.0, 20_000.0), excl, null, null) }
    }

    private fun check(case: String, text: String?) {
        assumeTrue(text != null, "fixture for $case is not here")
        System.getenv("ROOMEQ_GOLDEN_WRITE")?.let { File(it).mkdirs(); File(it, "$case.txt").writeText(text!!); return }
        val golden = javaClass.getResourceAsStream("/fit-golden/$case.txt")?.bufferedReader()?.readText()
        assertEquals(golden, text, "$case: the fit is not bit-identical to the fitter before the v0.3.1 speed changes")
    }

    @Test fun `Example 1 fit is bit-identical`() = check("example-room-1", exampleRoom("example-room-1.json"))
    @Test fun `Example 3 fit is bit-identical`() = check("example-room-3", exampleRoom("example-room-3.json"))
    /** The intended change: with the consensus Harman the same session gives other filters (the golden above is the old target's). */
    @Test fun `the example 1 session with the consensus Harman target fits differently`() {
        val old = exampleRoom("example-room-1.json") ?: return
        val new = exampleRoom("example-room-1.json", newHarman = true)!!
        org.junit.jupiter.api.Assertions.assertNotEquals(old, new)
        println("consensus Harman, example 1 session: " + new.lineSequence().first())
    }
    @Test fun `Example 4 fit is bit-identical`() = check("example-room-4-legacy", legacyInput()?.let { search(it()) })

    /** ROOMEQ_PERF=1: wall time of the Speaker 2 fit and the example 1 fit, 1 warm-up then 3 runs each; the thread count is the JVM's. */
    @Test fun `fit timing (ROOMEQ_PERF)`() {
        assumeTrue(System.getenv("ROOMEQ_PERF") != null)
        val runs = listOfNotNull(
            legacyInput()?.let { "legacy" to { search(it()); Unit } },
            Fixtures.text("example-room-1.json")?.let { "example-room-1" to { exampleRoom("example-room-1.json"); Unit } },
        )
        for ((n, run) in runs) {
            run()
            val t = (1..3).map { val t0 = System.nanoTime(); run(); (System.nanoTime() - t0) / 1_000_000 }
            println("PERF fit $n cores=${Runtime.getRuntime().availableProcessors()} wall ms ${t.joinToString()} (median ${t.sorted()[1]})")
        }
        // the progress estimate against the real time: (elapsed share, reported fraction) at each report of the example 1 fit
        val s = Fixtures.session("example-room-1.json") ?: return
        val c = Retune.combine(s, FitParams(s.settings, s.positions.indices.toList()))
        val seen = ArrayList<Pair<Long, Double>>(); val t0 = System.nanoTime()
        SessionMath.fit(c, s.settings, s.micCal, FitControl(null)) { p -> synchronized(seen) { seen += (System.nanoTime() - t0) / 1_000_000 to p.fraction } }
        val total = (System.nanoTime() - t0) / 1_000_000.0
        println("PERF progress example-room-1: total ${total.toLong()} ms; (time share, reported fraction): " + seen.joinToString { "%.2f/%.2f".format(it.first / total, it.second) })
    }
}
