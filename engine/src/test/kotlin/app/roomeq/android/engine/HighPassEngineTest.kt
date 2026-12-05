package app.roomeq.android.engine

import app.roomeq.android.engine.QueueFixtures.PID
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.EqBand
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.OurEq
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * v0.2.8: the protective high-pass in the measurement engine: ON from the first sweep (RAW included), written with the 10-band EQ's
 * switch-off in ONE write, a DSP that is off asks first, every capture checks it is still there, the stream check wants it in Music
 * Assistant's plan, every spot records it, and undo puts the whole previous chain back.
 */
class HighPassEngineTest {
    private val pid = PID
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private lateinit var engine: MeasurementEngine
    private lateinit var dsp: DspService
    private lateinit var editor: DspEditor
    private var log = EventLog()
    private val hp = HighPass(24, 40.0)
    private val eq = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")))

    @BeforeEach fun up() {
        log = EventLog()
        fake = FakeMaServer()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 32, powered = true)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        fake.queueProvider = { QueueFixtures.queue(dsp = fake.dsp[pid]) }
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000, onEvent = { log.add(it) })
        val room = FakeRoom(fake, pid, stimuli)
        editor = DspEditor(InMemoryFingerprintStore())
        dsp = DspService(conn, editor, InMemorySnapshotStore(), onEvent = { log.add(it) })
        engine = MeasurementEngine(conn, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(conn, it), room) }, { log.add(it) })
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun saves() = fake.commandsReceived("config/players/dsp/save").size
    private fun filters() = fake.dsp.getValue(pid)["filters"]!!.jsonArray.map { it.jsonObject }
    private fun types() = filters().map { it["type"]!!.jsonPrimitive.content }
    private fun hpJson() = filters().first { it["type"]!!.jsonPrimitive.content == "high_low_pass" }

    @Test fun rawPrepTurnsTheHighPassOnAndOursOffInOneWrite() {
        dsp.applyCorrection(pid, eq)
        val before = saves()
        val r = engine.prepare(pid, MeasureKind.RAW, 0, highPass = hp, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        assertEquals(before + 1, saves(), "one write")
        assertTrue(r.disabledOurs)
        assertEquals(hp.toFilterJson().toString(), hpJson().toString())
        assertEquals(hp, engine.sessionHighPass)
        val ours = filters().first { it["type"]!!.jsonPrimitive.content == "parametric_eq" && DspEditor.hashOf(it) == DspEditor.hashOf(eq.toFilterJson()) }
        assertEquals(false, ours["enabled"]!!.jsonPrimitive.booleanOrNull)
        // RAW prep leaves the high-pass enabled and byte-identical when it is prepared again
        val hpBefore = hpJson().toString()
        engine.prepare(pid, MeasureKind.RAW, 0, highPass = hp, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        assertEquals(before + 1, saves(), "nothing to write the second time")
        assertEquals(hpBefore, hpJson().toString())
    }

    @Test fun restoreAfterRawPutsTheWholePreviousChainBack() {
        dsp.applyCorrection(pid, eq)
        val before = fake.dsp.getValue(pid).toString()
        engine.prepare(pid, MeasureKind.RAW, 0, highPass = hp, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        assertTrue(engine.restoreAfterRaw(pid))
        assertEquals(before, fake.dsp.getValue(pid).toString())
        assertNull(editor.ourHighPass(pid, fake.dsp.getValue(pid)))
    }

    @Test fun refinePrepKeepsBothFiltersOnAndChangesNeitherWhenTheyAreAlreadyRight() {
        dsp.setup(pid, hp, false, "hp"); dsp.applyCorrection(pid, eq)
        val before = fake.dsp.getValue(pid).toString()
        val n = saves()
        val r = engine.prepare(pid, MeasureKind.REFINE, 0, highPass = hp, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        assertFalse(r.reenabledOurs)
        assertEquals(n, saves())
        assertEquals(before, fake.dsp.getValue(pid).toString())
        assertEquals(hp, engine.sessionHighPass)
    }

    @Test fun aDspThatIsOffAsksBeforeAnythingIsWrittenAndUndoRestoresTheFlag() {
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP).let { JsonObject(it.toMutableMap().apply { put("enabled", JsonPrimitive(false)) }) }
        val off = fake.dsp.getValue(pid).toString()
        val e = assertThrows(HighPassChainNeedsConfirmException::class.java) { engine.prepare(pid, MeasureKind.RAW, 0, highPass = hp, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP) }
        assertEquals(0, saves(), "nothing written")
        assertEquals(off, fake.dsp.getValue(pid).toString())
        assertTrue(e.plan.chain.any { it.contains("high-pass 24 dB/oct Butterworth at 40") }, e.plan.chain.toString())
        assertEquals(listOf("parametric EQ with 4 bands", "safety limiter"), e.plan.others)
        assertTrue(e.message!!.contains("Nothing was written"))
        // confirmed: written; undo puts the enabled flag and the chain back exactly
        engine.prepare(pid, MeasureKind.RAW, 0, highPass = hp, chainConfirmed = true, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        assertEquals(true, fake.dsp.getValue(pid)["enabled"]!!.jsonPrimitive.booleanOrNull)
        assertTrue(engine.restoreAfterRaw(pid))
        assertEquals(off, fake.dsp.getValue(pid).toString())
    }

    @Test fun noHighPassMeansTheOldBehaviourAndRemovesNoneOfOtherPeoplesFilters() {
        dsp.applyCorrection(pid, eq)
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        assertEquals(0, types().count { it == "high_low_pass" })
        assertNull(engine.sessionHighPass)
    }

    @Test fun everySpotRecordsTheHighPassAndTheStreamCheckSeesItInMusicAssistantsPlan() {
        engine.prepare(pid, MeasureKind.RAW, 0, highPass = hp, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        engine.confirmSession(engine.preflight(pid))
        val p = engine.measureSpot(pid, "Spot 1", true, 1, null, 0, compressionCheck = false)
        assertEquals(hp, p.highPass)
        val sc = engine.streamCheck!!
        assertEquals(StreamVerdict.OK, sc.verdict, sc.line())
        assertTrue(sc.parts.any { it.startsWith("DSP enabled with") })
        // the position goes into the session file with it, and an older file (no key) loads without one
        val s = SavedSession("20261204-1-$pid-0001", 1L, 1L, "v0.2.8-test", 9, pid, "Living Room", "32%", MeasureKind.RAW, SessionStatus.IN_PROGRESS,
            SessionSettings(pid, "Living Room", app.roomeq.android.core.target.BuiltInTargets.FLAT, highPass = hp, highPassRateHz = engine.streamRateHz),
            dspDuring = fake.dsp.getValue(pid), ourIndexDuring = null).also { it.positions += p }
        val text = SessionFile.encode(s)
        assertTrue(text.contains("\"highpass\""), "the file says which high-pass")
        val back = SessionFile.decode(text)
        assertEquals(hp, back.settings.highPass); assertEquals(hp, back.positions.single().highPass); assertEquals(48_000.0, back.settings.highPassRateHz)
    }

    @Test fun aHighPassTakenOutInMusicAssistantStopsTheNextCapture() {
        engine.prepare(pid, MeasureKind.RAW, 0, highPass = hp, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        engine.confirmSession(engine.preflight(pid))
        dsp.setup(pid, null, false, "someone removed it")     // the same effect as removing it in the MA UI
        val e = assertThrows(SessionHighPassChangedException::class.java) { engine.measureSpot(pid, "Spot 1", true, 1, null, 0, compressionCheck = false) }
        assertTrue(e.message!!.contains("gone from the chain") && e.message!!.contains("same high-pass"), e.message)
    }

    @Test fun aPlanWithoutTheHighPassStopsTheStreamCheck() {
        engine.prepare(pid, MeasureKind.RAW, 0, highPass = hp, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        engine.confirmSession(engine.preflight(pid))
        // Music Assistant reports a plan of the saved chain WITHOUT the high-pass filter
        fake.queueProvider = {
            val cfg = fake.dsp.getValue(pid)
            val kept = JsonObject(cfg.toMutableMap().apply { put("filters", kotlinx.serialization.json.JsonArray(cfg["filters"]!!.jsonArray.filter { it.jsonObject["type"]!!.jsonPrimitive.content != "high_low_pass" })) })
            QueueFixtures.queue(dsp = kept)
        }
        val e = assertThrows(StreamCheckException::class.java) { engine.measureSpot(pid, "Spot 1", true, 1, null, 0, compressionCheck = false) }
        assertTrue(e.message!!.contains("not applying the high-pass"), e.message)
    }

    @Test fun lockRulesAndTheTypedFrequency() {
        assertNull(HighPassRules.fixedNote(0, false))
        assertTrue(HighPassRules.fixedNote(0, true)!!.contains("being measured"))
        assertTrue(HighPassRules.fixedNote(2, false)!!.contains("2 spots") && HighPassRules.fixedNote(2, false)!!.contains("new session"))
        assertEquals(40.0, HighPassRules.parseFrequency(" 40 Hz")); assertEquals(42.5, HighPassRules.parseFrequency("42,5"))
        for (bad in listOf("", "x", "19", "20001", "-5")) assertNull(HighPassRules.parseFrequency(bad), bad)
        assertNull(HighPassRules.build(null, "")); assertEquals(HighPass(12, 60.0), HighPassRules.build(12, "60"))
        assertThrows(IllegalArgumentException::class.java) { HighPassRules.build(24, "") }
        assertEquals(listOf("Off", "12 dB/oct Butterworth", "24 dB/oct Butterworth"), listOf(null, 12, 24).map { HighPassRules.optionLabel(it) })
    }

    @Test fun theMeasuredLowLimitIsLabelledWhenItIsTheFilters() {
        assertNull(HighPassRules.limitNote(null, 30.0))
        assertNull(HighPassRules.limitNote(hp, 20.0))                       // the speaker rolls off far below the filter
        assertEquals("limit set by the high-pass at 40\u00A0Hz", HighPassRules.limitNote(hp, 33.5))   // 24 dB/oct: -6 dB at 0.84 x 40 = 33.6 Hz
        assertEquals("limit set by the high-pass at 40\u00A0Hz", HighPassRules.limitNote(HighPass(12, 40.0), 28.6))
    }
}
