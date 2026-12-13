package app.roomeq.android.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.Button
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** "A preset named X already exists on this speaker. Overwrite it?": Cancel is the filled default, Overwrite a plain button. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class OverwriteDialogTest {
    private val msg = "A preset named Living Room - req - Harman already exists on this speaker. Overwrite it?"

    private fun open(calls: MutableList<String>): Pair<Activity, AlertDialog> {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val d = Ui(a).confirmOverwrite("Overwrite the preset?", msg) { calls += "overwrite" }
        assertNotNull(d); shadowOf(android.os.Looper.getMainLooper()).idle()
        return a to d!!
    }

    private fun filled(b: Button) = b.background != null && b.typeface.isBold

    @Test fun `Cancel is the filled default and Overwrite is plain`() {
        val (_, d) = open(ArrayList())
        val cancel = d.getButton(AlertDialog.BUTTON_POSITIVE); val ow = d.getButton(AlertDialog.BUTTON_NEGATIVE)
        assertEquals("Cancel", cancel.text.toString()); assertEquals("Overwrite", ow.text.toString())
        assertTrue("Cancel is filled", filled(cancel)); assertFalse("Overwrite is plain", filled(ow))
        assertEquals(DialogRole.EXPECTED, cancel.tag); assertEquals(DialogRole.ALTERNATIVE, ow.tag)
    }

    @Test fun `Cancel changes nothing and Overwrite goes on`() {
        val calls = ArrayList<String>()
        val (_, d) = open(calls)
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("Cancel runs nothing: $calls", calls.isEmpty()); assertFalse(d.isShowing)
        val (_, d2) = open(calls)
        d2.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(listOf("overwrite"), calls); assertFalse(d2.isShowing)
    }

    @Test fun `the dialog names the preset and asks the question`() {
        val (_, d) = open(ArrayList())
        val t = ShotKit.findAll(d.window!!.decorView, { it is android.widget.TextView }).joinToString("\n") { (it as android.widget.TextView).text }
        assertTrue(t, msg in t)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shot("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shot("dark")

    private fun shot(tag: String) {
        val out = File("build/screenshots-overwrite/$tag").apply { deleteRecursively(); mkdirs() }
        val (a, d) = open(ArrayList())
        val dm = a.resources.displayMetrics; val dv = d.window!!.decorView
        dv.measure(View.MeasureSpec.makeMeasureSpec((dm.widthPixels * 0.9).toInt(), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        dv.layout(0, 0, dv.measuredWidth, dv.measuredHeight)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Pal.of(a).bg); c.drawColor(Color.argb(150, 0, 0, 0))
        c.translate(((dm.widthPixels - dv.measuredWidth) / 2).toFloat(), ((dm.heightPixels - dv.measuredHeight) / 2).toFloat()); dv.draw(c)
        val f = File(out, "overwrite-dialog.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle(); d.dismiss()
        assertTrue(f.length() > 1000)
    }
}
