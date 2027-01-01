package app.roomeq.android.ui

import android.Manifest
import android.app.AlertDialog
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import android.view.View
import android.widget.EditText
import app.roomeq.android.AppState
import app.roomeq.android.MeterCalActivity
import app.roomeq.android.capture.AudioInputs
import app.roomeq.android.engine.LevelNoiseSource
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.MaConnection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.ConcurrentHashMap

/**
 * The dB SPL calibration records from and stores under the mic its screen shows, or nothing: the real screen against a fake Music
 * Assistant and faked phone inputs. Seen from outside: what Music Assistant was asked to play, which input recorded, what was stored.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-notnight-xhdpi")
class MeterCalMicTest {
    private val speakerId = "player_1"
    private val controllers = ArrayList<ActivityController<MeterCalActivity>>()
    private val fake = FakeMaServer()
    private var conn: MaConnection? = null
    private var appConn: MaConnection? = null
    /** The ids of the inputs that were preferred by the recordings that delivered audio. */
    private val recordedFrom: MutableSet<Int> = ConcurrentHashMap.newKeySet<Int>()

    private val connField get() = AppState::class.java.getDeclaredField("connection").apply { isAccessible = true }

    private fun app() = RuntimeEnvironment.getApplication()
    private fun phone() = shadowOf(app().getSystemService(AudioManager::class.java))
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun until(what: String, ms: Long = 60_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) { settle(); Thread.sleep(25) }
        settle(); assertTrue(what, cond())
    }

    /** An input as the phone lists it. [takesPreference] false: the phone refuses it as the preferred input and does not say what it records from. */
    private fun input(type: Int, id: Int, takesPreference: Boolean = true): AudioDeviceInfo = inputDevice(type, id).also {
        // AudioPort's ROLE_SOURCE (1) or ROLE_SINK (2): only a source is accepted by setPreferredDevice
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(it, "mPort"), "mRole", if (takesPreference) 1 else 2)
    }

    private val builtIn by lazy { input(AudioDeviceInfo.TYPE_BUILTIN_MIC, 1) }
    private val usb by lazy { input(AudioDeviceInfo.TYPE_USB_DEVICE, 5) }
    // the name as the screen gives it: the faked inputs do not all carry their type
    private val builtInName get() = SettingsText.micName(builtIn)
    private val usbKey get() = AudioInputs.key(usb)
    private val builtInKey get() = AudioInputs.key(builtIn)
    private fun stored(key: String) = AppState.splCalibrations.get("input:$key")

    private fun plays() = fake.commandsReceived("player_queues/play_media").size

    /** A room: quiet until Music Assistant is asked to play, then steady noise at -20 dBFS; a few times faster than real time. */
    private fun room() {
        val source = object : ShadowAudioRecord.AudioRecordSource {
            private fun level(): Float = if (plays() > 0) 0.1f else 0.0005f
            override fun readInFloatArray(audioData: FloatArray, offsetInFloats: Int, sizeInFloats: Int, isBlocking: Boolean): Int {
                Thread.sleep(30); val a = level()
                for (i in 0 until sizeInFloats) audioData[offsetInFloats + i] = if (i % 2 == 0) a else -a
                return sizeInFloats
            }
            override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean): Int {
                Thread.sleep(30); val a = (level() * 32768).toInt()
                for (i in 0 until sizeInShorts) audioData[offsetInShorts + i] = (if (i % 2 == 0) a else -a).toShort()
                return sizeInShorts
            }
        }
        ShadowAudioRecord.setSourceProvider { record -> record.preferredDevice?.let { recordedFrom.add(it.id) }; source }
    }

    @Before fun up() {
        AppState.init(app())
        AppState.splCalibrations.clear("input:$usbKey"); AppState.splCalibrations.clear("input:$builtInKey")
        fake.players[speakerId] = FakeMaServer.player(speakerId, "Speaker A", volume = 40, powered = true)
        fake.start()
        val c = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000); conn = c
        appConn = AppState.connection
        connField.set(AppState, c)
        shadowOf(app()).grantPermissions(Manifest.permission.RECORD_AUDIO)
        room()
    }

    @After fun down() {
        controllers.forEach { runCatching { it.pause().stop() }; runCatching { it.destroy() } }; controllers.clear()
        appConn?.let { connField.set(AppState, it) }
        conn?.close(); fake.stop()
        AppState.splCalibrations.clear("input:$usbKey"); AppState.splCalibrations.clear("input:$builtInKey")
    }

    private fun screen(inputKey: String?): MeterCalActivity {
        val c = Robolectric.buildActivity(MeterCalActivity::class.java, MeterCalActivity.intent(app(), speakerId, "Speaker A", inputKey))
        controllers += c
        val a = c.setup().get()
        a.noise = LevelNoiseSource { "https://192.0.2.7:1/s/t/${it.fileName()}?v=abc" }
        until("the speaker's volume was not read") { !text(a).contains("reading\u2026") }
        a.previewConfirm(true); settle()
        return a
    }

    private fun text(a: MeterCalActivity) = ShotKit.text(a.screenView.root)
    private fun has(a: MeterCalActivity, tag: String) = ShotKit.find(a.screenView.root) { it.tag == tag } != null
    private fun startButton(a: MeterCalActivity): View = ShotKit.tagged(a.screenView.root, "start-spl-cal")
    /** Start, also where the button is off: the screen itself must refuse too. */
    private fun pressStart(a: MeterCalActivity) { startButton(a).performClick(); settle() }
    private fun dialogText(d: AlertDialog) = ShotKit.text(d.window!!.decorView)

    private fun failure(a: MeterCalActivity): String {
        until("the run did not end") { a.dialog?.isShowing == true }
        return dialogText(a.dialog!!)
    }

    /** Waits for the noise to be recorded, types 74 as the meter's reading and saves it. */
    private fun saveReading(a: MeterCalActivity) {
        until("no reading was asked for") { a.dialog?.isShowing == true }
        val d = a.dialog!!
        (ShotKit.tagged(d.window!!.decorView, "meter-reading") as EditText).setText("74")
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
    }

    private fun assertRefused(a: MeterCalActivity) {
        val said = failure(a)
        assertTrue(said, said.contains(SettingsText.MIC_NOT_CONNECTED))
        Thread.sleep(300); settle()
        assertEquals("no sound was asked for", 0, plays())
        assertEquals("nothing recorded", emptySet<Int>(), recordedFrom.toSet())
        assertNull(stored(usbKey)); assertNull(stored(builtInKey))
    }

    @Test fun `a chosen mic that is gone before the screen opens is not replaced by another`() {
        phone().setInputDevices(listOf(builtIn))
        val a = screen(usbKey)
        assertTrue(text(a), has(a, "mic-gone") && text(a).contains(SettingsText.MIC_NOT_CONNECTED))
        assertFalse("the phone's mic is not shown in its place", text(a).contains(builtInName))
        assertFalse(startButton(a).isEnabled)
        pressStart(a)
        assertRefused(a)
    }

    @Test fun `a chosen mic unplugged between opening and Start plays nothing and stores nothing`() {
        phone().setInputDevices(listOf(builtIn, usb))
        val a = screen(usbKey)
        assertTrue(startButton(a).isEnabled)
        phone().setInputDevices(listOf(builtIn))   // the screen is told nothing
        pressStart(a)
        assertRefused(a)
        assertTrue(has(a, "mic-gone"))
    }

    @Test fun `the chosen mic plugged in again under a new id works without leaving the screen`() {
        phone().setInputDevices(listOf(builtIn, usb))
        val a = screen(usbKey)
        phone().removeInputDevice(usb, true); settle()
        assertTrue(has(a, "mic-gone")); assertFalse(startButton(a).isEnabled)
        phone().addInputDevice(input(AudioDeviceInfo.TYPE_USB_DEVICE, 9), true); settle()
        assertFalse(has(a, "mic-gone")); assertTrue(startButton(a).isEnabled)
        pressStart(a)
        saveReading(a)
        assertEquals("the mic as it is listed now", setOf(9), recordedFrom.toSet())
        assertEquals(1, plays())
        val cal = stored(usbKey)
        assertNotNull(cal)
        assertEquals(94.0, cal!!.offsetDb, 0.3)
        assertNull(stored(builtInKey))
    }

    @Test fun `opened without a chosen mic, the mic shown is the one recorded from and stored under`() {
        phone().setInputDevices(listOf(builtIn))
        val a = screen(null)
        assertTrue(text(a), text(a).contains(builtInName))
        // a USB mic would have been the default had it been there at the start: it does not take over now
        phone().addInputDevice(usb, true); settle()
        assertTrue(text(a), text(a).contains(builtInName))
        pressStart(a)
        saveReading(a)
        assertEquals(setOf(1), recordedFrom.toSet())
        assertNotNull(stored(builtInKey))
        assertNull(stored(usbKey))
    }

    @Test fun `a mic unplugged while the noise plays stops the run and stores nothing`() {
        phone().setInputDevices(listOf(builtIn, usb))
        val a = screen(usbKey)
        pressStart(a)
        until("the noise was not asked for") { plays() > 0 }
        phone().removeInputDevice(usb, true); settle()
        val said = failure(a)
        assertTrue(said, said.contains(SettingsText.MIC_NOT_CONNECTED))
        assertNull(stored(usbKey)); assertNull(stored(builtInKey))
        assertTrue(has(a, "mic-gone"))
    }

    @Test fun `a phone that does not record from the chosen mic gets no noise`() {
        phone().setInputDevices(listOf(builtIn, input(AudioDeviceInfo.TYPE_USB_DEVICE, 5, takesPreference = false)))
        val a = screen(usbKey)
        pressStart(a)
        val said = failure(a)
        assertTrue(said, said.contains("did not record from the chosen microphone"))
        assertEquals(0, plays())
        assertEquals("the speaker's queue is left alone", 0, fake.commandsReceived("player_queues/clear").size)
        assertNull(stored(usbKey)); assertNull(stored(builtInKey))
    }
}
