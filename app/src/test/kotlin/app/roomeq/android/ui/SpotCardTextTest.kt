package app.roomeq.android.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepKind
import app.roomeq.android.engine.StepPlan
import app.roomeq.android.engine.StepState
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The spot card says each thing once. The large line is one short line (6 words at most): the engine's hands instruction during a sweep or a
 * pause, a short status ("Setting up the speaker") in every step where the hands have nothing to do. A step's full text (the speaker set-up
 * is a whole sentence) appears once, in its row under Details, never as the large line or the small line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpotCardTextTest {
    private val NB = "\u00A0"

    /** (message, small line) after every message of the last replay. */
    private val smallLines = ArrayList<Pair<String, String>>()

    private class Replay(val m: StepChecklist, val card: SpotCard) {
        var instr: String? = null
        var now = 1_000_000L
    }

    private fun texts(v: View, out: MutableList<String> = ArrayList()): List<String> {
        if (v is TextView && v.visibility == View.VISIBLE && v.text.isNotEmpty()) out += v.text.toString()
        if (v is ViewGroup) for (i in 0 until v.childCount) if (v.getChildAt(i).visibility == View.VISIBLE) texts(v.getChildAt(i), out)
        return out
    }

    private fun words(s: String) = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.size

    /** The checks after every message: the large line is short, the small line is not a copy of it, and no long step text shows outside Details. */
    private fun check(r: Replay, what: String) {
        val a = r.card
        a.update(r.m, r.instr, r.now)
        smallLines += what to a.detailText
        val big = a.instructionText
        // a status (the hands have nothing to do) is 5 words at most; the hands instruction ("Nudge the mic a few inches") is 6 words at most
        val hands = r.m.lines().firstOrNull { it.depth == 0 && it.state == StepState.RUNNING }?.kind.let { it == StepKind.CAPTURE || it == StepKind.NUDGE }
        assertTrue("$what: large line '$big' has ${words(big)} words", words(big) in 1..(if (hands) 6 else 5))
        assertNotEquals("$what: the small line copies the large line", big, a.detailText)
        val longTitles = r.m.lines().filter { it.depth == 0 && words(it.title) > 6 }.map { it.title }
        // Details closed: the long texts are nowhere on the card
        a.setDetailsOpen(false)
        val closed = texts(a.root).joinToString("\n")
        for (t in longTitles) assertFalse("$what: '$t' shows with Details closed:\n$closed", t in closed)
        // Details open: each long text is there once, as its row
        a.setDetailsOpen(true)
        val open = texts(a.root).joinToString("\n")
        for (t in longTitles) assertEquals("$what: '$t' in the open card:\n$open", 1, Regex(Regex.escape(t)).findAll(open).count())
        a.setDetailsOpen(false)
    }

    private fun replay(plan: StepPlan, msgs: List<String>, ending: ((StepChecklist) -> Unit)? = null): List<Pair<String, String>> {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val m = StepChecklist(plan)
        val r = Replay(m, SpotCard(act, Pal(false)) {})
        val ins = MeasureInstruction()
        val seen = ArrayList<Pair<String, String>>()   // (message, large line)
        smallLines.clear()
        m.speakerChecked("32$NB%")
        check(r, "before any message")
        for (msg in msgs) {
            r.now += 700
            m.onProgress(msg, r.now)
            ins.from(msg.replace(NB, " "))?.let { r.instr = it }
            check(r, msg)
            seen += msg to r.card.instructionText
        }
        ending?.let { it(m); r.now += 700; check(r, "ending"); seen += "(end)" to r.card.instructionText }
        return seen
    }

    private fun capture() = listOf(
        "Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound",
        "Starting the test sound: https://ha.example.invalid/local/room-eq/sweep.flac",
        "Music Assistant reports Living Room playing after 0.9${NB}s",
        "Sound detected 1.4${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)",
        "Waiting for the timing reference (5${NB}kHz to 20${NB}kHz chirp)",
        "Timing reference found 1203${NB}ms after the play command (52${NB}dB above the room noise)",
        "Capture done: 13.0${NB}s recorded", "Stopping playback and clearing the queue", "Queue stopped and cleared",
    )

    private val prepare = listOf(
        "Reading the DSP config of Living Room",
        "Switched this app's fit off on Living Room for the raw measurement (other filters kept)",
        "Settling for 2${NB}s (a DSP change restarts playback)",
        "Reading the DSP config after settling",
    )

    private fun firstSpotMsgs(): List<String> {
        val s = "Spot 1 (MLP)"
        val out = ArrayList<String>(prepare)
        out += "$s: hold the mic still for the next 3 sweeps (about 40${NB}s)"
        out += "$s: sweep 1 of 3"; out += capture(); out += "$s: analyzing sweep 1"
        out += "$s: sweep 1b - the same again at full level, mic not moved (repeat reference)"; out += capture()
        out += "$s: analyzed sweep 1 in 1.0${NB}s"; out += "$s: analyzing sweep 1b"
        out += "$s: sweep 1c - 6${NB}dB quieter, mic not moved"; out += capture()
        out += "$s: analyzed sweep 1b in 1.0${NB}s"; out += "$s: analyzing sweep 1c"
        out += "$s: nudge the mic a few inches now (next sweep in 4${NB}s)"
        for (k in 2..3) {
            out += "$s: sweep $k of 3"; out += capture(); out += "$s: analyzing sweep $k"
            if (k < 3) out += "$s: nudge the mic a few inches now (next sweep in 4${NB}s)"
        }
        out += "$s: analyzed sweep 1c in 1.0${NB}s"
        out += "$s: analyzing spot\u2026"
        out += "$s: compression check: No compression found; largest shape change 0.3${NB}dB at 45${NB}Hz over 310 points (limit 0.5${NB}dB), repeat sweep differs by up to 0.2${NB}dB"
        return out
    }

    private fun plan(first: Boolean = true, kind: MeasureKind = MeasureKind.RAW) = StepPlan("Spot 1 (MLP)", MeasureMode.SWEEP_SPOTS, kind, 3, firstSpot = first, prepares = first,
        title = "Spot 1 (main spot)", highPass = HighPass(24, 30.0), otherEq = OtherEqMode.OFF,
        otherEqFilters = listOf("parametric EQ with 5 bands", "convolution (room correction, DRC-living.wav)"))

    @Test fun `the first spot says each thing once from the speaker set-up to the result`() {
        val seen = replay(plan(), firstSpotMsgs()) { it.finish(emptyList(), 5200) }
        val bigs = seen.map { it.second }.toSet()
        assertTrue(bigs.toString(), setOf("Setting up the speaker", "Hold the mic still", "Nudge the mic a few inches", "Analyzing this spot").all { it in bigs })
        // the DSP write: the large line is the short status, never the sentence
        assertEquals("Setting up the speaker", seen.first { it.first.startsWith("Reading the DSP config of") }.second)
        assertEquals("Spot finished", seen.last().second)
    }

    @Test fun `the set-up sentence is one row under Details and nothing else on the card`() {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val m = StepChecklist(plan())
        m.speakerChecked("32$NB%")
        m.onProgress("Reading the DSP config of Living Room", 1000)
        val card = SpotCard(act, Pal(false)) {}
        card.update(m, null, 1000)
        val sentence = m.lines().first { it.kind == StepKind.EQ }.title
        assertTrue(sentence, sentence.startsWith("Switch on the high-pass") && words(sentence) > 15)
        assertEquals("Setting up the speaker", card.instructionText)
        assertEquals("Set up the speaker", card.detailText)
        assertEquals("closed: not on the card", 0, Regex(Regex.escape(sentence)).findAll(texts(card.root).joinToString("\n")).count())
        card.setDetailsOpen(true)
        assertEquals("open: once, as the row", 1, Regex(Regex.escape(sentence)).findAll(texts(card.root).joinToString("\n")).count())
        // the engine's own checklist keeps the whole sentence (export and log)
        assertTrue(m.dump(), sentence in m.dump())
    }

    @Test fun `the refine spot says each thing once too`() {
        val s = "Spot 1 (MLP)"
        val msgs = listOf("Reading the DSP config of Living Room", "This app's fit is on for Living Room", "Settling for 2${NB}s (a DSP change restarts playback)", "Reading the DSP config after settling",
            "$s: sweep 1 of 3") + capture() + listOf("$s: analyzing sweep 1", "$s: nudge the mic a few inches now (next sweep in 4${NB}s)", "$s: sweep 2 of 3") + capture() +
            listOf("$s: analyzing spot\u2026")
        val seen = replay(plan(kind = MeasureKind.REFINE), msgs) { it.finish(listOf("A warning that is long enough to be a sentence of its own, with a number 4.2${NB}dB."), 1000) }
        assertEquals("Setting up the speaker", seen.first().second)
    }

    @Test fun `a later spot and a moving-mic capture say each thing once`() {
        val s = "Spot 2"
        val later = listOf("$s: sweep 1 of 3") + capture() + listOf("$s: analyzing sweep 1", "$s: nudge the mic a few inches now (next sweep in 4${NB}s)", "$s: sweep 2 of 3") + capture() + listOf("$s: analyzing spot\u2026")
        replay(StepPlan(s, MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, title = s), later) { it.finish(emptyList(), 1000) }
        assertEquals("sweep spot: the analysis small line", "Sweeps done, you can move the mic", smallLines.single { it.first == "$s: analyzing spot\u2026" }.second.substringBefore(" \u00B7 "))
        val mv = "Moving mic 1"
        val moving = prepare + listOf("Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound", "Starting the test sound: https://ha.example.invalid/local/room-eq/pink.flac",
            "Music Assistant reports Living Room playing after 0.9${NB}s", "Sound detected 1.4${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)",
            "$mv: test sound heard - move the mic slowly around the listening area", "$mv: 12 of 45 s integrated", "Capture done: 45.0${NB}s of pink noise integrated", "$mv: analyzing spot\u2026")
        val seenMoving = replay(StepPlan(mv, MeasureMode.MOVING_MIC, MeasureKind.RAW, movingSeconds = 45.0, prepares = true, title = mv, highPass = HighPass(24, 30.0), otherEq = OtherEqMode.OFF,
            otherEqFilters = listOf("parametric EQ with 5 bands")), moving) { it.finish(emptyList(), 1000) }
        // a moving-mic spot has no sweeps: its analysis line must not talk about them, and the sweep spots keep theirs
        val analysis = smallLines.single { it.first == "$mv: analyzing spot\u2026" }.second
        assertTrue("moving-mic analysis small line: '$analysis'", analysis.startsWith("Recording done") && !analysis.contains("weep", ignoreCase = true))
        assertTrue("the moving-mic card never mentions sweeps: ${smallLines.map { it.second }.filter { it.contains("weep", true) }}", smallLines.none { it.second.contains("weep", true) })
        assertEquals("the hands line while the mic moves", "Move the mic slowly", seenMoving.single { it.first == "$mv: 12 of 45 s integrated" }.second)
    }

    @Test fun `a failed and a stopped spot keep the large line short`() {
        val s = "Spot 1 (MLP)"
        val upTo = prepare + listOf("$s: hold the mic still for the next 3 sweeps (about 40${NB}s)", "$s: sweep 1 of 3")
        val failed = replay(plan(), upTo) { it.failed("Preparing failed (Music Assistant did not answer)") }
        assertEquals("This spot did not finish", failed.last().second)
        replay(plan(), upTo) { it.stopped() }
        // a failure during the set-up itself
        val setup = replay(plan(), listOf("Reading the DSP config of Living Room", "Preparing failed (Music Assistant did not answer)")) { it.failed("Preparing failed") }
        assertEquals("This spot did not finish", setup.last().second)
    }
}
