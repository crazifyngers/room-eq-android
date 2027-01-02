package app.roomeq.android.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import android.view.View
import android.widget.Button
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.AudioInput
import app.roomeq.android.engine.InputDeviceId
import app.roomeq.android.engine.MaStimulusPlayer
import app.roomeq.android.engine.MeasurementEngine
import app.roomeq.android.engine.MicLostException
import app.roomeq.android.engine.RoomPlayer
import app.roomeq.android.ma.DspService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/**
 * The chosen microphone is lost: what the real screen says, that Retry records again once the mic is back, and that the app's input
 * finds the same mic under the new id the phone gives it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class MicRouteAppTest {
    private val controllers = ArrayList<ActivityController<SessionActivity>>()
    private var rig: RoomRig? = null

    @After fun done() {
        controllers.forEach { runCatching { it.pause().stop() }; runCatching { it.destroy() } }; controllers.clear()
        rig?.close()
    }

    private fun app() = RuntimeEnvironment.getApplication()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, ms: Long = 180_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) { settle(); Thread.sleep(25) }
        val a = controllers.lastOrNull()?.get()
        val asked = latest()?.takeIf { it.isShowing }?.let { ShotKit.text(it.window!!.decorView) }
        settle(); assertTrue("$what\nbanner=${a?.uiView?.banner?.text}\ndialog=$asked\nlog=${a?.log?.lines?.takeLast(8)}", cond())
    }

    private fun screen(playerId: String, name: String): SessionActivity {
        val i = Intent(app(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", playerId).putExtra("name", name)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        val a = c.setup().get(); settle()
        return a
    }

    private fun latest(): AlertDialog? = ShadowDialog.getLatestDialog() as? AlertDialog
    private fun button(d: AlertDialog?, label: String) = d?.takeIf { it.isShowing }?.let { x ->
        ShotKit.findAll(x.window!!.decorView, { v: View -> v is Button }).map { it as Button }.firstOrNull { it.text.toString() == label }
    }

    // ---------------------------------------------------------------- the screen

    private val usb = InputDeviceId(5, "Meter mic", "USB_DEVICE", true)
    private val other = InputDeviceId(1, "Phone", "BUILTIN_MIC", false)

    internal class Mic(room: AudioInput, @Volatile var want: InputDeviceId) : AudioInput by room {
        @Volatile var from: InputDeviceId = want
        var back: InputDeviceId? = null
        @Volatile var onLook: () -> Unit = {}
        override val device: InputDeviceId get() = from
        override val chosen: InputDeviceId get() = want
        override val chosenConnected: Boolean get() = true
        override val routed: InputDeviceId get() { onLook(); return from }
        override fun recover(): Boolean { val now = back ?: return false; want = now; from = now; return true }
    }

    /** A spot is started on the real screen and the phone switches inputs during its first sweep: the screen, the mic and the popup. */
    private fun lose(): Triple<SessionActivity, Mic, AlertDialog> {
        val s = Fake.savedSession().first
        val a = screen(s.playerId, s.speakerName)
        a.previewMic(true, Fake.cal, "calibration.txt", Fake.level); a.previewVolume(40.0); settle()
        val r = RoomRig(a, s).also { rig = it }
        val mic = Mic(r.room, usb)
        a.engine = MeasurementEngine(
            AppState.connection, DspService(AppState.connection, AppState.editor, AppState.snapshots), AppState.editor, mic, r.engine.stimuli, r.room,
            { RoomPlayer(MaStimulusPlayer(AppState.connection, it), r.room) }, { m -> a.log.add(m); a.uiView.post { a.progress(m) } },
        )
        val plays = r.room.plays
        mic.onLook = { if (r.room.plays > plays) mic.from = other }
        val kept = a.sessionRecord!!.positions.size
        a.measure(); settle()
        until("no play question") { button(latest(), "Play test sounds") != null }
        button(latest(), "Play test sounds")!!.performClick(); settle()
        until("no popup about the mic") { button(latest(), "Retry") != null && !a.uiView.busy }
        assertEquals("one sound, not repeated", plays + 1, r.room.plays)
        assertEquals("nothing was kept", kept, a.sessionRecord!!.positions.size)
        return Triple(a, mic, latest()!!)
    }

    private fun shot(tag: String, name: String) {
        val (a, _, d) = lose()
        val text = ShotKit.text(d.window!!.decorView)
        assertTrue(text, "no longer recording from the chosen microphone" in text && "Plug it back in" in text)
        ShotKit.sheetView(a, a.shellView, d.window!!.decorView, name, tag)
    }

    @Test fun `the popup says the chosen mic is not recorded from`() = shot("light", "mic-lost")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun `the popup, dark`() = shot("dark", "mic-lost")
    @Test @Config(qualifiers = "w360dp-h640dp-notnight-xhdpi", fontScale = 2f) fun `the popup with very large text`() = shot("light", "mic-lost-very-large-text")
    @Test @Config(qualifiers = "w360dp-h640dp-night-xhdpi", fontScale = 2f) fun `the popup with very large text, dark`() = shot("dark", "mic-lost-very-large-text")

    @Test fun `Retry records the spot once the mic is back under a new id`() {
        val (a, mic, d) = lose()
        val kept = a.sessionRecord!!.positions.size
        mic.onLook = {}
        mic.back = usb.copy(id = 9)
        button(d, "Retry")!!.performClick(); settle()
        until("the spot was not measured again") { !a.uiView.busy && a.sessionRecord!!.positions.size == kept + 1 }
        assertEquals(9, mic.chosen.id)
    }

    // ---------------------------------------------------------------- the app's input

    private fun plugged(vararg d: AudioDeviceInfo) {
        shadowOf(app().getSystemService(AudioManager::class.java)).setInputDevices(d.toList())
        shadowOf(app()).grantPermissions(Manifest.permission.RECORD_AUDIO)
        silentMic()
    }

    @Test fun `the input opens the same mic again under its new id, and no other in its place`() {
        val builtIn = inputDevice(AudioDeviceInfo.TYPE_BUILTIN_MIC, 1)
        val first = inputDevice(AudioDeviceInfo.TYPE_USB_DEVICE, 5)
        plugged(builtIn, first)
        val a = screen("player_1", "Speaker A")
        assertTrue(a.input.error.orEmpty(), a.input.open(first))
        assertEquals(5, a.input.chosen!!.id); assertTrue(a.input.chosenConnected)

        plugged(builtIn)
        assertFalse(a.input.chosenConnected)
        assertFalse("the built-in mic is not taken in its place", a.input.recover())
        assertEquals(5, a.input.requestedDeviceId)

        plugged(builtIn, inputDevice(AudioDeviceInfo.TYPE_USB_DEVICE, 9))
        assertFalse("the id asked for is gone", a.input.chosenConnected)
        assertTrue(a.input.recover())
        assertEquals(9, a.input.requestedDeviceId); assertTrue(a.input.chosenConnected); assertTrue(a.input.isOpen)

        a.input.close()
        assertFalse("closed for good: nothing is opened", a.input.recover())
        assertFalse(a.input.isOpen)
    }

    @Test fun `choosing another mic before the first spot closes the recording of the old one`() {
        plugged(inputDevice(AudioDeviceInfo.TYPE_BUILTIN_MIC, 1), inputDevice(AudioDeviceInfo.TYPE_USB_DEVICE, 5))
        val a = screen("player_1", "Speaker A")
        SessionActivity::class.java.getDeclaredMethod("reloadDevices").apply { isAccessible = true }.invoke(a)
        assertTrue(a.input.error.orEmpty(), a.input.open(a.device()))
        val sheet = a.measureTab.micSheet()
        ShotKit.tagged(sheet, "mic-0").performClick(); settle()
        assertTrue("the mic already chosen stays open", a.input.isOpen)
        ShotKit.tagged(sheet, "mic-1").performClick(); settle()
        assertEquals(1, a.device()!!.id)
        assertFalse("the old mic no longer records", a.input.isOpen)
        assertFalse("so the mic is checked again before a spot", a.micReady())
    }

    @Test fun `the popup shows the engine's own sentence`() {
        val said = "The phone is no longer recording from the chosen microphone, Meter mic (USB). Plug it back in, then press Retry. Nothing from this measurement was kept."
        assertEquals(said, PlainError.say(MicLostException(said)).plain)
    }
}
