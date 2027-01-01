package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.target.BuiltInTargets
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/** Through the engine: 3 s pre-roll, distortion per spot, the -6 dB compression check, moving-mic SNR, the v3 session file. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LevelChecksEngineTest {
    private val pid = "up_test1"
    private val fake = FakeMaServer()
    private lateinit var client: MaClient
    private lateinit var room: FakeRoom
    private lateinit var engine: MeasurementEngine
    private val events = mutableListOf<String>()
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
    private val settings = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT, nudgePauseMs = 1000)

    @BeforeAll fun setUp() {
        fake.players[pid] = FakeMaServer.player(pid, "Living Room")
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        client = MaClient(fake.url, fake.adminToken, fake.httpClient)
        client.connect()
        val editor = DspEditor(InMemoryFingerprintStore())
        val dsp = DspService(client, editor, InMemorySnapshotStore())
        room = FakeRoom(fake, pid, stimuli)
        engine = MeasurementEngine(client, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { events += it })
        engine.onWaitingForReady = { engine.ready() }   // a failed analysis is repeated only after a tap: no test may hang on it
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
    }

    @AfterAll fun tearDown() { client.close(); fake.stop() }

    @Test fun `first spot plays 1, 1b, 1c with the mic held still, none of 1b and 1c averaged, a linear speaker passes and a compressing one is caught`() {
        room.compressDb = 0.0
        val before = room.plays; val u0 = room.urls.size
        val p = engine.measureSpot(pid, "Spot 1 (MLP)", true, 2, null, 1000, compressionCheck = true)
        assertEquals(4, room.plays - before)
        // 1 (full), 1b (full), 1c (-6 dB), then sweep 2 (full)
        val played = room.urls.drop(u0).map { if (it.contains(StimulusSpec.SWEEP_M6_FILE)) "m6" else "full" }
        assertEquals(listOf("full", "full", "m6", "full"), played)
        // the 1b and 1c sweeps are not in the averages
        assertEquals(2, p.sweeps.size); assertEquals(listOf(0, 1), p.spot!!.usedIndices)
        val quiet = p.quietSweep!!
        val f = quiet.freqHz; val i1k = f.indices.first { f[it] >= 1000.0 }
        assertEquals(-6.0, quiet.levelDb[i1k] - p.sweeps[0].levelDb[i1k], 0.3)
        assertEquals(0.0, p.repeatSweep!!.levelDb[i1k] - p.sweeps[0].levelDb[i1k], 0.3)
        val c = p.compression!!
        println("linear speaker: ${c.status}: compression %.2f dB at %.0f Hz over %d points, repeat up to %.2f dB".format(c.maxAbsDb, c.atHz, c.compared, c.maxRepeatDb))
        assertFalse(c.fired); assertEquals(CompressionStatus.OK, c.status); assertTrue(c.maxRepeatDb < 1.0)
        // 3 s pre-roll, silences recorded, distortion measured (the fake room is linear: nothing over its limits)
        assertEquals(3.0, p.preRollSec)
        assertEquals(2, p.silences.size); assertTrue(p.silences.all { it.seconds >= 3.0 && it.noiseFloorDb != null })
        assertNotNull(p.distortion)
        val q = SpotQuality.report(p, settings, 20.0 to 20_000.0, "Living Room")
        assertTrue(q.distortionWarnings.isEmpty()); assertNull(q.compressionWarning)
        println("hint: ${q.hint}\nlines: ${q.lines}")
        assertNotNull(q.hint)
        assertTrue(p.warnings.none { "above room noise" in it }, "broadband warning is gone: ${p.warnings}")

        room.compressDb = -1.0
        val p2 = engine.measureSpot(pid, "Spot 1 (MLP)", true, 2, null, 1000, compressionCheck = true)
        room.compressDb = 0.0
        val c2 = p2.compression!!
        println("compressing speaker: ${c2.status} %.2f dB at %.0f Hz".format(c2.maxAbsDb, c2.atHz))
        assertTrue(c2.fired); assertTrue(c2.atHz < 200.0)
        val q2 = SpotQuality.report(p2, settings, 20.0 to 20_000.0, "Living Room")
        assertTrue(q2.compressionWarning!!.startsWith("Living Room compresses at this volume: worst drop"), q2.compressionWarning)
        assertTrue(q2.compressionWarning!!.endsWith("quieter. Turn the volume down and measure again."), q2.compressionWarning)
        assertTrue(q2.hint!!.startsWith("Make the volume about "), q2.hint)
        // later spots: no check, no extra sweeps
        val before3 = room.plays
        val p3 = engine.measureSpot(pid, "Spot 2", false, 1, null, 1000)
        assertEquals(1, room.plays - before3); assertNull(p3.compression); assertNull(p3.quietSweep); assertNull(p3.repeatSweep)
    }

    @Test fun `moving mic gets a per-band SNR from 3 s of silence`() {
        val p = engine.measureMovingMic(pid, "MMM", false, 10.0, null)
        val snr = p.response.snrDb!!
        val f = p.response.freqHz
        val mid = f.indices.filter { f[it] in 200.0..5000.0 }.map { snr[it] }
        println("moving mic SNR 200 Hz-5 kHz: %.1f..%.1f dB".format(mid.min(), mid.max()))
        assertTrue(mid.all { it > 20.0 })
        assertTrue(p.warnings.none { "no per-frequency SNR" in it || "above room noise" in it }, p.warnings.toString())
        assertEquals(3.0, p.preRollSec)
    }

    // ------------------------------------------------------------------ session file

    private val grid = LogGrid.forSampleRate(48000)
    private fun arr(fn: (Int) -> Double) = DoubleArray(grid.size, fn)

    private fun richPosition(): PositionResult {
        val resp = FrequencyResponse(grid, arr { -20.0 + (it % 7) }, arr { 30.0 - (it % 5) })
        val dist = DistortionResult(grid, arr { -20.0 }, (2..5).map { k -> arr { if (it > 400) Double.NaN else -60.0 - k } }, (2..5).map { arr { -110.0 } })
        val comp = CompressionResult(grid, arr { if (it % 3 == 0) Double.NaN else 0.1 }, 0.3, 45.0, 300, 6.0, 0.5, repeatDb = arr { 0.2 }, status = CompressionStatus.OK, maxRepeatDb = 0.2)
        return PositionResult(
            "Spot 1 (MLP)", true, MeasureMode.SWEEP_SPOTS, resp, listOf(resp), null, listOf("w"), -10.0, 0, -70.0, -30.0, 2400,
            distortion = dist, silences = listOf(SilentStretch(5.4, arr { -100.0 }), SilentStretch(0.1, null)),
            quietSweep = FrequencyResponse(grid, arr { -26.0 }, arr { 24.0 }), compression = comp, preRollSec = 3.0,
            repeatSweep = FrequencyResponse(grid, arr { -20.5 }, arr { 30.0 }), analysisMs = linkedMapOf("1" to 2900L, "1b" to 3100L, "1c" to 3000L),
        )
    }

    private fun session(): SavedSession {
        val s = SavedSession("id1", 1, 2, "0.2.5", 7, pid, "Living Room", "30", MeasureKind.RAW, SessionStatus.ENDED, settings.copy(distH2Pct = 4.0))
        s.positions += richPosition()
        s.events += SessionEvent(3, SavedSession.EVENT_COMPRESSION, null, "kept anyway: the shape changed by 0.6 dB at 40 Hz")
        return s
    }

    @Test fun `a v3 session round-trips distortion, silences, the quiet sweep and the compression result`() {
        val text = SessionFile.encode(session())
        assertTrue(text.contains("\"format\":\"room-eq-session-4\""))
        val back = SessionFile.decode(text)
        assertNull(back.olderFormatNote)
        assertEquals(4.0, back.settings.distH2Pct)
        val a = richPosition(); val b = back.positions[0]
        assertArrayEquals(a.distortion!!.fundamentalDb, b.distortion!!.fundamentalDb)
        for (k in 0 until 4) { assertArrayEquals(a.distortion!!.harmonicDb[k], b.distortion!!.harmonicDb[k]); assertArrayEquals(a.distortion!!.noiseDb[k], b.distortion!!.noiseDb[k]) }
        assertEquals(2, b.silences.size); assertEquals(5.4, b.silences[0].seconds); assertArrayEquals(a.silences[0].noiseFloorDb, b.silences[0].noiseFloorDb); assertNull(b.silences[1].noiseFloorDb)
        assertArrayEquals(a.quietSweep!!.levelDb, b.quietSweep!!.levelDb); assertArrayEquals(a.quietSweep!!.snrDb, b.quietSweep!!.snrDb)
        val c = b.compression!!
        assertArrayEquals(a.compression!!.diffDb, c.diffDb); assertEquals(0.3, c.maxAbsDb); assertEquals(45.0, c.atHz); assertEquals(300, c.compared)
        assertEquals(CompressionStatus.OK, c.status); assertArrayEquals(a.compression!!.repeatDb, c.repeatDb); assertEquals(0.2, c.maxRepeatDb)
        assertArrayEquals(a.repeatSweep!!.levelDb, b.repeatSweep!!.levelDb); assertEquals(a.analysisMs, b.analysisMs)
        assertEquals(3.0, b.preRollSec)
        assertEquals(SavedSession.EVENT_COMPRESSION, back.events[0].type)
        // and again: byte-identical
        assertEquals(text, SessionFile.encode(back))
    }

    @Test fun `a v2 session still opens, without distortion or compression and with a note`() {
        val v3 = V3Compat.asV3(SessionFile.encode(session()))
        // what v0.2.3/v0.2.4 wrote: format 2, none of the v0.2.5 keys
        val o = kotlinx.serialization.json.Json.parseToJsonElement(v3) as kotlinx.serialization.json.JsonObject
        fun strip(x: kotlinx.serialization.json.JsonObject, keys: Set<String>) = kotlinx.serialization.json.JsonObject(x.filterKeys { it !in keys })
        val posKeys = setOf("distortion", "quiet_sweep", "compression", "silences", "pre_roll_s")
        val setKeys = setOf("dist_h2_pct", "dist_h3_pct", "dist_h45_pct")
        val v2o = kotlinx.serialization.json.JsonObject(o.mapValues { (k, v) ->
            when (k) {
                "format" -> kotlinx.serialization.json.JsonPrimitive("room-eq-session-2")
                "positions" -> kotlinx.serialization.json.JsonArray((v as kotlinx.serialization.json.JsonArray).map { strip(it as kotlinx.serialization.json.JsonObject, posKeys) })
                "settings" -> strip(v as kotlinx.serialization.json.JsonObject, setKeys)
                else -> v
            }
        })
        val v2 = v2o.toString()
        for (k in listOf("distortion", "quiet_sweep", "compression", "silences", "pre_roll_s", "dist_h2_pct")) assertFalse(v2.contains("\"$k\":"), k)
        val s = SessionFile.decode(v2)
        assertEquals(SessionFile.V2_FORMAT, s.readFormat)
        assertNotNull(s.olderFormatNote); assertTrue(s.olderFormatNote!!.contains("no distortion or compression data"))
        val p = s.positions[0]
        assertNull(p.distortion); assertNull(p.compression); assertNull(p.quietSweep); assertTrue(p.silences.isEmpty()); assertNull(p.preRollSec)
        assertEquals(3.0, s.settings.distH2Pct)
        assertNotNull(SessionFile.summary(v2))
        // saved again on the phone it is format 3 but still marked as older data
        assertNotNull(SessionFile.decode(SessionFile.encode(s)).olderFormatNote)
        // the quality report works on it (SNR only)
        val q = SpotQuality.report(p, s.settings, 20.0 to 20_000.0, "Living Room")
        assertTrue(q.distortionWarnings.isEmpty()); assertNull(q.compressionWarning)
    }

    @Test fun `a v0_2_6 compression object reads as not judged, never fired`() {
        val o = V3Compat.asV3Object(SessionFile.encode(session()))
        fun strip(x: kotlinx.serialization.json.JsonObject, keys: Set<String>) = kotlinx.serialization.json.JsonObject(x.filterKeys { it !in keys })
        val old = kotlinx.serialization.json.JsonObject(o.mapValues { (k, v) ->
            if (k != "positions") v else kotlinx.serialization.json.JsonArray((v as kotlinx.serialization.json.JsonArray).map { pos ->
                val po = pos as kotlinx.serialization.json.JsonObject
                kotlinx.serialization.json.JsonObject(strip(po, setOf("repeat_sweep", "analysis_ms")).mapValues { (pk, pv) ->
                    if (pk == "compression") strip(pv as kotlinx.serialization.json.JsonObject, setOf("status", "repeat", "max_repeat_db", "note")) else pv
                })
            })
        })
        val s = SessionFile.decode(old.toString())
        val c = s.positions[0].compression!!
        assertEquals(CompressionStatus.NOT_JUDGED, c.status); assertFalse(c.fired); assertNull(c.repeatDb)
        assertEquals("No repeat sweep, so compression was not judged", c.decisionText())
        assertNull(s.positions[0].repeatSweep); assertTrue(s.positions[0].analysisMs.isEmpty())
        assertNull(SpotQuality.report(s.positions[0], s.settings, 20.0 to 20_000.0, "Living Room").compressionWarning)
    }

    @Test fun `a result that is not reliable is a warning with the mic-moved sentence, not a compression claim`() {
        val base = richPosition()
        val c = base.compression!!
        val shaky = CompressionResult(c.freqHz, c.diffDb, 1.1, 739.0, 300, 6.0, 0.5, c.repeatDb, CompressionStatus.NOT_RELIABLE, null, 1.6)
        val p = PositionResult(base.name, base.isMlp, base.mode, base.response, base.sweeps, base.spot, base.warnings, base.peakDbfs, base.clippedSamples,
            base.noiseRmsDbfs, base.signalRmsDbfs, base.latencyMs, distortion = base.distortion, compression = shaky, preRollSec = 3.0)
        val q = SpotQuality.report(p, settings, 20.0 to 20_000.0, "Living Room")
        assertNull(q.compressionWarning)
        assertTrue(q.lines.any { it.startsWith("The mic moved or the room changed between sweeps; the compression result is not reliable.") }, q.lines.toString())
        assertTrue(q.summary.any { it == "The mic moved or the room changed between sweeps; the compression result is not reliable (see the compression table)." }, q.summary.toString())
        // skipped and not judged are no warnings
        for (st in listOf(CompressionStatus.SKIPPED, CompressionStatus.NOT_JUDGED)) {
            val n = PositionResult(base.name, base.isMlp, base.mode, base.response, base.sweeps, base.spot, base.warnings, base.peakDbfs, base.clippedSamples,
                base.noiseRmsDbfs, base.signalRmsDbfs, base.latencyMs, distortion = base.distortion, compression = CompressionResult.notRun(st), preRollSec = 3.0)
            assertTrue(SpotQuality.report(n, settings, 20.0 to 20_000.0, "Living Room").lines.none { "compress" in it.lowercase() })
        }
    }
}
