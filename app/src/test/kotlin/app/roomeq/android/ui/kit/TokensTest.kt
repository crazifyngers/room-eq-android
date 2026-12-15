package app.roomeq.android.ui.kit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.pow

/** The design tokens (pure: no Android) and the chart readout maths. */
class TokensTest {
    private fun ch(c: Int, shift: Int) = (c shr shift) and 0xFF
    private fun lin(v: Int): Double = (v / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
    private fun lum(c: Int) = 0.2126 * lin(ch(c, 16)) + 0.7152 * lin(ch(c, 8)) + 0.0722 * lin(ch(c, 0))
    private fun ratio(a: Int, b: Int): Double { val x = lum(a); val y = lum(b); return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05) }
    private val themes = listOf(Tokens.light, Tokens.dark)

    @Test fun `the mockup's colours are the tokens`() {
        assertEquals(0xFF0A6B66.toInt(), Tokens.light.accent); assertEquals(0xFF62CFC4.toInt(), Tokens.dark.accent)
        assertEquals(0xFFF6F6F3.toInt(), Tokens.light.bg); assertEquals(0xFF111312.toInt(), Tokens.dark.bg)
        assertEquals(0xFFCBE9E4.toInt(), Tokens.light.accentContainer); assertEquals(0xFF124541.toInt(), Tokens.dark.accentContainer)
        assertEquals(0xFFFBE8CC.toInt(), Tokens.light.warnContainer); assertEquals(0xFFB3261E.toInt(), Tokens.light.danger)
        assertEquals(0xFFC2560C.toInt(), Tokens.light.seriesH2); assertEquals(0xFF8DB4F2.toInt(), Tokens.dark.seriesH3)
        assertEquals(Tokens.light.accent, Tokens.light.seriesPredicted); assertEquals(Tokens.light.ink, Tokens.light.seriesMeasured)
        assertTrue(Tokens.of(true).dark); assertTrue(!Tokens.of(false).dark)
    }

    @Test fun `text has 4_5 to 1 where it is used`() {
        for (t in themes) {
            for ((name, fg, bg) in listOf(
                Triple("ink on surface", t.ink, t.surface), Triple("ink on page", t.ink, t.bg), Triple("muted on surface", t.muted, t.surface),
                Triple("muted on page", t.muted, t.bg), Triple("muted on surface3 (disabled button)", t.muted, t.surface3),
                Triple("on accent", t.onAccent, t.accent), Triple("on accent container", t.onAccentContainer, t.accentContainer),
                Triple("warn on warn container", t.warn, t.warnContainer), Triple("ink on warn container", t.ink, t.warnContainer),
                Triple("danger on surface", t.danger, t.surface), Triple("accent text on surface", t.accent, t.surface),
                Triple("snackbar", t.bg, t.ink),
            )) assertTrue(ratio(fg, bg) >= 4.5, "dark=${t.dark} $name: %.2f".format(ratio(fg, bg)))
        }
    }

    @Test fun `every chart line has 3 to 1 on the page and the card, and graphics such as icons and outlines too`() {
        for (t in themes) for ((name, c) in listOf("measured" to t.seriesMeasured, "spot" to t.seriesSpot, "target" to t.seriesTarget, "predicted" to t.seriesPredicted,
                "noise" to t.seriesNoise, "H2" to t.seriesH2, "H3" to t.seriesH3, "ok icon" to t.ok, "faint chevron" to t.faint)) {
            assertTrue(ratio(c, t.surface) >= 3.0, "dark=${t.dark} $name on surface: %.2f".format(ratio(c, t.surface)))
            assertTrue(ratio(c, t.bg) >= 3.0, "dark=${t.dark} $name on page: %.2f".format(ratio(c, t.bg)))
        }
    }

    @Test fun `the hatch outside the fit range stands out from the plot`() {
        for (t in themes) assertTrue(ratio(t.hatchFill, t.surface) >= 1.5, "dark=${t.dark}")
    }

    @Test fun `type scale, radii and touch size`() {
        val sizes = listOf(Tokens.Type.INSTRUCTION, Tokens.Type.TITLE, Tokens.Type.LEAD, Tokens.Type.ROW_LABEL, Tokens.Type.BODY, Tokens.Type.VALUE, Tokens.Type.CAPTION)
        assertEquals(listOf(26f, 19f, 16f, 15f, 14f, 13f, 12f), sizes)
        assertTrue(sizes.all { it >= 12f })
        assertEquals(18f, Tokens.Radius.CARD); assertEquals(24f, Tokens.Radius.BUTTON); assertEquals(26f, Tokens.Radius.SHEET); assertEquals(10f, Tokens.Radius.CHIP)
        assertEquals(48, Tokens.Size.TOUCH)
        assertEquals("tnum", Tokens.Type.TABULAR)
    }

    @Test fun `the readout interpolates on the log axis and leaves gaps empty`() {
        val f = doubleArrayOf(100.0, 1000.0, 10_000.0)
        val db = doubleArrayOf(0.0, 10.0, Double.NaN)
        assertEquals(5.0, ChartReadout.valueAt(f, db, Math.sqrt(100.0 * 1000.0))!!, 1e-9)   // halfway on a log axis
        assertEquals(0.0, ChartReadout.valueAt(f, db, 100.0)!!, 1e-9)
        assertNull(ChartReadout.valueAt(f, db, 50.0)); assertNull(ChartReadout.valueAt(f, db, 20_000.0))
        assertNull(ChartReadout.valueAt(f, db, 3000.0))   // the next point has no value
        assertEquals(-3.0, ChartReadout.valueAt(doubleArrayOf(20.0, 20_000.0), doubleArrayOf(-3.0, -3.0), 440.0)!!, 1e-9)   // a limit line
        assertNull(ChartReadout.valueAt(doubleArrayOf(100.0, 200.0), doubleArrayOf(-200.0, 0.0), 150.0))   // below -150 dB is no data
    }

    @Test fun `the readout names the unit with a non-breaking space`() {
        assertEquals("dB", ChartReadout.unitOf("Level (dB)")); assertEquals("%", ChartReadout.unitOf("Level re fundamental (%)")); assertEquals("", ChartReadout.unitOf("Level"))
        assertEquals("3.4\u00A0dB", ChartReadout.format(3.4, "dB")); assertEquals("-12.0\u00A0dB", ChartReadout.format(-12.0, "dB"))
        assertEquals("2.5\u00A0%", ChartReadout.format(2.5, "%")); assertEquals("0.40\u00A0%", ChartReadout.format(0.4, "%"))
    }
}
