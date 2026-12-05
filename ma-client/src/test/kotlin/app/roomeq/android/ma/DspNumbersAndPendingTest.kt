package app.roomeq.android.ma

import kotlinx.serialization.json.JsonArray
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
 * Music Assistant returns the numbers it was sent in its own text form, and a save whose read-back is lost must not be forgotten.
 * Real MaClient over TLS against the fake MA server; the fake returns numbers in other text forms ([FakeMaServer.NumberStyle])
 * and can lose answers.
 */
class DspNumbersAndPendingTest {
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val events = CopyOnWriteArrayList<String>()
    private val store = InMemoryFingerprintStore()
    private val snapshots = InMemorySnapshotStore()
    private val pid = "up4e"
    private val before = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)

    // 1.0E-4 and 30.0 are the forms that differ between Kotlin/ART and Python; 0.1 has a 17-digit form
    private val ours = OurEq(
        listOf(EqBand(63.0, 4.0, -4.5), EqBand(30.0, 0.7, 1.0E-4, "peak"), EqBand(8000.0, 0.1, -2.0, "high_shelf")),
        preamp = 0.0,
    )
    private val other = OurEq(listOf(EqBand(60.0, 3.0, -5.0), EqBand(130.0, 2.0, 1.0)), preamp = 0.0)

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
    private fun saves() = fake.commandsReceived("config/players/dsp/save")

    // ------------------------------------------------------------------ A1: numbers as numbers

    @Test fun theHashIsTheSameForTheSameNumbersInAnyTextForm() {
        val a = FakeMaServer.obj("""{"enabled":true,"preamp":-1.0,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":30.0,"q":0.1,"gain":1.0E-4,"type":"peak","enabled":true,"channel":"ALL"}]}""")
        val b = FakeMaServer.obj("""{"enabled":true,"preamp":-1,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":30,"q":0.10000000000000001,"gain":0.0001,"type":"peak","enabled":true,"channel":"ALL"}]}""")
        val c = FakeMaServer.obj("""{"enabled":false,"preamp":-1.0E0,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":3.0E1,"q":1.0E-1,"gain":1.0E-04,"type":"peak","enabled":true,"channel":"ALL"}]}""")
        assertEquals(DspEditor.hashOf(a), DspEditor.hashOf(b))
        assertEquals(DspEditor.hashOf(a), DspEditor.hashOf(c), "the filter's own enabled flag is not part of the hash")
        // a real change is still a different filter
        val d = FakeMaServer.obj("""{"enabled":true,"preamp":-1.0,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":30.0,"q":0.1,"gain":0.0101,"type":"peak","enabled":true,"channel":"ALL"}]}""")
        assertNotEquals(DspEditor.hashOf(a), DspEditor.hashOf(d))
    }

    @Test fun aFingerprintFromV020IsStillFound() {
        val live = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        val ed = DspEditor(store)
        val withOurs = ed.withOurs(pid, live, ours)
        val f = filters(withOurs.updated)[withOurs.filterIndex!!].jsonObject
        store.put(OurFingerprint(pid, withOurs.filterIndex!!, DspEditor.legacyHashOf(f)))   // what v0.2.0 stored
        assertEquals(withOurs.filterIndex, ed.locate(pid, withOurs.updated))
    }

    private fun applyThenReadBackInStyle(style: FakeMaServer.NumberStyle) {
        fake.numberStyle = style
        val ed = editor(); val s = svc(ed)
        val r = s.applyCorrection(pid, ours)                       // save, read back in MA's number text, verify
        assertTrue(r.edit.inserted)
        assertEquals(1, saves().size)
        assertNotNull(store.get(pid), "the fingerprint was stored after the read-back")
        assertNull(store.getPending(pid))
        val live = conn.getDsp(pid)                                // what the app reads later, in MA's number text
        assertEquals(1, ed.locate(pid, live), "ours is found again")
        // a second apply replaces it in place, not a second filter
        val r2 = s.applyCorrection(pid, other, "second")
        assertFalse(r2.edit.inserted)
        assertEquals(3, filters(fake.dsp.getValue(pid)).size)
        // raw measurement switches only ours off, found by hash
        val raw = s.disableOurs(pid)
        assertTrue(raw.edit.changed)
        assertEquals(false, filters(fake.dsp.getValue(pid))[1].jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean())
        // and undo walks back
        s.undo(pid); s.undo(pid); s.undo(pid)
        assertTrue(JsonCanon.equivalent(before, fake.dsp.getValue(pid), setOf("preset_id")))
    }

    @Test fun applyVerifyLocateDisableAndUndoWorkWhenMaReturnsPlainNumbers() = applyThenReadBackInStyle(FakeMaServer.NumberStyle.PLAIN)
    @Test fun applyVerifyLocateDisableAndUndoWorkWhenMaReturnsSeventeenDigitNumbers() = applyThenReadBackInStyle(FakeMaServer.NumberStyle.SEVENTEEN_DIGITS)
    @Test fun applyVerifyLocateDisableAndUndoWorkWhenMaReturnsExponentNumbers() = applyThenReadBackInStyle(FakeMaServer.NumberStyle.EXPONENT)

    @Test fun theReformattedTextReallyDiffersFromWhatWasSent() {
        // guards the tests above: with a text comparison the read-back would have failed
        fake.numberStyle = FakeMaServer.NumberStyle.PLAIN
        svc().applyCorrection(pid, ours)
        val sent = saves().single()["args"]!!.jsonObject["config"]!!.jsonObject
        val back = conn.getDsp(pid)
        assertNotEquals(sent.toString(), back.toString(), "different text")
        assertTrue(back.toString().contains("\"gain\":0.0001"), back.toString())
        assertTrue(sent.toString().contains("1.0E-4"), sent.toString())
        assertTrue(JsonCanon.equivalent(sent, back, setOf("preset_id")), "same numbers")
    }

    @Test fun aRealChangeBySomeHundredthsOfADbIsStillDetected() {
        fake.transformOnSave = { cfg ->           // a server that stores the first band's gain 0.01 dB higher
            val fl = cfg["filters"]!!.jsonArray.toMutableList()
            val f = fl[1].jsonObject
            val bands = f["bands"]!!.jsonArray.toMutableList()
            val b0 = bands[0].jsonObject
            bands[0] = JsonObject(b0.toMutableMap().apply { put("gain", JsonPrimitive(b0["gain"]!!.jsonPrimitive.content.toDouble() + 0.01)) })
            fl[1] = JsonObject(f.toMutableMap().apply { put("bands", JsonArray(bands)) })
            JsonObject(cfg.toMutableMap().apply { put("filters", JsonArray(fl)) })
        }
        val e = assertThrows(MaException::class.java) { svc().applyCorrection(pid, ours) }
        assertTrue(e.message!!.contains("read-back"), e.message)
    }

    @Test fun aDifferenceInADifferentFilterOfTheChainIsDetectedToo() {
        fake.numberStyle = FakeMaServer.NumberStyle.PLAIN
        fake.transformOnSave = { cfg ->           // the speaker's own limiter ceiling changed by the server
            val fl = cfg["filters"]!!.jsonArray.toMutableList()
            val i = fl.indexOfLast { it.jsonObject["type"]!!.jsonPrimitive.content == "safety_limiter" }
            fl[i] = JsonObject(fl[i].jsonObject.toMutableMap().apply { put("ceiling", JsonPrimitive(-0.5)) })
            JsonObject(cfg.toMutableMap().apply { put("filters", JsonArray(fl)) })
        }
        assertThrows(MaException::class.java) { svc().applyCorrection(pid, ours) }
    }

    // ------------------------------------------------------------------ A2: a pending apply

    /** A read-back that is lost: the live read before the save works, the read-back and the follow-up read fail. */
    private fun loseTheReadBack() {
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Pass, times = 1)
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Error(7, "boom"), times = 2)
    }

    @Test fun thePendingFingerprintIsOnDiskBeforeTheSaveLeaves() {
        val pendingAtSave = java.util.concurrent.atomic.AtomicReference<OurFingerprint?>(null)
        fake.onReceive = { cmd, _ -> if (cmd == "config/players/dsp/save") pendingAtSave.set(store.getPending(pid)) }
        svc().applyCorrection(pid, ours)
        assertNotNull(pendingAtSave.get(), "the record existed when the save arrived at the server")
        assertNull(store.getPending(pid), "and was promoted after the confirmed read-back")
        assertEquals(pendingAtSave.get()!!.hash, store.get(pid)!!.hash)
    }

    @Test fun aSaveThatLandedWhoseReadBackWasLostIsFoundOnTheNextReadAndNeverGetsASecondFilter() {
        loseTheReadBack()
        assertThrows(MaCommandException::class.java) { svc().applyCorrection(pid, ours) }
        assertEquals(3, filters(fake.dsp.getValue(pid)).size, "it had landed")
        val pending = store.getPending(pid)
        assertNotNull(pending, "nothing could confirm it, the record is kept")
        assertNull(store.get(pid))

        // the app is restarted: new editor and service over the same persistent store; the next read of that speaker settles it
        val ed2 = editor()
        val live = conn.getDsp(pid)
        assertEquals(PendingOutcome.COMMITTED, ed2.resolvePending(pid, live))
        assertNull(store.getPending(pid))
        assertEquals(1, store.get(pid)!!.filterIndex)
        assertEquals(1, ed2.locate(pid, live))

        // and the next Apply replaces it in place
        val r = svc(ed2).applyCorrection(pid, other, "next apply")
        assertFalse(r.edit.inserted, "no second app filter")
        assertEquals(3, filters(fake.dsp.getValue(pid)).size)
    }

    @Test fun theNextLocateSettlesAPendingRecordBeforeAnythingElse() {
        loseTheReadBack()
        assertThrows(MaCommandException::class.java) { svc().applyCorrection(pid, ours) }
        // no explicit resolve: locate (used by withOurs, withoutOurs, presetConfig and every caller) does it
        val ed2 = editor()
        assertEquals(1, ed2.locate(pid, conn.getDsp(pid)))
        assertNull(store.getPending(pid))
        // and disableOurs finds it
        val raw = svc(ed2).disableOurs(pid)
        assertTrue(raw.edit.changed)
    }

    @Test fun aSaveThatDidNotLandIsDroppedAndTheNextApplyInsertsExactlyOneFilter() {
        // the save fails and the config cannot be read afterwards: the record stays
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.Error(7, "boom"))
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Pass, times = 1)
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Error(7, "boom"), times = 1)
        assertThrows(MaCommandException::class.java) { svc().applyCorrection(pid, ours) }
        assertNotNull(store.getPending(pid))
        assertEquals(2, filters(fake.dsp.getValue(pid)).size, "nothing landed")

        val ed2 = editor()
        assertEquals(PendingOutcome.DROPPED, ed2.resolvePending(pid, conn.getDsp(pid)))
        assertNull(store.getPending(pid))
        assertNull(store.get(pid))
        assertNull(ed2.locate(pid, conn.getDsp(pid)))

        val r = svc(ed2).applyCorrection(pid, ours)
        assertTrue(r.edit.inserted)
        assertEquals(3, filters(fake.dsp.getValue(pid)).size, "exactly one app filter")
    }

    @Test fun aLocateOnAConfigThatMayBeOlderThanTheSaveLeavesThePendingRecordAlone() {
        store.putPending(OurFingerprint(pid, 1, "0".repeat(64)))
        val ed = editor()
        assertNull(ed.locate(pid, before, resolve = false))
        assertNotNull(store.getPending(pid), "a config read before the save must not drop it")
        assertNull(ed.locate(pid, before))
        assertNull(store.getPending(pid))
    }

    @Test fun aFailedSaveDoesNotSettleThePendingRecordItselfEvenWhenTheConfigIsReadable() {
        // a frame sent before the failure can still land after the read that follows it: only the next locate settles the record
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.Error(7, "boom"))
        assertThrows(MaCommandException::class.java) { svc().applyCorrection(pid, ours) }
        assertNotNull(store.getPending(pid))
        assertNull(editor().locate(pid, conn.getDsp(pid)))
        assertNull(store.getPending(pid))
    }

    @Test fun aPendingRecordWhoseFilterIsNotOnTheSpeakerIsDroppedByTheNextLocate() {
        store.putPending(OurFingerprint(pid, 1, "0".repeat(64)))     // a save that never landed
        val ed = editor()
        assertNull(ed.locate(pid, before))                           // read from the speaker: no such filter
        assertNull(store.getPending(pid))
    }

    @Test fun aReplaceThatLandedWhoseReadBackWasLostKeepsTheNewFilterNotTheOldOne() {
        val s1 = svc()
        s1.applyCorrection(pid, ours)                                // committed
        val oldHash = store.get(pid)!!.hash
        loseTheReadBack()
        assertThrows(MaCommandException::class.java) { svc().applyCorrection(pid, other, "replace") }
        assertNotNull(store.getPending(pid))
        val ed2 = editor()
        val live = conn.getDsp(pid)
        assertEquals(1, ed2.locate(pid, live))
        assertNotEquals(oldHash, store.get(pid)!!.hash, "the fingerprint is the new filter's")
        assertEquals(3, filters(live).size)
    }

    @Test fun aReplaceThatDidNotLandKeepsTheOldFingerprint() {
        svc().applyCorrection(pid, ours)
        val oldHash = store.get(pid)!!.hash
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.Error(7, "boom"))
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Pass, times = 1)
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Error(7, "boom"), times = 1)
        assertThrows(MaCommandException::class.java) { svc().applyCorrection(pid, other, "replace") }
        val ed2 = editor()
        assertEquals(1, ed2.locate(pid, conn.getDsp(pid)), "the old filter is still ours")
        assertEquals(oldHash, store.get(pid)!!.hash)
        assertNull(store.getPending(pid))
    }

    @Test fun aSecondDifferentSaveIsRefusedWhileOneIsUnconfirmed() {
        val ed = editor()
        val e1 = ed.withOurs(pid, before, ours)
        ed.markPending(e1)
        val e2 = ed.withOurs(pid, before, other)
        // withOurs resolves first: the first record is not in `before` (it never landed) and is dropped, so a second one is allowed...
        assertNull(store.getPending(pid))
        ed.markPending(e2)
        // ...but a record that is still unresolved blocks a different one
        val e3 = DspEdit(e1.updated, before, 1, OurFingerprint(pid, 1, "f".repeat(64)), true, false, true)
        val ex = assertThrows(IllegalStateException::class.java) { ed.markPending(e3) }
        assertTrue(ex.message!!.contains("not confirmed yet"), ex.message)
    }

    @Test fun switchingOursOffNeedsNoPendingRecord() {
        svc().applyCorrection(pid, ours)
        svc().disableOurs(pid)
        assertNull(store.getPending(pid))
    }

    // ------------------------------------------------------------------ A3: band types we do not know

    @Test fun aFilterEditedToHoldAnUnknownBandTypeIsNotOursAndIsLeftAlone() {
        val ed = editor()
        val e1 = ed.withOurs(pid, before, ours); ed.commit(e1)
        // the user adds a band of a type this app has never heard of to our filter in the Music Assistant UI
        val fl = e1.updated["filters"]!!.jsonArray.toMutableList()
        val f = fl[1].jsonObject
        val bands = f["bands"]!!.jsonArray.toMutableList()
        bands += FakeMaServer.obj("""{"frequency":1000.0,"q":1.0,"gain":0.0,"type":"band_pass","enabled":true,"channel":"ALL"}""")
        fl[1] = JsonObject(f.toMutableMap().apply { put("bands", JsonArray(bands)) })
        val edited = JsonObject(e1.updated.toMutableMap().apply { put("filters", JsonArray(fl)) })
        assertNull(ed.locate(pid, edited), "an edited filter counts as absent")
        assertTrue(ed.hasFingerprint(pid), "but the app knows it once wrote one (for the message)")
        val e2 = ed.withOurs(pid, edited, other)
        assertTrue(e2.inserted)
        assertEquals(fl[1].toString(), e2.updated["filters"]!!.jsonArray[1].toString(), "the edited filter is untouched")
        assertEquals(4, e2.updated["filters"]!!.jsonArray.size)
    }
}
