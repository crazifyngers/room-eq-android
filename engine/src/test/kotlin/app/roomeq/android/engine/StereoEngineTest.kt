package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.VariableSmoothing
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import app.roomeq.android.ma.OtherEqMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder

/**
 * Stereo Individual end to end on the host: real MaClient over TLS against the fake server (which checks saves like Music Assistant),
 * the engine, core analysis and the fitter, and a simulated left/right pair whose two sides have different rooms. Steps run in order.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class StereoEngineTest {
    private val pid = "player-1"
    private val fake = FakeMaServer()
    private lateinit var client: MaClient
    private lateinit var dsp: DspService
    private val editor = DspEditor(InMemoryFingerprintStore())
    private lateinit var stimuli: StimulusSet
    private lateinit var room: FakeRoom
    private lateinit var engine: MeasurementEngine
    private val settings = SessionSettings(pid, "Speaker 1", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT, nudgePauseMs = 2000, otherEq = OtherEqMode.KEEP)
    private val events = mutableListOf<String>()
    private lateinit var session: SavedSession
    private lateinit var fit: StoredFit
    private lateinit var before: JsonObject

    /** The right side's own room: a strong mode at 80 Hz and a dip at 1 kHz that the left side does not have. */
    private val rightRoom = listOf(
        Band(BandType.HIGH_PASS, 35.0, 0.0, 0.7071),
        Band(BandType.PEAK, 80.0, 9.0, 5.0),
        Band(BandType.PEAK, 1000.0, -5.0, 2.0),
        Band(BandType.LOW_PASS, 19000.0, 0.0, 0.7071),
    )

    @BeforeAll
    fun setUp() {
        fake.players[pid] = FakeMaServer.player(pid, "Speaker 1", volume = 40)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.playerConfigs[pid] = FakeMaServer.playerConfig(pid, sampleRates = listOf("48000||16"))
        fake.validateLikeMa = true
        fake.start()
        client = MaClient(fake.url, fake.adminToken, fake.httpClient)
        client.connect()
        dsp = DspService(client, editor, InMemorySnapshotStore())
        val base = "https://192.168.1.20:8443/s/"
        val source = object : UrlSource {
            override fun urls(rate: Int, layout: StimulusLayout): StimulusUrls {
                val sfx = layout.suffix
                return StimulusUrls("${base}roomeq-sweep-48k-5s-ref-v2$sfx.wav", "${base}roomeq-sweep-48k-5s-ref-m6db-v2$sfx.wav", "${base}roomeq-pink-48k-p65536-70s-v1$sfx.wav")
            }
        }
        stimuli = StimulusSet(48_000, { StimulusSpec.pinkPeriod(it) }, source)
        room = FakeRoom(fake, pid, stimuli)
        room.sideRoom = { side -> if (side == "R") rightRoom else null }
        engine = MeasurementEngine(client, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { events += it })
        engine.onWaitingForReady = { engine.ready() }   // a failed analysis is repeated only after a tap: no test may hang on it
    }

    @AfterAll
    fun tearDown() { client.close(); fake.stop() }

    @Test @Order(1)
    fun `output channels are read with the rates and the plan asks for the layout, then the sweeps`() {
        engine.readPlaybackRate(pid)
        assertEquals("stereo", engine.outputChannels)
        val layouts = InMemorySpeakerLayoutStore()
        val p0 = engine.channelPlan(pid, layouts)
        assertTrue(p0.needsLayout); assertFalse(p0.ready)
        layouts.put(pid, SpeakerLayout.TWO_SIDES)
        val p1 = engine.channelPlan(pid, layouts)
        assertTrue(p1.needsSweeps); assertFalse(p1.ready)
        val p2 = engine.channelPlan(pid, layouts, ChannelMode.INDIVIDUAL)
        assertTrue(p2.ready); assertEquals(ChannelMode.INDIVIDUAL, p2.mode)
        assertEquals(listOf("Speaker: Left and right pair", "Sweeps: Individual (left, then right)"), p2.facts())
    }

    @Test @Order(2)
    fun `three Individual spots measure left then right, the compression check runs once per side`() {
        engine.prepare(pid, MeasureKind.RAW, 500, otherEq = OtherEqMode.KEEP)
        session = SavedSession("20261205-120000-$pid-0001", 1_000L, 1_000L, "v0.3.1-test", 22, pid, "Speaker 1", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings)
        session.channelMode = ChannelMode.INDIVIDUAL; session.outputChannels = "stereo"; session.speakerLayout = SpeakerLayout.TWO_SIDES
        for (i in 0 until 3) {
            room.position = i
            val pair = engine.measureSpotSides(pid, "Spot ${i + 1}", i == 0, settings.sweepsPerSpot, null, settings.nudgePauseMs,
                compressionCheckSides = if (i == 0) Side.entries.toSet() else emptySet())
            session.positions += pair.left; session.positions += pair.right
            for (p in listOf(pair.left, pair.right)) if (session.compressionBySide[p.side!!] == null) p.compression?.let { session.compressionBySide[p.side!!] = CompressionCheck(it, p.quietSweep, p.repeatSweep) }
            if (i == 0) session.sideCheck = pair.sideCheck()
        }
        // 3 spots x 2 sides x 3 sweeps + 1b and 1c on each side of spot 1
        assertEquals(22, room.plays)
        val sides = room.urls.map { room.sideOf(it) }
        assertTrue(sides.all { it == "L" || it == "R" }, "every play is one side: ${room.urls.take(3)}")
        assertEquals(11, sides.count { it == "L" }); assertEquals(11, sides.count { it == "R" })
        // left block first, then the right block, in every spot
        assertEquals(listOf("L", "L", "L", "L", "L", "R", "R", "R", "R", "R"), sides.take(10))
        assertEquals(listOf(Side.L, Side.R, Side.L, Side.R, Side.L, Side.R), session.positions.map { it.side })
        assertEquals(listOf("Spot 1", "Spot 1", "Spot 2", "Spot 2", "Spot 3", "Spot 3"), session.positions.map { it.name })
        assertEquals(setOf(Side.L, Side.R), session.compressionBySide.keys)
        assertTrue(session.compressionBySide.values.all { !it.result.fired }, "no compression in the simulated speaker")
        assertEquals(SideCheck.Kind.NONE, session.sideCheck!!.kind, "two different sides: nothing to say")
        assertTrue(events.any { it.contains("Spot 2 \u00B7 Right: sweep 2 of 3") }, "the step text names the side")
    }

    @Test @Order(3)
    fun `each side is fitted to its own room and the right fit cuts the right side's mode`() {
        val params = FitParams(settings, session.positions.indices.toList())
        val so = Retune.fitSides(session, params)
        assertEquals(listOf(0, 2, 4), so.paramsLeft.includedPositions); assertEquals(listOf(1, 3, 5), so.paramsRight.includedPositions)
        val f80 = doubleArrayOf(80.0)
        val eqL = EqCurve.sumDb(so.left.bands, f80, 48_000.0)[0]; val eqR = EqCurve.sumDb(so.right.bands, f80, 48_000.0)[0]
        println("EQ at 80 Hz: left %.1f dB, right %.1f dB; filters %d / %d".format(eqL, eqR, so.left.bands.size, so.right.bands.size))
        assertTrue(eqR < eqL - 3.0, "the right side's 80 Hz mode is cut on the right only")
        for (o in listOf(so.left, so.right)) {
            assertTrue(o.summedEqMaxDb <= 0.0)
            assertTrue(o.residualRmsDb < 2.5, "each side's fit leaves its own room flat: rms ${o.residualRmsDb}")
            assertTrue(o.bands.size <= settings.maxFilters)
        }
        assertTrue(so.gainDb.isEmpty(), "no trim unless asked for")
        val c = session.addCurve(settings, 5_000L)
        assertTrue(session.fitsOf(c.id).isEmpty(), "adding a curve fits nothing")
        fit = Retune.toStoredStereo("fit-1", 6_000L, so)
        session.addFit(fit, c.id)
        assertEquals(Side.L, fit.side); assertEquals(Side.R, fit.right!!.side)
    }

    @Test @Order(4)
    fun `apply writes FL and FR bands in the one filter, read back, per-side summed max at or below 0 dB`() {
        before = client.getDsp(pid)
        val eq = session.eqOf(fit.nodeId)!!
        assertTrue(eq.stereo)
        val rb = ApplyFlow.apply(client.let { app.roomeq.android.ma.MaConnection.fixed(it) }, dsp, editor, pid, "Speaker 1", eq, "apply stereo", 48_000.0)
        val live = client.getDsp(pid)
        val ours = editor.filters(live)[rb.filterIndex].jsonObject
        val chans = ours["bands"]!!.jsonArray.map { it.jsonObject["channel"]!!.jsonPrimitive.content }
        assertEquals(eq.bands.size, chans.count { it == "FL" }); assertEquals(eq.right!!.size, chans.count { it == "FR" })
        assertEquals(chans.sortedBy { if (it == "FL") 0 else 1 }, chans, "left side first")
        for ((side, max) in rb.maxSummedBySide) assertTrue(max <= 0.0, "$side summed max $max")
        // and on a 200 000-point grid, per side
        for (s in Side.entries) {
            val f = DoubleArray(200_000) { 10.0 * Math.pow(2400.0, it / 199_999.0) }
            assertTrue(EqCurve.sumDb(eq.side(s), f, 48_000.0).max() + eq.gain(s) <= 1e-9)
        }
        // the applied state now reads Applied
        session.events += SessionEvent(7_000L, SavedSession.EVENT_APPLY, fit.id, "applied", fit.option)
        val st = AppliedState.compare(editor, pid, live, eq, null, OtherEqMode.KEEP, session.appliedEventOf(fit.nodeId)?.atMs)
        assertTrue(st.applied, st.changes.joinToString { it.text }); assertEquals(7_000L, st.atMs)
        // another choice differs, per side
        val acc = fit.eqFor(SessionMath.OPTION_ACCURATE)
        if (!appEqEquivalent(acc, eq)) {
            val d = AppliedState.compare(editor, pid, live, acc, null, OtherEqMode.KEEP, null)
            assertFalse(d.applied); assertTrue(d.changes.all { it.kind == ApplyChange.Kind.BANDS && it.side != null })
            assertEquals("Apply", d.buttonText())
        }
    }

    @Test @Order(5)
    fun `undo restores the filter as it was before the stereo apply, both sides`() {
        dsp.undo(pid)
        assertEquals(before["filters"], client.getDsp(pid)["filters"])
        assertNull(editor.locate(pid, client.getDsp(pid)))
    }

    @Test @Order(6)
    fun `a refine pass measures both sides with the curve on and refits each side`() {
        val flow = RefineFlow(app.roomeq.android.ma.MaConnection.fixed(client), engine, dsp, editor)
        val playsBefore = room.plays
        val m = flow.measurePass(session, fit.nodeId, settleMs = 0, spots = listOf("Spot 1" to true))
        assertEquals(2, m.positions.size); assertEquals(listOf(Side.L, Side.R), m.positions.map { it.side })
        assertEquals(6, room.plays - playsBefore, "1 spot x 2 sides x 3 sweeps, no compression check")
        assertTrue(m.put.written, "the curve was undone, so the refine puts it back on")
        assertTrue(appEqEquivalent(m.appliedEq, session.eqOf(fit.nodeId)!!))
        val pass = flow.recordPass(session, fit.nodeId, m.positions, 8_000L, appliedEq = m.appliedEq)
        assertNotNull(pass.appliedRight); assertTrue(appEqEquivalent(pass.appliedEq, session.eqOf(fit.nodeId)!!))
        val rf = flow.refitPass(session, pass, settings, 9_000L)
        assertNotNull(rf.right); assertEquals(MeasureKind.REFINE, rf.kind)
        assertEquals(fit.bands.size, rf.bands.size, "refine adds no filter by default (left)")
        assertEquals(fit.right!!.bands.size, rf.right!!.bands.size, "refine adds no filter by default (right)")
    }

    @Test @Order(7)
    fun `the session file keeps both sides and the export carries them`() {
        val text = SessionFile.encode(session)
        val back = SessionFile.decode(text)
        assertEquals(ChannelMode.INDIVIDUAL, back.channelMode)
        assertEquals(session.positions.map { it.side }, back.positions.map { it.side })
        assertEquals(setOf(Side.L, Side.R), back.compressionBySide.keys)
        assertEquals(SideCheck.Kind.NONE, back.sideCheck!!.kind)
        val bf = back.fits.first { it.id == fit.id }
        assertTrue(appEqEquivalent(bf.eqFor(fit.option), fit.eqFor(fit.option)))
        val bp = back.passes.single()
        assertTrue(appEqEquivalent(bp.appliedEq, session.passes.single().appliedEq))
        val ex = Json.parseToJsonElement(SessionExport.build(
            SessionExport.Context("v0.3.1", "phone", "mic", null, "ma", "", ""), settings, null, null, session.positions, null, emptyList(), session,
        )).jsonObject
        assertEquals("individual", ex["channel_mode"]!!.jsonPrimitive.content)
        assertEquals(setOf("L", "R"), ex["sides_measured"]!!.jsonObject.keys)
        val cj = ex["tree"]!!.jsonObject["curves"]!!.jsonArray[0].jsonObject
        val fj = cj["fits"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("L", "R"), fj["sides"]!!.jsonObject.keys)
        assertEquals(setOf("L", "R"), fj["chosen_sides"]!!.jsonObject.keys)
        assertNotNull(cj["last_apply"]!!.jsonObject["applied_sides"])
    }
}
