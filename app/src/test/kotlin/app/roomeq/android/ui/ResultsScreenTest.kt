package app.roomeq.android.ui

import android.app.Activity
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.engine.CompressionCheck
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.SessionMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Results screen: every tab with all spots and one spot, light and dark, the quality sheet, and the taps. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ResultsScreenTest {
    private val rangeHz = SessionMath.rangeHz(Fake.cal)

    private class Rig(val a: Activity) {
        val ui = Ui(a)
        val shell = Shell(a, ui)
        val screen = ResultsScreen(a, ui)
        var volumeTaps = 0
        fun show(state: ResultsState, tab: Int, spot: Int, name: String, tag: String) {
            screen.tab = tab; screen.spot = spot
            screen.bind(state, ResultsActions(onVolume = { volumeTaps++ }))
            shell.header("Living Room", null, "volume 85 % · high-pass 30 Hz 24 dB · other EQ off")
            val b = screen.badge()
            shell.bar(listOf(BarItem("measure", "Measure", "◉", "✓"), BarItem("results", "Results", "▤", b?.first, b?.second ?: Tone.OK), BarItem("eq", "EQ", "≋")), "results") {}
            shell.show()
            ShotKit.screen(a, shell, name, tag)
        }
    }

    private fun state(ps: List<PositionResult>, comp: CompressionResult? = null, choice: String? = null, excluded: Set<Int> = emptySet(), notes: List<Pair<Tone, String>> = emptyList(), combine: Boolean = true) =
        ResultsState(
            ps, Fake.settings, rangeHz, "Living Room",
            if (combine) SessionMath.combine(ps, Fake.settings, Fake.cal) else null, null,
            comp?.let { CompressionCheck(it, null, null) }, choice, notes, excluded,
        )

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = run("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = run("dark")

    private fun run(tag: String) {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val r = Rig(a)
        val notes = listOf(Tone.INFO to "Stream check: the stream played at 48 kHz without gaps.", Tone.WARN to "Measured with EQ on: this app's EQ was on while the compression check ran, so its result cannot be compared with a new measurement's.")
        val good = state(Fake.positions, Fake.compOk(), notes = notes)
        val names = listOf("response", "quality", "distortion", "compression")
        for (t in 0..3) { r.show(good, t, 0, "results-${names[t]}-all", tag); r.show(good, t, 2, "results-${names[t]}-spot2", tag) }
        r.show(good, 1, 1, "results-quality-spot1", tag)
        r.show(good, 1, 3, "results-quality-spot3", tag)
        // low SNR variant
        val low = state(Fake.lowSnrPositions, Fake.compOk(), excluded = setOf(2))
        r.show(low, 0, 0, "results-response-all-lowsnr", tag); r.show(low, 1, 0, "results-quality-all-lowsnr", tag); r.show(low, 0, 1, "results-response-spot1-lowsnr", tag)
        r.show(low, 2, 0, "results-distortion-all-lowsnr", tag)
        // compression variants
        r.show(state(Fake.positions, Fake.compFlagged(), choice = "kept anyway"), 3, 0, "results-compression-flagged", tag)
        r.show(state(Fake.positions, Fake.compShaky()), 3, 0, "results-compression-shaky", tag)
        r.show(state(Fake.positions, CompressionResult.notRun(CompressionStatus.SKIPPED, CompressionResult.SKIPPED_TEXT)), 3, 0, "results-compression-skipped", tag)
        r.show(state(Fake.positions, null), 3, 0, "results-compression-none", tag)
        r.show(state(emptyList(), null, combine = false), 0, 0, "results-empty", tag)
        // limits loose enough that no harmonic is over its limit: the green "No distortion warning" card
        val loose = state(Fake.positions, Fake.compOk()).let { ResultsState(it.positions, Fake.settings.copy(distH2Pct = 30.0, distH3Pct = 30.0, distH45Pct = 30.0), it.rangeHz, it.speaker, it.combined, null, it.compression, null, emptyList()) }
        r.show(loose, 2, 0, "results-distortion-ok-all", tag); r.show(loose, 2, 1, "results-distortion-ok-spot1", tag); r.show(loose, 1, 0, "results-quality-clean", tag)
        // sheet
        r.show(good, 1, 0, "results-quality-for-sheet", tag)
        ShotKit.sheet(a, r.shell, r.screen.qualitySheet(), "results-sheet-all", tag)
        r.show(low, 1, 3, "results-quality-for-sheet2", tag)
        ShotKit.sheet(a, r.shell, r.screen.qualitySheet(), "results-sheet-spot3-lowsnr", tag)
        r.show(low, 1, 0, "results-quality-for-sheet3", tag)
        ShotKit.sheet(a, r.shell, r.screen.qualitySheet(), "results-sheet-all-lowsnr", tag)
    }

    private fun rig(): Rig = Rig(Robolectric.buildActivity(Activity::class.java).setup().get())
    private fun taps(r: Rig, tag: String) = ShotKit.tagged(r.ui.root, tag).also { ShotKit.layout(r.shell.root, r.a.resources.displayMetrics.widthPixels, r.a.resources.displayMetrics.heightPixels) }.performClick()
    private fun has(r: Rig, tag: String) = ShotKit.find(r.ui.root) { it.tag == tag } != null

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun tabsChipsAndOpenSpot() {
        val r = rig()
        r.show(state(Fake.positions, Fake.compOk()), 0, 0, "tap-start", "light")
        assertEquals(0, r.screen.tab); assertTrue("Response's chips are the series", has(r, "series-spots") && has(r, "series-average")); assertFalse(has(r, "chip-3"))
        taps(r, "tab-2"); assertEquals(2, r.screen.tab); assertTrue(has(r, "chip-3")); assertFalse("Distortion shows one spot at a time", has(r, "chip-0"))
        taps(r, "chip-2"); assertEquals(2, r.screen.spot); assertEquals(2, r.screen.tab)
        taps(r, "tab-3"); assertEquals(3, r.screen.tab); assertFalse("no chips on Compression", has(r, "chip-0"))
        taps(r, "tab-1"); assertTrue(has(r, "chip-0")); assertEquals(2, r.screen.spot)   // the spot is kept
        taps(r, "chip-0"); assertEquals(0, r.screen.spot)
        r.screen.openSpot(2); assertEquals(3, r.screen.spot); assertEquals(1, r.screen.tab)
        r.screen.openSpot(0, tab = 0); assertEquals(1, r.screen.spot); assertEquals(0, r.screen.tab)
        // a finding that names one spot selects its chip
        r.screen.spot = 0; r.screen.tab = 1; r.screen.bind(state(Fake.lowSnrPositions, Fake.compOk()), ResultsActions())
        val n = ShotKit.findAll(r.ui.root, { (it.tag as? String)?.startsWith("find-") == true }).size
        assertTrue(n >= 3)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun sheetAndVolumeAndVerdicts() {
        val r = rig()
        r.show(state(Fake.positions, Fake.compFlagged()), 1, 0, "tap-q", "light")
        taps(r, "quality-table"); assertTrue(r.screen.sheet!!.isShowing); r.screen.sheet!!.dismiss()
        r.show(state(Fake.positions, Fake.compFlagged()), 3, 0, "tap-c", "light")
        assertTrue(has(r, "go-volume")); taps(r, "go-volume"); assertEquals(1, r.volumeTaps)
        // no button without the callback
        r.screen.bind(state(Fake.positions, Fake.compFlagged()), ResultsActions(null)); assertFalse(has(r, "go-volume"))
        // verdicts and badge
        val s = ResultsScreen(r.a, r.ui)
        assertNull(s.badge())
        s.bind(state(Fake.positions, Fake.compOk()))
        val verdicts = Fake.positions.indices.map { s.verdict(it) }
        println("verdicts: $verdicts badge ${s.badge()}")
        verdicts.forEach { assertFalse(it.second.contains("sweeps")); assertTrue(it.second.isNotEmpty()) }
        s.bind(state(Fake.lowSnrPositions, Fake.compOk()))
        val lv = Fake.lowSnrPositions.indices.map { s.verdict(it) }
        println("low verdicts: $lv badge ${s.badge()}")
        assertTrue(lv.any { it.first == Tone.WARN && it.second.contains("SNR low") })
        assertEquals("!" to Tone.WARN, s.badge())
        s.bind(state(emptyList(), null, combine = false)); assertNull(s.badge())
    }
}
