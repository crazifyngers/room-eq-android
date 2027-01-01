package app.roomeq.android.engine

import app.roomeq.android.engine.QueueFixtures.PID
import app.roomeq.android.engine.QueueFixtures.queue
import app.roomeq.android.engine.serve.PrivateNet
import app.roomeq.android.engine.serve.StimulusHost
import app.roomeq.android.engine.serve.StimulusStore
import app.roomeq.android.engine.serve.TestNet
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI

/**
 * The engine with the phone's own server, end to end against the fake Music Assistant and the simulated room: at each play the
 * URL sent to Music Assistant is fetched over plain http (as its ffmpeg does), and the server's life is followed on the room's
 * clock.
 */
class PhoneServedTest {
    @TempDir lateinit var dir: File
    private val pid = PID
    private val log = EventLog()
    private var fake: FakeMaServer? = null
    private var conn: MaConnection? = null
    private var host: StimulusHost? = null
    private lateinit var room: FakeRoom
    private lateinit var engine: MeasurementEngine
    /** Time that passes outside a capture (the room's clock only moves while the engine waits). */
    private var later = 0L
    private val played = mutableListOf<String>()
    private val fetched = mutableListOf<Int>()
    private var onPlay: () -> Unit = {}

    private fun fetch(url: String): Int = (URI(url).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection).run {
        connectTimeout = 3_000; readTimeout = 10_000
        inputStream.use { it.readBytes().size }
    }

    private fun up() {
        val a = TestNet.privateAddress(); assumeTrue(a != null, "SKIPPED: no RFC 1918 address on this machine")
        val f = FakeMaServer().also { fake = it }
        f.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50, powered = true, muted = false, state = "idle")
        f.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        f.start()
        f.queueProvider = { queue(dsp = f.dsp[pid]) }
        val c = MaConnection({ f.url }, { f.adminToken }, f.httpClient, timeoutMs = 3_000, onEvent = { log.add(it) }).also { conn = it }
        val h = StimulusHost(
            StimulusStore(File(dir, "s"), "t", {}), { listOf(PrivateNet.LocalAddress(a!!, PrivateNet.Link.WIFI, true)) },
            log = { log.add(it) }, now = { room.nowMs() + later }, checkEveryMs = 3_600_000,
        ).also { host = it }
        val stimuli = StimulusSet(48_000, { r -> h.bundle(r).pinkPeriod }, h)
        room = FakeRoom(f, pid, stimuli)
        val dsp = DspService(c, DspEditor(InMemoryFingerprintStore()), InMemorySnapshotStore(), onEvent = { log.add(it) })
        engine = MeasurementEngine(c, dsp, DspEditor(InMemoryFingerprintStore()), room, stimuli, room, { id ->
            val real = MaStimulusPlayer(c, id, stimuli::ownBaseUrl)
            RoomPlayer(object : StimulusPlayer {
                override fun play(url: String) { played += url; fetched += fetch(url); real.play(url); onPlay() }
                override fun stopAndClear() = real.stopAndClear()
            }, room)
        }, { log.add(it) })
    }

    @AfterEach fun down() { host?.stop("test end"); conn?.close(); fake?.stop() }

    private fun sent() = fake!!.commandsReceived("player_queues/play_media").map { it["args"]!!.jsonObject["media"]!!.jsonPrimitive.content }

    @Test fun `preflight and the mic check open nothing, a sweep is served over http and the server closes 30 s after it`() {
        up()
        engine.preflight(pid)
        engine.levelCheck(1.0)
        assertFalse(host!!.isServing, log.lines.toString())
        engine.measureSweep(pid, null)
        assertEquals(played, sent(), "Music Assistant got the URL that was open at the play")
        assertTrue(played.single().startsWith("http://"), played.single())
        assertTrue(fetched.single() > 400_000)
        assertTrue(host!!.isServing)
        later += 29_000; host!!.check(); assertTrue(host!!.isServing)
        later += 1_000; host!!.check(); assertFalse(host!!.isServing)
        // the next sound opens it again and is played with the new URL
        engine.measureSweep(pid, null)
        assertEquals(2, sent().size)
        assertEquals(played, sent())
        assertNotEquals(sent()[0], sent()[1])
    }

    @Test fun `the sweeps of one spot go back to back over one open server`() {
        up()
        assertNotNull(engine.measureSpot(pid, "Spot 1", true, 3, null, 0L, pipeline = false))
        assertEquals(3, sent().size)
        assertEquals(1, sent().toSet().size, "one URL: it never closed in between")
        assertEquals(1, log.lines.count { it.contains("server opened for a test sound") })
        assertTrue(host!!.isServing)
    }

    @Test fun `the server is down through a long wait for Ready and up again for the repeat`() {
        up()
        var failed = false
        engine.beforeAnalysis = { label -> if (label == "2" && !failed) { failed = true; throw IllegalStateException("no usable impulse response") } }
        var servingInWait: Boolean? = null
        engine.onWaitingForReady = { servingInWait = host!!.isServing; later += 3_600_000; engine.ready() }
        assertNotNull(engine.measureSpot(pid, "Spot 1", false, 3, null, 0L))
        assertEquals(false, servingInWait, "closed at once, not 30 s later")
        assertEquals(4, sent().size)
        assertEquals(played, sent())
        assertTrue(fetched.all { it > 400_000 }, "the repeat was served too: $fetched")
        assertNotEquals(sent()[2], sent()[3], "a new server for the repeat")
        assertTrue(host!!.isServing)
        assertEquals(2, log.lines.count { it.contains("server opened for a test sound") }, log.lines.toString())
        assertTrue(log.lines.any { it.contains("closing the server (waiting for Ready)") }, log.lines.toString())
    }

    @Test fun `a stopped measurement closes the server at once`() {
        up()
        onPlay = { engine.cancel() }
        assertThrows(MeasurementCancelled::class.java) { engine.measureSweep(pid, null) }
        assertFalse(host!!.isServing)
        assertTrue(log.lines.any { it.contains("closing the server (the measurement was stopped)") }, log.lines.toString())
    }

    @Test fun `a mic that stops delivering ends a moving mic capture and closes the server at once`() {
        up()
        val noise = StimulusSpec.PINK_FILE
        fake!!.queueProvider = { queue(itemName = noise, itemId = "https://ha.example.invalid/local/room-eq/$noise", dsp = fake!!.dsp[pid]) }
        room.faults += FakeRoom.Fault(onPlay = 1, atSec = 8.0, holdMs = 1_000_000_000L)
        var rounds = 0
        val e = assertThrows(NoSignalException::class.java) {
            // the guard turns a capture loop that never ends into a failure instead of a hanging build
            engine.measureMovingMic(pid, "Moving mic 1", false, 20.0, null) { if (++rounds > 2_000) throw AssertionError("the capture loop did not end") }
        }
        assertTrue(e.message!!.contains("stopped delivering"), e.message)
        assertTrue(rounds > 0, "the mic stopped during the capture, not before it")
        assertFalse(host!!.isServing)
        assertTrue(log.lines.any { it.contains("closing the server (the measurement ended with an error: NoSignalException)") }, log.lines.toString())
    }

    @Test fun `a measurement that fails closes the server at once`() {
        up()
        fake!!.playOnPlayMedia = false
        assertThrows(PlaybackNotStartedException::class.java) { engine.measureSweep(pid, null) }
        assertFalse(host!!.isServing)
        assertTrue(log.lines.any { it.contains("closing the server (the measurement ended with an error: PlaybackNotStartedException)") }, log.lines.toString())
    }
}
