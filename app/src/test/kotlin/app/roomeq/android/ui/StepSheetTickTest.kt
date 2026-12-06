package app.roomeq.android.ui

import android.app.Activity
import android.os.Looper
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** the step sheet's countdown tick is one chain that keeps no state from tick to tick and stops with the sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StepSheetTickTest {
    private fun nudging(now: Long): StepChecklist = StepChecklist(StepPlan("Spot 2", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, title = "Spot 2")).also {
        it.speakerChecked("32\u00A0%")
        it.onProgress("Spot 2: sweep 1 of 3", now)
        it.onProgress("Spot 2: analyzing sweep 1", now + 100)
        it.onProgress("Spot 2: nudge the mic a few inches now (next sweep in 600\u00A0s)", now + 200)
    }

    @Test fun `the countdown tick runs as one chain, grows nothing and stops on dismiss`() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val looper = shadowOf(Looper.getMainLooper())
        val sheet = StepSheet(a, Pal(false)) {}
        val now = System.currentTimeMillis()
        val m = nudging(now)
        sheet.show()
        sheet.update(m, "Spot 2 — nudge the mic", now)
        val rows = sheet.rowCount
        assertEquals("one running countdown (the nudge)", 1, sheet.countdownRows)

        looper.idleFor(Duration.ofSeconds(30))
        val first = sheet.tickRuns
        assertTrue("about 4 ticks a second: $first in 30 s", first in 100..125)
        assertEquals(rows, sheet.rowCount)
        assertEquals(1, sheet.countdownRows)

        // a second show() and many updates must not add a second chain or rows
        sheet.show()
        repeat(200) { sheet.update(m, "Spot 2 — nudge the mic", now) }
        looper.idleFor(Duration.ofSeconds(30))
        val second = sheet.tickRuns - first
        assertTrue("still one chain after a second show(): $second ticks in 30 s", second in 100..125)
        assertEquals(rows, sheet.rowCount)
        assertEquals(1, sheet.countdownRows)

        sheet.dismiss()
        val atDismiss = sheet.tickRuns
        looper.idleFor(Duration.ofSeconds(10))
        assertEquals("no tick after dismiss", atDismiss, sheet.tickRuns)
    }
}
