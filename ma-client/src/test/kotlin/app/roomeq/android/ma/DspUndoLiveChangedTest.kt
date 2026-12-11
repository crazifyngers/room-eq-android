package app.roomeq.android.ma

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Undo does not silently replace what someone changed in Music Assistant after this app wrote. */
class DspUndoLiveChangedTest {
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val pid = "up4e"
    private val ours = OurEq(listOf(EqBand(63.0, 4.0, -4.5)), preamp = -1.0)
    private val before = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
    private val store = InMemorySnapshotStore()
    private fun svc() = DspService(conn, DspEditor(), store, onEvent = {})

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50)
        fake.dsp[pid] = before
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000); conn.connected()
    }
    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun saves() = fake.commandsReceived("config/players/dsp/save").size

    @Test fun `undo right after apply restores without asking`() {
        val s = svc(); s.applyCorrection(pid, ours)
        assertTrue(s.undoChecked(pid) is UndoResult.Restored)
        assertTrue(JsonCanon.equivalent(before, fake.dsp.getValue(pid), setOf("preset_id")))
    }

    @Test fun `a later change in Music Assistant stops undo until it is forced`() {
        val s = svc(); s.applyCorrection(pid, ours)
        val edited = JsonObject(fake.dsp.getValue(pid).toMutableMap().apply { put("input_gain", JsonPrimitive(-6.0)) })
        fake.dsp[pid] = edited
        val n = saves()
        val r = s.undoChecked(pid)
        assertTrue(r is UndoResult.LiveChanged, r.toString())
        assertTrue((r as UndoResult.LiveChanged).description.contains("input_gain"), r.description)
        assertEquals(n, saves(), "nothing was written")
        assertNotNull(s.lastSnapshot(pid), "the undo entry is kept")
        assertEquals(edited, fake.dsp.getValue(pid))
        assertTrue(s.undoChecked(pid, force = true) is UndoResult.Restored)
        assertTrue(JsonCanon.equivalent(before, fake.dsp.getValue(pid), setOf("preset_id")))
    }

    @Test fun `the plain undo keeps its old behaviour`() {
        val s = svc(); s.applyCorrection(pid, ours)
        fake.dsp[pid] = JsonObject(fake.dsp.getValue(pid).toMutableMap().apply { put("input_gain", JsonPrimitive(-6.0)) })
        assertNotNull(s.undo(pid))
        assertTrue(JsonCanon.equivalent(before, fake.dsp.getValue(pid), setOf("preset_id")))
    }

    @Test fun `an entry without the record of the write is undone as before`() {
        val s = svc(); s.applyCorrection(pid, ours)
        val snap = store.pop(pid)!!; store.push(snap.copy(written = null))
        fake.dsp[pid] = JsonObject(fake.dsp.getValue(pid).toMutableMap().apply { put("input_gain", JsonPrimitive(-6.0)) })
        assertTrue(s.undoChecked(pid) is UndoResult.Restored)
    }

    @Test fun `the record of the write survives the stored form, and an old stored entry reads without it`() {
        val s = svc(); s.applyCorrection(pid, ours)
        val snap = store.last(pid)!!
        assertNotNull(snap.written)
        val back = SnapshotCodec.decode(pid, SnapshotCodec.encode(listOf(snap))).single()
        assertEquals(snap.written, back.written)
        val old = SnapshotCodec.decode(pid, SnapshotCodec.encode(listOf(snap.copy(written = null)))).single()
        assertNull(old.written)
    }

    @Test fun `a gain write of this app after the apply is not a later change`() {
        val s = svc(); s.applyCorrection(pid, ours)
        s.setLevelGain(pid, true, -3.0)
        assertTrue(s.undoChecked(pid) is UndoResult.Restored)
    }

    @Test fun `the plan says when the DSP is off and which filters turn on with it`() {
        fake.dsp[pid] = JsonObject(before.toMutableMap().apply { put("enabled", JsonPrimitive(false)) })
        val plan = svc().planApply(pid, ours)
        assertTrue(plan.dspWasOff)
        assertTrue(plan.othersSwitchedOn.any { it.contains("safety limiter") }, plan.othersSwitchedOn.toString())
        assertEquals(0, saves(), "planning writes nothing")
        fake.dsp[pid] = before
        assertFalse(svc().planApply(pid, ours).dspWasOff)
    }
}
