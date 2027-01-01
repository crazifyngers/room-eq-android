package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.widget.Button
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.AudioInput
import app.roomeq.android.engine.CaptureCutShortException
import app.roomeq.android.engine.Clock
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.MeasurementEngine
import app.roomeq.android.engine.PlainKind
import app.roomeq.android.engine.PlainState
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SpotLevels
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
import app.roomeq.android.engine.StimulusSet
import app.roomeq.android.engine.StimulusSpec
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.fitSpotsChange
import app.roomeq.android.engine.nextSpotNumber
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.EqBand
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.OurEq
import app.roomeq.android.ui.kit.ValueRow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The checks of a measured spot (a speaker that stops early, a much quieter spot), the popup card of the running spot, and leaving a
 * spot out or deleting it, used together.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class SpotChecksTogetherTest {
    private val PID = "up_speaker_a"
    private val NAME = "Speaker A"
    private val NB = "\u00A0"
    private val controllers = ArrayList<ActivityController<SessionActivity>>()
    private var rig: Rig? = null

    // the screens go first: destroying one stops its engine and shuts its Ui; then the connection and the fake server
    @After fun done() {
        controllers.forEach { runCatching { it.pause().stop() }; runCatching { it.destroy() } }; controllers.clear()
        rig?.close()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, ms: Long = 60_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) { settle(); Thread.sleep(25) }
        settle(); assertTrue(what, cond())
    }

    private fun screen(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java)
            .putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", PID).putExtra("name", NAME)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        val a = c.setup().get(); settle()
        a.previewMic(true, Fake.cal, "calibration.txt", Fake.level); a.previewVolume(40.0); settle()
        return a
    }

    /** A session screen with [positions] kept, on the Measure tab. */
    private fun measured(positions: List<PositionResult>): SessionActivity {
        val a = screen(); a.previewSession(Fake.liveSession(positions)); a.showScreen("measure"); settle()
        return a
    }

    /** [Fake.positions] with the sweep level of the spot at each index lowered by that many dB. */
    private fun quieter(vararg by: Pair<Int, Double>): List<PositionResult> {
        val d = by.toMap()
        return Fake.positions.mapIndexed { i, p -> p.copy(signalRmsDbfs = p.signalRmsDbfs - (d[i] ?: 0.0)) }
    }

    private fun latest(): AlertDialog? = ShadowDialog.getLatestDialog() as? AlertDialog
    private fun dialogText(d: AlertDialog) = ShotKit.text(d.window!!.decorView)
    private fun buttons(d: AlertDialog) = ShotKit.findAll(d.window!!.decorView, { it is Button }).map { it as Button }
    private fun click(d: AlertDialog, label: String) { buttons(d).first { it.text.toString() == label }.performClick(); settle() }

    /** Keeps [p] as the spot [name] the way a finished measurement does ([replace]: the spot it was measured again for). */
    private fun keep(a: SessionActivity, name: String, p: PositionResult, replace: String?) {
        val m = SessionActivity::class.java.declaredMethods.first { it.name == "keepPosition" }.apply { isAccessible = true }
        m.invoke(a, a.sessionRecord!!.settings, name, false, p, null, replace); settle()
    }

    private val exceptionName = Regex("[A-Za-z]+(Exception|Error)\\b")

    // ------------------------------------------------------------------ a speaker that stops early, through the real engine

    /**
     * The mic and the clock of a speaker that stops early: after each play command the noise is heard for one second, then the room is
     * quiet again. Time passes only while the engine sleeps.
     */
    private class StoppingRoom(private val plays: () -> Int) : AudioInput, Clock {
        override val sampleRate = 48_000
        @Volatile private var sink: ((FloatArray, Int) -> Unit)? = null
        @Volatile private var now = 0L
        private var before = 0
        private var heard = 0
        override fun start(sink: (FloatArray, Int) -> Unit) { before = plays(); heard = 0; this.sink = sink }
        override fun stop() { sink = null }
        override fun blockTimeNanos(): Long = now * 1_000_000
        override fun nowMs(): Long = now
        override fun sleep(ms: Long) {
            now += ms
            val out = sink ?: return
            val n = (ms * 48).toInt()
            val loud = plays() > before && heard < sampleRate
            if (loud) heard += n
            val level = if (loud) 0.1f else 0.0005f
            out(FloatArray(n) { if (it % 2 == 0) level else -level }, n)
        }
    }

    /** A moving-mic session with two kept spots, whose engine talks to a fake Music Assistant and hears a [StoppingRoom]. */
    private inner class Rig {
        val fake = FakeMaServer()
        private val conn: MaConnection
        val dsp: DspService
        val a: SessionActivity

        fun plays() = fake.commandsReceived("player_queues/play_media").size

        init {
            fake.players[PID] = FakeMaServer.player(PID, NAME, volume = 40, powered = true)
            fake.dsp[PID] = FakeMaServer.obj(FakeMaServer.EMPTY_DSP)
            fake.start()
            conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000)
            val editor = DspEditor(InMemoryFingerprintStore())
            dsp = DspService(conn, editor, InMemorySnapshotStore())
            a = screen()
            val settings = Fake.settings.copy(playerId = PID, speakerName = NAME, mode = MeasureMode.MOVING_MIC, movingMicSeconds = 12.0)
            val s = SavedSession("rig1", 1_000L, 1_000L, "v-test", 1, PID, NAME, "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings)
            s.positions += Fake.positions.take(2)
            a.previewSession(s); a.modeMoving = true; a.mmSeconds = settings.movingMicSeconds; a.sweeps = settings.sweepsPerSpot
            val room = StoppingRoom { plays() }
            val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
            a.engine = MeasurementEngine(conn, dsp, editor, room, stimuli, clock = room, progress = { m -> a.uiView.post { a.progress(m) } })
            settle()
        }

        /** Starts the session's first measurement, answers the play question, and returns the dialog that ends it. */
        fun firstRun(replace: String?): AlertDialog {
            a.measure(replace = replace)
            until("the play question did not open") { latest()?.let { d -> buttons(d).any { it.text.toString() == "Play test sounds" } } == true }
            val ask = latest()!!
            click(ask, "Play test sounds")
            return tooEarly(ask)
        }

        /** The next \"stopped too early\" dialog after [after]. */
        fun tooEarly(after: AlertDialog): AlertDialog {
            until("the speaker-stopped dialog did not open") { latest().let { it != null && it !== after && "The speaker stopped too early" in dialogText(it) } }
            return latest()!!
        }

        fun close() { conn.close(); fake.stop() }
    }

    private fun newRig() = Rig().also { rig = it }

    @Test fun `after three cut-short tries the failed card stays under the dialog, and Stop closes it`() {
        val r = newRig(); val a = r.a
        val d = r.firstRun(replace = null)
        assertEquals("tried three times", 3, r.plays())
        assertTrue(dialogText(d), "so Moving mic 3 was not kept." in dialogText(d))
        val card = a.spotCardView!!
        assertTrue(card.failedShown); assertTrue(card.root.isShowing)
        assertEquals("This spot did not finish", card.instructionText)
        assertTrue(card.detailText, CaptureCutShortException.NOISE in card.detailText)
        val tries = card.shownSteps.filter { it.kind == PlainKind.SWEEP }
        assertEquals(listOf("Record while the mic moves", "Record again", "Record again (try 3)"), tries.map { it.title })
        assertEquals(listOf(PlainState.REPEATED, PlainState.REPEATED, PlainState.FAILED), tries.map { it.state })
        assertEquals("${CaptureCutShortException.NOISE}. Not used.", tries[0].note)
        assertFalse(ShotKit.text(card.root), exceptionName.containsMatchIn(ShotKit.text(card.root)))

        click(d, "Stop")
        assertNull(a.spotCardView); assertFalse(card.root.isShowing)
        assertEquals("nothing more is played", 3, r.plays())
        assertEquals(2, a.sessionRecord!!.positions.size)
    }

    @Test fun `Try again closes the failed card and the new measurement has its own`() {
        val r = newRig(); val a = r.a
        val d = r.firstRun(replace = null)
        val card = a.spotCardView!!
        assertTrue(card.failedShown)

        click(d, "Try again")
        assertFalse("the failed card goes first", card.root.isShowing)
        until("no card for the new measurement") { a.spotCardView != null && a.spotCardView !== card }
        val second = r.tooEarly(d)
        assertEquals("measured again, three tries", 6, r.plays())
        val next = a.spotCardView!!
        assertNotSame(card, next); assertTrue(next.root.isShowing)
        click(second, "Stop")
        assertNull(a.spotCardView)
    }

    /** This app's filters in [config]: on or off. */
    private fun eqOn(config: JsonObject): List<Boolean> = (config["filters"] as JsonArray).map { it.jsonObject }
        .filter { it["type"]!!.jsonPrimitive.content == "parametric_eq" }.map { it["enabled"]!!.jsonPrimitive.content.toBoolean() }

    @Test fun `a spot measured again after an Apply sets the speaker up raw again before it plays`() {
        val r = newRig(); val a = r.a
        val first = r.firstRun(replace = "Spot 2")
        assertTrue(dialogText(first), "The earlier Spot 2 is still kept." in dialogText(first))
        click(first, "Stop")

        r.dsp.applyCorrection(PID, OurEq(listOf(EqBand(100.0, 1.0, -3.0))))
        assertEquals("precondition: the fit is on", listOf(true), eqOn(r.fake.dsp[PID]!!))
        val atPlay = CopyOnWriteArrayList<List<Boolean>>()
        r.fake.onReceive = { command, _ -> if (command == "player_queues/play_media") atPlay.add(eqOn(r.fake.dsp[PID]!!)) }
        a.measure(replace = "Spot 2")
        val d = r.tooEarly(first)
        assertEquals(3, atPlay.size)
        assertTrue("the fit is off at every play: $atPlay", atPlay.all { it == listOf(false) })
        click(d, "Stop")
        assertEquals(listOf("Spot 1 (MLP)", "Spot 2"), a.sessionRecord!!.positions.map { it.name })
    }

    // ------------------------------------------------------------------ what the card says about a repeated sweep

    @Test fun `a sweep repeated because the speaker stopped reads plainly on the card`() {
        val a = measured(Fake.positions.take(2))
        val m = StepChecklist(StepPlan("Spot 3", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, firstSpot = false, prepares = false, title = "Spot 3")).also { it.speakerChecked("40$NB%") }
        val card = a.previewSpotCard(m, null)
        for (msg in listOf(
            "Spot 3: sweep 1 of 3",
            "Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound",
            "Starting the test sound: https://ha.example.invalid/local/room-eq/sweep.flac",
            "Music Assistant reports Speaker A playing after 0.9${NB}s",
            "Timing reference found 1203${NB}ms after the play command (52${NB}dB above the room noise)",
            "Music Assistant reports Speaker A paused 1.5${NB}s after the first timing reference, before the sweep can have ended: stopping the recording",
            "Stopping playback and clearing the queue",
            "Queue stopped and cleared",
            "Discarding this capture: ${CaptureCutShortException.SWEEP}",
            "Redo: the queue was stopped and cleared; letting the room go quiet for 2${NB}s, then doing the sweep once more (repeat 1 of 2)",
        )) a.progress(msg)
        settle()

        val tries = card.shownSteps.filter { it.kind == PlainKind.SWEEP }
        assertEquals(listOf("Sweep 1 of 3", "Sweep 1 again"), tries.take(2).map { it.title })
        assertEquals(listOf(PlainState.REPEATED, PlainState.RUNNING), tries.take(2).map { it.state })
        assertEquals("${CaptureCutShortException.SWEEP}. Not used.", tries[0].note)
        assertEquals("Repeating sweep 1", card.detailText)
        val list = ShotKit.text(ShotKit.tagged(card.root, "spot-card-steps"))
        assertTrue(list, "Sweep 1 again" in list && "${CaptureCutShortException.SWEEP}. Not used." in list)
        assertFalse(ShotKit.text(card.root), exceptionName.containsMatchIn(ShotKit.text(card.root)))

        ShotKit.tagged(card.root, "spot-card-details").performClick(); settle()
        val details = ShotKit.text(ShotKit.tagged(card.root, "spot-card-log"))
        assertTrue(details, CaptureCutShortException.SWEEP in details)
        assertFalse(details, exceptionName.containsMatchIn(details))
    }

    // ------------------------------------------------------------------ a much quieter spot: its row and its menu

    private val quietWords = "quieter than the other spots"
    private fun row(a: SessionActivity, i: Int) = ShotKit.tagged(a.shellView.root, "spot-$i") as ValueRow
    private fun rowText(a: SessionActivity, i: Int) = row(a, i).valueView.text.toString()
    private fun tile(a: SessionActivity, i: Int, lead: String) = ShotKit.find(row(a, i)) { it.tag == "lead-$lead" }
    private fun menu(a: SessionActivity, i: Int) = run { ShotKit.tagged(a.shellView.root, "spot-$i-more").performClick(); settle(); a.measureTab.openSheet!! }
    /** The warning the level check gives for the one spot it names now. */
    private fun warning(a: SessionActivity) = "${Fmt.dbU(SpotLevels.quiet(a.sessionRecord!!.positions).single().belowDb)} $quietWords"

    @Test fun `a quiet spot warns on its row and in its menu, and left out it is no longer compared with`() {
        // spot 3 is 9 dB down as well, which spot 2 hides: against spot 1 alone it is quiet too
        val a = measured(quieter(1 to 20.0, 2 to 9.0))
        assertEquals("precondition", listOf("Spot 2"), SpotLevels.quiet(a.sessionRecord!!.positions).map { it.name })
        val warn = warning(a)
        assertTrue(rowText(a, 1), rowText(a, 1).startsWith(warn))
        assertNotNull(tile(a, 1, "warn"))
        assertFalse(rowText(a, 2), quietWords in rowText(a, 2))

        val sheet = menu(a, 1)
        assertTrue(ShotKit.text(sheet), warn in ShotKit.text(sheet))
        ShotKit.tagged(sheet, "spot-leave-out").performClick(); settle()

        assertEquals(MeasureTab.LEFT_OUT, rowText(a, 1))
        assertNotNull(tile(a, 1, "neutral"))
        assertEquals("spot 3 is now held against the kept spots only", listOf("Spot 3"), SpotLevels.quiet(a.sessionRecord!!.positions).map { it.name })
        assertTrue(rowText(a, 2), rowText(a, 2).startsWith(warning(a)))

        val again = menu(a, 1)
        assertFalse(ShotKit.text(again), quietWords in ShotKit.text(again))
        assertNotNull(ShotKit.find(again) { it.tag == "spot-use" })
    }

    @Test fun `a quiet spot is deleted from its menu and the warning goes with it`() {
        val a = measured(quieter(1 to 20.0))
        assertTrue(rowText(a, 1), rowText(a, 1).startsWith(warning(a)))
        ShotKit.tagged(menu(a, 1), "spot-delete").performClick(); settle()
        click(latest()!!, "Delete")
        assertEquals(listOf("Spot 1 (MLP)", "Spot 3"), a.sessionRecord!!.positions.map { it.name })
        assertFalse(ShotKit.text(a.shellView.root), quietWords in ShotKit.text(a.shellView.root))
    }

    @Test fun `after a kept quiet spot is deleted, a new quiet spot with its name is asked about again`() {
        val positions = quieter(2 to 20.0)
        val a = measured(positions)
        a.spotKept(null); settle()
        val first = latest()!!
        assertTrue(dialogText(first), "Spot 3 is " in dialogText(first))
        click(first, "Keep")
        a.spotKept(null); settle()
        assertSame("a kept spot is not asked about again", first, latest())

        a.deleteSpot(a.sessionRecord!!.positions.first { it.name == "Spot 3" }.spotId); settle()
        assertEquals("the next spot gets the same name", 3, a.sessionRecord!!.nextSpotNumber())
        keep(a, "Spot 3", positions[2], replace = null)
        val second = latest()!!
        assertNotSame(first, second)
        assertTrue(second.isShowing)
        assertTrue(dialogText(second), "A spot is much quieter" in dialogText(second) && "Spot 3 is " in dialogText(second))
    }

    // ------------------------------------------------------------------ measured again with a curve fitted

    @Test fun `a spot measured again with a curve fitted keeps the filters, says the spots changed, and fits again`() {
        val (s, outcomes) = Fake.savedSession()
        s.positions[1] = s.positions[1].copy(signalRmsDbfs = s.positions[1].signalRmsDbfs - 20)
        val a = screen(); a.previewSession(s, outcomes); settle()
        val session = a.sessionRecord!!
        val node = session.curves.first().id
        a.showScreen("eq"); a.curves.openNode(node); settle()
        assertNull(ShotKit.find(a.shellView.root) { it.tag == "spots-changed" })
        val filters = session.fits.map { it.bands }
        val chosen = session.chosenFit(node)!!

        keep(a, "Spot 2", Fake.positions[1], replace = "Spot 2")
        a.showScreen("eq"); a.curves.openNode(node); settle()
        assertEquals(listOf("Spot 1 (MLP)", "Spot 2", "Spot 3"), session.positions.map { it.name })
        assertEquals("no filter changes by itself", filters, session.fits.map { it.bands })
        assertSame(chosen, session.chosenFit(node))
        assertNotNull(session.fitSpotsChange(chosen))
        val notice = ShotKit.tagged(a.shellView.root, "spots-changed")
        assertTrue(ShotKit.text(notice), "deleted or measured again" in ShotKit.text(notice))
        assertNotNull(a.exportText())

        ShotKit.tagged(a.shellView.root, "spots-fit-again").performClick(); settle()
        until("the fit did not end", ms = 120_000) { !a.uiView.busy && session.fits.size > filters.size }
        assertNull(session.fitSpotsChange(session.chosenFit(node)!!))
        assertNull(ShotKit.find(a.shellView.root) { it.tag == "spots-changed" })
        assertNotNull(a.exportText())
    }
}
