package app.roomeq.android.engine

import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.math.abs

/**
 * Every sweep's capture is checked for lost or late samples (read errors, the blocks' arrival times against the
 * sample count, and the timing references' clock offset against the session's); a capture that lost samples is measured again, and
 * the check is logged and exported per sweep (capture_gaps, samples_expected, samples_got, chirp_ppm). The simulated microphone
 * drops samples, holds blocks back or reports read errors on purpose.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CaptureGapTest {
    // ---------------------------------------------------------------- the arrival-time check alone
    private val fs = 48_000

    /** Blocks of [block] samples; [late] adds a delay (ns) to some arrivals; [lostAt] drops [lost] samples there. */
    private fun health(seconds: Double, block: Int = 4096, late: (Int) -> Long = { 0 }, lostAt: Int = -1, lost: Int = 0, ppm: Double = 0.0): CaptureHealth {
        val nb = (seconds * fs / block).toInt()
        val end = IntArray(nb); val at = LongArray(nb)
        var real = 0L   // samples the mic recorded (delivered or not)
        for (b in 0 until nb) {
            real += block
            if (b == lostAt) real += lost
            end[b] = (b + 1) * block
            at[b] = 5_000_000_000L + (real * 1e9 / fs * (1 + ppm * 1e-6)).toLong() + 300_000 + late(b)
        }
        return CaptureHealth.of(end, at, fs)
    }

    @Test fun `steady blocks, a 400 ppm clock and late blocks that catch up lose nothing`() {
        assertTrue(health(14.0).ok)
        assertTrue(health(14.0, ppm = 400.0).ok)
        assertTrue(health(14.0, ppm = -400.0).ok)
        // the app was busy for 250 ms twice: blocks arrive late and then in a burst (the AudioRecord buffer held them)
        val h = health(14.0, late = { b -> when (b) { in 40..42 -> 250_000_000L - (b - 40) * 85_000_000L; in 100..102 -> 250_000_000L - (b - 100) * 85_000_000L; else -> 0L } })
        assertTrue(h.ok, h.text(fs)); assertTrue(h.maxStallMs > 300, "${h.maxStallMs}")
        assertEquals(h.samplesGot, h.samplesExpected)
    }

    @Test fun `samples lost in the middle are seen, with about how many`() {
        for (lost in listOf(480, 4096, 16_384)) {
            val h = health(14.0, lostAt = 70, lost = lost)
            assertEquals(1, h.gapCount, "$lost lost: ${h.text(fs)}")
            assertTrue(abs(h.gaps[0].second - lost) <= 2, "${h.gaps[0].second} vs $lost")
            assertEquals(h.samplesGot + h.gaps[0].second, h.samplesExpected)
            assertTrue(abs(h.gaps[0].first - 71 * 4096) <= fs, "where: ${h.gaps[0].first}")
        }
        // a loss under STEP_MIN_MS (5 ms) is below what the arrival times can show (the references catch it inside the sweep)
        assertTrue(health(14.0, lostAt = 70, lost = 100).ok)
    }

    // ---------------------------------------------------------------- through the engine
    private val pid = "up_test1"
    private val fake = FakeMaServer()
    private lateinit var client: MaClient
    private lateinit var editor: DspEditor
    private lateinit var dsp: DspService
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "dea0cd3d105d5495", "f6b6c587f6a4366d")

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

    private class Rig(val room: FakeRoom, val engine: MeasurementEngine, val events: MutableList<String>)

    private fun rig(vararg faults: FakeRoom.Fault): Rig {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val room = FakeRoom(fake, pid, stimuli, seed = 5, clockPpm = 12.0)
        room.faults += faults
        val engine = MeasurementEngine(client, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { events += it })
        engine.onWaitingForReady = { engine.ready() }   // a repeat at the end of a spot: tapped at once, as by a user who never left
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        return Rig(room, engine, events)
    }

    @Test fun `a clean spot - every sweep checked, 0 gaps, samples expected = got, chirp ppm exported`() {
        val r = rig()
        val p = r.engine.measureSpot(pid, "Spot 1", true, 3, null, 500, pipeline = false)
        assertEquals(3, r.room.plays)
        assertEquals(listOf("1", "2", "3"), p.timing.map { it.sweep })
        for (t in p.timing) {
            assertEquals(0, t.captureGaps); assertEquals(t.samplesGot, t.samplesExpected); assertTrue(t.samplesGot!! > 48_000 * 8)
            assertNull(t.redoReason); assertTrue(abs(t.ppm!! - 12.0) < 1.0)
        }
        assertEquals(3, r.events.count { it.startsWith("Capture check: no samples lost") })
        val row = SessionFile.timingJson(p.timing)[0].jsonObject
        assertEquals(0, row["capture_gaps"]!!.jsonPrimitive.int)
        assertEquals(p.timing[0].samplesGot, row["samples_got"]!!.jsonPrimitive.long)
        assertEquals(p.timing[0].samplesExpected, row["samples_expected"]!!.jsonPrimitive.long)
        assertTrue(abs(row["chirp_ppm"]!!.jsonPrimitive.content.toDouble() - 12.0) < 1.0)
        assertTrue(r.events.any { it.startsWith("perf: Spot 1: sweep 1 analysis ") && "java priority 5" in it }, r.events.filter { it.startsWith("perf") }.toString())
    }

    @Test fun `samples dropped during a sweep - that capture is thrown away and the sweep measured again, logged and exported`() {
        val r = rig(FakeRoom.Fault(onPlay = 2, atSec = 4.0, dropSamples = 4096))
        val p = r.engine.measureSpot(pid, "Spot 1", true, 3, null, 500, pipeline = false)
        println(r.events.filter { "apture" in it || "Redo" in it || "Discarding" in it }.joinToString("\n"))
        assertEquals(4, r.room.plays, "sweep 2 played twice")
        assertTrue(r.events.any { it == "Discarding this capture: the microphone lost some samples" }, r.events.toString())
        assertTrue(r.events.any { it.startsWith("Redo:") })
        val t2 = p.timing.first { it.sweep == "2" }
        assertEquals(0, t2.captureGaps)
        assertNotNull(t2.redoReason); assertTrue(t2.redoReason!!.contains("4096 samples lost"), t2.redoReason)
        assertEquals(t2.redoReason, SessionFile.timingJson(p.timing)[1].jsonObject["redo_reason"]!!.jsonPrimitive.content)
        assertTrue(p.timing.filter { it.sweep != "2" }.all { it.redoReason == null && it.captureGaps == 0 })
    }

    @Test fun `a capture gap redone shows no sample counts on any line the screen shows, and keeps them in the log and the export`() {
        val gap = Regex("samples (got|lost)|expected|capture gap")
        for (faults in listOf(
            listOf(FakeRoom.Fault(onPlay = 2, atSec = 4.0, dropSamples = 4096)),
            listOf(FakeRoom.Fault(onPlay = 1, atSec = 4.0, dropSamples = 8192), FakeRoom.Fault(onPlay = 2, atSec = 4.0, dropSamples = 8192)),
        )) {
            val r = rig(*faults.toTypedArray())
            val steps = StepChecklist(StepPlan("Spot 1", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 2, firstSpot = true, prepares = false, title = "Spot 1"))
            var t = 0L
            val p = runCatching { r.engine.measureSpot(pid, "Spot 1", true, 2, null, 500, pipeline = false) }
            // the lines the screen shows: every progress line except the "Capture check:" detail line the app keeps in the event log
            val shown = r.events.filter { !it.startsWith("Capture check:") }
            assertTrue(shown.any { it.startsWith("Discarding this capture") || it.startsWith("Redo sweep") }, shown.toString())
            assertTrue(shown.none { gap.containsMatchIn(it) && !it.startsWith("perf:") && !it.contains("two tries in a row") }, shown.filter { gap.containsMatchIn(it) }.toString())
            // the counts stay in the log through the capture-check line
            assertTrue(r.events.any { it.startsWith("Capture check:") && "samples lost" in it && "samples got" in it }, r.events.toString())
            // the step sheet's failed row carries the plain reason, not the numbers
            for (m in r.events) { t += 500; steps.onProgress(m, t) }
            val failed = steps.lines().filter { it.state == StepState.FAILED }
            assertTrue(failed.isNotEmpty(), steps.lines().toString())
            assertTrue(failed.none { gap.containsMatchIn(it.detail ?: "") }, failed.map { it.detail }.toString())
            if (faults.size == 1) assertTrue(failed.any { it.detail == "the microphone lost some samples" }, failed.map { it.detail }.toString())
            p.getOrNull()?.timing?.firstOrNull { it.redoReason != null }?.let { assertTrue(it.redoReason!!.contains("samples lost"), it.redoReason) }
        }
    }

    @Test fun `the plain reason of a capture gap says nothing about counts, for a clock offset too`() {
        assertEquals("the microphone lost some samples", CaptureGapException("1 capture gap: about 1824 samples lost at 3.2 s (402176 samples got, 404000 expected)", null).plainReason)
        assertEquals("the recording's timing did not match the test sound's", CaptureGapException("x", CaptureGapFacts.CLOCK_OFFSET).plainReason)
    }

    @Test fun `blocks held back for 900 ms and then delivered in a burst lose nothing and are not redone`() {
        val r = rig(FakeRoom.Fault(onPlay = 1, atSec = 3.0, holdMs = 900))
        val p = r.engine.measureSpot(pid, "Spot 1", true, 2, null, 500, pipeline = false)
        assertEquals(2, r.room.plays)
        assertTrue(p.timing.all { it.captureGaps == 0 && it.redoReason == null })
        assertTrue(r.events.any { it.startsWith("Capture check: no samples lost") && "longest wait for the mic" in it }, r.events.filter { it.startsWith("Capture check") }.toString())
    }

    @Test fun `a read error from the microphone redoes the sweep`() {
        val r = rig(FakeRoom.Fault(onPlay = 1, atSec = 2.0, readErrors = 1))
        val p = r.engine.measureSpot(pid, "Spot 1", true, 2, null, 500, pipeline = false)
        assertEquals(3, r.room.plays)
        assertTrue(p.timing[0].redoReason!!.contains("1 read error from the microphone"), p.timing[0].redoReason)
    }

    @Test fun `samples dropped on two tries in a row stop the measurement with a plain message`() {
        val r = rig(FakeRoom.Fault(onPlay = 1, atSec = 4.0, dropSamples = 8192), FakeRoom.Fault(onPlay = 2, atSec = 4.0, dropSamples = 8192))
        val e = runCatching { r.engine.measureSpot(pid, "Spot 1", true, 2, null, 500, pipeline = false) }.exceptionOrNull()
        assertTrue(e is CaptureGapException, "$e")
        assertTrue(e!!.message!!.contains("two tries in a row"), e.message)
        // the second try's numbers travel with the error: PlainError builds its sentence from them (without them it says only the generic one)
        val f = (e as CaptureGapException).facts
        assertNotNull(f, "the facts of the second try were dropped")
        assertEquals(1, f!!.gapCount); assertTrue(abs(f.lostSamples - 8192) <= 2, "${f.lostSamples}")
        assertTrue(f.samplesGot!! < f.samplesExpected!!, "${f.samplesGot} of ${f.samplesExpected}")
        assertTrue(r.events.contains("Discarding this capture again: the microphone lost some samples"), r.events.toString())
    }

    @Test fun `measureSweep - a sweep whose timing references say samples were lost is measured again, the redo line in plain words`() {
        // 40 samples lost in the third sweep: too few for the arrival times, the clock offset (about 120 ppm off the first two) catches it
        val r = rig(FakeRoom.Fault(onPlay = 3, atSec = 4.0, dropSamples = 40))
        repeat(3) { r.engine.measureSweep(pid, null) }
        assertEquals(4, r.room.plays, "the third sweep was played twice")
        assertTrue(r.events.contains("Redo sweep: the recording's timing did not match the test sound's"), r.events.toString())
        val shown = r.events.filter { !it.startsWith("Capture check:") }
        assertTrue(shown.none { "measured a clock offset" in it || "probably lost" in it }, shown.filter { "clock offset" in it }.toString())
        // the numbers stay in the log
        assertTrue(r.events.any { it.startsWith("Capture check:") && "away from this session's other sweeps" in it }, r.events.toString())
    }

    @Test fun `a sweep redone for its clock offset in a spot - the failed analysis says it in plain words, the numbers stay in the log and the export`() {
        for (pipeline in listOf(true, false)) {
            val r = rig(FakeRoom.Fault(onPlay = 3, atSec = 4.0, dropSamples = 40))
            val p = r.engine.measureSpot(pid, "Spot 1", true, 3, null, 500, pipeline = pipeline)
            assertEquals(4, r.room.plays, "pipeline $pipeline")
            assertTrue(r.events.contains("Spot 1: analyzing sweep 3 failed (the recording's timing did not match the test sound's)"), "pipeline $pipeline: ${r.events}")
            val shown = r.events.filter { !it.startsWith("Capture check:") }
            assertTrue(shown.none { "measured a clock offset" in it || "probably lost" in it || "CaptureGapException" in it },
                "pipeline $pipeline: " + shown.filter { "clock offset" in it || "CaptureGap" in it })
            assertTrue(r.events.any { it.startsWith("Capture check: Spot 1: sweep 3: the timing references measured a clock offset") }, r.events.toString())
            val t3 = p.timing.first { it.redoReason != null }
            assertTrue(t3.redoReason!!.contains("clock offset"), t3.redoReason)
        }
    }

    @Test fun `a few samples lost between the timing references (too few for the arrival times) are caught by the clock offset`() {
        // 40 samples (0.8 ms) in sweep 3: the arrival-time check cannot see it; the references' spacing shifts by ~120 ppm against the
        // session's other sweeps (+12 ppm), so the analysis refuses it and the sweep is measured again at the end of the spot
        val r = rig(FakeRoom.Fault(onPlay = 3, atSec = 4.0, dropSamples = 40))
        val p = r.engine.measureSpot(pid, "Spot 1", true, 3, null, 500, pipeline = false)
        println(r.events.filter { "clock offset" in it || "redo" in it.lowercase() }.joinToString("\n"))
        assertEquals(4, r.room.plays)
        assertTrue(r.events.any { "away from this session's other sweeps" in it }, r.events.toString())
        val t3 = p.timing.first { it.sweep.startsWith("3") && it.redoReason != null }
        assertTrue(abs(t3.ppm!! - 12.0) < 1.0, "${t3.ppm}")
        assertTrue(t3.redoReason!!.contains("clock offset"), t3.redoReason)
    }

    @Test fun `a complete capture with an implausible clock offset from a changed reflection is not redone - the first arrivals are used`() {
        // A real session: sweep 3 of a spot was thrown away for -165.9 ppm although the capture check said 671744 of 671744 samples and
        // 0 gaps. Here reference 1 arrives mostly as a reflection 65 samples after a weak direct sound (-165 ppm for the cross-correlation
        // and the strongest peaks), reference 2 as a direct sound; nothing is lost. The first arrivals say +12 ppm, like the other sweeps.
        val r = rig(FakeRoom.Fault(onPlay = 3, atSec = 0.0, echoSamples = 65))
        val p = r.engine.measureSpot(pid, "Spot 1", true, 3, null, 500, pipeline = false)
        println(r.events.filter { "clock offset" in it || "unreliable" in it || "Capture check" in it }.joinToString("\n"))
        assertEquals(3, r.room.plays, "no sweep was played again")
        val t3 = p.timing.first { it.sweep == "3" }
        assertNull(t3.redoReason)
        assertEquals(0, t3.captureGaps); assertEquals(t3.samplesGot, t3.samplesExpected)
        assertTrue(abs(t3.ppm!! - 12.0) < 2.0, "ppm ${t3.ppm}")
        assertTrue(t3.timingNote!!.startsWith("timing reference unreliable"), t3.timingNote)
        assertEquals(t3.timingNote, SessionFile.timingJson(p.timing)[2].jsonObject["timing_note"]!!.jsonPrimitive.content)
        assertTrue(r.events.any { "sweep 3: timing reference unreliable" in it }, r.events.toString())
        assertTrue(p.timing.filter { it.sweep != "3" }.all { it.timingNote == null && abs(it.ppm!! - 12.0) < 1.0 })
    }
}
