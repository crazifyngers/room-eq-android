package app.roomeq.android.engine

import app.roomeq.android.core.analysis.TimingReference
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.math.abs

/**
 * The timing reference through the whole engine: the capture waits for it, every sweep of the first spot (1,
 * 1b, 1c, 2, 3) is placed by it, the clock offset of the simulated mic is measured and corrected, the result matches a capture without
 * drift, a speaker that does not play the reference falls back to the sound level with a warning, and the timing reaches the session
 * file and the export.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TimingReferenceEngineTest {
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

    private fun rig(ppm: Double = 0.0, jitterSec: Double = 0.0, refs: Boolean = true): Rig {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val room = FakeRoom(fake, pid, stimuli, seed = 5, clockPpm = ppm, latencyJitterSec = jitterSec).also { it.refsAudible = refs }
        val engine = MeasurementEngine(client, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { events += it })
        engine.onWaitingForReady = { engine.ready() }   // a failed analysis is repeated only after a tap: no test may hang on it
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        return Rig(room, engine, events)
    }

    @Test fun `the first spot's sweeps 1, 1b, 1c, 2 and 3 are placed by the reference and a +100 ppm clock is measured and corrected`() {
        val r = rig(ppm = 100.0, jitterSec = 0.4)
        val p = r.engine.measureSpot(pid, "Spot 1 (MLP)", true, 3, null, 500, compressionCheck = true, pipeline = false)
        println(p.timing.joinToString("\n") { "${it.sweep}: ${it.text()}" })
        assertEquals(listOf("1", "1b", "1c", "2", "3"), p.timing.map { it.sweep })
        assertTrue(p.timing.all { it.found && it.corrected }, "all placed by the reference and corrected")
        for (t in p.timing) assertTrue(abs(t.ppm!! - 100.0) < 0.5, "sweep ${t.sweep}: ${t.ppm} ppm")
        // "found at" is the reference's arrival after the play command: the simulated latency (0.35 s + jitter) plus the 0.5 s lead of the file
        val lead = stimuli.referenced.ref1Start * 1000.0 / 48_000
        for ((t, lat) in p.timing.zip(r.room.latencies)) assertTrue(abs(t.atMs - (lat / 48.0 + lead * 1.0001)) < 1.0, "sweep ${t.sweep}: ${t.atMs} ms vs ${lat / 48.0 + lead}")
        assertTrue(r.events.any { it.startsWith("Waiting for the timing reference") })
        assertEquals(5, r.events.count { it.startsWith("Timing reference found ") })
        assertTrue(p.warnings.none { "timing reference" in it }, p.warnings.toString())
        // the compression check still runs on 1, 1b, 1c (no compression in this room)
        assertFalse(p.compression!!.fired)

        // the same room without drift: the corrected spot response agrees within 0.1 dB from 2 to 18 kHz
        val q = rig().engine.measureSpot(pid, "Spot 1 (MLP)", true, 3, null, 500, compressionCheck = false, pipeline = false)
        assertTrue(q.timing.all { it.found && !it.corrected && abs(it.ppm!!) < TimingReference.CORRECT_ABOVE_PPM }, q.timing.joinToString { it.text() })
        var worst = 0.0
        val f = p.response.freqHz
        for (i in f.indices) if (f[i] in 2_000.0..18_000.0) worst = maxOf(worst, abs(p.response.levelDb[i] - q.response.levelDb[i]))
        println("spot response, +100 ppm corrected vs no drift, 2-18 kHz: max ${"%.3f".format(worst)} dB")
        assertTrue(worst < 0.1, "$worst dB")
    }

    @Test fun `a -100 ppm clock is measured too`() {
        val r = rig(ppm = -100.0, jitterSec = 0.2)
        val c = r.engine.measureSweep(pid, null)
        val t = c.timing!!
        assertTrue(t.found && t.corrected && abs(t.ppm!! + 100.0) < 0.5, t.text())
        assertTrue(r.events.any { it.startsWith("Timing reference: found at ") }, "a sweep outside a spot logs its timing too")
    }

    @Test fun `a speaker that does not play the reference falls back to the sound level, says so, and still gives a result`() {
        val r = rig(refs = false)
        val p = r.engine.measureSpot(pid, "Spot 2", false, 2, null, 500, pipeline = false)
        assertEquals(listOf("2"), listOf(p.timing.last().sweep))
        assertTrue(p.timing.all { it.method == SweepTiming.LEVEL && it.ppm == null && !it.corrected })
        assertTrue(p.timing.all { it.text().startsWith("not found; sweep placed by the sound level") }, p.timing[0].text())
        assertEquals(2, r.events.count { it.startsWith("Timing reference not found within 8\u00A0s of the play command: placing the sweep by the sound level instead") })
        assertTrue(p.warnings.any { it.startsWith("The timing reference was not heard in sweeps 1, 2: placed by the sound level instead") }, p.warnings.toString())
        // the response is still measured
        val f = p.response.freqHz; val exp = r.room.expectedDb(f)
        var worst = 0.0
        for (i in f.indices) if (f[i] in 200.0..5_000.0) worst = maxOf(worst, abs(p.response.levelDb[i] - exp[i]))
        assertTrue(worst < 1.5, "fallback response off by $worst dB")
    }

    @Test fun `a room noise before the sound starts does not close the search window so the reference is still found`() {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val room = FakeRoom(fake, pid, stimuli, seed = 5, latencySec = 1.4).also { it.transientAtSec = 0.13 }
        val engine = MeasurementEngine(client, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { events += it })
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        val c = engine.measureSweep(pid, null)
        val t = c.timing!!
        println(events.filter { it.startsWith("Sound detected") || it.startsWith("Timing reference") }.joinToString("\n"))
        // the level onset really was tripped by the noise, before the sound
        assertTrue(events.any { it.startsWith("Sound detected 0.1") || it.startsWith("Sound detected 0.2") }, events.toString())
        assertTrue(t.found, t.text())
        val lead = stimuli.referenced.ref1Start * 1000.0 / 48_000
        assertTrue(abs(t.atMs - (1400.0 + lead)) < 2.0, "found at ${t.atMs} ms")
    }

    @Test fun `the timing survives the session file and reaches the export`() {
        val r = rig(ppm = 37.0)
        val p = r.engine.measureSpot(pid, "Spot 1 (MLP)", true, 2, null, 500, pipeline = false)
        val settings = SessionSettings(pid, "Living Room", app.roomeq.android.core.target.BuiltInTargets.FLAT)
        val sess = SavedSession("id1", 1, 2, "0.2.7", 16, pid, "Living Room", "30", MeasureKind.RAW, SessionStatus.ENDED, settings)
        sess.positions += p
        val b = SessionFile.decode(SessionFile.encode(sess)).positions[0]
        assertEquals(p.timing.map { it.sweep }, b.timing.map { it.sweep })
        for ((x, y) in p.timing.zip(b.timing)) {
            assertEquals(x.method, y.method); assertEquals(x.corrected, y.corrected)
            assertEquals(x.ppm!!, y.ppm!!, 0.001); assertEquals(x.atMs, y.atMs, 0.01); assertEquals(x.text(), y.text())
        }
        val ctx = SessionExport.Context("v0.2.7", "host", "fake", null, "fake", stimuli.sweepUrl, stimuli.pinkUrl)
        val o = kotlinx.serialization.json.Json.parseToJsonElement(SessionExport.build(ctx, settings, null, null, listOf(p), null, emptyList())).jsonObject
        val t = o["positions"]!!.jsonArray[0].jsonObject["timing"]!!.jsonArray
        assertEquals(2, t.size)
        val row = t[0].jsonObject
        assertEquals("reference", row["method"]!!.jsonPrimitive.content)
        assertTrue(abs(row["ppm"]!!.jsonPrimitive.content.toDouble() - 37.0) < 0.5)
        assertEquals("true", row["corrected"]!!.jsonPrimitive.content)
        assertTrue(row["text"]!!.jsonPrimitive.content.startsWith("found at "))
        // an older file without timing reads as none
        val old = SessionFile.encode(sess).replace("\"timing\"", "\"timing_x\"")
        assertTrue(SessionFile.decode(old).positions[0].timing.isEmpty())
    }
}
