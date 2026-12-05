package app.roomeq.android.ma

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A DSP save whose answer was lost must never be sent again blindly: the server may have applied it. The service reconnects,
 * reads the config and compares before it decides.
 */
class DspServiceReconnectTest {
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val events = CopyOnWriteArrayList<String>()
    private val ours = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")), preamp = -1.0)
    private val before = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players["up4e"] = FakeMaServer.player("up4e", "Living Room", volume = 50)
        fake.dsp["up4e"] = before
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000, onEvent = { events += "conn: $it" })
        conn.connected()
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private val store = InMemorySnapshotStore()
    private fun svc() = DspService(conn, DspEditor(), store, onEvent = { events += it })
    private fun saves() = fake.commandsReceived("config/players/dsp/save")
    private fun filters(c: JsonObject) = c["filters"]!!.jsonArray

    @Test fun aLostAnswerToAnAppliedSaveIsNotRepeated() {
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.ApplyThenSilent)
        val r = svc().applyCorrection("up4e", ours)
        assertEquals(1, saves().size, "the save must be sent exactly once")
        assertEquals(3, filters(fake.dsp.getValue("up4e")).size, "and it had been applied")
        assertNotNull(r.snapshot)
        assertTrue(events.any { it.contains("the save had been applied; not repeating it") }, events.toString())
        assertEquals(2, fake.authCount.get(), "the service reconnected to look")
    }

    @Test fun aSaveThatNeverArrivedIsRepeatedOnceAfterReadingTheUnchangedConfig() {
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.Silent)
        svc().applyCorrection("up4e", ours)
        assertEquals(2, saves().size)
        assertEquals(3, filters(fake.dsp.getValue("up4e")).size)
        assertTrue(events.any { it.contains("the save had not been applied (config unchanged); repeating it once") }, events.toString())
    }

    @Test fun aSaveWhoseConfigWasChangedByAnotherPartyMeanwhileIsNotRepeated() {
        val other = JsonObject(before.toMutableMap().apply { put("input_gain", kotlinx.serialization.json.JsonPrimitive(-6.0)) })
        fake.onReceive = { cmd, _ -> if (cmd == "config/players/dsp/save") fake.dsp["up4e"] = other }
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.Silent)
        val e = assertThrows(MaException::class.java) { svc().applyCorrection("up4e", ours) }
        assertTrue(e.message!!.contains("neither the old nor the new one"), e.message)
        assertEquals(1, saves().size, "never overwrite what somebody else changed")
        assertEquals(other, fake.dsp.getValue("up4e"))
    }

    @Test fun aConnectionDropDuringTheSaveIsHandledLikeALostAnswer() {
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.DropConnection)
        svc().applyCorrection("up4e", ours)
        assertEquals(2, saves().size, "dropped on arrival: nothing was applied, so one repeat")
        assertEquals(3, filters(fake.dsp.getValue("up4e")).size)
    }

    @Test fun undoAfterALostAnswerIsNotRepeatedEither() {
        val s = svc()
        s.applyCorrection("up4e", ours)
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.ApplyThenSilent)
        val savesBefore = saves().size
        s.undo("up4e")
        assertEquals(savesBefore + 1, saves().size)
        assertEquals(before.toString().replace("\"preset_id\":null", ""), fake.dsp.getValue("up4e").toString().replace("\"preset_id\":null", ""))
    }

    @Test fun aLostAnswerToAPresetSaveDoesNotMakeASecondPreset() {
        val s = svc()
        s.applyCorrection("up4e", ours)
        fake.fault("config/dsp_presets/save", FakeMaServer.Fault.ApplyThenSilent)
        val p = s.savePreset("up4e", "Living Room", "Flat")
        assertNotNull(p)
        assertEquals(1, fake.presets.size)
        assertEquals(1, fake.commandsReceived("config/dsp_presets/save").size)
        assertTrue(events.any { it.contains("was saved; not repeating") }, events.toString())
    }

    @Test fun readsAroundTheSaveAreRetriedAfterAReconnect() {
        // the read-back right after the save loses its connection: read again on a new one, same verdict
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Pass, times = 1)
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.DropConnection, times = 1)
        svc().applyCorrection("up4e", ours)
        assertEquals(1, saves().size)
        assertEquals(3, filters(fake.dsp.getValue("up4e")).size)
    }

    @Test fun aSaveThatFailedWithTheConfigUnchangedLeavesNoUndoEntry() {
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.Error(7, "boom"))
        assertThrows(MaCommandException::class.java) { svc().applyCorrection("up4e", ours) }
        assertNull(store.last("up4e"), "a later undo must not pop an entry of a write that never happened")
        assertTrue(events.any { it.contains("config on up4e is unchanged; no undo entry kept") }, events.toString())
        assertEquals(before, fake.dsp.getValue("up4e"))
    }

    @Test fun aWriteThatMayHaveLandedKeepsItsUndoEntry() {
        // the save is applied, its answer is lost, and the read-back fails: the config changed, so the way back stays
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.ApplyThenSilent)
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Pass, times = 2)   // the live read, the re-read after the lost answer
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Error(7, "boom"))   // the read-back
        assertThrows(MaCommandException::class.java) { svc().applyCorrection("up4e", ours) }
        val kept = store.last("up4e")
        assertNotNull(kept)
        assertEquals(before, kept!!.config)
        assertEquals(3, filters(fake.dsp.getValue("up4e")).size, "it had been applied")
        assertTrue(events.any { it.contains("may have changed; the undo entry is kept") }, events.toString())
    }

    @Test fun undoDoesNotSaveWhenTheConfigAlreadyIsTheSnapshot() {
        val s = svc()
        s.applyCorrection("up4e", ours)
        fake.dsp["up4e"] = before                        // somebody already put the old config back
        val saves = saves().size
        val restored = s.undo("up4e")
        assertNotNull(restored)
        assertEquals(saves, saves().size, "no save: it would only restart playback")
        assertNull(store.last("up4e"), "and the entry is gone")
        assertTrue(events.any { it.contains("nothing to restore") }, events.toString())
    }
}
