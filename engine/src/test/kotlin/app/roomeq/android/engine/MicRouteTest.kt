package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.OtherEqMode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A capture is recorded from the chosen microphone or thrown away: the phone is faked to switch inputs before, during and between
 * captures. Nothing is repeated by itself, and the same mic back under a new id records again after the user starts again.
 */
@Timeout(180)
class MicRouteTest {
    private val pid = "up_test1"
    private val usb = InputDeviceId(5, "Meter mic", "USB_DEVICE", true)
    private val phone = InputDeviceId(1, "Phone", "BUILTIN_MIC", false)
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
    private val events: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())
    /** Runs on every line the engine reports. */
    private var onLine: (String) -> Unit = {}
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private lateinit var room: FakeRoom
    private lateinit var mic: MicInput
    private lateinit var dsp: DspService
    private lateinit var editor: DspEditor
    private lateinit var engine: MeasurementEngine

    /** The simulated room's microphone, as the phone names it. */
    private inner class MicInput(simulated: FakeRoom) : AudioInput by simulated {
        @Volatile var want = usb
        @Volatile var from: InputDeviceId? = usb
        @Volatile var connected = true
        /** What [recover] opens; null: the mic is not there. */
        var back: InputDeviceId? = null
        var recoveries = 0
        /** Runs at each look at the routed input, before the answer. */
        var onLook: () -> Unit = {}
        override val device: InputDeviceId? get() = from ?: want
        override val chosen: InputDeviceId get() = want
        override val chosenConnected: Boolean get() = connected
        override val routed: InputDeviceId? get() { onLook(); return from }
        override fun recover(): Boolean {
            val now = back ?: return false
            recoveries++; want = now; from = now; connected = true
            return true
        }
    }

    @BeforeEach fun up() {
        fake = FakeMaServer()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 32, powered = true)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000)
        room = FakeRoom(fake, pid, stimuli, seed = 5)
        mic = MicInput(room)
        editor = DspEditor(InMemoryFingerprintStore())
        dsp = DspService(conn, editor, InMemorySnapshotStore())
        engine = MeasurementEngine(conn, dsp, editor, mic, stimuli, room, { RoomPlayer(MaStimulusPlayer(conn, it), room) }, { events += it; onLine(it) })
        engine.onWaitingForReady = { engine.ready() }   // an unexpected failed analysis must not hang a test
    }

    @AfterEach fun down() { engine.cancel(); conn.close(); fake.stop() }

    private fun prepare() { engine.prepare(pid, MeasureKind.RAW, 0, otherEq = OtherEqMode.KEEP) }
    private fun spot(n: Int = 3, compression: Boolean = false) = engine.measureSpot(pid, "Spot 1", true, n, null, 100, compressionCheck = compression)
    private fun lost(body: () -> Unit) = assertThrows(MicLostException::class.java) { body() }
    private fun lines() = events.toList()
    private fun noRepeat() = assertTrue(lines().none { it.startsWith("Redo") || it.startsWith("Discarding") }, lines().toString())
    private fun stops() = fake.commandsReceived("player_queues/stop").size

    @Test fun `a switch before a sweep stops before any sound`() {
        prepare()
        mic.from = phone
        val e = lost { spot() }
        assertEquals(0, room.plays)
        assertTrue("Meter mic (USB)" in e.message!! && "Plug it back in" in e.message!!, e.message)
    }

    @Test fun `a switch during a sweep stops the sound and nothing is repeated`() {
        prepare()
        mic.onLook = { if (room.plays == 2) mic.from = phone }
        val before = stops()
        lost { spot() }
        assertEquals(2, room.plays, "no third sweep and no repeat")
        assertEquals(before + 2, stops(), "each sweep's sound was stopped")
        assertTrue(lines().count { it.startsWith("Capture done") } == 1, "the second sweep did not record to its end: ${lines()}")
        noRepeat()
    }

    @Test fun `a switch between two sweeps starts no further sweep`() {
        prepare()
        onLine = { if ("nudge the mic" in it) mic.from = phone }
        lost { spot() }
        assertEquals(1, room.plays)
        noRepeat()
    }

    @Test fun `a switch as the recording ends throws it away`() {
        prepare()
        onLine = { if (it.startsWith("Capture done")) mic.from = phone }
        lost { spot(1) }
        assertEquals(1, room.plays)
        assertTrue(lines().none { "analyzing sweep" in it }, lines().toString())
    }

    @Test fun `a switch in the compression check stops the spot`() {
        prepare()
        mic.onLook = { if (room.plays == 2) mic.from = phone }
        lost { spot(compression = true) }
        assertEquals(2, room.plays, "1b was running, 1c never started")
        noRepeat()
    }

    @Test fun `a switch during the wait for Ready stops before the repeat`() {
        prepare()
        var failed = false
        engine.beforeAnalysis = { label -> if (label == "2" && !failed) { failed = true; throw IllegalStateException("no usable impulse response") } }
        var playsAtWait = -1
        engine.onWaitingForReady = { playsAtWait = room.plays; mic.from = phone; assertTrue(engine.ready()) }
        lost { spot() }
        assertEquals(playsAtWait, room.plays)
    }

    @Test fun `a mic unplugged during the wait for Ready says so instead of the reopen error`() {
        prepare()
        var failed = false
        engine.beforeAnalysis = { label -> if (label == "2" && !failed) { failed = true; throw IllegalStateException("no usable impulse response") } }
        room.reopenFails = MicReopenException("The microphone is not there any more after the wait.")
        engine.onWaitingForReady = { mic.connected = false; mic.from = null; assertTrue(engine.ready()) }
        lost { spot() }
    }

    @Test fun `a moving-mic capture that switched is not counted as cut short`() {
        prepare()
        room.behaviours += FakeRoom.Behaviour(onPlay = 1, act = FakeRoom.Act.PAUSE, atSec = 8.0)
        // the level drops (as it would on another input) and the switch shows up just as the capture gives up
        onLine = { if ("the test sound stopped after" in it) mic.from = phone }
        lost { engine.measureMovingMic(pid, "Spot 1", true, 30.0, null) }
        assertEquals(1, room.plays, "no automatic repeat")
        noRepeat()
    }

    @Test fun `a switch in the middle of a moving-mic capture stops it`() {
        prepare()
        var looks = 0
        mic.onLook = { if (room.plays == 1 && ++looks == 20) mic.from = phone }
        lost { engine.measureMovingMic(pid, "Spot 1", true, 30.0, null) }
        assertEquals(1, room.plays)
        assertTrue(lines().none { it.startsWith("Capture done") }, lines().toString())
        noRepeat()
    }

    @Test fun `a phone that never names its input measures as before and says so once`() {
        prepare()
        mic.from = null
        spot(2)
        assertEquals(2, room.plays)
        assertEquals(1, lines().count { "does not say which input" in it }, lines().toString())
    }

    @Test fun `a phone that never names its input still loses a mic that is not listed`() {
        prepare()
        mic.from = null
        mic.onLook = { if (room.plays == 1) mic.connected = false }
        lost { spot() }
        assertEquals(1, room.plays)
    }

    @Test fun `a phone that named the mic and then names none has lost it`() {
        prepare()
        mic.onLook = { if (room.plays == 2) mic.from = null }
        lost { spot() }
        assertEquals(2, room.plays)
        noRepeat()
    }

    @Test fun `the same mic under a new id records again once the user starts again`() {
        prepare()
        engine.recoverMic()
        mic.back = usb
        engine.recoverMic()
        assertEquals(0, mic.recoveries, "nothing was lost: the recording is left as it is")

        mic.back = null
        mic.from = phone; mic.connected = false
        lost { spot(1) }
        engine.recoverMic()
        lost { spot(1) }   // still not there

        mic.back = usb.copy(id = 9)
        engine.recoverMic()
        assertEquals(1, mic.recoveries)
        spot(1)
        assertEquals(1, room.plays)
    }

    @Test fun `a switch in a refine pass keeps nothing of the new pass and the earlier one stays`(@TempDir dir: File) {
        fake.queueProvider = { QueueFixtures.queue(dsp = fake.dsp[pid]) }
        val flow = RefineFlow(conn, engine, dsp, editor)
        val settings = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT, sweepsPerSpot = 1, nudgePauseMs = 100, combineMode = CombineMode.SEAT, otherEq = OtherEqMode.OFF, highPass = null)
        val session = SavedSession(FileSessionStore.newId(1_000, pid), 1_000, 1_000, "v0.2.9-test", 19, pid, "Living Room", "32", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings)
        val rec = SessionRecorder(FileSessionStore(dir), session, { 5_000L })
        engine.confirmSession(engine.preflight(pid))
        engine.prepare(pid, MeasureKind.RAW, 0, chainConfirmed = true, otherEq = OtherEqMode.OFF)
        rec.update { it.otherEqState = engine.sessionOtherEq }
        for (i in 0 until 2) {
            room.position = i
            rec.addPosition(engine.measureSpot(pid, "Spot ${i + 1}", i == 0, 1, null, 100))
        }
        val curve = session.addCurve(settings, 2_000)
        rec.addFit(FitParams(settings, listOf(0, 1)), SessionMath.fit(SessionMath.combine(session.positions, settings), settings, null), curve.id)
        val first = flow.measurePass(session, curve.id, chainConfirmed = true, settleMs = 0, beforeSpot = { i, _ -> room.position = i })
        val pass = flow.recordPass(session, curve.id, first.positions, 6_000, first.appliedBands, rec, appliedEq = first.appliedEq)
        val kept = session.passes.filter { it.curveId == curve.id }.map { it.id }
        assertEquals(listOf(pass.id), kept)

        val plays = room.plays
        mic.onLook = { if (room.plays == plays + 2) mic.from = phone }
        lost { flow.measurePass(session, curve.id, chainConfirmed = true, settleMs = 0, beforeSpot = { i, _ -> room.position = i }, replaces = pass.id) }
        assertEquals(plays + 2, room.plays, "the second spot was running and is not repeated")
        assertEquals(kept, session.passes.filter { it.curveId == curve.id }.map { it.id })
    }
}
