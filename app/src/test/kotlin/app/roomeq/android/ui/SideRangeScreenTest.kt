package app.roomeq.android.ui

import android.app.Activity
import app.roomeq.android.engine.SessionMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Results on an Individual stereo session: Left, Right and Both draw the Response chart on one level range; other charts and mono sessions keep their own. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class SideRangeScreenTest {
    private class Rig(val a: Activity) {
        val ui = Ui(a); val shell = Shell(a, ui); val screen = ResultsScreen(a, ui)
        fun bind(st: ResultsState, tab: Int) { screen.tab = tab; screen.spot = 0; screen.bind(st, ResultsActions()); shell.header("Speaker", null, ""); shell.show() }
        fun chart(): CurveView = ShotKit.findAll(ui.root, { it is CurveView }).map { it as CurveView }.first()
    }
    private fun rig() = Rig(Robolectric.buildActivity(Activity::class.java).setup().get())
    private val rangeHz = SessionMath.rangeHz(Fake.cal)

    private fun line(name: String, lo: Double, hi: Double, color: Int) = CurveView.Series(name, doubleArrayOf(50.0, 500.0, 5000.0), doubleArrayOf(lo, (lo + hi) / 2, hi), color)

    private fun sideState(sel: Int, range: ChartRange.Range?, both: List<CurveView.Series>, ps: List<app.roomeq.android.engine.PositionResult>) = ResultsState(
        ps, Fake.settings, rangeHz, "Speaker", SessionMath.combine(ps, Fake.settings, Fake.cal), null, null, null, emptyList(),
        sideChips = true, sideSel = sel, both = both, sideRange = range, sideName = if (sel == 1) "Right" else "Left",
    )

    @Test fun `Left, Right and Both report the same level range, which holds both sides`() {
        val r = rig(); val pal = r.ui.pal
        val left = line("Left", -48.0, -22.0, pal.left); val right = line("Right", -61.0, -30.0, pal.right)
        val both = listOf(left, right)
        // the activity builds the range with SideRange.of from every spot and the combined responses of both sides (here: the fixture's spots stand for both)
        val ps = Fake.positions
        val range = SideRange.of(ps + ps, listOf(SessionMath.combine(ps, Fake.settings, Fake.cal)))!!
        val seen = (0..2).map { sel -> r.bind(sideState(sel, range, both, ps), 0); r.chart().yRange }
        assertNotNull(seen[0]); assertEquals(seen[0], seen[1]); assertEquals(seen[1], seen[2])
        for (s in both) for (v in s.db) assertTrue("$v in ${seen[2]}", seen[2]!!.contains(v))
        for (p in ps) for (v in p.response.levelDb) if (v > -150 && v.isFinite()) assertTrue("spot level $v in ${seen[0]}", seen[0]!!.contains(v))
    }

    @Test fun `without a side range, and on the Distortion chart, each chart keeps its own range`() {
        val r = rig()
        r.bind(sideState(0, null, emptyList(), Fake.positions), 0); assertNull(r.chart().yRange)
        r.bind(sideState(0, ChartRange.Range(-90.0, 30.0, 10.0), emptyList(), Fake.positions), 2); assertNull("Distortion keeps its own range", r.chart().yRange)
        // a mono session (no side chips) has no given range
        val mono = ResultsState(Fake.positions, Fake.settings, rangeHz, "Speaker", SessionMath.combine(Fake.positions, Fake.settings, Fake.cal), null, null, null, emptyList())
        r.bind(mono, 0); assertNull(r.chart().yRange)
    }

    @Test fun `a spot that goes beyond the given range widens the Left or Right chart, never narrows it`() {
        val r = rig()
        val tiny = ChartRange.Range(-5.0, 15.0, 5.0)   // does not hold the fixture's spots
        r.bind(sideState(0, tiny, emptyList(), Fake.positions), 0)
        val y = r.chart().yRange!!
        assertTrue(y.lo <= tiny.lo && y.hi >= tiny.hi && y.hi - y.lo > tiny.hi - tiny.lo)
    }
}
