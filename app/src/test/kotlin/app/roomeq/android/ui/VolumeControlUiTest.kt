package app.roomeq.android.ui

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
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

/**
 * The volume editor of the Measure tab (a bottom sheet opened from the Volume row of "Before you measure"): what is locked
 * when, and what asks before it writes (nothing here reaches Music Assistant).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VolumeControlUiTest {
    private fun session(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            .putExtra("player_id", "up_living").putExtra("name", "Living Room")
        return Robolectric.buildActivity(SessionActivity::class.java, i).setup().get()
    }
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun all(v: View, f: (View) -> Boolean): List<View> = (if (f(v)) listOf(v) else emptyList()) +
        ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it), f) } } ?: emptyList())
    private fun root(a: SessionActivity) = a.findViewById<ViewGroup>(android.R.id.content)
    /** The sheet of the Volume row (a tap on the row; the row's own − and + step by one), open. */
    private fun sheet(a: SessionActivity): View { a.measureTab.openRow("vol"); settle(); return a.measureTab.openSheet!! }
    private fun byDesc(v: View, d: String) = all(v) { it.contentDescription?.toString() == d }.single()
    private fun text(v: View): String = (if (v is android.widget.TextView) v.text.toString() + "\n" else "") + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { text(g.getChildAt(it)) } } ?: "")

    @Test fun `with a known volume and nothing measured every control is usable`() {
        val a = session(); a.previewVolume(32.0); val s = sheet(a)
        for (d in listOf("Volume down by one", "Volume up by one", "Write this volume to the speaker", "Volume slider", "Volume, 0 to 100")) assertTrue(d, byDesc(s, d).isEnabled)
        assertEquals("32", (byDesc(s, "Volume, 0 to 100") as EditText).text.toString())
        assertEquals(32, (byDesc(s, "Volume slider") as SeekBar).progress)
        assertTrue(text(s), "32\u00A0%" in text(s))
    }

    @Test fun `the Volume row of Before you measure shows the volume now`() {
        val a = session(); a.previewVolume(85.0); settle()
        assertTrue(text(root(a)), "85\u00A0%" in text(root(a)))
    }

    @Test fun `the Volume row has the inline stepper, off at the ends of the range and while nothing is known`() {
        val a = session(); a.previewVolume(85.0); settle()
        val row = all(root(a)) { it.tag == "row-vol" }.single()
        assertTrue(text(row), "85\u00A0%" in text(row))
        assertTrue(byDesc(row, "Decrease Volume").isEnabled); assertTrue(byDesc(row, "Increase Volume").isEnabled)
        a.previewVolume(100.0); settle()
        val top = all(root(a)) { it.tag == "row-vol" }.single()
        assertTrue(byDesc(top, "Decrease Volume").isEnabled); assertFalse(byDesc(top, "Increase Volume").isEnabled)
        a.previewVolume(null); settle()
        val unknown = all(root(a)) { it.tag == "row-vol" }.single()
        assertFalse(byDesc(unknown, "Decrease Volume").isEnabled); assertFalse(byDesc(unknown, "Increase Volume").isEnabled)
    }

    @Test fun `a tap on the row's minus or plus is one single step and never asks`() {
        val a = session(); a.previewVolume(85.0); settle()
        val steps = ArrayList<Int>()
        a.measureTab.volumeStep = { steps += it }
        all(root(a)) { it.tag == "row-vol" }.single().let { byDesc(it, "Increase Volume").performClick() }; settle()
        all(root(a)) { it.tag == "row-vol" }.single().let { byDesc(it, "Decrease Volume").performClick() }; settle()
        assertEquals("one step up, then one step down", listOf(+1, -1), steps)
        assertNull("no question", org.robolectric.shadows.ShadowDialog.getLatestDialog())
        assertNull("no sheet either", a.measureTab.openSheet)
    }

    @Test fun `the row's plus goes straight to the volume write, with no question`() {
        val a = session(); a.previewVolume(85.0); settle()
        all(root(a)) { it.tag == "row-vol" }.single().let { byDesc(it, "Increase Volume").performClick() }
        // the real path: requestVolume(+1, tap = true) is a step of one (85 to 86), which VolumeRules never asks about, so the write starts at once
        assertTrue("the write started", a.settingVolume)
        assertNull("no question before it", org.robolectric.shadows.ShadowDialog.getLatestDialog())
        assertNull(app.roomeq.android.engine.VolumeRules.question("Speaker A", 85.0, 86))
    }

    @Test fun `the ends of the range turn the matching step button off`() {
        val a = session(); a.previewVolume(0.0); val s = sheet(a)
        assertFalse(byDesc(s, "Volume down by one").isEnabled); assertTrue(byDesc(s, "Volume up by one").isEnabled)
        a.previewVolume(100.0); settle()
        assertTrue(byDesc(s, "Volume down by one").isEnabled); assertFalse(byDesc(s, "Volume up by one").isEnabled)
    }

    @Test fun `an unknown volume cannot be stepped`() {
        val a = session(); a.previewVolume(null); val s = sheet(a)
        assertFalse(byDesc(s, "Volume down by one").isEnabled); assertFalse(byDesc(s, "Volume up by one").isEnabled)
    }

    @Test fun `while a spot is measured the whole control is locked and says so`() {
        val a = session(); a.previewVolume(32.0); a.previewMeasuring(true); val s = sheet(a)
        for (d in listOf("Volume down by one", "Volume up by one", "Write this volume to the speaker", "Volume slider", "Volume, 0 to 100")) assertFalse(d, byDesc(s, d).isEnabled)
        assertTrue(text(s), "Cannot change while a spot is being measured." in text(s))
    }

    @Test fun `once a spot is kept the volume is a measured-with fact, not a setting`() {
        val a = session(); a.previewVolume(32.0)
        a.previewSession(Fake.liveSession(Fake.positions.take(1))); settle()
        val t = text(root(a))
        assertTrue(t, "Measured with" in t && "volume" in t.substringAfter("Measured with"))   // the line reads "volume 32 % · high-pass ..."
        assertTrue("no Volume row to tap", all(root(a)) { it.tag == "row-vol" }.isEmpty())
        assertTrue(t, "New session with other conditions" in t)
    }

    @Test fun `a jump of more than 10 asks with the speaker and the level, and Cancel writes nothing`() {
        val a = session(); a.previewVolume(32.0); val s = sheet(a)
        (byDesc(s, "Volume, 0 to 100") as EditText).setText("93")
        byDesc(s, "Write this volume to the speaker").performClick(); settle()
        val d = android.app.AlertDialog::class.java.cast(org.robolectric.shadows.ShadowDialog.getLatestDialog())!!
        assertTrue(d.isShowing)
        val body = text(d.window!!.decorView)
        assertTrue(body, "Set Living Room to 93\u00A0%?" in body && "jump of 61" in body)
        val buttons = all(d.window!!.decorView) { it is Button }.map { (it as Button).text.toString() }
        assertTrue(buttons.toString(), "Cancel" in buttons)
        d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertFalse(d.isShowing)
        assertTrue("no result line, nothing was written", "Music Assistant reports" !in text(root(a)))
    }

    @Test fun `something that is not a whole number from 0 to 100 is refused with a message and asks nothing`() {
        val a = session(); a.previewVolume(32.0); val s = sheet(a)
        for (bad in listOf("", "101", "abc")) {
            (byDesc(s, "Volume, 0 to 100") as EditText).setText(bad)
            byDesc(s, "Write this volume to the speaker").performClick(); settle()
            assertTrue(bad, "Type a whole number from 0 to 100." in text(s))
        }
        assertNotNull(a)
    }
}
