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

    /** The mockup's CSS variables (a verbatim copy of its `:root` and `[data-theme=dark]` blocks), by theme: name to ARGB. */
    private fun mockup(): Map<Boolean, Map<String, Int>> {
        val css = javaClass.getResource("/redesign/mockup-tokens.css")!!.readText()
        fun block(head: String): Map<String, Int> {
            val body = css.substringAfter(head).substringBefore("}")
            return Regex("""--([a-z0-9-]+):\s*([^;]+);""").findAll(body).associate { m ->
                val v = m.groupValues[2].trim()
                m.groupValues[1] to when {
                    v.startsWith("#") && v.length == 7 -> (0xFF000000 or v.substring(1).toLong(16)).toInt()
                    v.startsWith("rgba(") -> v.removePrefix("rgba(").removeSuffix(")").split(",").map { it.trim() }.let { (r, g, b, a) ->
                        (Math.round(a.toDouble() * 255).toInt() shl 24) or (r.toInt() shl 16) or (g.toInt() shl 8) or b.toInt()
                    }
                    else -> 0   // the page and frame colours of the mockup document, not app colours
                }
            }
        }
        return mapOf(false to block(":root{"), true to block("[data-theme=dark]{"))
    }

    /** Every app colour the mockup defines, by its CSS variable. */
    private fun byVariable(t: Tokens.Scheme): Map<String, Int> = mapOf(
        "bg" to t.bg, "surface" to t.surface, "surface2" to t.surface2, "surface3" to t.surface3,
        "ink" to t.ink, "muted" to t.muted, "faint" to t.faint, "border" to t.border,
        "accent" to t.accent, "on-accent" to t.onAccent, "accent-c" to t.accentContainer, "on-accent-c" to t.onAccentContainer,
        "warn" to t.warn, "warn-c" to t.warnContainer, "danger" to t.danger, "danger-c" to t.dangerContainer, "ok" to t.ok,
        "s-meas" to t.seriesMeasured, "s-spot" to t.seriesSpot, "s-target" to t.seriesTarget, "s-pred" to t.seriesPredicted, "s-noise" to t.seriesNoise,
        "s-h2" to t.seriesH2, "s-h3" to t.seriesH3, "band" to t.goalBand,
    )

    /** The documented deviations (Tokens.kt header): a darker or lighter grey so the line keeps 3:1 against the page and the card. */
    private val deviations = setOf(false to "s-spot", false to "s-noise", true to "s-noise")

    @Test fun `the mockup's colours are the tokens`() {
        val m = mockup()
        for (t in themes) {
            val css = m.getValue(t.dark)
            val mine = byVariable(t)
            assertEquals(css.keys - setOf("page", "frame"), mine.keys, "dark=${t.dark}: every app variable of the mockup has a token")
            for ((name, v) in mine) {
                if ((t.dark to name) in deviations) { assertTrue(v != css[name], "dark=${t.dark} $name: listed as a deviation but equal"); continue }
                assertEquals(css[name], v, "dark=${t.dark} --$name: mockup %08X, token %08X".format(css[name], v))
            }
            // the hatch is the mockup's pattern: stripes in surface2 over a fill that stands out from the plot (see the hatch test)
            assertEquals(t.surface2, t.hatchLine)
        }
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
