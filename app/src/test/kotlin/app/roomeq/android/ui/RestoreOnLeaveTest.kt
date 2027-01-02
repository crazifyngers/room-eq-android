package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.engine.AudioInput
import app.roomeq.android.engine.InputDeviceId
import app.roomeq.android.engine.eqOf
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.toOurEq
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OurEq
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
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
 * Leaving a session that changed the speaker's sound settings offers to put them back: the speaker must then hold the whole chain it had
 * before the session, whatever the session wrote in between, with or without a fit of this app.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class RestoreOnLeaveTest {
    private val controllers = ArrayList<ActivityController<SessionActivity>>()
    private var rig: RoomRig? = null

    @After fun done() {
        controllers.forEach { runCatching { it.pause().stop() }; runCatching { it.destroy() } }; controllers.clear()
        rig?.close()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 180_000
        while (!cond() && System.currentTimeMillis() < end) { settle(); Thread.sleep(25) }
        settle()
        val a = controllers.last().get()
        assertTrue("$what\nbusy=${a.uiView.busy} banner=${a.uiView.banner.text}\nlog=${a.log.lines.takeLast(8)}", cond())
    }

    private fun latest(): AlertDialog? = ShadowDialog.getLatestDialog() as? AlertDialog
    private fun button(label: String): Button? = latest()?.takeIf { it.isShowing }?.let { d ->
        ShotKit.findAll(d.window!!.decorView, { v: View -> v is Button }).map { it as Button }.firstOrNull { it.text.toString() == label }
    }
    private fun click(label: String) { button(label)!!.performClick(); settle() }

    private fun config(json: String) = FakeMaServer.obj("""{"enabled":true,"filters":[$json],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""")

    private val toneControl = """{"enabled":true,"type":"tone_control","bass_level":2.0,"mid_level":0.0,"treble_level":-1.0}"""

    /** What the next [speaker] records from. */
    private var microphone: (AudioInput) -> AudioInput = { it }

    /** A session screen on a speaker with [filters] of the user's and nothing of this app's. */
    private fun speaker(filters: String = ""): RoomRig {
        val (s, outcomes) = Fake.savedSession()
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java)
            .putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", s.playerId).putExtra("name", s.speakerName)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        val a = c.setup().get(); settle()
        a.previewMic(true, Fake.cal, "calibration.txt", Fake.level); a.previewVolume(40.0); settle()
        val r = RoomRig(a, s, outcomes, microphone).also { rig = it }
        r.fake.dsp[r.pid] = config(filters)
        return r
    }

    /**
     * [speaker] that had this app's fit ("fit A") on before the session, and [otherFilters] of the user's.
     * Returns the rig and the speaker's config as it was before the session.
     */
    private fun speakerWithFitA(otherFilters: String = "", fitA: (RoomRig) -> OurEq = { defaultFit() }): Pair<RoomRig, JsonObject> {
        val r = speaker(otherFilters)
        AppState.dspService().applyCorrection(r.pid, fitA(r), "apply fit A")
        assertTrue("precondition: fit A is on", r.fitOn())
        return r to r.fake.dsp[r.pid]!!
    }

    private fun defaultFit() = listOf(Band(BandType.PEAK, 63.0, -4.0, 5.0), Band(BandType.PEAK, 1000.0, -2.0, 1.0)).toOurEq()

    /** Starts [start], answers the questions on the way, stops it at its first test sound and returns the DSP it played through. */
    private fun stopAtFirstSound(r: RoomRig, start: () -> Unit): JsonObject {
        val seen = CopyOnWriteArrayList<JsonObject>()
        r.fake.onReceive = { command, _ -> if (command == "player_queues/play_media") { seen.add(r.fake.dsp[r.pid]!!); r.engine.cancel() } }
        start(); settle()
        until("the measurement did not stop at its first sound: ${r.said.takeLast(5)}") {
            (button("Play test sounds") ?: button("Switch off and measure"))?.let { it.performClick(); settle() }
            seen.isNotEmpty() && !r.a.uiView.busy
        }
        r.fake.onReceive = null
        return seen.first()
    }

    /** What runs, readable in a failure message. */
    private fun chain(c: JsonObject) = "DSP ${c["enabled"]!!.jsonPrimitive.content}: " + (c["filters"] as JsonArray).map { it.jsonObject }.joinToString { f ->
        val bands = (f["bands"] as? JsonArray)?.joinToString(",") { b -> "${b.jsonObject["frequency"]!!.jsonPrimitive.content}/${b.jsonObject["gain"]!!.jsonPrimitive.content}" }
        "${f["type"]!!.jsonPrimitive.content} on=${f["enabled"]!!.jsonPrimitive.content}" + (bands?.let { " [$it]" } ?: "")
    }

    /** Back, "Put them back and leave": the screen closing is the app saying it worked. */
    private fun leaveAndPutBack(r: RoomRig) {
        fun asked() = button("Put them back and leave")
        r.a.onBackPressed(); settle()
        if (asked() == null) { r.a.onBackPressed(); settle() }   // the first Back only closed a pushed curve
        click("Put them back and leave")
        until("the session did not close") { r.a.isFinishing }
    }

    @Test fun `leaving after a measured spot puts the previous fit back`() {
        val (r, before) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        assertNotEquals("precondition: the set-up switched fit A off", chain(before), chain(r.fake.dsp[r.pid]!!))

        leaveAndPutBack(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
        assertEquals("the session's undo steps are gone, the one before it stays", "apply fit A", AppState.snapshots.last(r.pid)?.label)
        assertNotNull("the fit is still known as this app's", AppState.editor.locate(r.pid, r.fake.dsp[r.pid]!!, resolve = false))
    }

    @Test fun `leaving after a refine pass was the session's first write and was stopped puts the previous fit back`() {
        val (r, before) = speakerWithFitA()
        val curve = r.a.sessionRecord!!.curves.first().id
        stopAtFirstSound(r) { r.a.startRefine(curve, RefineChoice(0, false)) }
        assertTrue("precondition: the pass left the curve's EQ on", r.fitOn())
        assertNotEquals("precondition: not fit A", chain(before), chain(r.fake.dsp[r.pid]!!))

        leaveAndPutBack(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
        assertEquals("apply fit A", AppState.snapshots.last(r.pid)?.label)
    }

    @Test fun `leaving after an Apply asks nothing`() {
        val (r, _) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        applyFit(r)
        val applied = chain(r.fake.dsp[r.pid]!!)

        leaveUnasked(r)
        assertEquals(applied, chain(r.fake.dsp[r.pid]!!))
    }

    @Test fun `leaving after an Apply and another spot puts the applied fit back`() {
        val (r, _) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        applyFit(r)
        val applied = r.fake.dsp[r.pid]!!
        stopAtFirstSound(r) { r.a.measure() }

        leaveAndPutBack(r)
        assertEquals(chain(applied), chain(r.fake.dsp[r.pid]!!))
    }

    @Test fun `leaving after an Undo brought the previous fit back asks nothing`() {
        val (r, before) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        r.a.undo(); settle()
        until("the undo did not put the fit back") { !r.a.uiView.busy && r.fitOn() }

        leaveUnasked(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
    }

    @Test fun `leaving after an Undo of the refine write still puts the previous fit back`() {
        val (r, before) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        val curve = r.a.sessionRecord!!.curves.first().id
        stopAtFirstSound(r) { r.a.startRefine(curve, RefineChoice(0, false)) }
        r.a.undo(); settle()
        until("the undo did not take the curve's EQ off") { !r.a.uiView.busy && !r.fitOn() }

        leaveAndPutBack(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
    }

    private fun refine(r: RoomRig) = stopAtFirstSound(r) { r.a.startRefine(r.a.sessionRecord!!.curves.first().id, RefineChoice(0, false)) }

    /** Leaves without an Apply, taking the offer: the whole chain must be [before] again. */
    private fun assertPutBack(r: RoomRig, before: JsonObject) {
        assertNotEquals("precondition: the session left the speaker changed", chain(before), chain(r.fake.dsp[r.pid]!!))
        leaveAndPutBack(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
        assertEquals(before["filters"], r.fake.dsp[r.pid]!!["filters"])
    }

    @Test fun `leaving after a measured spot switches the user's own EQ back on when there was no fit`() {
        val r = speaker(toneControl)
        val before = r.fake.dsp[r.pid]!!
        stopAtFirstSound(r) { r.a.measure() }
        assertPutBack(r, before)
    }

    @Test fun `leaving after a measured spot takes the session's high-pass off a speaker without a fit`() {
        val r = speaker()
        val before = r.fake.dsp[r.pid]!!
        r.a.highPassView.set(HighPass(24, 30.0))
        stopAtFirstSound(r) { r.a.measure() }
        assertTrue("precondition: the set-up added the high-pass", r.highPassOn())
        assertPutBack(r, before)
    }

    @Test fun `leaving after a stopped refine pass on a speaker without a fit takes the curve's EQ off`() {
        val r = speaker()
        val before = r.fake.dsp[r.pid]!!
        refine(r)
        assertTrue("precondition: the pass left the curve's EQ on", r.fitOn())
        assertPutBack(r, before)
    }

    @Test fun `leaving after a stopped refine pass of the fit that was on switches the other EQ back on`() {
        val (r, before) = speakerWithFitA(toneControl) { rig -> rig.a.sessionRecord!!.let { it.eqOf(it.curves.first().id)!!.toOurEq() } }
        stopAtFirstSound(r) { r.a.measure() }
        refine(r)
        assertTrue("precondition: the pass put fit A back on", r.fitOn())
        assertEquals("precondition: with the other EQ still off", chain(before).replace("tone_control on=true", "tone_control on=false"), chain(r.fake.dsp[r.pid]!!))
        assertPutBack(r, before)
    }

    /** Apply of the session's first fit, through the screen. */
    private fun applyFit(r: RoomRig) {
        val f = r.a.sessionRecord!!.fits.first()
        SessionActivity::class.java.declaredMethods.first { it.name == "writeApply" && it.parameterCount == 4 }.apply { isAccessible = true }
            .invoke(r.a, f, f, null, null)
        until("the fit did not get onto the speaker") { !r.a.uiView.busy && r.fitOn() }
    }

    /** Back: the session closes without a question about the previous fit. */
    private fun leaveUnasked(r: RoomRig) {
        r.a.onBackPressed(); settle()
        if (!r.a.isFinishing && button("Put them back and leave") == null) { r.a.onBackPressed(); settle() }   // the first Back only closed a pushed curve
        assertNull("nothing to turn back on", button("Put them back and leave"))
        assertTrue("the session did not close", r.a.isFinishing)
    }

    @Test fun `leaving after a stopped refine pass puts the previous fit back`() {
        val (r, before) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        val curve = r.a.sessionRecord!!.curves.first().id
        stopAtFirstSound(r) { r.a.startRefine(curve, RefineChoice(0, false)) }
        assertTrue("precondition: the pass left the curve's EQ on", r.fitOn())

        leaveAndPutBack(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
    }

    @Test fun `leaving after a stopped refine pass and another spot puts the previous fit back`() {
        val (r, before) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        val curve = r.a.sessionRecord!!.curves.first().id
        stopAtFirstSound(r) { r.a.startRefine(curve, RefineChoice(0, false)) }
        stopAtFirstSound(r) { r.a.measure() }

        leaveAndPutBack(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
    }

    @Test fun `leaving after other EQ was switched back on keeps it on and puts the previous fit back`() {
        val (r, before) = speakerWithFitA(toneControl)
        stopAtFirstSound(r) { r.a.measure() }
        r.a.reenableOtherEq(); settle()
        click("Switch on")
        until("the other EQ did not come back on") { !r.a.uiView.busy && "tone_control on=true" in chain(r.fake.dsp[r.pid]!!) }

        leaveAndPutBack(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
    }

    // ------------------------------------------------------------------ the three ways out, and "Leave as it is"

    private enum class Way(val title: String) { BACK("Leave the session?"), HEADER("Leave the session?"), NEW_CONDITIONS("Leave this session?") }

    private fun ask(r: RoomRig, way: Way) {
        fun go() {
            when (way) {
                Way.BACK -> r.a.onBackPressed()
                Way.HEADER -> ShotKit.tagged(r.a.shellView.root, "header-back").performClick()
                Way.NEW_CONDITIONS -> r.a.startNewSession()
            }
            settle()
        }
        go()
        if (way != Way.NEW_CONDITIONS && button("Leave as it is") == null) go()   // the first only closed a pushed curve
        assertNotNull("$way asks", button("Leave as it is"))
        val texts = ShotKit.findAll(latest()!!.window!!.decorView, { v: View -> v is TextView }).map { (it as TextView).text.toString() }
        assertTrue("$way: $texts", way.title in texts)
        assertTrue("$way says what leaving it means: $texts", texts.any { "the speaker stays as it is now" in it })
    }

    /** The speaker's undo entries, newest first (popped and pushed back). */
    private fun undoEntries(r: RoomRig): List<String> {
        val all = generateSequence { AppState.snapshots.pop(r.pid) }.toList()
        all.asReversed().forEach { AppState.snapshots.push(it) }
        return all.map { "${it.label} @${it.takenAtMillis}" }
    }

    /** A measured spot, then a change by hand in Music Assistant. Returns the rig and the speaker as the hand left it. */
    private fun measuredThenChangedByHand(): Pair<RoomRig, JsonObject> {
        val (r, before) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        val hand = JsonObject(r.fake.dsp[r.pid]!! + ("output_gain" to JsonPrimitive(-3.0)))
        r.fake.dsp[r.pid] = hand
        assertNotEquals("precondition: not as before the session", chain(before), chain(hand))
        return r to hand
    }

    private fun leavesAsItIs(way: Way) {
        val (r, hand) = measuredThenChangedByHand()
        assertLeavesAsItIs(r, way, hand)
    }

    /** "Leave as it is" on [way]: the session closes, the speaker keeps [hand] and every undo entry. */
    private fun assertLeavesAsItIs(r: RoomRig, way: Way, hand: JsonObject) {
        val undo = undoEntries(r)
        assertTrue("precondition: the session has an undo entry over the one before it: $undo", undo.size > 1)
        ask(r, way)
        val writes = CopyOnWriteArrayList<String>()
        r.fake.onReceive = { command, _ -> if (listOf("save", "apply_preset", "players/cmd", "play_media", "player_queues/clear").any { it in command }) writes.add(command) }

        click("Leave as it is")
        until("the session did not close") { r.a.isFinishing }
        Thread.sleep(300); settle()   // a late write would show up here
        r.fake.onReceive = null

        assertEquals("nothing is written to the speaker", emptyList<String>(), writes.toList())
        assertEquals("the speaker, with the change by hand", hand, r.fake.dsp[r.pid])
        assertEquals("Undo still works later", undo, undoEntries(r))
        assertTrue(r.a.log.lines.any { "left the speaker's sound settings as they are" in it })
        val next = shadowOf(r.a).nextStartedActivity
        if (way == Way.NEW_CONDITIONS) {
            assertEquals(SessionActivity::class.java.name, next?.component?.className)
            assertEquals(r.pid, next?.getStringExtra("player_id"))
        } else assertNull("no other screen", next)
    }

    @Test fun `Back and Leave as it is writes nothing and keeps the undo entries`() = leavesAsItIs(Way.BACK)

    @Test fun `the header's back and Leave as it is writes nothing and keeps the undo entries`() = leavesAsItIs(Way.HEADER)

    @Test fun `a new session with Leave as it is writes nothing and keeps the undo entries`() = leavesAsItIs(Way.NEW_CONDITIONS)

    private fun cancelStays(way: Way) {
        val (r, hand) = measuredThenChangedByHand()
        val undo = undoEntries(r)
        ask(r, way)
        click("Cancel")
        assertTrue("the session stays open", !r.a.isFinishing)
        assertNull("no other screen", shadowOf(r.a).nextStartedActivity)
        assertEquals(hand, r.fake.dsp[r.pid])
        assertEquals(undo, undoEntries(r))
        ask(r, way)   // and it asks again
    }

    @Test fun `Cancel on Back stays`() = cancelStays(Way.BACK)

    @Test fun `Cancel on the header's back stays`() = cancelStays(Way.HEADER)

    @Test fun `Cancel on a new session stays`() = cancelStays(Way.NEW_CONDITIONS)

    private fun putsBack(way: Way) {
        val (r, before) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        ask(r, way)
        click("Put them back and leave")
        until("the session did not close") { r.a.isFinishing }
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
        assertEquals("apply fit A", AppState.snapshots.last(r.pid)?.label)
        assertEquals(way == Way.NEW_CONDITIONS, shadowOf(r.a).nextStartedActivity != null)
    }

    @Test fun `the header's back can put them back`() = putsBack(Way.HEADER)

    @Test fun `a new session can put them back first`() = putsBack(Way.NEW_CONDITIONS)

    /** The next session takes the speaker as it finds it as its "before", not what the left session remembered. */
    @Test fun `after Leave as it is the new session remembers the speaker as it was left`() {
        val (r, hand) = measuredThenChangedByHand()
        val undo = undoEntries(r)
        ask(r, Way.NEW_CONDITIONS)
        click("Leave as it is")
        until("the session did not close") { r.a.isFinishing }

        val (saved, outcomes) = Fake.savedSession()
        val intent = shadowOf(r.a).nextStartedActivity!!.putExtra(HomeActivity.EXTRA_PREVIEW, true)
        val c = Robolectric.buildActivity(SessionActivity::class.java, intent); controllers += c
        val a = c.setup().get(); settle()
        a.previewMic(true, Fake.cal, "calibration.txt", Fake.level); a.previewVolume(40.0); settle()
        a.previewSession(saved, outcomes)
        a.modeMoving = saved.settings.mode == MeasureMode.MOVING_MIC
        a.sweeps = saved.settings.sweepsPerSpot
        a.mmSeconds = saved.settings.movingMicSeconds
        // a high-pass no session here had, so that this set-up is sure to write
        a.highPassView.set(HighPass(24, 45.0)); a.otherEqView.set(saved.settings.otherEq)
        a.engine = r.engine

        val seen = CopyOnWriteArrayList<String>()
        r.fake.onReceive = { command, _ -> if (command == "player_queues/play_media") { seen.add(command); r.engine.cancel() } }
        a.measure(); settle()
        until("the new session did not reach its first sound: ${r.said.takeLast(5)}") {
            // the gain changed by hand is reported in the chain question, whose button is then plain "Measure"
            (button("Play test sounds") ?: button("Switch off and measure") ?: button("Measure"))?.let { it.performClick(); settle() }
            seen.isNotEmpty() && !a.uiView.busy
        }
        r.fake.onReceive = null
        assertNotEquals("precondition: the new session set the speaker up", hand["filters"], r.fake.dsp[r.pid]!!["filters"])

        a.onBackPressed(); settle()
        if (button("Put them back and leave") == null) { a.onBackPressed(); settle() }
        click("Put them back and leave")
        until("the new session did not close") { a.isFinishing }
        assertEquals("as the first session left it, not as before it", chain(hand), chain(r.fake.dsp[r.pid]!!))
        assertEquals(hand["filters"], r.fake.dsp[r.pid]!!["filters"])
        assertEquals(hand["output_gain"], r.fake.dsp[r.pid]!!["output_gain"])
        assertEquals("the first session's undo entries are still there", undo, undoEntries(r))
    }

    // ---------------------------------------------------------------- joined with the mic check and the DSP question

    private val meter = InputDeviceId(5, "Meter mic", "USB_DEVICE", true)
    private val builtIn = InputDeviceId(1, "Phone", "BUILTIN_MIC", false)

    /** [speakerWithFitA] whose engine records from a mic that a test can take away. */
    private fun speakerWithMic(): Triple<RoomRig, JsonObject, MicRouteAppTest.Mic> {
        var mic: MicRouteAppTest.Mic? = null
        microphone = { room -> MicRouteAppTest.Mic(room, meter).also { mic = it } }
        val (r, before) = speakerWithFitA()
        return Triple(r, before, mic!!)
    }

    /** Starts [start]; the phone switches mics during its first test sound. Returns once the app has said so and the popup is closed. */
    private fun loseMicAtFirstSound(r: RoomRig, mic: MicRouteAppTest.Mic, start: () -> Unit) {
        val plays = r.room.plays
        mic.onLook = { if (r.room.plays > plays) mic.from = builtIn }
        start(); settle()
        until("the mic was not reported lost: ${r.said.takeLast(5)}") {
            button("Play test sounds")?.let { it.performClick(); settle() }
            button("Retry") != null && !r.a.uiView.busy
        }
        assertEquals("one test sound, not repeated", plays + 1, r.room.plays)
        assertTrue(r.said.toString(), r.said.any { "no longer being recorded from" in it })
        click("Close")
    }

    /** What the session has recorded: spots, curves, fits and refine passes. */
    private fun recorded(r: RoomRig) = r.a.sessionRecord!!.let { s -> listOf(s.positions.size, s.curves.size, s.fits.size, s.passes.size) }

    private fun lostAfterTheSetUp(): Pair<RoomRig, JsonObject> {
        val (r, before, mic) = speakerWithMic()
        val had = recorded(r)
        loseMicAtFirstSound(r, mic) { r.a.measure() }
        assertEquals("nothing of the spot was kept", had, recorded(r))
        assertNotEquals("precondition: the set-up had written", chain(before), chain(r.fake.dsp[r.pid]!!))
        return r to before
    }

    private fun lostInARefinePass(): Pair<RoomRig, JsonObject> {
        val (r, before, mic) = speakerWithMic()
        val had = recorded(r)
        val curve = r.a.sessionRecord!!.curves.first().id
        loseMicAtFirstSound(r, mic) { r.a.startRefine(curve, RefineChoice(0, false)) }
        assertEquals("the earlier recording stays, nothing of the pass is added", had, recorded(r))
        assertNotEquals("precondition: the pass had written", chain(before), chain(r.fake.dsp[r.pid]!!))
        return r to before
    }

    private fun putsBackAfterALoss(lost: Pair<RoomRig, JsonObject>) {
        val (r, before) = lost
        leaveAndPutBack(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
        assertEquals("apply fit A", AppState.snapshots.last(r.pid)?.label)
    }

    @Test fun `the mic lost after the set-up write - leaving can put the speaker back`() = putsBackAfterALoss(lostAfterTheSetUp())

    @Test fun `the mic lost after the set-up write - Leave as it is writes nothing`() {
        val (r, _) = lostAfterTheSetUp()
        assertLeavesAsItIs(r, Way.BACK, r.fake.dsp[r.pid]!!)
    }

    @Test fun `the mic lost in a refine pass - leaving can put the speaker back`() = putsBackAfterALoss(lostInARefinePass())

    @Test fun `the mic lost in a refine pass - Leave as it is writes nothing`() {
        val (r, _) = lostInARefinePass()
        assertLeavesAsItIs(r, Way.HEADER, r.fake.dsp[r.pid]!!)
    }

    @Test fun `a refine pass with DSP off and no other filter asks no DSP question and leaving puts DSP off back`() {
        val r = speaker()
        r.fake.dsp[r.pid] = FakeMaServer.obj(FakeMaServer.EMPTY_DSP)
        val before = r.fake.dsp[r.pid]!!
        assertEquals("precondition: DSP is off", "false", before["enabled"]!!.jsonPrimitive.content)
        refine(r)
        assertTrue("no chain question: ${r.a.log.lines.takeLast(8)}", r.a.log.lines.none { "Chain:" in it })
        assertTrue("precondition: the pass switched DSP on with the curve's EQ", r.fitOn())

        leaveAndPutBack(r)
        assertEquals("false", r.fake.dsp[r.pid]!!["enabled"]!!.jsonPrimitive.content)
        assertEquals(before["filters"], r.fake.dsp[r.pid]!!["filters"])
    }
}
