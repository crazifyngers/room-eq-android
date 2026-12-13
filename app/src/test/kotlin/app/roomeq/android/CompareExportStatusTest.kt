package app.roomeq.android

import app.roomeq.android.ui.CompareText
import app.roomeq.android.ui.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The level-match "Export details" status says what really happened to the file and to the clipboard. */
class CompareExportStatusTest {
    @Test fun `copied is only said when the copy worked`() {
        val ok = CompareText.exportDetailsStatus("/storage/Download/x.txt", true, 900)
        assertEquals(Tone.OK, ok.second); assertTrue(ok.first.contains("saved to /storage/Download/x.txt and copied"))
        val noCopy = CompareText.exportDetailsStatus("/storage/Download/x.txt", false, 900)
        assertEquals(Tone.WARN, noCopy.second); assertFalse(noCopy.first.contains("and copied")); assertTrue(noCopy.first.contains("could NOT be copied", ignoreCase = true))
        val noSave = CompareText.exportDetailsStatus(null, true, 900)
        assertEquals(Tone.WARN, noSave.second); assertTrue(noSave.first.contains("NOT be saved"))
        val neither = CompareText.exportDetailsStatus(null, false, 900)
        assertEquals(Tone.ERROR, neither.second); assertFalse(neither.first.contains("and copied")); assertTrue(neither.first.contains("NOT be saved") && neither.first.contains("NOT be copied"))
    }
}
