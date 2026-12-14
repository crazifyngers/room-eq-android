package app.roomeq.android.ui

import android.content.Intent
import android.os.Looper
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.CaptureGapException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The engine's "Capture check: ... (N samples got, M expected)" progress line stays in the event log; the status banner never shows it. */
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
        )) {
            a.uiView.status("")
            a.progress(line)
            shadowOf(Looper.getMainLooper()).idle()
            val shown = banner.text.toString()
            assertFalse(shown, "samples got" in shown || "got," in shown || "expected" in shown || "Capture check" in shown)
        }
    }

    @Test fun `the redo lines for a capture gap, built from the exception the engine throws, show no sample counts on the banner`() {
        val a = session()
        val banner = a.uiView.banner
        val gap = CaptureGapException("1 capture gap: about 1824 samples lost at 3.2 s (402176 samples got, 404000 expected)", null)
        for (line in listOf("Discarding this capture: ${gap.plainReason}", "Discarding this capture again: ${gap.plainReason}", "Redo sweep: ${gap.plainReason}")) {
            a.uiView.status("")
            a.progress(line)
            shadowOf(Looper.getMainLooper()).idle()
            val shown = banner.text.toString()
            assertTrue(shown, "microphone lost some samples" in shown)
            assertFalse(shown, "samples got" in shown || "expected" in shown || "1824" in shown)
        }
    }
}
