package app.roomeq.android.ui

import android.app.Activity
import android.widget.TextView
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
    private fun state(sideSel: Int = -1, both: List<CurveView.Series> = emptyList()) = ResultsState(
        Fake.positions, Fake.settings, rangeHz, "Speaker", SessionMath.combine(Fake.positions, Fake.settings, Fake.cal), null, null, null, emptyList(),
        sideChips = sideSel >= 0, sideSel = maxOf(sideSel, 0), both = both, sideName = if (sideSel >= 0) "Left" else null,
    )

    private fun chip(r: Rig, tag: String) = ShotKit.tagged(r.ui.root, tag) as app.roomeq.android.ui.kit.FilterChip
    private fun has(r: Rig, tag: String) = ShotKit.find(r.ui.root) { it.tag == tag } != null

    @Test fun `on Response the chips are the series and carry their line, the spot chips of Noise and Distortion carry none`() {
        val r = rig()
        r.bind(state(), tab = 0)
        assertNotNull("Average carries the measured line", chip(r, "series-average").swatchDrawable)
        assertNotNull("Spots carries the single-spot line", chip(r, "series-spots").swatchDrawable)
        assertTrue("the label stays", chip(r, "series-average").text.isNotEmpty())
        assertTrue("swatch at least 14 dp across", chip(r, "series-average").swatchDrawable!!.intrinsicWidth >= r.a.dp(14))
        assertFalse("Response picks series, not spots", has(r, "chip-1"))
        // turning Spots off takes the spot lines off the chart (the chip is the legend and the switch)
        val before = ShotKit.findAll(r.ui.root, { it is CurveView }).map { it as CurveView }.single().series.size
        chip(r, "series-spots").performClick()
        val after = ShotKit.findAll(r.ui.root, { it is CurveView }).map { it as CurveView }.single().series.size
        assertEquals("one line per spot went", before - Fake.positions.size, after)
        r.screen.showSpots = true
        // distortion lines are coloured by harmonic, the noise lines by spot kind: a spot chip has no swatch there
        for (tab in listOf(1, 2)) {
            r.bind(state(), tab = tab)
            for (i in 0..Fake.positions.size) assertNull("chip-$i on tab $tab", chip(r, "chip-$i").swatchDrawable)
        }
    }

    @Test fun `side chips carry the side colour only on Both`() {
        val r = rig(); val pal = r.ui.pal
        val both = listOf(CurveView.Series("Left", doubleArrayOf(100.0, 1000.0), doubleArrayOf(-30.0, -28.0), pal.side(Side.L)), CurveView.Series("Right", doubleArrayOf(100.0, 1000.0), doubleArrayOf(-31.0, -29.0), pal.side(Side.R)))
        r.bind(state(sideSel = 2, both = both), tab = 0)
        assertNotNull(chip(r, "side-0").swatchDrawable); assertNotNull(chip(r, "side-1").swatchDrawable)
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
