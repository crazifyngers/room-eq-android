package app.roomeq.android.ma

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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * v0.2.8: the app's protective high-pass is a SECOND filter of its own (Music Assistant's `high_low_pass`, mode high_pass), separate from
 * the 10-band correction filter, with its own ownership record. Real MaClient over TLS against the fake MA server.
 *
 * The JSON shape is the HighLowPassFilter dataclass of music_assistant_models 1.1.205 (dsp.py:192-236), which server 2.10.15 uses
 * (enabled, type "high_low_pass", mode "high_pass" | "low_pass", frequency Hz 20-20000, slope 12 | 24 | 48 as an integer); the server builds
 * it as Butterworth sections (helpers/dsp.py:231-243).
 */
class HighPassChainTest {
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val events = CopyOnWriteArrayList<String>()
    private val store = InMemoryFingerprintStore()
    private val snapshots: SnapshotStore = InMemorySnapshotStore()
    private val pid = "up4e"
    private val eqA = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")))
    private val eqB = OurEq(listOf(EqBand(60.0, 3.0, -5.0), EqBand(130.0, 2.0, 1.0)))
    private val hp24 = HighPass(24, 40.0)
    private val hp12 = HighPass(12, 55.0)

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000, onEvent = { events += "conn: $it" })
        conn.connected()
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun editor() = DspEditor(store)
    private fun svc(ed: DspEditor = editor()) = DspService(conn, ed, snapshots, onEvent = { events += it })
    private fun live() = fake.dsp.getValue(pid)
    private fun filters(c: JsonObject = live()) = c["filters"]!!.jsonArray.map { it.jsonObject }
    private fun type(f: JsonObject) = f["type"]!!.jsonPrimitive.content
    private fun types(c: JsonObject = live()) = filters(c).map { type(it) }

    @Test fun planJsonIsAHighLowPassFilterOfTheModel() {
        assertEquals(
            """{"enabled":true,"type":"high_low_pass","mode":"high_pass","frequency":40.0,"slope":24}""",
            hp24.toFilterJson().toString(),
        )
        assertEquals("""{"enabled":true,"type":"high_low_pass","mode":"high_pass","frequency":55.0,"slope":12}""", hp12.toFilterJson().toString())
        assertEquals(hp24, HighPass.fromFilterJson(hp24.toFilterJson()))
        // the server's validation: 20-20000 Hz, slope 12/24 (48 is not offered)
        assertThrows(IllegalArgumentException::class.java) { HighPass(24, 19.0) }
        assertThrows(IllegalArgumentException::class.java) { HighPass(24, 20_001.0) }
        assertThrows(IllegalArgumentException::class.java) { HighPass(48, 40.0) }
        assertThrows(IllegalArgumentException::class.java) { HighPass(6, 40.0) }
    }

    @Test fun highPassGoesDirectlyBeforeOurCorrectionFilterAndTheRestStaysByteForByte() {
        val s = svc()
        val before = live()
        s.applyCorrection(pid, eqA)                     // [speaker eq, ours, limiter]
        s.setup(pid, hp24, switchOursOff = false, label = "high-pass")
        assertEquals(listOf("parametric_eq", "high_low_pass", "parametric_eq", "safety_limiter"), types())
        assertEquals(hp24.toFilterJson().toString(), filters()[1].toString())
        assertEquals(before["filters"]!!.jsonArray[0].toString(), filters()[0].toString())
        assertEquals(before["filters"]!!.jsonArray[1].toString(), filters()[3].toString())
        assertEquals(40.0, store.get(editor().hpKey(pid)).let { editor().ourHighPass(pid, live()) }!!.frequencyHz)
    }

    @Test fun refitReplacesOnlyTheCorrectionFilterAndLeavesTheHighPassByteIdentical() {
        val s = svc()
        s.setup(pid, hp24, false, "high-pass")
        s.applyCorrection(pid, eqA)
        val hpBefore = filters().first { type(it) == "high_low_pass" }.toString()
        val idxBefore = types().indexOf("high_low_pass")
        s.applyCorrection(pid, eqB)                      // refit / refine / apply again
        assertEquals(hpBefore, filters().first { type(it) == "high_low_pass" }.toString())
        assertEquals(idxBefore, types().indexOf("high_low_pass"))
        assertEquals(1, types().count { it == "high_low_pass" })
        assertEquals(2, types().count { it == "parametric_eq" })
        // ours is the one right after the high-pass
        assertEquals(DspEditor.hashOf(eqB.toFilterJson()), DspEditor.hashOf(filters()[idxBefore + 1]))
    }

    @Test fun ourCorrectionFilterInsertedLaterSitsRightAfterTheHighPass() {
        val s = svc()
        s.setup(pid, hp12, false, "high-pass")           // [speaker eq, high-pass, limiter]
        s.applyCorrection(pid, eqA)
        assertEquals(listOf("parametric_eq", "high_low_pass", "parametric_eq", "safety_limiter"), types())
    }

    @Test fun rawPrepSwitchesOnlyTheCorrectionFilterOffInOneWriteAndKeepsTheHighPassOn() {
        val s = svc()
        s.applyCorrection(pid, eqA)
        val writes0 = fake.commandsReceived("config/players/dsp/save").size
        val r = s.setup(pid, hp24, switchOursOff = true, label = "high-pass and raw measurement")
        assertEquals(writes0 + 1, fake.commandsReceived("config/players/dsp/save").size)   // ONE write, one undo entry
        assertTrue(r.edit.changed)
        val hp = filters().first { type(it) == "high_low_pass" }
        assertEquals(hp24.toFilterJson().toString(), hp.toString())
        val ours = filters().first { type(it) == "parametric_eq" && DspEditor.hashOf(it) == DspEditor.hashOf(eqA.toFilterJson()) }
        assertEquals(false, ours["enabled"]!!.jsonPrimitive.booleanOrNull)
        // a second RAW prep with the same setting writes nothing: the high-pass stays byte-identical
        val again = s.setup(pid, hp24, switchOursOff = true, label = "again")
        assertFalse(again.edit.changed)
        assertEquals(writes0 + 1, fake.commandsReceived("config/players/dsp/save").size)
    }

    @Test fun undoRestoresBothFiltersAndTheirOwnership() {
        val s = svc()
        s.applyCorrection(pid, eqA)
        val beforeSetup = live()
        s.setup(pid, hp24, true, "raw")
        assertNotNull(editor().ourHighPass(pid, live()))
        s.undo(pid)
        assertEquals(beforeSetup.toString(), live().toString())
        assertNull(editor().ourHighPass(pid, live()))
        assertNotNull(editor().locate(pid, live()))
        // the undo before it takes the correction filter away again, exactly
        s.undo(pid)
        assertEquals(FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP).toString(), live().toString())
    }

    @Test fun undoOfACorrectionWriteBringsBackTheHighPassThatWasThere() {
        val s = svc()
        s.setup(pid, hp24, false, "hp")
        s.applyCorrection(pid, eqA)
        s.applyCorrection(pid, eqB)
        s.undo(pid)
        assertEquals(DspEditor.hashOf(eqA.toFilterJson()), DspEditor.hashOf(filters().first { type(it) == "parametric_eq" && DspEditor.hashOf(it) == DspEditor.hashOf(eqA.toFilterJson()) }))
        assertEquals(hp24, editor().ourHighPass(pid, live()))
    }

    @Test fun changingTheSettingWritesOnlyTheHighPassAndOffRemovesIt() {
        val s = svc()
        s.setup(pid, hp24, false, "hp"); s.applyCorrection(pid, eqA)
        val oursJson = filters().first { DspEditor.hashOf(it) == DspEditor.hashOf(eqA.toFilterJson()) && type(it) == "parametric_eq" }.toString()
        s.setup(pid, hp12, false, "hp12")
        assertEquals(hp12, editor().ourHighPass(pid, live()))
        assertEquals(1, types().count { it == "high_low_pass" })
        assertEquals(oursJson, filters().first { type(it) == "parametric_eq" && DspEditor.hashOf(it) == DspEditor.hashOf(eqA.toFilterJson()) }.toString())
        s.setup(pid, null, false, "off")
        assertNull(editor().ourHighPass(pid, live()))
        assertEquals(0, types().count { it == "high_low_pass" })
        // no high-pass and none wanted: nothing to write
        assertFalse(s.setup(pid, null, false, "off again").edit.changed)
    }

    @Test fun aHighPassThatSomeoneElseOwnsIsLeftAlone() {
        // a high_low_pass the user made in the MA UI is not ours (no record): ours is added next to it, theirs untouched
        val theirs = HighPass(12, 100.0).toFilterJson()
        val cfg = live()
        fake.dsp[pid] = JsonObject(cfg.toMutableMap().apply { put("filters", kotlinx.serialization.json.JsonArray(listOf(theirs) + cfg["filters"]!!.jsonArray)) })
        val s = svc()
        s.setup(pid, hp24, false, "hp")
        assertEquals(2, types().count { it == "high_low_pass" })
        assertEquals(theirs.toString(), filters()[0].toString())
        assertEquals(hp24, editor().ourHighPass(pid, live()))
    }

    @Test fun dspThatIsOffShowsTheChainAndWhatElseItSwitchesOnBeforeAnythingIsWritten() {
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP).let { JsonObject(it.toMutableMap().apply { put("enabled", JsonPrimitive(false)) }) }
        val s = svc()
        val writes0 = fake.commandsReceived("config/players/dsp/save").size
        val plan = s.planSetup(pid, hp24, switchOursOff = true)
        assertEquals(writes0, fake.commandsReceived("config/players/dsp/save").size)     // a plan writes nothing
        assertTrue(plan.dspWasOff); assertTrue(plan.needsConfirm)
        assertEquals(listOf("parametric EQ with 4 bands (other EQ, kept)", "high-pass 24 dB/oct Butterworth at 40\u00A0Hz (this app)", "safety limiter").sorted(), plan.chain.sorted())
        assertEquals(listOf("parametric EQ with 4 bands", "safety limiter"), plan.others)
        // write after the user confirmed: DSP on, and undo puts the enabled flag and the chain back exactly
        val offBefore = live().toString()
        s.setup(pid, hp24, true, "raw")
        assertEquals(true, live()["enabled"]!!.jsonPrimitive.booleanOrNull)
        s.undo(pid)
        assertEquals(offBefore, live().toString())
    }

    @Test fun dspAlreadyOnNeedsNoConfirm() {
        val plan = svc().planSetup(pid, hp24, true)
        assertFalse(plan.dspWasOff); assertFalse(plan.needsConfirm)
        // DSP off with nothing else in the chain: nothing else is switched on, no confirmation
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.EMPTY_DSP)
        val p2 = svc().planSetup(pid, hp24, true)
        assertTrue(p2.dspWasOff); assertFalse(p2.needsConfirm)
    }

    @Test fun snapshotCodecKeepsTheHighPassOwnership() {
        val s = svc()
        s.setup(pid, hp24, false, "hp")
        s.applyCorrection(pid, eqA)
        val snap = snapshots.last(pid)!!
        assertNotNull(snap.hpFingerprint)
        val back = SnapshotCodec.decode(pid, SnapshotCodec.encode(listOf(snap))).single()
        assertEquals(snap.hpFingerprint, back.hpFingerprint)
        // an entry written by v0.2.7 and earlier has no "hp": it decodes to none
        val old = SnapshotCodec.decode(pid, """[{"label":"x","t":1,"config":{"enabled":true,"filters":[]},"own":true}]""").single()
        assertNull(old.hpFingerprint)
    }

    @Test fun presetKeepsTheWholeChainIncludingTheHighPass() {
        val s = svc()
        s.setup(pid, hp24, false, "hp"); s.applyCorrection(pid, eqA)
        val cfg = editor().presetConfig(pid, live())!!
        assertEquals(1, filters(cfg).count { type(it) == "high_low_pass" })
    }
}
