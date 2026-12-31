package app.roomeq.android.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.View.MeasureSpec
import android.widget.ScrollView
import org.junit.Assert.assertTrue
import java.io.File

/**
 * Screenshot helper for the shell screens (Setup, Measure, Results, Curves, their sheets).
 * Files go to app/build/screenshots-0.2.9/<light|dark>/<name>.png at the phone's size (412 x 915 dp at 420 dpi when the test
 * uses qualifiers "w412dp-h915dp-notnight-420dpi" / "-night-").
 */
internal object ShotKit {
    fun dir(tag: String): File = File("build/screenshots-0.2.9/$tag").apply { mkdirs() }

    fun layout(v: View, w: Int, h: Int) {
        v.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        v.layout(0, 0, v.measuredWidth, v.measuredHeight)
    }

    /** The shell as the phone shows it (header, content from the top, footer, bar). */
    fun screen(a: Activity, shell: Shell, name: String, tag: String) {
        val dm = a.resources.displayMetrics
        // with a popup card up, the whole window content: the page dimmed and the card over it
        val content = a.findViewById<android.view.ViewGroup>(android.R.id.content)
        val v = if (find(content) { it.tag == "popup-overlay" } != null) content else shell.root
        layout(v, dm.widthPixels, dm.heightPixels)
        write(v, dm.widthPixels, dm.heightPixels, name, tag, shell.pal.bg)
    }

    /** The scrolling content of the shell, full length (to check what is below the fold). */
    fun full(a: Activity, shell: Shell, name: String, tag: String) {
        val dm = a.resources.displayMetrics
        layout(shell.root, dm.widthPixels, dm.heightPixels)
        val col = (find(shell.root) { it is ScrollView } as ScrollView).getChildAt(0)
        val h = View.MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        col.measure(MeasureSpec.makeMeasureSpec(col.width, MeasureSpec.EXACTLY), h); col.layout(0, 0, col.measuredWidth, col.measuredHeight)
        write(col, col.width, col.measuredHeight, "$name-full", tag, shell.pal.bg)
    }

    /** The screen dimmed with [sheet] at the bottom. */
    fun sheet(a: Activity, shell: Shell, sheet: Sheet, name: String, tag: String) = sheetView(a, shell, sheet.root, name, tag)

    /** The same for a kit bottom sheet (shown over the activity's content view, or not shown at all). */
    fun sheet(a: Activity, shell: Shell, sheet: app.roomeq.android.ui.kit.BottomSheetView, name: String, tag: String) = sheetView(a, shell, sheet, name, tag)

    /** Every text under [v], one per line (TextViews and Buttons), for assertions on a sheet or a card. */
    fun text(v: View): String = (if (v is android.widget.TextView) v.text.toString() + "\n" else "") + ((v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { text(g.getChildAt(it)) } } ?: "")

    /** Same for a sheet that the activity opened itself: [sh] is the view tagged "sheet" in the dialog's window. */
    fun sheetView(a: Activity, shell: Shell, sh: View, name: String, tag: String) {
        val dm = a.resources.displayMetrics
        layout(shell.root, dm.widthPixels, dm.heightPixels)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(shell.pal.bg); shell.root.draw(c); c.drawColor(Color.argb(115, 0, 0, 0))
        val maxH = (dm.heightPixels * 0.78).toInt()
        sh.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
        sh.layout(0, 0, sh.measuredWidth, sh.measuredHeight)
        c.save(); c.translate(0f, (dm.heightPixels - sh.measuredHeight).toFloat()); sh.draw(c); c.restore()
        save(bmp, name, tag)
    }

    fun find(v: View, pred: (View) -> Boolean): View? {
        if (pred(v)) return v
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i), pred)?.let { return it }
        return null
    }

    fun findAll(v: View, pred: (View) -> Boolean, into: MutableList<View> = ArrayList()): List<View> {
        if (pred(v)) into += v
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) findAll(v.getChildAt(i), pred, into)
        return into
    }

    /** The view tagged [tag] (tests tap it with performClick). */
    fun tagged(root: View, tag: String): View = find(root) { it.tag == tag } ?: error("no view tagged '$tag'")

    private fun write(v: View, w: Int, h: Int, name: String, tag: String, bg: Int) {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(bg); v.draw(c)
        save(bmp, name, tag)
    }

    private fun save(bmp: Bitmap, name: String, tag: String) {
        val f = File(dir(tag), "$name.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()   // native memory: free it now
        assertTrue(f.length() > 1000)
    }
}
