package app.roomeq.android.ui

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Both Stop buttons ask before they cancel a running spot (the Measure card's and the step sheet's). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StopConfirmTest {
    private fun session(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            .putExtra("player_id", "up_living").putExtra("name", "Living Room").putExtra("kind", "RAW")
        return Robolectric.buildActivity(SessionActivity::class.java, i).setup().get()
    }

    private fun buttons(v: View): List<Button> = (if (v is Button) listOf(v) else emptyList()) +
        ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { buttons(g.getChildAt(it)) } } ?: emptyList())

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun `nothing is asked when no spot runs`() {
        val a = session()
        assertNull(a.askStop())
        assertEquals(0, a.stopConfirmed)
    }

    @Test fun `the Stop measuring button on the Measure card asks first and Keep measuring changes nothing`() {
        val a = session(); a.showScreen("measure"); a.previewMeasuring(true); settle()
        val stop = buttons(a.findViewById<ViewGroup>(android.R.id.content)).first { it.text.toString() == "Stop measuring" }
        assertTrue(stop.isEnabled)
        stop.performClick(); settle()
        val d = android.app.AlertDialog::class.java.cast(org.robolectric.shadows.ShadowDialog.getLatestDialog())!!
        assertTrue(d.isShowing)
        assertEquals(0, a.stopConfirmed)   // pressing the button alone cancels nothing
        val texts = buttons(d.window!!.decorView).map { it.text.toString() }
        assertTrue(texts.toString(), "Keep measuring" in texts && "Stop" in texts && "Cancel" !in texts)
        val body = allText(d.window!!.decorView)
        assertTrue(body, "Stop measuring?" in body && "compression check" in body)
        d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertFalse(d.isShowing)
        assertEquals(0, a.stopConfirmed)
    }

    @Test fun `Stop in the question stops, and a second press while it is open does not stack a dialog`() {
        val a = session(); a.previewMeasuring(true); settle()
        val d1 = a.askStop()!!; val d2 = a.askStop()!!
        assertTrue(d1 === d2)
        d1.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertEquals(1, a.stopConfirmed)
    }

    @Test fun `the spot card's Stop (a red outline on the card) asks first too`() {
        val a = session(); a.previewMeasuring(true); settle()
        val m = StepChecklist(StepPlan("Spot 1 (MLP)", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, firstSpot = true, prepares = true, title = "Spot 1 (main spot)"))
        a.previewSpotCard(m, null); settle()
        val stop = buttons(a.findViewById<ViewGroup>(android.R.id.content)).first { it.text.toString() == "Stop" }
        assertEquals(app.roomeq.android.ui.kit.KitButton.Kind.DESTRUCTIVE, (stop as app.roomeq.android.ui.kit.KitButton).kind)
        stop.performClick(); settle()
        val d = org.robolectric.shadows.ShadowDialog.getLatestDialog() as android.app.AlertDialog
        assertTrue(d.isShowing); assertEquals(0, a.stopConfirmed)
        d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertEquals(1, a.stopConfirmed)
    }

    @Test fun `the question closes by itself when the spot ends`() {
        val a = session(); a.previewMeasuring(true); settle()
        val d = a.askStop()!!
        assertTrue(d.isShowing)
        a.dismissStopAsk(); settle()
        assertFalse(d.isShowing)
        assertNotNull(a)
    }

    private fun allText(v: View): String = (if (v is android.widget.TextView) v.text.toString() + "\n" else "") +
        ((v as? ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { allText(g.getChildAt(it)) } } ?: "")
}
