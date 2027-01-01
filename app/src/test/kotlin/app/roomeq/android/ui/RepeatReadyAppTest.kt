package app.roomeq.android.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.AudioInput
import app.roomeq.android.engine.MeasurementCancelled
import app.roomeq.android.engine.MeasurementEngine
import app.roomeq.android.engine.StimulusSet
import app.roomeq.android.engine.StimulusSpec
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.serve.StimulusService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** The engine's real wait for Ready on its own thread, as a measurement runs into it; [input] is the microphone it closes. */
internal class EngineWait(input: AudioInput) {
    private val said = CopyOnWriteArrayList<String>()
    private val fake = FakeMaServer().apply { start() }
    private val conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000)
    val engine = MeasurementEngine(
        conn, DspService(conn, DspEditor(InMemoryFingerprintStore()), InMemorySnapshotStore()), DspEditor(InMemoryFingerprintStore()), input,
        StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d"), progress = { said += it },
    )
    var outcome: Result<Any?>? = null
        private set
    private var waiter: Thread? = null

    /** Starts the wait and returns once the engine has said that it waits. */
    fun begin() {
        val await = MeasurementEngine::class.java.getDeclaredMethod("awaitReady", String::class.java, String::class.java).apply { isAccessible = true }
        waiter = thread { outcome = runCatching { await.invoke(engine, "Spot 3", "1") } }
        val end = System.currentTimeMillis() + 10_000
        while (said.none { "waiting for Ready before sweep" in it } && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("the wait did not begin: $said ${outcome?.exceptionOrNull()?.cause}", said.any { "waiting for Ready before sweep" in it })
    }

    val waits: Boolean get() = waiter?.isAlive == true
    fun ends(ms: Long = 5_000): Boolean { waiter!!.join(ms); return !waiter!!.isAlive }
    fun close() { engine.cancel(); waiter?.join(2_000); conn.close(); fake.stop() }
}

/** An input as the phone lists it: its type and the id the system gave it at this plugging in. */
internal fun inputDevice(type: Int, id: Int): AudioDeviceInfo {
    val d = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
    val port = ReflectionHelpers.getField<Any>(d, "mPort")
    ReflectionHelpers.setField(port, "mSamplingRates", intArrayOf(48_000))
    ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(port, "mHandle"), "mId", id)
    return d
}

/** A microphone that delivers silence at about its own pace (the shadow's default returns at once, for ever). */
internal fun silentMic() {
    val source = object : ShadowAudioRecord.AudioRecordSource {
        override fun readInFloatArray(audioData: FloatArray, offsetInFloats: Int, sizeInFloats: Int, isBlocking: Boolean): Int { Thread.sleep(20); return sizeInFloats }
        override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean): Int { Thread.sleep(20); return sizeInShorts }
    }
    ShadowAudioRecord.setSourceProvider { source }
}

/**
 * What the app adds to the wait for Ready (the wait itself is tested in the engine): the measuring service is let go through the app's
 * own test sounds, leaving the screen ends the wait with the microphone closed, and the mic check after a wait takes the same mic.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-notnight-xhdpi")
class RepeatReadyAppTest {
    private val controllers = ArrayList<ActivityController<SessionActivity>>()
    private var wait: EngineWait? = null

    @After fun done() { wait?.close(); controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear() }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun app() = RuntimeEnvironment.getApplication()

    private fun screen(): SessionActivity {
        val i = Intent(app(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "player_1").putExtra("name", "Speaker A")
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        val a = c.setup().get(); settle()
        return a
    }

    private fun plugged(vararg d: AudioDeviceInfo) {
        shadowOf(app().getSystemService(AudioManager::class.java)).setInputDevices(d.toList())
        shadowOf(app()).grantPermissions(Manifest.permission.RECORD_AUDIO)
        silentMic()
    }

    @Test fun `a wait for the user lets the measuring service go, through the app's own test sounds`() {
        AppState.init(app())
        val stimuli = AppState.stimuli()
        val name = StimulusService::class.java.name
        val phone = shadowOf(app())
        stimuli.beginMeasurement().use { _ ->
            // Android runs the service; only then may it be stopped
            val service = Robolectric.buildService(StimulusService::class.java).create().startCommand(0, 1)
            phone.clearStartedServices()
            var stopped: String? = null
            stimuli.idle("waiting for Ready") { stopped = phone.nextStoppedService?.component?.className }
            assertEquals("the service is let go for the wait", name, stopped)
            assertEquals("and is back for the repeat", name, phone.nextStartedService?.component?.className)
            service.startCommand(0, 2)
        }
    }

    @Test fun `leaving the screen ends the wait, and the microphone stays closed`() {
        val mic = inputDevice(AudioDeviceInfo.TYPE_USB_DEVICE, 5)
        plugged(mic)
        val a = screen()
        assertTrue(a.input.error.orEmpty(), a.input.open(mic))
        // a wait that ends by itself opens it again: the closed mic below is the work of leaving
        a.input.release(); assertFalse(a.input.isOpen)
        a.input.reopen(); assertTrue(a.input.isOpen)

        val w = EngineWait(a.input); wait = w
        a.engine = w.engine
        w.begin()
        assertFalse("closed for the wait", a.input.isOpen); assertTrue(w.waits)
        controllers.removeAt(0).pause().stop().destroy(); settle()
        assertTrue("the wait did not end", w.ends())
        assertTrue("${w.outcome?.exceptionOrNull()?.cause}", w.outcome!!.exceptionOrNull()?.cause is MeasurementCancelled)
        assertFalse("left: nothing records", a.input.isOpen)
        a.input.reopen()
        assertFalse("a reopen that comes late opens nothing", a.input.isOpen)
    }

    @Test fun `a mic that came back under a new id is the one the mic check opens, and no other takes its place`() {
        val builtIn = inputDevice(AudioDeviceInfo.TYPE_BUILTIN_MIC, 1)
        plugged(builtIn, inputDevice(AudioDeviceInfo.TYPE_USB_DEVICE, 5))
        val a = screen()
        SessionActivity::class.java.getDeclaredMethod("reloadDevices").apply { isAccessible = true }.invoke(a)
        assertEquals(5, a.device()!!.id)
        fun check() {
            a.levelCheck(); settle()
            val end = System.currentTimeMillis() + 30_000
            while (a.uiView.busy && System.currentTimeMillis() < end) { settle(); Thread.sleep(25) }
            settle(); assertFalse("the check did not end", a.uiView.busy)
        }

        // unplugged and plugged in again while the app held the old entry
        plugged(builtIn, inputDevice(AudioDeviceInfo.TYPE_USB_DEVICE, 9))
        check()
        assertEquals("the mic as it is listed now", 9, a.input.requestedDeviceId)
        assertEquals(9, a.device()!!.id)

        a.input.close()
        plugged(builtIn)
        check()
        assertFalse("the built-in mic is not taken in its place", a.input.isOpen)
        assertEquals("the choice stays, so Run again looks for the same mic", AudioDeviceInfo.TYPE_USB_DEVICE, a.device()!!.type)
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        assertNotNull(d)
        assertTrue(ShotKit.text(d.window!!.decorView), ShotKit.text(d.window!!.decorView).contains("The chosen microphone is not connected"))
    }
}
