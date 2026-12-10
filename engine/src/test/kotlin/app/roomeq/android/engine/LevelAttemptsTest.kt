package app.roomeq.android.engine

import app.roomeq.android.core.analysis.SplScale
import app.roomeq.android.core.target.BuiltInTargets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Every level-match attempt leaves a record, saved or not: cancelled, refused, failed, finished; the newest ten are kept and exported. */
class LevelAttemptsTest {
    private val fix = LevelMatchFixture()
    private lateinit var room: LevelRoom
    private val log = ArrayList<String>()

    @BeforeEach fun up() { fix.up(); room = LevelRoom(fix) }
    @AfterEach fun down() = fix.down()

    private fun flow() = LevelMatchFlow(fix.dsp, room, room, { "https://192.0.2.7:1/s/t/${it.fileName()}?v=abc" }, room, { VolumeReading(50.0, false) }, ComparisonMarker(InMemoryKeyValue()), progress = { log += it })
    private fun req(mic: InputDeviceId? = LevelRoom.USB_MIC, session: InputDeviceId? = null, nonUsb: Boolean = false) =
        LevelMatchRequest(fix.pid, fix.speaker, 50.0, rate = 48_000, loHz = 40.0, hiHz = 16_000.0, mic = mic, sessionMic = session, allowNonUsb = nonUsb, micCalName = "umm6.txt", spl = SplScale.estimate(-10.0))

    private fun session() = SavedSession("id1", 1, 2, "test", 40, fix.pid, fix.speaker, "50", MeasureKind.RAW, SessionStatus.IN_PROGRESS, SessionSettings(fix.pid, fix.speaker, BuiltInTargets.FLAT))
    private val ctx = SessionExport.Context("v-test", "Test phone", "USB mic", null, "Music Assistant", "u1", "u2")

    // ---- every ending leaves a record

    @Test fun `a refused attempt is recorded with its reason, the input and the settings`() {
        room.routedInput = LevelRoom.BUILTIN_MIC
        val f = flow()
        assertThrows(LevelMatchMicException::class.java) { f.run(req()) }
        val a = f.attempt!!
        assertEquals(LevelMatchOutcome.REFUSED, a.outcome)
        assertTrue(a.reason.contains("not the USB measurement microphone"), a.reason)
        assertEquals("Built-in mic (BUILTIN_MIC, id 3)", a.inputDevice)
        assertEquals("USB Mic (USB_DEVICE, id 12)", a.requestedMic)
        assertEquals("umm6.txt", a.micCalName); assertEquals(50.0, a.volume)
        assertEquals(3, a.presets.size); assertTrue(a.presets.all { !it.levelAt0Db.isFinite() })
        assertTrue(a.logLine().contains("refused") && a.logLine().contains("Built-in mic"), a.logLine())
        assertTrue(log.any { it.contains("Level match attempt") && it.contains("refused") }, log.toString())
    }

    @Test fun `a cancelled attempt keeps what was measured before the stop`() {
        val f = flow()
        room.onPlay = { n -> if (n == 3) f.cancel() }
        assertThrows(LevelMatchCancelled::class.java) { f.run(req()) }
        val a = f.attempt!!
        assertEquals(LevelMatchOutcome.CANCELLED, a.outcome)
        val first = a.presets[0]
        assertTrue(first.levelAt0Db.isFinite() && first.signalDbfs.isFinite() && first.minSnrDb >= LevelMatchFlow.MIN_SNR_DB && first.noiseFloorDbfs.isFinite())
        assertTrue(first.confirmedPreset.endsWith("Uncorrected"), first.confirmedPreset)
        assertEquals("USB Mic (USB_DEVICE, id 12)", first.inputDevice); assertEquals("umm6.txt", first.micCalName)
        assertNotNull(first.splDb)
        assertFalse(a.presets.last().levelAt0Db.isFinite(), "the last preset was never measured")
        assertTrue(a.noiseFloorDbfs.isFinite())
    }

    @Test fun `levels that did not change are a refused attempt with the predicted and measured changes`() {
        room.flatChain = true
        val f = flow()
        assertThrows(LevelMatchUntrustworthyException::class.java) { f.run(req()) }
        val a = f.attempt!!
        assertEquals(LevelMatchOutcome.REFUSED, a.outcome)
        assertTrue(a.reason.contains("Levels did not change between presets"), a.reason)
        val harman = a.presets.first { it.name.endsWith("Harman") }
        assertEquals(-2.5, harman.predictedChangeDb, 1e-6); assertTrue(harman.levelAt0Db.isFinite() && harman.signalDbfs.isFinite())
        assertTrue(a.notes.any { it.contains("Predicted against measured") }, a.notes.toString())
        assertEquals("Uncorrected", a.trustReference)
    }

    @Test fun `a preset the speaker did not take is recorded with a reason`() {
        val uncorrected = fix.entry("Uncorrected").preset.config
        fix.fake.transformOnSave = { cfg -> if (cfg.toString().contains("-2.5")) uncorrected else cfg }
        val f = flow()
        assertThrows(Exception::class.java) { f.run(req()) }
        val a = f.attempt!!
        // the DSP layer's own read-back check or the flow's refuses it; either way it is recorded, with a reason, and the first preset was confirmed
        assertTrue(a.outcome == LevelMatchOutcome.REFUSED || a.outcome == LevelMatchOutcome.ERROR, a.outcome)
        assertTrue(a.reason.isNotBlank(), "reason")
        assertTrue(a.presets.first().confirmedPreset.endsWith("Uncorrected"))
    }

    @Test fun `a failed attempt other than a refusal is recorded as an error`() {
        room.onPlay = { n -> if (n == 2) throw java.io.IOException("the speaker went away") }
        val f = flow()
        assertThrows(java.io.IOException::class.java) { f.run(req()) }
        val a = f.attempt!!
        assertEquals(LevelMatchOutcome.ERROR, a.outcome); assertTrue(a.reason.contains("the speaker went away"), a.reason)
        assertTrue(fix.liveEquals(fix.before))
    }

    @Test fun `a finished attempt is recorded as finished and later as saved`() {
        val f = flow()
        val r = f.run(req())
        assertEquals(LevelMatchOutcome.FINISHED, f.attempt!!.outcome)
        assertEquals("USB Mic (USB_DEVICE, id 12)", f.attempt!!.presets.first().inputDevice)
        assertEquals(LevelMatchOutcome.SAVED, r.toRecord(saved = true, savedAtMs = 9L).outcome)
        assertEquals(LevelMatchOutcome.DISCARDED, r.toRecord(outcome = LevelMatchOutcome.DISCARDED).outcome)
        assertEquals("USB Mic (USB)", r.inputShort)
    }

    // ---- the chosen microphone

    @Test fun `the phone's own microphone runs only when the user confirmed it, and the record says it replaced the session's mic`() {
        room.routedInput = LevelRoom.BUILTIN_MIC
        val f = flow()
        assertThrows(LevelMatchMicException::class.java) { f.run(req(mic = LevelRoom.BUILTIN_MIC, session = LevelRoom.USB_MIC)) }
        val r = flow().also { fl -> val res = fl.run(req(mic = LevelRoom.BUILTIN_MIC, session = LevelRoom.USB_MIC, nonUsb = true)); assertEquals("Phone microphone", res.inputShort) }
        assertTrue(r.attempt!!.requestedMic.contains("session was measured with USB Mic (USB_DEVICE, id 12)"), r.attempt!!.requestedMic)
        assertEquals("Phone microphone", LevelRoom.BUILTIN_MIC.shortName); assertEquals("USB Mic (USB)", LevelRoom.USB_MIC.shortName)
    }

    @Test fun `a microphone pulled out during the match stops it with a reason and records the attempt`() {
        room.onPlay = { n -> if (n == 2) room.routedInput = null }
        val f = flow()
        val e = assertThrows(LevelMatchMicLostException::class.java) { f.run(req()) }
        assertTrue(e.message!!.contains("disconnected"), e.message)
        val a = f.attempt!!
        assertEquals(LevelMatchOutcome.ERROR, a.outcome); assertTrue(a.reason.contains("USB Mic (USB) was disconnected"), a.reason)
        assertTrue(a.presets.first().levelAt0Db.isNaN() || a.presets.first().signalDbfs.isFinite())
        assertTrue(fix.liveEquals(fix.before))
    }

    @Test fun `the app can tell the flow the microphone was removed`() {
        val f = flow()
        room.onPlay = { n -> if (n == 1) f.micLost("The microphone UMM-6 (USB) was unplugged.") }
        assertThrows(LevelMatchMicLostException::class.java) { f.run(req()) }
        assertEquals("The microphone UMM-6 (USB) was unplugged.", f.attempt!!.reason)
    }

    // ---- the cap of 10, the session file and the export

    private fun rec(i: Int, outcome: String = LevelMatchOutcome.REFUSED) =
        LevelMatchRecord.stopped(fix.pid, fix.speaker, 1_000L * i, 1_000L * i + 5, outcome, "reason $i", 50.0)

    @Test fun `only the newest ten attempts are kept`() {
        val s = session()
        for (i in 1..13) s.addLevelMatch(rec(i))
        assertEquals((4..13).map { 1_000L * it }, s.levelMatches.map { it.startedAtMs })
        s.addLevelMatch(rec(13, LevelMatchOutcome.SAVED))   // the same attempt again (decided later) replaces it
        assertEquals(10, s.levelMatches.size); assertEquals(LevelMatchOutcome.SAVED, s.levelMatches.last().outcome)
        // an older file with more than ten is cut on reading, and a write cuts too
        val big = session().also { it.levelMatches.addAll((1..15).map { i -> rec(i) }) }
        val back = SessionFile.decode(SessionFile.encode(big))
        assertEquals(10, back.levelMatches.size); assertEquals(1_000L * 15, back.levelMatches.last().startedAtMs)
    }

    @Test fun `attempts survive the session file, and an older record reads as saved or discarded`() {
        val s = session()
        val f = flow(); room.routedInput = LevelRoom.BUILTIN_MIC
        runCatching { f.run(req()) }
        s.addLevelMatch(f.attempt!!)
        val back = SessionFile.decode(SessionFile.encode(s)).levelMatches.single()
        assertEquals(f.attempt, back)
        assertEquals(LevelMatchOutcome.DISCARDED, rec(1, "").copy(saved = false).outcomeKey)
        assertEquals(LevelMatchOutcome.SAVED, rec(1, "").copy(saved = true).outcomeKey)
    }

    @Test fun `the export holds cancelled and refused attempts although no spot, fit or saved level match exists`() {
        val s = session()   // a session with nothing measured
        s.addLevelMatch(rec(1, LevelMatchOutcome.CANCELLED)); s.addLevelMatch(rec(2, LevelMatchOutcome.REFUSED))
        val c = Json.parseToJsonElement(SessionExport.build(ctx, s.settings, null, null, emptyList(), null, listOf("a log line"), s)).jsonObject["comparison"]!!.jsonObject
        val ms = c["level_matches"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("canceled", "refused"), ms.map { it["outcome"]!!.jsonPrimitive.content })
        assertEquals("reason 2", ms[1]["reason"]!!.jsonPrimitive.content)
        assertEquals(2, c["level_match_lines"]!!.jsonArray.size)
        // with no session at all: only the waiting attempts
        val none = Json.parseToJsonElement(SessionExport.build(ctx, s.settings, null, null, emptyList(), null, emptyList(), null, pendingLevelMatches = listOf(rec(3)))).jsonObject["comparison"]!!.jsonObject
        assertEquals(1, none["level_matches"]!!.jsonArray.size)
        // session and waiting ones together are capped at ten
        val many = session().also { m -> (1..8).forEach { m.addLevelMatch(rec(it)) } }
        val capped = Json.parseToJsonElement(SessionExport.build(ctx, many.settings, null, null, emptyList(), null, emptyList(), many, pendingLevelMatches = (9..14).map { rec(it) })).jsonObject["comparison"]!!.jsonObject
        assertEquals(10, capped["level_matches"]!!.jsonArray.size)
    }

    @Test fun `the details export of a failed attempt is a complete file of its own`() {
        val f = flow(); room.flatChain = true
        runCatching { f.run(req()) }
        val txt = SessionExport.levelMatchAttempts("v-test", "Test phone", fix.speaker, listOf(f.attempt!!), log)
        val o = Json.parseToJsonElement(txt).jsonObject
        assertEquals("room-eq-level-match-attempts-1", o["format"]!!.jsonPrimitive.content)
        val m = o["comparison"]!!.jsonObject["level_matches"]!!.jsonArray.single().jsonObject
        assertEquals("refused", m["outcome"]!!.jsonPrimitive.content)
        assertTrue(m["presets"]!!.jsonArray.all { it.jsonObject["input_device"] != null })
        assertTrue(o["events"]!!.jsonArray.any { it.jsonPrimitive.content.contains("Level match attempt") })
    }
}
