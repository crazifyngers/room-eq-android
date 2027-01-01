package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.CaptureCutShortException
import app.roomeq.android.engine.FakeRoom
import app.roomeq.android.engine.MeasurementEngine
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.SpotLevels
import app.roomeq.android.engine.SpotNames
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.eqOf
import app.roomeq.android.engine.fitSpotsChange
import app.roomeq.android.engine.syncFitSpots
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ui.kit.ValueRow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * Measuring again through the real screen and engine: which speaker set-up a spot is recorded with, and what a repeat of a kept spot
 * does to the session, its curves and the export.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class MeasureAgainRunTest {
    private val controllers = ArrayList<ActivityController<SessionActivity>>()
    private var rig: RoomRig? = null
    private val highPass = HighPass(24, 30.0)

    @After fun done() {
        controllers.forEach { runCatching { it.pause().stop() }; runCatching { it.destroy() } }; controllers.clear()
        rig?.close()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, ms: Long = 180_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) { settle(); Thread.sleep(25) }
        settle(); assertTrue("$what\n${onScreen()}", cond())
    }

    /** What the screen shows and logged, for a failure message: the CI log holds nothing else of a run. */
    private fun onScreen(): String {
        val a = controllers.lastOrNull()?.get() ?: return ""
        val asked = latest()?.takeIf { it.isShowing }?.let { d -> ShotKit.findAll(d.window!!.decorView, { it is TextView }).joinToString(" | ") { (it as TextView).text } }
        return "busy=${a.uiView.busy} banner=${a.uiView.banner.text}\ndialog=$asked\nlog=${a.log.lines.takeLast(8)}"
    }

    private fun screen(playerId: String, name: String): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java)
            .putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", playerId).putExtra("name", name)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        val a = c.setup().get(); settle()
        a.previewMic(true, Fake.cal, "calibration.txt", Fake.level); a.previewVolume(40.0); settle()
        return a
    }

    private fun rigFor(s: SavedSession, outcomes: Map<String, app.roomeq.android.engine.FitOutcome> = emptyMap()) =
        RoomRig(screen(s.playerId, s.speakerName), s, outcomes).also { rig = it }

    private fun latest(): AlertDialog? = ShadowDialog.getLatestDialog() as? AlertDialog
    private fun buttons(v: View) = ShotKit.findAll(v, { it is Button }).map { it as Button }
    private fun button(d: AlertDialog?, label: String) = d?.takeIf { it.isShowing }?.let { buttons(it.window!!.decorView).firstOrNull { b -> b.text.toString() == label } }

    /** Answers the play question when [start] opens it (the session's first measurement); a later one starts by itself. */
    private fun play(r: RoomRig, start: () -> Unit, started: () -> Boolean) {
        val plays = r.room.plays
        start(); settle()
        until("nothing started") { button(latest(), "Play test sounds") != null || r.room.plays > plays || started() }
        button(latest(), "Play test sounds")?.let { it.performClick(); settle() }
    }

    /** Runs one measurement up to its [n]th test sound, stops it there, and returns the speaker's DSP as each sound was requested. */
    private fun stopAtSound(r: RoomRig, n: Int = 1, start: () -> Unit): List<JsonObject> {
        val seen = CopyOnWriteArrayList<JsonObject>()
        r.fake.onReceive = { command, _ -> if (command == "player_queues/play_media") { seen.add(r.fake.dsp[r.pid]!!); if (seen.size == n) r.engine.cancel() } }
        play(r, start) { seen.size >= n }
        until("the measurement did not stop at sound $n: ${seen.size} heard, ${r.said.takeLast(5)}") { seen.size >= n && !r.a.uiView.busy }
        r.fake.onReceive = null
        return seen.toList()
    }

    /** Apply of the session's first fit, through the screen. */
    private fun applyFit(r: RoomRig) {
        val f = r.a.sessionRecord!!.fits.first()
        SessionActivity::class.java.declaredMethods.first { it.name == "writeApply" && it.parameterCount == 4 }.apply { isAccessible = true }
            .invoke(r.a, f, f, null, null)
        until("the fit did not get onto the speaker") { !r.a.uiView.busy && r.fitOn() }
    }

    private fun savedWithCurves(highPass: HighPass? = null) = Fake.savedSession().also { (s, _) ->
        if (highPass != null) s.settings = s.settings.copy(highPass = highPass)
    }

    // ------------------------------------------------------------------------------- the next spot is recorded raw, not as the speaker was left

    @Test fun `after a failed Measure again set-up the next spot sets the speaker up again before it plays`() {
        val (s, outcomes) = savedWithCurves(highPass)
        val r = rigFor(s, outcomes); val a = r.a
        stopAtSound(r) { a.measure() }
        applyFit(r)

        r.fake.fault("config/players/dsp/save", FakeMaServer.Fault.Error(0, "write refused"))
        val plays = r.room.plays
        a.measure(replace = "Spot 2"); settle()
        until("the set-up did not fail") { !a.uiView.busy && a.spotCardView?.failedShown == true }
        assertEquals("nothing was played", plays, r.room.plays)
        assertTrue("precondition: the fit is still on", r.fitOn())
        latest()?.dismiss(); settle()

        val at = stopAtSound(r) { a.measure() }.first()
        assertFalse("the fit is off: $at", r.fitOn(at))
        assertTrue("the high-pass runs: $at", r.highPassOn(at))
    }

    @Test fun `after a stopped refine pass the next spot is not recorded through the EQ it put on`() {
        val (s, outcomes) = savedWithCurves()
        val r = rigFor(s, outcomes); val a = r.a
        stopAtSound(r) { a.measure() }

        val curve = a.sessionRecord!!.curves.first().id
        val refine = stopAtSound(r) { a.startRefine(curve, RefineChoice(0, false)) }.first()
        assertTrue("precondition: the pass plays with the fit on: $refine", r.fitOn(refine))
        assertTrue("the fit stays on after the stop", r.fitOn())
        assertTrue("and no pass was recorded", a.sessionRecord!!.passes.isEmpty())

        val at = stopAtSound(r) { a.measure() }.first()
        assertFalse("the fit is off: $at", r.fitOn(at))
    }

    @Test fun `after an Apply the next spot, and a spot measured again, play with the fit off`() {
        val (s, outcomes) = savedWithCurves()
        val r = rigFor(s, outcomes); val a = r.a
        stopAtSound(r) { a.measure() }
        for (replace in listOf(null, "Spot 2")) {
            applyFit(r)
            val at = stopAtSound(r) { a.measure(replace = replace) }.first()
            assertFalse("measure(replace=$replace): the fit is off: $at", r.fitOn(at))
        }
    }

    // ------------------------------------------------------------------------------- a kept spot measured again

    /** [Fake.positions] with the sweeps of spot 2 recorded 20 dB quieter. */
    private val oneQuiet: List<PositionResult> = Fake.positions.mapIndexed { i, p -> if (i == 1) p.copy(signalRmsDbfs = p.signalRmsDbfs - 20) else p }

    /** A session in progress with spot 2 quiet. Its speaker here has no other EQ, so none is recorded (the chain question would come first). */
    private fun liveOneQuiet() = Fake.liveSession(oneQuiet).also { it.otherEqState = null }

    private fun stereoOneQuiet(): SavedSession {
        val s = FakeSession.stereoSession(withFit = false).first
        for (i in 2..3) s.positions[i] = s.positions[i].copy(signalRmsDbfs = s.positions[i].signalRmsDbfs - 20)
        return s
    }

    private fun ids(a: SessionActivity) = a.sessionRecord!!.positions.map { it.spotId }

    private fun tapMeasureAgain(r: RoomRig, done: () -> Boolean) {
        r.a.spotKept(null); settle()
        val quiet = latest()!!
        play(r, { button(quiet, "Measure again")!!.performClick() }, done)
    }

    @Test fun `Measure again in the quiet dialog puts the new recording in the spot's place`() {
        val r = rigFor(liveOneQuiet()); val a = r.a
        val names = a.sessionRecord!!.positions.map { it.name }
        val before = ids(a)
        val old = a.sessionRecord!!.positions[1]
        val done = { !a.uiView.busy && a.sessionRecord!!.positions.getOrNull(1)?.spotId != old.spotId }
        tapMeasureAgain(r, done)
        until("spot 2 was not replaced: ${r.said.takeLast(5)}", cond = done)
        assertEquals(names, a.sessionRecord!!.positions.map { it.name })
        assertEquals(listOf(before[0], before[2]), listOf(ids(a)[0], ids(a)[2]))
        assertFalse("a number no spot had", ids(a)[1] in before)
        assertNotEquals(old.signalRmsDbfs, a.sessionRecord!!.positions[1].signalRmsDbfs, 0.5)
    }

    @Test fun `Measure again replaces both sides of an Individual spot`() {
        val r = rigFor(stereoOneQuiet()); val a = r.a
        val before = ids(a)
        val old = a.sessionRecord!!.positions[2]
        val done = { !a.uiView.busy && a.sessionRecord!!.positions.getOrNull(2)?.spotId != old.spotId }
        tapMeasureAgain(r, done)
        until("spot 2 was not replaced: ${r.said.takeLast(5)}", cond = done)
        val now = a.sessionRecord!!.positions
        assertEquals(6, now.size)
        assertEquals(listOf(Side.L, Side.R, Side.L, Side.R, Side.L, Side.R), now.map { it.side })
        assertEquals("one spot, both sides", now[2].spotId, now[3].spotId)
        assertFalse(now[2].spotId in before)
        assertEquals(before.filterIndexed { i, _ -> i !in 2..3 }, ids(a).filterIndexed { i, _ -> i !in 2..3 })
        for (i in 2..3) assertNotEquals(old.signalRmsDbfs, now[i].signalRmsDbfs, 0.5)
    }

    @Test fun `a repeat that waits for Ready keeps the old recording until the new one is complete`() {
        val r = rigFor(liveOneQuiet()); val a = r.a
        var failed = false
        val fail: (String) -> Unit = { label -> if (label == "2" && !failed) { failed = true; throw IllegalStateException("no usable impulse response") } }
        MeasurementEngine::class.java.getDeclaredField("beforeAnalysis").apply { isAccessible = true }.set(r.engine, fail)
        val before = ids(a)
        val old = a.sessionRecord!!.positions[1]
        tapMeasureAgain(r) { false }
        fun ready() = a.spotCardView?.let { c -> buttons(c.root).firstOrNull { it.text.toString() == "Ready" && it.visibility == View.VISIBLE } }
        until("no wait for Ready: ${r.said.takeLast(5)}") { r.said.any { "waiting for Ready before sweep" in it } && ready() != null }
        assertTrue(a.uiView.busy)
        assertEquals(before, ids(a))
        assertEquals(old.signalRmsDbfs, a.sessionRecord!!.positions[1].signalRmsDbfs, 0.0)

        ready()!!.performClick(); settle()
        until("spot 2 was not replaced after Ready: ${r.said.takeLast(5)}") { !a.uiView.busy && ids(a)[1] != old.spotId }
        assertEquals(3, a.sessionRecord!!.positions.size)
    }

    private fun recordings(a: SessionActivity) = a.sessionRecord!!.positions.map { listOf(it.name, it.spotId, it.signalRmsDbfs, it.leftOut) }
    private fun fits(a: SessionActivity) = a.sessionRecord!!.fits.map { Triple(it.id, it.params.spotIds, it.bands) }

    /** A repeat of spot 2 that does not finish ([run]) leaves the recordings, their numbers and the curves as they were. */
    private fun leavesAllAsItWas(run: (RoomRig) -> Unit) {
        val (s, outcomes) = savedWithCurves()
        val r = rigFor(s, outcomes); val a = r.a
        // the fixture's fits carry no spot numbers, and without them no curve could ever say "Spots changed"
        a.sessionRecord!!.syncFitSpots()
        assertTrue("precondition: ${fits(a)}", a.sessionRecord!!.fits.isNotEmpty() && a.sessionRecord!!.fits.all { it.params.spotIds.isNotEmpty() })
        val recordings = recordings(a)
        val fits = fits(a)
        run(r)
        assertEquals(recordings, recordings(a))
        assertEquals(fits, fits(a))
        val node = a.sessionRecord!!.curves.first().id
        assertNull(a.sessionRecord!!.fitSpotsChange(a.sessionRecord!!.chosenFit(node)!!))
        a.showScreen("eq"); a.curves.openNode(node); settle()
        assertNull(ShotKit.find(a.shellView.root) { it.tag == "spots-changed" })
    }

    @Test fun `a repeat that fails after a recorded sweep changes nothing`() = leavesAllAsItWas { r ->
        r.fake.fault("player_queues/play_media", FakeMaServer.Fault.Pass)
        r.fake.fault("player_queues/play_media", FakeMaServer.Fault.Error(0, "playback refused"), 10)
        play(r, { r.a.measure(replace = "Spot 2") }) { false }
        until("the repeat did not fail: ${r.said.takeLast(5)}") { !r.a.uiView.busy && r.a.spotCardView?.failedShown == true }
        assertTrue("a sweep was played first", r.room.plays >= 1)
    }

    @Test fun `a repeat that is stopped after a recorded sweep changes nothing`() = leavesAllAsItWas { r ->
        assertEquals(2, stopAtSound(r, 2) { r.a.measure(replace = "Spot 2") }.size)
    }

    @Test fun `a repeat the speaker cuts short every time says the earlier recording is still kept`() {
        val (s, outcomes) = savedWithCurves()
        val r = rigFor(s, outcomes); val a = r.a
        val before = recordings(a)
        r.room.behaviours += FakeRoom.Behaviour(0, FakeRoom.Act.PAUSE, 2.2, report = "idle")
        fun asked() = latest()?.takeIf { it.isShowing }?.let { ShotKit.text(it.window!!.decorView) }?.takeIf { "The speaker stopped too early" in it }
        play(r, { a.measure(replace = "Spot 2") }) { asked() != null }
        until("no question about the cut-short repeat: ${r.said.takeLast(5)}") { asked() != null }
        val text = asked()!!
        assertTrue(text, "The earlier Spot 2 is still kept." in text)
        assertTrue(text, CaptureCutShortException.SWEEP in text)
        assertEquals(before, recordings(a))
        button(latest(), "Stop")!!.performClick(); settle()
    }

    // ------------------------------------------------------------------------------- an Undo and "Re-enable other EQ" write the speaker too

    @Test fun `after an Undo the next spot sets the speaker up again before it plays`() {
        val (s, outcomes) = savedWithCurves()
        val r = rigFor(s, outcomes); val a = r.a
        stopAtSound(r) { a.measure() }
        applyFit(r)
        stopAtSound(r) { a.measure() }
        assertFalse("precondition: the spot's set-up switched the fit off", r.fitOn())

        a.undo(); settle()
        until("the undo did not put the fit back") { !a.uiView.busy && r.fitOn() }
        val at = stopAtSound(r) { a.measure() }.first()
        assertFalse("the fit is off: $at", r.fitOn(at))
    }

    private fun toneOn(config: JsonObject) = config["enabled"]!!.jsonPrimitive.content.toBoolean() &&
        (config["filters"] as JsonArray).map { it.jsonObject }.single { it["type"]!!.jsonPrimitive.content == "tone_control" }["enabled"]!!.jsonPrimitive.content.toBoolean()

    /** As [stopAtSound] for a speaker with other EQ: the session first asks whether to switch it off. */
    private fun stopAtFirstSound(r: RoomRig, start: () -> Unit): JsonObject {
        val seen = CopyOnWriteArrayList<JsonObject>()
        r.fake.onReceive = { command, _ -> if (command == "player_queues/play_media") { seen.add(r.fake.dsp[r.pid]!!); r.engine.cancel() } }
        start(); settle()
        until("the measurement did not stop at its first sound: ${r.said.takeLast(5)}") {
            (button(latest(), "Play test sounds") ?: button(latest(), "Switch off and measure"))?.let { it.performClick(); settle() }
            seen.isNotEmpty() && !r.a.uiView.busy
        }
        r.fake.onReceive = null
        return seen.first()
    }

    @Test fun `after other EQ is switched back on the next spot sets the speaker up again before it plays`() {
        val (s, outcomes) = savedWithCurves()
        val r = rigFor(s, outcomes); val a = r.a
        r.fake.dsp[r.pid] = FakeMaServer.obj(
            """{"enabled":true,"filters":[{"enabled":true,"type":"tone_control","bass_level":2.0,"mid_level":0.0,"treble_level":-1.0}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""",
        )
        assertFalse("precondition: the other EQ is off for the measurement", toneOn(stopAtFirstSound(r) { a.measure() }))

        a.reenableOtherEq(); settle()
        button(latest(), "Switch on")!!.performClick(); settle()
        until("the other EQ did not come back on") { !a.uiView.busy && toneOn(r.fake.dsp[r.pid]!!) }
        val at = stopAtFirstSound(r) { a.measure() }
        assertFalse("the other EQ is off: $at", toneOn(at))
    }

    // ------------------------------------------------------------------------------- what is drawn and exported after a replace

    /** Keeps [p] as the spot [name] the way a finished measurement does. */
    private fun keep(a: SessionActivity, name: String, p: PositionResult) {
        SessionActivity::class.java.declaredMethods.first { it.name == "keepPosition" }.apply { isAccessible = true }
            .invoke(a, a.sessionRecord!!.settings, name, SpotNames.isMain(name), p, null, name); settle()
    }

    private fun result(a: SessionActivity): JsonObject = Json.parseToJsonElement(a.exportText()!!).jsonObject["result"]!!.jsonObject
    private fun used(a: SessionActivity) = (result(a)["used_positions"] as JsonArray).map { it.jsonPrimitive.content }

    @Test fun `after a replace the curve is drawn without the old recording, and Fit again exports the new one`() {
        val (s, outcomes) = savedWithCurves()
        val a = screen(s.playerId, s.speakerName); a.previewSession(s, outcomes); settle()
        val node = a.sessionRecord!!.curves.first().id
        a.showScreen("eq"); a.curves.openNode(node); settle()
        assertTrue("precondition: ${used(a)}", "Spot 2" in used(a))
        val fitsBefore = a.sessionRecord!!.fits.size

        keep(a, "Spot 2", Fake.positions[2].copy(name = "Spot 2"))
        a.showScreen("eq"); a.curves.openNode(node); settle()
        assertFalse("the old recording is not drawn any more: ${used(a)}", "Spot 2" in used(a))

        ShotKit.tagged(a.shellView.root, "spots-fit-again").performClick(); settle()
        until("the fit did not end") { !a.uiView.busy && a.sessionRecord!!.fits.size > fitsBefore }
        assertTrue("the new fit uses the new recording: ${used(a)}", "Spot 2" in used(a))
        val drawn = a.sessionRecord!!.eqOf(node)!!.bands.sortedBy { it.frequency }.map { Triple(it.frequency, it.gain, it.q) }
        val exported = (result(a)["bands"] as JsonArray).map { it.jsonObject }
            .map { b -> Triple(b["f"]!!.jsonPrimitive.double, b["gain"]!!.jsonPrimitive.double, b["q"]!!.jsonPrimitive.double) }
        assertTrue("precondition", drawn.isNotEmpty())
        assertEquals(drawn, exported)
    }

    @Test fun `the compression answer goes with the first spot's old recording`() {
        val (s, outcomes) = savedWithCurves()
        val a = screen(s.playerId, s.speakerName); a.previewSession(s, outcomes); settle()
        a.compressionChoice = "kept anyway: 2.1 dB at 45 Hz"
        keep(a, "Spot 2", Fake.positions[1])
        assertNotNull("another spot's repeat keeps it", a.compressionChoice)
        keep(a, a.sessionRecord!!.positions[0].name, Fake.positions[0].copy(compression = null))
        assertNull(a.compressionChoice)
    }

    // ------------------------------------------------------------------------------- the quiet line of an Individual row

    private fun rowText(a: SessionActivity, i: Int) = (ShotKit.tagged(a.shellView.root, "spot-$i") as ValueRow).valueView.text.toString()

    /** The first line of spot 2's row with its left and right sweeps recorded that many dB quieter. */
    private fun quietRow(left: Double, right: Double): Pair<String, String> {
        val s = FakeSession.stereoSession(withFit = false).first
        s.positions[2] = s.positions[2].copy(signalRmsDbfs = s.positions[2].signalRmsDbfs - left)
        s.positions[3] = s.positions[3].copy(signalRmsDbfs = s.positions[3].signalRmsDbfs - right)
        val a = screen(s.playerId, s.speakerName); a.previewSession(s); a.showScreen("measure"); settle()
        val worst = SpotLevels.quiet(a.sessionRecord!!.positions).first()
        return rowText(a, 1).lineSequence().first() to "${worst.side!!.word}: ${Fmt.dbU(worst.belowDb)} quieter than the other spots"
    }

    @Test fun `an Individual row names the quiet side`() {
        val (line, expected) = quietRow(left = 0.0, right = 20.0)
        assertTrue(expected, expected.startsWith(Side.R.word))
        assertEquals(expected, line)
    }

    @Test fun `with both sides quiet an Individual row names the worse one`() {
        for ((left, right, side) in listOf(Triple(14.0, 20.0, Side.R), Triple(20.0, 14.0, Side.L))) {
            val (line, expected) = quietRow(left, right)
            assertTrue(expected, expected.startsWith(side.word))
            assertEquals(expected, line)
        }
    }
}
