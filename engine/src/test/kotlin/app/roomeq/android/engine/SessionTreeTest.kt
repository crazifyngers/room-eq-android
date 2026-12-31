package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** Session tree: curves after the sweeps, refine per curve, applied node, v4 file and the v3 migration, max boost, session-level compression. */
class SessionTreeTest {
    private val pid = "up_test1"
    private val grid = LogGrid.forSampleRate(48_000)
    private val flat = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)
    private val harman = flat.copy(target = BuiltInTargets.harman2013(48_000.0))

    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f)
        val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }

    private fun spot(name: String, mlp: Boolean, shift: Double, dipDb: Double = -4.0): PositionResult {
        val base = DoubleArray(grid.size) { i ->
            val f = grid[i]
            -30.0 + resonance(f, 48.0 * (1 + 0.03 * shift), 9.0, 6.0) + resonance(f, 120.0, 5.0, 4.0) + resonance(f, 2400.0, dipDb, 3.0) - 10 * log10(1 + (30.0 / f).pow(4))
        }
        val sweeps = (0 until 3).map { SweepResult(FrequencyResponse(grid, base.copyOf(), DoubleArray(grid.size) { 40.0 }), 48_000, 0, 0.3, 100) }
        val sp = SpotAverage.average(sweeps)
        return PositionResult(name, mlp, MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L)
    }

    private fun positions(n: Int = 2, dip: Double = -4.0) = (0 until n).map { spot("Spot ${it + 1}${if (it == 0) " (MLP)" else ""}", it == 0, it.toDouble(), dip) }

    private fun session(kind: MeasureKind = MeasureKind.RAW, s: SessionSettings = flat, pos: List<PositionResult> = positions()) =
        SavedSession("20261204-101500-$pid-0001", 1_000L, 1_000L, "v0.2.9-test", 19, pid, "Living Room", "32", kind, SessionStatus.IN_PROGRESS, s).also { it.positions += pos }

    /** One real fit, reused (stored under other settings) so the tree tests do not fit over and over. */
    private val pos = positions()
    private val outcome by lazy { SessionMath.fit(SessionMath.combine(pos, flat), flat, null) }

    private fun fit(s: SavedSession, settings: SessionSettings, curveId: String? = null, passId: String? = null): StoredFit {
        val f = Retune.toStored("fit-" + (s.fits.size + 1), 2_000L + s.fits.size, FitParams(settings, listOf(0, 1), passId), outcome)
        s.addFit(f, curveId)
        return f
    }

    private fun apply(s: SavedSession, f: StoredFit) { s.events += SessionEvent(3_000L + s.events.size, SavedSession.EVENT_APPLY, f.id, "applied x: 5 filters", f.option); s.choose(f.id, f.option) }
    private fun undo(s: SavedSession) { s.events += SessionEvent(3_000L + s.events.size, SavedSession.EVENT_UNDO, null, "undone") }

    // ------------------------------------------------------------------ tree operations

    @Test fun `a session has no target to start with and no curve until one is added`() {
        val s = session(pos = emptyList())
        assertTrue(s.curves.isEmpty())
        assertTrue(s.conditionsEditable)
        // the settings of a session carry no required target: one can be made without it
        val bare = SessionSettings(pid, "Living Room")
        assertNotNull(bare.target)
    }

    @Test fun `add a curve, fit it, and the fits land on their own curve`() {
        val s = session()
        val c1 = s.addCurve(flat, 10L)
        val c2 = s.addCurve(harman, 11L)
        assertEquals(listOf("curve-1", "curve-2"), s.curves.map { it.id })
        val f1 = fit(s, flat, c1.id); val f2 = fit(s, harman, c2.id); val f3 = fit(s, harman, c2.id)
        assertEquals(listOf(f1.id), s.fitsOf(c1.id).map { it.id })
        assertEquals(listOf(f2.id, f3.id), s.fitsOf(c2.id).map { it.id })
        assertEquals("Harman", c2.targetName)
        // a fit made by a screen that knows nothing about curves goes to the curve of its target (here: c2 again, not a third one)
        val f4 = Retune.toStored("fit-4", 9L, FitParams(harman, listOf(0)), outcome).also { s.fits += it }
        s.syncTree()
        assertEquals(c2.id, f4.nodeId)
        assertEquals(2, s.curves.size)
        // and one for a new target makes a new curve
        val other = Retune.toStored("fit-5", 9L, FitParams(flat.copy(target = BuiltInTargets.oliveToole()), listOf(0)), outcome).also { s.fits += it }
        s.syncTree()
        assertEquals(3, s.curves.size); assertEquals("curve-3", other.nodeId)
    }

    @Test fun `apply marks the applied node and undo restores the one applied before`() {
        val s = session()
        val c1 = s.addCurve(flat, 10L); val c2 = s.addCurve(harman, 11L)
        val f1 = fit(s, flat, c1.id); val f2 = fit(s, harman, c2.id)
        assertNull(s.appliedNodeId)
        apply(s, f1)
        assertEquals(c1.id, s.appliedNodeId); assertEquals(c1.id, s.appliedCurveId)
        apply(s, f2)
        assertEquals(c2.id, s.appliedNodeId)
        assertEquals(f2.id, c2.chosenFitId)
        undo(s)
        assertEquals(c1.id, s.appliedNodeId, "undo of the second apply puts the first curve's EQ back on the speaker")
        undo(s)
        assertNull(s.appliedNodeId)
        undo(s)   // an extra undo does nothing
        assertNull(s.appliedNodeId)
    }

    @Test fun `refine adds a pass under its own curve, passes chain, and the next refine uses the newest pass`() {
        val s = session()
        val c1 = s.addCurve(flat, 10L); val c2 = s.addCurve(harman, 11L)
        val f1 = fit(s, flat, c1.id); val f2 = fit(s, harman, c2.id)
        apply(s, f2)
        val curveEq = s.currentBandsOf(c2.id)
        val p1 = s.addRefinePass(c2.id, 20L, positions(2))
        assertEquals(c2.id, p1.curveId)
        assertEquals(curveEq, p1.appliedBands, "the pass was measured with the curve's EQ on")
        assertTrue(s.passesOf(c1.id).isEmpty())
        // refit of the pass, applied: the node on the speaker is now the pass
        val rf = fit(s, harman, passId = p1.id)
        assertEquals(p1.id, rf.nodeId)
        apply(s, rf)
        assertEquals(p1.id, s.appliedNodeId); assertEquals(c2.id, s.appliedCurveId)
        // refining again refines the newest pass: its EQ is what was on, the pass chains after the first
        val p2 = s.addRefinePass(c2.id, 30L, positions(1))
        assertEquals(s.bandsOf(p1.id), p2.appliedBands, "the newest node of the curve is the first pass: its EQ is what the next refine measures with")
        assertEquals(listOf(p1.id, p2.id), s.passesOf(c2.id).map { it.id })
        assertEquals(p2.id, s.latestNode(c2.id)!!.id)
        // undo goes back to the curve's own EQ (applied before the pass)
        undo(s)
        assertEquals(c2.id, s.appliedNodeId)
        assertNotNull(f1)
    }

    @Test fun `a refine needs a fit on the curve and a new curve cannot branch from a refine pass`() {
        val s = session()
        val c = s.addCurve(flat, 10L)
        assertThrows(IllegalStateException::class.java) { s.addRefinePass(c.id, 20L, positions(1)) }   // no fit yet
        val f = fit(s, flat, c.id); apply(s, f)
        val p = s.addRefinePass(c.id, 20L, positions(1))
        val e = assertThrows(IllegalArgumentException::class.java) { s.addCurve(harman, 21L, parentNodeId = p.id) }
        assertEquals(SessionTree.REFINE_BRANCH_MESSAGE, e.message)
        assertEquals(1, s.curves.size)
        // from the raw sweeps it is fine
        s.addCurve(harman, 22L, parentNodeId = SessionTree.ROOT)
        assertEquals(2, s.curves.size)
        assertThrows(IllegalArgumentException::class.java) { s.addCurve(harman, 23L, parentNodeId = "nope") }
    }

    @Test fun `a legacy refine session keeps its one curve and takes no new branch or refine pass`() {
        val s = session(MeasureKind.REFINE)
        s.currentBands = outcome.bands
        val f = fit(s, flat)
        assertEquals(1, s.curves.size); assertTrue(s.curves[0].legacy)
        apply(s, f)
        assertEquals("curve-1", s.appliedNodeId)
        assertThrows(IllegalStateException::class.java) { s.addCurve(harman, 5L) }
        assertThrows(IllegalStateException::class.java) { s.addRefinePass("curve-1", 6L, positions(1)) }
    }

    @Test fun `conditions are editable only before the first spot`() {
        assertTrue(session(pos = emptyList()).conditionsEditable)
        assertFalse(session().conditionsEditable)
    }

    // ------------------------------------------------------------------ refine: same conditions

    @Test fun `refine condition check names what differs and what restoring means`() {
        val s = session(s = flat.copy(highPass = HighPass(24, 30.0), otherEq = OtherEqMode.OFF))
        assertTrue(RefineConditions.check(s, LiveConditions(32, HighPass(24, 30.0), 0)).ok)
        val bad = RefineConditions.check(s, LiveConditions(40, null, 2))
        assertFalse(bad.ok)
        assertEquals(setOf(ConditionMismatch.Kind.VOLUME, ConditionMismatch.Kind.HIGH_PASS, ConditionMismatch.Kind.OTHER_EQ), bad.mismatches.map { it.what }.toSet())
        assertEquals(ConditionMismatch.Restore.Volume(32), bad.mismatches.first { it.what == ConditionMismatch.Kind.VOLUME }.restore)
        assertEquals(ConditionMismatch.Restore.HighPassSetting(HighPass(24, 30.0)), bad.mismatches.first { it.what == ConditionMismatch.Kind.HIGH_PASS }.restore)
        assertEquals(ConditionMismatch.Restore.OtherEqOff, bad.mismatches.first { it.what == ConditionMismatch.Kind.OTHER_EQ }.restore)
        assertTrue(bad.message()!!.contains("40") && bad.message()!!.contains("Restore"))
        // a speaker that cannot be read is not "the same"
        assertFalse(RefineConditions.check(s, LiveConditions(null, HighPass(24, 30.0), null)).ok)
        // other EQ kept in the session: filters that are on are what was measured
        val keep = session(s = flat.copy(otherEq = OtherEqMode.KEEP))
        assertTrue(RefineConditions.check(keep, LiveConditions(32, null, 3)).ok)
    }

    // ------------------------------------------------------------------ max boost

    @Test fun `max boost is a fit setting, default 3 dB, any positive value`() {
        assertEquals(3.0, flat.maxBoostDb)
        assertEquals(12.0, flat.copy(maxBoostDb = 12.0).maxBoostDb)
        assertEquals(40.0, flat.copy(maxBoostDb = 40.0).maxBoostDb)
        assertThrows(IllegalArgumentException::class.java) { flat.copy(maxBoostDb = 0.0) }
        assertThrows(IllegalArgumentException::class.java) { flat.copy(maxBoostDb = -1.0) }
        assertEquals(12.0, SessionMath.fitConfig(flat.copy(maxBoostDb = 12.0)).maxBoostDb)
        assertEquals(3.0, SessionMath.fitConfig(flat).maxBoostDb)
        assertEquals(1.0, SessionMath.fitConfig(flat.copy(maxBoostDb = 1.0)).shelfMaxBoostDb, "a shelf never boosts more than the filter limit")
    }

    @Test fun `the combined EQ stays at or below 0 dB with a large boost and every filter obeys its limit`() {
        val deep = positions(2, dip = -12.0)
        for (limit in listOf(3.0, 12.0, 30.0)) {
            val st = flat.copy(maxBoostDb = limit, shelfMaxBoostDb = 3.0)
            val o = SessionMath.fit(SessionMath.combine(deep, st), st, null)
            assertTrue(o.summedEqMaxDb <= 0.0, "limit $limit: summed EQ max ${o.summedEqMaxDb}")
            assertTrue(EqCurve.maxSummedDb(o.bands, 48_000.0) <= 0.0)
            assertTrue(o.bands.all { it.gain <= limit + 1e-6 }, "limit $limit: gains ${o.bands.map { it.gain }}")
            assertEquals(limit, o.maxBoostDb, "the fit summary shows the limit it used")
            o.alternatives.forEach { assertTrue(it.summedEqMaxDb <= 0.0) }
            // the boost ringing limit stays: a boosting peak filter's ringing time is capped (Q <= f * 0.5 s / 2.2)
            o.bands.filter { it.gain > 0 && it.type == app.roomeq.android.core.fit.BandType.PEAK }.forEach { b -> assertTrue(b.q <= b.frequency * 0.5 / 2.2 + 1e-6, "ringing: $b") }
        }
    }

    @Test fun `max boost survives the file and the export`(@TempDir dir: File) {
        val s = session(s = flat.copy(maxBoostDb = 7.5))
        val c = s.addCurve(s.settings, 1L); fit(s, s.settings, c.id)
        val back = SessionFile.decode(SessionFile.encode(s))
        assertEquals(7.5, back.settings.maxBoostDb)
        assertEquals(7.5, back.curves[0].settings.maxBoostDb)
        assertEquals(7.5, back.fits[0].params.settings.maxBoostDb)
        val tree = SessionExport.tree(back)
        assertEquals(7.5, tree["curves"]!!.jsonArray[0].jsonObject["max_boost_db"]!!.toString().toDouble())
        // a v3 file without it reads as the old fixed 3 dB
        val old = SessionFile.encode(s).replace("\"max_boost_db\":7.5", "\"x\":0")
        assertEquals(3.0, SessionFile.decode(old).settings.maxBoostDb)
    }

    // ------------------------------------------------------------------ max cut

    @Test fun `max cut is a fit setting, default 15 dB, 1 to 15, and the shelf never cuts deeper`() {
        assertEquals(15.0, flat.maxCutDb)
        assertEquals(1.0, flat.copy(maxCutDb = 1.0).maxCutDb)
        assertEquals(6.5, flat.copy(maxCutDb = 6.5).maxCutDb)
        for (bad in listOf(0.9, 0.0, -6.0, 15.1, Double.NaN)) assertThrows(IllegalArgumentException::class.java) { flat.copy(maxCutDb = bad) }
        assertEquals(15.0, SessionMath.fitConfig(flat).maxCutDb)
        assertEquals(15.0, SessionMath.fitConfig(flat).shelfMaxCutDb)
        assertEquals(6.0, SessionMath.fitConfig(flat.copy(maxCutDb = 6.0)).maxCutDb)
        assertEquals(6.0, SessionMath.fitConfig(flat.copy(maxCutDb = 6.0)).shelfMaxCutDb)
        assertEquals(4.0, SessionMath.fitConfig(flat.copy(maxCutDb = 6.0, shelfMaxCutDb = 4.0)).shelfMaxCutDb)
    }

    @Test fun `no filter of a session fit or its refine cuts deeper than the limit`() {
        for (limit in listOf(6.0, 2.0)) {
            val st = flat.copy(maxCutDb = limit)
            val c = SessionMath.combine(pos, st)
            val o = SessionMath.fit(c, st, null)
            val every = o.bands + o.alternatives.flatMap { it.bands } + o.picks.values.flatMap { it.bands } + o.searchTable.flatMap { it.bands }
            assertTrue(every.all { it.gain >= -limit - 1e-9 }, "limit $limit: ${every.minOf { it.gain }}")
            assertTrue(every.any { it.gain <= -limit + 0.02 }, "limit $limit never reached: ${every.minOf { it.gain }}")
            assertTrue(o.summedEqMaxDb <= 0.0)
            assertEquals(limit, o.maxCutDb)
            val deeper = o.bands.map { it.copy(gain = if (it.gain < 0) -14.0 else it.gain) }
            val r = SessionMath.refine(c, st, null, deeper)
            assertTrue(r.bands.all { it.gain >= -limit - 1e-9 }, "refine, limit $limit: ${r.bands.map { it.gain }}")
        }
    }

    @Test fun `max cut survives the file and the export and tells curves apart`() {
        val s = session(s = flat.copy(maxCutDb = 6.5))
        val c = s.addCurve(s.settings, 1L); fit(s, s.settings, c.id)
        val back = SessionFile.decode(SessionFile.encode(s))
        assertEquals(6.5, back.settings.maxCutDb)
        assertEquals(6.5, back.curves[0].settings.maxCutDb)
        assertEquals(6.5, back.fits[0].params.settings.maxCutDb)
        val curve = SessionExport.tree(back)["curves"]!!.jsonArray[0].jsonObject
        assertEquals(6.5, curve["max_cut_db"]!!.toString().toDouble())
        assertEquals(6.5, curve["fits"]!!.jsonArray[0].jsonObject["max_cut_db"]!!.toString().toDouble())
        // a file from before the setting reads as the old fixed 15 dB
        val old = SessionFile.encode(s).replace("\"max_cut_db\":6.5", "\"x\":0")
        val read = SessionFile.decode(old)
        assertEquals(15.0, read.settings.maxCutDb); assertEquals(15.0, read.curves[0].settings.maxCutDb); assertEquals(15.0, read.fits[0].params.settings.maxCutDb)
        val other = s.addCurve(flat, 2L)
        assertTrue(s.displayName(other).contains("cut 15"), s.displayName(other))
        assertTrue(s.displayName(c).contains("cut 6.5"), s.displayName(c))
    }

    // ------------------------------------------------------------------ the v4 file

    @Test fun `the tree, passes, chosen fits and applied node survive the v4 file`() {
        val s = session()
        val c1 = s.addCurve(flat, 10L); val c2 = s.addCurve(harman, 11L)
        val f1 = fit(s, flat, c1.id); val f2 = fit(s, harman, c2.id)
        apply(s, f1); apply(s, f2)
        val p = s.addRefinePass(c2.id, 20L, positions(1), conditions = SessionConditions("32", HighPass(12, 25.0), 48_000.0, OtherEqMode.OFF))
        val rf = fit(s, harman, passId = p.id); apply(s, rf)
        s.events += SessionEvent(9_000L, SavedSession.EVENT_STALE, null, "stale guard: continue")
        val text = SessionFile.encode(s)
        assertEquals("room-eq-session-4", Json.parseToJsonElement(text).jsonObject["format"]!!.toString().trim('"'))
        val b = SessionFile.decode(text)
        assertEquals(listOf("curve-1", "curve-2"), b.curves.map { it.id })
        assertEquals(listOf(f1.id), b.fitsOf("curve-1").map { it.id })
        assertEquals(listOf(f2.id), b.fitsOf("curve-2").map { it.id })
        assertEquals(listOf(rf.id), b.fitsOf(p.id).map { it.id })
        assertEquals(p.id, b.appliedNodeId); assertEquals("curve-2", b.appliedCurveId)
        assertEquals(f2.id, b.curve("curve-2")!!.chosenFitId)
        val bp = b.pass(p.id)!!
        assertEquals(1, bp.positions.size); assertEquals(p.appliedBands, bp.appliedBands)
        assertEquals(HighPass(12, 25.0), bp.conditions.highPass); assertEquals(OtherEqMode.OFF, bp.conditions.otherEq)
        assertEquals(b.fits.size, 3); assertEquals(b.events.size, s.events.size)
        assertEquals(p.id, b.passesOf("curve-2")[0].id)
        assertEquals(b.currentBandsOf("curve-2"), s.currentBandsOf("curve-2"))
        // re-encoding a decoded session gives the same text (nothing is lost or reordered)
        assertEquals(text, SessionFile.encode(b))
    }

    @Test fun `compression is written once on the session root and not per spot`() {
        val s = real("example-room-3.json") ?: return
        assertNotNull(s.compressionCheck)
        val o = Json.parseToJsonElement(SessionFile.encode(s)).jsonObject
        val root = o["root"]!!.jsonObject
        assertNotNull(root["compression"])
        assertTrue(root["compression"]!!.jsonObject.containsKey("result"))
        for (p in root["positions"]!!.jsonArray) {
            val po = p.jsonObject
            assertFalse(po.containsKey("compression") || po.containsKey("quiet_sweep") || po.containsKey("repeat_sweep"), "per-spot compression data is gone from the file")
        }
        val back = SessionFile.decode(SessionFile.encode(s))
        assertEquals(s.compressionCheck!!.result.status, back.compressionCheck!!.result.status)
        assertEquals(s.compressionCheck!!.result.maxAbsDb, back.compressionCheck!!.result.maxAbsDb)
        assertNotNull(back.compressionCheck!!.quietSweep); assertNotNull(back.compressionCheck!!.repeatSweep)
        assertNotNull(back.positions[0].compression, "spot 1 still carries a copy for its own quality warnings")
        // the export has it at the root too
        val ctx = SessionExport.Context("v0.2.9", "phone", "cap", null, "ma", "s", "p")
        val ex = Json.parseToJsonElement(SessionExport.build(ctx, s.settings, null, null, s.positions, null, emptyList(), s)).jsonObject
        assertNotNull(ex["compression_check"]); assertNotNull(ex["tree"])
        assertTrue(ex["positions"]!!.jsonArray.none { it.jsonObject.containsKey("compression_check") })
    }

    // ------------------------------------------------------------------ v3 -> v4 on the real files

    private fun real(name: String): SavedSession? {
        return Fixtures.session(name) ?: error("fixture $name is missing")
    }

    @Test fun `real v3 raw sessions (examples 1 and 3) load as root plus one curve and round trip through v4`() {
        for (n in listOf("example-room-1.json", "example-room-3.json")) {
            val s = real(n) ?: return
            assertEquals(SessionFile.V3_FORMAT, s.readFormat, n)
            assertFalse(s.rootIsLegacyRefine)
            assertTrue(s.positions.isNotEmpty())
            assertEquals(1, s.curves.size, n)
            val c = s.curves[0]
            assertFalse(c.legacy); assertEquals("Harman", c.targetName)
            assertNotNull(s.compressionCheck, "$n: compression moves to the session")
            assertTrue(s.fits.all { it.nodeId == c.id })
            // apply history and chosen fit survive
            val applies = s.events.filter { it.type == SavedSession.EVENT_APPLY }
            if (applies.isNotEmpty()) { assertEquals(applies.last().fitId, c.chosenFitId, n); assertEquals(c.id, s.appliedNodeId, n) } else assertNull(s.appliedNodeId)
            // saved as v4 and read back: the same tree
            val b = SessionFile.decode(SessionFile.encode(s))
            assertEquals(s.positions.size, b.positions.size); assertEquals(s.fits.map { it.id }, b.fits.map { it.id })
            assertEquals(s.events.size, b.events.size); assertEquals(s.appliedNodeId, b.appliedNodeId)
            assertEquals(c.chosenFitId, b.curves[0].chosenFitId)
            assertEquals(s.fits.map { it.bands }, b.fits.map { it.bands })
            assertEquals(SessionFile.encode(s), SessionFile.encode(b))
            // can still add a curve to the raw sweeps, and the summary row of the list reads
            assertNotNull(SessionFile.summary(SessionFile.encode(s)))
            b.addCurve(b.settings.copy(target = BuiltInTargets.FLAT), 1L)
            assertEquals(2, b.curves.size)
        }
    }

    @Test fun `real v3 refine session (example 2) loads as a legacy refine root with one legacy curve`() {
        val s = real("example-room-2.json") ?: return
        assertEquals(MeasureKind.REFINE, s.kind); assertTrue(s.rootIsLegacyRefine)
        assertEquals(1, s.curves.size); assertTrue(s.curves[0].legacy)
        assertTrue(s.fits.all { it.nodeId == "curve-1" })
        assertEquals(2, s.events.count { it.type == SavedSession.EVENT_APPLY })
        assertNotNull(s.currentBands, "the EQ that was on during the measurement is kept for refits")
        assertNotNull(s.compressionCheck)
        assertEquals("curve-1", s.appliedNodeId)
        assertThrows(IllegalStateException::class.java) { s.addCurve(harman, 1L) }
        assertThrows(IllegalStateException::class.java) { s.addRefinePass("curve-1", 1L, s.positions.take(1)) }
        // refit as before: the stored fit shows again, and a refit of the legacy curve still works
        val shown = Retune.show(s, s.fits[0])
        assertEquals(s.fits[0].bands, shown.bands)
        val b = SessionFile.decode(SessionFile.encode(s))
        assertTrue(b.rootIsLegacyRefine); assertTrue(b.curves[0].legacy); assertEquals(s.currentBands, b.currentBands)
        assertEquals(SessionFile.encode(s), SessionFile.encode(b))
        assertEquals(s.fits.size, b.fits.size)
        val refit = Retune.fit(b, FitParams(s.fits[0].params.settings, s.fits[0].params.includedPositions))
        assertEquals(MeasureKind.REFINE, refit.kind)
        assertTrue(refit.summedEqMaxDb <= 0.0)
    }

    @Test fun `a v4 session is listed and imported like any other`(@TempDir dir: File) {
        val s = session(); val c = s.addCurve(flat, 1L); apply(s, fit(s, flat, c.id))
        val store = FileSessionStore(dir)
        store.save(s)
        val row = store.list().single()
        assertTrue(row.applied); assertEquals("Flat", row.targetName)
        val (imp, had) = FileSessionStore(File(dir, "other")).import(store.text(s.id)!!)
        assertFalse(had); assertEquals(1, imp.curves.size); assertEquals("curve-1", imp.appliedNodeId)
    }
}
