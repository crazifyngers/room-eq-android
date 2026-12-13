package app.roomeq.android

import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.engine.ComparisonRunRecord
import app.roomeq.android.engine.FileSessionStore
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.SessionRecorder
import app.roomeq.android.engine.LevelMatchOutcome
import app.roomeq.android.engine.LevelMatchRecord
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.PendingCompareStore
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SessionStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Level matches and A/B or blind runs started from Home are kept on disk per speaker until a session of that speaker takes them. */
class CompareBridgeStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    @After fun clean() { CompareBridge.attach(null); CompareBridge.clear() }

    private fun match(pid: String, at: Long) = LevelMatchRecord.stopped(pid, "Speaker $pid", at, at + 5, LevelMatchOutcome.REFUSED, "reason", 50.0)
    private fun run(pid: String, at: Long) = ComparisonRunRecord("ab", at, at + 60_000, pid, "Speaker $pid", "p1", "Uncorrected", "p2", "Harman", false, 0, 0, 0, null, null, 12, null)
    private fun session(pid: String) = SavedSession("id-$pid", 1, 2, "t", 40, pid, "Speaker $pid", "50", MeasureKind.RAW, SessionStatus.IN_PROGRESS, SessionSettings(pid, "Speaker $pid", BuiltInTargets.FLAT))

    /** The app process dying and starting again: the memory is gone, the files stay. */
    private fun restart(dir: java.io.File) { CompareBridge.attach(null); CompareBridge.clear(); CompareBridge.attach(PendingCompareStore(dir)) }

    @Test fun `records made from Home survive the process and attach only to a session of their own speaker`() {
        val dir = tmp.newFolder("pending")
        CompareBridge.attach(PendingCompareStore(dir))
        CompareBridge.add(match("a", 1_000)); CompareBridge.add(match("b", 2_000)); CompareBridge.add(run("a", 3_000))
        restart(dir)
        assertEquals(listOf(1_000L), CompareBridge.pendingFor("a").map { it.startedAtMs }); assertEquals(listOf(2_000L), CompareBridge.pendingFor("b").map { it.startedAtMs })
        assertEquals(3, CompareBridge.pending)
        // a session of speaker a takes a's records and nothing of b's
        val sa = session("a")
        assertTrue(CompareBridge.drainInto(sa))
        assertEquals(listOf(1_000L), sa.levelMatches.map { it.startedAtMs }); assertEquals(listOf(3_000L), sa.comparisons.map { it.startedAtMs })
        assertEquals(listOf(2_000L), CompareBridge.pendingFor("b").map { it.startedAtMs })
        // the session file holds them (its save committed them): after a restart a's records are gone and b's still wait
        CompareBridge.commit(sa.id)
        restart(dir)
        assertTrue(CompareBridge.pendingFor("a").isEmpty()); assertEquals(1, CompareBridge.pending)
        val sb = session("b"); val sc = session("c")
        assertFalse(CompareBridge.drainInto(sc)); assertTrue(sc.levelMatches.isEmpty())
        assertTrue(CompareBridge.drainInto(sb)); assertEquals(listOf(2_000L), sb.levelMatches.map { it.startedAtMs })
        CompareBridge.commit(sb.id)
        restart(dir); assertEquals(0, CompareBridge.pending)
    }

    @Test fun `the newest ten attempts per speaker are kept on disk too, and a same-start attempt replaces its earlier record`() {
        val dir = tmp.newFolder("pending")
        CompareBridge.attach(PendingCompareStore(dir))
        for (i in 1..12) CompareBridge.add(match("a", 1_000L * i))
        CompareBridge.add(match("a", 12_000).copy(outcome = LevelMatchOutcome.SAVED))
        restart(dir)
        assertEquals(10, CompareBridge.pendingFor("a").size); assertEquals(3_000L, CompareBridge.pendingFor("a").first().startedAtMs)
        assertEquals(LevelMatchOutcome.SAVED, CompareBridge.pendingFor("a").last().outcome)
    }

    @Test fun `without a store the bridge works in memory, and a write that fails is reported but loses nothing`() {
        CompareBridge.add(match("a", 1_000)); assertEquals(1, CompareBridge.pendingFor("a").size); assertNull(CompareBridge.lastStoreError)
        CompareBridge.clear()
        val blocked = tmp.newFile("not-a-folder")
        CompareBridge.attach(PendingCompareStore(java.io.File(blocked, "inside")))
        CompareBridge.add(match("a", 2_000))
        assertEquals("the record is still waiting in memory", 1, CompareBridge.pendingFor("a").size)
        assertTrue(CompareBridge.lastStoreError != null)
    }

    private fun spot(): PositionResult {
        val grid = LogGrid.forSampleRate(48_000)
        return PositionResult("Spot 1", true, MeasureMode.SWEEP_SPOTS, FrequencyResponse(grid, DoubleArray(grid.size) { -30.0 }), emptyList(), null, emptyList(), -12.0, 0, -70.0, -30.0, 40L)
    }

    @Test fun `a session that took the records keeps them on disk until its file is written, and a failed save loses nothing`() {
        val dir = tmp.newFolder("pending")
        CompareBridge.attach(PendingCompareStore(dir))
        CompareBridge.add(match("a", 1_000)); CompareBridge.add(run("a", 3_000))
        // the session takes them; the app dies before it saves: they are still on disk
        val killed = session("a")
        assertTrue(CompareBridge.drainInto(killed))
        restart(dir)
        assertEquals(listOf(1_000L), CompareBridge.pendingFor("a").map { it.startedAtMs }); assertEquals(2, CompareBridge.pending)
        // a save that fails (the sessions folder is gone) does not commit: after a restart the records still wait
        val sessions = tmp.newFolder("sessions")
        val sa = session("a")
        val errors = ArrayList<Throwable>()
        val rec = SessionRecorder(FileSessionStore(sessions), sa, onError = { errors += it }, onSaved = { CompareBridge.commit(sa.id) })
        assertTrue(CompareBridge.drainInto(sa)); sa.positions += spot()
        sessions.deleteRecursively(); sessions.writeText("not a folder")
        assertFalse(rec.save()); assertEquals(1, errors.size)
        restart(dir)
        assertEquals("the records are still on disk after the failed save", 2, CompareBridge.pending)
        // a session that is closed without a save gives them back to the waiting list in the same process
        val closed = session("a")
        assertTrue(CompareBridge.drainInto(closed)); assertEquals(0, CompareBridge.pending)
        CompareBridge.release(closed.id)
        assertEquals(2, CompareBridge.pending)
        // the save that works commits them: they are in the session file, and gone from the waiting files
        val ok = tmp.newFolder("sessions-ok")
        val sb = session("a")
        val store = FileSessionStore(ok)
        val rec2 = SessionRecorder(store, sb, onSaved = { CompareBridge.commit(sb.id) })
        assertTrue(CompareBridge.drainInto(sb)); sb.positions += spot()
        assertTrue(rec2.save())
        val loaded = store.load(sb.id)!!
        assertEquals(listOf(1_000L), loaded.levelMatches.map { it.startedAtMs }); assertEquals(listOf(3_000L), loaded.comparisons.map { it.startedAtMs })
        restart(dir)
        assertEquals(0, CompareBridge.pending)
    }

    @Test fun `adding a record says whether it reached the disk`() {
        assertTrue("no store: memory only counts as kept", CompareBridge.add(match("a", 1_000)))
        CompareBridge.clear()
        CompareBridge.attach(PendingCompareStore(tmp.newFolder("pending")))
        assertTrue(CompareBridge.add(match("a", 1_000))); assertTrue(CompareBridge.add(run("a", 2_000)))
        CompareBridge.clear()
        val blocked = tmp.newFile("not-a-folder")
        CompareBridge.attach(PendingCompareStore(java.io.File(blocked, "inside")))
        assertFalse(CompareBridge.add(match("a", 3_000))); assertTrue(CompareBridge.lastStoreError != null)
        assertFalse(CompareBridge.add(run("a", 4_000)))
        assertEquals("both records are still waiting in memory", 2, CompareBridge.pending)
    }

    @Test fun `the newest ten A-B runs per speaker are kept, and a run that began at the same moment replaces its earlier record`() {
        val dir = tmp.newFolder("pending")
        CompareBridge.attach(PendingCompareStore(dir))
        for (i in 1..12) CompareBridge.add(run("a", 1_000L * i))
        CompareBridge.add(run("a", 12_000))
        restart(dir)
        assertEquals(10, CompareBridge.pending)
    }
}
