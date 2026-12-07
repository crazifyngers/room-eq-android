package app.roomeq.android.engine

import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.OtherEqMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** v0.3.6: Apply saves "<speaker> - req - <curve>" and deletes only the filters the app switched off; Undo brings them back. */
class ApplyPresetTest {
    private val pid = "up_test1"
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private lateinit var dsp: DspService
    private val editor = DspEditor(InMemoryFingerprintStore())
    private val bands = listOf(Band(BandType.PEAK, 63.0, -4.0, 4.0), Band(BandType.PEAK, 250.0, -2.0, 2.0))

    private val peq = """{"enabled":true,"preamp":0.0,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":100.0,"q":1.0,"gain":2.0,"type":"peak","enabled":true,"channel":"ALL"}]}"""
    private val tone = """{"enabled":true,"type":"tone_control","bass_level":2.0,"mid_level":0.0,"treble_level":-1.0}"""
    private val ownOff = """{"enabled":false,"type":"high_low_pass","mode":"high_pass","frequency":30.0,"slope":24}"""
    private val limiter = """{"enabled":true,"type":"safety_limiter","ceiling":-1.0}"""

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50)
        fake.dsp[pid] = Json.parseToJsonElement("""{"enabled":true,"filters":[$peq,$tone,$ownOff,$limiter],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""").jsonObject
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000); conn.connected()
        dsp = DspService(conn, editor, InMemorySnapshotStore())
    }
    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun types() = fake.dsp.getValue(pid)["filters"]!!.jsonArray.map { it.jsonObject["type"]!!.jsonPrimitive.content }

    @Test fun `Apply saves the req preset and removes only the filters the app switched off`() {
        val off = dsp.setup(pid, null, false, "sweeps", OtherEqMode.OFF).edit.switchedOff
        assertEquals(2, off.size)
        val rb = ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(bands), "apply Harman", 48_000.0, remove = off, presetCurve = "Harman")
        assertEquals(2, rb.removed.size)
        assertEquals("Living Room - req - Harman", rb.preset?.name); assertNull(rb.presetError)
        assertEquals(listOf("high_low_pass", "parametric_eq", "safety_limiter"), types())      // the user's own disabled high-pass stays
        assertEquals(listOf("Living Room - req - Harman"), fake.presets.values.map { it["name"]!!.jsonPrimitive.content })
        assertEquals(4, rb.preset!!.config["filters"]!!.jsonArray.size)                             // the cleaned chain plus the app's level-match gain (switched off)
        // Undo gives the switched-off filters back, still switched off
        dsp.undo(pid)
        assertEquals(listOf("parametric_eq", "tone_control", "high_low_pass", "safety_limiter"), types())
        assertEquals(listOf(false, false, false, true), fake.dsp.getValue(pid)["filters"]!!.jsonArray.map { it.jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean() })
    }

    @Test fun `an existing preset of that name is found before Apply, and Overwrite updates it in place`() {
        ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(bands), "apply", 48_000.0, presetCurve = "Harman")
        val first = dsp.findPreset("Living Room", "Harman")
        assertNotNull(first)
        val again = ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(bands.take(1)), "apply", 48_000.0, presetCurve = "Harman")
        assertEquals(first!!.presetId, again.preset!!.presetId)
        assertEquals(1, fake.presets.size)
    }

    @Test fun `Cancel before Apply writes nothing`() {
        ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(bands), "apply", 48_000.0, presetCurve = "Harman")
        val saves = fake.commandsReceived("config/players/dsp/save").size; val presets = fake.commandsReceived("config/dsp_presets/save").size
        assertNotNull(dsp.findPreset("Living Room", "Harman"))     // the app asks; the user presses Cancel: it calls nothing else
        assertEquals(saves, fake.commandsReceived("config/players/dsp/save").size)
        assertEquals(presets, fake.commandsReceived("config/dsp_presets/save").size)
    }
}
