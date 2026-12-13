package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.VariableSmoothing
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * End-to-end dry run on the host: real MaClient over TLS against the FakeMaServer (no live MA), real DspService/DspEditor,
 * the engine, core analysis and the fitter, with a simulated room. Steps run in order like a real session would.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class DryRunTest {
    private val pid = "up_test1"
    private val fake = FakeMaServer()
    private lateinit var client: MaClient
    private lateinit var dsp: DspService
    private val editor = DspEditor(InMemoryFingerprintStore())
    private lateinit var stimuli: StimulusSet
    private lateinit var room: FakeRoom
    private lateinit var engine: MeasurementEngine
    private val settings = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT, nudgePauseMs = 2000)
    private val events = mutableListOf<String>()
    private lateinit var firstFit: FitOutcome
    private lateinit var appliedConfig: JsonObject

    @BeforeAll
    fun setUp() {
        fake.players[pid] = FakeMaServer.player(pid, "Living Room")
        fake.players["grp1"] = FakeMaServer.player("grp1", "Speaker 1", syncedTo = "other")
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        client = MaClient(fake.url, fake.adminToken, fake.httpClient)
        client.connect()
        dsp = DspService(client, editor, InMemorySnapshotStore())
        stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
        room = FakeRoom(fake, pid, stimuli)
        engine = MeasurementEngine(client, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { events += it })
    }

    @AfterAll
    fun tearDown() { client.close(); fake.stop() }

    private fun saves() = fake.commandsReceived("config/players/dsp/save")
    private fun filters(cfg: JsonObject) = cfg["filters"]!!.jsonArray

    @Test @Order(1)
    fun `grouped player is refused before any write`() {
        val ex = runCatching { engine.prepare("grp1", MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP) }.exceptionOrNull()
        assertNotNull(ex); assertTrue(ex!!.message!!.contains("grouped"))
        assertTrue(saves().isEmpty())
    }

    @Test @Order(2)
    fun `raw prep without our filter writes nothing, level check is silent`() {
        val prep = engine.prepare(pid, MeasureKind.RAW, 500, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        assertFalse(prep.disabledOurs)
        assertTrue(saves().isEmpty(), "no DSP write expected")
        val lv = engine.levelCheck(1.0)
        println("level check: noise %.1f dBFS peak %.1f".format(lv.noiseRmsDbfs, lv.peakDbfs))
        assertEquals(-72.0, lv.noiseRmsDbfs, 1.0)
        assertEquals(0, room.plays)
        assertTrue(fake.commandsReceived("player_queues/play_media").isEmpty())
    }

    @Test @Order(3)
    fun `three spots, fit flat target, summed EQ at or below 0 dB, residual smaller`() {
        val positions = (0 until 3).map { i ->
            room.position = i
            engine.measureSpot(pid, "Spot ${i + 1}", i == 0, settings.sweepsPerSpot, null, settings.nudgePauseMs)
        }
        assertEquals(9, room.plays)
        assertEquals(9, fake.commandsReceived("player_queues/play_media").size)
        assertEquals(9, fake.commandsReceived("player_queues/clear").size, "queue cleared after every sweep")
        val url = fake.commandsReceived("player_queues/play_media")[0]["args"]!!.jsonObject["media"]!!.jsonPrimitive.content
        assertTrue(url.startsWith("https://") && url.contains("?v=c370a5a9cf2c"), url)
        positions.forEach { p -> println("${p.name}: latency ${p.latencyMs} ms, signal %.1f noise %.1f, warnings ${p.warnings}".format(p.signalRmsDbfs, p.noiseRmsDbfs)) }
        positions.forEach { assertTrue(it.spot!!.usable) }

        // measured spot 1 vs what the simulated room should read, 1/6 octave, 40 Hz-16 kHz
        room.position = 0
        val f = positions[0].response.freqHz
        val exp = room.expectedDb(f)
        val m6 = VariableSmoothing.fixedOctave(f, positions[0].response.levelDb, 6.0)
        val e6 = VariableSmoothing.fixedOctave(f, exp, 6.0)
        val worst = f.indices.filter { f[it] in 40.0..16000.0 }.maxOf { abs(m6[it] - e6[it]) }
        println("spot 1 vs simulated truth, 1/6 oct 40 Hz-16 kHz: worst %.2f dB".format(worst))
        assertTrue(worst < 1.0, "worst $worst")

        val combined = SessionMath.combine(positions, settings)
        firstFit = SessionMath.fit(combined, settings, null)
        println("fit: ${firstFit.bands.size} bands, summed max %.4f dB, residual rms %.2f (range %.0f-%.0f Hz)".format(
            firstFit.summedEqMaxDb, firstFit.residualRmsDb, firstFit.fitLowHz, firstFit.fitHighHz))
        firstFit.bands.forEach { println("  $it") }
        println(firstFit.apo)
        assertTrue(firstFit.bands.isNotEmpty())
        assertTrue(firstFit.summedEqMaxDb <= 0.0)
        assertTrue(EqCurve.maxSummedDb(firstFit.bands, 48_000.0) <= 0.0)
        assertTrue(firstFit.bands.any { it.type == BandType.PEAK && it.gain < -3 && it.frequency in 40.0..60.0 }, "cut on the 48 Hz mode")
        val inRange = firstFit.freqHz.indices.filter { firstFit.freqHz[it] in firstFit.fitLowHz..firstFit.fitHighHz }
        fun rms(a: DoubleArray) = sqrt(inRange.sumOf { (a[it] - firstFit.targetDb[it]).let { d -> d * d } } / inRange.size)
        val before = rms(firstFit.smoothedDb); val after = rms(firstFit.predictedDb)
        println("deviation rms in fit range: before %.2f dB, predicted after %.2f dB".format(before, after))
        assertTrue(after < before * 0.6)
        assertFalse(firstFit.calibrated)
    }

    @Test @Order(4)
    fun `apply writes only our filter, keeps Living Room chain, read-back verified, preset saved`() {
        val before = fake.dsp[pid]!!
        val r = dsp.applyCorrection(pid, firstFit.bands.toOurEq())
        appliedConfig = fake.dsp[pid]!!
        val fl = filters(appliedConfig)
        assertEquals(3, fl.size)
        assertEquals(filters(before)[0], fl[0], "the user's PEQ (HP 30 x2, shelves, preamp -3) untouched")
        assertEquals("parametric_eq", fl[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("safety_limiter", fl[2].jsonObject["type"]!!.jsonPrimitive.content, "limiter stays last")
        assertTrue(r.edit.inserted)
        val stored = parametricBands(fl[1].jsonObject)
        assertEquals(firstFit.bands, stored)
        assertTrue(EqCurve.maxSummedDb(stored, 48_000.0) <= 0.0)
        val preset = dsp.savePreset(pid, "Living Room", settings.target.name)!!
        assertEquals("Living Room - req - Flat", preset.name)
        assertEquals(4, filters(preset.config).size)   // the chain plus the app's level-match gain, switched off (v0.4)
        assertEquals(1, fake.presets.size)
    }

    @Test @Order(5)
    fun `refine measures with our EQ on, keeps filter count, improves`() {
        val prep = engine.prepare(pid, MeasureKind.REFINE, 500, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        assertFalse(prep.reenabledOurs)
        val savesBefore = saves().size
        room.position = 0
        val playsBefore = room.plays; val eventsBefore = events.size
        val p = engine.measureSpot(pid, "MLP refine", true, 3, null, 2000, compressionCheck = true)
        // v0.2.7: Refine runs with this app's EQ on, so the compression check is skipped (no extra sweeps, nothing written to Music Assistant)
        assertEquals(3, room.plays - playsBefore)
        assertEquals(app.roomeq.android.core.analysis.CompressionStatus.SKIPPED, p.compression!!.status)
        assertFalse(p.compression!!.fired); assertNull(p.quietSweep); assertNull(p.repeatSweep)
        assertTrue(events.drop(eventsBefore).any { "Compression check skipped in Refine because this app's fit is on; a raw measurement checks it" in it })
        assertTrue(room.dspAtPlay.last().contains("\"enabled\":true"))
        val live = client.getDsp(pid)
        val current = parametricBands(editor.filters(live)[editor.locate(pid, live)!!].jsonObject)
        val c = SessionMath.combine(listOf(p), settings)
        val ref = SessionMath.refine(c, settings, null, current)
        println("refine: ${ref.bands.size} bands (was ${current.size}), summed max %.4f, residual rms %.2f (first fit predicted %.2f)".format(ref.summedEqMaxDb, ref.residualRmsDb, firstFit.residualRmsDb))
        assertEquals(current.size, ref.bands.size, "no new filters by default")
        assertTrue(ref.summedEqMaxDb <= 0.0)
        assertEquals(savesBefore, saves().size, "refine measurement wrote nothing")
        dsp.applyCorrection(pid, ref.bands.toOurEq(), "apply refine")
        assertEquals(3, filters(fake.dsp[pid]!!).size, "replaced in place, not added")
    }

    @Test @Order(6)
    fun `raw prep with our filter switches only ours off, restore puts it back, undo chain`() {
        val live = fake.dsp[pid]!!
        val prep = engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        assertTrue(prep.disabledOurs)
        val during = fake.dsp[pid]!!
        assertEquals(filters(live)[0], filters(during)[0])
        assertEquals(false, filters(during)[1].jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(filters(live)[2], filters(during)[2])
        // a sweep now runs WITHOUT our EQ
        engine.measureSweep(pid, null)
        assertTrue(room.dspAtPlay.last().contains("\"enabled\":false"))
        assertTrue(engine.restoreAfterRaw(pid))
        assertEquals(live.toString().replace("\"preset_id\":null", ""), fake.dsp[pid]!!.toString().replace("\"preset_id\":null", ""))
        // undo refine-apply -> first apply; undo first apply -> the original chain
        dsp.undo(pid); assertEquals(filters(appliedConfig), filters(fake.dsp[pid]!!))
        dsp.undo(pid); assertEquals(filters(FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)), filters(fake.dsp[pid]!!))
    }

    @Test @Order(7)
    fun `moving mic run matches the simulated room`() {
        room.position = 1
        var last = 0.0
        val p = engine.measureMovingMic(pid, "MMM 1", false, 20.0, null) { last = it }
        assertTrue(last >= 20.0)
        val f = p.response.freqHz
        val exp = room.expectedDb(f)
        val m6 = VariableSmoothing.fixedOctave(f, p.response.levelDb, 6.0)
        val e6 = VariableSmoothing.fixedOctave(f, exp, 6.0)
        val worst = f.indices.filter { f[it] in 40.0..16000.0 }.maxOf { abs(m6[it] - e6[it]) }
        println("moving mic vs simulated truth, 1/6 oct 40 Hz-16 kHz: worst %.2f dB; warnings ${p.warnings}".format(worst))
        assertTrue(worst < 1.0, "worst $worst")
        val pinkUrl = fake.commandsReceived("player_queues/play_media").last()["args"]!!.jsonObject["media"]!!.jsonPrimitive.content
        assertTrue(pinkUrl.contains(StimulusSpec.PINK_FILE))
    }

    @Test @Order(8)
    fun `no signal is reported, playback still stopped and cleared`() {
        val silentRoom = FakeRoom(fake, pid, stimuli, gainDb = -200.0)
        val e = MeasurementEngine(client, dsp, editor, silentRoom, stimuli, silentRoom, { RoomPlayer(MaStimulusPlayer(client, it), silentRoom) })
        val clears = fake.commandsReceived("player_queues/clear").size
        val ex = runCatching { e.measureSweep(pid, null) }.exceptionOrNull()
        assertTrue(ex is NoSignalException, "$ex")
        assertEquals(clears + 1, fake.commandsReceived("player_queues/clear").size)
    }

    @Test @Order(9)
    fun `session export is valid JSON with bands and no token`() {
        val ctx = SessionExport.Context("v0.2.0-test", "host", "fake 48000 Hz", null, "fake 2.10.8", stimuli.sweepUrl, stimuli.pinkUrl)
        val txt = SessionExport.build(ctx, settings, null, null, emptyList(), firstFit, events)
        val o = Json.parseToJsonElement(txt).jsonObject
        assertEquals("room-eq-session-1", o["format"]!!.jsonPrimitive.content)
        assertEquals(firstFit.bands.size, (o["result"]!!.jsonObject["bands"] as JsonArray).size)
        assertFalse(txt.contains(fake.adminToken))
        println("export ${txt.length} chars")
    }
}
