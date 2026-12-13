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
import app.roomeq.android.ma.OtherEq
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.ma.OurEq
import app.roomeq.android.ma.SwitchedOffFilter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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

/** v0.2.8: "Other EQ on this speaker" in the engine, the session file, the export, the stream check and the step checklist. */
class OtherEqEngineTest {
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
    private val tone = """{"enabled":true,"type":"tone_control","bass_level":2.0,"mid_level":0.0,"treble_level":-1.0}"""

    private fun cfg(vararg f: String, enabled: Boolean = true, inGain: Double = 0.0) =
        Json.parseToJsonElement("""{"enabled":$enabled,"filters":[${f.joinToString(",")}],"input_gain":$inGain,"output_gain":0.0,"preset_id":null}""").jsonObject

    private val livingRoomPeq get() = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)["filters"]!!.jsonArray[0].toString()
    private val limiter = """{"enabled":true,"type":"safety_limiter","ceiling":-1.0}"""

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
    private fun on(f: JsonObject) = f["enabled"]!!.jsonPrimitive.booleanOrNull

    @Test fun defaultOffAsksFirstEvenWithoutAHighPassAndWritesNothingUntilConfirmed() {
        val before = fake.dsp.getValue(pid).toString()
        val e = assertThrows(HighPassChainNeedsConfirmException::class.java) { engine.prepare(pid, MeasureKind.RAW, 0) }
        assertEquals(0, saves()); assertEquals(before, fake.dsp.getValue(pid).toString())
        assertEquals(listOf("parametric EQ with 4 bands"), e.plan.switchedOff)
        assertTrue(e.message!!.contains("Nothing was written"))
        engine.prepare(pid, MeasureKind.RAW, 0, chainConfirmed = true)
        assertEquals(1, saves())
        assertEquals(false, on(filters()[0])); assertEquals(true, on(filters()[1]))      // the limiter is untouched
        val st = engine.sessionOtherEq!!
        assertEquals(OtherEqMode.OFF, st.mode)
        assertEquals(listOf("parametric_eq"), st.switchedOff.map { it.type })
        assertEquals(listOf("safety limiter"), st.activeChain)
        // a second prepare finds them off: nothing to confirm, nothing to write, the record is kept
        engine.prepare(pid, MeasureKind.RAW, 0, recordedOtherEq = st)
        assertEquals(1, saves())
        assertEquals(st.switchedOff, engine.sessionOtherEq!!.switchedOff)
    }

    @Test fun keepNeedsNoConfirmAndRecordsWhatKeptRunning() {
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = OtherEqMode.KEEP)
        assertEquals(0, saves())
        val st = engine.sessionOtherEq!!
        assertEquals(OtherEqMode.KEEP, st.mode); assertTrue(st.switchedOff.isEmpty())
        assertEquals(listOf("parametric EQ with 4 bands (other EQ, kept)", "safety limiter"), st.activeChain)
        assertEquals(1, st.kept.size)
    }

    @Test fun everySpotRecordsItStreamCheckHasNoFalseProblemAndTheFileAndExportCarryIt() {
        fake.dsp[pid] = cfg(livingRoomPeq, tone, limiter, inGain = 3.0)
        engine.prepare(pid, MeasureKind.RAW, 0, highPass = hp, chainConfirmed = true)
        engine.confirmSession(engine.preflight(pid))
        val p = engine.measureSpot(pid, "Spot 1", true, 1, null, 0, compressionCheck = false)
        val sc = engine.streamCheck!!
        assertEquals(StreamVerdict.OK, sc.verdict, sc.line())
        assertEquals(listOf("high-pass 24 dB/oct Butterworth at 40\u00A0Hz (this app)", "safety limiter"), sc.activeFilters)
        assertTrue(sc.filtersLine()!!.contains("Filters on during this capture"))
        assertTrue(sc.toJson()["filters_line"] != null)
        val o = p.otherEq!!
        assertEquals(OtherEqMode.OFF, o.mode); assertEquals(listOf("parametric_eq", "tone_control"), o.switchedOff.map { it.type })
        assertEquals(listOf("input gain +3 dB"), o.gains)
        // file round trip
        val s = SavedSession("20261204-1-$pid-0001", 1L, 1L, "v0.2.8-test", 9, pid, "Living Room", "32%", MeasureKind.RAW, SessionStatus.IN_PROGRESS,
            SessionSettings(pid, "Living Room", app.roomeq.android.core.target.BuiltInTargets.FLAT, highPass = hp, otherEq = OtherEqMode.OFF),
            dspDuring = fake.dsp.getValue(pid), ourIndexDuring = null, otherEqState = engine.sessionOtherEq).also { it.positions += p }
        val text = SessionFile.encode(s)
        val root = Json.parseToJsonElement(text).jsonObject
        assertEquals("off", root["settings"]!!.jsonObject["other_eq"]!!.jsonPrimitive.content)
        val oe = root["other_eq"]!!.jsonObject
        assertEquals("off", oe["mode"]!!.jsonPrimitive.content)
        assertEquals(setOf("index", "type", "hash", "description"), oe["filters_switched_off"]!!.jsonArray[0].jsonObject.keys)
        assertEquals(2, oe["filters_switched_off"]!!.jsonArray.size)
        assertTrue(oe["chain"]!!.jsonArray.isNotEmpty()); assertEquals(1, oe["gains"]!!.jsonArray.size)
        val back = SessionFile.decode(text)
        assertEquals(OtherEqMode.OFF, back.settings.otherEq); assertTrue(back.otherEqRecorded); assertNull(back.otherEqNote)
        assertEquals(engine.sessionOtherEq, back.otherEqState)
        assertEquals(o, back.positions.single().otherEq)
        // the copy export shows it
        val ctx = SessionExport.Context("v0.2.8", "phone", "cap", null, "ma", "s", "p", otherEq = engine.sessionOtherEq)
        val ex = Json.parseToJsonElement(SessionExport.build(ctx, s.settings, null, null, s.positions, null, emptyList())).jsonObject
        val exo = ex["settings"]!!.jsonObject["other_eq"]!!.jsonObject
        assertEquals("off", exo["mode"]!!.jsonPrimitive.content); assertEquals(2, exo["filters_switched_off"]!!.jsonArray.size)
    }

    @Test fun aFileWithoutOtherEqLoadsAsKeepWithANote() {
        val s = SavedSession("20261204-1-$pid-0002", 1L, 1L, "v0.2.7", 8, pid, "Living Room", "32%", MeasureKind.RAW, SessionStatus.ENDED,
            SessionSettings(pid, "Living Room", app.roomeq.android.core.target.BuiltInTargets.FLAT), dspDuring = null, ourIndexDuring = null)
        // what a build before 0.2.8 wrote: no other_eq anywhere
        val old = Json.parseToJsonElement(SessionFile.encode(s)).jsonObject.let { r ->
            JsonObject((r - "other_eq") + ("settings" to JsonObject(r["settings"]!!.jsonObject - "other_eq" - "adopt_user_high_pass")))
        }.toString()
        assertFalse(old.contains("other_eq"))
        val back = SessionFile.decode(old)
        assertEquals(OtherEqMode.KEEP, back.settings.otherEq)
        assertFalse(back.otherEqRecorded)
        assertEquals("Saved before 0.2.8: other EQ was left on (Keep)", back.otherEqNote)
        assertNull(back.otherEq)
        // new sessions default to Switch off and to taking over a single user high-pass
        assertEquals(OtherEqMode.OFF, SessionSettings(pid, "Living Room", app.roomeq.android.core.target.BuiltInTargets.FLAT).otherEq)
        assertTrue(SessionSettings(pid, "Living Room", app.roomeq.android.core.target.BuiltInTargets.FLAT).adoptUserHighPass)
    }

    @Test fun staleGuardNotesAChangedOtherEqAndOffSwitchesItOffAgain() {
        dsp.applyCorrection(pid, eq)
        engine.prepare(pid, MeasureKind.RAW, 0, chainConfirmed = true)
        val rec = engine.sessionOtherEq!!
        assertTrue(engine.planSetup(pid, MeasureKind.REFINE, null, OtherEqMode.OFF, false, rec).notes.isEmpty())
        // someone switches the speaker's own EQ back on in Music Assistant
        val on = filters().map { f -> if (f["type"]!!.jsonPrimitive.content == "parametric_eq" && DspEditor.hashOf(f) != DspEditor.hashOf(eq.toFilterJson())) OtherEq.withEnabled(f, true) else f }
        fake.dsp[pid] = JsonObject(fake.dsp.getValue(pid).toMutableMap().apply { put("filters", JsonArray(on)) })
        val plan = engine.planSetup(pid, MeasureKind.REFINE, null, OtherEqMode.OFF, false, rec)
        assertTrue(plan.notes.single().startsWith("The speaker's other EQ changed since the first spot: switched on again: parametric EQ with 4 bands"), plan.notes.toString())
        assertTrue(plan.needsConfirm)
        assertEquals(1, plan.switchedOff.size)
        val e = assertThrows(HighPassChainNeedsConfirmException::class.java) { engine.prepare(pid, MeasureKind.REFINE, 0, recordedOtherEq = rec) }
        assertTrue(e.message!!.contains("changed since the first spot"))
        engine.prepare(pid, MeasureKind.REFINE, 0, chainConfirmed = true, recordedOtherEq = rec)
        assertEquals(false, on(filters().first { it["type"]!!.jsonPrimitive.content == "parametric_eq" && DspEditor.hashOf(it) != DspEditor.hashOf(eq.toFilterJson()) }))
        assertEquals(true, on(filters().first { DspEditor.hashOf(it) == DspEditor.hashOf(eq.toFilterJson()) && it["type"]!!.jsonPrimitive.content == "parametric_eq" }))
    }

    @Test fun staleGuardInKeepModeComparesTheContentHashes() {
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = OtherEqMode.KEEP)
        val rec = engine.sessionOtherEq!!
        assertTrue(engine.planSetup(pid, MeasureKind.RAW, null, OtherEqMode.KEEP, false, rec).notes.isEmpty())
        val edited = filters().mapIndexed { i, f -> if (i == 0) JsonObject(f.toMutableMap().apply { put("preamp", JsonPrimitive(-6.0)) }) else f }
        fake.dsp[pid] = JsonObject(fake.dsp.getValue(pid).toMutableMap().apply { put("filters", JsonArray(edited)) })
        val n = engine.planSetup(pid, MeasureKind.RAW, null, OtherEqMode.KEEP, false, rec).notes
        assertEquals(1, n.size); assertTrue(n[0].contains("changed since the first spot") && n[0].contains("changed or switched off"), n.toString())
    }

    @Test fun adoptingTheUsersHighPassThroughThePrepare() {
        fake.dsp[pid] = cfg("""{"enabled":true,"type":"high_low_pass","mode":"high_pass","frequency":40.0,"slope":24}""", limiter)
        val plan = engine.planSetup(pid, MeasureKind.RAW, hp, OtherEqMode.OFF, true, null)
        assertNotNull(plan.adopted); assertTrue(plan.needsConfirm)
        engine.prepare(pid, MeasureKind.RAW, 0, highPass = hp, chainConfirmed = true, adoptHighPass = true)
        assertEquals(1, filters().count { it["type"]!!.jsonPrimitive.content == "high_low_pass" })
        assertEquals(hp, editor.ourHighPass(pid, fake.dsp.getValue(pid)))
        assertTrue(engine.sessionOtherEq!!.switchedOff.isEmpty())
        // declined: a second one is inserted
        fake.dsp[pid] = cfg("""{"enabled":true,"type":"high_low_pass","mode":"high_pass","frequency":40.0,"slope":24}""", limiter)
        val ed2 = DspEditor(InMemoryFingerprintStore())
        val engine2 = MeasurementEngine(conn, DspService(conn, ed2, InMemorySnapshotStore()), ed2, FakeRoom(fake, pid, stimuli), stimuli, FakeRoom(fake, pid, stimuli), progress = {})
        engine2.prepare(pid, MeasureKind.RAW, 0, highPass = hp, chainConfirmed = true, adoptHighPass = false)
        assertEquals(2, filters().count { it["type"]!!.jsonPrimitive.content == "high_low_pass" })
        assertEquals(1, engine2.sessionOtherEq!!.switchedOff.size)
    }

    // ------------------------------------------------------------------ pure texts and rules

    @Test fun fixedNoteAndLabelsAndHelp() {
        assertNull(OtherEqRules.fixedNote(0, false))
        assertTrue(OtherEqRules.fixedNote(0, true)!!.contains("being measured"))
        assertTrue(OtherEqRules.fixedNote(1, false)!!.startsWith("Fixed: the 1 spot ") && OtherEqRules.fixedNote(3, false)!!.contains("3 spots"))
        assertEquals("Switch off", OtherEqRules.optionLabel(OtherEqMode.OFF)); assertEquals("Keep", OtherEqRules.optionLabel(OtherEqMode.KEEP))
        assertTrue(OtherEqRules.HELP.contains("nothing is deleted") && OtherEqRules.HELP.contains("Limiters"))
    }

    @Test fun confirmTextBuilder() {
        fake.dsp[pid] = cfg(livingRoomPeq, tone, limiter, inGain = 3.0, enabled = false)
        val plan = engine.planSetup(pid, MeasureKind.RAW, hp, OtherEqMode.OFF, false, null)
        val lines = OtherEqRules.confirmLines(plan, "Living Room")
        assertTrue(lines.any { it.startsWith("The chain that will run during the measurement: high-pass 24 dB/oct Butterworth at 40\u00A0Hz (this app) > safety limiter") }, lines.toString())
        assertTrue(lines.any { it.contains("stay in the speaker's DSP list, switched off, not deleted, and can be switched back on from the session screen or by Undo") })
        assertTrue(lines.any { it.startsWith("Switched off: parametric EQ with 4 bands; tone control") })
        assertTrue(lines.any { it.contains("input gain +3 dB") })
        // keep: the kept filters are in the chain and listed
        val keep = OtherEqRules.confirmLines(engine.planSetup(pid, MeasureKind.RAW, hp, OtherEqMode.KEEP, false, null), "Living Room")
        assertTrue(keep.any { it.contains("tone control (other EQ, kept)") } && keep.any { it.startsWith("Left running (other EQ, kept)") }, keep.toString())
    }

    @Test fun stepChecklistPreparationRow() {
        fun row(mode: OtherEqMode, list: List<String>, hp: HighPass? = null) =
            StepChecklist(StepPlan("Spot 1", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, prepares = true, highPass = hp, otherEq = mode, otherEqFilters = list)).lines().first { it.title.contains("fit") || it.title.contains("EQ") }.title
        assertEquals("Switch off this app's fit (raw measurements only); switch off other EQ on the speaker: parametric EQ with 4 bands; tone control (they stay in the DSP list, switched off)",
            row(OtherEqMode.OFF, listOf("parametric EQ with 4 bands", "tone control")))
        assertEquals("Switch off this app's fit (raw measurements only); keep other EQ: tone control", row(OtherEqMode.KEEP, listOf("tone control")))
        assertEquals("Switch off this app's fit (raw measurements only)", row(OtherEqMode.OFF, emptyList()))
        val withHp = row(OtherEqMode.OFF, listOf("x"), HighPass(12, 60.0)).replace('\u00A0', ' ')
        assertTrue(withHp.startsWith("Switch on the high-pass (12 dB/oct Butterworth at 60"), withHp)
    }

    @Test fun streamCheckListsActiveFiltersAndSwitchedOffOnesAreNotAProblem() {
        val ours = eq.toFilterJson()
        val config = cfg(OtherEq.withEnabled(Json.parseToJsonElement(livingRoomPeq).jsonObject, false).toString(), ours.toString(), limiter)
        val exp = DspExpectation(config, ours, MeasureKind.REFINE)
        assertEquals(listOf("parametric EQ (this app)", "safety limiter"), StreamCheck.activeFilters(exp))
        val r = StreamCheck.evaluate(QueueFixtures.queue(dsp = config), QueueFixtures.URL, "Living Room", exp, pid)
        assertEquals(StreamVerdict.OK, r.verdict, r.line()); assertTrue(r.problems.isEmpty())
        assertEquals("Filters on during this capture (saved DSP config): parametric EQ (this app), safety limiter", r.filtersLine())
        // DSP off: nothing runs
        val off = DspExpectation(cfg(ours.toString(), enabled = false), ours, MeasureKind.REFINE)
        assertTrue(StreamCheck.activeFilters(off).isEmpty())
    }
}
