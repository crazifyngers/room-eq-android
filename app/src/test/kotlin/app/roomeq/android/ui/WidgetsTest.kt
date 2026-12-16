package app.roomeq.android.ui

import android.graphics.Color
import app.roomeq.android.core.analysis.DistortionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.pow

/** Colors of the charts and the dialog (contrast ratios, WCAG) and the chart labels the review asked for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WidgetsTest {
    private fun lin(c: Int): Double = (c / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
    private fun lum(c: Int) = 0.2126 * lin(Color.red(c)) + 0.7152 * lin(Color.green(c)) + 0.0722 * lin(Color.blue(c))
    private fun ratio(a: Int, b: Int): Double { val x = lum(a); val y = lum(b); return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05) }
    /** [fg] (with its alpha) over opaque [bg]. */
    private fun over(bg: Int, fg: Int): Int {
        val a = Color.alpha(fg) / 255.0
        fun m(x: Int, y: Int) = (x * (1 - a) + y * a).toInt()
        return Color.rgb(m(Color.red(bg), Color.red(fg)), m(Color.green(bg), Color.green(fg)), m(Color.blue(bg), Color.blue(fg)))
    }

    @Test fun `inside and outside the fit range differ by at least 1_5 to 1 in both themes`() {
        for (p in listOf(Pal(false), Pal(true))) {
            val inside = over(p.plotBg, p.rangeFill); val outside = over(p.plotBg, p.outsideFill)
            assertTrue("dark=${p.dark}: ${ratio(inside, outside)}", ratio(inside, outside) >= 1.5)
        }
    }

    @Test fun `the outside-range swatch is visible against the card in both themes`() {
        for (p in listOf(Pal(false), Pal(true))) {
            // the legend swatch is drawn on the plot background with a text2 frame: the frame has to show against the card
            assertTrue(ratio(p.text2, p.card) >= 3.0)
            assertTrue(ratio(over(p.plotBg, p.outsideFill), p.plotBg) > 1.1)
        }
    }

    @Test fun `the hatch shows on the excluded fill`() {
        for (p in listOf(Pal(false), Pal(true))) assertTrue(ratio(p.hatch, over(p.plotBg, p.excludedFill)) >= 3.0)
    }

    @Test fun `dialog surface is the design token surface and its text and buttons have 4_5 to 1`() {
        val p = Pal(true)
        assertEquals(app.roomeq.android.ui.kit.Tokens.dark.surface, p.card); assertEquals(Color.rgb(0x1a, 0x1d, 0x1c), p.card)
        for (q in listOf(Pal(false), p)) {
            assertTrue(ratio(q.text, q.card) >= 4.5); assertTrue(ratio(q.text2, q.card) >= 4.5)
            assertTrue(ratio(q.onAccent, q.accent) >= 4.5); assertTrue(ratio(q.onDanger, q.danger) >= 4.5)
        }
    }

    @Test fun `distortion limits are labelled in percent and dB`() {
        assertEquals("H2 limit 3.0\u00A0% (${Fmt.dbU(DistortionResult.db(3.0))})", ResultsView.limitLabel("H2 limit", 3.0))
        assertTrue(ResultsView.limitLabel("H2 limit", 3.0).contains("-30.5\u00A0dB"))
    }

    @Test fun `disabled buttons keep 3 to 1 text contrast but differ from the enabled look`() {
        for (q in listOf(Pal(false), Pal(true))) {
            assertTrue("dark=${q.dark}", ratio(q.disabledFg, q.disabledBg) >= 3.0)
            assertTrue(ratio(q.disabledBg, q.accent) > 1.5)   // a filled button and its disabled twin are clearly different
        }
    }

    @Test fun `a disabled button has an outline of at least 3 to 1 against the card and a label of at least 4_5 to 1 on its fill`() {
        for (q in listOf(Pal(false), Pal(true))) {
            assertTrue("outline dark=${q.dark}: ${ratio(q.disabledFg, q.card)}", ratio(q.disabledFg, q.card) >= 3.0)   // WCAG 1.4.11: the control's edge
            assertTrue("label dark=${q.dark}: ${ratio(q.text2, q.disabledBg)}", ratio(q.text2, q.disabledBg) >= 4.5)   // WCAG 1.4.3: its text
            assertTrue("the label is grey, not the accent", q.text2 != q.accent)
        }
    }

    @Test @org.robolectric.annotation.Config(qualifiers = "notnight") fun `Buttons draw the disabled outline and label from the palette`() {
        val a = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val pal = Pal.of(a)
        val b = android.widget.Button(a).also { Buttons.style(it, pal, true); it.isEnabled = false }
        assertEquals(pal.text2, b.currentTextColor)
        b.isEnabled = true
        assertEquals(pal.onAccent, b.currentTextColor)
    }

    @Test fun `table text glues numbers to units and header units to their names`() {
        assertEquals("Peak\u00A0left after EQ\u00A0(dB)".replace("Peak\u00A0left", "Peak left"), Fmt.glue("Peak left after EQ (dB)"))
        assertEquals("peaks within 1.0\u00A0dB", Fmt.glue("peaks within 1.0 dB"))
        assertEquals("Spot 1 (MLP)", Fmt.glue("Spot 1 (MLP)"))
    }

    @Test fun `whole numbers in ranges and kHz in frequency cells`() {
        assertEquals("28.3\u00A0Hz\u00A0to\u00A01.34\u00A0kHz", Fmt.hzRange(28.3, 1340.0))
        assertEquals("2.35\u00A0kHz", Fmt.hzCell(2350.0)); assertEquals("9\u00A0kHz", Fmt.hzCell(9000.0)); assertEquals("120", Fmt.hzCell(120.0)); assertEquals("45.3", Fmt.hzCell(45.3))
    }

    @Test fun `dark legend text has 4_5 to 1 on the plot background`() {
        val p = Pal(true)
        assertTrue(ratio(p.text, p.plotBg) >= 4.5)   // chart line colours: ChartColorsTest (3:1, both themes)
    }
}
