package app.roomeq.android.ui

import android.app.Activity
import android.widget.FrameLayout
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SideLevelDifference
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Two labels of the fit settings: "Advanced · N more" counts the rows the group really holds (12 on a curve with no Match side levels row,
 * 13 with it), and the chart's goal legend writes the flatness goal as the sheet does (a typed 1.25 dB reads "±1.25 dB", never "±1.3 dB").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class FitSheetLabelsTest {
    private val base = SessionSettings("player_a", "Speaker A")

    private fun form(stereo: Boolean, side: SideLevelDifference?, mode: FitSheetMode): FitSettingsForm {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = a.findViewById<FrameLayout>(android.R.id.content)
        return FitSettingsForm(a, base, base, MeasureKind.RAW, stereo = stereo, sideLevel = side, mode = mode, present = { it.showIn(host) }) { }
    }

    /** The Advanced header's label, and the setting rows under it (each has a "set-" tag; the lines between them have none). */
    private fun advanced(f: FitSettingsForm): Pair<String, Int> {
        val rows = f.advanced.rows
        val n = (0 until rows.childCount).count { (rows.getChildAt(it).tag as? String)?.startsWith("set-") == true }
        return ShotKit.text(f.advanced.header).trim() to n
    }

    @Test fun `the Advanced label counts the rows it holds`() {
        // a curve of a mono session: no Match side levels row
        val (mono, nMono) = advanced(form(stereo = false, side = null, mode = FitSheetMode.CURVE))
        assertEquals(12, nMono)
        assertEquals("Advanced \u00B7 $nMono more", mono)
        // an Individual pair whose side levels can be matched: Match side levels is the 13th row
        val (pair, nPair) = advanced(form(stereo = true, side = SideLevelDifference(listOf(1.2), 1.2, true, 200.0, 2_000.0), mode = FitSheetMode.CURVE))
        assertEquals(13, nPair)
        assertEquals("Advanced \u00B7 $nPair more", pair)
        // the defaults sheet shows every setting
        val (defaults, nDefaults) = advanced(form(stereo = true, side = null, mode = FitSheetMode.DEFAULTS))
        assertEquals(13, nDefaults)
        assertEquals("Advanced \u00B7 $nDefaults more", defaults)
    }

    @Test fun `the goal legend writes the flatness goal as the fit settings sheet does`() {
        assertEquals("\u00B11.25\u00A0dB goal", goalLegend(1.25))
        assertEquals("\u00B11.5\u00A0dB goal", goalLegend(1.5))
        assertEquals("\u00B12.0\u00A0dB goal", goalLegend(2.0))
        for (v in listOf(0.5, 1.25, 1.5, 2.75, 3.0)) assertEquals("the sheet's flatness row and the legend agree at $v", "\u00B1${FitSettingsForm.dbText(v)}\u00A0dB goal", goalLegend(v))
    }
}
