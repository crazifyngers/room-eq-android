package app.roomeq.android.ui

import android.app.Activity
import android.content.Intent
import android.os.Looper
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.engine.CompressionCheck
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.FitParams
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.addCurve
import app.roomeq.android.engine.addFit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Results on an Individual stereo session: Left, Right and Both draw each chart (Response, Noise, Distortion, Compression) on one range; mono sessions keep their own. */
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

    // ---- the real path: SessionActivity builds the range, ResultsScreen and CurvesScreen hand it to the chart

    private val controllers = ArrayList<ActivityController<*>>()
    @After fun closeActivities() { controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear() }
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun tap(a: SessionActivity, tag: String) {
        val dm = RuntimeEnvironment.getApplication().resources.displayMetrics
        ShotKit.layout(a.shellView.root, dm.widthPixels, dm.heightPixels)
        // a tree node of the EQ tab is tagged on the TreeNode; its tap listener is on the card inside it
        val v = ShotKit.tagged(a.shellView.root, tag)
        (if (v is app.roomeq.android.ui.kit.TreeNode) v.card else v).performClick(); settle()
    }
    private fun charts(a: SessionActivity): List<CurveView> = ShotKit.findAll(a.shellView.root, { it is CurveView }).map { it as CurveView }

    private fun live(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "player-1").putExtra("name", "Speaker")
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { settle() }
    }

    /** The stereo fixture with every Right spot [dropDb] quieter, so the two sides sit on clearly different levels; fitted from those spots. */
    private fun stereo(dropDb: Double): Pair<SavedSession, Map<String, FitOutcome>> {
        val (s, _) = FakeSession.stereoSession(withFit = false)
        val quiet = s.positions.map { p ->
            if (p.side != Side.R) p else p.copy(response = FrequencyResponse(p.response.freqHz, DoubleArray(p.response.levelDb.size) { p.response.levelDb[it] - dropDb }, p.response.snrDb))
        }
        s.positions.clear(); s.positions += quiet
        val st = s.settings.copy(target = BuiltInTargets.harman2013(48_000.0))
        val c = s.addCurve(st, FakeSession.at(9, 10))
        val so = Retune.fitSides(s, FitParams(st, s.positions.indices.toList()))
        s.addFit(Retune.toStoredStereo("fit-1", FakeSession.at(9, 12), so), c.id)
        return s to mapOf("fit-1" to so.left, "fit-1:R" to so.right)
    }

    private fun openStereo(dropDb: Double = 18.0): Pair<SessionActivity, SavedSession> {
        val (s, out) = stereo(dropDb)
        val a = live(); a.previewSession(s, out); settle()
        return a to s
    }

    @Test fun `Results of an Individual session draw Left, Right and Both on one level range that holds both sides`() {
        val (a, s) = openStereo()
        a.showScreen("results"); settle()
        val seen = (0..2).map { sel -> tap(a, "side-$sel"); assertEquals(sel, a.resultsSide); charts(a).first().yRange }
        for (y in seen) assertNotNull("a Response chart has a level range", y)
        assertEquals("Left and Right", seen[0], seen[1]); assertEquals("Right and Both", seen[1], seen[2])
        val range = seen[0]!!
        var spotLevels = 0
        for (side in Side.entries) for (p in s.positionsOf(side)) for (v in p.response.levelDb) if (v.isFinite() && v > -150) { spotLevels++; assertTrue("$side spot level $v in $range", range.contains(v)) }
        assertTrue("both sides were checked ($spotLevels levels)", spotLevels > 100)
        // the fixture tells the sides apart: the Right spots alone do not fit the Left spots' own range
        val leftOwn = SideRange.of(s.positionsOf(Side.L), emptyList())!!; val rightOwn = SideRange.of(s.positionsOf(Side.R), emptyList())!!
        assertTrue("sides differ: $leftOwn / $rightOwn", leftOwn != rightOwn)
    }

    @Test fun `the Left and the Right chart of a fitted curve share one level range that holds both sides`() {
        val (a, _) = openStereo()
        a.showScreen("eq"); settle()
        tap(a, "node-curve-1")
        val left = charts(a).first { it.tag == "chart" }.yRange
        tap(a, "chip-1"); assertEquals(Side.R, a.curvesScreen.side)
        val right = charts(a).first { it.tag == "chart" }.yRange
        assertNotNull(left); assertNotNull(right)
        assertEquals("Left and Right chart", left, right)
        // each side's own range is smaller than the shared one, so a range made from one side alone would not hold the other side
        val l = a.curvesScreen.outcomeOf("curve-1", Side.L)!!.second; val r = a.curvesScreen.outcomeOf("curve-1", Side.R)!!.second
        val ownL = a.curvesScreen.rangeOf(l); val ownR = a.curvesScreen.rangeOf(r)
        assertTrue("the sides need different ranges: $ownL / $ownR", ownL != ownR)
        assertEquals(ChartRange.shared(ownL, ownR), left)
        for (own in listOf(ownL, ownR)) assertTrue("$own is inside $left", left!!.lo <= own.lo && left.hi >= own.hi)
        assertTrue("one side's range alone would be too small: $ownL / $ownR in $left", left!!.lo < ownL.lo || left.hi > ownL.hi)
        assertTrue("one side's range alone would be too small: $ownR / $ownL in $left", left.lo < ownR.lo || left.hi > ownR.hi)
        // and the charts draw every level of both outcomes that the axis rule counts (20 Hz to 20 kHz, above -150 dB)
        for (o in listOf(l, r)) for (series in listOf(o.smoothedDb, o.predictedDb, o.targetDb)) series.forEachIndexed { i, v ->
            if (o.freqHz[i] in ChartRange.F_MIN..ChartRange.F_MAX && v.isFinite() && v > -150) assertTrue("$v at ${o.freqHz[i]} Hz in $left", left.contains(v))
        }
    }

    /** The stereo fixture with the Right side 15 dB noisier, its harmonics 8 dB higher and its compression check flagged: each side's own axes differ. */
    private fun unequal(): SavedSession {
        val (s, _) = FakeSession.stereoSession(withFit = false)
        val ps = s.positions.map { p ->
            if (p.side != Side.R) p else {
                val d = p.distortion!!
                p.copy(
                    response = p.response.copy(snrDb = p.response.snrDb?.let { v -> DoubleArray(v.size) { v[it] - 15.0 } }),
                    distortion = DistortionResult(d.freqHz, d.fundamentalDb, d.harmonicDb.map { h -> DoubleArray(h.size) { h[it] + 8.0 } }, d.noiseDb),
                )
            }
        }
        s.positions.clear(); s.positions += ps
        s.compressionBySide[Side.R] = CompressionCheck(Fake.compFlagged(), null, null)
        return s
    }

    @Test fun `Noise, Distortion and Compression draw Left and Right on one axis that holds both sides`() {
        val s = unequal()
        val a = live(); a.previewSession(s); settle()
        a.showScreen("results"); settle()
        val r = a.resultsScreen
        for (tab in 1..3) {
            val seen = (0..1).map { side -> a.resultsSide = side; r.tab = tab; r.spot = 0; a.render(); settle(); charts(a).first().yRange }
            assertNotNull("tab $tab: Left has an axis", seen[0])
            assertEquals("tab $tab: Left and Right", seen[0], seen[1])
            if (tab != 3) {
                // one spot of either side (a spot chip) keeps the same axis
                for (side in 0..1) { a.resultsSide = side; r.tab = tab; r.spot = 2; a.render(); settle(); assertEquals("tab $tab, side $side, spot 2", seen[0], charts(a).first().yRange) }
            }
            if (tab == 1) {
                // the Left chart holds the Right side's (lower) SNR too
                var n = 0
                for (side in Side.entries) for (p in s.positionsOf(side)) p.response.snrDb!!.forEachIndexed { i, v ->
                    val f = p.response.freqHz[i]
                    if (f in ChartRange.F_MIN..ChartRange.F_MAX && v.isFinite() && v > -150) { n++; assertTrue("$side SNR $v at $f Hz in ${seen[0]}", seen[0]!!.contains(v)) }
                }
                assertTrue("both sides checked ($n points)", n > 100)
            }
        }
    }

    @Test fun `without a side range, and on the Distortion chart, each chart keeps its own range`() {
        val r = rig()
        r.bind(sideState(0, null, emptyList(), Fake.positions), 0); assertNull(r.chart().yRange)
        r.bind(sideState(0, ChartRange.Range(-90.0, 30.0, 10.0), emptyList(), Fake.positions), 2); assertEquals("Distortion keeps its own (percent) range", 0.0, r.chart().yRange!!.lo, 0.0)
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
