package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CompressionCheck
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The spot's sequence with the mic held still, the analysis on a background worker (same results as one at a
 * time, a cancel leaves no worker, a failed analysis is measured again at the end), the log lines and analysis_ms, and the old Living Room
 * exports through the new decision rule.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PipelineTest {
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

    private class Rig(val room: FakeRoom, val engine: MeasurementEngine, val events: MutableList<String>)

    /** A fresh simulated room (same seed: the same captures every time) and engine on the shared fake Music Assistant, prepared RAW. */
    private fun rig(onEvent: (String) -> Unit = {}): Rig {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val room = FakeRoom(fake, pid, stimuli, seed = 5)
        val engine = MeasurementEngine(client, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { events += it; onEvent(it) })
        engine.onWaitingForReady = { engine.ready() }   // a repeat at the end of a spot: tapped at once, as by a user who never left
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        return Rig(room, engine, events)
    }

    private fun waitNoWorkers(e: MeasurementEngine, seconds: Long = 60): Boolean {
        val end = System.nanoTime() + seconds * 1_000_000_000
        while (System.nanoTime() < end) { if (e.liveWorkers() == 0) return true; Thread.sleep(50) }
        return false
    }

    // ------------------------------------------------------------------ A: the sequence

    @Test fun `the first spot runs 1, 1b, 1c back to back, then the nudge, then 2 to n`() {
        val r = rig()
        val p = r.engine.measureSpot(pid, "Spot 1 (MLP)", true, 3, null, 2000, compressionCheck = true)
        val log = r.events.filter { it.startsWith("Spot 1 (MLP):") && "compression check" !in it && "timing of sweep" !in it && "waiting for the analysis" !in it && ("sweep" in it && "analyz" !in it || "nudge" in it || "hold" in it) }
        println(log.joinToString("\n"))
        val order = log.map {
            when {
                "hold the mic still" in it -> "hold"; "sweep 1 of 3" in it -> "1"; "sweep 1b" in it -> "1b"; "sweep 1c" in it -> "1c"
                "nudge" in it -> "nudge"; "sweep 2 of 3" in it -> "2"; "sweep 3 of 3" in it -> "3"; else -> it
            }
        }
        assertEquals(listOf("hold", "1", "1b", "1c", "nudge", "2", "nudge", "3"), order)
        assertTrue(log[0].startsWith("Spot 1 (MLP): hold the mic still for the next 3 sweeps (about ") && log[0].endsWith("\u00A0s)"), log[0])
        assertTrue(r.events.none { "back to the start" in it || "where it started" in it || "put the mic back" in it })
        assertEquals(5, r.room.plays)
        assertEquals(3, p.sweeps.size); assertEquals(listOf(0, 1, 2), p.spot!!.usedIndices)    // 1b and 1c are not averaged
        assertNotNull(p.repeatSweep); assertNotNull(p.quietSweep)
        assertEquals(CompressionStatus.OK, p.compression!!.status)
        // analysis cost recorded per sweep, and logged
        assertEquals(listOf("1", "1b", "1c", "2", "3"), p.analysisMs.keys.toList())
        assertTrue(p.analysisMs.values.all { it > 0 })
        for (k in listOf("1", "1b", "1c", "2", "3")) {
            assertTrue(r.events.any { it.startsWith("Spot 1 (MLP): analyzing sweep $k") }, "analyzing $k")
            assertTrue(r.events.any { Regex("^Spot 1 \\(MLP\\): analyzed sweep $k in [0-9.]+\u00A0s$").matches(it) }, "analysed $k: ${r.events.filter { "analysed" in it }}")
        }
    }

    @Test fun `one sweep per spot still runs 1, 1b and 1c and no nudge`() {
        val r = rig()
        val p = r.engine.measureSpot(pid, "Spot 1", true, 1, null, 2000, compressionCheck = true)
        assertEquals(3, r.room.plays); assertTrue(r.events.none { "nudge" in it })
        assertEquals(1, p.sweeps.size); assertNotNull(p.compression)
    }

    @Test fun `a spot that is not the first plays only its own sweeps and has no compression result`() {
        val r = rig()
        val p = r.engine.measureSpot(pid, "Spot 2", false, 2, null, 1000)
        assertEquals(2, r.room.plays); assertTrue(p.compression == null && p.quietSweep == null && p.repeatSweep == null)
        assertTrue(r.events.none { "hold the mic still" in it })
    }

    // ------------------------------------------------------------------ B: the pipeline

    @Test fun `analysis in the background gives the same results as one sweep at a time`() {
        val seq = rig().let { it.engine.measureSpot(pid, "Spot 1", true, 3, null, 1000, compressionCheck = true, pipeline = false) }
        val pip = rig().let { it.engine.measureSpot(pid, "Spot 1", true, 3, null, 1000, compressionCheck = true, pipeline = true) }
        assertArrayEquals(seq.response.levelDb, pip.response.levelDb, 0.0)
        assertArrayEquals(seq.response.snrDb, pip.response.snrDb, 0.0)
        for (i in 0 until 3) assertArrayEquals(seq.sweeps[i].levelDb, pip.sweeps[i].levelDb, 0.0)
        assertArrayEquals(seq.repeatSweep!!.levelDb, pip.repeatSweep!!.levelDb, 0.0)
        assertArrayEquals(seq.quietSweep!!.levelDb, pip.quietSweep!!.levelDb, 0.0)
        assertArrayEquals(seq.compression!!.diffDb, pip.compression!!.diffDb, 0.0)
        assertArrayEquals(seq.compression!!.repeatDb, pip.compression!!.repeatDb, 0.0)
        assertEquals(seq.compression!!.status, pip.compression!!.status)
        for (i in 0 until 3) {
            assertArrayEquals(seq.distortion!!.fundamentalDb, pip.distortion!!.fundamentalDb, 0.0)
            assertArrayEquals(seq.silences[i].noiseFloorDb, pip.silences[i].noiseFloorDb, 0.0)
        }
        assertEquals(seq.warnings, pip.warnings); assertEquals(seq.spot!!.usedIndices, pip.spot!!.usedIndices)
        println("sequential analysis ms ${seq.analysisMs}; background ${pip.analysisMs}")
    }

    @Test fun `the next sweep starts while the previous one is still being analysed`() {
        val sweep2Started = CountDownLatch(1)
        val r = rig { if (it == "Spot 1: sweep 2 of 3") sweep2Started.countDown() }
        var released = false
        r.engine.beforeAnalysis = { label -> if (label == "1") released = sweep2Started.await(60, TimeUnit.SECONDS) }
        r.engine.measureSpot(pid, "Spot 1", true, 3, null, 1000)
        assertTrue(released, "sweep 2 was not started before the analysis of sweep 1 ended")
        assertTrue(waitNoWorkers(r.engine))
    }

    @Test fun `cancelling in the middle of a spot leaves no worker running and no later analysis line`() {
        lateinit var rg: Rig
        val r = rig { if (it == "Spot 1: sweep 3 of 3") rg.engine.cancel() }
        rg = r
        assertThrows(MeasurementCancelled::class.java) { r.engine.measureSpot(pid, "Spot 1", true, 3, null, 1000, compressionCheck = true) }
        assertTrue(waitNoWorkers(r.engine), "an analysis worker is still alive")
        assertTrue(r.events.none { it.startsWith("Spot 1: analyzing spot") })
        // the queue was stopped and cleared after the capture that was running
        assertTrue(fake.commandsReceived("player_queues/clear").isNotEmpty())
    }

    @Test fun `a Stop for a winding-down operation survives the next operation starting, and does not cancel that one`() {
        var next: Throwable? = null
        val r = rig()
        val bDone = CountDownLatch(1)
        r.engine.beforeAnalysis = { label ->
            if (label == "1") {                                       // in the analysis of the first sweep of spot block A:
                r.engine.cancel()                                     // Stop for A ...
                val b = Thread { try { r.engine.preflight(pid) } catch (e: Throwable) { next = e } finally { bDone.countDown() } }   // ... then operation B starts before A has looked
                b.start(); b.join()
            }
        }
        assertThrows(MeasurementCancelled::class.java) { r.engine.measureSpot(pid, "Spot 1", true, 3, null, 1000) }
        // A stopping interrupts the thread this hook runs on, so the join above may end early: wait for B here
        assertTrue(bDone.await(60, TimeUnit.SECONDS), "operation B did not finish")
        assertNull(next, "the next operation must not be cancelled: $next")
        assertTrue(waitNoWorkers(r.engine))
        // and the next spot block (part of B) runs to the end
        r.engine.beforeAnalysis = {}
        val p = r.engine.measureSpot(pid, "Spot 2", false, 1, null, 1000)
        assertEquals(1, p.sweeps.size)
    }

    @Test fun `a spot stopped after the compression check keeps its result in the event log`() {
        lateinit var rg: Rig
        lateinit var events: List<String>
        val hold = CountDownLatch(1)
        // cancel (from another thread: the progress callback is serialised with the worker) once the analysis of 1c is logged as finished; the analyses of 2 and 3 are still ahead
        val r = rig { if (it == "Spot 1: sweep 2 of 3") Thread {
            val end = System.nanoTime() + 90_000_000_000
            while (System.nanoTime() < end && synchronized(events) { events.none { e -> e.startsWith("Spot 1: analyzed sweep 1c") } }) Thread.sleep(20)   // iterating a synchronizedList needs the lock
            rg.engine.cancel(); hold.countDown()
        }.start() }
        rg = r; events = r.events
        r.engine.beforeAnalysis = { label -> if (label == "2") hold.await(60, TimeUnit.SECONDS) }   // sweep 2's analysis waits, so the spot cannot end before the stop
        assertThrows(MeasurementCancelled::class.java) { r.engine.measureSpot(pid, "Spot 1", true, 3, null, 500, compressionCheck = true) }
        val line = r.events.singleOrNull { "stopped; the compression check had finished" in it }
        assertNotNull(line, "no compression line in the log: ${r.events}")
        assertTrue(line!!.startsWith("Spot 1: stopped; the compression check had finished: No compression found"), line)
        assertTrue(waitNoWorkers(r.engine))
    }

    @Test fun `a spot stopped before the compression check ran logs no compression result`() {
        lateinit var rg: Rig
        val r = rig { if (it.startsWith("Spot 1: sweep 1b")) rg.engine.cancel() }
        rg = r
        assertThrows(MeasurementCancelled::class.java) { r.engine.measureSpot(pid, "Spot 1", true, 3, null, 500, compressionCheck = true) }
        assertTrue(r.events.none { "compression check had finished" in it })
    }

    @Test fun `cancelling while the spot waits for the last analyses stops at once`() {
        lateinit var rg: Rig
        val release = CountDownLatch(1)
        val r = rig { if (it == "Spot 1: analyzing spot\u2026") rg.engine.cancel() }
        rg = r
        r.engine.beforeAnalysis = { label -> if (label == "2") release.await(30, TimeUnit.SECONDS) }   // keeps the worker busy at the end of the spot
        assertThrows(MeasurementCancelled::class.java) { r.engine.measureSpot(pid, "Spot 1", true, 2, null, 500) }
        release.countDown()
        assertTrue(waitNoWorkers(r.engine))
    }

    @Test fun `an analysis that fails is measured again at the end of the spot, once`() {
        val r = rig()
        var failed = 0
        r.engine.beforeAnalysis = { label -> if (label == "2") { failed++; throw IllegalStateException("no usable impulse response") } }
        val p = r.engine.measureSpot(pid, "Spot 1", true, 3, null, 1000, compressionCheck = true)
        assertEquals(1, failed)
        assertEquals(6, r.room.plays, "1, 1b, 1c, 2, 3 and the redo of 2")
        val log = r.events.filter { it.startsWith("Spot 1:") && ("nudge" in it || "Ready" in it || "redo" in it || "sweep 3 of 3" in it || "analyzing sweep 2" in it) }
        println(log.joinToString("\n"))
        val iRedo = r.events.indexOfFirst { it == "Spot 1: redo sweep 2 of 3" }
        assertTrue(iRedo > r.events.indexOfFirst { it == "Spot 1: sweep 3 of 3" }, "the redo comes after the last normal sweep")
        assertTrue(r.events.subList(r.events.indexOfFirst { it == "Spot 1: sweep 3 of 3" }, iRedo).any { "waiting for Ready before sweep 2" in it }, "a wait for the tap before the redo")
        // the popup's steps from these messages: the mic goes back while the app waits, and the result is not checked before the repeat is recorded
        val c = StepChecklist(StepPlan("Spot 1", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, firstSpot = true))
        val iEnd = r.events.indexOfLast { it == "Queue stopped and cleared" }
        assertTrue(iEnd > iRedo, "the repeat was recorded")
        r.events.subList(0, iEnd + 1).forEachIndexed { i, m ->
            c.onProgress(m, 1_000_000L + i * 250L)
            val now = SpotSteps.of(c).current
            if ("waiting for Ready" in m) assertTrue(now!!.pause && now.title == "Sweep 2 again" && now.note == SpotSteps.BACK_FIRST, "$m: $now")
            if (i >= iRedo) assertTrue(now!!.title == "Sweep 2 again" && !now.pause, "$m: $now")
        }
        assertEquals(3, p.sweeps.size)
        assertTrue("2 (redo)" in p.analysisMs && p.analysisMs.keys.containsAll(listOf("1", "1b", "1c", "3")))
        assertEquals(CompressionStatus.OK, p.compression!!.status, "sweeps 1, 1b, 1c were fine, so the check is still judged")
        assertTrue(waitNoWorkers(r.engine))
        // a second failure ends the measurement
        val r2 = rig()
        r2.engine.beforeAnalysis = { label -> if (label.startsWith("2")) throw IllegalStateException("still no usable impulse response") }
        val e = assertThrows(IllegalStateException::class.java) { r2.engine.measureSpot(pid, "Spot 1", true, 2, null, 500) }
        assertTrue(e.message!!.contains("twice"), e.message)
        assertTrue(waitNoWorkers(r2.engine))
    }

    @Test fun `a failed analysis of sweep 1c does not stop the spot, the check is not judged`() {
        val r = rig()
        r.engine.beforeAnalysis = { label -> if (label == "1c") throw IllegalStateException("no usable impulse response") }
        val p = r.engine.measureSpot(pid, "Spot 1", true, 2, null, 500, compressionCheck = true)
        assertEquals(4, r.room.plays, "no redo for 1b/1c")
        assertEquals(CompressionStatus.NOT_JUDGED, p.compression!!.status); assertFalse(p.compression!!.fired)
        assertEquals(2, p.sweeps.size)
    }

    @Test fun `sweep 1 measured again after a failed analysis means the check cannot be judged`() {
        val r = rig()
        r.engine.beforeAnalysis = { label -> if (label == "1") throw IllegalStateException("no usable impulse response") }
        val p = r.engine.measureSpot(pid, "Spot 1", true, 2, null, 500, compressionCheck = true)
        assertEquals(CompressionStatus.NOT_JUDGED, p.compression!!.status)
        assertTrue(p.compression!!.decisionText().contains("compression was not judged"))
    }

    // ------------------------------------------------------------------ A: the old exports

    private fun session(name: String) = Fixtures.session(name)

    @Test fun `the two Living Room exports from v0_2_6 are not flagged by the new rule`() {
        val names = listOf("example-room-1.json" to "RAW", "example-room-2.json" to "REFINE")
        for ((n, kind) in names) {
            val s = session(n) ?: run { println("fixture $n not present: skipped"); continue }
            val p = s.positions.first { it.compression != null }
            val stored = p.compression!!
            // as stored: no repeat sweep in the file, so it is not judged
            assertEquals(CompressionStatus.NOT_JUDGED, stored.status, n); assertFalse(stored.fired)
            // what v0.2.6 compared: its last sweep against the quiet one, +6 dB; the repeat reference the mic nudged between is what the
            // file has (sweeps 2 and 3, a few inches apart): that is no repeat at all, and the rule must not call it compression
            val full = p.sweeps.last(); val moved = p.sweeps[p.sweeps.size - 2]; val quiet = p.quietSweep!!
            val c = CompressionCheck.judge(full, moved, quiet, 20.0, 20_000.0)
            println("$kind export: v0.2.6 said %.2f dB at %.0f Hz; new rule with the nudged sweep as repeat: ${c.status}, repeat up to %.2f dB, largest change %.2f dB at %.0f Hz".format(stored.maxAbsDb, stored.atHz, c.maxRepeatDb, c.maxAbsDb, c.atHz))
            assertFalse(c.fired, "$kind export flagged: ${c.maxAbsDb} dB at ${c.atHz} Hz, repeat ${c.maxRepeatDb}")
            // and read back: the file written by this version round-trips the new fields
            val back = SessionFile.decode(SessionFile.encode(s))
            assertEquals(CompressionStatus.NOT_JUDGED, back.positions.first { it.compression != null }.compression!!.status)
        }
    }

    @Test fun `the decision, repeat curve and analysis times survive the session file and reach the export`() {
        val r = rig()
        val settings = SessionSettings(pid, "Living Room", app.roomeq.android.core.target.BuiltInTargets.FLAT)
        val p = r.engine.measureSpot(pid, "Spot 1 (MLP)", true, 2, null, 500, compressionCheck = true)
        val sess = SavedSession("id1", 1, 2, "0.2.7", 11, pid, "Living Room", "30", MeasureKind.RAW, SessionStatus.ENDED, settings)
        sess.positions += p
        val back = SessionFile.decode(SessionFile.encode(sess))
        val b = back.positions[0]
        assertEquals(p.compression!!.status, b.compression!!.status)
        assertArrayEquals(p.compression!!.repeatDb, b.compression!!.repeatDb, 0.0)
        assertArrayEquals(p.compression!!.diffDb, b.compression!!.diffDb, 0.0)
        assertEquals(p.compression!!.maxRepeatDb, b.compression!!.maxRepeatDb, 0.0)
        assertEquals(p.analysisMs, b.analysisMs)
        assertArrayEquals(p.repeatSweep!!.levelDb, b.repeatSweep!!.levelDb, 0.0)
        // the export (additive fields; the format name is unchanged)
        val ctx = SessionExport.Context("v0.2.7", "host", "fake", null, "fake", stimuli.sweepUrl, stimuli.pinkUrl)
        val o = kotlinx.serialization.json.Json.parseToJsonElement(SessionExport.build(ctx, settings, null, null, listOf(p), null, emptyList())).jsonObject
        val pos = o["positions"]!!.jsonArray[0].jsonObject
        val cc = o["compression_check"]!!.jsonObject   // session level, not per spot
        assertNull(pos["compression_check"])
        assertEquals("ok", cc["decision"]!!.jsonPrimitive.content); assertEquals("No compression found", cc["decision_text"]!!.jsonPrimitive.content)
        assertTrue(cc["repeat_db"]!!.jsonArray.size > 10); assertTrue(cc["diff_db"]!!.jsonArray.size > 10)
        assertEquals(p.analysisMs.keys, pos["analysis_ms"]!!.jsonObject.keys)
        assertTrue(o["format"]!!.jsonPrimitive.content.startsWith("room-eq-session"))
    }
}
