package app.roomeq.android

import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.ComparisonRunRecord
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
        // after a restart, a's records are gone (they are in the session) and b's still wait
        restart(dir)
        assertTrue(CompareBridge.pendingFor("a").isEmpty()); assertEquals(1, CompareBridge.pending)
        val sb = session("b"); val sc = session("c")
        assertFalse(CompareBridge.drainInto(sc)); assertTrue(sc.levelMatches.isEmpty())
        assertTrue(CompareBridge.drainInto(sb)); assertEquals(listOf(2_000L), sb.levelMatches.map { it.startedAtMs })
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
}
