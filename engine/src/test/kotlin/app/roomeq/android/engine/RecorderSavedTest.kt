package app.roomeq.android.engine

import app.roomeq.android.core.target.BuiltInTargets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** [SessionRecorder.save] says whether the file was written, and calls its onSaved only then. */
class RecorderSavedTest {
    private fun session() = SavedSession("20261205-120000-x-0001", 1, 2, "t", 40, "p", "Speaker", "50", MeasureKind.RAW, SessionStatus.IN_PROGRESS, SessionSettings("p", "Speaker", BuiltInTargets.FLAT))

    @Test fun `onSaved runs after a written file and not after a refused or failed save`(@TempDir dir: File) {
        val dirStore = File(dir, "sessions")
        var saved = 0; val errors = ArrayList<Throwable>()
        val s = session()
        val rec = SessionRecorder(FileSessionStore(dirStore), s, onError = { errors += it }, onSaved = { saved++ })
        assertFalse(rec.save(), "nothing measured yet: no file is written")
        assertEquals(0, saved)
        s.positions += Fixtures.session("example-room-1.json")!!.positions.first()
        assertTrue(rec.save()); assertEquals(1, saved); assertTrue(File(dirStore, "${s.id}.json").isFile)
        // the storage goes away: the write fails, the error is reported and onSaved is not called
        dirStore.deleteRecursively(); dirStore.writeText("not a folder")
        assertFalse(rec.save()); assertEquals(1, saved); assertEquals(1, errors.size)
    }
}
