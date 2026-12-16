package app.roomeq.android.ui.kit

import android.app.Activity
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.roomeq.android.ui.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A [BottomActionBar] with a [BottomActionBar.spacer] keeps its own height when its parent offers it more: the spacer pushes the
 * next action to the right end and takes no height. Measured in bounded parents at the phone's size (412 x 915 dp): the bar on its
 * own (AT_MOST, as a screen footer or a sheet gives it), a screen's footer under a weighted body, and a sheet.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class BottomActionBarTest {
    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun measure(a: Activity, v: View, heightMode: Int) {
        v.measure(MeasureSpec.makeMeasureSpec(a.dp(412), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(a.dp(915), heightMode))
        v.layout(0, 0, v.measuredWidth, v.measuredHeight)
    }

    /** A button, a spacer, a button: the measuring bar's "Stop ... Details". */
    private fun bar(a: Activity, bar: BottomActionBar = BottomActionBar(a)): Triple<BottomActionBar, KitButton, KitButton> {
        val first = bar.button("Stop", KitButton.Kind.DESTRUCTIVE, small = true) {}
        bar.spacer()
        val second = bar.button("Details", KitButton.Kind.TEXT) {}
        return Triple(bar, first, second)
    }

    private fun assertEnds(a: Activity, b: BottomActionBar, first: View, second: View) {
        assertEquals("the first button sits at the left end", b.row.paddingLeft, first.left)
        assertEquals("the second button sits at the right end", b.row.width - b.row.paddingRight, second.right)
        assertTrue("the buttons are laid out", first.width > 0 && second.width > 0)
        assertTrue("the spacer takes the width between them", second.left - first.right > a.dp(100))
    }

    @Test fun `a spacer does not make the bar take the height its parent offers`() {
        val a = activity()
        val (b, first, second) = bar(a)
        measure(a, b, MeasureSpec.AT_MOST)
        assertTrue("the bar is ${b.height} px tall, at least 120 dp (${a.dp(120)} px)", b.height < a.dp(120))
        assertEnds(a, b, first, second)
    }

    @Test fun `a screen's footer bar with a spacer leaves the height to the content above it`() {
        val a = activity()
        val (b, first, second) = bar(a)
        val body = View(a)
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        measure(a, root, MeasureSpec.EXACTLY)
        assertTrue("the footer bar is ${b.height} px tall, at least 120 dp", b.height < a.dp(120))
        assertEquals("the body takes the rest of the screen", root.height - b.height, body.height)
        assertEnds(a, b, first, second)
    }

    @Test fun `a sheet whose bar has a spacer is only as tall as what it holds`() {
        val a = activity()
        val sheet = BottomSheetView(a, "Spot 2", "Measured 7:02 PM")
        sheet.add(Kit.text(a, "Three sweeps, all kept.", Tokens.Type.VALUE, Tokens.of(a).muted))
        val (b, first, second) = bar(a, sheet.bar)
        val host = FrameLayout(a)
        sheet.showIn(host)
        measure(a, host, MeasureSpec.EXACTLY)
        assertTrue("the sheet's bar is ${b.height} px tall, at least 120 dp", b.height < a.dp(120))
        assertTrue("the sheet is ${sheet.height} px tall, over half the screen", sheet.height < host.height / 2)
        assertTrue("the sheet's body is shown", sheet.scroll.height > 0)
        assertEnds(a, b, first, second)
    }
}
