package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.engine.toOurEq
import app.roomeq.android.ma.FakeMaServer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
 * Leaving a session offers to turn this app's previous fit back on: the speaker must then hold the fit it had before the session,
 * whatever else the session wrote after switching it off.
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

    /**
     * A session screen on a speaker that had this app's fit ("fit A") on before the session, and [otherFilters] of the user's.
     * Returns the rig and the speaker's config as it was before the session.
     */
    private fun speakerWithFitA(otherFilters: String = ""): Pair<RoomRig, JsonObject> {
        val (s, outcomes) = Fake.savedSession()
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java)
            .putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", s.playerId).putExtra("name", s.speakerName)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        val a = c.setup().get(); settle()
        a.previewMic(true, Fake.cal, "calibration.txt", Fake.level); a.previewVolume(40.0); settle()
        val r = RoomRig(a, s, outcomes).also { rig = it }
        r.fake.dsp[r.pid] = config(otherFilters)
        val fitA = listOf(Band(BandType.PEAK, 63.0, -4.0, 5.0), Band(BandType.PEAK, 1000.0, -2.0, 1.0))
        AppState.dspService().applyCorrection(r.pid, fitA.toOurEq(), "apply fit A")
        assertTrue("precondition: fit A is on", r.fitOn())
        return r to r.fake.dsp[r.pid]!!
    }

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

    /** Back, "Turn it back on and leave": the screen closing is the app saying it worked. */
    private fun leaveAndTurnBackOn(r: RoomRig) {
        fun asked() = button("Turn it back on and leave")
        r.a.onBackPressed(); settle()
        if (asked() == null) { r.a.onBackPressed(); settle() }   // the first Back only closed a pushed curve
        click("Turn it back on and leave")
        until("the session did not close") { r.a.isFinishing }
    }

    @Test fun `leaving after a measured spot puts the previous fit back`() {
        val (r, before) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        assertNotEquals("precondition: the set-up switched fit A off", chain(before), chain(r.fake.dsp[r.pid]!!))

        leaveAndTurnBackOn(r)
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

        leaveAndTurnBackOn(r)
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

        leaveAndTurnBackOn(r)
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

        leaveAndTurnBackOn(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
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
        if (!r.a.isFinishing && button("Turn it back on and leave") == null) { r.a.onBackPressed(); settle() }   // the first Back only closed a pushed curve
        assertNull("nothing to turn back on", button("Turn it back on and leave"))
        assertTrue("the session did not close", r.a.isFinishing)
    }

    @Test fun `leaving after a stopped refine pass puts the previous fit back`() {
        val (r, before) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        val curve = r.a.sessionRecord!!.curves.first().id
        stopAtFirstSound(r) { r.a.startRefine(curve, RefineChoice(0, false)) }
        assertTrue("precondition: the pass left the curve's EQ on", r.fitOn())

        leaveAndTurnBackOn(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
    }

    @Test fun `leaving after a stopped refine pass and another spot puts the previous fit back`() {
        val (r, before) = speakerWithFitA()
        stopAtFirstSound(r) { r.a.measure() }
        val curve = r.a.sessionRecord!!.curves.first().id
        stopAtFirstSound(r) { r.a.startRefine(curve, RefineChoice(0, false)) }
        stopAtFirstSound(r) { r.a.measure() }

        leaveAndTurnBackOn(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
    }

    @Test fun `leaving after other EQ was switched back on keeps it on and puts the previous fit back`() {
        val (r, before) = speakerWithFitA("""{"enabled":true,"type":"tone_control","bass_level":2.0,"mid_level":0.0,"treble_level":-1.0}""")
        stopAtFirstSound(r) { r.a.measure() }
        r.a.reenableOtherEq(); settle()
        click("Switch on")
        until("the other EQ did not come back on") { !r.a.uiView.busy && "tone_control on=true" in chain(r.fake.dsp[r.pid]!!) }

        leaveAndTurnBackOn(r)
        assertEquals(chain(before), chain(r.fake.dsp[r.pid]!!))
    }
}
