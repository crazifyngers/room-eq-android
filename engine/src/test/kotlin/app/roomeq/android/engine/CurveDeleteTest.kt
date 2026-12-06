package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.target.BuiltInTargets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.log10
import kotlin.math.pow

/** v0.3.1: deleting a curve (with its refine passes) or the newest refine pass; the applied stack, ids, the session file and the export follow. */
class CurveDeleteTest {
    private val pid = "player-1"
    private val grid = LogGrid.forSampleRate(48_000)
    private val flat = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)
    private val harman = flat.copy(target = BuiltInTargets.harman2013(48_000.0))

    private fun spot(name: String, mlp: Boolean, shift: Double): PositionResult {
        val base = DoubleArray(grid.size) { i -> val f = grid[i]; -30.0 + 6.0 / (1 + ((f - 50.0 * (1 + 0.03 * shift)) / 8.0).pow(2)) - 10 * log10(1 + (30.0 / f).pow(4)) }
        val sweeps = (0 until 3).map { SweepResult(FrequencyResponse(grid, base.copyOf(), DoubleArray(grid.size) { 40.0 }), 48_000, 0, 0.3, 100) }
        val sp = SpotAverage.average(sweeps)
        return PositionResult(name, mlp, MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L)
    }
    private fun positions(n: Int = 2) = (0 until n).map { spot("Spot ${it + 1}${if (it == 0) " (MLP)" else ""}", it == 0, it.toDouble()) }
    private fun session() = SavedSession("20261205-093000-$pid-0001", 1_000L, 1_000L, "v0.3.1-test", 22, pid, "Living Room", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, flat)
        .also { it.positions += positions() }

    private val outcome by lazy { val p = positions(); SessionMath.fit(SessionMath.combine(p, flat), flat, null) }

    private fun fit(s: SavedSession, settings: SessionSettings, curveId: String? = null, passId: String? = null): StoredFit {
        val f = Retune.toStored(s.nextFitId(), 2_000L + s.fits.size, FitParams(settings, listOf(0, 1), passId), outcome)
        s.addFit(f, curveId)
        return f
    }
    private fun apply(s: SavedSession, f: StoredFit) { s.events += SessionEvent(3_000L + s.events.size, SavedSession.EVENT_APPLY, f.id, "applied", f.option); s.choose(f.id, f.option) }
    private fun undo(s: SavedSession) { s.events += SessionEvent(3_000L + s.events.size, SavedSession.EVENT_UNDO, null, "undone") }

    @Test fun `deleting a plain curve removes it and its fits and nothing else`() {
        val s = session()
        val c1 = s.addCurve(flat, 10L); val c2 = s.addCurve(harman, 11L)
        fit(s, flat, c1.id); val f2 = fit(s, harman, c2.id)
        val r = s.removeCurve(c1.id)
        assertEquals(listOf(c2.id), s.curves.map { it.id })
        assertEquals(listOf(f2.id), s.fits.map { it.id })
        assertEquals(1, r.fits); assertFalse(r.wasOnSpeaker); assertTrue(r.passIds.isEmpty())
        assertEquals(2, s.positions.size, "the raw sweeps stay")
    }

    @Test fun `deleting a curve with passes removes the passes and their measurements too`() {
        val s = session()
        val c = s.addCurve(harman, 10L)
        val f = fit(s, harman, c.id); apply(s, f)
        val p1 = s.addRefinePass(c.id, 20L, positions(2)); fit(s, harman, passId = p1.id)
        val p2 = s.addRefinePass(c.id, 30L, positions(1)); fit(s, harman, passId = p2.id)
        val r = s.removeCurve(c.id)
        assertEquals(listOf(p1.id, p2.id), r.passIds)
        assertEquals(3, r.fits)
        assertTrue(s.curves.isEmpty() && s.passes.isEmpty() && s.fits.isEmpty())
        assertEquals(2, s.positions.size)
    }

    @Test fun `deleting the curve on the speaker leaves no On-speaker node, and a later undo still pairs with its apply`() {
        val s = session()
        val c1 = s.addCurve(flat, 10L); val c2 = s.addCurve(harman, 11L)
        val f1 = fit(s, flat, c1.id); val f2 = fit(s, harman, c2.id)
        apply(s, f1); apply(s, f2)
        assertEquals(c2.id, s.appliedNodeId)
        val r = s.removeCurve(c2.id)
        assertTrue(r.wasOnSpeaker)
        assertNull(s.appliedNodeId, "no On-speaker marker until the next Apply")
        assertTrue(s.events.any { it.fitId == SessionTree.DELETED_FIT_PREFIX + f2.id }, "the apply event is kept, marked deleted")
        // the undo of the deleted curve's apply puts the first curve back (the speaker really goes back to it)
        undo(s)
        assertEquals(c1.id, s.appliedNodeId)
    }

    @Test fun `only the newest refine pass can be deleted on its own`() {
        val s = session()
        val c = s.addCurve(harman, 10L)
        fit(s, harman, c.id)
        val p1 = s.addRefinePass(c.id, 20L, positions(2)); val rf1 = fit(s, harman, passId = p1.id)
        val p2 = s.addRefinePass(c.id, 30L, positions(1)); fit(s, harman, passId = p2.id)
        assertFalse(s.isNewestPass(p1.id)); assertTrue(s.isNewestPass(p2.id))
        val r = s.removeLastPass(c.id)
        assertEquals(listOf(p2.id), r.passIds)
        assertEquals(listOf(p1.id), s.passes.map { it.id })
        assertTrue(s.fits.any { it.id == rf1.id })
        assertTrue(s.isNewestPass(p1.id))
        // and the next refine chains after p1 again
        assertEquals(p1.id, s.latestNode(c.id)!!.id)
    }

    @Test fun `the raw sweeps cannot be deleted and a curve without passes has no pass to delete`() {
        val s = session()
        assertThrows(IllegalArgumentException::class.java) { s.removeCurve(SessionTree.ROOT) }
        val c = s.addCurve(flat, 10L)
        assertThrows(IllegalArgumentException::class.java) { s.removeLastPass(c.id) }
    }

    @Test fun `ids are never reused after a delete`() {
        val s = session()
        val c1 = s.addCurve(flat, 10L); val c2 = s.addCurve(harman, 11L)
        val f1 = fit(s, flat, c1.id); fit(s, harman, c2.id)
        apply(s, f1)
        s.removeCurve(c1.id)
        val c3 = s.addCurve(flat, 12L)
        assertEquals("curve-3", c3.id, "a curve id still in the session is not given out again")
        val f3 = fit(s, flat, c3.id)
        assertEquals("fit-3", f3.id, "fit-1 is named by the kept apply event and fit-2 still exists")
        assertEquals(setOf("fit-2", "fit-3"), s.fits.map { it.id }.toSet())
    }

    @Test fun `before any delete the next ids are what they always were`() {
        val s = session()
        assertEquals("fit-1", s.nextFitId())
        val c = s.addCurve(flat, 10L); fit(s, flat, c.id); fit(s, flat, c.id)
        assertEquals("fit-3", s.nextFitId())
        assertEquals("curve-2", s.addCurve(harman, 11L).id)
    }

    @Test fun `a delete survives the session file and shows in the export`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val s = session()
        val c1 = s.addCurve(flat, 10L); val c2 = s.addCurve(harman, 11L)
        val f1 = fit(s, flat, c1.id); fit(s, harman, c2.id)
        apply(s, f1)
        val rec = SessionRecorder(store, s, onError = { throw it })
        rec.removeCurve(c1.id)
        val back = store.load(s.id)!!
        back.syncTree()
        assertEquals(listOf(c2.id), back.curves.map { it.id })
        assertNull(back.appliedNodeId)
        assertTrue(back.events.any { it.fitId == SessionTree.DELETED_FIT_PREFIX + f1.id })
        val exported = SessionFile.encode(back)
        assertFalse(exported.contains("\"${c1.id}\""), "the deleted curve is gone from the file")
    }
}
