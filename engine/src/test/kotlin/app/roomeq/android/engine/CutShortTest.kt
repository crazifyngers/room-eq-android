package app.roomeq.android.engine

import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.engine.FakeRoom.Act
import app.roomeq.android.engine.FakeRoom.Behaviour
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import app.roomeq.android.core.target.BuiltInTargets
import java.io.File
import kotlin.math.ln
import kotlin.math.pow
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CompressionStatus

/**
 * A speaker that stops before the test sound has ended (it pauses, with or without Music Assistant saying so, or pauses and plays
 * on): the capture is thrown away and done again, at most twice. A speaker that turns itself down while it plays is not one of
 * these; it shows against the session's other spots ([SpotLevels]).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CutShortTest {
    private val pid = "up_test1"
    private val fake = FakeMaServer()
    private lateinit var client: MaClient
    private lateinit var editor: DspEditor
    private lateinit var dsp: DspService
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "dea0cd3d105d5495", "f6b6c587f6a4366d")

    @BeforeAll fun setUp() {
        fake.players[pid] = FakeMaServer.player(pid, "Living Room")
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        client = MaClient(fake.url, fake.adminToken, fake.httpClient)
        client.connect()
        editor = DspEditor(InMemoryFingerprintStore())
        dsp = DspService(client, editor, InMemorySnapshotStore())
    }

    @BeforeEach fun idle() { fake.players[pid] = FakeMaServer.player(pid, "Living Room") }

    @AfterAll fun tearDown() { client.close(); fake.stop() }

    private class Rig(val room: FakeRoom, val engine: MeasurementEngine, val events: MutableList<String>)

    private fun rig(vararg behaviours: Behaviour, refs: Boolean = true): Rig {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val room = FakeRoom(fake, pid, stimuli, seed = 5, clockPpm = 12.0)
        room.refsAudible = refs
        room.behaviours += behaviours
        val engine = MeasurementEngine(client, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { events += it })
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        return Rig(room, engine, events)
    }

    private fun Rig.spot(name: String = "Spot 1", n: Int = 2) = engine.measureSpot(pid, name, false, n, null, 500, pipeline = false)
    private fun Rig.said(part: String) = synchronized(events) { events.count { part in it } }

    // The fake's file as the mic hears it: the first chirp is over 1.6 s after the play command, the closing one starts at 9 s.
    private val afterFirstChirp = 2.2

    @Test fun `a pause after the first chirp - thrown away, measured again, shown and exported`() {
        val r = rig(Behaviour(1, Act.PAUSE, afterFirstChirp))
        val p = r.spot()
        assertEquals(3, r.room.plays)
        assertEquals(1, r.said("Discarding this capture: ${CaptureCutShortException.SWEEP}"))
        assertEquals(1, r.said("(repeat 1 of 2)"))
        assertEquals(CaptureCutShortException.SWEEP, p.timing[0].redoReason)
        assertEquals(CaptureCutShortException.SWEEP, SessionFile.timingJson(p.timing)[0].jsonObject["redo_reason"]!!.jsonPrimitive.content)
        assertNull(p.timing[1].redoReason)
        assertNotNull(p.timing[0].ppm)
    }

    @Test fun `Music Assistant says paused - the recording stops early and the sweep is measured again`() {
        val r = rig(Behaviour(1, Act.PAUSE, afterFirstChirp, report = "paused"))
        r.spot()
        assertEquals(3, r.room.plays)
        assertEquals(1, r.said("Music Assistant reports Living Room paused"))
    }

    @Test fun `a speaker that pauses and then plays on - the closing chirp is late, so it is measured again`() {
        val r = rig(Behaviour(1, Act.PAUSE, afterFirstChirp, forSec = 2.0))
        r.spot()
        assertEquals(3, r.room.plays)
        assertEquals(1, r.said("Discarding this capture: ${CaptureCutShortException.SWEEP}"))
    }

    @Test fun `two tries cut short and the third whole - the spot is kept`() {
        val r = rig(Behaviour(1, Act.PAUSE, afterFirstChirp), Behaviour(2, Act.PAUSE, afterFirstChirp))
        val p = r.spot()
        assertEquals(4, r.room.plays)
        assertEquals(1, r.said("(repeat 2 of 2)"))
        assertEquals(2, p.timing.size)
    }

    @Test fun `three tries cut short - the measurement ends and there is no spot`() {
        val r = rig(Behaviour(0, Act.PAUSE, afterFirstChirp, report = "idle"))
        val e = assertThrows(CaptureCutShortException::class.java) { r.spot() }
        assertEquals(CaptureCutShortException.SWEEP, e.message)
        assertEquals(1 + MeasurementEngine.MAX_CUT_SHORT_REPEATS, r.room.plays)
    }

    @Test fun `a normal end is not flagged, nor is a player that says paused while the last of the sound is on its way`() {
        val r = rig(Behaviour(0, Act.SAY, 6.8, report = "paused"))
        val p = r.spot()
        assertEquals(2, r.room.plays)
        assertEquals(0, r.said("Discarding"))
        assertTrue(p.timing.all { it.redoReason == null })
    }

    @Test fun `a speaker that plays no chirps at all is not judged`() {
        val r = rig(Behaviour(0, Act.SAY, afterFirstChirp, report = "paused"), refs = false)
        r.spot()
        assertEquals(2, r.room.plays)
        assertEquals(0, r.said("Discarding"))
    }

    @Test fun `the pink noise cut short - measured again, then the measurement ends`() {
        val once = rig(Behaviour(1, Act.PAUSE, 4.0))
        assertNotNull(once.engine.measureMovingMic(pid, "Moving mic 1", false, 12.0, null).response)
        assertEquals(2, once.room.plays)
        assertEquals(1, once.said("Discarding this capture: ${CaptureCutShortException.NOISE}"))
        val every = rig(Behaviour(0, Act.PAUSE, 4.0, report = "paused"))
        assertThrows(CaptureCutShortException::class.java) { every.engine.measureMovingMic(pid, "Moving mic 1", false, 12.0, null) }
        assertEquals(1 + MeasurementEngine.MAX_CUT_SHORT_REPEATS, every.room.plays)
    }

    // ---------------------------------------------------------------- turned down during the sweep: against the other spots

    @Test fun `a speaker that turns down 15 dB for 4 s - not cut short, and reported against the other spot, first spot too`() {
        // plays 1 and 2 are the first spot's two sweeps
        val r = rig(Behaviour(1, Act.QUIET, 2.2, forSec = 4.0, db = 15.0), Behaviour(2, Act.QUIET, 2.2, forSec = 4.0, db = 15.0))
        val first = r.spot("Spot 1")
        assertTrue(SpotLevels.quiet(listOf(first)).isEmpty(), "one spot has nothing to be compared with")
        val second = r.spot("Spot 2")
        assertEquals(4, r.room.plays)
        assertEquals(0, r.said("Discarding"))
        val q = SpotLevels.quiet(listOf(first, second))
        assertEquals(listOf("Spot 1"), q.map { it.name }, "${first.signalRmsDbfs} against ${second.signalRmsDbfs}")
        assertTrue(q[0].belowDb > 12.0, "${q[0].belowDb}")
    }

    private fun flat(name: String, levelDb: Double, rmsDbfs: Double, side: Side? = null): PositionResult {
        val f = DoubleArray(400) { 20.0 * kotlin.math.exp(it * ln(1000.0) / 399) }
        val response = FrequencyResponse(f, DoubleArray(f.size) { levelDb }, DoubleArray(f.size) { 40.0 })
        val sp = SpotAverage.average(List(2) { SweepResult(response, 48_000, 0, 0.3, 100) })
        return PositionResult(name, false, MeasureMode.SWEEP_SPOTS, response, emptyList(), sp, emptyList(), -12.0, 0, -80.0, rmsDbfs, 42L, side = side)
    }

    @Test fun `a much quieter spot is found by either level, others are not`() {
        fun names(vararg p: PositionResult) = SpotLevels.quiet(p.toList()).map { it.name }
        assertEquals(emptyList<String>(), names(flat("Spot 1", -20.0, -46.0), flat("Spot 2", -24.8, -50.8), flat("Spot 3", -23.0, -49.0)))
        assertEquals(listOf("Spot 3"), names(flat("Spot 1", -20.0, -50.0), flat("Spot 2", -21.0, -50.5), flat("Spot 3", -21.0, -61.0)))
        assertEquals(listOf("Spot 2"), names(flat("Spot 1", -20.0, -50.0), flat("Spot 2", -33.0, -54.0), flat("Spot 3", -20.0, -50.0)))
        assertEquals(10.0, SpotLevels.quiet(listOf(flat("Spot 1", -20.0, -50.0), flat("Spot 2", -20.0, -60.0))).single().belowDb, 1e-9)
        // left and right are compared with their own side only
        assertEquals(emptyList<String>(), names(flat("Spot 1", -20.0, -50.0, Side.L), flat("Spot 1", -40.0, -70.0, Side.R)))
    }

    @Test fun `a spot measured again takes the place of the old one`(@TempDir dir: File) {
        val settings = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT)
        val session = SavedSession("20261205-093000-$pid-0001", 1_000L, 1_000L, "v-test", 1, pid, "Living Room", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings)
        val rec = SessionRecorder(FileSessionStore(dir), session, { 5_000L })
        for (i in 1..3) rec.addPosition(flat("Spot $i", -20.0, -50.0 - i))
        rec.replaceSpot("Spot 2", listOf(flat("Spot 2", -20.0, -41.0)))
        assertEquals(listOf("Spot 1", "Spot 2", "Spot 3"), session.positions.map { it.name })
        assertEquals(listOf(-51.0, -41.0, -53.0), session.positions.map { it.signalRmsDbfs })
    }

    private fun emptySession(mode: ChannelMode = ChannelMode.MONO): SavedSession {
        val settings = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT)
        return SavedSession("20261205-093000-$pid-0001", 1_000L, 1_000L, "v-test", 1, pid, "Living Room", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings).also { it.channelMode = mode }
    }

    private fun checked(name: String, side: Side? = null) = flat(name, -20.0, -50.0, side).let { p ->
        p.copy(compression = CompressionResult.notRun(CompressionStatus.SKIPPED, "from the first recording"), quietSweep = p.response, repeatSweep = p.response)
    }

    private fun assertNotJudged(s: SavedSession, side: Side?) {
        val check = (if (side == null) s.compressionCheck else s.compressionBySide[side])!!
        val first = s.positions.first { it.side == side }
        for (r in listOf(check.result, first.compression!!)) {
            assertEquals(CompressionStatus.NOT_JUDGED, r.status)
            assertEquals(FIRST_SPOT_AGAIN_NOTE, r.note)
        }
        assertNull(check.quietSweep); assertNull(check.repeatSweep); assertNull(first.quietSweep); assertNull(first.repeatSweep)
    }

    @Test fun `the first spot measured again - the old compression check is gone, also after loading`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val session = emptySession()
        val rec = SessionRecorder(store, session, { 5_000L })
        val first = checked("Spot 1")
        rec.addPosition(first)
        rec.update { it.compressionCheck = CompressionCheck(first.compression!!, first.quietSweep, first.repeatSweep) }
        rec.addPosition(flat("Spot 2", -20.0, -50.0))
        rec.replaceSpot("Spot 1", listOf(flat("Spot 1", -20.0, -49.0)))
        assertNotJudged(session, null)
        assertNotJudged(store.load(session.id)!!, null)
    }

    @Test fun `the first spot measured again in left and right - both old compression checks are gone, also after loading`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val session = emptySession(ChannelMode.INDIVIDUAL)
        val rec = SessionRecorder(store, session, { 5_000L })
        rec.addSidePair(MeasurementEngine.SidePair(checked("Spot 1", Side.L), checked("Spot 1", Side.R)))
        rec.addSidePair(MeasurementEngine.SidePair(flat("Spot 2", -20.0, -50.0, Side.L), flat("Spot 2", -20.0, -50.0, Side.R)))
        rec.replaceSpot("Spot 1", listOf(flat("Spot 1", -20.0, -49.0, Side.L), flat("Spot 1", -20.0, -49.0, Side.R)))
        for (side in Side.entries) {
            assertNotJudged(session, side)
            assertNotJudged(store.load(session.id)!!, side)
        }
    }

    @Test fun `a spot is replaced although a curve is fitted - the curve keeps its filters and says its spots changed`(@TempDir dir: File) {
        val session = emptySession()
        val rec = SessionRecorder(FileSessionStore(dir), session, { 5_000L })
        for (i in 1..2) rec.addPosition(flat("Spot $i", -20.0, -50.0))
        val o = SessionMath.fit(SessionMath.combine(session.positions, session.settings), session.settings, null)
        val f = Retune.toStored("fit-1", 2_000L, FitParams(session.settings, listOf(0, 1)), o)
        session.addFit(f)
        rec.replaceSpot("Spot 2", listOf(flat("Spot 2", -20.0, -41.0)))
        assertEquals(o.bands, f.bands)
        assertEquals(listOf(-50.0, -41.0), session.positions.map { it.signalRmsDbfs })
        assertEquals(listOf(f.nodeId), session.nodesWithChangedSpots())
    }

    @Test fun `a left out spot is neither reported as quiet nor compared with`() {
        fun out(p: PositionResult) = p.copy(leftOut = true)
        fun names(vararg p: PositionResult) = SpotLevels.quiet(p.toList()).map { it.name }
        val kept = arrayOf(flat("Spot 1", -20.0, -50.0), flat("Spot 2", -20.0, -50.0))
        // left out and quiet: not reported
        assertEquals(emptyList<String>(), names(*kept, out(flat("Spot 3", -40.0, -70.0))))
        // left out and loud: the kept ones are not held against it
        assertEquals(emptyList<String>(), names(*kept, out(flat("Spot 3", 0.0, -30.0))))
        // two left-out spots that would pull the median down to where the quiet one no longer shows
        val quiet = SpotLevels.quiet(listOf(*kept, flat("Spot 3", -20.0, -58.0), out(flat("Spot 4", -20.0, -70.0)), out(flat("Spot 5", -20.0, -70.0))))
        assertEquals(listOf("Spot 3"), quiet.map { it.name })
        assertEquals(8.0, quiet.single().belowDb, 1e-9)
        // one spot kept: nothing to compare it with
        assertEquals(emptyList<String>(), names(flat("Spot 1", -20.0, -60.0), out(flat("Spot 2", -20.0, -40.0))))
    }
}
