package app.roomeq.android.ui

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionSettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.TimeZone

class FitTextTest {
    private fun settings(mlpWeight: Double = 2.0, combineMode: CombineMode = CombineMode.SEAT) =
        SessionSettings("p", "Speaker 1", app.roomeq.android.core.target.BuiltInTargets.all(48_000.0)[0], mlpWeight = mlpWeight, combineMode = combineMode)
    private val NB = "\u00A0"

    @Test fun `weighting options use the decided names`() {
        assertEquals(listOf("Favor the main spot (MLP counts ×2)", "Whole room (all spots equal)"), FitText.weightingOptions(2.0))
        assertEquals("Favor the main spot (MLP counts ×1.5)", FitText.weighting(settings(mlpWeight = 1.5)))
        assertEquals("Whole room (all spots equal)", FitText.weighting(settings(combineMode = CombineMode.ROOM)))
    }

    @Test fun `smoothing is named the same in the summary and in Advanced`() {
        assertEquals("Standard", FitText.smoothingName(1.0))
        assertEquals(FitText.SMOOTHING.map { it.first }, FitText.SMOOTHING.map { FitText.smoothingName(it.second) })
    }

    @Test fun `a time never wraps between the time and AM or PM`() {
        val ny = TimeZone.getTimeZone("America/New_York")
        val ms = Calendar.getInstance(ny).apply { clear(); set(2026, Calendar.DECEMBER, 3, 18, 58, 0) }.timeInMillis
        val s = FitText.noWrapTime(Fmt.dateTime12(ms, ny))
        assertEquals("Dec 3, 2026, 6:58${NB}PM", s)
        assertEquals("6:58${NB}AM", FitText.noWrapTime("6:58 AM"))
        assertEquals("6:58${NB}AM", FitText.noWrapTime("6:58\u202FAM"))
    }

    @Test fun `filter lines read like the dialog example and use Fmt`() {
        assertEquals("Peak 63.0${NB}Hz, +3.0${NB}dB, Q${NB}4.20", FitText.filterLine(Band(BandType.PEAK, 63.0, 3.0, 4.2)))
        assertEquals("High${NB}shelf 8${NB}kHz, -2.0${NB}dB, Q${NB}0.71", FitText.filterLine(Band(BandType.HIGH_SHELF, 8000.0, -2.0, 0.71)))
        assertFalse(FitText.typeName(BandType.HIGH_SHELF).contains(' '))
    }

    @Test fun `engine names get non-breaking units`() {
        assertEquals("Fewest filters, peaks within${NB}1.0${NB}dB (5 filters)", FitText.nbUnits("Fewest filters, peaks within 1.0 dB (5 filters)"))
    }

    @Test fun `apply dialog body is short and has no parenthetical`() {
        val b = FitText.applyBody("Speaker 1")
        assertEquals("Replaces this app's EQ on Speaker 1 and restarts the music playing now; other filters stay as they are. Undo restores the previous setup.", b)
        assertTrue(b.split(". ").size <= 2)
        assertFalse(b.contains("("))
        assertFalse(b.contains("Write"))
    }

    @Test fun `explanations do not repeat the choice name and use the new words`() {
        val t = FitText.explanation("peaks_tight", 0.3, 1.0, 1.5)
        assertTrue(t.contains("no peak left after EQ is more than 1.0${NB}dB higher than Most accurate"))
        assertFalse(t.contains("highest leftover"))
        assertTrue(FitText.explanation("accurate", 0.3, 1.0, 1.5).startsWith("The lowest bass-weighted error"))
    }

    @Test fun `jargon notes become plain`() {
        val n = FitText.plainNote("Not tried: Low shelf + peaks (shelf not allowed, or the response does not stay on one side of the target for 1/2 octave at that end).")
        assertTrue(n.startsWith("Shelf layouts skipped: Low shelf + peaks."))
        assertFalse(n.contains("Not tried"))
        assertEquals("Other note.", FitText.plainNote("Other note."))
    }

    @Test fun `compare headings are the full choice names`() {
        val nb = NB
        val name = { k: String -> "picked $k" }
        assertEquals("Most${nb}accurate", FitText.compareTitle(listOf(SessionMath.OPTION_ACCURATE), "1.0", "1.5", name))
        assertEquals("Fewest filters, peaks within 1.0${nb}dB", FitText.compareTitle(listOf(SessionMath.OPTION_TIGHT), "1.0", "1.5", name))
        assertEquals("Fewest filters, peaks within 1.5${nb}dB", FitText.compareTitle(listOf(SessionMath.OPTION_GOAL), "1.0", "1.5", name))
        assertEquals("Fewest filters, peaks within 1.0${nb}dB or 1.5${nb}dB (same${nb}result)", FitText.compareTitle(listOf(SessionMath.OPTION_TIGHT, SessionMath.OPTION_GOAL), "1.0", "1.5", name))
        assertEquals("Fewest filters, peaks within 1.5${nb}dB (same${nb}result)", FitText.compareTitle(listOf(SessionMath.OPTION_TIGHT, SessionMath.OPTION_GOAL), "1.5", "1.5", name))
    }

    @Test fun `the choice explanations say bass-weighted error`() {
        for (k in listOf("peaks_tight", "peaks_goal")) {
            val t = SessionMath.optionExplanation(k, 0.3, 1.0, 1.5)
            assertTrue(t.contains("bass-weighted error") && !t.contains("average error"), t)
        }
        assertTrue(FitText.explanation("peaks_tight", 0.3, 1.0, 1.5).contains("bass-weighted error"))
    }
}
