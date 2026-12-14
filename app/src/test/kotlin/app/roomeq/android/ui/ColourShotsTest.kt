package app.roomeq.android.ui

import android.app.Activity
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.Side
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Screenshots of the colour mappings on Results (spots, harmonics, sides): app/build/screenshots-0.2.9/<light|dark>/colours-*.png. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ColourShotsTest {
    private class Rig(val a: Activity) {
        val ui = Ui(a); val shell = Shell(a, ui); val screen = ResultsScreen(a, ui)
        fun show(state: ResultsState, tab: Int, spot: Int, name: String, tag: String) {
            screen.tab = tab; screen.spot = spot
            screen.bind(state, ResultsActions())
            shell.header("Living Room", null, "volume 85 % · high-pass 30 Hz 24 dB · other EQ off")
            shell.bar(listOf(BarItem("setup", "Setup", "⚙"), BarItem("measure", "Measure", "◉", "3"), BarItem("results", "Results", "▤"), BarItem("curves", "Curves", "≋")), "results") {}
            shell.show()
            ShotKit.screen(a, shell, name, tag); ShotKit.full(a, shell, name, tag)
        }
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = run("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = run("dark")

    private fun run(tag: String) {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val r = Rig(a); val pal = r.ui.pal
        val rangeHz = SessionMath.rangeHz(Fake.cal)
        val mono = ResultsState(Fake.positions, Fake.settings, rangeHz, "Living Room", SessionMath.combine(Fake.positions, Fake.settings, Fake.cal), null, null, null, emptyList())
        r.show(mono, 0, 0, "colours-results-response-all", tag)
        r.show(mono, 0, 2, "colours-results-response-spot2", tag)
        r.show(mono, 2, 0, "colours-results-distortion-all", tag)

        // Individual stereo: Left, Right, Both
        val (ss, _) = FakeSession.stereoSession(withFit = false)
        fun combinedOf(sd: Side) = ss.positionsOf(sd).let { ps -> if (ps.size >= 2) SessionMath.combine(ps, Fake.settings, Fake.cal) else null }
        val both = Side.entries.mapNotNull { sd ->
            val c = combinedOf(sd); val one = ss.positionsOf(sd).singleOrNull()
            val (f, db) = when { c != null -> c.freqHz to c.levelDb; one != null -> one.response.freqHz to one.response.levelDb; else -> return@mapNotNull null }
            CurveView.Series(sd.word, f, SessionMath.smoother.smooth(f, db), pal.side(sd), 2.5f)
        }
        val lines = ArrayList<ChartRange.Line>()
        for (sd in Side.entries) {
            for (p in ss.positionsOf(sd)) { lines += ChartRange.Line(p.response.freqHz, SessionMath.smoother.smooth(p.response.freqHz, p.response.levelDb)); p.response.noiseFloorDb()?.let { lines += ChartRange.Line(p.response.freqHz, it) } }
            combinedOf(sd)?.let { lines += ChartRange.Line(it.freqHz, SessionMath.smoother.smooth(it.freqHz, it.levelDb)) }
        }
        val range = ChartRange.auto(lines)
        for ((i, name) in listOf("left", "right", "both").withIndex()) {
            val sd = if (i == 1) Side.R else Side.L
            val ps = ss.positionsOf(sd)
            val st = ResultsState(ps, Fake.settings, rangeHz, "Living Room", combinedOf(sd), null, null, null, emptyList(), sideChips = true, sideSel = i, both = if (i == 2) both else emptyList(), sideRange = range, sideName = sd.word)
            r.show(st, 0, 0, "colours-results-side-$name", tag)
        }
        assertTrue(ShotKit.dir(tag).list()!!.any { it.startsWith("colours-results-side-both") })
    }
}
