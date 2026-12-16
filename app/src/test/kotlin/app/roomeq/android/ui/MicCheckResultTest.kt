package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.LevelCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import app.roomeq.android.engine.MeasurementCancelled
import app.roomeq.android.core.analysis.MicCal
import java.io.File

/**
 * The mic level check always ends in a dialog titled for its outcome: finished (pass and fail per check), failed and stopped.
 * Also renders each ending, light and dark, into build/screenshots-micresult/<light|dark>/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class MicCheckResultTest {
    private fun session(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            .putExtra("player_id", "up_living").putExtra("name", "Living Room").putExtra("kind", "RAW")
        return Robolectric.buildActivity(SessionActivity::class.java, i).setup().get()
    }
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun texts(v: View): String = (if (v is TextView) v.text.toString() + "\n" else "") +
        ((v as? ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { texts(g.getChildAt(it)) } } ?: "")
    private fun buttons(v: View): List<String> = (if (v is Button) listOf(v.text.toString()) else emptyList()) +
        ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { buttons(g.getChildAt(it)) } } ?: emptyList())

    private fun check(d: AlertDialog?, title: String, vararg expect: String): AlertDialog {
        assertNotNull(d); settle()
        assertTrue(d!!.isShowing)
        val t = texts(d.window!!.decorView).replace("\u00A0", " ")
        if (title.isNotEmpty()) assertEquals(title, texts(d.window!!.decorView).lineSequence().first { it.isNotBlank() }.replace("\u00A0", " ")); assertTrue(t, "Mic check finished" !in t)
        expect.forEach { assertTrue("$it in: $t", it in t) }
        val b = buttons(d.window!!.decorView)
        assertTrue(b.toString(), "Done" in b && "Run again" in b)
        return d
    }

    private val good = LevelCheck(-71.4, -52.3, 0, 48000, emptyList())
    private val bad = LevelCheck(-38.0, -1.0, 12, 48000, listOf("x"))

    /** The filled (bold, with a background) button is the primary one; the other is a plain text button. */
    private fun primaryOf(d: AlertDialog): String {
        settle()
        val done = d.getButton(AlertDialog.BUTTON_POSITIVE); val again = d.getButton(AlertDialog.BUTTON_NEGATIVE)
        assertEquals(DialogRole.EXPECTED, done.tag); assertEquals(DialogRole.ALTERNATIVE, again.tag)
        assertEquals("Done", done.text.toString()); assertEquals("Run again", again.text.toString())
        fun filled(b: Button) = b.background != null && b.typeface.isBold
        assertTrue("exactly one button is filled", filled(done) != filled(again))
        return if (filled(done)) "Done" else "Run again"
    }

    @Test fun `Done is the filled button in every ending and Run again never is`() {
        val a = session()
        assertEquals("passed: Done", "Done", primaryOf(a.micResultFinished(good)!!))
        assertEquals("problems: Done", "Done", primaryOf(a.micResultFinished(bad)!!))
        assertEquals("stopped: Done", "Done", primaryOf(a.micResultStopped()!!))
        assertEquals("failed: Done", "Done", primaryOf(a.micResultFailed("IllegalStateException: could not open the mic")!!))
    }

    @Test fun `finished with every check passed`() {
        val d = check(session().micResultFinished(good), "Mic check passed", "All checks passed", "Pass · The mic hears something", "Pass · No clipping")
        assertFalse(texts(d.window!!.decorView), "Fail" in texts(d.window!!.decorView))
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertFalse(d.isShowing)   // Done closes it and the user is back where they were
    }

    @Test fun `problems found lists the failed checks first`() {
        val t = texts(check(session().micResultFinished(bad), "Mic check: problems found").window!!.decorView)
        assertTrue(t, t.indexOf("Fail · ") in 0 until t.indexOf("Pass · "))
    }

    @Test fun `stopped by a cancel says why and is not a failure`() {
        val t = texts(check(session().micResultStopped("The check was cancelled."), "Mic check stopped", "cancelled").window!!.decorView)
        assertFalse(t, "Fail ·" in t)
    }

    @Test fun `finished with checks failed says which and what to do`() {
        check(session().micResultFinished(bad), "Mic check: problems found", "2 of 3 checks failed", "Fail · The room is quiet enough", "Fail · No clipping", "Quiet the room", "lower the mic gain")
    }

    @Test fun `failed ending is the same dialog`() { check(session().micResultFailed("IllegalStateException: could not open the mic"), "Mic check failed to run", "could not run", "could not open the mic") }

    @Test fun `stopped ending is the same dialog`() { check(session().micResultStopped(), "Mic check stopped", "You pressed Stop", "stopped before it finished", "nothing was saved") }

    // ---------------------------------------------------------------- the picker closes, the calibration state is green
    private fun shown() = ShadowDialog.getShownDialogs().filter { it.isShowing }

    private fun openPicker(a: SessionActivity) { a.measureTab.openRow("mic"); settle(); assertTrue("the picker is open", a.measureTab.micSheetOpen()) }

    private fun assertOnlyResult(a: SessionActivity, title: String) {
        settle()
        assertFalse("the picker is closed", a.measureTab.micSheetOpen())
        val open = shown()
        assertEquals("only the result dialog is open: " + open.map { it.javaClass.simpleName }, 1, open.size)
        assertTrue(texts(open[0].window!!.decorView), title in texts(open[0].window!!.decorView).replace("\u00A0", " "))
    }

    @Test fun `every ending closes the picker and leaves only the result dialog`() {
        val a = session(); a.previewMic(true, MicCal.parse(Fake.CAL_TEXT), "x.txt")
        openPicker(a); a.micCheckDone(good); assertOnlyResult(a, "Mic check passed")
        shown().forEach { it.dismiss() }
        openPicker(a); a.micCheckDone(bad); assertOnlyResult(a, "Mic check: problems found")
        shown().forEach { it.dismiss() }
        openPicker(a); a.micCheckFailed(MeasurementCancelled()); assertOnlyResult(a, "Mic check stopped")
        shown().forEach { it.dismiss() }
        openPicker(a); a.micCheckFailed(IllegalStateException("could not open the mic")); assertOnlyResult(a, "Mic check failed to run")
    }

    @Test fun `starting the check closes the picker at once and the real run ends in one result dialog`() {
        val a = session(); a.previewMic(true, MicCal.parse(Fake.CAL_TEXT), "x.txt")
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        openPicker(a)
        a.levelCheck(); settle()
        assertFalse("the picker closed when the check started", a.measureTab.micSheetOpen())
        val end = System.currentTimeMillis() + 15_000
        while (a.micResult == null && System.currentTimeMillis() < end) { Thread.sleep(50); settle() }
        assertNotNull("the check ended in a dialog (no mic in the test: it could not run)", a.micResult)
        assertOnlyResult(a, "Mic check")
    }

    private fun tagged(v: View, tag: String): View? = if (v.tag == tag) v else (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { tagged(g.getChildAt(it), tag) } }

    @Test fun `a valid calibration file shows as Calibrated in the Before you measure row, green with a check mark in the picker and the result dialog`() {
        val a = session(); a.previewMic(true, MicCal.parse(Fake.CAL_TEXT), "mic.txt", good)
        val pal = Pal.of(a)
        // the Microphone row of the Measure tab's checklist says "Calibrated" (the green check mark is in the picker and the result dialog)
        val row = tagged(a.shellView.root, "row-mic")!!
        val rt = texts(row)
        assertTrue(rt, "calibrated" in rt.lowercase() && "no calibration file" !in rt.lowercase())
        openPicker(a)
        val callout = tagged(a.measureTab.openSheet!!, "cal-status") as TextView
        assertTrue(callout.text.toString(), callout.text.startsWith("\u2713 Calibration file loaded"))
        assertEquals(pal.okFg, callout.currentTextColor)
        a.measureTab.closeMicSheet(); settle()
        val d = a.micResultFinished(good)!!; settle()
        val line = tagged(d.window!!.decorView, "check-rows")!!.let { r -> (r as ViewGroup).let { g -> (0 until g.childCount).map { g.getChildAt(it) as TextView }.first { "Calibration file" in it.text } } }
        assertTrue(line.text.toString(), line.text.startsWith("\u2713 Loaded"))
        assertEquals(pal.okFg, line.currentTextColor)
    }

    @Test fun `a missing calibration file stays amber with its reason`() {
        val a = session(); a.previewMic(true, null, null, good)
        val pal = Pal.of(a)
        val s = a.calStatus()
        assertEquals(Tone.WARN, s.tone); assertTrue(s.line, "No calibration file" in s.line && "relative to the mic" in s.line)
        val rt = texts(tagged(a.shellView.root, "row-mic")!!)
        assertTrue(rt, "no calibration file" in rt.lowercase())   // the checklist row says it too
        openPicker(a)
        val callout = tagged(a.measureTab.openSheet!!, "cal-status") as TextView
        assertEquals(pal.warnFg, callout.currentTextColor)
        assertFalse(callout.text.toString(), "\u2713" in callout.text)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private fun shots(tag: String) {
        val out = File("build/screenshots-micresult/$tag").apply { deleteRecursively(); mkdirs() }
        val a = session(); a.previewMic(true, MicCal.parse(Fake.CAL_TEXT), "mic-calibration.txt")   // a valid calibration file is loaded: its row is green
        val b = session()   // no calibration file: the row stays amber
        listOf("1-passed" to { a.micResultFinished(good) }, "2-problems" to { a.micResultFinished(bad) },
            "4-failed" to { a.micResultFailed("IllegalStateException: could not open the mic") }, "3-stopped" to { a.micResultStopped() },
            "5-passed-no-calibration" to { b.micResultFinished(good) }).forEach { (name, make) ->
            val d = check(make(), "")
            val dm = a.resources.displayMetrics
            val dv = d.window!!.decorView
            dv.measure(View.MeasureSpec.makeMeasureSpec((dm.widthPixels * 0.9).toInt(), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            dv.layout(0, 0, dv.measuredWidth, dv.measuredHeight)
            val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp); c.drawColor(Pal.of(a).bg); c.drawColor(Color.argb(150, 0, 0, 0))
            c.translate(((dm.widthPixels - dv.measuredWidth) / 2).toFloat(), ((dm.heightPixels - dv.measuredHeight) / 2).toFloat()); dv.draw(c)
            val f = File(out, "mic-check-$name.png")
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle(); d.dismiss()
            assertTrue(f.length() > 1000)
        }
    }
}
