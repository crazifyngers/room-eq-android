package app.roomeq.android.ui

import android.graphics.Color
import app.roomeq.android.engine.Side
import app.roomeq.android.ui.kit.ChartKit
import app.roomeq.android.ui.kit.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The chart colour mappings of [Pal]: every line colour is at least 3:1 against the plot background in light and dark (WCAG 1.4.11),
 * the colours of one kind are pairwise distinct, and kinds that share a chart do not share a colour. A curve's own chart uses the fixed
 * kit colours (ChartKit: measured, target dashed, predicted); the per-curve colours are the Compare chart's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChartColorsTest {
    private fun lin(c: Int): Double = (c / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
    private fun lum(c: Int) = 0.2126 * lin(Color.red(c)) + 0.7152 * lin(Color.green(c)) + 0.0722 * lin(Color.blue(c))
    private fun ratio(a: Int, b: Int): Double { val x = lum(a); val y = lum(b); return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05) }
    private fun dist(a: Int, b: Int): Double {
        val dr = Color.red(a) - Color.red(b); val dg = Color.green(a) - Color.green(b); val db = Color.blue(a) - Color.blue(b)
        return sqrt((dr * dr + dg * dg + db * db).toDouble())
    }
    private val themes = listOf(Pal(false), Pal(true))
    /** Colours closer than this (RGB distance) read as the same hue on a thin line. */
    private val MIN_DIST = 45.0

    @Test fun `every chart line colour has at least 3 to 1 on the plot background in both themes`() {
        val light = Pal(false).chartLines(); val dark = Pal(true).chartLines()
        assertEquals(light.keys, dark.keys)
        val table = StringBuilder("colour | light | dark\n")
        for ((name, c) in light) {
            val rl = ratio(c, Pal(false).plotBg); val rd = ratio(dark.getValue(name), Pal(true).plotBg)
            table.append("%s | %.2f | %.2f\n".format(name, rl, rd))
            assertTrue("$name light %.2f".format(rl), rl >= 3.0); assertTrue("$name dark %.2f".format(rd), rd >= 3.0)
        }
        println(table)
    }

    @Test fun `the limit and the combined lines also reach 3 to 1`() {
        for (p in themes) for (c in listOf(p.limitLine, p.ink, p.measured, p.target)) assertTrue(ratio(c, p.plotBg) >= 3.0)
    }

    private fun assertDistinct(kind: String, colors: List<Int>) {
        for (i in colors.indices) for (j in i + 1 until colors.size) assertTrue("$kind $i and $j: %.0f".format(dist(colors[i], colors[j])), dist(colors[i], colors[j]) >= MIN_DIST)
    }

    private fun assertDisjoint(chart: String, a: List<Int>, b: List<Int>) {
        for (x in a) for (y in b) assertTrue("$chart: %.0f".format(dist(x, y)), dist(x, y) >= MIN_DIST)
    }

    @Test fun `colours inside one kind are pairwise distinct`() {
        for (p in themes) {
            assertDistinct("spots dark=${p.dark}", (0 until p.spotCount).map { p.spot(it) })
            assertDistinct("harmonics dark=${p.dark}", listOf(p.h2, p.h3, p.h45))
            assertDistinct("sides dark=${p.dark}", listOf(p.left, p.right))
            assertDistinct("curves dark=${p.dark}", (0 until p.curveSlotCount).map { p.curve(it) })
        }
    }

    @Test fun `kinds that share a chart do not share a colour`() {
        for (p in themes) {
            val spots = (0 until p.spotCount).map { p.spot(it) }
            assertDisjoint("Response: spots, noise floor, combined", spots, listOf(p.text2, p.ink))
            assertDisjoint("Both: the sides, and nothing else", listOf(p.left, p.right), listOf(p.ink, p.text2))
            assertDisjoint("Compression: difference, limit", listOf(p.accent), listOf(p.limitLine))
            // the curve colours are only used on the Compare chart (one line per curve); a curve's own screen draws measured, target and
            // predicted in their fixed colours (below), which a curve's line must not be mistaken for
            val goal = Color.rgb(Color.red(p.goalFill), Color.green(p.goalFill), Color.blue(p.goalFill))
            val fixed = Tokens.of(p.dark).let { k -> listOf(k.seriesMeasured, k.seriesTarget, k.seriesPredicted) }
            assertDisjoint("Compare chart: curves against the fixed measured, target and predicted colours", (0 until p.curveSlotCount).map { p.curve(it) }, fixed)
            assertDisjoint("Compare chart: curves against the goal band", (0 until p.curveSlotCount).map { p.curve(it) }, listOf(goal))
        }
    }

    @Test fun `the curve chart has one fixed colour per meaning, whichever curve it shows`() {
        for (p in themes) {
            val k = Tokens.of(p.dark)
            // ChartKit builds every series of a kit chart; the colour belongs to what the series is
            val f = doubleArrayOf(50.0, 500.0, 5000.0); val db = doubleArrayOf(0.0, 1.0, 2.0)
            val measured = ChartKit.measured(k, "Measured", f, db); val target = ChartKit.target(k, "Target", f, db); val predicted = ChartKit.predicted(k, "Predicted with EQ", f, db)
            assertEquals(k.seriesMeasured, measured.color); assertEquals(k.seriesTarget, target.color); assertEquals(k.seriesPredicted, predicted.color)
            assertTrue("the target is dashed, the others are solid", target.dashed && !measured.dashed && !predicted.dashed)
            // the three are told apart by colour (the target also by its dashes), and each reaches 3:1 on the plot
            assertDistinct("measured, target, predicted dark=${p.dark}", listOf(measured.color, target.color, predicted.color))
            for (c in listOf(measured.color, target.color, predicted.color)) assertTrue("%.2f".format(ratio(c, p.plotBg)), ratio(c, p.plotBg) >= 3.0)
            // Pal's chart colours for measured and target are these same ones
            assertEquals(measured.color, p.measured); assertEquals(target.color, p.target)
        }
    }

    @Test fun `the mappings are keyed by what the series is, not by a position`() {
        val p = Pal(false)
        assertEquals(p.spot(0), p.spot(p.spotCount)); assertEquals(p.spot(1), p.spot(p.spotCount + 1))
        assertEquals(p.h2, p.harmonic(2)); assertEquals(p.h3, p.harmonic(3)); assertEquals(p.h45, p.harmonic(4)); assertEquals(p.h45, p.harmonic(5))
        assertEquals(p.left, p.side(Side.L)); assertEquals(p.right, p.side(Side.R))
        assertEquals(p.curve(0), p.curve(p.curveSlotCount))
    }

    @Test fun `a curve keeps its slot when another curve is deleted`() {
        assertEquals(0, CurveSlots.slot("curve-1", 0)); assertEquals(2, CurveSlots.slot("curve-3", 1))   // curve-2 was deleted: curve-3 moved up in the list, not in colour
        assertEquals(4, CurveSlots.slot("other", 4))
    }
}
