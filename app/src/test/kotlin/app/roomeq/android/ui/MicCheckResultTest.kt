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
import java.io.File

/**
 * The mic level check always ends in a "Mic check finished" dialog: finished (pass and fail per check), failed and stopped.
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

    private fun check(d: AlertDialog?, vararg expect: String): AlertDialog {
        assertNotNull(d); settle()
        assertTrue(d!!.isShowing)
        val t = texts(d.window!!.decorView).replace("\u00A0", " ")
        assertTrue(t, "Mic check finished" in t)
        expect.forEach { assertTrue("$it in: $t", it in t) }
        val b = buttons(d.window!!.decorView)
        assertTrue(b.toString(), "Done" in b && "Run again" in b)
        return d
    }

    private val good = LevelCheck(-71.4, -52.3, 0, 48000, emptyList())
    private val bad = LevelCheck(-38.0, -1.0, 12, 48000, listOf("x"))

    @Test fun `finished with every check passed`() {
        val d = check(session().micResultFinished(good), "All checks passed", "Pass · The mic hears something", "Pass · No clipping")
        assertFalse(texts(d.window!!.decorView), "Fail" in texts(d.window!!.decorView))
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertFalse(d.isShowing)   // Done closes it and the user is back where they were
    }

    @Test fun `finished with checks failed says which and what to do`() {
        check(session().micResultFinished(bad), "2 of 3 checks failed", "Fail · The room is quiet enough", "Fail · No clipping", "Quiet the room", "lower the mic gain")
    }

    @Test fun `failed ending is the same dialog`() { check(session().micResultFailed("IllegalStateException: could not open the mic"), "did not finish", "could not open the mic") }

    @Test fun `stopped ending is the same dialog`() { check(session().micResultStopped(), "stopped before it finished", "nothing was saved") }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private fun shots(tag: String) {
        val out = File("build/screenshots-micresult/$tag").apply { deleteRecursively(); mkdirs() }
        val a = session()
        listOf("finished-ok" to { a.micResultFinished(good) }, "finished-failed-checks" to { a.micResultFinished(bad) },
            "failed" to { a.micResultFailed("IllegalStateException: could not open the mic") }, "stopped" to { a.micResultStopped() }).forEach { (name, make) ->
            val d = check(make())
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
