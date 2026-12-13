package app.roomeq.android.ma

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * v0.2.2: an undo brings back a config AND the record of which filter in it is this app's. Without that, "apply, refine apply,
 * undo" left the restored filter unrecognised: a raw measurement left it on and the next Apply added a second filter.
 * Real MaClient over TLS against the fake MA server.
 */
class UndoOwnershipTest {
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val events = CopyOnWriteArrayList<String>()
    private var store = InMemoryFingerprintStore()
    private var snapshots: SnapshotStore = InMemorySnapshotStore()
    private val pid = "up4e"
    private val before = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)

    private val eqA = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")), preamp = 0.0)
    private val eqB = OurEq(listOf(EqBand(60.0, 3.0, -5.0), EqBand(130.0, 2.0, 1.0)), preamp = 0.0)
    private val eqC = OurEq(listOf(EqBand(45.0, 2.0, -3.0)), preamp = 0.0)

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50)
        fake.dsp[pid] = before
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000, onEvent = { events += "conn: $it" })
        conn.connected()
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun editor() = DspEditor(store)
    private fun svc(ed: DspEditor = editor()) = DspService(conn, ed, snapshots, onEvent = { events += it })
    private fun filters(c: JsonObject) = c["filters"]!!.jsonArray
    private fun live() = fake.dsp.getValue(pid)
    private fun parametric(c: JsonObject) = filters(c).map { it.jsonObject }.filter { it["type"]!!.jsonPrimitive.content == "parametric_eq" }

    /** How many parametric_eq filters of the chain are one this app wrote: the ones whose bands are in [eqs]. */
    private fun appFilters(c: JsonObject, vararg eqs: OurEq): Int {
        val hashes = eqs.map { DspEditor.hashOf(it.toFilterJson()) }.toSet()
        return parametric(c).count { DspEditor.hashOf(it) in hashes }
    }

    @Test fun applyRefineApplyThenUndoFindsTheFirstFilterAgainAndAnotherApplyLeavesExactlyOne() {
        val ed = editor(); val s = svc(ed)
        val chainSize = filters(before).size
        s.applyCorrection(pid, eqA, "apply A")                  // filter inserted
        s.applyCorrection(pid, eqB, "apply B (refine)")         // replaced in place
        assertEquals(chainSize + 1, filters(live()).size)
        assertNotNull(ed.locate(pid, live())); assertEquals(1, appFilters(live(), eqB), "B is ours now")

        s.undo(pid)                                             // back to A

        val idxA = ed.locate(pid, live())
        assertNotNull(idxA, "the restored filter is found as ours again")
        assertEquals(1, appFilters(live(), eqA))
        assertEquals(DspEditor.hashOf(eqA.toFilterJson()), DspEditor.hashOf(filters(live())[idxA!!].jsonObject))
        assertTrue(events.any { it.contains("this app's fit is filter ${idxA + 1} of the restored config again") }, events.toString())

        // a raw measurement switches it off (it is found), the next Apply replaces it in place
        val raw = s.disableOurs(pid)
        assertTrue(raw.edit.changed, "a raw prepare finds and disables it")
        assertEquals(false, filters(live())[idxA].jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean())
        val sizeBefore = filters(live()).size
        val r = s.applyCorrection(pid, eqC, "apply C")
        assertFalse(r.edit.inserted, "replaced, not inserted")
        assertEquals(sizeBefore, filters(live()).size)
        assertEquals(1, appFilters(live(), eqC))
        assertEquals(0, appFilters(live(), eqA, eqB), "no older filter of ours is left")
        assertEquals(chainSize + 1, filters(live()).size, "exactly one filter of ours in the chain")
    }

    @Test fun undoAllTheWayBackLeavesNoAppFilterAndNoFingerprint() {
        val ed = editor(); val s = svc(ed)
        s.applyCorrection(pid, eqA, "apply A")
        s.applyCorrection(pid, eqB, "apply B")
        s.disableOurs(pid)
        s.applyCorrection(pid, eqC, "apply C")
        repeat(4) { assertNotNull(s.undo(pid)) }
        assertNull(s.undo(pid), "nothing left to undo")
        assertTrue(JsonCanon.equivalent(before, live(), setOf("preset_id")), "the original chain is back")
        assertNull(ed.locate(pid, live()))
        assertNull(store.get(pid), "the fingerprint is removed: that config had no filter of ours")
        assertFalse(ed.hasFingerprint(pid))
        assertEquals(0, appFilters(live(), eqA, eqB, eqC))
        // and an Apply now inserts one filter, as on a speaker that was never touched
        val r = s.applyCorrection(pid, eqA, "apply again")
        assertTrue(r.edit.inserted)
        assertEquals(filters(before).size + 1, filters(live()).size)
    }

    @Test fun eachUndoStepRestoresTheOwnershipOfItsOwnConfig() {
        val ed = editor(); val s = svc(ed)
        s.applyCorrection(pid, eqA, "apply A"); val cfgA = live()
        s.applyCorrection(pid, eqB, "apply B"); val cfgB = live()
        s.applyCorrection(pid, eqC, "apply C")
        s.undo(pid)
        assertTrue(JsonCanon.equivalent(cfgB, live(), setOf("preset_id")))
        assertEquals(1, appFilters(live(), eqB)); assertNotNull(ed.locate(pid, live()))
        assertEquals(DspEditor.hashOf(eqB.toFilterJson()), store.get(pid)!!.hash)
        s.undo(pid)
        assertTrue(JsonCanon.equivalent(cfgA, live(), setOf("preset_id")))
        assertEquals(DspEditor.hashOf(eqA.toFilterJson()), store.get(pid)!!.hash)
        s.undo(pid)
        assertNull(store.get(pid))
    }

    @Test fun undoingARawSwitchOffKeepsTheFilterOurs() {
        val ed = editor(); val s = svc(ed)
        s.applyCorrection(pid, eqA, "apply A")
        s.disableOurs(pid)
        s.undo(pid)
        val idx = ed.locate(pid, live())
        assertNotNull(idx)
        assertEquals(true, filters(live())[idx!!].jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean(), "switched back on")
        assertEquals(DspEditor.hashOf(eqA.toFilterJson()), store.get(pid)!!.hash)
    }

    @Test fun theSnapshotRecordsTheOwnershipThatWasValidForItsConfig() {
        val s = svc()
        s.applyCorrection(pid, eqA, "apply A")
        val s1 = snapshots.last(pid)!!
        assertTrue(s1.ownershipKnown); assertNull(s1.fingerprint, "before the first apply there was no filter of ours")
        val idxA = editor().locate(pid, live())!!
        s.applyCorrection(pid, eqB, "apply B")
        val s2 = snapshots.last(pid)!!
        assertTrue(s2.ownershipKnown)
        assertEquals(OurFingerprint(pid, idxA, DspEditor.hashOf(eqA.toFilterJson())), s2.fingerprint)
    }

    @Test fun aSuccessfulUndoClearsAPendingRecord() {
        val ed = editor(); val s = svc(ed)
        s.applyCorrection(pid, eqA, "apply A")
        store.putPending(OurFingerprint(pid, 1, "ab".repeat(32)))              // an unconfirmed save from before
        s.undo(pid)
        assertNull(store.getPending(pid))
    }

    @Test fun anUndoThatFailsLeavesTheOwnershipAndTheEntryAlone() {
        val ed = editor(); val s = svc(ed)
        s.applyCorrection(pid, eqA, "apply A")
        s.applyCorrection(pid, eqB, "apply B")
        val fpBefore = store.get(pid)
        store.putPending(OurFingerprint(pid, 1, "cd".repeat(32)))
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.Error(7, "boom"))
        assertThrows(MaCommandException::class.java) { s.undo(pid) }
        assertEquals(fpBefore, store.get(pid))
        assertNotNull(store.getPending(pid), "only a successful undo voids it")
        assertEquals("apply B", snapshots.last(pid)!!.label, "the entry is still there")
    }

    // ------------------------------------------------------------------ undo entries saved by v0.2.1 (no ownership recorded)

    /** What v0.2.1 pushed: the config and nothing about ownership. */
    private class LegacyStore(private val inner: SnapshotStore = InMemorySnapshotStore()) : SnapshotStore {
        override fun push(s: DspSnapshot) = inner.push(s.copy(fingerprint = null, ownershipKnown = false))
        override fun last(playerId: String) = inner.last(playerId)
        override fun pop(playerId: String) = inner.pop(playerId)
        override fun replaceLast(s: DspSnapshot) = inner.replaceLast(s.copy(fingerprint = null, ownershipKnown = false))
    }

    @Test fun anEntryFromV021AdoptsTheFilterWhoseHashThisAppCommitted() {
        snapshots = LegacyStore()
        val ed = editor(); val s = svc(ed)
        s.applyCorrection(pid, eqA, "apply A")
        s.applyCorrection(pid, eqB, "apply B")
        assertFalse(snapshots.last(pid)!!.ownershipKnown)
        s.undo(pid)                                            // A is back; the entry says nothing about it
        val idx = ed.locate(pid, live())
        assertNotNull(idx, "adopted by its hash from the committed history")
        assertEquals(DspEditor.hashOf(eqA.toFilterJson()), DspEditor.hashOf(filters(live())[idx!!].jsonObject))
        assertTrue(events.any { it.contains("recognized as filter ${idx + 1}") }, events.toString())
        assertEquals(1, appFilters(live(), eqA))
    }

    @Test fun anEntryFromV021WithNoKnownFilterLeavesTheStoredFingerprintAlone() {
        snapshots = LegacyStore()
        // a config of the speaker that holds a parametric_eq this app wrote, then forgot (a fresh install: history empty)
        svc().applyCorrection(pid, eqA, "apply A")
        store = InMemoryFingerprintStore()
        val ed2 = editor(); val s2 = svc(ed2)
        s2.applyCorrection(pid, eqB, "apply B")                // inserts a second filter: A was not recognised (as before the fix)
        val fp = store.get(pid)
        s2.undo(pid)
        assertEquals(fp, store.get(pid), "nothing matched: untouched")
        assertTrue(events.any { it.contains("has no record of which filter is this app's") }, events.toString())
    }

    @Test fun anEntryFromV021StillClearsAPendingRecord() {
        snapshots = LegacyStore()
        val s = svc()
        s.applyCorrection(pid, eqA, "apply A")
        store.putPending(OurFingerprint(pid, 2, "ef".repeat(32)))
        s.undo(pid)
        assertNull(store.getPending(pid))
        assertNull(editor().locate(pid, live()), "A was never in the config before apply A")
    }
}
