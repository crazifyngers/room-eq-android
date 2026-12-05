package app.roomeq.android.ma

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.double
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.security.MessageDigest

/**
 * v0.3.1: up to 20 bands per channel, left/right bands (FL/FR) with per-side preamp in the app's one filter, and an Apply that also sets the
 * session's high-pass and other-EQ mode. Real MaClient over TLS against the fake server, which checks every save the way Music Assistant
 * 1.1.205 models dsp.py:101-118 does ([FakeMaServer.validateLikeMa]).
 */
class StereoDspTest {
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val store = InMemoryFingerprintStore()
    private val snapshots = InMemorySnapshotStore()
    private val pid = "player-1"
    private val before = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start(); fake.validateLikeMa = true
        fake.players[pid] = FakeMaServer.player(pid, "Speaker 1", volume = 40)
        fake.dsp[pid] = before
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000)
        conn.connected()
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private val editor by lazy { DspEditor(store) }
    private val svc by lazy { DspService(conn, editor, snapshots) }

    private fun bands(n: Int, channel: String = "ALL", gain: Double = -3.0): List<EqBand> =
        (0 until n).map { i -> EqBand(30.0 * Math.pow(500.0, i / (n - 1.0).coerceAtLeast(1.0)), 2.0, gain - i * 0.1, channel = channel) }

    private fun ours(live: JsonObject): JsonObject = editor.filters(live)[editor.locate(pid, live)!!].jsonObject

    @Test fun twentyBandsWriteAndReadBack() {
        val eq = OurEq(bands(20))
        svc.applyCorrection(pid, eq, "apply 20")
        val live = conn.getDsp(pid)
        val f = ours(live)
        assertEquals(20, f["bands"]!!.jsonArray.size)
        assertEquals(DspEditor.hashOf(eq.toFilterJson()), DspEditor.hashOf(f))
        assertNull(fake.maValidationError(live), "Music Assistant's checks have no band-count limit")
    }

    @Test fun twentyLeftAndTwentyRightWithPerSidePreampWriteAndReadBack() {
        val eq = OurEq(bands(20, "FL") + bands(20, "FR", gain = -2.0), preamp = -1.5, perChannelPreamp = mapOf("FL" to 0.0, "FR" to 1.5))
        svc.applyCorrection(pid, eq, "apply stereo")
        val f = ours(conn.getDsp(pid))
        val b = f["bands"]!!.jsonArray.map { it.jsonObject }
        assertEquals(20, b.count { it["channel"]!!.jsonPrimitive.content == "FL" })
        assertEquals(20, b.count { it["channel"]!!.jsonPrimitive.content == "FR" })
        assertEquals(1.5, f["per_channel_preamp"]!!.jsonObject["FR"]!!.jsonPrimitive.double)
        // dsp.py:96-98: each side's gain is preamp + per_channel_preamp[side]
        assertEquals(-1.5, eq.totalGainDb("FL")); assertEquals(0.0, eq.totalGainDb("FR"))
    }

    @Test fun theMonoHashTextIsUnchangedSoOldFingerprintsStillMatch() {
        val mono = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(1000.0, 1.0, -2.0)))
        // the exact text v0.2.8 to v0.3.0.1 hashed (no per-channel part)
        val old = "preamp=0;63,4,-4.5,peak,true,ALL;1000,1,-2,peak,true,ALL;"
        val sha = MessageDigest.getInstance("SHA-256").digest(old.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(sha, DspEditor.hashOf(mono.toFilterJson()))
        // a per-side preamp of 0 is the same filter
        assertEquals(sha, DspEditor.hashOf(mono.copy(perChannelPreamp = mapOf("FL" to 0.0)).toFilterJson()))
        // a real per-side preamp is another filter
        assertNotEquals(sha, DspEditor.hashOf(mono.copy(perChannelPreamp = mapOf("FL" to -1.0)).toFilterJson()))
    }

    @Test fun theSameBandOnTheOtherSideIsAnotherFilter() {
        val l = OurEq(listOf(EqBand(100.0, 2.0, -3.0, channel = "FL")))
        val r = OurEq(listOf(EqBand(100.0, 2.0, -3.0, channel = "FR")))
        assertNotEquals(DspEditor.hashOf(l.toFilterJson()), DspEditor.hashOf(r.toFilterJson()))
        // order of the bands does not matter (sorted set)
        val a = OurEq(bands(3, "FL") + bands(3, "FR")); val b = OurEq(bands(3, "FR") + bands(3, "FL"))
        assertEquals(DspEditor.hashOf(a.toFilterJson()), DspEditor.hashOf(b.toFilterJson()))
    }

    @Test fun moreBandsReplaceTheFilterAndUndoGoesBackStepByStep() {
        val filtersBefore = before["filters"]!!.jsonArray.size
        svc.applyCorrection(pid, OurEq(bands(10)), "apply 10")
        val idx10 = editor.locate(pid, conn.getDsp(pid))!!
        val stereo = OurEq(bands(20, "FL") + bands(20, "FR"), perChannelPreamp = mapOf("FR" to -0.8))
        svc.applyCorrection(pid, stereo, "apply 20+20")
        val live = conn.getDsp(pid)
        assertEquals(idx10, editor.locate(pid, live), "replaced in place")
        assertEquals(filtersBefore + 1, live["filters"]!!.jsonArray.size, "one filter of this app, not two")
        assertEquals(40, ours(live)["bands"]!!.jsonArray.size)
        // undo: back to the 10-band filter, still found as ours
        svc.undo(pid)
        val back = conn.getDsp(pid)
        assertEquals(10, ours(back)["bands"]!!.jsonArray.size)
        // fewer bands again: replaced, not added
        svc.applyCorrection(pid, OurEq(bands(4)), "apply 4")
        assertEquals(filtersBefore + 1, conn.getDsp(pid)["filters"]!!.jsonArray.size)
        svc.undo(pid); svc.undo(pid)
        assertEquals(before["filters"], conn.getDsp(pid)["filters"], "two undos restore the speaker as it was")
        assertNull(editor.locate(pid, conn.getDsp(pid)))
    }

    @Test fun maRulesRefuseWhatMaWouldRefuse() {
        val bad = OurEq(listOf(EqBand(100.0, 200.0, -3.0)))
        assertThrows(Exception::class.java) { svc.applyCorrection(pid, bad, "bad q") }
        assertEquals(before, fake.dsp[pid], "nothing stored")
        assertThrows(IllegalArgumentException::class.java) { OurEq(emptyList(), perChannelPreamp = mapOf("ALL" to 1.0)) }
    }

    @Test fun applyWithConditionsSetsHighPassAndOtherEqInOneWrite() {
        val saves0 = fake.commandsReceived("config/players/dsp/save").size
        val hp = HighPass(24, 40.0)
        val r = svc.applyCorrectionWithConditions(pid, OurEq(bands(6)), hp, OtherEqMode.OFF, "apply with conditions")
        assertEquals(saves0 + 1, fake.commandsReceived("config/players/dsp/save").size, "one write")
        val live = conn.getDsp(pid)
        assertEquals(hp, editor.ourHighPass(pid, live))
        assertEquals(0, editor.otherEqFilters(pid, live).count { it.enabled }, "other EQ switched off")
        val hpAt = editor.locateHp(pid, live)!!; val eqAt = editor.locate(pid, live)!!
        assertEquals(hpAt + 1, eqAt, "the correction sits right after the app's high-pass")
        assertNotNull(r.snapshot)
        svc.undo(pid)
        assertEquals(before["filters"], conn.getDsp(pid)["filters"], "one undo restores everything")
    }

    @Test fun outputChannelsIsReadFromThePlayerConfig() {
        assertEquals("stereo", PlayerChannels.fromConfig(FakeMaServer.playerConfig(pid)))
        assertEquals("mono", PlayerChannels.fromConfig(FakeMaServer.playerConfig(pid, outputChannels = "mono")))
        assertNull(PlayerChannels.fromConfig(FakeMaServer.playerConfig(pid, outputChannels = null)))
        assertTrue(PlayerChannels.isStereo(null)); assertFalse(PlayerChannels.isStereo("left"))
    }
}
