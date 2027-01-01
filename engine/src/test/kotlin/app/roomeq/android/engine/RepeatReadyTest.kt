package app.roomeq.android.engine

import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.OtherEqMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A sweep repeated at the END of a spot (its analysis failed) waits for the user's tap on Ready; every other repeat stays automatic. */
@Timeout(180)
class RepeatReadyTest {
    private val pid = "up_test1"
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
    private val events: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private lateinit var room: FakeRoom
    private lateinit var engine: MeasurementEngine
    /** The labels whose analysis fails, once each. */
    private val failing = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    @BeforeEach fun up() {
        fake = FakeMaServer()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 32, powered = true)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000, onEvent = { events += it })
        room = FakeRoom(fake, pid, stimuli, seed = 5)
        val editor = DspEditor(InMemoryFingerprintStore())
        val dsp = DspService(conn, editor, InMemorySnapshotStore())
        engine = MeasurementEngine(conn, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(conn, it), room) }, { events += it })
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = OtherEqMode.KEEP)
        engine.beforeAnalysis = { label -> if (label in failing) { failing -= label; throw IllegalStateException("no usable impulse response") } }
    }

    @AfterEach fun down() { engine.cancel(); conn.close(); fake.stop() }

    private fun spot(n: Int = 3, pipeline: Boolean = true) = engine.measureSpot(pid, "Spot 2", false, n, null, 100, pipeline = pipeline)
    private fun waits() = events.toList().count { "waiting for Ready before sweep" in it }

    /** [during] runs once inside each wait (on the measuring thread), then the tap. */
    private fun tapAfter(during: () -> Unit = {}) { engine.onWaitingForReady = { during(); assertTrue(engine.ready()) } }

    @Test fun `no repeat starts without the tap, however long the wait, and one tap starts one repeat`() {
        failing += "2"
        val waiting = CountDownLatch(1)
        engine.onWaitingForReady = { waiting.countDown() }
        var result: Result<PositionResult>? = null
        val t = thread { result = runCatching { spot() } }
        assertTrue(waiting.await(60, TimeUnit.SECONDS), events.toString())
        val plays = room.plays
        Thread.sleep(2_000)
        assertTrue(t.isAlive); assertTrue(engine.waitingForReady)
        assertEquals(plays, room.plays, "nothing is played while it waits")
        assertTrue(events.toList().none { "redo sweep" in it }, events.toString())
        assertEquals(1, room.releases, "the mic is closed for the wait"); assertEquals(0, room.reopens)
        assertTrue(engine.ready()); assertFalse(engine.ready(), "a double tap does nothing more")
        t.join(120_000)
        val p = result!!.getOrThrow()
        assertEquals(plays + 1, room.plays, "one tap, one repeat")
        assertEquals(1, room.reopens); assertEquals(1, waits()); assertFalse(engine.waitingForReady); assertFalse(engine.ready())
        assertTrue(events.any { Regex("^Spot 2: Ready tapped after \\d+\u00A0s; hold the mic still, sweep 2 is measured again in 2\u00A0s$").matches(it) }, events.toString())
        assertTrue(events.indexOfFirst { "Ready tapped after" in it } < events.indexOf("Spot 2: redo sweep 2 of 3"))
        assertEquals(3, p.sweeps.size)
        // the record: only the repeated sweep says it waited for the tap
        assertEquals(listOf("2"), p.timing.filter { it.readyTapAfterMs != null }.map { it.sweep.substringBefore(' ') })
    }

    @Test fun `at least 2 s pass between the tap and the next recording, so the tap is not in it`() {
        failing += "2"
        var tappedAt = 0L
        var recordings = 0
        tapAfter { tappedAt = room.nowMs(); recordings = room.starts.size }
        spot()
        assertEquals(recordings + 1, room.starts.size, "the repeat is the one recording after the tap")
        val gap = room.starts.last() - tappedAt
        assertTrue(gap >= 2_000, "recorded $gap ms after the tap")
    }

    @Test fun `two sweeps that failed are two waits and two taps`() {
        failing += listOf("1", "3")
        tapAfter()
        val p = spot()
        assertEquals(2, waits()); assertEquals(5, room.plays)
        assertEquals(2, room.releases); assertEquals(2, room.reopens)
        assertEquals(2, p.timing.count { it.readyTapAfterMs != null })
        assertEquals(3, p.sweeps.size)
    }

    @Test fun `a repeat that fails again ends the spot with no further wait`() {
        engine.beforeAnalysis = { label -> if (label.startsWith("2")) throw IllegalStateException("no usable impulse response") }
        tapAfter()
        val e = assertThrows(IllegalStateException::class.java) { spot() }
        assertTrue(e.message!!.startsWith("Sweep 2 could not be analyzed, twice"), e.message)
        assertEquals(1, waits())
    }

    @Test fun `stop during the wait ends it at once, plays nothing more and opens the mic again`() {
        failing += "2"
        val waiting = CountDownLatch(1)
        engine.onWaitingForReady = { waiting.countDown() }
        var result: Result<PositionResult>? = null
        val t = thread { result = runCatching { spot() } }
        assertTrue(waiting.await(60, TimeUnit.SECONDS), events.toString())
        val plays = room.plays
        engine.cancel()
        t.join(5_000)
        assertFalse(t.isAlive, "the wait did not end")
        assertTrue(result!!.exceptionOrNull() is MeasurementCancelled, "${result!!.exceptionOrNull()}")
        assertEquals(plays, room.plays); assertEquals(1, room.reopens); assertFalse(engine.waitingForReady); assertFalse(engine.ready())
        // the next spot measures as usual
        engine.onWaitingForReady = { }
        engine.preflight(pid)
        assertEquals(3, spot().sweeps.size)
    }

    @Test fun `a mic that cannot be opened after the wait ends the spot with its reason`() {
        failing += "2"
        room.reopenFails = MicReopenException("The microphone is not there any more after the wait.")
        var plays = 0
        engine.onWaitingForReady = { plays = room.plays; engine.ready() }
        assertThrows(MicReopenException::class.java) { spot() }
        assertEquals(plays, room.plays)
    }

    @Test fun `a connection that dropped during the wait is opened again for the repeat`() {
        failing += "2"
        tapAfter { fake.closeAllSockets() }
        val p = spot()
        assertEquals(4, room.plays); assertEquals(3, p.sweeps.size)
    }

    @Test fun `a volume changed during the wait stops the repeat with a plain message`() {
        engine.confirmSession(engine.preflight(pid))
        failing += "2"
        var plays = 0
        tapAfter { plays = room.plays; fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 45, powered = true) }
        val e = assertThrows(SessionVolumeChangedException::class.java) { spot() }
        assertTrue(e.message!!.startsWith("The volume changed from"), e.message)
        assertEquals(plays, room.plays, "nothing is played at another volume")
    }

    @Test fun `a speaker muted during the wait stops the repeat`() {
        failing += "2"
        tapAfter { fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 32, powered = true, muted = true) }
        assertThrows(PreflightBlockedException::class.java) { spot() }
        assertEquals(3, room.plays)
    }

    @Test fun `DSP settings changed during the wait stop the repeat with a plain message`() {
        failing += "2"
        tapAfter { fake.dsp[pid] = JsonObject(fake.dsp.getValue(pid) + ("input_gain" to JsonPrimitive(-3.0))) }
        val e = assertThrows(SessionDspChangedException::class.java) { spot() }
        assertTrue("were changed in Music Assistant while the app waited for Ready" in e.message!!, e.message)
        assertEquals(3, room.plays)
    }

    @Test fun `each side of a Left and Right pair waits on its own`() {
        fake.playerConfigs[pid] = FakeMaServer.playerConfig(pid, sampleRates = listOf("48000||16"))
        val url = "https://192.168.1.20:8443/s/"
        val source = object : UrlSource {
            override fun urls(rate: Int, layout: StimulusLayout) = StimulusUrls(
                "${url}roomeq-sweep-48k-5s-ref-v2${layout.suffix}.wav", "${url}roomeq-sweep-48k-5s-ref-m6db-v2${layout.suffix}.wav",
                "${url}roomeq-pink-48k-p65536-70s-v1${layout.suffix}.wav",
            )
        }
        val sided = StimulusSet(48_000, { StimulusSpec.pinkPeriod(it) }, source)
        val pairRoom = FakeRoom(fake, pid, sided, seed = 5)
        val editor = DspEditor(InMemoryFingerprintStore())
        val pair = MeasurementEngine(conn, DspService(conn, editor, InMemorySnapshotStore()), editor, pairRoom, sided, pairRoom,
            { RoomPlayer(MaStimulusPlayer(conn, it), pairRoom) }, { events += it })
        pair.readPlaybackRate(pid)
        val layouts = InMemorySpeakerLayoutStore().also { it.put(pid, SpeakerLayout.TWO_SIDES) }
        pair.channelPlan(pid, layouts, ChannelMode.INDIVIDUAL)
        pair.prepare(pid, MeasureKind.RAW, 0, otherEq = OtherEqMode.KEEP)
        pair.beforeAnalysis = { label -> if (label == "2") throw IllegalStateException("no usable impulse response") }
        val sidesWaited = mutableListOf<String>()
        pair.onWaitingForReady = {
            sidesWaited += events.toList().last { "waiting for Ready" in it }.substringBefore(':')
            assertTrue(pair.ready())
        }
        val both = pair.measureSpotSides(pid, "Spot 2", false, 3, null, 100)
        assertEquals(listOf("Spot 2 \u00B7 Left", "Spot 2 \u00B7 Right"), sidesWaited)
        assertEquals(8, pairRoom.plays, "three sweeps and one repeat on each side")
        for (p in listOf(both.left, both.right)) assertEquals(1, p.timing.count { it.readyTapAfterMs != null })
        assertEquals(listOf("L", "L", "L", "L", "R", "R", "R", "R"), pairRoom.urls.map { pairRoom.sideOf(it) })
    }

    @Test fun `a repeat in the middle of a spot does not wait`() {
        room.faults += FakeRoom.Fault(onPlay = 1, atSec = 4.0, dropSamples = 8192)
        engine.onWaitingForReady = { throw AssertionError("a capture that was cut is repeated at once") }
        val p = spot(n = 2, pipeline = false)
        assertEquals(3, room.plays); assertEquals(0, waits()); assertEquals(0, room.releases)
        assertTrue(p.timing.all { it.readyTapAfterMs == null })
        assertNotNull(p.timing[0].redoReason)
    }

    @Test fun `the record of the tap is kept in the session file and one without it still opens`(@TempDir dir: File) {
        failing += "2"
        tapAfter()
        val p = spot()
        val store = FileSessionStore(dir)
        val settings = SessionSettings(pid, "Living Room", app.roomeq.android.core.target.BuiltInTargets.FLAT, sweepsPerSpot = 3, nudgePauseMs = 100)
        val session = SavedSession(FileSessionStore.newId(1_000, pid), 1_000, 1_000, "v0.5.0-test", 30, pid, "Living Room", "32", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings)
        SessionRecorder(store, session, { 5_000L }).addPosition(p)
        val back = store.load(session.id)!!.positions.single().timing
        assertEquals(p.timing.map { it.readyTapAfterMs }, back.map { it.readyTapAfterMs })
        assertNotNull(back.single { it.sweep.startsWith("2") }.readyTapAfterMs)
        assertNull(back.first { it.sweep == "1" }.readyTapAfterMs)
    }

    // ---------------------------------------------------------------- with a speaker that stops before the sweep ends

    /** The speaker pauses, for good, after the first timing reference of play number [onPlay]: that capture is cut short. */
    private fun cutShort(vararg onPlay: Int) { room.behaviours += onPlay.map { FakeRoom.Behaviour(it, FakeRoom.Act.PAUSE, 2.2) } }

    /** The popup after the engine's lines so far, as the app builds it; [failure] ends the spot, else it is measured. */
    private fun popup(failure: Throwable? = null): SpotSteps {
        val c = StepChecklist(StepPlan("Spot 2", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3)).also { it.speakerChecked("32\u00A0%") }
        var t = 0L
        for (m in events.toList()) {
            t += 500
            c.onProgress(m, t)
            val now = SpotSteps.of(c).steps
            assertTrue(now.count { it.state == PlainState.RUNNING } <= 1, "after \"$m\": $now")
        }
        if (failure == null) c.finish(emptyList()) else c.failed(failure.message!!)
        val v = SpotSteps.of(c)
        for (s in v.steps) assertFalse("Exception" in s.toString() || "Error" in s.toString(), s.toString())
        return v
    }

    private fun lines(v: SpotSteps) = v.steps.map { "${it.state} ${it.title}" }
    private val stopped = "The speaker stopped before the sweep ended. Not used."

    @Test fun `a sweep cut short in the middle of a spot is repeated without a tap, and the popup says why in plain words`() {
        cutShort(2)
        engine.onWaitingForReady = { throw AssertionError("a capture that was cut short is repeated at once") }
        events.clear()
        val p = spot()
        assertEquals(4, room.plays); assertEquals(0, waits()); assertEquals(0, room.releases)
        assertTrue(p.timing.all { it.readyTapAfterMs == null })
        assertEquals(CaptureCutShortException.SWEEP, p.timing.single { it.sweep == "2" }.redoReason)
        val v = popup()
        assertEquals(listOf("DONE Check the speaker", "DONE Sweep 1 of 3", "REPEATED Sweep 2 of 3", "DONE Sweep 2 again", "DONE Sweep 3 of 3", "DONE Check the result"), lines(v))
        assertEquals(stopped, v.steps[2].note)
        assertEquals(5, v.total)
    }

    @Test fun `in a spot with both, only the end-of-spot repeat waits for Ready`() {
        cutShort(1)
        failing += "2"
        val waitedAt = mutableListOf<Int>()
        engine.onWaitingForReady = { waitedAt += room.plays; assertTrue(engine.ready()) }
        spot()
        assertEquals(listOf(4), waitedAt, "after the cut sweep and its repeat, sweep 2 and sweep 3")
        assertEquals(5, room.plays); assertEquals(1, room.releases); assertEquals(1, room.reopens)
    }

    @Test fun `an end-of-spot repeat cut short after the tap is repeated without another one`() {
        cutShort(4)
        failing += "2"
        tapAfter()
        events.clear()
        val p = spot()
        assertEquals(5, room.plays); assertEquals(1, waits()); assertEquals(1, room.releases); assertEquals(1, room.reopens)
        assertEquals(3, p.sweeps.size)
        val redone = p.timing.single { it.readyTapAfterMs != null }
        assertEquals("2", redone.sweep.substringBefore(' '))
        assertEquals(CaptureCutShortException.SWEEP, redone.redoReason)
        assertTrue(events.indexOfFirst { "Ready tapped after" in it } < events.indexOfFirst { "Discarding this capture" in it }, events.toString())
        val v = popup()
        assertEquals(listOf("DONE Check the speaker", "DONE Sweep 1 of 3", "REPEATED Sweep 2 of 3", "DONE Sweep 3 of 3", "REPEATED Sweep 2 again",
            "DONE Sweep 2 again (try 3)", "DONE Check the result"), lines(v))
        assertEquals("The recording could not be used.", v.steps[2].note)
        assertEquals(stopped, v.steps[4].note)
        assertEquals(5, v.total)
    }

    @Test fun `an end-of-spot repeat cut short three times ends the spot after one wait`() {
        cutShort(4, 5, 6)
        failing += "2"
        tapAfter()
        events.clear()
        val e = assertThrows(CaptureCutShortException::class.java) { spot() }
        assertEquals(CaptureCutShortException.SWEEP, e.message)
        assertEquals(3 + 1 + MeasurementEngine.MAX_CUT_SHORT_REPEATS, room.plays)
        assertEquals(1, waits()); assertEquals(1, room.releases); assertEquals(1, room.reopens); assertFalse(engine.waitingForReady)
        val v = popup(e)
        assertEquals(listOf("DONE Check the speaker", "DONE Sweep 1 of 3", "REPEATED Sweep 2 of 3", "DONE Sweep 3 of 3", "REPEATED Sweep 2 again",
            "REPEATED Sweep 2 again (try 3)", "FAILED Sweep 2 again (try 4)", "NOT_RUN Check the result"), lines(v))
        assertEquals(listOf(stopped, stopped, "Stopped here"), v.steps.subList(4, 7).map { it.note })
        assertEquals(CaptureCutShortException.SWEEP, v.status(0L))
        assertEquals(5, v.total)
    }
}
