package app.roomeq.android.ui

import android.content.Intent
import android.os.Looper
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshots of the spot card in the four states of the I1 finding (DSP write, a sweep, a pause between sweeps, analysis), light and dark.
 * Files go to build/screenshots-0.2.9/fix-i1-<FIXI1_PHASE>-<light|dark>/. Not an assertion test: the checks are in SpotCardTextTest.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SpotCardFixI1ShotsTest {
    private val controllers = ArrayList<ActivityController<SessionActivity>>()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private val NB = "\u00A0"
    private val T0 = System.currentTimeMillis()

    private fun live(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "up_living").putExtra("name", "Living Room")
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { settle(); it.previewMic(true, Fake.cal, "calibration.txt", Fake.level) }
    }

    private fun run(name: String, plan: StepPlan, msgs: List<String>): Pair<StepChecklist, String?> {
        val m = StepChecklist(plan)
        m.speakerChecked("85$NB%")
        val ins = MeasureInstruction(); var instr: String? = null; var now = T0
        for (msg in msgs) { now += 500; m.onProgress(msg, now); ins.from(msg.replace(NB, " "))?.let { instr = it } }
        return m to instr
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun shotsLight() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun shotsDark() = shots("dark")

    private fun shots(theme: String) {
        val tag = "fix-i1-${System.getenv("FIXI1_PHASE") ?: "run"}-$theme"
        val first = StepPlan("Spot 1 (MLP)", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, firstSpot = true, prepares = true, title = "Spot 1 (main spot)",
            highPass = HighPass(24, 30.0), otherEq = OtherEqMode.OFF, otherEqFilters = listOf("parametric EQ with 5 bands", "convolution (room correction, DRC-living.wav)"))
        val s = "Spot 1 (MLP)"
        val dsp = listOf("Reading the DSP config of Living Room")
        val ready = dsp + listOf("Switched this app's fit off on Living Room for the raw measurement (other filters kept)", "Settling for 2${NB}s (a DSP change restarts playback)", "Reading the DSP config after settling",
            "$s: hold the mic still for the next 3 sweeps (about 40${NB}s)")
        val cap = listOf("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound", "Starting the test sound: https://ha.example.invalid/local/room-eq/sweep.flac",
            "Music Assistant reports Living Room playing after 0.9${NB}s", "Sound detected 1.4${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)",
            "Waiting for the timing reference (5${NB}kHz to 20${NB}kHz chirp)", "Timing reference found 1203${NB}ms after the play command (52${NB}dB above the room noise)")
        val done = cap + listOf("Capture done: 13.0${NB}s recorded", "Stopping playback and clearing the queue", "Queue stopped and cleared")
        val nudge = "$s: nudge the mic a few inches now (next sweep in 4${NB}s)"
        val sweep = ready + listOf("$s: sweep 1 of 3") + cap
        val pause = ready + listOf("$s: sweep 1 of 3") + done + listOf("$s: analyzing sweep 1", nudge)
        val analysis = pause + listOf("$s: sweep 2 of 3") + done + listOf("$s: analyzing sweep 2", nudge, "$s: sweep 3 of 3") + done + listOf("$s: analyzing sweep 3", "$s: analyzing spot\u2026")
        val states = listOf("1-dsp-write" to dsp, "2-sweep" to sweep, "3-pause" to pause, "4-analysis" to analysis)
        val a = live()
        for ((name, msgs) in states) {
            a.previewSession(Fake.liveSession(emptyList())); a.showScreen("measure")
            val (m, instr) = run(name, first, msgs)
            val card = a.previewSpotCard(m, instr); settle(); a.showScreen("measure")
            ShotKit.screen(a, a.shellView, "spot-card-$name", tag)
            card.setDetailsOpen(true); settle(); a.showScreen("measure")
            ShotKit.screen(a, a.shellView, "spot-card-$name-details-open", tag)
            a.previewSpotEnds(); settle()
        }
    }
}
