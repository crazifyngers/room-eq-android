package app.roomeq.android.engine

import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.OtherEqMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Apply's guards: non-finite sums refuse, the speaker's current rates are checked, and a DSP that is off is reported before the write. */
class ApplyGuardTest {
    private val pid = "up_test1"
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private lateinit var dsp: DspService
    private val editor = DspEditor(InMemoryFingerprintStore())

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000); conn.connected()
        dsp = DspService(conn, editor, InMemorySnapshotStore())
    }
    @AfterEach fun down() { conn.close(); fake.stop() }

    private val cut = listOf(Band(BandType.PEAK, 63.0, -4.0, 4.0))

    @Test fun `check refuses a NaN summed maximum`() {
        assertNotNull(ApplyFlow.check(cut, Double.NaN, 48_000.0))
        assertNotNull(ApplyFlow.check(cut, Double.POSITIVE_INFINITY, 48_000.0))
        assertNull(ApplyFlow.check(cut, -1.0, 48_000.0))
    }

    /** A boost that a wide cut cancels at 48 kHz but not exactly at another rate (found by search, so the test does not depend on a magic number). */
    private fun rateSensitive(): Pair<List<Band>, Int> {
        for (g in listOf(6.0, 8.0, 10.0, 12.0)) for (f in listOf(14_000.0, 16_000.0, 18_000.0, 20_000.0)) {
            val bands = listOf(Band(BandType.PEAK, f, g, 6.0), Band(BandType.PEAK, f, -g, 0.7))
            if (EqCurve.maxSummedDb(bands, 48_000.0) > 0.0) continue
            for (r in listOf(44_100, 96_000, 88_200, 192_000, 32_000)) if (EqCurve.maxSummedDb(bands, r.toDouble()) > 0.0) return bands to r
        }
        fail<Unit>("no rate-sensitive fit found"); throw IllegalStateException()
    }

    @Test fun `Apply refuses when the speaker's current rate pushes the boost above 0 dB, naming the rate`() {
        val (bands, r) = rateSensitive()
        val e = assertThrows(ApplyRefused::class.java) {
            ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(bands), "apply", 48_000.0, speakerRates = { listOf(r) })
        }
        assertTrue(e.message!!.contains("${r}\u00A0Hz"), e.message)
        assertTrue(fake.commandsReceived("config/players/dsp/save").isEmpty(), "nothing was written")
    }

    @Test fun `Apply goes ahead when every reported rate is fine, and notes a rate that differs`() {
        val rb = ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(cut), "apply", 48_000.0, speakerRates = { listOf(44_100, 48_000) })
        assertNotNull(rb.ratesNote); assertTrue(rb.ratesNote!!.contains("44100"))
        val same = ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(cut), "apply", 48_000.0, speakerRates = { listOf(48_000) })
        assertNull(same.ratesNote)
        val none = ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(cut), "apply", 48_000.0, speakerRates = { emptyList() })
        assertNull(none.ratesNote)
    }

    @Test fun `the default rates input reads the player config, gives none when it reports nothing and null with a reason when it cannot read`() {
        assertEquals(emptyList<Int>(), ApplyFlow.speakerRates(conn, "no_such_player", 48_000.0))
        fake.stop()
        var why: String? = null
        assertNull(ApplyFlow.speakerRates(conn, pid, 48_000.0) { why = it })
        assertFalse(why.isNullOrBlank(), "a reason is given")
    }

    @Test fun `a rate re-read that fails does not pass silently - the Apply goes on and its note says the check was skipped`() {
        val failed = ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(cut), "apply", 48_000.0, speakerRates = { null })
        assertNotNull(failed.ratesNote)
        assertTrue(failed.ratesNote!!.contains("could not re-read the speaker's rates"), failed.ratesNote)
        assertTrue(failed.ratesNote!!.contains("48000\u00A0Hz only"), failed.ratesNote)
        val thrown = ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(cut), "apply", 48_000.0,
            speakerRates = { throw java.io.IOException("socket closed") })
        assertTrue(thrown.ratesNote!!.contains("IOException: socket closed"), thrown.ratesNote)
    }

    @Test fun `the plan names the filters a switched-off DSP would turn on, and nothing when it is already on`() {
        val live = fake.dsp.getValue(pid)
        fake.dsp[pid] = kotlinx.serialization.json.JsonObject(live.toMutableMap().apply { put("enabled", kotlinx.serialization.json.JsonPrimitive(false)) })
        val off = ApplyFlow.planDsp(dsp, pid, AppEq(cut))
        assertTrue(off.dspWasOff)
        assertTrue(off.othersSwitchedOn.any { it.contains("safety limiter") }, off.othersSwitchedOn.toString())
        val rb = ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", AppEq(cut), "apply", 48_000.0, speakerRates = { emptyList() })
        assertTrue(rb.dspTurnedOn)
        val on = ApplyFlow.planDsp(dsp, pid, AppEq(cut))
        assertFalse(on.dspWasOff); assertTrue(on.othersSwitchedOn.isEmpty())
    }

    // ------------------------------------------------------------------ the DSP question lists only what this write does not set itself

    private val cut2 = listOf(Band(BandType.PEAK, 80.0, -3.0, 2.0))
    private val limiter = """{"enabled":true,"type":"safety_limiter","ceiling":-1.0}"""

    private fun dspOffHolding(vararg filters: String) {
        fake.dsp[pid] = FakeMaServer.obj("""{"enabled":false,"filters":[${filters.joinToString(",")}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""")
    }
    private fun switchDspOff() {
        val live = fake.dsp.getValue(pid)
        fake.dsp[pid] = kotlinx.serialization.json.JsonObject(live.toMutableMap().apply { put("enabled", kotlinx.serialization.json.JsonPrimitive(false)) })
    }
    private fun applyFit(service: DspService, bands: List<Band>) =
        ApplyFlow.apply(conn, service, editor, pid, "Living Room", AppEq(bands), "apply", 48_000.0, speakerRates = { emptyList() })

    @Test fun `DSP off and only the new filter - nothing to ask about, the write goes through and one log line says so`() {
        val events = mutableListOf<String>()
        val logged = DspService(conn, editor, InMemorySnapshotStore(), onEvent = { events += it })
        dspOffHolding()
        val plan = ApplyFlow.planDsp(logged, pid, AppEq(cut))
        assertTrue(plan.dspWasOff)
        assertEquals(emptyList<String>(), plan.othersSwitchedOn)
        assertEquals(listOf("parametric EQ with 1 bands (this app)"), plan.chain)
        assertTrue(applyFit(logged, cut).dspTurnedOn)
        assertEquals(1, events.count { it.contains("no other filter started") }, events.toString())
        // this app's previous fit is replaced in place: the new values are not in the stored record at plan time either
        switchDspOff()
        val again = ApplyFlow.planDsp(logged, pid, AppEq(cut2))
        assertTrue(again.dspWasOff)
        assertEquals(emptyList<String>(), again.othersSwitchedOn)
        assertEquals(listOf("parametric EQ with 1 bands (this app)"), again.chain)
        assertTrue(applyFit(logged, cut2).dspTurnedOn)
    }

    @Test fun `DSP off with another filter - the question lists that one only`() {
        val events = mutableListOf<String>()
        val logged = DspService(conn, editor, InMemorySnapshotStore(), onEvent = { events += it })
        dspOffHolding(limiter)
        val plan = ApplyFlow.planDsp(logged, pid, AppEq(cut))
        assertTrue(plan.dspWasOff)
        assertEquals(listOf("safety limiter"), plan.othersSwitchedOn)
        assertEquals(listOf("parametric EQ with 1 bands (this app)", "safety limiter"), plan.chain)
        assertTrue(applyFit(logged, cut).dspTurnedOn)
        assertEquals(0, events.count { it.contains("no other filter started") }, events.toString())
    }

    @Test fun `an earlier fit of this app left in the chain is listed as this app's, not as the new one`() {
        dspOffHolding()
        applyFit(dsp, cut)
        val earlier = editor.filters(fake.dsp.getValue(pid)).single().toString()
        applyFit(dsp, cut2)
        dspOffHolding(earlier)   // Music Assistant holds the earlier fit again (one of its presets, say): the record points at the newer one
        val plan = ApplyFlow.planDsp(dsp, pid, AppEq(cut2))
        assertEquals(listOf("parametric EQ with 1 bands (this app, from earlier)"), plan.othersSwitchedOn)
        assertEquals(listOf("parametric EQ with 1 bands (this app, from earlier)", "parametric EQ with 1 bands (this app)"), plan.chain)
    }

    @Test fun `this app's high-pass - listed when the write only leaves it there, not when the write sets it`() {
        val hp = HighPass(24, 40.0)
        dspOffHolding()
        dsp.setup(pid, hp, switchOursOff = false, label = "high-pass")
        switchDspOff()
        val left = ApplyFlow.planDsp(dsp, pid, AppEq(cut))
        assertEquals(listOf("high-pass ${hp.text()} (this app, from earlier)"), left.othersSwitchedOn)
        val set = ApplyFlow.planDsp(dsp, pid, AppEq(cut), ApplyConditions(hp, OtherEqMode.KEEP))
        assertTrue(set.dspWasOff)
        assertEquals(emptyList<String>(), set.othersSwitchedOn)
    }

    @Test fun `an equal high-pass of the user's is still listed when the write removes this app's one`() {
        val hp = HighPass(24, 40.0)
        dspOffHolding()
        dsp.setup(pid, hp, switchOursOff = false, label = "high-pass")
        val own = editor.filters(fake.dsp.getValue(pid)).single().toString()
        dspOffHolding(own, own)
        val plan = ApplyFlow.planDsp(dsp, pid, AppEq(cut), ApplyConditions(null, OtherEqMode.KEEP))
        assertTrue(plan.dspWasOff)
        assertEquals(listOf("high-pass ${hp.text()}"), plan.othersSwitchedOn)
    }
}
