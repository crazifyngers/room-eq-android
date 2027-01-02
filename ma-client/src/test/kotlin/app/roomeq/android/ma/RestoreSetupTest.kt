package app.roomeq.android.ma

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** [DspService.currentSetup] and [DspService.restoreSetup]: a speaker put back as a whole, however many writes came since. */
class RestoreSetupTest {
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val snapshots: SnapshotStore = InMemorySnapshotStore()
    private val editor = DspEditor(InMemoryFingerprintStore())
    private var now = 0L
    private val pid = "up4e"

    private val eqA = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")), preamp = 0.0)
    private val eqB = OurEq(listOf(EqBand(60.0, 3.0, -5.0), EqBand(130.0, 2.0, 1.0)), preamp = 0.0)

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000)
        conn.connected()
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun svc() = DspService(conn, editor, snapshots, clock = { ++now })
    private fun saves() = fake.commandsReceived("config/players/dsp/save").size
    private fun live() = fake.dsp.getValue(pid)

    @Test fun severalWritesLaterTheWholeSetupIsBackInOneSaveAndTheirUndoEntriesAreGone() {
        val s = svc()
        s.applyCorrection(pid, eqA, "apply A")
        val before = live()
        val setup = s.currentSetup(pid)
        assertFalse(s.writtenSince(setup)); assertFalse(s.changedSince(setup))
        s.disableOurs(pid)
        assertTrue(s.changedSince(setup), "switched off")
        s.applyCorrection(pid, eqB, "apply B")
        assertTrue(s.changedSince(setup), "another EQ of this app in its place")
        val n = saves()

        s.restoreSetup(setup)

        assertEquals(n + 1, saves())
        assertTrue(JsonCanon.equivalent(before, live(), ignoreTopLevelKeys = setOf("preset_id")), live().toString())
        assertEquals("apply A", snapshots.last(pid)?.label)
        assertNotNull(editor.locate(pid, live()))
        assertFalse(s.writtenSince(setup)); assertFalse(s.changedSince(setup))
    }

    @Test fun aSpeakerThatAlreadyHoldsTheSetupIsNotSavedAgain() {
        val s = svc()
        s.applyCorrection(pid, eqA, "apply A")
        val setup = s.currentSetup(pid)
        s.disableOurs(pid)
        s.applyCorrection(pid, eqA, "apply A again")
        assertFalse(s.changedSince(setup), "as it was again")
        val n = saves()

        s.restoreSetup(setup)

        assertEquals(n, saves())
        assertEquals("apply A", snapshots.last(pid)?.label)
    }

    @Test fun aWriteOnASpeakerWhoseFitWasAlreadyOffIsAChangeUntilItIsUndone() {
        val s = svc()
        s.applyCorrection(pid, eqA, "apply A")
        s.disableOurs(pid)
        val setup = s.currentSetup(pid)
        s.applyCorrection(pid, eqB, "apply B")
        assertTrue(s.changedSince(setup))
        s.undo(pid)
        assertFalse(s.changedSince(setup))
    }
}
