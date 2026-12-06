package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.OtherEqMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * v0.3.1 stereo model and the fit / apply fixes, without measuring: side check, level difference and trim, the per-side EQ in Music Assistant's
 * filter, 20 bands per side, the applied state, old files, curve names, the chosen choice written by Apply and in the export, the high-pass note.
 */
class StereoModelTest {
    private val pid = "player-1"
    private val grid = LogGrid.forSampleRate(48_000)
    private val flat = SessionSettings(pid, "Speaker 1", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)

    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f); val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }

    private fun spot(name: String, side: Side?, levelDb: Double = -30.0, mode: Double = 48.0, shape: Double = 0.0): PositionResult {
        val base = DoubleArray(grid.size) { i ->
            val f = grid[i]
            levelDb + resonance(f, mode, 9.0, 6.0) + resonance(f, 2400.0, -4.0 + shape, 3.0) - 10 * log10(1 + (30.0 / f).pow(4))
        }
        val sweeps = (0 until 3).map { SweepResult(FrequencyResponse(grid, base.copyOf(), DoubleArray(grid.size) { 40.0 }), 48_000, 0, 0.3, 100) }
        val sp = SpotAverage.average(sweeps)
        return PositionResult(name, name.endsWith("1"), MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L, side = side)
    }

    private fun session(s: SessionSettings = flat) =
        SavedSession("20261205-120000-$pid-0001", 1_000L, 1_000L, "v0.3.1-test", 22, pid, "Speaker 1", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, s)

    // ------------------------------------------------------------------ fake MA for the writes
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val editor = DspEditor(InMemoryFingerprintStore())
    private lateinit var dsp: DspService

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.validateLikeMa = true; fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Speaker 1", volume = 40)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000); conn.connected()
        dsp = DspService(conn, editor, InMemorySnapshotStore())
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun peaks(n: Int, gain: Double = -3.0) = (0 until n).map { i -> Band(BandType.PEAK, 30.0 * 500.0.pow(i / (n - 1.0)), gain - 0.05 * i, 2.0) }

    // ------------------------------------------------------------------ channel plan, old files

    @Test fun `mono, left and right players need no question`() {
        for (v in listOf("mono", "left", "right")) {
            val p = ChannelPlan.of(v, null)
            assertEquals(ChannelMode.MONO, p.mode); assertFalse(p.needsLayout); assertTrue(p.ready)
        }
        assertEquals(listOf("Speaker channels: Mono (Music Assistant setting)"), ChannelPlan.of("mono", null).facts())
        assertEquals(ChannelMode.COMBINED, ChannelPlan.of("stereo", SpeakerLayout.ONE).mode)
        assertTrue(ChannelPlan.of(null, null).needsLayout, "not reported = MA's default, stereo")
    }

    @Test fun `a session file from before 0_3_1 opens as mono, or combined when MA said stereo`() {
        val s = session().also { it.positions += spot("Spot 1", null) }
        val text = SessionFile.encode(s)
        val old = Json.parseToJsonElement(text).jsonObject.let { o -> JsonObject(o - "channel_mode") }
        assertEquals(ChannelMode.MONO, SessionFile.decode(old.toString()).channelMode)
        val oldStereo = JsonObject(old + ("output_channels" to kotlinx.serialization.json.JsonPrimitive("stereo")))
        assertEquals(ChannelMode.COMBINED, SessionFile.decode(oldStereo.toString()).channelMode)
        assertNull(SessionFile.decode(old.toString()).positions[0].side)
    }

    // ------------------------------------------------------------------ side check, level difference, trim

    @Test fun `a silent side is reported, two identical sides are reported, different sides are not`() {
        val l = spot("Spot 1", Side.L)
        assertEquals(SideCheck.Kind.SILENT_SIDE, SideCheck.judge(l, spot("Spot 1", Side.R, levelDb = -60.0), null).kind)
        assertEquals(Side.R, SideCheck.judge(l, spot("Spot 1", Side.R, levelDb = -60.0), null).quietSide)
        assertEquals(Side.L, SideCheck.judge(spot("Spot 1", Side.L, levelDb = -60.0), spot("Spot 1", Side.R), null).quietSide)
        val same = SideCheck.judge(l, spot("Spot 1", Side.R, levelDb = -30.3), 0.4)
        assertEquals(SideCheck.Kind.SAME, same.kind); assertTrue(same.text()!!.contains("Combined is enough"))
        assertEquals(SideCheck.Kind.NONE, SideCheck.judge(l, spot("Spot 1", Side.R, shape = 6.0), 0.4).kind, "a 6 dB shape difference is two sides")
        assertEquals(SideCheck.Kind.NONE, SideCheck.judge(l, spot("Spot 1", Side.R, levelDb = -33.0), 0.4).kind, "3 dB apart is not the same")
    }

    @Test fun `the level difference and its trim are offered only when every spot agrees`() {
        val left = (1..3).map { spot("Spot $it", Side.L) }
        val quieterRight = listOf(-1.7, -1.9, -2.1).mapIndexed { i, d -> spot("Spot ${i + 1}", Side.R, levelDb = -30.0 + d) }
        val d = SideLevelDifference.of(left, quieterRight)!!
        assertTrue(d.supported); assertEquals(-1.9, d.meanDb, 0.05)
        assertTrue(d.text().startsWith("Right is 1.9"), d.text())
        assertEquals(-1.9, d.trimDb()[Side.L]!!, 0.05); assertEquals(0.0, d.trimDb()[Side.R]!!)
        val mixed = listOf(-1.0, 0.8, -0.9).mapIndexed { i, x -> spot("Spot ${i + 1}", Side.R, levelDb = -30.0 + x) }
        assertFalse(SideLevelDifference.of(left, mixed)!!.supported, "the sign changes between spots")
        assertEquals(SideLevelDifference.MATCHED_TEXT, SideLevelDifference.of(left, mixed)!!.text())
        val tiny = listOf(-0.3, -0.35, -0.3).mapIndexed { i, x -> spot("Spot ${i + 1}", Side.R, levelDb = -30.0 + x) }
        assertFalse(SideLevelDifference.of(left, tiny)!!.supported, "under 0.5 dB")
    }

    @Test fun `the trim goes into the fit when asked for, and the louder side is lowered`() {
        val st = flat.copy(matchSideLevels = true)
        val s = session(st).also { it.channelMode = ChannelMode.INDIVIDUAL }
        for (i in 1..3) { s.positions += spot("Spot $i", Side.L); s.positions += spot("Spot $i", Side.R, levelDb = -32.0) }
        val so = Retune.fitSides(s, FitParams(st, s.positions.indices.toList()))
        assertEquals(-2.0, so.gainDb[Side.L]!!, 0.05); assertEquals(0.0, so.gainDb[Side.R]!!)
        val f = Retune.toStoredStereo("fit-1", 2_000L, so)
        val eq = f.eqFor(f.option)
        val ours = eq.toOurEq()
        // Music Assistant helpers/dsp.py:96-98: per side total = preamp + per_channel_preamp[side]
        assertEquals(-2.0, ours.totalGainDb("FL"), 0.05); assertEquals(0.0, ours.totalGainDb("FR"), 1e-12)
        assertTrue(ApplyFlow.check(eq, 48_000.0) == null)
        assertTrue(eq.summedMaxDb(48_000.0).values.all { it <= 0.0 })
        // without the switch no trim
        val so2 = Retune.fitSides(s, FitParams(flat, s.positions.indices.toList()))
        assertTrue(so2.gainDb.isEmpty())
    }

    // ------------------------------------------------------------------ 20 bands per side, band counts, undo

    @Test fun `twenty left and twenty right bands are applied, read back and undone`() {
        val eq = AppEq(peaks(20), peaks(20, -2.0))
        val rb = ApplyFlow.apply(conn, dsp, editor, pid, "Speaker 1", eq, "apply 20+20", 48_000.0)
        assertEquals(40, editor.filters(conn.getDsp(pid))[rb.filterIndex].jsonObject["bands"]!!.jsonArray.size)
        assertTrue(appEqEquivalent(rb.eq, eq))
        // a mono 20-band fit after it replaces it (same filter), then undo twice gets back to 20+20 and then to the start
        ApplyFlow.apply(conn, dsp, editor, pid, "Speaker 1", AppEq(peaks(20)), "apply 20 mono", 48_000.0)
        val live = conn.getDsp(pid)
        assertEquals(rb.filterIndex, editor.locate(pid, live))
        assertTrue(AppEq.fromFilter(editor.filters(live)[rb.filterIndex].jsonObject)!!.let { !it.stereo && it.bands.size == 20 })
        dsp.undo(pid)
        assertTrue(appEqEquivalent(AppEq.fromFilter(editor.filters(conn.getDsp(pid))[editor.locate(pid, conn.getDsp(pid))!!].jsonObject)!!, eq))
        dsp.undo(pid)
        assertNull(editor.locate(pid, conn.getDsp(pid)))
        assertEquals(FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)["filters"], conn.getDsp(pid)["filters"])
    }

    @Test fun `the fitter takes up to 20 filters per channel and no more`() {
        assertThrows(IllegalArgumentException::class.java) { flat.copy(maxFilters = 21) }
        assertEquals(20, flat.copy(maxFilters = 20).maxFilters)
        assertEquals(20, SessionMath.fitConfig(flat.copy(maxFilters = 20)).maxFilters)
        assertEquals(10, flat.maxFilters, "default 10")
    }

    @Test fun `a side whose bands sum above 0 dB is refused before anything is written`() {
        val hot = AppEq(peaks(3), listOf(Band(BandType.PEAK, 100.0, 2.0, 1.0)))
        assertTrue(ApplyFlow.check(hot, 48_000.0)!!.contains("right side"))
        assertThrows(IllegalStateException::class.java) { ApplyFlow.apply(conn, dsp, editor, pid, "Speaker 1", hot, "hot", 48_000.0) }
        assertTrue(fake.commandsReceived("config/players/dsp/save").isEmpty())
    }

    // ------------------------------------------------------------------ applied state

    @Test fun `applied state lists exactly what differs`() {
        val eq = AppEq(peaks(6))
        val none = AppliedState.compare(editor, pid, conn.getDsp(pid), eq, null, OtherEqMode.KEEP, null)
        assertFalse(none.applied); assertEquals(ApplyChange.Kind.NOT_ON_SPEAKER, none.changes.single().kind)
        ApplyFlow.apply(conn, dsp, editor, pid, "Speaker 1", eq, "apply", 48_000.0)
        val on = AppliedState.compare(editor, pid, conn.getDsp(pid), eq, null, OtherEqMode.KEEP, 1_796_500_000_000L)
        assertTrue(on.applied); assertTrue(on.buttonText(java.util.TimeZone.getTimeZone("UTC")).startsWith("Applied \u00B7 "))
        // other bands, a high-pass and other EQ switched off in the session: three changes
        val hp = HighPass(24, 40.0)
        val diff = AppliedState.compare(editor, pid, conn.getDsp(pid), AppEq(peaks(8)), hp, OtherEqMode.OFF, null)
        assertEquals(setOf(ApplyChange.Kind.BANDS, ApplyChange.Kind.HIGH_PASS, ApplyChange.Kind.OTHER_EQ), diff.changes.map { it.kind }.toSet(), diff.changes.joinToString { it.text })
        assertTrue(diff.changes.first { it.kind == ApplyChange.Kind.BANDS }.text.startsWith("Filters: 6 filters \u2192 8 filters"))
        assertTrue(diff.needsConditions)
        // Apply with the conditions: afterwards the same comparison says Applied
        ApplyFlow.apply(conn, dsp, editor, pid, "Speaker 1", AppEq(peaks(8)), "apply with conditions", 48_000.0, ApplyConditions(hp, OtherEqMode.OFF))
        assertTrue(AppliedState.compare(editor, pid, conn.getDsp(pid), AppEq(peaks(8)), hp, OtherEqMode.OFF, null).applied)
        // mono -> stereo is named as such
        val st = AppliedState.compare(editor, pid, conn.getDsp(pid), AppEq(peaks(4), peaks(5)), hp, OtherEqMode.OFF, null)
        assertTrue(st.changes.single().text.contains("left 4 filters, right 5 filters"), st.changes.single().text)
    }

    // ------------------------------------------------------------------ chosen choice = written bands

    @Test fun `Apply writes the choice the user picked and the export records exactly those bands`() {
        val s = session().also { for (i in 1..3) it.positions += spot("Spot $i", null, mode = 48.0 + i) }
        val c = s.addCurve(flat, 2_000L)
        val o = Retune.fit(s, FitParams(flat, s.positions.indices.toList()))
        val f = Retune.toStored("fit-1", 3_000L, FitParams(flat, s.positions.indices.toList()), o)
        s.addFit(f, c.id)
        s.choose(f.id, SessionMath.OPTION_ACCURATE)
        val picked = s.eqOf(c.id)!!
        assertTrue(bandsEquivalentOrSame(picked.bands, f.optionFit(SessionMath.OPTION_ACCURATE).bands))
        val rb = ApplyFlow.apply(conn, dsp, editor, pid, "Speaker 1", picked, "apply accurate", 48_000.0)
        assertTrue(bandsEquivalent(rb.stored, f.optionFit(SessionMath.OPTION_ACCURATE).bands), "the speaker holds the accurate bands")
        s.events += SessionEvent(4_000L, SavedSession.EVENT_APPLY, f.id, "applied", SessionMath.OPTION_ACCURATE)
        // the user looks at another choice afterwards: the export still says what was applied, and what is chosen now
        s.choose(f.id, SessionMath.OPTION_TIGHT)
        val tree = SessionExport.tree(s)
        val cj = tree["curves"]!!.jsonArray[0].jsonObject
        val la = cj["last_apply"]!!.jsonObject
        assertEquals(SessionMath.OPTION_ACCURATE, la["option"]!!.jsonPrimitive.content)
        assertEquals(f.optionFit(SessionMath.OPTION_ACCURATE).bands.size, la["applied_filters"]!!.jsonPrimitive.content.toInt())
        val fj = cj["fits"]!!.jsonArray[0].jsonObject
        assertEquals(SessionMath.OPTION_TIGHT, fj["chosen_option"]!!.jsonPrimitive.content)
        assertEquals(f.optionFit(SessionMath.OPTION_TIGHT).bands.size, fj["chosen_filters"]!!.jsonPrimitive.content.toInt())
        // a picked row: Apply writes exactly the table row's bands
        val row = f.table.firstOrNull { it.n >= 1 && it.bands.size == it.n }
        if (row != null) assertTrue(bandsEquivalent(f.optionBands(SessionMath.pickedKey(row.n)), row.bands))
    }

    private fun bandsEquivalentOrSame(a: List<Band>, b: List<Band>) = bandsEquivalent(a, b)

    // ------------------------------------------------------------------ names (231.3), notes (231.4)

    @Test fun `curves of the same target get the differing setting or a number, and can be renamed`() {
        val s = session().also { it.positions += spot("Spot 1", null) }
        val h = flat.copy(target = BuiltInTargets.harman2013(48_000.0))
        val c1 = s.addCurve(h.copy(maxBoostDb = 3.0), 1L); val c2 = s.addCurve(h.copy(maxBoostDb = 5.0), 2L)
        assertEquals("Harman 2013 \u00B7 boost 3\u00A0dB", s.displayName(c1))
        assertEquals("Harman 2013 \u00B7 boost 5\u00A0dB", s.displayName(c2))
        val c3 = s.addCurve(flat, 3L); val c4 = s.addCurve(flat, 4L)
        assertEquals("Flat", s.displayName(c3)); assertEquals("Flat \u00B7 2", s.displayName(c4))
        s.renameCurve(c4.id, "Late night")
        assertEquals("Late night", s.displayName(c4)); assertEquals("Flat", c4.name, "the stored name stays")
        val back = SessionFile.decode(SessionFile.encode(s))
        assertEquals("Late night", back.displayName(back.curve(c4.id)!!))
        s.renameCurve(c4.id, "  "); assertEquals("Flat \u00B7 2", s.displayName(c4), "blank = the automatic name again")
    }

    @Test fun `the high-pass note is in the notes once, also after the fit is shown again from the file`() {
        val st = flat.copy(highPass = HighPass(24, 40.0))
        val s = session(st).also { for (i in 1..2) it.positions += spot("Spot $i", null) }
        val p = FitParams(st, listOf(0, 1))
        val o = Retune.fit(s, p)
        val note = { n: List<String> -> n.count { it.contains("was on for every sweep") } }
        assertEquals(1, note(o.notes))
        val f = Retune.toStored("fit-1", 1L, p, o); s.addFit(f)
        val again = Retune.show(s, f)
        assertEquals(1, note(again.notes), again.notes.toString())
        assertEquals(1, note(Retune.show(s, SessionFile.decode(SessionFile.encode(s)).fits[0]).notes))
        // a stored fit that already has it twice (saved by 0.3.0.1) shows it once
        val twice = StoredFit(f.id, f.atMs, f.kind, f.params, f.bands, f.previousBands, f.summedEqMaxDb, f.fitLowHz, f.fitHighHz, f.residualRmsDb, f.residualMaxDb,
            f.residualMinDb, f.notes + f.notes.filter { it.contains("was on for every sweep") }, f.warnings, f.apo, f.calibrated, f.option)
        assertEquals(1, note(Retune.show(s, twice).notes))
        assertNotEquals(0, again.notes.size)
    }
}
