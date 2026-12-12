package app.roomeq.android.engine

import app.roomeq.android.core.loudness.AbxPlan
import app.roomeq.android.core.loudness.AbxSession
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Random

/** The records the Compare screen makes before any session exists are kept on disk, one file per speaker. */
class PendingCompareStoreTest {
    private fun match(pid: String, at: Long) = LevelMatchRecord(
        at, at + 60_000, pid, "Speaker", 50.0, "p-ref", "Harman",
        listOf(LevelMatchPresetRecord("p1", "Uncorrected", -20.1, -2.5, -22.6, 0.04, false, 0.06, 1), LevelMatchPresetRecord("p-ref", "Harman", -22.6, 0.0, -22.6, 0.15, true, 0.09, 2)),
        1, 2, true, 0.1, 40.0, 16_000.0, 48_000, "noise.wav", "ab".repeat(32), "summary", saved = true, savedAtMs = at + 70_000, notes = listOf("a note"),
    )

    private fun blind(pid: String, at: Long): ComparisonRunRecord {
        val s = AbxSession(AbxPlan(8, Random(1)))
        repeat(8) { i -> s.recordSwitch(); s.answer(i % 2 == 0); if (!s.finished) s.nextTrial() }
        return ComparisonRunRecord("abx", at, at + 90_000, pid, "Speaker", "p1", "Uncorrected", "p-ref", "Harman", true, 8, s.answeredCount, s.correctCount, s.pValue(), s.verdict(), 8, s.logJson())
    }

    @Test fun `records written for a speaker read back equal, after the store object is made again`(@TempDir dir: File) {
        val m = listOf(match("pid-a", 1_000), match("pid-a", 2_000)); val b = listOf(blind("pid-a", 3_000))
        PendingCompareStore(dir).write("pid-a", m, b)
        val back = PendingCompareStore(dir).read("pid-a")
        assertEquals(m, back.levelMatches); assertEquals(b, back.comparisons)
    }

    @Test fun `each speaker has its own file and reads only its own records`(@TempDir dir: File) {
        val st = PendingCompareStore(dir)
        st.write("pid-a", listOf(match("pid-a", 1_000)), emptyList()); st.write("pid-b", listOf(match("pid-b", 5_000)), listOf(blind("pid-b", 6_000)))
        assertEquals(2, dir.listFiles()!!.count { it.name.endsWith(".json") })
        assertEquals(listOf(1_000L), st.read("pid-a").levelMatches.map { it.startedAtMs }); assertTrue(st.read("pid-a").comparisons.isEmpty())
        assertEquals(listOf(5_000L), st.read("pid-b").levelMatches.map { it.startedAtMs }); assertEquals(1, st.read("pid-b").comparisons.size)
        assertTrue(st.read("pid-c").levelMatches.isEmpty())
        assertEquals(setOf("pid-a", "pid-b"), st.readAll().keys)
    }

    @Test fun `writing nothing removes the speaker's file, and a damaged or foreign file reads as nothing`(@TempDir dir: File) {
        val st = PendingCompareStore(dir)
        st.write("pid-a", listOf(match("pid-a", 1_000)), emptyList())
        st.write("pid-a", emptyList(), emptyList())
        assertFalse(dir.listFiles()!!.any { it.name.endsWith(".json") })
        st.write("pid-a", listOf(match("pid-a", 1_000)), emptyList())
        val f = dir.listFiles()!!.single { it.name.endsWith(".json") }
        f.writeText("{ not json")
        assertTrue(st.read("pid-a").levelMatches.isEmpty()); assertTrue(st.readAll().isEmpty())
        // a file of another speaker copied under this speaker's name is not read as this speaker's
        st.write("pid-b", listOf(match("pid-b", 2_000)), emptyList())
        val other = dir.listFiles()!!.filter { it.name.endsWith(".json") }.single { it != f }
        f.writeText(other.readText())
        assertTrue(st.read("pid-a").levelMatches.isEmpty())
    }
}
