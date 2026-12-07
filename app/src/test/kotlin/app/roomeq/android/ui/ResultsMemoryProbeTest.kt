package app.roomeq.android.ui

import android.app.Activity
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.addFit
import app.roomeq.android.engine.syncTree
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * v0.3.5.5: how much Java heap the result views allocate while the user switches tabs and spots, and what a rebuild of the Curves
 * screen costs (the fit progress used to rebuild it every 500 ms). Prints "MEMPROBE" lines: bytes allocated by the test thread per
 * pass (deterministic, unlike a heap reading that depends on when the collector ran) and the live heap after a collection.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class ResultsMemoryProbeTest {
    // java.lang.management is not on the Android compile classpath: reached by reflection (the tests run on a desktop JVM)
    private val bean: Any = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    private val allocMethod = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
    private fun allocated(): Long = allocMethod.invoke(bean, Thread.currentThread().id) as Long
    private fun liveMb(): Double { repeat(3) { System.gc(); Thread.sleep(30) }; val r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) / 1048576.0 }
    private fun mb(b: Long) = "%.2f".format(b / 1048576.0)

    @Test fun probe() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val ui = Ui(a)
        val screen = ResultsScreen(a, ui)
        val rangeHz = SessionMath.rangeHz(Fake.cal)
        val ps = Fake.positions
        val state = ResultsState(ps, Fake.settings, rangeHz, "Living Room", SessionMath.combine(ps, Fake.settings, Fake.cal), null, null, null, emptyList())
        val names = listOf("response", "quality", "distortion", "compression")
        // warm up (class loading, lazies)
        for (t in 0..3) { screen.tab = t; screen.spot = 0; screen.bind(state) }
        val before = liveMb()
        val perTab = LongArray(4)
        repeat(3) {
            for (t in 0..3) for (spot in 0..ps.size) {
                val a0 = allocated()
                screen.tab = t; screen.spot = spot; screen.bind(state)
                perTab[t] += allocated() - a0
            }
        }
        for (t in 0..3) println("MEMPROBE results ${names[t]}: ${mb(perTab[t] / 3)} MB allocated per pass over all spots (${ps.size + 1} views)")
        screen.tab = 2; screen.spot = 0
        var worst = 0L
        repeat(5) { val a0 = allocated(); screen.bind(state); worst = maxOf(worst, allocated() - a0) }
        println("MEMPROBE results distortion all-spots draw: ${mb(worst)} MB allocated by one draw (${ps.size} spots)")
        println("MEMPROBE live heap after the views: ${"%.1f".format(liveMb())} MB (before ${"%.1f".format(before)} MB)")

        // the Curves screen while a fit runs: one rebuild per 500 ms tick
        val (s, o) = Fake.savedSession(); s.syncTree()
        val shell = Shell(a, ui); shell.header("Living Room", "Session 2:05 PM", "volume 85 %")
        val curves = CurvesScreen(a, ui, shell)
        fun cs(i: Int) = CurvesState(s, "Living Room", outcome = { o["curve-1"] }, fitProgressText = "Fit $i of 40", fittingNodeId = "curve-1", fitFraction = i / 40.0, canUndo = true, reenableOffered = false,
            otherEqLine = "Other EQ: off", highPassNote = "30 Hz high-pass", applyFacts = { ApplyFacts("30 Hz 24 dB", "kept", "Parametric EQ (user)", "off", "kept") })
        curves.bind(cs(0), CurvesActions()); curves.openNode("curve-1"); curves.bind(cs(1), CurvesActions())
        var total = 0L
        repeat(28) { i -> val a0 = allocated(); curves.bind(cs(i + 2), CurvesActions()); total += allocated() - a0 }
        println("MEMPROBE curves rebuilds while fitting: ${mb(total)} MB allocated by 28 rebuilds (${mb(total / 28)} MB each); the fit tick now updates the bar and text in place")
        assertTrue(total > 0)
    }
}
