package app.roomeq.android.ma

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** v0.3.6: the preset name "<speaker> - req - <curve>", and Apply deleting only the filters the app itself switched off. */
class PresetAndRemovalTest {
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val store = InMemoryFingerprintStore()
    private val snapshots = InMemorySnapshotStore()
    private val pid = "up4e"
    private val eq = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")))

    private val userPeq = """{"enabled":true,"preamp":-1.5,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":100.0,"q":1.0,"gain":2.0,"type":"peak","enabled":true,"channel":"ALL"}]}"""
    private val tone = """{"enabled":true,"type":"tone_control","bass_level":2.0,"mid_level":0.0,"treble_level":-1.0}"""
    private val userHpOff = """{"enabled":false,"type":"high_low_pass","mode":"high_pass","frequency":30.0,"slope":24}"""
    private val limiter = """{"enabled":true,"type":"safety_limiter","ceiling":-1.0}"""
    private fun cfg(vararg f: String): JsonObject =
        Json.parseToJsonElement("""{"enabled":true,"filters":[${f.joinToString(",")}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""").jsonObject

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50)
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000)
        conn.connected()
    }
    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun svc() = DspService(conn, DspEditor(store), snapshots)
    private fun filters(c: JsonObject = fake.dsp.getValue(pid)) = c["filters"]!!.jsonArray.map { it.jsonObject }
    private fun type(f: JsonObject) = f["type"]!!.jsonPrimitive.content
    private fun on(f: JsonObject) = f["enabled"]!!.jsonPrimitive.booleanOrNull

    @Test fun presetNameHasReqBetweenSpeakerAndCurve() {
        assertEquals("Living Room - req - Harman", DspEditor.presetName("Living Room", "Harman"))
        assertEquals("Speaker 1 - req - B&K", DspEditor.presetName("Speaker 1", "B&K"))
    }

    @Test fun findPresetSeesOnlyTheExactName() {
        fake.dsp[pid] = cfg(userPeq, limiter)
        val s = svc()
        s.applyCorrection(pid, eq)
        assertNull(s.findPreset("Living Room", "Harman"))
        val p = s.savePreset(pid, "Living Room", "Harman")!!
        assertEquals("Living Room - req - Harman", p.name)
        assertEquals(p.presetId, s.findPreset("Living Room", "Harman")?.presetId)
        assertNull(s.findPreset("Living Room", "Flat"))
        assertNull(s.findPreset("Speaker 1", "Harman"))
        // saving again with the same name updates the same preset in place (the caller asked first)
        assertEquals(p.presetId, s.savePreset(pid, "Living Room", "Harman")!!.presetId)
    }

    @Test fun applyDeletesOnlyWhatTheAppSwitchedOffAndUndoRestoresIt() {
        fake.dsp[pid] = cfg(userPeq, tone, userHpOff, limiter)
        val s = svc()
        val setup = s.setup(pid, null, false, "setup", OtherEqMode.OFF)
        val off = setup.edit.switchedOff
        assertEquals(listOf("parametric_eq", "tone_control"), off.map { it.type })      // the user's own disabled high-pass is not listed
        val beforeApply = fake.dsp.getValue(pid)
        assertEquals(listOf(false, false, false, true), filters(beforeApply).map { on(it) })

        assertEquals(2, s.plannedRemoval(pid, off).size)
        val r = s.applyCorrection(pid, eq, "apply", remove = off)
        assertEquals(2, r.edit.removed.size)
        val after = filters()
        // the user's disabled high-pass and the limiter stay; the two switched-off filters are gone; ours is in
        assertEquals(listOf("high_low_pass", "parametric_eq", "safety_limiter"), after.map { type(it) })
        assertEquals(false, on(after[0])); assertEquals(true, on(after[1]))
        assertEquals(1, filters().count { type(it) == "parametric_eq" })
        // the app still finds its own filter after the others shifted
        assertEquals(1, DspEditor(store).locate(pid, fake.dsp.getValue(pid)))

        // Undo restores them, switched off, at their old places
        assertNotNull(s.undo(pid))
        assertEquals(filters(beforeApply), filters())
    }

    @Test fun aFilterTheUserSwitchedBackOnIsNotDeleted() {
        fake.dsp[pid] = cfg(userPeq, tone, limiter)
        val s = svc()
        val off = s.setup(pid, null, false, "setup", OtherEqMode.OFF).edit.switchedOff
        // the user turns the tone control back on in Music Assistant
        val c = fake.dsp.getValue(pid)
        fake.dsp[pid] = JsonObject(c + ("filters" to kotlinx.serialization.json.JsonArray(c["filters"]!!.jsonArray.map { f -> if (type(f.jsonObject) == "tone_control") OtherEq.withEnabled(f.jsonObject, true) else f })))
        assertEquals(listOf("parametric_eq"), s.plannedRemoval(pid, off).map { it.type })
        s.applyCorrection(pid, eq, "apply", remove = off)
        assertEquals(listOf("tone_control", "parametric_eq", "safety_limiter"), filters().map { type(it) })
        assertEquals(true, on(filters()[0]))
    }

    @Test fun nothingToRemoveAppliesAsBefore() {
        fake.dsp[pid] = cfg(userPeq, limiter)
        val r = svc().applyCorrection(pid, eq, "apply", remove = emptyList())
        assertTrue(r.edit.removed.isEmpty())
        assertEquals(listOf("parametric_eq", "parametric_eq", "safety_limiter"), filters().map { type(it) })
    }
}
