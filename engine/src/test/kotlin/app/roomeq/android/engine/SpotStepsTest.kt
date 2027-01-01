package app.roomeq.android.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The popup's steps in plain words, fed with the engine's own lines. StepChecklistTest runs the same rules on the real engine. */
class SpotStepsTest {
    private val NB = "\u00A0"
    private val dot = "\u00B7"
    private var t = 0L

    private fun spot(name: String = "Spot 2", first: Boolean = false, n: Int = 3, prepares: Boolean = false, mode: MeasureMode = MeasureMode.SWEEP_SPOTS) =
        StepChecklist(StepPlan(name, mode, MeasureKind.RAW, n, firstSpot = first, prepares = prepares)).also { it.speakerChecked("32$NB%") }

    private fun StepChecklist.ev(vararg msgs: String): StepChecklist { for (m in msgs) { t += 500; onProgress(m, t) }; return this }
    private fun StepChecklist.view() = SpotSteps.of(this)
    private fun StepChecklist.shown() = view().steps.map { it.toString() }

    private val listen = "Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound"
    private val play = arrayOf(
        "Starting the test sound: https://ha.example.invalid/local/room-eq/sweep.flac",
        "Music Assistant reports Speaker A playing after 0.8${NB}s",
        "Sound detected 1.2${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)",
        "Timing reference found 1203${NB}ms after the play command (52${NB}dB above the room noise)",
    )
    private val stop = arrayOf("Capture done: 9.5${NB}s recorded", "Stopping playback and clearing the queue", "Queue stopped and cleared")
    private val capture = arrayOf(listen, *play, *stop)
    private fun nudge(s: String) = "$s: nudge the mic a few inches now (next sweep in 4${NB}s)"
    private fun waiting(s: String, k: Int) = "$s: waiting for Ready before sweep $k is measured again"
    private fun tapped(s: String, k: Int) = "$s: Ready tapped after 41${NB}s; hold the mic still, sweep $k is measured again in 2${NB}s"
    private val redo = "Redo: the queue was stopped and cleared; letting the room go quiet for 3${NB}s, then doing the sweep once more"

    @Test fun `the first spot lists every step from the start, with the two extra sweeps and why they are there`() {
        val c = spot("Spot 1 (MLP)", first = true, prepares = true)
        val v = c.view()
        assertEquals(listOf("RUNNING Check the speaker", "WAITING Sweep 1 of 3", "WAITING Same sweep again (Checks that the speaker isn't straining)",
            "WAITING Quieter sweep (Checks that the speaker isn't straining)", "WAITING Sweep 2 of 3", "WAITING Sweep 3 of 3", "WAITING Check the result"), c.shown())
        assertEquals(7, v.total); assertEquals(1, v.number); assertEquals("Checking the speaker", v.status(t))
        c.ev("Reading the DSP config of Speaker A", "Spot 1 (MLP): hold the mic still for the next 3 sweeps (about 40${NB}s)", "Spot 1 (MLP): sweep 1 of 3", *capture,
            "Spot 1 (MLP): sweep 1b - the same again at full level, mic not moved (repeat reference)", listen)
        assertEquals("Same sweep again", c.view().current!!.title); assertEquals(SweepPhase.NOISE, c.view().current!!.phase); assertEquals(3, c.view().number)
        c.ev(*play, *stop, "Spot 1 (MLP): sweep 1c - 6${NB}dB quieter, mic not moved", *capture)
        assertEquals("WAITING Sweep 2 of 3 (Move the mic a few inches first)", c.shown()[4])
        c.ev(nudge("Spot 1 (MLP)"))
        assertTrue(c.view().current!!.pause); assertEquals("Sweep 2 of 3", c.view().current!!.title)
    }

    @Test fun `a later spot goes through noise, playing and saving, the pause belongs to the next sweep, and all is done at the end`() {
        val c = spot()
        assertEquals(listOf("DONE Check the speaker", "WAITING Sweep 1 of 3", "WAITING Sweep 2 of 3", "WAITING Sweep 3 of 3", "WAITING Check the result"),
            c.view().steps.map { "${it.state} ${it.title}" })
        c.ev("Spot 2: sweep 1 of 3")
        assertNull(c.view().current!!.phase); assertEquals("Getting ready", c.view().status(t))
        c.ev(listen); assertEquals("Listening to the room $dot 3${NB}s left", c.view().status(t))
        c.ev(*play); assertEquals(SweepPhase.PLAYING, c.view().current!!.phase); assertTrue(c.view().status(t).startsWith("Playing the sweep $dot "), c.view().status(t))
        c.ev(stop[0]); assertEquals(SweepPhase.SAVING, c.view().current!!.phase); assertEquals("Saving the recording", c.view().status(t))
        c.ev(stop[1], stop[2], "Spot 2: analyzing sweep 1", nudge("Spot 2"))
        assertEquals(listOf("DONE Check the speaker", "DONE Sweep 1 of 3", "RUNNING Sweep 2 of 3 (Move the mic a few inches first)", "WAITING Sweep 3 of 3", "WAITING Check the result"), c.shown())
        assertEquals("Next sweep in 4${NB}s", c.view().status(t)); assertEquals("The next sweep starts now", c.view().status(t + 5000))
        // the mic was moved and the sweep waits for the analysis: nothing to move now
        c.ev("Spot 2: waiting for the analysis to catch up (2 sweeps waiting) before the next sweep")
        assertFalse(c.view().current!!.pause); assertEquals("Checking the last sweep first", c.view().status(t))
        c.ev("Spot 2: sweep 2 of 3", *capture, nudge("Spot 2"), "Spot 2: sweep 3 of 3", *capture, "Spot 2: analyzing spot\u2026")
        assertEquals("Check the result", c.view().current!!.title); assertEquals(5, c.view().number); assertEquals("Checking the result", c.view().status(t))
        c.finish(emptyList())
        assertTrue(c.view().steps.all { it.state == PlainState.DONE }, c.shown().joinToString("\n")); assertNull(c.view().current)
    }

    @Test fun `a discarded sweep stays as not used with its reason and its repeat is a new line, shown as soon as it is announced`() {
        val c = spot().ev("Spot 2: sweep 1 of 3", *capture, nudge("Spot 2"), "Spot 2: sweep 2 of 3", listen, *play, "Discarding this capture: the microphone lost some samples", redo)
        val want = { phase: String -> listOf("DONE Check the speaker", "DONE Sweep 1 of 3", "REPEATED Sweep 2 of 3 (The microphone lost some samples. Not used.)", "RUNNING Sweep 2 again$phase",
            "WAITING Sweep 3 of 3 (Move the mic a few inches first)", "WAITING Check the result") }
        assertEquals(want(""), c.shown())
        c.ev(listen)
        assertEquals(want(" [NOISE]"), c.shown())
        assertEquals("Repeating sweep 2 $dot room noise, 3${NB}s", c.view().status(t))
        assertEquals(3 to 5, c.view().number to c.view().total, "a repeat is the same step")
        // and once more: the engine's "(try 3)"
        c.ev("Discarding this capture again: the recording's timing did not match the test sound's", redo, listen)
        assertEquals("REPEATED Sweep 2 again (The recording's timing did not match the test sound's. Not used.)", c.shown()[3])
        assertEquals("RUNNING Sweep 2 again (try 3) [NOISE]", c.shown()[4])
    }

    /** A spot of three sweeps up to the wait for the last analyses, as the engine tells it: it reports a failed analysis only after that. */
    private fun allSwept(s: String = "Spot 2") = spot(s).ev("$s: sweep 1 of 3", *capture, "$s: analyzing sweep 1", nudge(s), "$s: sweep 2 of 3", *capture, "$s: analyzing sweep 2", nudge(s),
        "$s: sweep 3 of 3", *capture, "$s: analyzing sweep 3", "$s: analyzing spot\u2026")

    @Test fun `a sweep whose analysis failed is repeated at the end of the spot, and the app waits for Ready before anything records`() {
        val c = allSwept()
        assertEquals("Check the result", c.view().current!!.title)
        fun want(repeat: String) = listOf("DONE Check the speaker", "REPEATED Sweep 1 of 3 (The recording could not be used.)", "DONE Sweep 2 of 3", "DONE Sweep 3 of 3", repeat, "WAITING Check the result")
        val back = "RUNNING Sweep 1 again (Move the mic back to this spot first)"
        c.ev("Spot 2: analyzing sweep 1 failed (IllegalStateException: no usable impulse response)")
        assertEquals(want(back), c.shown()); assertTrue(c.view().current!!.pause); assertEquals("Repeating sweep 1", c.view().status(t))
        assertFalse(c.view().waitingForReady)
        c.ev(waiting("Spot 2", 1))
        assertEquals(want(back), c.shown()); assertTrue(c.view().current!!.pause); assertTrue(c.view().waitingForReady)
        // no countdown, however long it takes
        for (later in listOf(t, t + 3_600_000)) assertEquals("Tap Ready when the mic is back", c.view().status(later))
        c.ev(tapped("Spot 2", 1))
        assertEquals(want("RUNNING Sweep 1 again"), c.shown()); assertFalse(c.view().current!!.pause); assertFalse(c.view().waitingForReady)
        assertEquals("Repeating sweep 1 in 2${NB}s", c.view().status(t))
        for (m in listOf("Spot 2: redo sweep 1 of 3", "Spot 2: sweep 1 of 3")) {
            c.ev(m); assertEquals(want("RUNNING Sweep 1 again"), c.shown(), m); assertFalse(c.view().current!!.pause, m); assertEquals("Repeating sweep 1", c.view().status(t), m)
        }
        c.ev(listen); assertEquals(want("RUNNING Sweep 1 again [NOISE]"), c.shown())
        assertEquals(2 to 5, c.view().number to c.view().total, "a repeat is the same step")
        c.ev(*play, *stop, "Spot 2: analyzing sweep 1 (redo)"); assertEquals(want("RUNNING Sweep 1 again [SAVING]"), c.shown())
        c.finish(emptyList())
        assertEquals(listOf(PlainState.DONE, PlainState.REPEATED, PlainState.DONE, PlainState.DONE, PlainState.DONE, PlainState.DONE), c.view().steps.map { it.state })
    }

    @Test fun `two sweeps whose analysis failed are repeated one after the other`() {
        val c = allSwept().ev("Spot 2: analyzing sweep 1 failed (IllegalStateException: no usable impulse response)", waiting("Spot 2", 1), tapped("Spot 2", 1), "Spot 2: redo sweep 1 of 3", "Spot 2: sweep 1 of 3", *capture, "Spot 2: analyzing sweep 1 (redo)",
            "Spot 2: analyzing sweep 3 failed (IllegalStateException: no usable impulse response)", waiting("Spot 2", 3))
        assertEquals(listOf("DONE Sweep 1 again", "RUNNING Sweep 3 again (Move the mic back to this spot first)", "WAITING Check the result"), c.shown().takeLast(3))
        assertTrue(c.view().waitingForReady, "the second repeat waits again")
        c.ev(tapped("Spot 2", 3), "Spot 2: redo sweep 3 of 3")
        assertFalse(c.view().waitingForReady)
        assertEquals(listOf("DONE Sweep 1 again", "RUNNING Sweep 3 again", "WAITING Check the result"), c.shown().takeLast(3))
    }

    private val dropped = "Connection to Music Assistant failed during the sweep: socket closed"
    private val reconnecting = "Reconnecting, then stopping and clearing the queue of player_1"

    @Test fun `a dropped connection shows the repeat at once, while the app reconnects`() {
        val c = spot().ev("Spot 2: sweep 1 of 3", *capture, nudge("Spot 2"), "Spot 2: sweep 2 of 3", listen, play[0])
        fun want(phase: String) = listOf("DONE Check the speaker", "DONE Sweep 1 of 3", "REPEATED Sweep 2 of 3 (The connection to Music Assistant broke. Not used.)", "RUNNING Sweep 2 again$phase",
            "WAITING Sweep 3 of 3 (Move the mic a few inches first)", "WAITING Check the result")
        for (m in listOf(dropped, reconnecting, "Queue stopped and cleared; letting the room go quiet for 3${NB}s, then doing the sweep once more")) {
            c.ev(m); assertEquals(want(""), c.shown(), m); assertEquals("Repeating sweep 2", c.view().status(t), m)
        }
        c.ev(listen); assertEquals(want(" [NOISE]"), c.shown())
    }

    @Test fun `a connection that does not come back fails the sweep it broke`() {
        val c = spot().ev("Spot 2: sweep 1 of 3", *capture, nudge("Spot 2"), "Spot 2: sweep 2 of 3", listen, play[0], dropped, reconnecting)
        c.failed("Music Assistant does not answer")
        assertEquals(listOf("DONE Check the speaker", "DONE Sweep 1 of 3", "FAILED Sweep 2 of 3 (Stopped here)", "NOT_RUN Sweep 3 of 3 (Not run)", "NOT_RUN Check the result (Not run)"), c.shown())
        assertEquals("Music Assistant does not answer", c.view().status(t))
    }

    @Test fun `an extra sweep that could not be used is not repeated`() {
        val c = spot("Spot 1 (MLP)", first = true).ev("Spot 1 (MLP): sweep 1 of 3", *capture, "Spot 1 (MLP): sweep 1b - the same again at full level, mic not moved (repeat reference)", *capture,
            "Spot 1 (MLP): analyzing sweep 1b", "Spot 1 (MLP): sweep 1c - 6${NB}dB quieter, mic not moved", "Spot 1 (MLP): analyzing sweep 1b failed (the microphone lost some samples)")
        assertEquals("NOT_USED Same sweep again (The microphone lost some samples. Not used.)", c.shown()[2])
        assertEquals(7, c.shown().size)
    }

    @Test fun `a reason this app does not know stays readable, a missing one is said plainly`() {
        assertEquals("Something new happened. Not used.", SpotSteps.notUsed("BrandNewException: something new happened. Second sentence with 4711 numbers."))
        assertEquals("The volume changed. Not used.", SpotSteps.notUsed("the volume changed (during the capture)"))
        assertEquals("This try went wrong. Not used.", SpotSteps.notUsed(null)); assertEquals("This try went wrong. Not used.", SpotSteps.notUsed("null"))
        assertEquals("The connection to Music Assistant broke. Not used.", SpotSteps.notUsed("the connection to Music Assistant failed: SocketException: reset"))
        val long = SpotSteps.notUsed("a reason " + "that goes on ".repeat(20))
        assertTrue(long.length < 110 && long.endsWith("\u2026 Not used."), long)
    }

    @Test fun `why a sweep could not be analyzed is said in plain words, the technical text stays out`() {
        for (raw in listOf("IllegalStateException: no usable impulse response", "ArrayIndexOutOfBoundsException: Index 4 out of bounds", "OutOfMemoryError"))
            assertEquals("The recording could not be used.", SpotSteps.notAnalyzed(raw), raw)
        assertEquals("The recording was too short. Not used.", SpotSteps.notAnalyzed("IllegalArgumentException: recording too short: 4096 samples"))
        assertEquals("Too little room noise was recorded first. Not used.", SpotSteps.notAnalyzed("IllegalArgumentException: pre-roll shorter than 0.5 s"))
        assertEquals("The microphone lost some samples. Not used.", SpotSteps.notAnalyzed("the microphone lost some samples"))
    }

    @Test fun `a failed spot shows where it stopped and why, the rest is not run`() {
        val c = spot().ev("Spot 2: sweep 1 of 3", *capture, nudge("Spot 2"), "Spot 2: sweep 2 of 3", listen, play[0])
        c.failed("NoSignalException: No sound reached the mic")
        assertEquals(listOf("DONE Check the speaker", "DONE Sweep 1 of 3", "FAILED Sweep 2 of 3 (Stopped here)", "NOT_RUN Sweep 3 of 3 (Not run)", "NOT_RUN Check the result (Not run)"), c.shown())
        assertEquals("No sound reached the mic", c.view().status(t)); assertEquals("Sweep 2 of 3", c.view().current!!.title)
        // in the pause, and while the speaker is set up
        val p = spot().ev("Spot 2: sweep 1 of 3", *capture, nudge("Spot 2")); p.failed("Lost the speaker")
        assertEquals(1, p.view().steps.count { it.state == PlainState.FAILED }); assertEquals("Sweep 2 of 3", p.view().current!!.title)
        // in the pause while the sweep before it is still being analyzed: that sweep is not what stopped
        val q = spot().ev("Spot 2: sweep 1 of 3", *capture, "Spot 2: analyzing sweep 1", nudge("Spot 2")); q.failed("Lost the speaker")
        assertEquals(listOf("DONE Check the speaker", "DONE Sweep 1 of 3", "FAILED Sweep 2 of 3 (Stopped here)", "NOT_RUN Sweep 3 of 3 (Not run)", "NOT_RUN Check the result (Not run)"), q.shown())
        val s = spot("Spot 1 (MLP)", first = true, prepares = true).ev("Reading the DSP config of Speaker A"); s.failed("No answer")
        assertEquals("FAILED Check the speaker (Stopped here)", s.shown()[0]); assertTrue(s.view().steps.drop(1).all { it.state == PlainState.NOT_RUN })
    }

    @Test fun `a moving mic has one recording step`() {
        val c = spot("Moving mic 1", mode = MeasureMode.MOVING_MIC)
        assertEquals(listOf("DONE Check the speaker", "WAITING Record while the mic moves", "WAITING Check the result"), c.shown())
        c.ev(listen, play[0], play[1], play[2], "Moving mic 1: test sound heard - move the mic slowly around the listening area", "Moving mic 1: 12 of 45 s integrated")
        assertEquals("RUNNING Record while the mic moves [PLAYING]", c.shown()[1]); assertEquals("Playing the test sound $dot 33${NB}s left", c.view().status(t))
        c.ev("Discarding this capture: the volume changed", redo.replace("the sweep", "the moving-mic capture"), listen)
        assertEquals("REPEATED Record while the mic moves (The volume changed. Not used.)", c.shown()[1]); assertEquals("RUNNING Record again [NOISE]", c.shown()[2])
    }

    @Test fun `one side of a pair follows its own messages, the moving mic's without the side too`() {
        val c = spot("Spot 2 $dot Left").ev("Spot 2: left side first, then the right (the other side is silent)", "Spot 2 $dot Left: sweep 1 of 3", listen)
        assertEquals("RUNNING Sweep 1 of 3 [NOISE]", c.shown()[1])
        val m = spot("Moving mic 2 $dot Right", mode = MeasureMode.MOVING_MIC).ev(listen, play[0], play[1], play[2], "Moving mic 2: test sound heard - move the mic slowly around the listening area")
        assertEquals("Playing the test sound $dot 45${NB}s left", m.view().status(t))
    }
}
