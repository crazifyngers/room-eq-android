package app.roomeq.android.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.widget.TextView
import app.roomeq.android.ui.kit.ChartKitMore
import app.roomeq.android.ui.kit.FilterChip
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Colour swatches on the Results chips: only where the chart below is coloured by what the chip picks, and every chart has a legend. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class ChipSwatchTest {
    private class Rig(val a: Activity) {
        val ui = Ui(a); val shell = Shell(a, ui); val screen = ResultsScreen(a, ui)
        fun bind(st: ResultsState, tab: Int, spot: Int = 0) { screen.tab = tab; screen.spot = spot; screen.bind(st, ResultsActions()); shell.header("Speaker", null, ""); shell.show() }
    }
    private fun rig() = Rig(Robolectric.buildActivity(Activity::class.java).setup().get())
    private val rangeHz = SessionMath.rangeHz(Fake.cal)
    private fun state(sideSel: Int = -1, both: List<CurveView.Series> = emptyList(), target: Pair<DoubleArray, DoubleArray>? = null) = ResultsState(
        Fake.positions, Fake.settings, rangeHz, "Speaker", SessionMath.combine(Fake.positions, Fake.settings, Fake.cal), null, null, null, emptyList(),
        sideChips = sideSel >= 0, sideSel = maxOf(sideSel, 0), both = both, sideName = if (sideSel >= 0) "Left" else null, target = target,
    )

    /** The colour a chip's swatch draws: its middle row, inside the first dash (a dash starts half a line width in and is 1.5 line widths long). */
    private fun swatchColor(c: FilterChip): Int {
        val d = c.swatchDrawable!!
        val bmp = Bitmap.createBitmap(d.intrinsicWidth, d.intrinsicHeight, Bitmap.Config.ARGB_8888)
        val keep = d.copyBounds()
        d.setBounds(0, 0, bmp.width, bmp.height); d.draw(Canvas(bmp)); d.bounds = keep
        return bmp.getPixel(minOf(d.intrinsicHeight, bmp.width - 1), bmp.height / 2).also { bmp.recycle() }
    }

    /** The chip's swatch is drawn in the colour of [line] (red, green and blue within rounding; the swatch is opaque where it is drawn). */
    private fun assertSwatchIs(what: String, c: FilterChip, line: CurveView.Series) {
        val got = swatchColor(c)
        assertTrue("$what: swatch drawn (alpha ${Color.alpha(got)})", Color.alpha(got) > 0)
        val near = Math.abs(Color.red(got) - Color.red(line.color)) <= 3 && Math.abs(Color.green(got) - Color.green(line.color)) <= 3 && Math.abs(Color.blue(got) - Color.blue(line.color)) <= 3
        assertTrue("$what: swatch #${Integer.toHexString(got)} is the line's #${Integer.toHexString(line.color)}", near)
    }
    private fun chart(r: Rig): CurveView = ShotKit.findAll(r.ui.root, { it is CurveView }).map { it as CurveView }.single()

    private fun chip(r: Rig, tag: String) = ShotKit.tagged(r.ui.root, tag) as app.roomeq.android.ui.kit.FilterChip
    private fun has(r: Rig, tag: String) = ShotKit.find(r.ui.root) { it.tag == tag } != null

    @Test fun `on Response the chips are the series and carry their line, the spot chips of Noise and Distortion carry none`() {
        val r = rig()
        r.bind(state(), tab = 0)
        assertNotNull("Average carries the measured line", chip(r, "series-average").swatchDrawable)
        assertNotNull("Spots carries the single-spot line", chip(r, "series-spots").swatchDrawable)
        // the chips are the legend: each swatch is the colour of its line on the chart
        val lines = chart(r).series
        assertSwatchIs("Average", chip(r, "series-average"), lines.single { it.name == "Average" })
        val spotLines = lines.filter { it.name != "Average" }
        assertEquals("one line per spot", Fake.positions.size, spotLines.size)
        for (l in spotLines) assertSwatchIs("Spots (${l.name})", chip(r, "series-spots"), l)
        assertTrue("the label stays", chip(r, "series-average").text.isNotEmpty())
        assertTrue("swatch at least 14 dp across", chip(r, "series-average").swatchDrawable!!.intrinsicWidth >= r.a.dp(14))
        assertFalse("Response picks series, not spots", has(r, "chip-1"))
        // turning Spots off takes the spot lines off the chart (the chip is the legend and the switch)
        val before = ShotKit.findAll(r.ui.root, { it is CurveView }).map { it as CurveView }.single().series.size
        chip(r, "series-spots").performClick()
        val after = ShotKit.findAll(r.ui.root, { it is CurveView }).map { it as CurveView }.single().series.size
        assertEquals("one line per spot went", before - Fake.positions.size, after)
        r.screen.showSpots = true
        // Target (dashed): its swatch is the target line's colour
        r.screen.showTarget = true
        r.bind(state(target = doubleArrayOf(20.0, 1000.0, 20_000.0) to doubleArrayOf(-40.0, -45.0, -50.0)), tab = 0)
        assertSwatchIs("Target", chip(r, "series-target"), chart(r).series.single { it.name == "Target" })
        r.screen.showTarget = false
        // distortion lines are coloured by harmonic, the noise lines by spot kind: a spot chip has no swatch there
        for (tab in listOf(1, 2)) {
            r.bind(state(), tab = tab)
            for (i in 0..Fake.positions.size) assertNull("chip-$i on tab $tab", chip(r, "chip-$i").swatchDrawable)
        }
    }

    @Test fun `side chips carry the side colour only on Both`() {
        val r = rig(); val k = Tokens.of(r.a)
        // the Both lines as the activity makes them (ResultsTab: ChartKitMore.side)
        val both = listOf(ChartKitMore.side(k, true, "Left", doubleArrayOf(100.0, 1000.0), doubleArrayOf(-30.0, -28.0)), ChartKitMore.side(k, false, "Right", doubleArrayOf(100.0, 1000.0), doubleArrayOf(-31.0, -29.0)))
        r.bind(state(sideSel = 2, both = both), tab = 0)
        assertSwatchIs("Left", chip(r, "side-0"), both[0]); assertSwatchIs("Right", chip(r, "side-1"), both[1])
        assertTrue("Left and Right are told apart", both[0].color != both[1].color)
        assertEquals("the chart draws those lines", both.map { it.color }, chart(r).series.map { it.color })
        assertNull(chip(r, "side-2").swatchDrawable)
        r.bind(state(sideSel = 0), tab = 0)
        for (i in 0..2) assertNull("Left selected: the series chips are the legend", chip(r, "side-$i").swatchDrawable)
    }

    @Test fun `every chart names its lines, chips on Response and Noise, the chart's own legend on Distortion and Compression`() {
        val r = rig()
        for (tab in 0..3) {
            r.bind(state(), tab = tab)
            val charts = ShotKit.findAll(r.ui.root, { it is CurveView }).map { it as CurveView }
            if (tab != 3) assertTrue("tab $tab has a chart", charts.isNotEmpty())
            for (c in charts) {
                assertTrue("tab $tab: every line is named (the crosshair reads it out)", c.series.all { it.name.isNotEmpty() })
                assertTrue("tab $tab: kit look", c.compact)
                if (tab == 2 || tab == 3) assertTrue("tab $tab: legend on", c.showLegend)
                else assertFalse("tab $tab: the chips are the legend", c.showLegend)
            }
        }
        // one spot on Noise: its SNR line
        r.bind(state(), tab = 1, spot = 1)
        val one = ShotKit.findAll(r.ui.root, { it is CurveView }).map { it as CurveView }.single()
        assertEquals("SNR", one.series.first().name)
    }
}
