package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** v0.2.7: the three fit choices, the toggle, Apply from the selected one, and saved sessions. Host only: no live Music Assistant. */
class FitChoicesEngineTest {
    private val pid = "up_test1"
    private val grid = LogGrid.forSampleRate(48_000)
    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f); val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }
    private fun position(name: String, mlp: Boolean, shift: Double): PositionResult {
        // several modes of different size, so the fewest-filters and most-accurate fits differ
        val base = DoubleArray(grid.size) { i ->
            val f = grid[i]
            -30.0 + resonance(f, 48.0 * (1 + 0.03 * shift), 9.0, 6.0) + resonance(f, 120.0, 5.0, 4.0) + resonance(f, 75.0, 4.0, 7.0) +
                resonance(f, 210.0, 3.0, 5.0) + resonance(f, 2400.0, -4.0, 3.0) - 10 * log10(1 + (30.0 / f).pow(4)) + 0.4 * sin(7.3 * Math.log(f) + shift)
        }
        val sweeps = (0 until 3).map { k ->
            SweepResult(FrequencyResponse(grid, DoubleArray(base.size) { base[it] + 0.15 * sin(3.1 * Math.log(grid[it]) + k + shift) }, DoubleArray(grid.size) { 40.0 }), 48_000, 0, 0.3, 100)
        }
        val sp = SpotAverage.average(sweeps)
        return PositionResult(name, mlp, MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L)
    }
    private val positions = (0 until 3).map { position("Spot ${it + 1}", it == 0, it.toDouble()) }
    private val flat = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)
    private fun fit(s: SessionSettings = flat) = SessionMath.fit(SessionMath.combine(positions, s), s, null)

    private fun session() = SavedSession(
        "20261203-101500-$pid-0001", 1_000L, 1_000L, "v0.2.7-test", 9, pid, "Living Room", "35%", MeasureKind.RAW, SessionStatus.IN_PROGRESS, flat,
        dspDuring = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP), ourIndexDuring = null,
    ).also { it.positions += positions }

    @Test fun `a fit has the three choices and every choice and every picked row keeps the summed EQ at or below 0 dB`() {
        val o = fit()
        assertEquals(SessionMath.OPTION_TIGHT, o.option)
        assertEquals(listOf(SessionMath.OPTION_GOAL, SessionMath.OPTION_ACCURATE), o.alternatives.map { it.option })
        val all = FitChoices.toggle(o) + o.picks.values
        assertTrue(all.size >= 4)
        for (c in all) {
            assertTrue(c.summedEqMaxDb <= 0.0 && EqCurve.maxSummedDb(c.bands, 48_000.0) <= 0.0, "${c.option}: summed EQ above 0 dB")
            assertEquals(c.bands.size, c.optionLabel().let { Regex("(\\d+) filters?").find(it)!!.groupValues[1].toInt() })
        }
        // a picked row is exactly the row's fit
        for ((n, p) in o.picks) { val row = o.searchTable.first { it.n == n }; assertEquals(row.bands, p.bands); assertEquals(row.rmsDb, p.residualRmsDb) }
        assertTrue(o.searchTable.filter { it.n >= 1 }.all { it.bands.size == it.n })
        println("choices: " + FitChoices.toggle(o).joinToString { "${it.optionLabel()} rms %.2f max %+.2f".format(it.residualRmsDb, it.residualMaxDb) })
    }

    @Test fun `no screen text uses the old names`() {
        val o = fit()
        val texts = FitChoices.toggle(o).map { it.optionLabel() } + SessionMath.TOGGLE_OPTIONS.map { SessionMath.optionExplanation(it, 0.3, 1.0, 1.5) } +
            SessionMath.optionText(SessionMath.pickedKey(4), 4, 1.0, 1.5)
        for (t in texts) assertFalse(Regex("strict|relaxed|best", RegexOption.IGNORE_CASE).containsMatchIn(t), t)
        assertEquals("Fewest filters, peaks within 1.5 dB (5 filters)", SessionMath.optionText(SessionMath.OPTION_GOAL, 5, 1.0, 1.5))
        assertEquals("Fewest filters, peaks within 1.0 dB (9 filters)", SessionMath.optionText("chosen", 9, 1.0, 1.5))
        assertEquals("Most accurate (10 filters)", SessionMath.optionText("best", 10, 1.0, 1.5))
        assertEquals("5 filters (picked)", SessionMath.optionText(SessionMath.pickedKey(5), 5, 1.0, 1.5))
    }

    @Test fun `the second limit follows the flatness goal until it is set`() {
        val s = flat.copy(flatnessDb = 2.0)
        assertEquals(2.0, s.peakAllowGoal)
        assertEquals(2.0, SessionMath.fitConfig(s).maxWorseGoalDb)
        assertEquals(1.0, SessionMath.fitConfig(s).maxWorseDb)
        val set = s.copy(peakAllowGoalDb = 0.8, peakAllowDb = 0.5)
        assertEquals(0.8, SessionMath.fitConfig(set).maxWorseGoalDb); assertEquals(0.5, SessionMath.fitConfig(set).maxWorseDb)
        val back = SessionFile.decode(SessionFile.encode(session().also { it.settings = set })).settings
        assertEquals(0.8, back.peakAllowGoalDb); assertEquals(0.5, back.peakAllowDb)
        assertEquals(null, SessionFile.decode(SessionFile.encode(session())).settings.peakAllowGoalDb)
    }

    @Test fun `when both limits give the same filters the compare table shows one column marked as the same result`() {
        val same = fit(flat.copy(peakAllowDb = 1.5, peakAllowGoalDb = 1.5))
        val cols = FitChoices.columns(same)
        val merged = cols.single { it.sameResult }
        assertEquals(listOf(SessionMath.OPTION_TIGHT, SessionMath.OPTION_GOAL), merged.keys)
        assertEquals(FitChoices.toggle(same).map { it.bands }.distinct().size, cols.size)
        // different limits that land on different filters stay as separate columns
        val wide = fit(flat.copy(peakAllowDb = 0.0, peakAllowGoalDb = 6.0))
        val toggle = FitChoices.toggle(wide)
        assertEquals(toggle.map { it.bands }.distinct().size, FitChoices.columns(wide).size)
        println("0 dB vs 6 dB limits: " + toggle.joinToString { "${it.optionLabel()}" })
    }

    @Test fun `the toggle is remembered, drives Apply on a fake Music Assistant and a picked row is not remembered`() {
        val fake = FakeMaServer()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room")
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        val client = MaClient(fake.url, fake.adminToken, fake.httpClient)
        try {
            client.connect()
            val dsp = DspService(client, DspEditor(InMemoryFingerprintStore()), InMemorySnapshotStore())
            val o = fit(flat.copy(peakAllowDb = 0.0, peakAllowGoalDb = 6.0))
            val store = MemoryChoiceStore()
            val state = FitChoiceState(store)
            assertEquals(SessionMath.OPTION_TIGHT, state.last(), "first default")
            assertEquals(o.bands, state.resolve(o).bands)
            for (key in SessionMath.TOGGLE_OPTIONS) {
                state.remember(key)
                assertEquals(key, FitChoiceState(store).last(), "a new screen starts on the last choice")
                val sel = FitChoiceState(store).resolve(o)
                assertEquals(key, sel.option)
                assertEquals(0.0 > 1, ApplyFlow.check(sel.bands, sel.summedEqMaxDb, 48_000.0) != null)
                dsp.applyCorrection(pid, sel.bands.toOurEq(), "apply (${sel.optionLabel()})")
                val written = fake.dsp[pid]!!["filters"]!!.jsonArray.map { it.jsonObject }.first { it["type"]!!.toString().contains("parametric_eq") && it["bands"]!!.jsonArray.size == sel.bands.size && it.toString().contains("\"enabled\"") }
                assertNotNull(written)
                assertEquals(sel.bands.size, written["bands"]!!.jsonArray.size, "the speaker got the ${sel.optionLabel()} filters")
            }
            // a picked row is used for Apply when chosen but not kept as the last choice
            val picked = o.picks.values.first { it.bands.size !in FitChoices.toggle(o).map { t -> t.bands.size } }
            state.remember(picked.option)
            assertEquals(SessionMath.OPTION_GOAL, FitChoiceState(store).last())
            dsp.applyCorrection(pid, picked.bands.toOurEq(), "apply picked")
            val ours = fake.dsp[pid]!!["filters"]!!.jsonArray.map { it.jsonObject }.first { it.toString().contains("parametric_eq") && it["bands"]!!.jsonArray.size == picked.bands.size }
            assertEquals(picked.bands.size, ours["bands"]!!.jsonArray.size)
            // a fit with no such choice (older fit, refine) falls back to itself
            val refine = o.choice("nonexistent")
            assertEquals(null, refine)
        } finally { client.close(); fake.stop() }
    }

    @Test fun `a session records all three fits and the applied option and reads back identically`(@TempDir dir: File) {
        val s = session()
        val store = FileSessionStore(dir)
        val rec = SessionRecorder(store, s)
        val limits = flat.copy(peakAllowDb = 0.0, peakAllowGoalDb = 6.0)
        val o = fit(limits)
        val stored = rec.addFit(FitParams(limits, listOf(0, 1, 2)), o)
        val goal = FitChoices.toggle(o).first { it.option == SessionMath.OPTION_GOAL }
        rec.event(SavedSession.EVENT_APPLY, stored.id, "applied ${goal.optionLabel()}: ${goal.bands.size} bands at filter 2", goal.option)
        val back = store.load(s.id)!!
        val f = back.fits[0]
        assertEquals(listOf(SessionMath.OPTION_TIGHT, SessionMath.OPTION_GOAL, SessionMath.OPTION_ACCURATE), listOf(f) .plus(f.alternatives).map { it.option })
        assertEquals(goal.bands, f.optionFit(SessionMath.OPTION_GOAL).bands)
        assertEquals(SessionMath.OPTION_GOAL, back.events.last().option)
        val sm = SessionFile.summary(SessionFile.encode(back))!!
        assertEquals(SessionMath.OPTION_GOAL, sm.appliedOption)
        assertEquals(goal.optionLabel(), sm.appliedLabel)
        // shown again without fitting: all choices and the pickable rows come back
        val shown = Retune.show(back, f)
        assertEquals(o.picks.keys, shown.picks.keys)
        for (k in SessionMath.TOGGLE_OPTIONS) assertEquals(o.choice(k)!!.bands, shown.choice(k)!!.bands)
        assertEquals(goal.optionLabel(), shown.choice(SessionMath.OPTION_GOAL)!!.optionLabel())
        // the export names the choices in words
        val ex = SessionExport.build(SessionExport.Context("v0.2.7", "", "", null, "", "", ""), back.settings.copy(peakAllowDb = 0.0, peakAllowGoalDb = 6.0), null, null, positions, o, emptyList())
        assertTrue(ex.contains("Fewest filters, peaks within 6.0 dB"), "export carries the names")
        assertFalse(Regex("strict|relaxed", RegexOption.IGNORE_CASE).containsMatchIn(ex))
    }

    @Test fun `a v0_2_6 session with chosen and best reads as the new keys, shows two choices and re-fits to all three`(@TempDir dir: File) {
        val s = session()
        val store = FileSessionStore(dir)
        val rec = SessionRecorder(store, s)
        val o = fit()
        rec.addFit(FitParams(s.settings, listOf(0, 1, 2)), o)
        rec.event(SavedSession.EVENT_APPLY, "fit-1", "applied the chosen fit: 4 bands", SessionMath.OPTION_TIGHT)
        // turn the file into what v0.2.6 wrote: option "chosen", one "alternative" with option "best", no table bands, no peak settings
        val root = V3Compat.asV3Object(SessionFile.encode(store.load(s.id)!!))
        fun stripBands(t: kotlinx.serialization.json.JsonElement?) = JsonArray((t as JsonArray).map { r -> JsonObject(r.jsonObject.filterKeys { it != "bands" }) })
        val fit0 = root["fits"]!!.jsonArray[0].jsonObject
        val acc = fit0["alternatives"]!!.jsonArray.map { it.jsonObject }.first { it["option"]!!.jsonPrimitiveContent() == SessionMath.OPTION_ACCURATE }
        val old = JsonObject(fit0.filterKeys { it != "alternatives" } + mapOf(
            "option" to JsonPrimitive("chosen"), "table" to stripBands(fit0["table"]),
            "alternative" to JsonObject(acc + mapOf("option" to JsonPrimitive("best"), "table" to stripBands(acc["table"])))))
        val events = JsonArray(root["events"]!!.jsonArray.map { e -> JsonObject(e.jsonObject + mapOf("option" to JsonPrimitive("chosen"))) })
        val oldFile = JsonObject(root + mapOf("fits" to JsonArray(listOf(old)), "events" to events,
            "summary" to JsonObject(root["summary"]!!.jsonObject.filterKeys { it != "applied_label" } + mapOf("applied_option" to JsonPrimitive("chosen"))))).toString()
        val back = SessionFile.decode(oldFile)
        val f = back.fits[0]
        assertEquals(SessionMath.OPTION_TIGHT, f.option)
        assertEquals(listOf(SessionMath.OPTION_ACCURATE), f.alternatives.map { it.option })
        assertEquals(SessionMath.OPTION_TIGHT, back.events.last().option, "an old chosen reads as the first-limit fit")
        assertEquals(SessionMath.OPTION_TIGHT, SessionFile.summary(oldFile)!!.appliedOption)
        val shown = Retune.show(back, f)
        assertEquals("Fewest filters, peaks within 1.0 dB (${f.bands.size} filters)", shown.optionLabel())
        assertEquals(listOf(SessionMath.OPTION_ACCURATE, SessionMath.OPTION_TIGHT), FitChoices.toggle(shown).map { it.option })
        assertTrue(shown.picks.isEmpty(), "rows of the old table have no filters to pick")
        // the first-limit fit is the same fit the new code makes with the default limit
        assertEquals(o.bands, shown.bands)
        // re-fitting computes all three and the pickable rows
        val refit = Retune.fit(back, FitParams(back.settings, listOf(0, 1, 2)))
        assertEquals(3, FitChoices.toggle(refit).size)
        assertTrue(refit.picks.isNotEmpty())
    }

    private fun kotlinx.serialization.json.JsonElement.jsonPrimitiveContent() = (this as JsonPrimitive).content
}
