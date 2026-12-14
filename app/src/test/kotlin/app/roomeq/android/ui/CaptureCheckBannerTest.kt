package app.roomeq.android.ui

import android.content.Intent
import android.os.Looper
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The engine's "Capture check: ..." progress lines (sample counts, a sweep's clock offset) stay in the event log; the status banner never
 * shows them. That the engine's screen lines (Discarding this capture, Redo sweep, analyzing sweep N failed) carry no counts is tested
 * on the engine's own output in CaptureGapTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CaptureCheckBannerTest {
    private fun session(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            .putExtra("player_id", "up_living").putExtra("name", "Living Room").putExtra("kind", "RAW")
        return Robolectric.buildActivity(SessionActivity::class.java, i).setup().get()
    }

    @Test fun `a capture check line, healthy or with a gap, does not reach the status banner`() {
        val a = session()
        val banner = a.uiView.banner
        a.progress("Mic started")   // an ordinary line does reach the banner
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(banner.text.toString(), "Mic started" in banner.text.toString())
        for (line in listOf(
            "Capture check: about 1824 samples lost at 2.1 s (402176 samples got, 404000 expected)",
            "Capture check: no samples lost (480000 got, 480000 expected); longest wait for the mic 310 ms",
            // the clock-offset check of a sweep's timing references (MeasurementEngine.analyse): its numbers stay in the log too
            "Capture check: Spot 1: sweep 3: the timing references measured a clock offset of +900\u00A0ppm, more than 250\u00A0ppm: samples were probably lost during the sweep",
        )) {
            a.uiView.status("")
            a.progress(line)
            shadowOf(Looper.getMainLooper()).idle()
            val shown = banner.text.toString()
            assertFalse(shown, "samples got" in shown || "got," in shown || "expected" in shown || "Capture check" in shown || "ppm" in shown)
        }
    }
}
