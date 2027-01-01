package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.CaptureCutShortException
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.SavedSession
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** What the dialogs about measuring a spot again say when there is an earlier one, or a curve fitted from it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RepeatDialogsTest {
    private fun activity(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            .putExtra("player_id", "up_living").putExtra("name", "Living Room").putExtra("kind", "RAW")
        return Robolectric.buildActivity(SessionActivity::class.java, i).setup().get()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun views(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())

    private fun dialog(): View = AlertDialog::class.java.cast(ShadowDialog.getLatestDialog())!!.window!!.decorView
    private fun text(v: View) = views(v).filterIsInstance<TextView>().joinToString("\n") { it.text.toString() }
    private fun buttons(v: View) = views(v).filterIsInstance<Button>().map { it.text.toString() }.filter { it.isNotEmpty() }

    /** The second spot 20 dB under the others. */
    private val oneQuiet: List<PositionResult> = Fake.positions.mapIndexed { i, p -> if (i == 1) p.copy(signalRmsDbfs = p.signalRmsDbfs - 20) else p }

    private fun quietDialog(s: SavedSession): View {
        val a = activity()
        a.previewSession(s); settle()
        a.spotKept(null); settle()
        return dialog()
    }

    private val curvesStay = "Your curves and the speaker's EQ stay as they are until you fit and apply again."

    @Test fun `after an Apply the dialog says the EQ is switched off for the new recording`() {
        val a = activity()
        val s = Fake.savedSession().first
        s.positions[1] = s.positions[1].copy(signalRmsDbfs = s.positions[1].signalRmsDbfs - 20)
        a.previewSession(s); settle()
        SessionActivity::class.java.getDeclaredField("applied").apply { isAccessible = true }.setBoolean(a, true)
        a.spotKept(null); settle()
        val d = dialog()
        assertTrue(text(d), "The speaker's EQ is switched off while it is measured" in text(d))
        assertFalse(text(d), curvesStay in text(d))
    }

    @Test fun `a much quieter spot can be measured again while no curve is fitted`() {
        val d = quietDialog(Fake.liveSession(oneQuiet))
        assertTrue(buttons(d).toString(), "Measure again" in buttons(d) && "Keep" in buttons(d))
        assertFalse(text(d), curvesStay in text(d))
    }

    @Test fun `with a curve fitted it can be measured again too, and the dialog says the curves and EQ stay`() {
        val s = Fake.savedSession().first
        s.positions[1] = s.positions[1].copy(signalRmsDbfs = s.positions[1].signalRmsDbfs - 20)
        val d = quietDialog(s)
        assertTrue(buttons(d).toString(), "Measure again" in buttons(d) && "Keep" in buttons(d))
        assertTrue(text(d), curvesStay in text(d))
    }

    private fun cutShort(earlier: String?): String {
        val a = activity()
        val m = SessionActivity::class.java.declaredMethods.first { it.name == "askCutShort" && it.parameterCount == 4 }
        m.isAccessible = true
        val again: () -> Unit = {}
        m.invoke(a, "Spot 2", CaptureCutShortException(), earlier, again); settle()
        return text(dialog())
    }

    @Test fun `a new spot cut short was not kept`() {
        val t = cutShort(null)
        assertTrue(t, "so Spot 2 was not kept." in t && "still kept" !in t)
    }

    @Test fun `a repeat cut short says the earlier spot is still kept`() {
        val t = cutShort("Spot 2")
        assertTrue(t, "The earlier Spot 2 is still kept." in t && "Spot 2 was not kept" !in t)
    }
}
