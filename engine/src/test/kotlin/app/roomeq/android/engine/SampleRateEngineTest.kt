package app.roomeq.android.engine

import app.roomeq.android.engine.QueueFixtures.queue
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.math.abs

/**
 * The speaker's rate is read from Music Assistant before measuring, the test sounds are made at it, a mic at
 * another rate is analysed against a sweep built at the mic's rate (clock drift corrected by the timing chirps), the moving-mic capture is
 * converted to the played rate, and a resample by Music Assistant stops the measurement instead of passing silently.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SampleRateEngineTest {
    private val pid = "up_test1"
    private val fake = FakeMaServer()
    private lateinit var client: MaClient
    private lateinit var editor: DspEditor
    private lateinit var dsp: DspService

    @BeforeAll fun setUp() {
        fake.players[pid] = FakeMaServer.player(pid, "Living Room")
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        client = MaClient(fake.url, fake.adminToken, fake.httpClient)
        client.connect()
        editor = DspEditor(InMemoryFingerprintStore())
        dsp = DspService(client, editor, InMemorySnapshotStore())
    }

    @AfterAll fun tearDown() { client.close(); fake.stop() }
    @AfterEach fun reset() { fake.queueProvider = null; fake.playerConfigs.clear() }

    /** URLs named like the phone's files at the asked rate (nothing is served: the simulated room renders the signal itself). */
    private val urls = object : UrlSource {
        override fun urls(rate: Int, layout: StimulusLayout) = StimulusUrls(
            "https://192.168.1.5:8443/s/t/" + StimulusSpec.sweepFile(rate, layout) + "?v=1",
            "https://192.168.1.5:8443/s/t/" + StimulusSpec.sweepM6File(rate, layout) + "?v=1",
            "https://192.168.1.5:8443/s/t/" + StimulusSpec.pinkFile(rate, layout) + "?v=1",
        )
    }

    /** The queue as MA reports it while it plays the last URL the app sent (so the item is the test sound just asked for). */
    private fun playing(outputRate: Int = 48_000, sourceRate: Int = 48_000, pcmRate: Int = 48_000): kotlinx.serialization.json.JsonObject {
        val media = fake.received.lastOrNull { it["command"]?.jsonPrimitive?.content == "player_queues/play_media" }
            ?.get("args")?.jsonObject?.get("media")?.jsonPrimitive?.content ?: ""
        return queue(dsp = fake.dsp[pid], outputRate = outputRate, sourceRate = sourceRate, pcmRate = pcmRate, itemId = media, itemName = media.substringAfterLast('/').substringBefore('?'))
    }

    private class Rig(val room: FakeRoom, val engine: MeasurementEngine, val events: MutableList<String>, val stimuli: StimulusSet)

    private fun rig(play: Int, capture: Int, ppm: Double = 0.0): Rig {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val stimuli = StimulusSet(play, { r -> StimulusSpec.pinkPeriod(r) }, urls)
        val room = FakeRoom(fake, pid, stimuli, seed = 7, clockPpm = ppm, latencyJitterSec = 0.2, captureRate = capture)
        val engine = MeasurementEngine(client, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(client, it), room) }, { events += it })
        engine.onWaitingForReady = { engine.ready() }   // a failed analysis is repeated only after a tap: no test may hang on it
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        return Rig(room, engine, events, stimuli)
    }

    private fun worstDb(a: app.roomeq.android.core.analysis.FrequencyResponse, b: app.roomeq.android.core.analysis.FrequencyResponse, lo: Double, hi: Double): Double {
        var w = 0.0
        val bf = b.freqHz
        for (i in a.freqHz.indices) {
            val f = a.freqHz[i]
            if (f !in lo..hi) continue
            val j = bf.indices.minBy { abs(bf[it] - f) }
            if (abs(bf[j] / f - 1) > 1e-3) continue
            w = maxOf(w, abs(a.levelDb[i] - b.levelDb[j]))
        }
        return w
    }

    private fun worstVsRoom(r: Rig, resp: app.roomeq.android.core.analysis.FrequencyResponse, lo: Double, hi: Double): Double {
        val f = resp.freqHz; val exp = r.room.expectedDb(f)
        var w = 0.0
        for (i in f.indices) if (f[i] in lo..hi) w = maxOf(w, abs(resp.levelDb[i] - exp[i]))
        return w
    }

    @Test fun `44_1 kHz speaker, 48 kHz mic, +60 ppm clock - the known room is recovered and the drift corrected`() {
        val same = rig(48_000, 48_000).engine.measureSpot(pid, "Spot 1 (MLP)", true, 2, null, 500, pipeline = false)
        val r = rig(44_100, 48_000, ppm = 60.0)
        val p = r.engine.measureSpot(pid, "Spot 1 (MLP)", true, 2, null, 500, pipeline = false)
        assertTrue(p.timing.all { it.found && it.corrected && abs(it.ppm!! - 60.0) < 1.0 }, p.timing.joinToString { it.text() })
        assertTrue(r.room.urls.all { it.contains("roomeq-sweep-44k1-") }, r.room.urls.toString())
        val vsRoom = worstVsRoom(r, p.response, 30.0, 16_000.0)
        val vsSame = worstDb(p.response, same.response, 30.0, 18_000.0)
        println("44.1 kHz play / 48 kHz capture: worst vs the room 30 Hz-16 kHz ${"%.3f".format(vsRoom)} dB; vs a 48/48 capture 30 Hz-18 kHz ${"%.3f".format(vsSame)} dB")
        assertTrue(vsSame < 0.25, "$vsSame dB")
        assertTrue(vsRoom < 1.0, "$vsRoom dB")
        assertEquals(48_000, p.response.let { r.engine.captureRate })
    }

    @Test fun `96 kHz speaker, 48 kHz mic - the known room is recovered`() {
        val same = rig(48_000, 48_000).engine.measureSpot(pid, "Spot 1 (MLP)", true, 2, null, 500, pipeline = false)
        val r = rig(96_000, 48_000, ppm = -40.0)
        val p = r.engine.measureSpot(pid, "Spot 1 (MLP)", true, 2, null, 500, pipeline = false)
        assertTrue(p.timing.all { it.found && it.corrected && abs(it.ppm!! + 40.0) < 1.0 }, p.timing.joinToString { it.text() })
        val vsSame = worstDb(p.response, same.response, 30.0, 18_000.0)
        val vsRoom = worstVsRoom(r, p.response, 30.0, 16_000.0)
        println("96 kHz play / 48 kHz capture: worst vs the room 30 Hz-16 kHz ${"%.3f".format(vsRoom)} dB; vs a 48/48 capture 30 Hz-18 kHz ${"%.3f".format(vsSame)} dB")
        assertTrue(vsSame < 0.25, "$vsSame dB")
        assertTrue(vsRoom < 1.0, "$vsRoom dB")
    }

    @Test fun `moving mic - a 44_1 kHz noise captured at 48 kHz is converted to 44_1 kHz and reads the same room`() {
        val same = rig(48_000, 48_000).engine.measureMovingMic(pid, "MMM", false, 20.0, null)
        val r = rig(44_100, 48_000)
        val p = r.engine.measureMovingMic(pid, "MMM", false, 20.0, null)
        assertTrue(r.events.any { it.contains("converted to 44.1\u00A0kHz") }, r.events.toString())
        val vsSame = worstDb(p.response, same.response, 50.0, 15_000.0)
        println("moving mic 44.1 kHz play / 48 kHz capture vs 48/48, 50 Hz-15 kHz: ${"%.3f".format(vsSame)} dB")
        assertTrue(vsSame < 0.5, "$vsSame dB")
    }

    @Test fun `preflight reads the rate from Music Assistant and makes the test sounds at it`() {
        fake.playerConfigs[pid] = FakeMaServer.playerConfig(pid, sendspinFormats = listOf("flac:44100:16:1", "flac:48000:16:1"))
        val r = rig(48_000, 48_000)
        r.engine.preflight(pid)
        val pick = r.engine.ratePick!!
        assertEquals(44_100, pick.rate); assertFalse(pick.needsConfirm)
        assertEquals(44_100, r.stimuli.playRate)
        assertTrue(r.stimuli.sweepUrl.contains("44k1"))
        assertTrue(r.events.any { it.startsWith("Music Assistant reports: Sendspin formats flac:44100:16:1") }, r.events.toString())
        assertTrue(r.events.any { it.startsWith("Test sounds at 44.1\u00A0kHz: the speaker lists flac:44100:16:1 first") }, r.events.toString())
        val sr = r.engine.sessionRate()!!
        assertEquals(SessionRate.MUSIC_ASSISTANT, sr.source); assertEquals(44_100, sr.playHz); assertEquals(48_000, sr.captureHz)
        assertEquals("Sample rate: 44.1\u00A0kHz (from Music Assistant) \u00B7 mic 48\u00A0kHz", sr.measuredWith())
    }

    @Test fun `an ambiguous report asks, a choice sticks, and after the first kept capture the rate is fixed`() {
        fake.playerConfigs[pid] = FakeMaServer.playerConfig(pid, sampleRates = listOf("44100||16", "48000||16", "96000||24"))
        val r = rig(48_000, 48_000)
        r.engine.preflight(pid)
        assertTrue(r.engine.ratePick!!.needsConfirm); assertEquals(48_000, r.engine.ratePick!!.rate)
        assertEquals(SessionRate.DEFAULT, r.engine.sessionRate()!!.source)
        r.engine.choosePlaybackRate(96_000)
        assertEquals(96_000, r.stimuli.playRate)
        r.engine.preflight(pid)   // the same report again: the user's choice stays
        assertEquals(96_000, r.engine.ratePick!!.rate); assertEquals(SessionRate.CONFIRMED, r.engine.sessionRate()!!.source)
        r.engine.measureSweep(pid, null)
        assertTrue(r.engine.rateLocked)
        assertThrows(IllegalStateException::class.java) { r.engine.choosePlaybackRate(44_100) }
        // a changed report after that does not move the session
        fake.playerConfigs[pid] = FakeMaServer.playerConfig(pid, sampleRates = listOf("44100||16"))
        r.engine.preflight(pid)
        assertEquals(96_000, r.stimuli.playRate)
        assertTrue(r.events.any { it.contains("this session is measured at 96\u00A0kHz; it stays at that rate") }, r.events.toString())
    }

    @Test fun `a resample by Music Assistant stops the measurement with what it did, choosing its rate or measuring anyway goes on`() {
        // MA reads the 48 kHz file as 48 kHz but sends the speaker 44.1 kHz
        fake.queueProvider = { playing(outputRate = 44_100) }
        val r = rig(48_000, 48_000)
        val e = assertThrows(StreamResampledException::class.java) { r.engine.measureSweep(pid, null) }
        assertTrue(e.rate.resampled); assertEquals(44_100, e.rate.suggested)
        assertTrue(e.message!!.contains("made at 48\u00A0kHz; Music Assistant read it as 48\u00A0kHz, processed it at 48\u00A0kHz, sent the speaker 44.1\u00A0kHz"), e.message)
        assertTrue(e.message!!.contains("Choose 44.1\u00A0kHz for the test sounds"), e.message)
        assertFalse(r.engine.rateLocked, "a stopped capture does not fix the rate")
        assertTrue(r.engine.streamCheck!!.warnings.any { it.startsWith("Music Assistant resampled the test sound") })
        // the user picks MA's rate: a file made at 44.1 kHz passes (MA reports 44.1 kHz at every stage)
        r.engine.choosePlaybackRate(44_100)
        fake.queueProvider = { playing(outputRate = 44_100, sourceRate = 44_100, pcmRate = 44_100) }
        val c = r.engine.measureSweep(pid, null)
        assertNotNull(c.timing)
        assertFalse(r.engine.streamCheck!!.rate!!.resampled)
        // the other way on: measure anyway through the resampler, recorded for the export
        fake.queueProvider = { playing(outputRate = 44_100) }
        val r2 = rig(48_000, 48_000)
        val e2 = assertThrows(StreamResampledException::class.java) { r2.engine.measureSweep(pid, null) }
        r2.engine.acceptUnverifiedStream(e2)
        r2.engine.measureSweep(pid, null)
        assertTrue(r2.events.any { it == "Stream check: resampled by Music Assistant, measuring anyway as you chose" }, r2.events.toString())
        assertEquals(null, r2.engine.measureAnyway, "a resample is its own record, not the DSP 'measure anyway'")
    }

    @Test fun `the rate reaches the session file and the export`() {
        fake.playerConfigs[pid] = FakeMaServer.playerConfig(pid, sampleRates = listOf("44100||16"))
        fake.queueProvider = { playing(outputRate = 44_100, sourceRate = 44_100, pcmRate = 44_100) }
        val r = rig(48_000, 48_000)
        r.engine.preflight(pid)
        val p = r.engine.measureSpot(pid, "Spot 1 (MLP)", true, 2, null, 500, pipeline = false)
        val rate = r.engine.sessionRate()!!
        assertEquals(44_100, rate.streamOutputHz); assertEquals(false, rate.resampled)
        val settings = SessionSettings(pid, "Living Room", app.roomeq.android.core.target.BuiltInTargets.FLAT)
        val sess = SavedSession("id1", 1, 2, "0.3.1", 22, pid, "Living Room", "30", MeasureKind.RAW, SessionStatus.ENDED, settings)
        sess.positions += p
        sess.sampleRate = rate
        val back = SessionFile.decode(SessionFile.encode(sess))
        assertEquals(rate, back.sampleRate)
        // an older file has none
        assertEquals(null, SessionFile.decode(SessionFile.encode(sess).replace("\"sample_rate\"", "\"sample_rate_x\"")).sampleRate)
        val ctx = SessionExport.Context("v0.3.1", "host", "fake", null, "fake", r.stimuli.sweepUrl, r.stimuli.pinkUrl, sampleRate = rate, stream = r.engine.streamCheck)
        val o = kotlinx.serialization.json.Json.parseToJsonElement(SessionExport.build(ctx, settings, null, null, listOf(p), null, emptyList())).jsonObject
        val sr = o["sample_rate"]!!.jsonObject
        assertEquals(44_100, sr["play_hz"]!!.jsonPrimitive.content.toInt())
        assertEquals(48_000, sr["capture_hz"]!!.jsonPrimitive.content.toInt())
        assertEquals("music_assistant", sr["source"]!!.jsonPrimitive.content)
        assertEquals("Sample rate: 44.1\u00A0kHz (from Music Assistant) \u00B7 mic 48\u00A0kHz", sr["measured_with"]!!.jsonPrimitive.content)
        val st = o["stream"]!!.jsonObject["sample_rate"]!!.jsonObject
        assertEquals(44_100, st["generated_hz"]!!.jsonPrimitive.content.toInt()); assertEquals("false", st["resampled"]!!.jsonPrimitive.content)
        // a saved session without a live engine exports its stored rate
        val o2 = kotlinx.serialization.json.Json.parseToJsonElement(SessionExport.build(
            SessionExport.Context("v0.3.1", "host", "fake", null, "fake", "-", "-"), settings, null, null, listOf(p), null, emptyList(), back,
        )).jsonObject
        assertEquals(44_100, o2["sample_rate"]!!.jsonObject["play_hz"]!!.jsonPrimitive.content.toInt())
    }
}
