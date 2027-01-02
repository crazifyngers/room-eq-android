package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.QueueFixtures.PID
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.OtherEqMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** "Refine this curve" as a pass inside the same session ([RefineFlow]), against the fake Music Assistant server and the simulated room. */
class RefineFlowTest {
    private val pid = PID
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private lateinit var room: FakeRoom
    private lateinit var dsp: DspService
    private lateinit var editor: DspEditor
    private lateinit var engine: MeasurementEngine
    private lateinit var flow: RefineFlow
    private val progress = mutableListOf<String>()
    private val hp = HighPass(24, 40.0)

    private fun settings(otherEq: OtherEqMode, highPass: HighPass? = null, target: app.roomeq.android.core.target.TargetCurve = BuiltInTargets.FLAT) =
        SessionSettings(pid, "Living Room", target, sweepsPerSpot = 1, nudgePauseMs = 100, combineMode = CombineMode.SEAT, otherEq = otherEq, highPass = highPass)

    @BeforeEach fun up() {
        fake = FakeMaServer()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 32, powered = true)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        fake.queueProvider = { QueueFixtures.queue(dsp = fake.dsp[pid]) }
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000, onEvent = { progress += it })
        newEngine()
    }

    /** A fresh engine (as for a saved session opened later: nothing confirmed, no earlier prepare). */
    private fun newEngine() {
        room = FakeRoom(fake, pid, stimuli)
        editor = DspEditor(InMemoryFingerprintStore())
        dsp = DspService(conn, editor, InMemorySnapshotStore(), onEvent = { progress += it })
        engine = MeasurementEngine(conn, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(conn, it), room) }, { progress += it })
        engine.onWaitingForReady = { engine.ready() }   // a failed analysis is repeated only after a tap: no test may hang on it
        flow = RefineFlow(conn, engine, dsp, editor)
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun saves() = fake.commandsReceived("config/players/dsp/save").size
    private fun filters(cfg: JsonObject = fake.dsp.getValue(pid)) = cfg["filters"]!!.jsonArray.map { it.jsonObject }

    /** The app's single filter in [cfg]: its bands and whether it is on. */
    private fun ours(cfg: JsonObject): Pair<List<Band>, Boolean> {
        val i = editor.locate(pid, cfg)!!
        val f = filters(cfg)[i]
        return parametricBands(f) to (f["enabled"]?.jsonPrimitive?.booleanOrNull != false && cfg["enabled"]!!.jsonPrimitive.booleanOrNull == true)
    }

    private fun applyEvent(s: SavedSession, put: RefineFlow.PutResult, at: Long) { s.events += put.event(at); s.syncTree() }

    // ------------------------------------------------------------------ a root measured for real (live session)

    private fun liveSession(store: FileSessionStore): Pair<SavedSession, SessionRecorder> {
        val s = settings(OtherEqMode.OFF)
        val session = SavedSession(FileSessionStore.newId(1_000, pid), 1_000, 1_000, "v0.2.9-test", 19, pid, "Living Room", "32", MeasureKind.RAW, SessionStatus.IN_PROGRESS, s)
        val rec = SessionRecorder(store, session, { 5_000L })
        engine.confirmSession(engine.preflight(pid))
        engine.prepare(pid, MeasureKind.RAW, 0, chainConfirmed = true, otherEq = OtherEqMode.OFF)
        rec.update { it.otherEqState = engine.sessionOtherEq }
        for (i in 0 until 2) {
            room.position = i
            rec.addPosition(engine.measureSpot(pid, "Spot ${i + 1}", i == 0, 1, null, 100, compressionCheck = false))   // the queue fixture only knows the full-level sweep file (1c plays the -6 dB one)
        }
        return session to rec
    }

    private fun fitCurve(session: SavedSession, rec: SessionRecorder, s: SessionSettings, at: Long): Pair<Curve, StoredFit> {
        val c = session.addCurve(s, at)
        val o = SessionMath.fit(SessionMath.combine(session.positions, s), s, null)
        return c to rec.addFit(FitParams(s, listOf(0, 1)), o, c.id)
    }

    @Test fun `a sweep of a refine pass that could not be analyzed is repeated only after the tap`(@TempDir dir: File) {
        val (session, rec) = liveSession(FileSessionStore(dir))
        val (c, _) = fitCurve(session, rec, settings(OtherEqMode.OFF), 2_000)
        var failed = false
        engine.beforeAnalysis = { _ -> if (!failed) { failed = true; throw IllegalStateException("no usable impulse response") } }
        var waits = 0
        engine.onWaitingForReady = { waits++; assertTrue(engine.ready()) }
        val playsBefore = room.plays
        val m = flow.measurePass(session, c.id, chainConfirmed = true, settleMs = 0, beforeSpot = { i, _ -> room.position = i })
        assertEquals(1, waits)
        assertEquals(3, room.plays - playsBefore, "one sweep per spot and one repeat")
        assertEquals(2, m.positions.size)
        assertEquals(1, m.positions.sumOf { p -> p.timing.count { it.readyTapAfterMs != null } })
    }

    @Test fun `a live refine adds a pass under the right curve of the same session, no REFINE session is made, the file round-trips`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val (session, rec) = liveSession(store)
        assertEquals(2, room.plays)
        val (c1, _) = fitCurve(session, rec, settings(OtherEqMode.OFF), 2_000)
        val (c2, f2) = fitCurve(session, rec, settings(OtherEqMode.OFF, target = BuiltInTargets.harman2013(48_000.0)), 3_000)
        assertTrue(f2.bands.isNotEmpty())
        val compressionBefore = session.compressionCheck

        // nothing differs from the session: the check passes
        val live = flow.readLive(pid)
        assertEquals(32, live.conditions.volumePercent); assertNull(live.conditions.highPass); assertEquals(0, live.conditions.otherEqOn)
        assertTrue(flow.check(session, live).ok, flow.check(session, live).message().toString())

        val savesBefore = saves(); val playsBefore = room.plays; progress.clear()
        val m = flow.measurePass(session, c2.id, chainConfirmed = true, settleMs = 0, beforeSpot = { i, _ -> room.position = i })
        assertTrue(m.put.written)
        assertEquals(savesBefore + 1, saves(), "the curve's EQ is written once; the refine prepare writes nothing more")
        assertEquals(2, m.positions.size)
        assertEquals(2, room.plays - playsBefore, "one sweep per spot, no compression sweeps")
        assertTrue(progress.none { it.contains("1b") || it.contains("1c") || it.contains("ompression") }, progress.filter { it.contains("ompression") }.toString())
        assertNull(m.positions[0].quietSweep); assertNull(m.positions[0].repeatSweep)
        // the curve's EQ is what the speaker had during the sweeps
        val (during, on) = ours(Json.parseObject(room.dspAtPlay.last()))
        assertTrue(on)
        assertTrue(bandsEquivalent(during, f2.bands), "speaker held $during, curve is ${f2.bands}")
        assertEquals(MeasureKind.REFINE, m.prepared.kind)

        val pass = flow.recordPass(session, c2.id, m.positions, 6_000, m.appliedBands, rec)
        assertEquals(listOf(pass), session.passesOf(c2.id)); assertTrue(session.passesOf(c1.id).isEmpty())
        assertTrue(bandsEquivalent(pass.appliedBands, f2.bands))
        val refit = flow.refitPass(session, pass, session.settings, 7_000, recorder = rec)
        assertEquals(pass.id, refit.nodeId); assertEquals(pass.id, refit.params.passId)
        assertEquals(1, session.fitsOf(pass.id).size)
        assertTrue(session.curve(c2.id) === c2 && session.fitsOf(c1.id).size == 1 && session.fitsOf(c2.id).size == 1)

        // one session file, still a RAW session; it reads back with the pass, its spots, its fit
        assertEquals(1, store.list().size); assertEquals(MeasureKind.RAW, store.list()[0].kind)
        val back = store.load(session.id)!!
        assertEquals(2, back.curves.size)
        assertEquals(1, back.passesOf(c2.id).size); assertTrue(back.passesOf(c1.id).isEmpty())
        assertEquals(2, back.pass(pass.id)!!.positions.size)
        assertTrue(bandsEquivalent(back.pass(pass.id)!!.appliedBands, f2.bands))
        assertEquals(pass.id, back.fitsOf(pass.id).single().params.passId)
        assertEquals(compressionBefore?.result?.status, back.compressionCheck?.result?.status)
    }

    @Test fun `a quiet refine pass measured again - it plays with the same EQ and takes the old pass's place`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val (session, rec) = liveSession(store)
        val (c, _) = fitCurve(session, rec, settings(OtherEqMode.OFF), 2_000)
        // plays 1 and 2 were the root's spots: the second spot of the pass is turned down
        room.behaviours += FakeRoom.Behaviour(4, FakeRoom.Act.QUIET, 2.2, forSec = 4.0, db = 15.0)
        val m = flow.measurePass(session, c.id, chainConfirmed = true, settleMs = 0, beforeSpot = { i, _ -> room.position = i })
        applyEvent(session, m.put, 5_000)
        val quiet = flow.recordPass(session, c.id, m.positions, 6_000, m.appliedBands, rec, appliedEq = m.appliedEq)
        assertEquals(listOf("Spot 2"), SpotLevels.quiet(m.positions).map { it.name })
        // the quiet pass has no fit, so a plain refine cannot run on top of it
        assertThrows(IllegalStateException::class.java) { flow.measurePass(session, c.id, chainConfirmed = true, settleMs = 0) }

        val savesBefore = saves(); val playsBefore = room.plays
        val again = flow.measurePass(session, c.id, chainConfirmed = true, settleMs = 0, beforeSpot = { i, _ -> room.position = i }, replaces = quiet.id)
        assertEquals(2, room.plays - playsBefore)
        assertFalse(again.put.written, "the speaker still holds the EQ the pass was measured with")
        assertEquals(savesBefore, saves())
        assertEquals(listOf(quiet), session.passesOf(c.id), "the quiet pass stays until the new one is recorded")

        val pass = flow.recordPass(session, c.id, again.positions, 7_000, again.appliedBands, rec, appliedEq = again.appliedEq, replaces = quiet.id)
        assertEquals(listOf(pass), session.passesOf(c.id))
        assertTrue(bandsEquivalent(pass.appliedBands, quiet.appliedBands))
        assertTrue(SpotLevels.quiet(pass.positions).isEmpty())
        val back = store.load(session.id)!!
        assertEquals(1, back.passesOf(c.id).size)
        assertTrue(bandsEquivalent(back.passesOf(c.id).single().appliedBands, quiet.appliedBands))
    }

    @Test fun `a quiet pass fitted since Measure again is not replaced - the next pass plays with its fit and goes on top`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val (session, rec) = liveSession(store)
        val s = settings(OtherEqMode.OFF)
        val (c, _) = fitCurve(session, rec, s, 2_000)
        room.behaviours += FakeRoom.Behaviour(4, FakeRoom.Act.QUIET, 2.2, forSec = 4.0, db = 15.0)
        val m = flow.measurePass(session, c.id, chainConfirmed = true, settleMs = 0, beforeSpot = { i, _ -> room.position = i })
        applyEvent(session, m.put, 5_000)
        val quiet = flow.recordPass(session, c.id, m.positions, 6_000, m.appliedBands, rec, appliedEq = m.appliedEq)
        // the repeat did not start; the user fitted the quiet pass instead, and the repeat's id is still around
        val fit = flow.refitPass(session, quiet, s, 7_000, recorder = rec)

        val again = flow.measurePass(session, c.id, chainConfirmed = true, settleMs = 0, beforeSpot = { i, _ -> room.position = i }, replaces = quiet.id)
        assertEquals(quiet.id, again.put.nodeId)
        assertEquals(fit.id, again.put.fitId)

        applyEvent(session, again.put, 8_000)
        val pass = flow.recordPass(session, c.id, again.positions, 9_000, again.appliedBands, rec, appliedEq = again.appliedEq, replaces = quiet.id)
        assertEquals(listOf(quiet.id, pass.id), session.passesOf(c.id).map { it.id })
        assertEquals(listOf(fit.id), session.fitsOf(quiet.id).map { it.id })
        val back = store.load(session.id)!!
        assertEquals(2, back.passesOf(c.id).size)
        assertEquals(listOf(fit.id), back.fitsOf(quiet.id).map { it.id })
    }

    // ------------------------------------------------------------------ a saved session (synthetic root, read from a file)

    private val grid = LogGrid.forSampleRate(48_000)
    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f); val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }
    private fun spot(name: String, mlp: Boolean, shift: Double): PositionResult {
        val base = DoubleArray(grid.size) { i -> val f = grid[i]; -30.0 + resonance(f, 48.0 * (1 + 0.03 * shift), 9.0, 6.0) + resonance(f, 120.0, 5.0, 4.0) - 10 * log10(1 + (30.0 / f).pow(4)) }
        val sweeps = (0 until 3).map { SweepResult(FrequencyResponse(grid, base.copyOf(), DoubleArray(grid.size) { 40.0 }), 48_000, 0, 0.3, 100) }
        val sp = SpotAverage.average(sweeps)
        return PositionResult(name, mlp, MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L)
    }

    private fun savedSession(store: FileSessionStore, s: SessionSettings, volume: String = "32"): SavedSession {
        val session = SavedSession("20261204-101500-$pid-0002", 1_000, 1_000, "v0.2.9-test", 19, pid, "Living Room", volume, MeasureKind.RAW, SessionStatus.ENDED, s)
        session.positions += listOf(spot("Spot 1", true, 0.0), spot("Spot 2", false, 1.0))
        val o = SessionMath.fit(SessionMath.combine(session.positions, s), s, null)
        for ((i, t) in listOf(BuiltInTargets.FLAT, BuiltInTargets.harman2013(48_000.0)).withIndex()) {
            val cs = s.copy(target = t)
            val c = session.addCurve(cs, 2_000L + i)
            session.addFit(Retune.toStored("fit-${i + 1}", 2_000L + i, FitParams(cs, listOf(0, 1)), o), c.id)
        }
        store.save(session)
        return store.load(session.id)!!
    }

    @Test fun `a refine of a saved session adds the pass to it, chains a second pass and does not rewrite the speaker when it already holds the EQ`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val session = savedSession(store, settings(OtherEqMode.KEEP))
        val (c1, c2) = session.curves
        val bands2 = session.currentBandsOf(c2.id)!!
        assertNull(session.appliedNodeId)

        val m = flow.measurePass(session, c2.id, chainConfirmed = true, settleMs = 0, beforeSpot = { i, _ -> room.position = i })
        assertTrue(m.put.written)
        assertTrue(bandsEquivalent(ours(Json.parseObject(room.dspAtPlay.last())).first, bands2))
        assertEquals(2, room.plays)
        assertEquals(MeasureKind.REFINE, m.prepared.kind)
        assertEquals(32.0, engine.confirmedVolume, "a fresh engine takes the volume the check matched as its reference")
        applyEvent(session, m.put, 8_000)
        assertEquals(session.latestNode(c2.id)!!.id, session.appliedNodeId)

        val pass = flow.recordPass(session, c2.id, m.positions, 9_000, m.appliedBands)
        val fit = flow.refitPass(session, pass, session.settings, 9_500)
        store.save(session)
        assertEquals(1, store.list().size)
        val back = store.load(session.id)!!
        assertEquals(listOf(pass.id), back.passesOf(c2.id).map { it.id }); assertTrue(back.passesOf(c1.id).isEmpty())
        assertEquals(fit.id, back.fitsOf(pass.id).single().id)
        assertEquals(MeasureKind.RAW, back.kind)

        // the pass's own EQ is now the curve's current EQ: putting it on the speaker writes it, then a second put does nothing
        val refined = back.currentBandsOf(c2.id)!!
        assertTrue(bandsEquivalent(refined, fit.bands))
        val put1 = flow.putCurveOnSpeaker(back, c2.id)
        assertTrue(put1.written); assertEquals(back.pass(pass.id)!!.id, put1.nodeId)
        assertTrue(bandsEquivalent(ours(fake.dsp.getValue(pid)).first, refined))
        applyEvent(back, put1, 10_000)
        val n = saves()
        val put2 = flow.putCurveOnSpeaker(back, c2.id)
        assertFalse(put2.written); assertEquals(n, saves(), "nothing sent")
        // somebody switched it off in Music Assistant meanwhile: not "already on", so it is written again
        dsp.applyCorrection(pid, ours(fake.dsp.getValue(pid)).first.toOurEq().let { app.roomeq.android.ma.OurEq(listOf(app.roomeq.android.ma.EqBand(63.0, 4.0, -1.0))) })
        assertTrue(flow.putCurveOnSpeaker(back, c2.id).written)
        assertTrue(bandsEquivalent(ours(fake.dsp.getValue(pid)).first, refined))

        // a second pass chains after the first
        val pass2 = flow.recordPass(back, c2.id, m.positions, 11_000, refined)
        assertEquals(listOf(pass.id, pass2.id), back.passesOf(c2.id).map { it.id })
    }

    // ------------------------------------------------------------------ conditions

    @Test fun `different volume, high-pass and other EQ are reported, block the pass, and each restore makes the check pass`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val session = savedSession(store, settings(OtherEqMode.OFF, hp))
        val c2 = session.curves[1]
        // the speaker: volume 40, no high-pass of this app, the speaker's other EQ on
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 40, powered = true)
        val check = flow.check(session, flow.readLive(pid))
        assertFalse(check.ok)
        assertEquals(setOf(ConditionMismatch.Kind.VOLUME, ConditionMismatch.Kind.HIGH_PASS, ConditionMismatch.Kind.OTHER_EQ), check.mismatches.map { it.what }.toSet())
        assertTrue(check.message()!!.contains("Restore the session's conditions"))

        val savesBefore = saves(); val playsBefore = room.plays
        val ex = assertThrows(RefineFlow.ConditionsDifferException::class.java) { flow.measurePass(session, c2.id, chainConfirmed = true, settleMs = 0) }
        assertEquals(3, ex.check.mismatches.size)
        assertEquals(savesBefore, saves(), "blocked: nothing written"); assertEquals(playsBefore, room.plays)
        assertEquals(40.0, fake.players.getValue(pid)["volume_level"]!!.jsonPrimitive.content.toDouble())

        // restoring is one action per mismatch, each asked for by the app
        for (m in check.mismatches) {
            val r = flow.restore(pid, m)
            assertEquals(m.what, r.what); assertTrue(r.written, r.log)
        }
        assertEquals(32.0, fake.players.getValue(pid)["volume_level"]!!.jsonPrimitive.content.toDouble())
        val cfg = fake.dsp.getValue(pid)
        assertEquals(hp, editor.ourHighPass(pid, cfg), "the high-pass is still there after the other EQ was switched off")
        assertEquals(0, editor.otherEqFilters(pid, cfg).count { it.enabled })
        val after = flow.check(session, flow.readLive(pid))
        assertTrue(after.ok, after.message().toString())
        // restoring again writes nothing
        val n = saves()
        assertFalse(flow.restore(pid, check.mismatches.first { it.what == ConditionMismatch.Kind.HIGH_PASS }).written)
        assertEquals(n, saves())

        // and the pass can now be measured, with the session's high-pass on
        val m = flow.measurePass(session, c2.id, chainConfirmed = true, settleMs = 0, beforeSpot = { i, _ -> room.position = i })
        assertEquals(2, m.positions.size)
        assertEquals(hp, engine.sessionHighPass)
        assertEquals(hp, editor.ourHighPass(pid, Json.parseObject(room.dspAtPlay.last())))
        assertTrue(bandsEquivalent(ours(Json.parseObject(room.dspAtPlay.last())).first, session.currentBandsOf(c2.id)!!))
    }

    @Test fun `an unreadable volume is reported and blocks, a curve without a fit has nothing to put on the speaker`(@TempDir dir: File) {
        val session = savedSession(FileSessionStore(dir), settings(OtherEqMode.KEEP))
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", powered = true)   // no volume_level reported
        val check = flow.check(session, flow.readLive(pid))
        assertFalse(check.ok); assertTrue(check.mismatches.isEmpty()); assertTrue(check.unreadable.isNotEmpty())
        assertThrows(RefineFlow.ConditionsDifferException::class.java) { flow.measurePass(session, session.curves[0].id, settleMs = 0) }

        val bare = SavedSession("20261204-101500-$pid-0003", 1_000, 1_000, "v", 19, pid, "Living Room", "32", MeasureKind.RAW, SessionStatus.ENDED, settings(OtherEqMode.KEEP))
        bare.positions += spot("Spot 1", true, 0.0)
        val c = bare.addCurve(settings(OtherEqMode.KEEP), 2_000)
        val ex = assertThrows(IllegalStateException::class.java) { flow.putCurveOnSpeaker(bare, c.id) }
        assertTrue(ex.message!!.contains("no fit") || ex.message!!.contains("no EQ"), ex.message)
        assertEquals(0, saves())
    }

    // ------------------------------------------------------------------ a refine never wakes the other filters without the chain question

    private fun dspOff() {
        val live = fake.dsp.getValue(pid)
        fake.dsp[pid] = JsonObject(live.toMutableMap().apply { put("enabled", kotlinx.serialization.json.JsonPrimitive(false)) })
    }
    private fun dspIsOn() = fake.dsp.getValue(pid)["enabled"]!!.jsonPrimitive.booleanOrNull == true
    private fun dspOffHolding(vararg held: String) {
        fake.dsp[pid] = FakeMaServer.obj("""{"enabled":false,"filters":[${held.joinToString(",")}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""")
    }

    @Test fun `putting a curve on a speaker whose DSP is off asks first, names what else would start, and writes nothing until confirmed`(@TempDir dir: File) {
        val session = savedSession(FileSessionStore(dir), settings(OtherEqMode.KEEP))
        val c2 = session.curves[1]
        dspOff(); val savesBefore = saves()
        val e = assertThrows(HighPassChainNeedsConfirmException::class.java) { flow.putCurveOnSpeaker(session, c2.id) }
        assertTrue(e.plan.dspWasOff && e.plan.needsConfirm)
        assertTrue(e.plan.others.any { it.contains("safety limiter") }, e.plan.others.toString())
        assertTrue(e.plan.chain.isNotEmpty(), "the chain that would run is shown")
        assertEquals(savesBefore, saves()); assertFalse(dspIsOn())
        // measurePass goes through the same question
        assertThrows(HighPassChainNeedsConfirmException::class.java) { flow.measurePass(session, c2.id, settleMs = 0) }
        assertEquals(savesBefore, saves()); assertFalse(dspIsOn())
        // confirmed: it is written and the DSP is on
        val put = flow.putCurveOnSpeaker(session, c2.id, chainConfirmed = true)
        assertTrue(put.written); assertTrue(dspIsOn()); assertEquals(savesBefore + 1, saves())
    }

    @Test fun `a refine pass on a speaker whose DSP is off and holds nothing else asks nothing and writes`(@TempDir dir: File) {
        val session = savedSession(FileSessionStore(dir), settings(OtherEqMode.KEEP))
        val c2 = session.curves[1]
        dspOffHolding()
        val savesBefore = saves()
        assertTrue(flow.putCurveOnSpeaker(session, c2.id).written)   // not confirmed: there is nothing to ask
        assertTrue(dspIsOn()); assertEquals(savesBefore + 1, saves()); assertEquals(1, filters().size)
        // over another fit of this app on the speaker: the curve's values are not in the stored record when the question is decided
        ApplyFlow.apply(conn, dsp, editor, pid, "Living Room", listOf(Band(app.roomeq.android.core.fit.BandType.PEAK, 63.0, -4.0, 4.0)), "apply", 48_000.0)
        dspOff()
        assertTrue(flow.putCurveOnSpeaker(session, c2.id).written)
        assertTrue(dspIsOn()); assertEquals(1, filters().size)
    }

    @Test fun `a refine pass on a speaker whose DSP is off with one other filter lists that one only`(@TempDir dir: File) {
        val session = savedSession(FileSessionStore(dir), settings(OtherEqMode.KEEP))
        val c2 = session.curves[1]
        dspOffHolding("""{"enabled":true,"type":"safety_limiter","ceiling":-1.0}""")
        val savesBefore = saves()
        val e = assertThrows(HighPassChainNeedsConfirmException::class.java) { flow.putCurveOnSpeaker(session, c2.id) }
        assertEquals(listOf("safety limiter"), e.plan.others)
        assertEquals(2, e.plan.chain.size, e.plan.chain.toString())
        assertTrue(e.plan.chain[0].endsWith("(this app)"), e.plan.chain.toString())
        assertEquals("safety limiter", e.plan.chain[1])
        assertEquals(savesBefore, saves()); assertFalse(dspIsOn())
    }

    @Test fun `a refine measurement that finds the DSP off asks before this app's fit switches the other filters on`(@TempDir dir: File) {
        val session = savedSession(FileSessionStore(dir), settings(OtherEqMode.KEEP))
        val c2 = session.curves[1]
        flow.putCurveOnSpeaker(session, c2.id, chainConfirmed = true)
        engine.confirmSession(engine.preflight(pid))
        dspOff(); val savesBefore = saves()
        val e = assertThrows(HighPassChainNeedsConfirmException::class.java) {
            engine.prepare(pid, MeasureKind.REFINE, 0, otherEq = OtherEqMode.KEEP, recordedOtherEq = session.otherEqState)
        }
        assertTrue(e.plan.others.any { it.contains("safety limiter") }, e.plan.others.toString())
        assertEquals(savesBefore, saves(), "nothing was written"); assertFalse(dspIsOn())
        engine.prepare(pid, MeasureKind.REFINE, 0, chainConfirmed = true, otherEq = OtherEqMode.KEEP, recordedOtherEq = session.otherEqState)
        assertTrue(dspIsOn())
    }

    @Test fun `a failed re-read of the speaker's rates during a refine pass reaches the pass's event text`(@TempDir dir: File) {
        val session = savedSession(FileSessionStore(dir), settings(OtherEqMode.KEEP))
        val c2 = session.curves[1]
        fake.fault("config/players/get", FakeMaServer.Fault.Error(9, "config broke"), times = 5)
        val put = flow.putCurveOnSpeaker(session, c2.id, chainConfirmed = true)
        assertTrue(put.written)
        assertNotNull(put.readback!!.ratesNote)
        val text = put.event(0).detail
        assertTrue(text.startsWith("applied ${put.bands.size} filters for the refine measurement"), text)
        assertTrue(text.contains("could not re-read the speaker's rates"), text)
    }

    @Test fun `a refine pass whose rates read fine has the plain event text`(@TempDir dir: File) {
        val session = savedSession(FileSessionStore(dir), settings(OtherEqMode.KEEP))
        val put = flow.putCurveOnSpeaker(session, session.curves[1].id, chainConfirmed = true)
        assertNull(put.readback!!.ratesNote)
        assertEquals("applied ${put.bands.size} filters for the refine measurement", put.event(0).detail)
    }

    private object Json {
        fun parseObject(text: String): JsonObject = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject
    }
}
