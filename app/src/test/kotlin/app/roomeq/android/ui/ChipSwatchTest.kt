package app.roomeq.android.ui

import android.app.Activity
import android.widget.TextView
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.Side
import org.junit.Assert.assertEquals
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

    private fun chip(r: Rig, tag: String) = ShotKit.tagged(r.ui.root, tag) as TextView
    private fun swatch(v: TextView): ChipSwatch? = v.compoundDrawablesRelative[0] as? ChipSwatch

    @Test fun `spot chips carry the spot colour on Response and not on Distortion`() {
        val r = rig(); val pal = r.ui.pal
        r.bind(state(), tab = 0)
        assertNull("All spots has no swatch", swatch(chip(r, "chip-0")))
        for (i in 1..Fake.positions.size) {
            val sw = swatch(chip(r, "chip-$i")); assertNotNull("chip-$i", sw)
            assertEquals(pal.spot(i - 1), sw!!.swatchColor)
            assertTrue("swatch at least 14 dp across", sw.bounds.width() >= r.a.dp(14))
            assertTrue("the label stays", chip(r, "chip-$i").text.isNotEmpty())
        }
        // selected and unselected both keep the swatch
        r.bind(state(), tab = 0, spot = 2)
        assertNotNull(swatch(chip(r, "chip-2"))); assertNotNull(swatch(chip(r, "chip-1")))
        // distortion lines are coloured by harmonic: a spot colour beside a harmonic line would mislead
        r.bind(state(), tab = 2)
        for (i in 0..Fake.positions.size) assertNull("chip-$i on Distortion", swatch(chip(r, "chip-$i")))
        r.bind(state(), tab = 1)
        for (i in 0..Fake.positions.size) assertNull("chip-$i on Quality", swatch(chip(r, "chip-$i")))
    }

    @Test fun `side chips carry the side colour only on Both`() {
        val r = rig(); val pal = r.ui.pal
        val both = listOf(CurveView.Series("Left", doubleArrayOf(100.0, 1000.0), doubleArrayOf(-30.0, -28.0), pal.side(Side.L)), CurveView.Series("Right", doubleArrayOf(100.0, 1000.0), doubleArrayOf(-31.0, -29.0), pal.side(Side.R)))
        r.bind(state(sideSel = 2, both = both), tab = 0)
        assertEquals(pal.left, swatch(chip(r, "side-0"))!!.swatchColor); assertEquals(pal.right, swatch(chip(r, "side-1"))!!.swatchColor)
        assertNull(swatch(chip(r, "side-2")))
        r.bind(state(sideSel = 0), tab = 0)
        for (i in 0..2) assertNull("Left selected colours the chart by spot", swatch(chip(r, "side-$i")))
    }

    @Test fun `every chart on the Results tabs has a legend entry for each named line`() {
        val r = rig()
        for (tab in listOf(0, 2, 3)) {
            r.bind(state(), tab = tab)
            val charts = ShotKit.findAll(r.ui.root, { it is CurveView }).map { it as CurveView }
            if (tab != 3) assertTrue("tab $tab has a chart", charts.isNotEmpty())
            for (c in charts) {
                assertTrue("tab $tab: legend on", c.showLegend)
                // an unnamed line (the noise floor) is explained by an extra key; every other line is named
                val unnamed = c.series.count { it.name.isEmpty() }
                if (unnamed > 0) assertTrue("tab $tab: unnamed lines need a key", c.extraKeys.isNotEmpty())
                assertTrue("tab $tab: at least one named line", c.series.any { it.name.isNotEmpty() })
            }
        }
        // one spot only: the Response chart still has a legend (the spot's name)
        r.bind(state(), tab = 0, spot = 1)
        val one = ShotKit.findAll(r.ui.root, { it is CurveView }).map { it as CurveView }.single()
        assertEquals(Fake.positions[0].name.replace(" (MLP)", ""), one.series.first { it.name.isNotEmpty() }.name)
    }
}
