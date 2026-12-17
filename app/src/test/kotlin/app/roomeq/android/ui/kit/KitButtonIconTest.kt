package app.roomeq.android.ui.kit

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View.MeasureSpec
import app.roomeq.android.ui.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * A [KitButton] with an icon draws the icon and the label as one group, in the middle of a full-width button (the mockup's `.btn`
 * with `gap: 8px`). Drawn to a bitmap and read back: the columns that are not the button's fill are the icon and the label.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class KitButtonIconTest {
    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    /** The columns (left, right, widest empty run between them) that hold ink on the middle rows of [b], measured [widthDp] wide (0 = wrap). */
    private class Ink(val left: Int, val right: Int, val width: Int, val widestGap: Int)

    private fun ink(a: Activity, b: KitButton, widthDp: Int): Ink {
        val w = if (widthDp > 0) MeasureSpec.makeMeasureSpec(a.dp(widthDp), MeasureSpec.EXACTLY) else MeasureSpec.makeMeasureSpec(a.dp(412), MeasureSpec.AT_MOST)
        b.measure(w, MeasureSpec.makeMeasureSpec(a.dp(915), MeasureSpec.AT_MOST))
        b.layout(0, 0, b.measuredWidth, b.measuredHeight)
        val bmp = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        b.draw(Canvas(bmp))
        val fill = bmp.getPixel(a.dp(8), b.height / 2)   // the button's own fill (it differs by kind), sampled where nothing is drawn
        fun isInk(x: Int): Boolean {
            for (y in b.height / 2 - a.dp(8)..b.height / 2 + a.dp(8)) {
                val c = bmp.getPixel(x, y)
                if (Color.alpha(c) > 0 && abs(Color.red(c) - Color.red(fill)) + abs(Color.green(c) - Color.green(fill)) + abs(Color.blue(c) - Color.blue(fill)) > 150) return true
            }
            return false
        }
        val cols = (a.dp(12) until b.width - a.dp(12)).filter { isInk(it) }
        assertTrue("the button draws something", cols.isNotEmpty())
        val gap = cols.zipWithNext { p, q -> q - p - 1 }.maxOrNull() ?: 0
        return Ink(cols.first(), cols.last() + 1, b.width, gap).also { bmp.recycle() }
    }

    @Test fun `a full-width button with an icon centres the icon and the label together`() {
        val a = activity()
        val i = ink(a, KitButton(a, "New measurement", KitButton.Kind.FILLED, icon = Icon.PLUS), 360)
        assertEquals(a.dp(360), i.width)
        assertTrue("the group is centred: ${i.left} px free at the left, ${i.width - i.right} at the right", abs(i.left - (i.width - i.right)) <= a.dp(4))
        assertTrue("the icon is not at the start edge (${i.left} px in)", i.left > a.dp(60))
        assertTrue("the icon sits next to the label: a ${i.widestGap} px gap", i.widestGap < a.dp(16))
    }

    @Test fun `the same holds for a small tonal button`() {
        val a = activity()
        val i = ink(a, KitButton(a, "Add a curve", KitButton.Kind.TONAL, small = true, icon = Icon.PLUS), 300)
        assertTrue("centred: ${i.left} px left, ${i.width - i.right} px right", abs(i.left - (i.width - i.right)) <= a.dp(4))
        assertTrue("not at the start edge (${i.left} px in)", i.left > a.dp(40))
        assertTrue("the icon sits next to the label: a ${i.widestGap} px gap", i.widestGap < a.dp(16))
    }

    @Test fun `a button as wide as its content keeps the icon at the start padding`() {
        val a = activity()
        val i = ink(a, KitButton(a, "Add a curve", KitButton.Kind.TONAL, icon = Icon.PLUS), 0)
        assertTrue("the icon starts near the 22 dp padding, ${i.left} px in", i.left in a.dp(20)..a.dp(34))
        assertTrue("the label ends near the padding, ${i.width - i.right} px from the end", i.width - i.right in a.dp(20)..a.dp(34))
    }

    @Test fun `a button without an icon still centres its label`() {
        val a = activity()
        val i = ink(a, KitButton(a, "New measurement", KitButton.Kind.FILLED), 360)
        assertTrue("centred: ${i.left} px left, ${i.width - i.right} px right", abs(i.left - (i.width - i.right)) <= a.dp(4))
    }
}
