package app.roomeq.android.ma

import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** The undo entry's record of the last write is updated in ONE store write ([SnapshotStore.replaceLast]), never a pop then a push. */
class SnapshotReplaceLastTest {
    private fun snap(label: String, id: String = "p1") = DspSnapshot(id, label, 1L, JsonObject(emptyMap()))

    @Test fun `replaceLast swaps the newest entry only, and pushes when there is none`() {
        val s = InMemorySnapshotStore()
        s.replaceLast(snap("only"))
        assertEquals("only", s.last("p1")!!.label)
        s.push(snap("second"))
        s.replaceLast(snap("second, updated"))
        assertEquals("second, updated", s.pop("p1")!!.label)
        assertEquals("only", s.pop("p1")!!.label)
        assertNull(s.pop("p1"))
    }

    /** A store that fails the test on a pop or a push after [armed]: the old two-step update would have crashed between them. */
    private class OneWriteStore : SnapshotStore {
        val inner = InMemorySnapshotStore()
        var armed = false
        var replaced = 0
        override fun push(s: DspSnapshot) { check(!armed) { "push while armed" }; inner.push(s) }
        override fun last(playerId: String) = inner.last(playerId)
        override fun pop(playerId: String): DspSnapshot? { check(!armed) { "pop while armed" }; return inner.pop(playerId) }
        override fun replaceLast(s: DspSnapshot) { replaced++; inner.replaceLast(s) }
    }

    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val pid = "up_rl"
    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000); conn.connected()
    }
    @AfterEach fun down() { conn.close(); fake.stop() }

    @Test fun `a gain write after an apply updates the entry with one replaceLast and no pop or push`() {
        val store = OneWriteStore()
        val svc = DspService(conn, DspEditor(InMemoryFingerprintStore()), store, onEvent = {})
        svc.applyCorrection(pid, OurEq(listOf(EqBand(63.0, 4.0, -4.5)), preamp = -1.0))
        val before = store.last(pid)!!.written
        store.armed = true
        svc.setLevelGain(pid, true, -2.0)
        assertEquals(1, store.replaced, "one single-write update")
        assertNotEquals(before, store.last(pid)!!.written, "the entry's record of the last write moved on")
    }
}
