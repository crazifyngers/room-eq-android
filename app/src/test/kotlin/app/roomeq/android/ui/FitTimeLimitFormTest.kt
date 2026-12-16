package app.roomeq.android.ui

import android.app.Activity
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.ui.kit.ValueRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The fit's optional time limit in the Advanced settings of the fit settings sheet (FitSettingsForm): off by default, 30 s when switched
 * on, validated in its small editor sheet, shown again; a refine pass has none.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class FitTimeLimitFormTest {
    private val base = SessionSettings("player_a", "Speaker A", BuiltInTargets.FLAT)

    /** The form on a plain activity: the sheet and its editors are shown in the activity's content frame, as the Curves screen does. */
    private class Rig(val form: FitSettingsForm) {
        val sheet get() = form.sheet
        /** The row of the Advanced list (tagged "set-time-limit"). */
        fun row(): ValueRow = ShotKit.tagged(form.sheet, "set-time-limit") as ValueRow
        /** The row's value text on the right ("Off", "45 s"). */
        fun value(): String = ((row().trailingView as TextView).text.toString()).replace(Fmt.NB, " ")
        /** Taps the row: the small editor opens (form.lastEditor). */
        fun open(): app.roomeq.android.ui.kit.BottomSheetView { row().performClick(); return form.lastEditor!! }
    }

    private fun form(settings: SessionSettings = base, kind: MeasureKind = MeasureKind.RAW): Rig {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = a.findViewById<FrameLayout>(android.R.id.content)
        val f = FitSettingsForm(a, settings, settings, kind, stereo = false, sideLevel = null, mode = FitSheetMode.CURVE, present = { it.showIn(host) }) { }
        f.sheet.showIn(host)
        f.advanced.expanded = true
        return Rig(f)
    }

    private fun field(ed: android.view.View) = ShotKit.tagged(ed, "field-0") as EditText
    private fun done(ed: android.view.View) = ShotKit.tagged(ed, "field-done").performClick()
    private fun error(ed: android.view.View) = ShotKit.tagged(ed, "field-error") as TextView

    @Test fun `off by default, so the fit waits until the search finishes`() {
        val r = form()
        assertNull(r.form.settings.fitTimeLimitSec)
        assertEquals("Off", r.value())
        // the editor opens with the switch off and the usual 30 s ready in the box
        val ed = r.open()
        assertEquals("sheet-edit", ed.tag)
        assertEquals("30", field(ed).text.toString())
        // Done with the switch off keeps it off, whatever the box says
        field(ed).setText("abc"); done(ed)
        assertFalse("closed", ed.isShowing)
        assertNull(r.form.settings.fitTimeLimitSec); assertEquals("Off", r.value())
    }

    @Test fun `switched on it takes seconds, default 30, and is checked`() {
        val r = form()
        var ed = r.open()
        ShotKit.tagged(ed, "time-limit-on").performClick()
        done(ed)
        assertEquals(30, r.form.settings.fitTimeLimitSec)
        assertEquals("30 s", r.value())
        assertFalse("Done closes the editor", ed.isShowing)
        // again: the editor shows the saved value; 90 is taken
        ed = r.open()
        assertEquals("30", field(ed).text.toString())
        field(ed).setText("90"); done(ed)
        assertEquals(90, r.form.settings.fitTimeLimitSec); assertEquals("90 s", r.value())
        // anything that is not whole seconds from 5 to 3600 is refused in words, and the setting stays as it was
        for (bad in listOf("", "2", "abc", "5000", "12.5")) {
            ed = r.open()
            field(ed).setText(bad); done(ed)
            assertTrue("'$bad' is refused: the editor stays open", ed.isShowing)
            val err = error(ed)
            assertEquals(android.view.View.VISIBLE, err.visibility)
            assertTrue("'$bad': ${err.text}", err.text.toString().contains("Time limit"))
            assertEquals("'$bad' leaves the setting alone", 90, r.form.settings.fitTimeLimitSec)
            ShotKit.tagged(ed, "field-cancel").performClick()
            assertFalse(ed.isShowing)
        }
        // the limits themselves are valid
        for ((text, want) in listOf("5" to 5, "3600" to 3600)) {
            ed = r.open(); field(ed).setText(text); done(ed)
            assertEquals(want, r.form.settings.fitTimeLimitSec)
        }
        // switching it off again clears the limit
        ed = r.open(); ShotKit.tagged(ed, "time-limit-on").performClick(); done(ed)
        assertNull(r.form.settings.fitTimeLimitSec); assertEquals("Off", r.value())
    }

    @Test fun `a saved value is shown again, and a refine form has no time limit`() {
        val r = form(base.copy(fitTimeLimitSec = 45))
        assertEquals(45, r.form.settings.fitTimeLimitSec)
        assertEquals("45 s", r.value())
        val ed = r.open()
        assertEquals("45", field(ed).text.toString())
        done(ed)   // nothing was touched: the value stays
        assertEquals(45, r.form.settings.fitTimeLimitSec)
        // a refine pass fits without a time limit: no row, and the settings it hands back keep none
        val rr = form(base, MeasureKind.REFINE)
        assertTrue(ShotKit.findAll(rr.sheet, { it.tag == "set-time-limit" }).isEmpty())
        assertNotNull(ShotKit.tagged(rr.sheet, "set-new-filters"))
        assertNull(rr.form.settings.fitTimeLimitSec)
    }

    @Test fun `the time limit of the defaults sheet is a row of its own, and Reset brings the built-in off back`() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = a.findViewById<FrameLayout>(android.R.id.content)
        val f = FitSettingsForm(a, base.copy(fitTimeLimitSec = 45), base, MeasureKind.RAW, stereo = false, sideLevel = null, mode = FitSheetMode.DEFAULTS, present = { it.showIn(host) }) { }
        // DEFAULTS shows every setting
        assertNotNull(ShotKit.tagged(f.sheet, "set-time-limit"))
        ShotKit.tagged(f.sheet, "fit-reset").performClick()
        assertNull("Reset in the defaults sheet goes to the built-in values", f.settings.fitTimeLimitSec)
    }
}
