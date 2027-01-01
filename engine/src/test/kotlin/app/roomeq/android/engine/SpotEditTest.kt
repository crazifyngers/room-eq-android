package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.target.BuiltInTargets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** Leaving a spot out of the curve and deleting one: what a fit uses, what old fits keep pointing at, and what is saved. Neutral fixtures. */
class SpotEditTest {
    private val pid = "player-1"
    private val grid = LogGrid.forSampleRate(48_000)
    private val flat = SessionSettings(pid, "Speaker 1", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)
    private val harman = flat.copy(target = BuiltInTargets.harman2013(48_000.0))
    private val ctx = SessionExport.Context("v0.4-test", "Test phone", "USB mic; 48 kHz", null, "Music Assistant test", "https://192.0.2.10:42603/s/Tok3nAbc/sweep.wav", "https://192.0.2.10:42603/s/Tok3nAbc/pink.wav")

    private val main = "Spot 1" + SpotNames.MAIN_SUFFIX

    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f)
        val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }

    /** Spot number [n] (1: the main spot): every spot has its own resonance, so the fits of different sets differ. */
    private fun spot(n: Int, side: Side? = null, lowCutHz: Double = 30.0): PositionResult {
        val base = DoubleArray(grid.size) { i ->
            val f = grid[i]
            -30.0 + resonance(f, 40.0 + 9.0 * n, 9.0, 6.0) + resonance(f, 100.0 + 40.0 * n, 5.0, 4.0) + resonance(f, 2400.0, -4.0, 3.0) - 10 * log10(1 + (lowCutHz / f).pow(4))
        }
        val sweeps = (0 until 3).map { SweepResult(FrequencyResponse(grid, base.copyOf(), DoubleArray(grid.size) { 40.0 }), 48_000, 0, 0.3, 100) }
        val sp = SpotAverage.average(sweeps)
        val name = "Spot $n" + (if (n == 1) SpotNames.MAIN_SUFFIX else "")
        return PositionResult(name, n == 1, MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L, side = side)
    }

    private fun session(n: Int = 3, pos: List<PositionResult> = (1..n).map { spot(it) }) =
        SavedSession("20261231-120000-$pid-0001", 1_000L, 1_000L, "v0.4-test", 22, pid, "Speaker 1", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, flat)
            .also { it.positions += pos; it.ensureSpotIds() }

    private fun fit(s: SavedSession, settings: SessionSettings = flat, curveId: String? = null, passId: String? = null, spots: List<Int> = s.usedIndices(passId)): StoredFit {
        val p = FitParams(settings, spots, passId)
        val f = Retune.toStored("fit-" + (s.fits.size + 1), 2_000L + s.fits.size, p, Retune.fit(s, p))
        s.addFit(f, curveId)
        return f
    }

    private fun names(s: SavedSession, f: StoredFit) = f.params.includedPositions.map { s.positionsOf(f.params)[it].name }

    @Test fun `spots are numbered once and a new spot never takes a number still in the session`() {
        val s = session(3)
        assertEquals(listOf(1, 2, 3), s.spotIds())
        assertEquals(4, s.nextSpotNumber())
        s.deleteSpot(2)
        assertEquals(listOf(main, "Spot 3"), s.positions.map { it.name }, "the names keep their numbers")
        assertEquals(4, s.nextSpotNumber())
        s.positions += spot(4); s.ensureSpotIds()
        assertEquals(listOf(1, 3, 4), s.spotIds(), "a deleted spot's id is never used again")
    }

    @Test fun `leaving out the first, a middle or the main spot keeps the sweeps and putting it back gives the identical fit`() {
        val s = session(3)
        val all = fit(s)
        for (id in listOf(1, 2, 3)) {
            s.setSpotLeftOut(id, true)
            assertEquals(3, s.positions.size, "the sweeps are kept")
            assertEquals(listOf(1, 2, 3) - id, s.usedIndices().map { s.positions[it].spotId })
            assertNotNull(s.fitSpotsChange(all)); assertFalse(s.fitSpotsChange(all)!!.deleted)
            // the fit of the spots in use is the fit of a session that never had the spot
            val without = session(pos = s.positions.filter { it.spotId != id })
            assertEquals(SessionMath.combine(without.positions, flat).levelDb.toList(), Retune.combine(s, FitParams(flat, s.usedIndices())).levelDb.toList())
            s.setSpotLeftOut(id, false)
            assertNull(s.fitSpotsChange(all))
            assertEquals(all.bands, Retune.fit(s, FitParams(flat, s.usedIndices())).bands)
        }
    }

    @Test fun `with the main spot left out the fit gives all used spots the same weight and says so`() {
        val s = session(3)
        s.setSpotLeftOut(1, true)
        val c = Retune.combine(s, FitParams(flat, s.usedIndices()))
        assertTrue(c.warnings.any { "No spot is marked as the main spot" in it }, c.warnings.toString())
    }

    @Test fun `the last spot in use can be neither left out nor deleted while others are left out`() {
        val s = session(3)
        s.setSpotLeftOut(1, true); s.setSpotLeftOut(2, true)
        assertEquals("At least one spot must stay in use.", s.leaveOutRefusal(3))
        assertThrows(IllegalStateException::class.java) { s.setSpotLeftOut(3, true) }
        assertEquals("It is the only spot in use. Put another spot back first.", s.deleteRefusal(3))
        assertThrows(IllegalStateException::class.java) { s.deleteSpot(3) }
        assertNull(s.deleteRefusal(1))
        assertEquals(listOf(2), s.usedIndices())
    }

    @Test fun `deleting a middle spot never moves an old fit onto other spots, with two curves and a refine pass`() {
        val s = session(3)
        val c1 = s.addCurve(flat, 10L); val c2 = s.addCurve(harman, 11L)
        val f1 = fit(s, flat, c1.id)
        val f2 = fit(s, harman, c2.id, spots = listOf(0, 2))
        val pass = s.addRefinePass(c2.id, 20L, (1..3).map { spot(it) })
        assertEquals(listOf(1, 2, 3), s.pass(pass.id)!!.positions.map { it.spotId }, "a pass measures the same spots")
        val f3 = fit(s, harman, passId = pass.id)
        val bands = listOf(f1.bands, f2.bands, f3.bands)

        s.deleteSpot(2)

        assertEquals(bands, listOf(f1.bands, f2.bands, f3.bands), "no curve changes")
        assertEquals(listOf(main, "Spot 3"), names(s, f1))
        assertEquals(listOf(main, "Spot 3"), names(s, f2))
        assertEquals(listOf(main, "Spot 3"), names(s, f3))
        assertEquals(listOf(1, 2, 3), f1.params.spotIds, "the fit still says what it was made from")
        assertTrue(s.fitSpotsChange(f1)!!.deleted)
        assertNull(s.fitSpotsChange(f2), "the curve that never used the spot is unchanged")
        assertTrue(s.fitSpotsChange(f3)!!.deleted)
        for (f in s.fits) Retune.show(s, f)

        val back = SessionFile.decode(SessionFile.encode(s))
        assertEquals(listOf(listOf(0, 1), listOf(0, 1), listOf(0, 1)), back.fits.map { it.params.includedPositions })
        assertEquals(listOf(listOf(1, 2, 3), listOf(1, 3), listOf(1, 2, 3)), back.fits.map { it.params.spotIds })
    }

    @Test fun `the readable part of an export names a fit's spots by their numbers after a delete`() {
        val s = session(3)
        s.addCurve(flat, 10L)
        val f = fit(s)
        s.deleteSpot(2)
        val o = Json.parseToJsonElement(SessionExport.build(ctx, s.settings, null, null, s.positions, Retune.show(s, f), emptyList(), s)).jsonObject
        assertEquals(listOf(1, 3), o["positions"]!!.jsonArray.map { it.jsonObject["spot_id"]!!.jsonPrimitive.int })
        val exported = o["tree"]!!.jsonObject["curves"]!!.jsonArray.single().jsonObject["fits"]!!.jsonArray.single().jsonObject
        assertEquals(listOf(1, 2, 3), exported["spot_ids"]!!.jsonArray.map { it.jsonPrimitive.int }, "spot 2 is named, and is not among the positions")
        assertNull(exported["spots"], "no list positions")
    }

    @Test fun `a changed curve says so although a newer refine pass did not change`() {
        // (a) a pass measured but not fitted
        val s = session(3)
        val c = s.addCurve(flat, 10L)
        fit(s, flat, c.id)
        val pass = s.addRefinePass(c.id, 20L, (1..3).map { spot(it) })
        s.setSpotLeftOut(2, true)
        assertEquals(listOf(c.id), s.nodesWithChangedSpots())
        s.setSpotLeftOut(2, false)
        assertTrue(s.nodesWithChangedSpots().isEmpty())
        // (b) a fitted pass of the main spot only, which leaving spot 2 out does not touch
        val t = session(3)
        val d = t.addCurve(flat, 10L)
        fit(t, flat, d.id)
        val mainOnly = t.addRefinePass(d.id, 20L, listOf(spot(1)))
        fit(t, flat, passId = mainOnly.id)
        t.setSpotLeftOut(2, true)
        assertEquals(listOf(d.id), t.nodesWithChangedSpots())
        t.setSpotLeftOut(2, false); t.setSpotLeftOut(1, true)
        assertEquals(listOf(d.id, mainOnly.id), t.nodesWithChangedSpots())
        assertTrue(pass.positions.isNotEmpty())
    }

    @Test fun `a refine pass fit still opens when its spot is deleted and the rest of the pass is left out`() {
        val s = session(3)
        val c = s.addCurve(flat, 10L)
        fit(s, flat, c.id)
        val pass = s.addRefinePass(c.id, 20L, listOf(spot(2), spot(3)))
        val pf = fit(s, flat, passId = pass.id, spots = listOf(0))
        s.setSpotLeftOut(3, true)
        s.deleteSpot(2)
        assertTrue(pf.params.includedPositions.isEmpty())
        Retune.show(s, pf)
    }

    @Test fun `a fit made from other spots than the ones in use does not set the exported judged range`() {
        // spot 2 has much less bass, so a curve that still holds it is judged from higher up
        val s = session(pos = listOf(spot(1), spot(2, lowCutHz = 150.0), spot(3)))
        s.addCurve(flat, 10L)
        val out = Retune.show(s, fit(s))
        s.setSpotLeftOut(2, true)
        fun judged(shown: FitOutcome?) = Json.parseToJsonElement(SessionExport.build(ctx, s.settings, null, null, s.positions, shown, emptyList(), s)).jsonObject["judged_range"].toString()
        assertEquals(judged(null), judged(out))
    }

    @Test fun `stereo - the spots are counted once each, and a fit keeps both sides on its spots after a middle delete`() {
        val pos = (1..3).flatMap { listOf(spot(it, Side.L), spot(it, Side.R)) }
        val s = session(pos = pos).also { it.channelMode = ChannelMode.INDIVIDUAL }
        s.addCurve(flat, 10L)
        val params = FitParams(flat, s.usedIndices())
        val o = Retune.fitSides(s, params)
        val f = Retune.toStoredStereo("fit-1", 2_000L, o)
        s.addFit(f)
        assertEquals(3 to 3, s.spotCount())
        s.setSpotLeftOut(2, true)
        assertEquals(2 to 3, s.spotCount())
        s.setSpotLeftOut(2, false)
        assertEquals(listOf(listOf(0, 2, 4), listOf(1, 3, 5)), listOf(f.params.includedPositions, f.right!!.params.includedPositions))
        s.deleteSpot(2)
        val back = SessionFile.decode(SessionFile.encode(s))
        for (x in listOf(s, back)) {
            val stored = x.fits.single()
            assertEquals(listOf(listOf(0, 2), listOf(1, 3)), listOf(stored.params.includedPositions, stored.right!!.params.includedPositions))
            assertEquals(listOf(listOf(1, 2, 3), listOf(1, 2, 3)), listOf(stored.params.spotIds, stored.right!!.params.spotIds))
            assertEquals(listOf(Side.L, Side.L), stored.params.includedPositions.map { x.positions[it].side })
            assertEquals(listOf(Side.R, Side.R), stored.right!!.params.includedPositions.map { x.positions[it].side })
            assertTrue(x.fitSpotsChange(stored)!!.deleted)
            assertEquals(2 to 2, x.spotCount())
        }
    }

    @Test fun `a side check goes only with the spot it was made with`() {
        val check = SideCheck(SideCheck.Kind.SILENT_SIDE, Side.R, 0.0, 0.0, 0.0, 200.0, 5_000.0)
        val s = session(pos = (1..2).flatMap { listOf(spot(it, Side.L), spot(it, Side.R)) }).also { it.channelMode = ChannelMode.INDIVIDUAL }
        s.sideCheck = check; s.ensureSpotIds()
        s.deleteSpot(1)
        assertNull(s.sideCheck, "made with the first pair")
        // the next pair measured writes a new one (as SessionRecorder.addSidePair does), then another spot goes
        s.positions += listOf(spot(3, Side.L), spot(3, Side.R)); s.ensureSpotIds()
        s.sideCheck = check; s.sideCheckSpot = 3
        assertEquals(3, SessionFile.decode(SessionFile.encode(s)).sideCheckSpot)
        s.deleteSpot(2)
        assertNotNull(s.sideCheck, "spot 2 did not make it")
        s.deleteSpot(3)
        assertNull(s.sideCheck)
    }

    @Test fun `a fit whose spots are all deleted still opens`() {
        val s = session(2)
        val f = fit(s, spots = listOf(1))
        s.deleteSpot(2)
        assertTrue(f.params.includedPositions.isEmpty())
        val back = SessionFile.decode(SessionFile.encode(s))
        Retune.show(back, back.fits.single())
        assertTrue(back.fitSpotsChange(back.fits.single())!!.deleted)
    }

    @Test fun `deleting the only spot a refine pass measured keeps the pass's measurement`() {
        val s = session(3)
        val c = s.addCurve(flat, 10L)
        fit(s, flat, c.id)
        val pass = s.addRefinePass(c.id, 20L, listOf(spot(2)))
        val pf = fit(s, flat, passId = pass.id)
        assertEquals(listOf(pass.id), s.passesOnlyOf(2).map { it.id })
        s.deleteSpot(2)
        assertEquals(1, s.pass(pass.id)!!.positions.size)
        assertTrue(s.fitSpotsChange(pf)!!.noneUsed)
        Retune.show(s, pf)
    }

    @Test fun `left out spots are saved, reopened, exported and imported`(@TempDir dir: File) {
        val s = session(3)
        s.addCurve(flat, 10L)
        fit(s)
        val store = FileSessionStore(dir)
        val rec = SessionRecorder(store, s)
        rec.setSpotLeftOut(2, true)
        val back = store.load(s.id)!!
        assertEquals(listOf(false, true, false), back.positions.map { it.leftOut })
        assertEquals(listOf(1, 2, 3), back.spotIds()); assertEquals(4, back.nextSpotId)
        assertEquals(listOf(1, 2, 3), back.fits.single().params.spotIds)

        val txt = SessionExport.build(ctx, back.settings, back.levelCheck, null, back.positions, Retune.show(back, back.fits.single()), back.log, back)
        assertTrue("\"left_out\"" in txt)
        assertNotNull(Json.parseToJsonElement(txt).jsonObject[SessionFile.EXPORT_RECORD_KEY])
        val imported = SessionFile.decode(txt)
        assertEquals(listOf(false, true, false), imported.positions.map { it.leftOut })
        assertEquals(listOf(1, 2, 3), imported.fits.single().params.spotIds)

        rec.deleteSpot(3)
        val after = store.load(s.id)!!
        assertEquals(listOf(main, "Spot 2"), after.positions.map { it.name })
        assertEquals(4, after.nextSpotId)
        assertEquals(listOf(listOf(0, 1)), after.fits.map { it.params.includedPositions })
    }

    @Test fun `an older session file opens with nothing left out and its fits keep their spots`() {
        for (n in listOf("example-room-1.json", "example-room-2.json", "example-room-3.json")) {
            val s = Fixtures.session(n)!!
            assertTrue(s.positions.none { it.leftOut }, n)
            assertTrue(s.positions.all { it.spotId > 0 }, n)
            assertEquals(s.positions.size, s.spotIds().size, n)
            for (f in s.fits) {
                assertEquals(f.params.includedPositions.map { s.positionsOf(f.params)[it].spotId }.distinct(), f.params.spotIds, n)
                assertNull(s.fitSpotsChange(f).takeIf { f.params.includedPositions.size == s.positionsOf(f.params).size }, n)
            }
        }
    }

    @Test fun `stereo - the left and right of a spot are left out and deleted together`() {
        val pos = (1..3).flatMap { listOf(spot(it, Side.L), spot(it, Side.R)) }
        val s = session(pos = pos).also { it.channelMode = ChannelMode.INDIVIDUAL }
        assertEquals(listOf(1, 1, 2, 2, 3, 3), s.positions.map { it.spotId })
        s.setSpotLeftOut(2, true)
        assertEquals(listOf(main, "Spot 3"), s.usedPositions(Side.L).map { it.name })
        assertEquals(listOf(main, "Spot 3"), s.usedPositions(Side.R).map { it.name })
        assertEquals(listOf(0, 1, 4, 5), s.usedIndices())
        val back = SessionFile.decode(SessionFile.encode(s))
        assertEquals(listOf(false, false, true, true, false, false), back.positions.map { it.leftOut })
        s.deleteSpot(2)
        assertEquals(listOf(1, 1, 3, 3), s.positions.map { it.spotId })
    }

    @Test fun `deleting the spot of the compression check removes the check and remembers that`() {
        val s = session(3)
        val zero = DoubleArray(grid.size)
        s.compressionCheck = CompressionCheck(CompressionResult(grid, zero, 0.3, 45.0, 300, 6.0, 0.5, status = CompressionStatus.OK), null, null)
        assertTrue(s.holdsCompressionCheck(1)); assertFalse(s.holdsCompressionCheck(2))
        s.setSpotLeftOut(1, true)
        assertNotNull(s.compressionCheck, "leaving the spot out keeps the check")
        s.deleteSpot(2)
        assertNotNull(s.compressionCheck)
        s.setSpotLeftOut(1, false)
        s.deleteSpot(1)
        assertNull(s.compressionCheck)
        assertTrue(s.compressionCheckDeleted)
        assertTrue(SessionFile.decode(SessionFile.encode(s)).compressionCheckDeleted)
    }

    // ---------------------------------------------------------------- a spot measured again, with curves, passes and the side check

    /** The spot named like spot [of], measured again: another room response (that of [from]), not yet numbered. */
    private fun again(of: Int, side: Side? = null, from: Int = 7) = spot(of, side).let { old -> spot(from, side).copy(name = old.name, isMlp = old.isMlp) }

    private fun pairs() = (1..3).flatMap { listOf(spot(it, Side.L), spot(it, Side.R)) }
    private fun pairAgain(of: Int) = listOf(again(of, Side.L), again(of, Side.R))
    private fun pair(n: Int) = MeasurementEngine.SidePair(spot(n, Side.L), spot(n, Side.R))
    private fun reloaded(s: SavedSession) = SessionFile.decode(SessionFile.encode(s))

    /** The average of the spots in use, of [side] in an Individual session. */
    private fun average(s: SavedSession, side: Side? = null) =
        Retune.combine(s, FitParams(flat, s.usedIndices().filter { side == null || s.positions[it].side == side })).levelDb

    private fun assertNewRecordingUsed(s: SavedSession, side: Side?, before: DoubleArray) {
        val now = average(s, side)
        val want = SessionMath.combine(listOf(spot(1, side), again(2, side), spot(3, side)), flat).levelDb
        // the saved file may round the responses
        assertArrayEquals(want, now, 0.11)
        assertTrue(before.indices.maxOf { abs(before[it] - now[it]) } > 1.0, "the old recording is still in the average")
    }

    @Test fun `a spot measured again leaves the fitted curve's filters, the curve says its spots changed, and a new fit uses the new recording`(@TempDir dir: File) {
        val s = session(3)
        val c = s.addCurve(flat, 10L)
        val old = fit(s, flat, c.id)
        val bands = old.bands.toList()
        val before = average(s)
        SessionRecorder(FileSessionStore(dir), s).replaceSpot("Spot 2", listOf(again(2)))
        for (x in listOf(s, reloaded(s), FileSessionStore(dir).load(s.id)!!)) {
            val stored = x.fits.single()
            assertEquals(bands, stored.bands)
            assertEquals(listOf(1, 4, 3), x.positions.map { it.spotId })
            assertEquals(listOf(main, "Spot 2", "Spot 3"), x.positions.map { it.name })
            assertEquals(listOf(1, 2, 3), stored.params.spotIds)
            assertEquals(listOf(0, 2), stored.params.includedPositions, "the curve's measured line has no old recording to draw")
            assertTrue(x.fitSpotsChange(stored)!!.deleted); assertFalse(x.fitSpotsChange(stored)!!.noneUsed)
            assertEquals(listOf(c.id), x.nodesWithChangedSpots())
            Retune.show(x, stored)
            assertEquals(listOf(0, 1, 2), x.usedIndices())
            assertNewRecordingUsed(x, null, before)
            val new = fit(x, flat, c.id)
            assertEquals(listOf(1, 4, 3), new.params.spotIds)
            assertNull(x.fitSpotsChange(new))
            assertTrue(x.nodesWithChangedSpots().isEmpty())
        }
    }

    @Test fun `a left out spot measured again stays left out, and a curve fitted without it has not changed`(@TempDir dir: File) {
        val s = session(3)
        val c = s.addCurve(flat, 10L)
        s.setSpotLeftOut(2, true)
        val f = fit(s, flat, c.id)
        SessionRecorder(FileSessionStore(dir), s).replaceSpot("Spot 2", listOf(again(2)))
        for (x in listOf(s, reloaded(s))) {
            assertEquals(listOf(false, true, false), x.positions.map { it.leftOut })
            assertEquals(listOf(1, 4, 3), x.positions.map { it.spotId })
            assertTrue(x.nodesWithChangedSpots().isEmpty())
        }
        s.setSpotLeftOut(4, false)
        assertEquals(listOf(c.id), s.nodesWithChangedSpots())
        assertFalse(s.fitSpotsChange(f)!!.deleted, "spots 1 and 3 are both there, one more is in use")
    }

    @Test fun `a spot measured again with a refine pass not fitted - the curve changed, the pass keeps its recording under the new number`(@TempDir dir: File) {
        val s = session(3)
        val c = s.addCurve(flat, 10L)
        fit(s, flat, c.id)
        val pass = s.addRefinePass(c.id, 20L, (1..3).map { spot(it) })
        assertEquals(listOf(1, 2, 3), pass.positions.map { it.spotId })
        SessionRecorder(FileSessionStore(dir), s).replaceSpot("Spot 2", listOf(again(2)))
        assertEquals(spot(2).response.levelDb.toList(), s.pass(pass.id)!!.positions[1].response.levelDb.toList(), "the pass measured on its own")
        for (x in listOf(s, reloaded(s))) {
            assertEquals(listOf(1, 4, 3), x.pass(pass.id)!!.positions.map { it.spotId })
            assertEquals(listOf(c.id), x.nodesWithChangedSpots())
            val pf = fit(x, flat, passId = pass.id)
            assertEquals(listOf(1, 4, 3), pf.params.spotIds)
            assertNull(x.fitSpotsChange(pf))
            assertEquals(listOf(c.id), x.nodesWithChangedSpots(), "the curve still holds the old recording")
            fit(x, flat, c.id)
            assertTrue(x.nodesWithChangedSpots().isEmpty())
        }
    }

    @Test fun `a spot measured again with a fitted refine pass - only the curve changed, the pass fit follows and still opens`(@TempDir dir: File) {
        val s = session(3)
        val c = s.addCurve(flat, 10L)
        fit(s, flat, c.id)
        val pass = s.addRefinePass(c.id, 20L, (1..3).map { spot(it) })
        val bands = fit(s, flat, passId = pass.id).bands.toList()
        SessionRecorder(FileSessionStore(dir), s).replaceSpot("Spot 2", listOf(again(2)))
        for (x in listOf(s, reloaded(s))) {
            val pf = x.fits.single { it.params.passId == pass.id }
            assertEquals(bands, pf.bands)
            assertEquals(listOf(1, 4, 3), pf.params.spotIds)
            assertTrue(pf.alternatives.all { it.params.spotIds == listOf(1, 4, 3) })
            assertEquals(listOf(0, 1, 2), pf.params.includedPositions)
            assertNull(x.fitSpotsChange(pf))
            assertEquals(listOf(c.id), x.nodesWithChangedSpots())
            Retune.show(x, pf)
            Retune.fit(x, FitParams(flat, x.usedIndices(pass.id), pass.id))
        }
    }

    @Test fun `stereo - a spot measured again with a curve and a fitted refine pass, both sides follow`(@TempDir dir: File) {
        val s = session(pos = pairs()).also { it.channelMode = ChannelMode.INDIVIDUAL }
        val c = s.addCurve(flat, 10L)
        s.addFit(Retune.toStoredStereo("fit-1", 2_000L, Retune.fitSides(s, FitParams(flat, s.usedIndices()))), c.id)
        val pass = s.addRefinePass(c.id, 20L, pairs())
        s.addFit(Retune.toStoredStereo("fit-2", 3_000L, Retune.fitSides(s, FitParams(flat, s.usedIndices(pass.id), pass.id))))
        val before = Side.entries.associateWith { average(s, it) }
        SessionRecorder(FileSessionStore(dir), s).replaceSpot("Spot 2", pairAgain(2))
        for (x in listOf(s, reloaded(s))) {
            assertEquals(listOf(1, 1, 4, 4, 3, 3), x.positions.map { it.spotId })
            assertEquals(listOf(1, 1, 4, 4, 3, 3), x.pass(pass.id)!!.positions.map { it.spotId })
            val root = x.fits.single { it.params.passId == null }
            assertEquals(listOf(listOf(1, 2, 3), listOf(1, 2, 3)), listOf(root.params.spotIds, root.right!!.params.spotIds))
            assertEquals(listOf(listOf(0, 4), listOf(1, 5)), listOf(root.params.includedPositions, root.right!!.params.includedPositions))
            val pf = x.fits.single { it.params.passId == pass.id }
            assertEquals(listOf(listOf(1, 4, 3), listOf(1, 4, 3)), listOf(pf.params.spotIds, pf.right!!.params.spotIds))
            assertEquals(listOf(listOf(0, 2, 4), listOf(1, 3, 5)), listOf(pf.params.includedPositions, pf.right!!.params.includedPositions))
            assertNull(x.fitSpotsChange(pf))
            assertEquals(listOf(c.id), x.nodesWithChangedSpots())
            Retune.show(x, root); Retune.show(x, root.right!!); Retune.show(x, pf); Retune.show(x, pf.right!!)
            for (side in Side.entries) assertNewRecordingUsed(x, side, before.getValue(side))
            x.addFit(Retune.toStoredStereo("fit-3", 4_000L, Retune.fitSides(x, FitParams(flat, x.usedIndices()))), c.id)
            assertTrue(x.nodesWithChangedSpots().isEmpty())
        }
    }

    private val sideCheck = SideCheck(SideCheck.Kind.SILENT_SIDE, Side.R, 0.0, 0.0, 0.0, 200.0, 5_000.0)

    @Test fun `stereo - the side check's spot measured again makes a new check, which goes when that spot is deleted`(@TempDir dir: File) {
        val s = session(pos = pairs()).also { it.channelMode = ChannelMode.INDIVIDUAL }
        s.sideCheck = sideCheck; s.ensureSpotIds()
        assertEquals(1, s.sideCheckSpot)
        val rec = SessionRecorder(FileSessionStore(dir), s)
        rec.replaceSpot(main, pairAgain(1))
        assertNotSame(sideCheck, s.sideCheck)
        assertNotNull(s.sideCheck); assertEquals(4, s.sideCheckSpot)
        assertEquals(4, reloaded(s).sideCheckSpot); assertNotNull(reloaded(s).sideCheck)
        rec.deleteSpot(4)
        for (x in listOf(s, reloaded(s))) { assertNull(x.sideCheck); assertEquals(0, x.sideCheckSpot) }
    }

    @Test fun `stereo - another spot measured again leaves the side check alone`(@TempDir dir: File) {
        val s = session(pos = pairs()).also { it.channelMode = ChannelMode.INDIVIDUAL }
        s.sideCheck = sideCheck; s.ensureSpotIds()
        SessionRecorder(FileSessionStore(dir), s).replaceSpot("Spot 2", pairAgain(2))
        assertSame(sideCheck, s.sideCheck)
        assertEquals(1, s.sideCheckSpot)
        assertEquals(1, reloaded(s).sideCheckSpot)
    }

    @Test fun `stereo - a side check made with a later spot follows that spot, not the first in the list`(@TempDir dir: File) {
        val s = session(pos = emptyList()).also { it.channelMode = ChannelMode.INDIVIDUAL }
        val rec = SessionRecorder(FileSessionStore(dir), s)
        rec.addSidePair(pair(1)); rec.addSidePair(pair(2))
        rec.deleteSpot(1)
        assertNull(s.sideCheck)
        rec.addSidePair(pair(3))
        val made = s.sideCheck
        assertNotNull(made); assertEquals(3, s.sideCheckSpot)
        assertEquals(listOf(2, 2, 3, 3), s.positions.map { it.spotId })
        rec.replaceSpot("Spot 2", pairAgain(2))
        assertSame(made, s.sideCheck); assertEquals(3, s.sideCheckSpot)
        rec.replaceSpot("Spot 3", pairAgain(3))
        assertNotSame(made, s.sideCheck)
        assertEquals(listOf(4, 4, 5, 5), s.positions.map { it.spotId })
        assertEquals(5, s.sideCheckSpot)
        rec.deleteSpot(5)
        assertNull(s.sideCheck); assertEquals(0, s.sideCheckSpot)
    }

    // ---------------------------------------------------------------- the first spot measured again while others are kept

    private fun checkResult() = CompressionResult(grid, DoubleArray(grid.size), 0.3, 45.0, 300, 6.0, 0.5, status = CompressionStatus.OK)

    /** Three spots, the compression check made with the first. */
    private fun checked() = session(3).also { s ->
        val r = checkResult()
        s.positions[0] = s.positions[0].copy(compression = r)
        s.compressionCheck = CompressionCheck(r, null, null)
    }

    private fun assertNotJudged(s: SavedSession) {
        assertEquals(CompressionStatus.NOT_JUDGED, s.compressionCheck!!.result.status)
        assertEquals(FIRST_SPOT_AGAIN_NOTE, s.compressionCheck!!.result.note)
        assertEquals(CompressionStatus.NOT_JUDGED, s.positions[0].compression!!.status)
    }

    @Test fun `the first spot measured again - not judged, kept when that spot is left out, gone when it is deleted`(@TempDir dir: File) {
        val s = checked()
        val rec = SessionRecorder(FileSessionStore(dir), s)
        assertFalse(s.compressionCheckGone())
        rec.replaceSpot(main, listOf(again(1)))
        assertEquals(listOf(4, 2, 3), s.positions.map { it.spotId })
        for (x in listOf(s, reloaded(s))) {
            assertNotJudged(x)
            assertTrue(x.compressionCheckGone(), "what the user answered about the old check no longer applies")
            assertTrue(x.holdsCompressionCheck(4)); assertFalse(x.holdsCompressionCheck(2))
            assertFalse(x.compressionCheckDeleted)
        }
        rec.setSpotLeftOut(4, true)
        for (x in listOf(s, reloaded(s))) { assertNotJudged(x); assertTrue(x.positions[0].leftOut) }
        rec.setSpotLeftOut(4, false)
        rec.deleteSpot(4)
        for (x in listOf(s, reloaded(s))) {
            assertNull(x.compressionCheck)
            assertTrue(x.positions.none { it.compression != null })
            assertTrue(x.compressionCheckDeleted)
        }
    }

    @Test fun `once the check was deleted with its spot, measuring the new first spot again makes none`(@TempDir dir: File) {
        val s = checked()
        val rec = SessionRecorder(FileSessionStore(dir), s)
        rec.deleteSpot(1)
        rec.replaceSpot("Spot 2", listOf(again(2)))
        for (x in listOf(s, reloaded(s))) {
            assertNull(x.compressionCheck)
            assertTrue(x.positions.none { it.compression != null })
            assertTrue(x.compressionCheckDeleted)
            assertFalse(x.holdsCompressionCheck(x.positions[0].spotId))
        }
    }
}
