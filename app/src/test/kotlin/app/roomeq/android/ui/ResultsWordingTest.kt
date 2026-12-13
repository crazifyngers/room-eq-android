package app.roomeq.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Wording and number rules of the session screens that need no Android: marked harmonic values, the shared volume text. */
class ResultsWordingTest {
    private val nb = "\u00A0"

    @Test fun `a harmonic value over its limit is marked and one under it is not`() {
        val view = ResultsViewMarks
        assertEquals("3.4 !", view.marked(3.4, 3.0))
        assertEquals("2.9", view.marked(2.9, 3.0))
        assertEquals("—", view.marked(null, 3.0))
        assertEquals("0.62 !", view.marked(0.62, 0.5))
    }

    @Test fun `the engine and the screens format a volume the same way`() {
        assertEquals("32${nb}%", app.roomeq.android.core.DisplayFmt.volume("32"))
        assertEquals("48${nb}kHz", app.roomeq.android.core.DisplayFmt.hz(48000.0))
        assertEquals(Fmt.hzU(48000.0), app.roomeq.android.core.DisplayFmt.hz(48000.0))
        assertEquals(Fmt.hzU(45.27), app.roomeq.android.core.DisplayFmt.hz(45.27))
        assertEquals(Fmt.dbU(-3.24), app.roomeq.android.core.DisplayFmt.db(-3.24))
        assertEquals(Fmt.dbfsU(-24.5), app.roomeq.android.core.DisplayFmt.dbfs(-24.5))
    }

    @Test fun `spots with the same warnings are named as a group`() {
        assertEquals("Spot 2", ResultsView.groupName(listOf("Spot 2")))
        assertEquals("Spots 1 (main spot) and 2", ResultsView.groupName(listOf("Spot 1 (MLP)", "Spot 2")))   // a name saved before the rename reads like a new one
        assertEquals("Spots 1 (main spot) and 2", ResultsView.groupName(listOf("Spot 1 (main spot)", "Spot 2")))
        assertEquals("Spots 1 to 3", ResultsView.groupName(listOf("Spot 1 (MLP)", "Spot 2", "Spot 3").map { it }))
        assertEquals("Spots 1, 3 and 4", ResultsView.groupName(listOf("Spot 1", "Spot 3", "Spot 4")))
    }
}
