package app.roomeq.android.engine

import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.atomic.AtomicInteger

/**
 * The step checklist of a spot. Part 1 feeds it the engine's own lines by hand (the exact texts, with the
 * non-breaking spaces) to pin the states, folding, countdowns and redo lines; part 2 runs the real [MeasurementEngine] on the simulated
 * room with the checklist listening to its progress, for a first spot (1, 1b, 1c), a later spot, a Refine spot and a moving-mic capture,
 * and checks after EVERY message that the checklist is never ahead of what the engine reported.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StepChecklistTest {
    private val NB = "\u00A0"

    // ------------------------------------------------------------------ part 1: scripted messages

    private fun spot(first: Boolean = true, n: Int = 3, kind: MeasureKind = MeasureKind.RAW, prepares: Boolean = false, name: String = "Spot 1 (MLP)") =
        StepChecklist(StepPlan(name, MeasureMode.SWEEP_SPOTS, kind, n, firstSpot = first, prepares = prepares, title = "Spot 1 of 4 (main spot)"))

    private var t = 0L
    private fun StepChecklist.ev(msg: String, dt: Long = 500): StepChecklist { t += dt; onProgress(msg, t); return this }

    /** The lines the engine writes for one good capture, in its order. */
    private fun capture(c: StepChecklist, play: String = "0.8${NB}s", detect: String = "1.2${NB}s") {
        c.ev("Reading Living Room and its DSP before the capture")
            .ev("Before the capture: volume 32$NB%, idle")
            .ev("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound")
            .ev("Starting the test sound: https://ha.example.invalid/local/room-eq/sweep.flac", 3000)
            .ev("Test sound requested: https://ha.example.invalid/local/room-eq/sweep.flac")
            .ev("Waiting for Music Assistant to report Living Room playing the test sound")
            .ev("Music Assistant reports Living Room playing after $play")
            .ev("Sound detected $detect after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)")
            .ev("Stream check: not needed")
            .ev("Waiting for the timing reference (5${NB}kHz to 20${NB}kHz chirp)")
            .ev("Timing reference found 1203${NB}ms after the play command (52${NB}dB above the room noise)", 1600)
            .ev("Capture done: 9.5${NB}s recorded", 6800)
            .ev("Stopping playback and clearing the queue")
            .ev("Queue stopped and cleared")
    }

    private fun StepChecklist.row(prefix: String) = lines().first { it.depth == 0 && it.title.startsWith(prefix) }
    private fun StepChecklist.sub(prefix: String) = lines().first { it.depth == 1 && it.title.startsWith(prefix) }

    @Test fun `a new spot lists every step as pending, in order, before anything happens`() {
        val c = spot(); c.speakerChecked("32$NB%")
        val titles = c.lines().filter { it.depth == 0 }.map { it.title }
        assertEquals(
            listOf(
                "Check the speaker and volume", "Sweep 1 of 3",
                "Sweep 1b: repeat at full level (used only for the compression check)", "Sweep 1c: 6${NB}dB quieter (used only for the compression check)",
                "Pause between sweeps", "Sweep 2 of 3", "Pause between sweeps", "Sweep 3 of 3",
                "Analyze the spot (response, noise, distortion)", "Compression check", "Result",
            ), titles,
        )
        val states = c.lines().map { it.state }
        assertEquals(StepState.DONE, states[0]); assertTrue(states.drop(1).all { it == StepState.PENDING })
        assertEquals("volume 32$NB%", c.lines()[0].detail)
        assertFalse(c.ended)
    }

    @Test fun `a later spot has no 1b, 1c, compression row or speaker preparation`() {
        val c = spot(first = false, n = 2, name = "Spot 2")
        assertEquals(
            listOf("Check the speaker and volume", "Sweep 1 of 2", "Pause between sweeps", "Sweep 2 of 2", "Analyze the spot (response, noise, distortion)", "Result"),
            c.lines().map { it.title },
        )
    }

    @Test fun `a refine spot says this app's EQ is checked on and the compression check is skipped, nothing is played for it`() {
        val c = spot(kind = MeasureKind.REFINE, prepares = true, n = 2, name = "Spot 1")
        assertEquals(
            listOf("Check the speaker and volume", "Check this app's fit is on (refine measures with it on)", "Sweep 1 of 2", "Pause between sweeps", "Sweep 2 of 2", "Analyze the spot (response, noise, distortion)", "Compression check", "Result"),
            c.lines().map { it.title },
        )
        c.ev("Reading the DSP config of Living Room").ev("This app's fit is on for Living Room").ev("Settling for 2${NB}s (a DSP change restarts playback)")
        assertEquals(StepState.RUNNING, c.row("Check this app's fit").state)
        assertEquals(2, c.row("Check this app's fit").countdownSec(t))   // the settling counts down
        c.ev("Reading the DSP config after settling")
        c.ev("Spot 1: ${app.roomeq.android.core.analysis.CompressionResult.SKIPPED_TEXT}")
        assertEquals(StepState.SKIPPED, c.row("Compression check").state)
        assertTrue(c.row("Compression check").detail!!.startsWith("Compression check skipped in Refine"))
        c.ev("Spot 1: sweep 1 of 2")
        assertEquals(StepState.DONE, c.row("Check this app's fit").state); assertEquals("on", c.row("Check this app's fit").detail)
    }

    @Test fun `the EQ step says none on the speaker when there is none, or that it was switched off`() {
        val a = spot(prepares = true)
        a.ev("Reading the DSP config of Living Room").ev("No fit of this app is switched on for Living Room: nothing to switch off")
        assertEquals("none on the speaker, nothing to switch off", a.row("Switch off this app's fit").detail)
        val b = spot(prepares = true)
        b.ev("Reading the DSP config of Living Room").ev("Switched this app's fit off on Living Room for the raw measurement (other filters kept)")
        assertTrue(b.row("Switch off this app's fit").detail!!.startsWith("switched off"))
        assertEquals(StepState.RUNNING, b.row("Switch off this app's fit").state)
    }

    @Test fun `a sweep shows its sub-steps while it runs, with a countdown, and folds to one line when it is over`() {
        val c = spot(first = false, n = 2, name = "Spot 2")
        c.ev("Spot 2: sweep 1 of 2")
        assertEquals(StepState.RUNNING, c.row("Sweep 1 of 2").state)
        // the six sub-steps are listed, all pending (the timing reference after the sound is detected)
        assertEquals(listOf("Listen to the room", "Play the sweep", "Sound detected", "Timing reference found", "Record the sweep", "Stop and clear the queue"), c.lines().filter { it.depth == 1 }.map { it.title })
        c.ev("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound")
        val listen = c.sub("Listen to the room")
        assertEquals("Listen to the room for 3${NB}s", listen.title); assertEquals(StepState.RUNNING, listen.state)
        assertEquals(3, listen.countdownSec(t)); assertEquals(1, listen.countdownSec(t + 2000)); assertEquals(0, listen.countdownSec(t + 9000))
        assertEquals(StepState.PENDING, c.sub("Play the sweep").state)
        c.ev("Starting the test sound: x", 3000)
        assertEquals(StepState.DONE, c.sub("Listen to the room").state); assertEquals(StepState.RUNNING, c.sub("Play the sweep").state)
        c.ev("Waiting for Music Assistant to report Living Room playing the test sound").ev("Music Assistant reports Living Room playing after 0.8${NB}s")
        assertEquals(StepState.DONE, c.sub("Play the sweep").state); assertEquals(StepState.RUNNING, c.sub("Sound detected").state)
        c.ev("Sound detected 1.2${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)")
        assertEquals("Sound detected after 1.2${NB}s", c.sub("Sound detected").title); assertEquals(StepState.DONE, c.sub("Sound detected").state)
        assertEquals(StepState.RUNNING, c.sub("Wait for the timing reference").state)
        c.ev("Waiting for the timing reference (5${NB}kHz to 20${NB}kHz chirp)")
        c.ev("Timing reference found 1203${NB}ms after the play command (52${NB}dB above the room noise)", 1600)
        assertEquals(StepState.DONE, c.sub("Timing reference found").state); assertEquals("at 1203${NB}ms after the play command", c.sub("Timing reference found").detail)
        assertEquals(StepState.RUNNING, c.sub("Record the sweep").state); assertEquals(9, c.sub("Record the sweep").countdownSec(t))
        c.ev("Capture done: 9.5${NB}s recorded", 6800).ev("Stopping playback and clearing the queue")
        assertEquals(StepState.RUNNING, c.sub("Stop and clear the queue").state)
        c.ev("Queue stopped and cleared")
        assertEquals(StepState.DONE, c.sub("Stop and clear the queue").state)
        // nothing folds until the engine moves on: the sweep line is still the running one
        assertEquals(StepState.RUNNING, c.row("Sweep 1 of 2").state)
        c.ev("Spot 2: nudge the mic a few inches now (next sweep in 4${NB}s)")
        val sweep1 = c.row("Sweep 1 of 2")
        assertEquals(StepState.DONE, sweep1.state); assertEquals("sound detected after 1.2${NB}s · timing reference found", sweep1.detail)
        assertTrue(c.lines().none { it.depth == 1 }, "a done sweep is one line: " + c.dump())
        // the nudge counts down from the engine's number
        val nudge = c.lines().first { it.title.startsWith("Pause") && it.state == StepState.RUNNING }
        assertEquals(4, nudge.countdownSec(t))
    }

    @Test fun `the first spot of a raw session plays 1, 1b, 1c with no nudge between them and says 1b and 1c are not part of the spot`() {
        val c = spot(); c.speakerChecked("32$NB%")
        c.ev("Spot 1 (MLP): hold the mic still for the next 3 sweeps (about 40${NB}s)")
        c.ev("Spot 1 (MLP): sweep 1 of 3"); capture(c)
        c.ev("Spot 1 (MLP): sweep 1b - the same again at full level, mic not moved (repeat reference)")
        assertEquals(StepState.DONE, c.row("Sweep 1 of 3").state)
        assertEquals(StepState.RUNNING, c.row("Sweep 1b").state)
        assertTrue(c.row("Sweep 1b").title.contains("used only for the compression check"))
        capture(c)
        c.ev("Spot 1 (MLP): sweep 1c - 6${NB}dB quieter, mic not moved"); capture(c)
        // no nudge ran between the three
        assertTrue(c.lines().filter { it.title.startsWith("Pause") }.all { it.state == StepState.PENDING })
        c.ev("Spot 1 (MLP): nudge the mic a few inches now (next sweep in 4${NB}s)")
        assertEquals(StepState.DONE, c.row("Sweep 1c").state)
        assertEquals(1, c.lines().count { it.title.startsWith("Pause") && it.state == StepState.RUNNING })
        c.ev("Spot 1 (MLP): sweep 2 of 3")
        assertEquals(1, c.lines().count { it.title.startsWith("Pause") && it.state == StepState.DONE })
        assertEquals(StepState.RUNNING, c.row("Sweep 2 of 3").state); assertEquals(StepState.PENDING, c.row("Sweep 3 of 3").state)
    }

    @Test fun `the analysis of a sweep runs in the background next to the following steps and is shown on its sweep`() {
        val c = spot(); c.speakerChecked("32$NB%")
        c.ev("Spot 1 (MLP): sweep 1 of 3"); capture(c)
        c.ev("Spot 1 (MLP): analyzing sweep 1")   // the worker starts at once
        c.ev("Spot 1 (MLP): sweep 1b - the same again at full level, mic not moved (repeat reference)")
        assertEquals(StepState.DONE, c.row("Sweep 1 of 3").state)
        assertEquals("sound detected after 1.2${NB}s · timing reference found", c.row("Sweep 1 of 3").detail)
        assertTrue(c.lines().any { it.depth == 1 && it.title.startsWith("Analyze the sweep") && it.state == StepState.RUNNING })
        c.ev("Spot 1 (MLP): analyzed sweep 1 in 1.0${NB}s")
        assertEquals("sound detected after 1.2${NB}s · timing reference found · analyzed in 1.0${NB}s", c.row("Sweep 1 of 3").detail)
        assertTrue(c.lines().none { it.depth == 1 && it.title.startsWith("Analyze the sweep") }, "a finished analysis folds into its sweep's line")
        // the spot's own analysis row stays pending: no \"analyzing spot\" line was written
        assertEquals(StepState.PENDING, c.row("Analyze the spot").state)
    }

    @Test fun `analyzing spot appears only when the engine says the worker is still busy`() {
        val c = spot(first = false, n = 1, name = "Spot 2")
        c.ev("Spot 2: sweep 1 of 1"); capture(c)
        c.ev("Spot 2: analyzing sweep 1").ev("Spot 2: analyzing spot\u2026")
        assertEquals(StepState.RUNNING, c.row("Analyze the spot").state)
        c.ev("Spot 2: analyzed sweep 1 in 1.1${NB}s")
        assertEquals(StepState.RUNNING, c.row("Analyze the spot").state, "only the end of the spot finishes it")
        c.finish(emptyList(), 1100)
        assertEquals(StepState.DONE, c.row("Analyze the spot").state)
        assertEquals("1.1${NB}s of analysis, all sweeps", c.row("Analyze the spot").detail)
    }

    @Test fun `a failed analysis stays on its sweep and the redo is a new line at the end of the spot, after a nudge`() {
        val c = spot(first = false, n = 3, name = "Spot 2")
        c.ev("Spot 2: sweep 1 of 3"); capture(c); c.ev("Spot 2: analyzing sweep 1")
        c.ev("Spot 2: nudge the mic a few inches now (next sweep in 4${NB}s)")
        c.ev("Spot 2: sweep 2 of 3"); capture(c); c.ev("Spot 2: analyzing sweep 2"); c.ev("Spot 2: analyzing sweep 2 failed (IllegalStateException: no usable impulse response)")
        c.ev("Spot 2: nudge the mic a few inches now (next sweep in 4${NB}s)")
        c.ev("Spot 2: sweep 3 of 3"); capture(c)
        assertEquals(StepState.WARN, c.row("Sweep 2 of 3").state, "the sweep was recorded, its analysis failed")
        val failedLine = c.lines().first { it.depth == 1 && it.title.startsWith("Analyze the sweep") && it.state == StepState.FAILED }
        assertEquals("No usable impulse response", failedLine.detail)
        assertEquals("sound detected after 1.2${NB}s · timing reference found", c.row("Sweep 2 of 3").detail, "the reason is on the analysis line only")
        assertTrue(c.lines().none { it.title.startsWith("Redo") }, "no redo line before the engine says redo")
        c.ev("Spot 2: waiting for Ready before sweep 2 is measured again")
        val wait = c.row("Wait for Ready, then sweep 2 again")
        assertEquals(StepState.RUNNING, wait.state); assertNull(wait.countdownSec(t + 3_600_000))
        c.ev("Spot 2: Ready tapped after 41${NB}s; hold the mic still, sweep 2 is measured again in 2${NB}s")
        assertEquals(StepState.DONE, c.row("Wait for Ready, then sweep 2 again").state)
        assertEquals("Ready tapped after 41${NB}s", c.row("Wait for Ready, then sweep 2 again").detail)
        assertEquals(StepState.RUNNING, c.row("Hold the mic still before sweep 2").state)
        c.ev("Spot 2: redo sweep 2 of 3")
        val titles = c.lines().filter { it.depth == 0 }.map { it.title }
        assertEquals(
            listOf("Check the speaker and volume", "Sweep 1 of 3", "Pause between sweeps", "Sweep 2 of 3", "Pause between sweeps", "Sweep 3 of 3",
                "Wait for Ready, then sweep 2 again", "Hold the mic still before sweep 2", "Redo sweep 2 of 3", "Analyze the spot (response, noise, distortion)", "Result"), titles,
        )
        c.ev("Spot 2: sweep 2 of 3"); capture(c)
        assertEquals(StepState.RUNNING, c.row("Redo sweep 2 of 3").state)
        c.ev("Spot 2: analyzing sweep 2 (redo)").ev("Spot 2: analyzed sweep 2 (redo) in 1.0${NB}s")
        assertEquals(StepState.RUNNING, c.row("Redo sweep 2 of 3").state)
        c.finish(emptyList(), 5000)
        assertEquals(StepState.DONE, c.row("Redo sweep 2 of 3").state)
        assertTrue(c.row("Redo sweep 2 of 3").detail!!.endsWith("analyzed in 1.0${NB}s"))
        // the failed analysis is still on sweep 2, not rewritten
        assertEquals(StepState.WARN, c.row("Sweep 2 of 3").state)
        assertEquals(1, c.lines().count { it.depth == 1 && it.title.startsWith("Analyze the sweep") && it.state == StepState.FAILED })
    }

    @Test fun `a capture the engine discards and does again is a failed line with its reason plus a new line`() {
        val c = spot(first = false, n = 1, name = "Spot 2")
        c.ev("Spot 2: sweep 1 of 1")
        c.ev("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound").ev("Starting the test sound: x", 3000)
        c.ev("Music Assistant reports Living Room playing after 0.8${NB}s").ev("Sound detected 1.2${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)")
        c.ev("Capture done: 9.5${NB}s recorded").ev("Stopping playback and clearing the queue").ev("Queue stopped and cleared")
        c.ev("Discarding this capture: the volume of Living Room changed from 50$NB% to 30$NB%")
        assertEquals(StepState.FAILED, c.row("Sweep 1 of 1").state)
        assertEquals("the volume of Living Room changed from 50$NB% to 30$NB%", c.row("Sweep 1 of 1").detail)
        c.ev("The queue was stopped and cleared; letting the room go quiet for 3${NB}s, then doing the sweep once more")
        c.ev("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound")
        val rows = c.lines().filter { it.depth == 0 && it.title.startsWith("Sweep 1 of 1") }
        assertEquals(2, rows.size, c.dump())
        assertEquals(StepState.FAILED, rows[0].state); assertEquals(StepState.RUNNING, rows[1].state)
        assertEquals("Sweep 1 of 1 (try 2)", rows[1].title)
        // the new try starts from nothing: it has not heard a sound yet (the failed first try keeps what it did)
        assertEquals(StepState.PENDING, c.lines().last { it.depth == 1 && it.title.startsWith("Sound detected") }.state)
    }

    @Test fun `a sound that is never heard fails the step with the engine's words, the rest never ran`() {
        val c = spot(first = false, n = 2, name = "Spot 2")
        c.ev("Spot 2: sweep 1 of 2").ev("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound").ev("Starting the test sound: x", 3000)
        c.ev("Music Assistant reports Living Room playing after 0.8${NB}s")
        c.ev("No sound within 12${NB}s after the play command (room noise -72.0${NB}dBFS, detection threshold -60.0${NB}dBFS)")
        assertEquals(StepState.FAILED, c.sub("Sound detected").state)
        assertTrue(c.sub("Sound detected").detail!!.startsWith("No sound within 12${NB}s after the play command"))
        assertEquals(StepState.FAILED, c.row("Sweep 1 of 2").state)
        assertNull(c.row("Sweep 1 of 2").detail, "the reason is written once, on the failed step")
        c.ev("Stopping playback and clearing the queue").ev("Queue stopped and cleared")   // the engine cleans up in a finally block
        assertEquals(StepState.SKIPPED, c.sub("Record the sweep").state); assertEquals("not run", c.sub("Record the sweep").detail)
        c.failed("NoSignalException: No sound reached the mic")
        assertEquals(StepState.SKIPPED, c.row("Sweep 2 of 2").state); assertEquals("not run", c.row("Sweep 2 of 2").detail)
        assertEquals("Result: Failed", c.row("Result").title); assertEquals(StepState.FAILED, c.row("Result").state)
        assertTrue(c.ended)
        // nothing is added after the end
        c.ev("Spot 2: sweep 2 of 2"); assertEquals(StepState.SKIPPED, c.row("Sweep 2 of 2").state)
    }

    @Test fun `stop in the middle of a sweep marks the running step and leaves the rest not run`() {
        val c = spot(first = false, n = 2, name = "Spot 2")
        c.ev("Spot 2: sweep 1 of 2").ev("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound")
        c.stopped()
        assertEquals(StepState.FAILED, c.sub("Listen to the room").state); assertEquals("stopped by you", c.sub("Listen to the room").detail)
        assertEquals(StepState.SKIPPED, c.sub("Play the sweep").state)
        assertEquals("Result: Stopped", c.row("Result").title)
        assertTrue(c.lines().none { it.state == StepState.RUNNING || it.state == StepState.PENDING })
    }

    @Test fun `stop while waiting between sweeps leaves the finished sweep done and fails only what was running`() {
        val c = spot(first = false, n = 2, name = "Spot 2")
        c.ev("Spot 2: sweep 1 of 2"); capture(c)
        c.stopped()   // the engine never said sweep 1 was over: it is still the open row, but it did finish
        assertEquals(StepState.DONE, c.row("Sweep 1 of 2").state)
        assertEquals(StepState.SKIPPED, c.row("Sweep 2 of 2").state)
    }

    @Test fun `compression result has four states and the first-spot row shows the one the engine reported`() {
        fun run(decision: String): StepChecklist {
            val c = spot(n = 1); c.ev("Spot 1 (MLP): sweep 1 of 1"); c.ev("Spot 1 (MLP): compression check: $decision"); return c
        }
        assertEquals(StepState.DONE, run("No compression found").row("Compression check").state)
        assertEquals("OK: no compression found", run("No compression found").row("Compression check").detail)
        assertEquals(StepState.WARN, run("Compresses; largest shape change 2.1${NB}dB at 45${NB}Hz over 310 points (limit 0.5${NB}dB), repeat sweep differs by up to 0.4${NB}dB").row("Compression check").state)
        assertEquals("Compression found: the speaker compresses at this volume", run("Compresses; largest shape change 2.1${NB}dB").row("Compression check").detail)
        assertEquals(StepState.WARN, run(app.roomeq.android.core.analysis.CompressionResult.NOT_RELIABLE_TEXT).row("Compression check").state)
        assertEquals(StepState.SKIPPED, run(app.roomeq.android.core.analysis.CompressionResult.NO_REPEAT_TEXT).row("Compression check").state)
        assertEquals(StepState.SKIPPED, run(app.roomeq.android.core.analysis.CompressionResult.SKIPPED_TEXT).row("Compression check").state)
    }

    @Test fun `the result is OK or a short list of warnings, and a state never moves back after the spot is finished`() {
        val ok = spot(first = false, n = 1, name = "Spot 2"); ok.speakerChecked("32$NB%"); ok.ev("Spot 2: sweep 1 of 1"); capture(ok); ok.finish(emptyList())
        assertEquals("Result: OK", ok.row("Result").title); assertEquals(StepState.DONE, ok.row("Result").state)
        assertTrue(ok.lines().none { it.state == StepState.PENDING || it.state == StepState.RUNNING })
        val w = spot(first = false, n = 1, name = "Spot 2"); w.ev("Spot 2: sweep 1 of 1"); capture(w)
        w.finish(listOf("The mic clipped (12 samples) in this spot", "Sweep 1 is 6.0${NB}dB lower than the others"))
        assertEquals("Result: 2 warnings", w.row("Result").title); assertEquals(StepState.WARN, w.row("Result").state)
        assertEquals(2, w.lines().count { it.note })
        val before = w.dump(); w.ev("Spot 2: sweep 1 of 1"); w.failed("late"); assertEquals(before, w.dump())
    }

    @Test fun `every number in a line is joined to its unit by a non-breaking space`() {
        val c = spot(first = false, n = 1, name = "Spot 2"); c.speakerChecked("32$NB%")
        c.ev("Spot 2: sweep 1 of 1"); capture(c); c.ev("Spot 2: analyzed sweep 1 in 1.1 s")
        val text = c.lines().joinToString("\n") { it.title + " " + (it.detail ?: "") }
        assertFalse(Regex("""\d (s|ms|dB|dBFS|%|Hz|kHz)\b""").containsMatchIn(text), text)
    }

    // ------------------------------------------------------------------ moving mic

    @Test fun `a moving-mic capture lists the noise, the pink noise with its countdown and the analysis`() {
        val c = StepChecklist(StepPlan("Moving mic 1", MeasureMode.MOVING_MIC, MeasureKind.RAW, movingSeconds = 45.0, prepares = true, title = "Moving mic 1 of 3"))
        c.speakerChecked("32$NB%")
        assertEquals(
            listOf("Check the speaker and volume", "Switch off this app's fit (raw measurements only)", "Pink noise with the mic moving", "Analyze the capture (response, noise)", "Result"),
            c.lines().map { it.title },
        )
        c.ev("Reading the DSP config of Living Room").ev("No fit of this app is switched on for Living Room: nothing to switch off").ev("Settling for 2${NB}s (a DSP change restarts playback)")
        c.ev("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound")
        assertEquals(StepState.DONE, c.row("Switch off this app's fit").state)
        assertEquals(StepState.RUNNING, c.row("Pink noise").state)
        assertEquals(listOf("Listen to the room for 3${NB}s", "Play the pink noise", "Sound detected", "Move the mic slowly around the listening area", "Stop and clear the queue"), c.lines().filter { it.depth == 1 }.map { it.title })
        c.ev("Starting the test sound: pink", 3000).ev("Music Assistant reports Living Room playing after 0.9${NB}s")
        c.ev("Sound detected 1.4${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)")
        assertEquals(StepState.PENDING, c.sub("Move the mic").state)
        c.ev("Moving mic 1: test sound heard - move the mic slowly around the listening area")
        assertEquals(StepState.RUNNING, c.sub("Move the mic").state); assertEquals(45, c.sub("Move the mic").countdownSec(t))
        c.ev("Moving mic 1: 12 of 45 s integrated")
        assertEquals("12 of 45${NB}s integrated", c.sub("Move the mic").detail); assertEquals(33, c.sub("Move the mic").countdownSec(t))
        c.ev("Capture done: 45${NB}s of pink noise integrated").ev("Stopping playback and clearing the queue").ev("Queue stopped and cleared")
        assertEquals(StepState.DONE, c.sub("Move the mic").state); assertEquals(StepState.PENDING, c.row("Analyze the capture").state)
        c.finish(emptyList())
        assertEquals(StepState.DONE, c.row("Analyze the capture").state); assertEquals(StepState.DONE, c.row("Pink noise").state)
        assertEquals("Result: OK", c.row("Result").title)
        assertTrue(c.lines().none { it.depth == 1 }, "folded when done")
        assertEquals("45${NB}s of pink noise", c.row("Pink noise").detail)
    }

    @Test fun `a moving-mic capture that stops early fails the pink-noise step with the engine's reason`() {
        val c = StepChecklist(StepPlan("Moving mic 2", MeasureMode.MOVING_MIC, MeasureKind.RAW))
        c.ev("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound").ev("Starting the test sound: pink", 3000)
        c.ev("Music Assistant reports Living Room playing after 0.9${NB}s").ev("Sound detected 1.4${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)")
        c.ev("Moving mic 2: test sound heard - move the mic slowly around the listening area").ev("Moving mic 2: 10 of 45 s integrated")
        c.failed("NoSignalException: The test sound stopped after 12.0 s")
        assertEquals(StepState.FAILED, c.sub("Move the mic").state); assertTrue(c.sub("Move the mic").detail!!.contains("stopped after 12.0"))
        assertEquals(StepState.SKIPPED, c.row("Analyze the capture").state)
    }

    // ------------------------------------------------------------------ the timing reference

    @Test fun `every sweep, 1b and 1c included, has the timing reference step and its result folds into the sweep's line`() {
        val c = spot()
        c.ev("Spot 1 (MLP): hold the mic still for the next 3 sweeps (about 45${NB}s)")
        for (l in listOf("1", "1b", "1c")) {
            c.ev(when (l) { "1" -> "Spot 1 (MLP): sweep 1 of 3"; "1b" -> "Spot 1 (MLP): sweep 1b - the same again at full level, mic not moved (repeat reference)"; else -> "Spot 1 (MLP): sweep 1c - 6${NB}dB quieter, mic not moved" })
            assertTrue(c.lines().any { it.depth == 1 && it.title == "Timing reference found" }, "sweep $l: " + c.dump())
            capture(c)
            c.ev("Spot 1 (MLP): analyzing sweep $l").ev("Spot 1 (MLP): timing of sweep $l: found at 1203${NB}ms, clock offset +41.7${NB}ppm (corrected)").ev("Spot 1 (MLP): analyzed sweep $l in 1.0${NB}s")
        }
        c.ev("Spot 1 (MLP): nudge the mic a few inches now (next sweep in 4${NB}s)")
        for (l in listOf("Sweep 1 of 3", "Sweep 1b", "Sweep 1c")) {
            val d = c.row(l).detail!!
            assertTrue(d.contains("timing reference found at 1203${NB}ms, clock offset +41.7${NB}ppm (corrected)"), d)
        }
    }

    @Test fun `a reference that is not heard is a warning on its step, and the sweep still records`() {
        val c = spot(first = false, n = 2, name = "Spot 2")
        c.ev("Spot 2: sweep 1 of 2")
        c.ev("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound").ev("Starting the test sound: x", 3000)
            .ev("Music Assistant reports Living Room playing after 0.8${NB}s").ev("Sound detected 1.2${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)")
            .ev("Waiting for the timing reference (5${NB}kHz to 20${NB}kHz chirp)")
            .ev("Timing reference not found within 2${NB}s of the sound: placing the sweep by the sound level instead (less exact; clock offset not measured). Check that the speaker plays 5${NB}kHz to 20${NB}kHz.")
        assertEquals(StepState.WARN, c.sub("Timing reference not found").state)
        assertEquals("sweep placed by the sound level instead (less exact)", c.sub("Timing reference not found").detail)
        assertEquals(StepState.RUNNING, c.sub("Record the sweep").state)
        c.ev("Capture done: 13.0${NB}s recorded").ev("Stopping playback and clearing the queue").ev("Queue stopped and cleared")
        assertEquals(StepState.WARN, c.sub("Timing reference not found").state, "stays a warning when later steps start")
        c.ev("Spot 2: nudge the mic a few inches now (next sweep in 4${NB}s)")
        assertTrue(c.row("Sweep 1 of 2").detail!!.contains("timing reference not found"), c.dump())
    }

    @Test fun `the sheet shows reasons without exception class names, and a found reference before the analysis reports it`() {
        assertEquals("No sound reached the mic", StepChecklist.plain("NoSignalException: No sound reached the mic"))
        assertEquals("No usable impulse response", StepChecklist.plain("IllegalStateException: no usable impulse response"))
        assertEquals("Volume changed: 30 %", StepChecklist.plain("Volume changed: 30 %"))
        val c = spot(first = false, n = 2, name = "Spot 2")
        c.ev("Spot 2: sweep 1 of 2"); capture(c)
        c.ev("Spot 2: analyzing sweep 1").ev("Spot 2: nudge the mic a few inches now (next sweep in 4${NB}s)")
        assertTrue(c.row("Sweep 1 of 2").detail!!.contains("timing reference found"), c.dump())
        c.ev("Spot 2: analyzing sweep 1 failed (IllegalStateException: no usable impulse response)")
        assertTrue(c.dump().contains("No usable impulse response") && !c.dump().contains("IllegalStateException"), c.dump())
        c.failed("NoSignalException: No sound reached the mic within 12 s.")
        assertTrue(!c.dump().contains("NoSignalException"), c.dump())
    }

    // ------------------------------------------------------------------ one place to add a sub-step

    @Test fun `the sub-steps and the messages that move them are two tables, not code in the checklist`() {
        assertEquals(listOf("listen", "play", "detect", "ref", "record", "stop"), SweepSteps.subs.map { it.id })
        assertEquals(listOf("listen", "play", "detect", "move", "stop"), SweepSteps.movingSubs.map { it.id })
        // every rule names a sub-step that exists in its table
        assertTrue(SweepSteps.rules.flatMap { it.acts.toList() }.all { a -> SweepSteps.subs.any { it.id == a.id } })
        assertTrue(SweepSteps.movingRules.flatMap { it.acts.toList() }.all { a -> SweepSteps.movingSubs.any { it.id == a.id } })
    }

    // ------------------------------------------------------------------ part 2: the real engine

    private val pid = "up_test1"
    private val fake = FakeMaServer()
    private lateinit var client: MaClient
    private lateinit var editor: DspEditor
    private lateinit var dsp: DspService
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")

    @BeforeAll fun setUp() {
        fake.players[pid] = FakeMaServer.player(pid, "Living Room")
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        client = MaClient(fake.url, fake.adminToken, fake.httpClient)
        client.connect()
        editor = DspEditor(InMemoryFingerprintStore())
        dsp = DspService(client, editor, InMemorySnapshotStore())
    }

    @AfterAll fun tearDown() { client.close(); fake.stop() }

    /** A fresh simulated room (same seed every time) and an engine whose every progress line also goes to [c], as the app does; [log] keeps the lines. */
    private fun engineFor(c: StepChecklist, log: MutableList<String>, ds: DspService = dsp, ed: DspEditor = editor, onEvent: (String) -> Unit = {}): Pair<MeasurementEngine, FakeRoom> {
        val room = FakeRoom(fake, pid, stimuli, seed = 5)
        val eng = MeasurementEngine(client, ds, ed, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { msg ->
            synchronized(log) { log += msg; c.onProgress(msg, 1_000_000L + log.size * 250L); onEvent(msg) }
        })
        eng.onWaitingForReady = { eng.ready() }
        return eng to room
    }

    /** The popup's plain steps after each message of the real engine: at most one runs, and none has an engine word in it. */
    private fun plainSteps(c: StepChecklist) {
        val p = SpotSteps.of(c)
        assertTrue(p.steps.count { it.state == PlainState.RUNNING } <= 1, p.steps.joinToString("\n"))
        val text = p.steps.joinToString("\n") + "\n" + p.status(0)
        assertFalse(Regex("1b|1c|queue|timing reference|onset|Exception", RegexOption.IGNORE_CASE).containsMatchIn(text), text)
    }

    /** Never ahead of the engine: after each message, what the checklist calls done has had its closing message already. */
    private fun neverAhead(events: List<String>, c: StepChecklist) {
        val seen = synchronized(events) { events.toList() }
        val cleared = seen.count { it == "Queue stopped and cleared" }
        val captured = seen.count { it.startsWith("Capture done:") }
        val lines = c.lines()
        plainSteps(c)
        assertTrue(lines.count { it.depth == 1 && it.title.startsWith("Stop and clear") && it.state == StepState.DONE } <= cleared, c.dump())
        assertTrue(lines.count { it.depth == 1 && it.state == StepState.DONE && (it.title.startsWith("Record the sweep") || it.title.startsWith("Move the mic")) } <= captured, c.dump())
        val analysed = seen.count { it.contains(": analyzed sweep ") }
        assertTrue(lines.count { it.detail?.contains("analyzed in") == true } <= analysed, c.dump())
        assertTrue(lines.count { it.depth == 0 && it.state == StepState.RUNNING && it.title.startsWith("Sweep") } <= 1, "one sweep runs at a time: " + c.dump())
        // a sweep line that has not been opened by its own message is never running or done
        for (k in listOf("1", "2", "3")) {
            val opened = seen.any { it.endsWith(": sweep $k of 3") }
            val l = lines.firstOrNull { it.depth == 0 && it.title.startsWith("Sweep $k of 3") } ?: continue
            if (!opened) assertEquals(StepState.PENDING, l.state, "sweep $k before its message: " + c.dump())
        }
        if (seen.none { it.contains("sweep 1b") }) assertEquals(StepState.PENDING, lines.firstOrNull { it.title.startsWith("Sweep 1b") }?.state ?: StepState.PENDING)
        if (seen.none { it.contains("nudge") }) assertTrue(lines.filter { it.title.startsWith("Pause") }.all { it.state == StepState.PENDING })
    }

    @Test fun `the first raw spot on the real engine plays 1, 1b, 1c, nudges, 2, 3, never ahead of the engine and all done at the end`() {
        val c = StepChecklist(StepPlan("Spot 1 (MLP)", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, firstSpot = true, prepares = true, recordSec = 8.5))
        c.speakerChecked("50$NB%")
        val ev = java.util.Collections.synchronizedList(mutableListOf<String>())
        val (eng, room) = engineFor(c, ev) { neverAhead(ev, c) }
        eng.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        val p = eng.measureSpot(pid, "Spot 1 (MLP)", true, 3, null, 1000, compressionCheck = true)
        c.finish(p.warnings, p.analysisMs.values.sum())
        println(c.dump())
        assertEquals(5, room.plays)
        val plain = SpotSteps.of(c)
        assertEquals(listOf("Check the speaker", "Sweep 1 of 3", "Same sweep again", "Quieter sweep", "Sweep 2 of 3", "Sweep 3 of 3", "Check the result"), plain.steps.map { it.title })
        assertTrue(plain.steps.all { it.state == PlainState.DONE }, plain.steps.joinToString("\n"))
        val top = c.lines().filter { it.depth == 0 }
        assertTrue(top.dropLast(1).all { it.state == StepState.DONE }, c.dump())
        assertEquals(if (p.warnings.isEmpty()) "Result: OK" else "Result: ${p.warnings.size} ${if (p.warnings.size == 1) "warning" else "warnings"}", top.last().title)
        // the order on screen is the order the engine ran
        val order = top.map { it.title.substringBefore(":").substringBefore(" (") }.filter { it.startsWith("Sweep") || it.startsWith("Pause") }
        assertEquals(listOf("Sweep 1 of 3", "Sweep 1b", "Sweep 1c", "Pause between sweeps", "Sweep 2 of 3", "Pause between sweeps", "Sweep 3 of 3"), order)
        for (k in listOf("1", "1b", "1c", "2", "3")) assertTrue(ev.any { it.contains("analyzed sweep $k in ") }, "analysed $k")
        for (k in listOf("Sweep 1 of 3", "Sweep 1b", "Sweep 1c", "Sweep 2 of 3", "Sweep 3 of 3")) assertTrue(c.row(k).detail!!.contains("analyzed in"), c.row(k).toString() + " / " + c.row(k).detail)
        assertEquals(StepState.DONE, c.row("Compression check").state)
        assertEquals("OK: no compression found", c.row("Compression check").detail)
        assertEquals(StepState.DONE, c.row("Switch off this app's fit").state)
        // the simulated speaker has no EQ of this app: the engine said so, and the step says so
        assertEquals("none on the speaker, nothing to switch off", c.row("Switch off this app's fit").detail)
    }

    @Test fun `a later spot on the real engine has just its sweeps, a nudge between them and no compression row`() {
        val c = StepChecklist(StepPlan("Spot 2", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 2))
        val ev = java.util.Collections.synchronizedList(mutableListOf<String>())
        val (eng, _) = engineFor(c, ev) { neverAhead2(ev, c) }
        eng.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        eng.measureSpot(pid, "Spot 2", false, 2, null, 500)
        c.finish(emptyList())
        println(c.dump())
        assertEquals(listOf("Sweep 1 of 2", "Pause between sweeps", "Sweep 2 of 2"), c.lines().filter { it.depth == 0 }.map { it.title }.filter { it.startsWith("Sweep") || it.startsWith("Pause") })
        assertTrue(c.lines().none { it.title.startsWith("Compression") || it.title.contains("1b") })
        assertTrue(c.lines().filter { it.depth == 0 }.drop(1).all { it.state == StepState.DONE }, c.dump())
    }

    private fun neverAhead2(events: List<String>, c: StepChecklist) {
        val seen = synchronized(events) { events.toList() }
        plainSteps(c)
        assertTrue(c.lines().count { it.depth == 1 && it.title.startsWith("Stop and clear") && it.state == StepState.DONE } <= seen.count { it == "Queue stopped and cleared" })
        if (seen.none { it.contains("nudge") }) assertTrue(c.lines().filter { it.title.startsWith("Pause") }.all { it.state == StepState.PENDING })
    }

    @Test fun `a refine spot on the real engine checks the EQ is on and skips the compression check`() {
        val before = fake.dsp[pid]!!
        try {
            // a refine session needs this app's EQ stored on the speaker: write one first, with its own editor and fingerprint store
            val ed = DspEditor(InMemoryFingerprintStore()); val ds = DspService(client, ed, InMemorySnapshotStore())
            ds.applyCorrection(pid, listOf(app.roomeq.android.core.fit.Band(app.roomeq.android.core.fit.BandType.PEAK, 120.0, -3.0, 2.0)).toOurEq())
            val c = StepChecklist(StepPlan("Spot 1", MeasureMode.SWEEP_SPOTS, MeasureKind.REFINE, 2, firstSpot = true, prepares = true))
            val ev = java.util.Collections.synchronizedList(mutableListOf<String>())
            val (eng, room) = engineFor(c, ev, ds, ed)
            eng.prepare(pid, MeasureKind.REFINE, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
            eng.measureSpot(pid, "Spot 1", true, 2, null, 500, compressionCheck = true)
            c.finish(emptyList())
            println(c.dump())
            assertEquals(2, room.plays)
            assertEquals(StepState.DONE, c.row("Check this app's fit").state)
            assertEquals(StepState.SKIPPED, c.row("Compression check").state)
            assertTrue(c.row("Compression check").detail!!.startsWith("Compression check skipped in Refine"))
            assertTrue(c.lines().none { it.title.contains("1b") || it.title.contains("1c") })
        } finally { fake.dsp[pid] = before }
    }

    @Test fun `a capture the real engine discards because the volume changed shows a failed line and a new try`() {
        val c = StepChecklist(StepPlan("Spot 2", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 1))
        val ev = java.util.Collections.synchronizedList(mutableListOf<String>())
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50, powered = true, muted = false, state = "idle")
        val (eng, _) = engineFor(c, ev)
        eng.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        val n = AtomicInteger()
        fake.onReceive = { cmd, _ -> if (cmd == "player_queues/play_media" && n.incrementAndGet() == 1) fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 30, powered = true, muted = false, state = "idle") }
        try { eng.measureSpot(pid, "Spot 2", false, 1, null, 500) } finally { fake.onReceive = { _, _ -> }; fake.players[pid] = FakeMaServer.player(pid, "Living Room") }
        c.finish(emptyList())
        println(c.dump())
        val rows = c.lines().filter { it.depth == 0 && it.title.startsWith("Sweep 1 of 1") }
        assertEquals(2, rows.size, c.dump())
        assertEquals(StepState.FAILED, rows[0].state); assertTrue(rows[0].detail!!.contains("changed"), rows[0].detail)
        assertEquals(StepState.DONE, rows[1].state); assertTrue(rows[1].title.endsWith("(try 2)"))
    }

    @Test fun `a moving-mic capture on the real engine, never ahead and all done at the end`() {
        val c = StepChecklist(StepPlan("Moving mic 1", MeasureMode.MOVING_MIC, MeasureKind.RAW, movingSeconds = 10.0, prepares = true))
        c.speakerChecked("50$NB%")
        val ev = java.util.Collections.synchronizedList(mutableListOf<String>())
        val (eng, _) = engineFor(c, ev) { neverAhead(ev, c) }
        eng.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        // the app turns the engine's seconds-integrated callback into this progress line
        val p = eng.measureMovingMic(pid, "Moving mic 1", false, 10.0, null) { sec -> val m = "Moving mic 1: %.0f of 10 s integrated".format(sec); synchronized(ev) { ev += m; c.onProgress(m, 1_000_000L + ev.size * 250L) } }
        c.finish(p.warnings)
        println(c.dump())
        assertTrue(c.lines().filter { it.depth == 0 }.dropLast(1).all { it.state == StepState.DONE }, c.dump())
        assertTrue(c.row("Pink noise").detail!!.contains("of pink noise"), c.row("Pink noise").detail)
        assertNull(c.lines().firstOrNull { it.state == StepState.FAILED })
    }
}
