package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.AudioInput
import app.roomeq.android.engine.MeasurementEngine
import app.roomeq.android.engine.StimulusSet
import app.roomeq.android.engine.StimulusSpec
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * "Turn down 6 dB and measure again" in the compression dialog, end to end against a fake Music Assistant (no hooks in the app): the
 * button writes the volume through the engine, from the volume the speaker reports at the tap, never raises it, and measures again
 * (the engine's first line of a measurement is "Checking the connection to Music Assistant") only after the speaker reports the new volume.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class TurnDownVolumeTest {
    private val PID = "up_living"
    private val controllers = ArrayList<ActivityController<SessionActivity>>()
    private val progress = CopyOnWriteArrayList<String>()
    private var fake: FakeMaServer? = null
    private var conn: MaConnection? = null

    // the screens go first: destroying one shuts its Ui, so the measurement still running on its worker reports nothing to the main looper
    // (a late report would run inside the next test's Robolectric setup); then the connection and the fake server
    @After fun down() { controllers.forEach { runCatching { it.pause().stop() }; it.destroy() }; conn?.close(); fake?.stop() }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun until(ms: Long = 10_000, cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) { settle(); Thread.sleep(25) }; settle() }
    private fun text(v: View): String = (if (v is TextView) v.text.toString() + "\n" else "") + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { text(g.getChildAt(it)) } } ?: "")
    private fun buttons(v: View): List<Button> = ShotKit.findAll(v, { it is Button }).map { it as Button }
    private fun sets() = fake!!.commandsReceived("players/cmd/volume_set").map { it["args"]!!.jsonObject["volume_level"]!!.jsonPrimitive.content.toDouble().toInt() }
    private fun measuring() = progress.count { it == "Checking the connection to Music Assistant" }
    private fun plays() = fake!!.received.count { it["command"]!!.jsonPrimitive.content in setOf("player_queues/play_media", "players/cmd/play", "players/cmd/stop") }

    /** A session screen whose engine talks to a fake Music Assistant where the speaker is at [live] %, while the screen believes it is at 40 %. */
    private fun screen(live: Int): SessionActivity {
        val f = FakeMaServer(); fake = f
        f.players[PID] = FakeMaServer.player(PID, "Living Room", volume = live, powered = true)
        f.dsp[PID] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        f.start()
        val c = MaConnection({ f.url }, { f.adminToken }, f.httpClient, timeoutMs = 3_000); conn = c
        val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
        val mic = object : AudioInput { override val sampleRate = 48_000; override fun start(sink: (FloatArray, Int) -> Unit) {}; override fun stop() {} }
        val engine = MeasurementEngine(c, DspService(c, DspEditor(InMemoryFingerprintStore()), InMemorySnapshotStore()), DspEditor(InMemoryFingerprintStore()), mic, stimuli, progress = { progress += it })
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", PID).putExtra("name", "Living Room")
        val ctl = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += ctl
        val a = ctl.setup().get(); settle(); a.previewMic(true, Fake.cal, "calibration.txt", Fake.level)
        SessionActivity::class.java.getDeclaredField("engine").apply { isAccessible = true }.set(a, engine)
        a.previewVolume(40.0); settle()
        return a
    }

    private fun compressionDialog(a: SessionActivity): AlertDialog {
        val m = SessionActivity::class.java.declaredMethods.first { it.name == "askCompression" }.apply { isAccessible = true }
        m.invoke(a, Fake.settings, "Spot 1 (MLP)", true, Fake.compressionVariants[1], { })
        settle()
        return ShadowDialog.getLatestDialog() as AlertDialog
    }
    private fun turnDownButton(d: AlertDialog) = buttons(d.window!!.decorView).first { it.text.toString().startsWith("Turn down") }

    @Test fun `the tap writes half of the volume the speaker reports and measures again only after it reports it`() {
        val a = screen(live = 40)
        val d = compressionDialog(a)
        assertEquals("opening the dialog writes and plays nothing", 0, sets().size); assertEquals(0, measuring()); assertEquals(0, plays())
        turnDownButton(d).performClick()
        until { measuring() > 0 }
        assertEquals(listOf(20), sets())
        assertEquals("the spot is measured again once, after the write", 1, measuring())
        assertTrue(progress.indexOfFirst { it.startsWith("Setting the volume of Living Room to 20") } < progress.indexOf("Checking the connection to Music Assistant"))
        assertEquals("nothing was played by the turn-down itself", 0, plays())
    }

    @Test fun `when the speaker was turned down meanwhile the volume goes lower still and is never raised to the figure the dialog showed`() {
        val a = screen(live = 10)   // the dialog was built for 40 % (it offers 20 %)
        val d = compressionDialog(a)
        turnDownButton(d).performClick()
        until { measuring() > 0 }
        assertEquals("half of the live 10 %, not the 20 % the dialog showed", listOf(5), sets())
        assertTrue("never above the live volume", sets().all { it < 10 })
    }

    @Test fun `when the speaker cannot go lower nothing is written and nothing is measured`() {
        val a = screen(live = 1)
        val d = compressionDialog(a)
        turnDownButton(d).performClick()
        until { progress.isEmpty() && ShadowDialog.getLatestDialog() !== d }
        Thread.sleep(300); settle()
        assertEquals("no write", 0, sets().size); assertEquals("no measurement starts", 0, measuring()); assertEquals("nothing plays", 0, plays())
        val t = text(ShadowDialog.getLatestDialog().window!!.decorView)
        assertTrue("the user is told why, in the engine's words: $t", "cannot be turned down any further" in t && "Nothing was changed" in t)
        assertFalse("not the generic text: $t", "Something went wrong" in t)
    }

    @Test fun `when the speaker was raised above the confirmed volume nothing is written and the sweep does not play`() {
        val a = screen(live = 32)
        // the test sounds were confirmed at 32 % (what the engine and the screen both hold); then someone raises the speaker
        val engine = SessionActivity::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(a) as MeasurementEngine
        engine.confirmSession(engine.preflight(PID)); progress.clear()
        SessionActivity::class.java.getDeclaredField("confirmed").apply { isAccessible = true }.set(a, true)
        val d = compressionDialog(a)
        fake!!.players[PID] = FakeMaServer.player(PID, "Living Room", volume = 80, powered = true)
        turnDownButton(d).performClick()
        until { ShadowDialog.getLatestDialog() !== d }
        Thread.sleep(300); settle()
        assertEquals("no write", 0, sets().size); assertEquals("no measurement starts", 0, measuring()); assertEquals("nothing plays", 0, plays())
        val t = text(ShadowDialog.getLatestDialog().window!!.decorView)
        assertTrue("the user is told it is above what was confirmed: $t", "you confirmed" in t && "Nothing was changed" in t)
    }

    @Test fun `Drop this spot writes nothing and starts nothing`() {
        val a = screen(live = 40)
        val d = compressionDialog(a)
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle(); Thread.sleep(300); settle()
        assertEquals(0, sets().size); assertEquals(0, measuring()); assertEquals(0, plays())
    }
}
