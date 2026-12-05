package app.roomeq.android.ui

import android.content.Intent
import android.widget.CheckBox
import android.widget.EditText
import android.view.View
import android.view.ViewGroup
import app.roomeq.android.HomeActivity
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** v0.2.7: the fit's optional time limit in the Advanced settings: off by default, 30 s when switched on, validated, shown again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FitTimeLimitFormTest {
    private val base = SessionSettings("p", "Living Room", BuiltInTargets.FLAT)

    private fun all(v: View, out: MutableList<View> = mutableListOf()): List<View> { out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out }

    private fun form(kind: MeasureKind = MeasureKind.RAW): Pair<FitForm, View> {
        val a = Robolectric.buildActivity(HomeActivity::class.java, Intent(org.robolectric.RuntimeEnvironment.getApplication(), HomeActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)).setup().get()
        val ui = Ui(a)
        val card = ui.section("Fit")
        return FitForm(ui, kind, card) to ui.root
    }

    @Test fun `off by default, so the fit waits until the search finishes`() {
        val (f, root) = form()
        assertNull(f.read(base).fitTimeLimitSec)
        val sw = all(root).filterIsInstance<CheckBox>().first { it.text.toString() == "Time limit for fitting" }
        assertFalse(sw.isChecked)
        val secs = all(root).filterIsInstance<EditText>().first { it.text.toString() == "30" && !it.isEnabled }
        assertFalse(secs.isEnabled)
    }

    @Test fun `switched on it takes seconds, default 30, and is checked`() {
        val (f, root) = form()
        val sw = all(root).filterIsInstance<CheckBox>().first { it.text.toString() == "Time limit for fitting" }
        sw.isChecked = true
        assertEquals(30, f.read(base).fitTimeLimitSec)
        val secs = all(root).filterIsInstance<EditText>().first { it.text.toString() == "30" }
        assertTrue(secs.isEnabled)
        secs.setText("90"); assertEquals(90, f.read(base).fitTimeLimitSec)
        for (bad in listOf("", "2", "abc", "5000", "12.5")) {
            secs.setText(bad)
            try { f.read(base); fail("accepted '$bad'") } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("Time limit")) }
        }
    }

    @Test fun `a saved value is shown again, and a refine form has no time limit`() {
        val (f, root) = form()
        f.show(base.copy(fitTimeLimitSec = 45))
        assertEquals(45, f.read(base).fitTimeLimitSec)
        f.show(base)
        assertNull(f.read(base).fitTimeLimitSec)
        val (r, rroot) = form(MeasureKind.REFINE)
        assertTrue(all(rroot).filterIsInstance<CheckBox>().none { it.text.toString() == "Time limit for fitting" })
        assertNull(r.read(base).fitTimeLimitSec)
    }
}
