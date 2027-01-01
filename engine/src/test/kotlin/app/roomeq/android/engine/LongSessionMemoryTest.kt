package app.roomeq.android.engine

import app.roomeq.android.core.analysis.Fft
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * a long simulated session (3 spots x 3 sweeps, the compression check's 1b and 1c on the first) with an analysis slower than
 * the captures, as on the phone. queuing every recording of a spot behind the analysis (5 at once in the first spot, 6.6 MB each
 * at 48 kHz) and keeping the FFT caches for the life of the app would run the phone's 256 MB heap out. Here: at most
 * [MeasurementEngine.MAX_WAITING_CAPTURES] recordings wait, nothing is left in the FFT caches after a spot, and the live heap does not
 * grow from spot to spot.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LongSessionMemoryTest {
    private val pid = "up_test1"
    private val fake = FakeMaServer()
    private lateinit var client: MaClient
    private lateinit var editor: DspEditor
    private lateinit var dsp: DspService

    @BeforeAll fun setUp() {
        fake.players[pid] = FakeMaServer.player(pid, "Test Speaker")
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        client = MaClient(fake.url, fake.adminToken, fake.httpClient)
        client.connect()
        editor = DspEditor(InMemoryFingerprintStore())
        dsp = DspService(client, editor, InMemorySnapshotStore())
    }

    @AfterAll fun tearDown() { client.close(); fake.stop() }

    private fun liveMb(): Double {
        repeat(3) { System.gc(); Thread.sleep(60) }
        val rt = Runtime.getRuntime(); return (rt.totalMemory() - rt.freeMemory()) / 1048576.0
    }

    /** The simulated mic, with [beforeStart] run on the capture thread as each recording opens, outside the engine's progress lock. */
    private class HookedInput(private val room: FakeRoom, private val beforeStart: () -> Unit) : AudioInput by room {
        override fun start(sink: (FloatArray, Int) -> Unit) { beforeStart(); room.start(sink) }
    }

    @Test fun `a long session with a slow analysis holds a bounded backlog and keeps nothing from spot to spot`() {
        val rate = 48_000
        val stimuli = StimulusSet(rate, { r -> StimulusSpec.pinkPeriod(r) }, object : UrlSource {
            override fun urls(rate: Int, layout: StimulusLayout) = StimulusUrls(
                "https://192.168.1.5:8443/s/t/" + StimulusSpec.sweepFile(rate, layout) + "?v=1",
                "https://192.168.1.5:8443/s/t/" + StimulusSpec.sweepM6File(rate, layout) + "?v=1",
                "https://192.168.1.5:8443/s/t/" + StimulusSpec.pinkFile(rate, layout) + "?v=1")
        })
        val room = FakeRoom(fake, pid, stimuli, seed = 5, captureRate = rate)
        val capture = Regex("^.*: sweep (\\d+|1b|1c)( of |\\s-).*")
        val captures = java.util.concurrent.atomic.AtomicInteger()
        val analysesStarted = java.util.concurrent.atomic.AtomicInteger()
        val analysesDone = java.util.concurrent.atomic.AtomicInteger()
        val analysed = Regex("^perf: .*sweep \\S+ analysis \\d+ ms on .*")
        var sampleAs: String? = null
        var maxWaiting = 0
        val waits = java.util.concurrent.CopyOnWriteArrayList<String>()
        val atCapture = java.util.Collections.synchronizedList(ArrayList<Pair<String, Double>>())
        var spot = 0
        // The heap is read only when the analysis worker has finished everything handed to it. Mid-analysis it also holds that
        // sweep's work arrays (16 MB and more), so a reading taken then depends on how fast the machine is, not on what is kept.
        val mic = HookedInput(room) {
            sampleAs?.let { label ->
                sampleAs = null
                val deadline = System.nanoTime() + 120_000_000_000L
                while (analysesDone.get() < captures.get() - 1) {   // all but the recording that is about to start
                    check(System.nanoTime() < deadline) { "$label: the earlier analyses did not finish" }
                    Thread.sleep(20)
                }
                atCapture += label to liveMb()
            }
        }
        val engine = MeasurementEngine(client, dsp, editor, mic, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { ev ->
            if (capture.matches(ev)) {
                // recordings handed over whose analysis has not started, not counting the one about to be captured
                maxWaiting = maxOf(maxWaiting, captures.get() - analysesStarted.get())
                captures.incrementAndGet()
                if (spot >= 2) sampleAs = "spot $spot ${ev.substringAfter(": ").take(8)}"
            }
            if (analysed.matches(ev)) analysesDone.incrementAndGet()
            if (ev.contains("waiting for the analysis to catch up")) waits += ev
        })
        // slower than a capture: the analysis falls behind as it did on the phone
        engine.beforeAnalysis = { _ -> analysesStarted.incrementAndGet(); Thread.sleep(2_500) }
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        val after = ArrayList<Double>()
        for (s in 1..3) {
            spot = s
            captures.set(0); analysesStarted.set(0); analysesDone.set(0)
            engine.measureSpot(pid, "Spot $s", s == 1, 3, null, 200, compressionCheck = s == 1, pipeline = true)
            assertEquals(0L, Fft.cachedBytes(), "the FFT tables and spectra are dropped when spot $s ends")
            after += liveMb()
        }
        println("LongSessionMemoryTest: live heap after each spot ${after.map { "%.1f".format(it) }} MB; max waiting $maxWaiting; waits ${waits.size}")
        atCapture.forEach { println("LongSessionMemoryTest: ${it.first}: %.1f MB".format(it.second)) }
        assertTrue(maxWaiting <= MeasurementEngine.MAX_WAITING_CAPTURES, "at most ${MeasurementEngine.MAX_WAITING_CAPTURES} recordings wait for the analysis (was $maxWaiting)")
        assertTrue(waits.isNotEmpty(), "with an analysis this slow the next sweep waits for it at least once")
        assertTrue(after[2] - after[0] < 4.0, "the live heap does not grow from spot to spot: $after MB")
        // per sweep: the same sweep of spot 3 holds no more than in spot 2
        assertEquals(6, atCapture.size, "a reading for each sweep of spots 2 and 3: $atCapture")
        val byLabel = atCapture.groupBy { it.first.substringAfter(' ').substringAfter(' ') }
        for ((label, v) in byLabel) if (v.size == 2) assertTrue(v[1].second - v[0].second < 4.0, "$label: ${v.map { it.second }} MB")
    }
}
