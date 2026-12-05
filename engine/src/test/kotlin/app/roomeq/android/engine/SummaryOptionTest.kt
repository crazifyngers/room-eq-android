package app.roomeq.android.engine

import app.roomeq.android.core.target.BuiltInTargets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** v0.2.6: the Sessions list card shows which option the last Apply wrote, read from the file's summary. */
class SummaryOptionTest {
    private fun session() = SavedSession("id1", 1, 2, "0.2.6", 8, "pid", "Living Room", "30", MeasureKind.RAW, SessionStatus.ENDED,
        SessionSettings("pid", "Living Room", BuiltInTargets.FLAT))

    @Test fun `the summary carries the option of the last apply`() {
        val s = session()
        s.events += SessionEvent(3, SavedSession.EVENT_APPLY, "fit-1", "applied Fewest filters, peaks within 1.0 dB (9 filters): 9 bands", "chosen")
        s.events += SessionEvent(4, SavedSession.EVENT_APPLY, "fit-1", "applied Most accurate (10 filters): 10 bands", SessionMath.OPTION_ACCURATE)
        val sm = SessionFile.summary(SessionFile.encode(s))!!
        assertTrue(sm.applied); assertEquals(SessionMath.OPTION_ACCURATE, sm.appliedOption)
        assertEquals("Most accurate (10 filters)", sm.appliedLabel)
    }

    @Test fun `no option when nothing is applied, after an undo, or in an older file`() {
        val s = session()
        assertNull(SessionFile.summary(SessionFile.encode(s))!!.appliedOption)
        s.events += SessionEvent(3, SavedSession.EVENT_APPLY, "fit-1", "applied", SessionMath.OPTION_TIGHT)
        s.events += SessionEvent(4, SavedSession.EVENT_UNDO, null, "undo")
        val undone = SessionFile.summary(SessionFile.encode(s))!!
        assertEquals(false, undone.applied); assertNull(undone.appliedOption)
        s.events.removeAt(1)
        val old = SessionFile.encode(s).replace(Regex(",?\"applied_option\":\"[a-z_]+\""), "")
        val sm = SessionFile.summary(old)!!
        assertTrue(sm.applied); assertNull(sm.appliedOption)
    }
}
