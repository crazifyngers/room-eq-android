package app.roomeq.android.ui

import android.app.Activity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The layout kit (Shell, RowCard, Chips, Tabs, SegButtons, Sheet) in light and dark, and that taps reach their handlers. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ShellKitTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = run("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = run("dark")

    private fun run(tag: String) {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val ui = Ui(a)
        val shell = Shell(a, ui)
        shell.header("Living Room", "Session 2:05 PM", "volume 85 % · high-pass 30 Hz 24 dB · other EQ off")
        var tapped = ""
        shell.bar(listOf(BarItem("measure", "Measure", "◉", "3"), BarItem("results", "Results", "▤", "1", Tone.WARN), BarItem("eq", "EQ", "≋", "3")), "measure") { tapped = it }
        ui.cap("Spots")
        val card = ui.rowCard()
        card.row("Spot 1 · main seat", "3 sweeps", "✓", valueTone = Tone.OK) { tapped = "spot1" }
        card.row("Spot 3", "3 sweeps · SNR low 22-26 Hz", "!", valueTone = Tone.WARN) { tapped = "spot3" }
        card.row("Harman", "Fit: 9 filters · 1.83 dB", pill = "On speaker", onClick = { tapped = "h1" })
        card.row("Refine pass 2", "3 spots with this EQ on · 7 filters · 1.21 dB", indent = 1, onClick = { tapped = "h2" })
        card.row("+ Add a curve", "Fits the same sweeps to another target", titleColor = ui.pal.accent, onClick = {})
        ui.chips().set(listOf("All spots", "Spot 1", "Spot 2", "Spot 3"), 0) { tapped = "chip$it" }
        ui.tabs().set(listOf("Response", "Quality", "Distortion", "Compression"), 1) { tapped = "tab$it" }
        ui.seg().set(listOf("Most accurate" to "10 filters · 1.76 dB", "Fewest, ≤ 1.0 dB" to "9 filters · 1.83 dB", "Fewest, ≤ 1.5 dB" to "6 filters · 2.03 dB"), 1) { tapped = "seg$it" }
        val f = ui.rowCard()
        f.finding(Tone.WARN, "Low SNR at 22-26 Hz", "Spot 3 · 14 dB (limit 20 dB) · left out of the fit")
        f.finding(Tone.OK, "Sweeps agree", "All spots within 0.5 dB between sweeps")
        f.finding(Tone.INFO, "Speaker range", "Judged 30 Hz - 14.5 kHz")
        shell.footer(shell.footerButton("Measure another spot") {}, shell.footerButton("Remove the last spot", primary = false) {})
        shell.show()
        ShotKit.screen(a, shell, "kit-screen", tag)

        // taps
        ShotKit.layout(shell.root, a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels)
        shell.barButton("results")!!.performClick(); assertEquals("results", tapped)
        assertEquals("bar-results", shell.barButton("results")!!.tag)
        // a disabled bar item (Results and EQ before the first spot) does nothing when tapped
        shell.bar(listOf(BarItem("measure", "Measure", "◉"), BarItem("results", "Results", "▤", enabled = false), BarItem("eq", "EQ", "≋", enabled = false)), "measure") { tapped = it }
        tapped = ""
        assertFalse(shell.barButton("results")!!.isEnabled)
        shell.barButton("results")!!.performClick(); shell.barButton("eq")!!.performClick(); assertEquals("", tapped)
        shell.barButton("measure")!!.performClick(); assertEquals("measure", tapped)
        ShotKit.tagged(shell.root, "chip-2").performClick(); assertEquals("chip2", tapped)
        ShotKit.tagged(shell.root, "tab-3").performClick(); assertEquals("tab3", tapped)
        ShotKit.tagged(shell.root, "seg-0").performClick(); assertEquals("seg0", tapped)

        val sheet = ui.sheet().title("Volume").text("Sets the Living Room volume in Music Assistant.")
        sheet.option("Off", on = false) {}; sheet.option("12 dB/oct Butterworth", on = false) {}; sheet.option("24 dB/oct Butterworth", "30 Hz", on = true) {}
        sheet.primary("Done") {}; sheet.secondary("Cancel")
        ShotKit.sheet(a, shell, sheet, "kit-sheet", tag)
        assertTrue(ShotKit.dir(tag).resolve("kit-sheet.png").exists())
    }
}
