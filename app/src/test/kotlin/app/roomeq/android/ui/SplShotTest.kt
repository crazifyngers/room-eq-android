package app.roomeq.android.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.View.MeasureSpec
import android.widget.TextView
import app.roomeq.android.HomeActivity
import app.roomeq.android.MeterCalActivity
import app.roomeq.android.core.analysis.SplCalibration
import app.roomeq.android.core.analysis.SplScale
import app.roomeq.android.engine.SessionMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * v0.3.7: dB SPL on the Results screen and the calibration screen, light and dark, at 412 x 915 dp. The screens go to the folder
 * in the system property spl.shots (default: the dev screens folder). The text checks assert what the views were given.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SplShotTest {
    private val outDir = File(System.getProperty("spl.shots") ?: "/srv/hermes-agents/home-assistant/releases/room-eq/dev/screens").apply { mkdirs() }
    private val rangeHz = SessionMath.rangeHz(Fake.cal)
    private val estimate = SplScale.estimate(-25.014)!!
    private val calibrated = SplScale.calibrated(SplCalibration.of("7001234", 74.0, -38.5, 1_796_700_000_000L))

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = all("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = all("dark")

    private fun state(spl: SplScale?) = ResultsState(
        Fake.positions, Fake.settings, rangeHz, "Living Room", SessionMath.combine(Fake.positions, Fake.settings, Fake.cal), null, null, null,
        listOfNotNull(spl?.let { Tone.INFO to it.methodLine() }), spl = spl,
        topNotes = if (spl != null) listOf(Triple(Tone.WARN, "Mic gain", "Mic gain may have changed; SPL estimates may be off. The room noise differs from earlier sessions of this mic by more than 6 dB.")) else emptyList(),
    )

    private fun texts(v: View, into: MutableList<String> = ArrayList()): List<String> {
        if (v is TextView) into += v.text.toString()
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) texts(v.getChildAt(i), into)
        return into
    }

    private fun shot(a: Activity, name: String, tag: String, state: ResultsState, tab: Int, spot: Int = 0, sheet: Boolean = false): List<String> {
        val ui = Ui(a); val shell = Shell(a, ui); val screen = ResultsScreen(a, ui)
        screen.tab = tab; screen.spot = spot; screen.bind(state)
        shell.header("Living Room", null, "volume 85 % · high-pass 30 Hz 24 dB · other EQ off")
        shell.bar(listOf(BarItem("setup", "Setup", "⚙"), BarItem("measure", "Measure", "◉", "3"), BarItem("results", "Results", "▤"), BarItem("curves", "Curves", "≋")), "results") {}
        shell.show()
        val dm = a.resources.displayMetrics
        if (!sheet) {
            ShotKit.layout(shell.root, dm.widthPixels, dm.heightPixels)
            val col = (ShotKit.find(shell.root) { it is android.widget.ScrollView } as android.widget.ScrollView).getChildAt(0)
            col.measure(MeasureSpec.makeMeasureSpec(col.width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)); col.layout(0, 0, col.measuredWidth, col.measuredHeight)
            write(col, name, tag, shell.pal.bg); return texts(col)
        }
        val sh = screen.qualitySheet()
        val body = sh.root
        body.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)); body.layout(0, 0, body.measuredWidth, body.measuredHeight)
        write(body, name, tag, shell.pal.card); return texts(body)
    }

    private fun write(v: View, name: String, tag: String, bg: Int) {
        val bmp = Bitmap.createBitmap(v.width, v.height.coerceAtLeast(10), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(bg); v.draw(c)
        val f = File(outDir, "$tag-$name.png"); f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }; bmp.recycle()
        assertTrue(f.length() > 1000)
    }

    private fun all(tag: String) {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        // the quality sheet's levels (dBFS and dB SPL) and the findings of the quality and distortion tabs, with the estimate
        val sheetText = shot(a, "spl-estimate-quality-levels", tag, state(estimate), 1, sheet = true)
        assertTrue(sheetText.any { it.startsWith("Levels (dB SPL, estimate)") })
        assertTrue(sheetText.any { it == "Peak (dB SPL)" })
        assertTrue(sheetText.any { it.startsWith("\u2248") || it.matches(Regex("\u2248.*\\d+")) })
        assertTrue(sheetText.any { it.contains("estimate from the Sens Factor") })
        assertTrue(sheetText.any { it.contains("full-scale sine reads -3 dBFS") })
        val q = shot(a, "spl-estimate-quality", tag, state(estimate), 1)
        assertTrue(q.any { it.contains("Mic gain may have changed; SPL estimates may be off.") })
        val d = shot(a, "spl-estimate-distortion", tag, state(estimate), 2)
        assertTrue(d.any { it.contains("dB\u00A0SPL (estimate)") })
        // calibrated numbers carry no approximation sign and say when they were calibrated
        val c = shot(a, "spl-calibrated-quality-levels", tag, state(calibrated), 1, sheet = true)
        assertTrue(c.any { it.startsWith("Levels (dB SPL, calibrated)") })
        assertTrue(c.any { it.contains("calibrated Dec") || it.contains("set against an SPL meter on Dec") })
        // without a Sens Factor and without a calibration: dBFS only
        val none = shot(a, "no-spl-quality-levels", tag, state(null), 1, sheet = true)
        assertFalse(none.any { it.contains("SPL") })
        val noneQ = shot(a, "no-spl-quality", tag, state(null), 1)
        assertFalse(noneQ.any { it.contains("SPL") })
        val noneD = shot(a, "no-spl-distortion", tag, state(null), 2)
        assertFalse(noneD.any { it.contains("SPL") })
        // the calibration screen: nothing calibrated yet (estimate), and calibrated
        for ((n, cal) in listOf("spl-calibration-screen" to null, "spl-calibration-screen-calibrated" to SplCalibration.of("7001234", 74.0, -38.5, 1_796_700_000_000L))) {
            val i = Intent(RuntimeEnvironment.getApplication(), MeterCalActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "up_living").putExtra("name", "Living Room")
            val ctl = Robolectric.buildActivity(MeterCalActivity::class.java, i); val m = ctl.setup().get()
            m.previewState("[USB] USB Measurement Mic (usb device, id 12)", "7001234", -25.014, cal, "35 %")
            val ui = m.javaClass.getDeclaredField("ui").apply { isAccessible = true }.get(m) as Ui
            val dm = m.resources.displayMetrics
            ShotKit.layout(ui.root, dm.widthPixels, dm.heightPixels)
            val col = ui.col
            col.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)); col.layout(0, 0, col.measuredWidth, col.measuredHeight)
            val t = texts(col)
            assertTrue(t.any { it == "Start" }); assertTrue(t.any { it.contains("plays only after you press Start") })
            assertEquals(cal != null, t.any { it == "Clear the calibration" })
            assertTrue(t.any { it.contains(if (cal != null) "Calibrated Dec" else "Estimate: dBFS + 119.0") })
            write(col, n, tag, ui.pal.bg)
            ctl.pause().stop().destroy()
        }
    }
}
