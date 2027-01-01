package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.TimeZone
import java.util.concurrent.Executor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Export names, a saved session's export keeps the measurement, deleting sessions, and a dropped Music Assistant socket
 * during a step or an apply (dropped with the fake server's TCP reset, the way Android's "Software caused connection abort" arrives).
 * Neutral fixtures only: a made-up room, "Speaker 1", no real names or addresses.
 */
class ExportAndSessionsTest {
    private val pid = "player-1"
    private val grid = LogGrid.forSampleRate(48_000)
    private val settings = SessionSettings(pid, "Speaker 1", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)

    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f); val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }

    private fun spot(name: String, side: Side? = null): PositionResult {
        val base = DoubleArray(grid.size) { i -> -30.0 + resonance(grid[i], 48.0, 9.0, 6.0) - 10 * log10(1 + (30.0 / grid[i]).pow(4)) }
        val sweeps = (0 until 3).map { SweepResult(FrequencyResponse(grid, base.copyOf(), DoubleArray(grid.size) { 40.0 }), 48_000, 0, 0.3, 100) }
        val sp = SpotAverage.average(sweeps)
        return PositionResult(name, name.endsWith("1"), MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L, side = side,
            analysisMs = mapOf("1" to 4_200L, "2" to 3_900L),
            timing = listOf(SweepTiming("1", SweepTiming.REFERENCE, 1210.0, 38.0, 4.5, false, 36.0, 0, 480_000L, 480_000L, null), SweepTiming("2", SweepTiming.REFERENCE, 1208.0, 37.5, -2.0, false, 36.0, 1, 480_000L, 479_000L, "gap")))
    }

    private val measurementLog = listOf(
        "9:00:00 AM session opened: Speaker 1 (player-1), RAW, app v0.3.1, screen kept on",
        "9:00:05 AM Test sounds: started the https server at 192.0.2.10 (private network), port 42603",
        "9:01:10 AM Level check: room noise -71.0 dBFS, peak -50.0 dBFS, 0 clipped samples, 48000 Hz",
        "9:03:40 AM Spot 1 (MLP) done: signal -24.5 dBFS, noise -71.2 dBFS, peak -9.8 dBFS, clipped 0",
        "9:20:00 AM Test sounds: server stopped (22 requests served, 1 connections refused)",
    )

    /** A measured session as the app writes it: calibration, stream line, rates, log, a fit. */
    private fun measured(store: FileSessionStore): SavedSession {
        val cal = SavedCal("mic-cal.txt", listOf("\"Mic\" Sens Factor =-1.2dB"), doubleArrayOf(20.0, 1000.0, 20000.0), doubleArrayOf(-1.0, 0.0, 1.5), -1.2)
        val s = SavedSession("20261205-090000-$pid-0001", 1_000L, 1_000L, "v0.3.1-test", 22, pid, "Speaker 1", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings, cal = cal)
        s.phone = "Test phone, Android 15 (SDK 35)"; s.captureInfo = "USB mic; 48 kHz"; s.maServer = "Music Assistant 2.10 schema 65"
        s.stimuliSha256 = mapOf("sweep.wav" to "ab".repeat(32)); s.channelMode = ChannelMode.COMBINED; s.outputChannels = "stereo"
        s.streamLine = "Stream check: OK: sound effect, normalization disabled, crossfade disabled, DSP enabled with 2 filters, 48 kHz"
        s.sampleRate = SessionRate(48_000, 48_000, SessionRate.MUSIC_ASSISTANT, "Music Assistant says the speaker takes 48 kHz")
        var live = measurementLog
        val rec = SessionRecorder(store, s, now = { 5_000L }, logSource = { live })
        for (i in 1..3) rec.addPosition(spot("Spot $i"))
        rec.addFit(FitParams(settings, listOf(0, 1, 2)), Retune.fit(s, FitParams(settings, listOf(0, 1, 2))))
        rec.save()
        return s
    }

    private fun ctx(reopened: Boolean) = SessionExport.Context("v0.3.1", "Test phone", "USB mic; 48 kHz", null, "Music Assistant 2.10 schema 65", "u1", "u2", reopened = reopened)

    // ------------------------------------------------------------------ 1: names and the saved path

    @Test fun `an export is named room-eq-speaker-date-time with a file-safe speaker`() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals("room-eq-Living_Room-20261205-1430.json", ExportNaming.fileName("Living Room", 1_796_481_000_000L, utc))
        assertEquals("room-eq-Speaker_1_Left-20261205-1430.json", ExportNaming.fileName("  Speaker 1 / Left! ", 1_796_481_000_000L, utc))
        assertEquals("room-eq-speaker-20261205-1430.json", ExportNaming.fileName("???", 1_796_481_000_000L, utc))
        assertTrue(ExportNaming.fileSafe("a".repeat(100)).length <= 40)
        assertEquals("Download/RoomEQ/", ExportNaming.RELATIVE_DIR)
        val saved = SavedExport("room-eq-x.json", "Download/RoomEQ", null)
        assertEquals("Download/RoomEQ/room-eq-x.json", saved.path)
        assertEquals("Session export saved to Download/RoomEQ/room-eq-x.json and copied (1234 characters).", saved.message(1234))
    }

    // ------------------------------------------------------------------ 2: a reopened session keeps its measurement

    @Test fun `reopening a saved session and leaving it keeps the measurement log and adds the new lines after a marker`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val s = measured(store)
        assertEquals(measurementLog, store.load(s.id)!!.log)
        // reopen: the activity logs its own opening and exports
        val saved = store.load(s.id)!!
        val rec = SessionRecorder(store, saved, priorLog = saved.log)
        val opening = listOf("10:11:05 AM session opened: saved session ${s.id}, app v0.3.1, screen kept on", "10:11:21 AM session export requested")
        rec.save(opening)
        val again = store.load(s.id)!!
        assertEquals(measurementLog, again.log.take(measurementLog.size), "the measurement's own lines are still first")
        assertEquals(REOPENED_MARKER, again.log[measurementLog.size])
        assertEquals(opening, again.log.drop(measurementLog.size + 1))
        // opening again with only the opened line changes nothing; a second real opening is added after the first
        val firstLog = again.log.toList()
        val rec2 = SessionRecorder(store, again, priorLog = firstLog)
        rec2.save(listOf("11:00:00 AM session opened"))
        assertEquals(firstLog, store.load(s.id)!!.log)
        rec2.save(listOf("11:00:00 AM session opened", "11:00:30 AM something"))
        assertEquals(firstLog + REOPENED_MARKER + listOf("11:00:00 AM session opened", "11:00:30 AM something"), store.load(s.id)!!.log)
        // repeated saves of one opening do not stack
        rec2.save(listOf("11:00:00 AM session opened", "11:00:30 AM something", "11:01:00 AM more"))
        assertEquals(firstLog.size + 1 + 3, store.load(s.id)!!.log.size)
    }

    @Test fun `end(log) of a reopened session also keeps the stored log`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val s = measured(store)
        val saved = store.load(s.id)!!
        SessionRecorder(store, saved, priorLog = saved.log).end(listOf("a", "b"))
        assertEquals(measurementLog, store.load(s.id)!!.log.take(measurementLog.size))
    }

    // ------------------------------------------------------------------ 2: export(live) and export(saved after reopen) carry the same measurement

    private val sameKeys = listOf("format", "app", "phone", "capture", "ma_server", "calibration", "calibration_file", "stream_text", "sample_rate", "channel_mode",
        "output_channels", "stimuli", "settings", "level_check", "positions", "judged_range", "compression_check", "serving_log", "tree")

    private fun export(s: SavedSession, events: List<String>, reopened: Boolean): JsonObject {
        val fit = s.fits.lastOrNull()?.let { Retune.show(s, it) }
        return Json.parseToJsonElement(SessionExport.build(ctx(reopened), s.settings, s.levelCheck, null, s.positions, fit, events, s)).jsonObject
    }

    @Test fun `the export of a live session and of the same session reopened from its file carry the same measurement`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val live = measured(store)
        val liveExport = export(live, live.log, reopened = false)
        // the phone's file, decoded again: a different process, nothing of the live objects
        val saved = store.load(live.id)!!
        val rec = SessionRecorder(store, saved, priorLog = saved.log)
        val events = rec.fullLog(listOf("10:11:05 AM session opened: saved session", "10:11:21 AM session export requested"))
        val savedExport = export(saved, events, reopened = true)
        for (k in sameKeys) assertEquals(liveExport[k], savedExport[k], "export key $k differs between live and reopened")
        // calibration is what the measurement used, not "none"
        assertTrue(savedExport["calibration"]!!.jsonPrimitive.content.startsWith("mic-cal.txt 20.00-20000 Hz"), savedExport["calibration"].toString())
        assertEquals("mic-cal.txt", savedExport["calibration_file"]!!.jsonObject["display_name"]!!.jsonPrimitive.content)
        // stream check, serving lines (server address, requests served and refused), measurement log
        assertTrue(savedExport["stream_text"]!!.jsonPrimitive.content.startsWith("Stream check: OK"))
        val serving = savedExport["serving_log"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(2, serving.size); assertTrue(serving[0].contains("<phone>") && !serving[0].contains("192.0.2.10")); assertTrue(serving[1].contains("22 requests served, 1 connections refused"))
        val ev = savedExport["events"]!!.jsonArray.map { it.jsonPrimitive.content }
        val shown = measurementLog.map { it.replace("192.0.2.10", "<phone>") }   // the export never carries the address
        assertEquals(shown, ev.take(measurementLog.size)); assertTrue(ev.contains(REOPENED_MARKER))
        assertEquals(liveExport["events"]!!.jsonArray.map { it.jsonPrimitive.content }, shown)
        // the fields survive the round trip: rates, channel mode, timings, capture gaps, analysis time
        assertEquals("48000", savedExport["sample_rate"]!!.jsonObject["play_hz"]?.jsonPrimitive?.content ?: savedExport["sample_rate"]!!.jsonObject.entries.firstOrNull { it.key.contains("play") }?.value?.jsonPrimitive?.content)
        val p0 = savedExport["positions"]!!.jsonArray[0].jsonObject
        assertEquals(listOf(0, 1), p0["timing"]!!.jsonArray.map { it.jsonObject["capture_gaps"]!!.jsonPrimitive.content.toInt() })
        assertEquals("gap", p0["timing"]!!.jsonArray[1].jsonObject["redo_reason"]!!.jsonPrimitive.content)
        assertEquals(4200, p0["analysis_ms"]!!.jsonObject["1"]!!.jsonPrimitive.content.toInt())
        // nothing is missing from a file saved by this version
        val rec0 = savedExport["measurement_record"]!!.jsonObject
        assertEquals("saved session, reopened", rec0["source"]!!.jsonPrimitive.content)
        assertEquals(0, rec0["missing"]!!.jsonArray.size, rec0.toString())
        assertEquals("live session", liveExport["measurement_record"]!!.jsonObject["source"]!!.jsonPrimitive.content)
    }

    @Test fun `a stereo Individual session round-trips its sides into the saved export`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val s = SavedSession("20261205-091500-$pid-0002", 1_000L, 1_000L, "v0.3.1-test", 22, pid, "Speaker 1", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings)
        s.channelMode = ChannelMode.INDIVIDUAL; s.outputChannels = "stereo"; s.speakerLayout = "two_sides"
        val rec = SessionRecorder(store, s, now = { 5_000L }, logSource = { measurementLog })
        rec.addPosition(spot("Spot 1", Side.L)); rec.addPosition(spot("Spot 1", Side.R))
        val back = store.load(s.id)!!
        val e = export(back, back.log, reopened = true)
        assertEquals("individual", e["channel_mode"]!!.jsonPrimitive.content)
        assertEquals(listOf("left", "right").size, e["positions"]!!.jsonArray.mapNotNull { it.jsonObject["side"]?.jsonPrimitive?.content }.size)
        assertEquals("two_sides", e["speaker_layout"]!!.jsonPrimitive.content)
        assertNotNull(e["sides_measured"])
    }

    @Test fun `a file saved by an older version that lost its log says plainly what the export is missing`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val s = SavedSession("20261205-092000-$pid-0003", 1_000L, 1_000L, "v0.3.0.1", 21, pid, "Speaker 1", "40", MeasureKind.RAW, SessionStatus.ENDED, settings)
        val damaged = listOf("10:11:05 AM session opened: saved session x, app v0.3.0.1 (code 21), screen kept on", "10:11:21 AM session export copied")
        SessionRecorder(store, s, now = { 5_000L }, logSource = { damaged }).addPosition(spot("Spot 1"))
        val back = store.load(s.id)!!
        val e = export(back, back.log, reopened = true)
        assertEquals("none (relative result)", e["calibration"]!!.jsonPrimitive.content)
        val missing = e["measurement_record"]!!.jsonObject["missing"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(missing.any { it.startsWith("the measurement log") }, missing.toString())
        assertTrue(missing.any { it.startsWith("the stream check") })
        assertTrue(missing.any { it.startsWith("the microphone calibration") })
        assertTrue(missing.any { it.startsWith("the test-sound server lines") })
        assertTrue(missing.any { it.startsWith("the sample rates") })
        assertNull(e["stream_text"])
    }

    // ------------------------------------------------------------------ 4: delete

    @Test fun `deleting a session removes its file, is reported, and a screen that still saves cannot bring it back`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val s = measured(store)
        val other = SavedSession("20261205-100000-$pid-0009", 2_000L, 2_000L, "v0.3.1-test", 22, pid, "Speaker 1", "40", MeasureKind.RAW, SessionStatus.ENDED, settings)
        SessionRecorder(store, other, now = { 6_000L }).addPosition(spot("Spot 1"))
        assertEquals(2, store.list().size)
        val rec = SessionRecorder(store, store.load(s.id)!!)
        assertTrue(rec.deleteSession())
        assertNull(store.load(s.id)); assertEquals(listOf(other.id), store.list().map { it.id })
        rec.save(listOf("a", "b")); rec.event(SavedSession.EVENT_UNDO, null, "x")
        assertNull(store.load(s.id), "the screen leaving the deleted session must not write it again")
        assertFalse(rec.deleteSession().also { }, "a second delete finds nothing")
        assertFalse(store.delete("20261205-111111-nothing"))
        assertEquals(listOf(other.id), store.list().map { it.id }, "the other session is untouched")
    }

    @Test fun `delete removes a half-written temp file too and refuses an id that leaves the folder`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val s = measured(store)
        File(dir, "${s.id}.json.tmp").writeText("{")
        assertTrue(store.delete(s.id))
        assertFalse(File(dir, "${s.id}.json.tmp").exists())
        assertThrows(IllegalArgumentException::class.java) { store.delete("../x") }
    }

    // ------------------------------------------------------------------ 3: dropped sockets

    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val editor = DspEditor(InMemoryFingerprintStore())
    private val events = java.util.concurrent.CopyOnWriteArrayList<String>()
    private lateinit var dsp: DspService
    private val drops = ConnectionDrops()

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Speaker 1", volume = 40)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000, onEvent = { events += it; drops.onEvent(it) })
        conn.connected()
        dsp = DspService(conn, editor, InMemorySnapshotStore(), onEvent = { events += it })
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private val bands = (0 until 4).map { i -> Band(BandType.PEAK, 60.0 * 3.0.pow(i), -3.0 - i, 2.0) }
    private fun saves() = fake.commandsReceived("config/players/dsp/save")
    private fun apply() = ApplyFlow.apply(conn, dsp, editor, pid, "Speaker 1", bands, "apply test curve", 48_000.0)

    @Test fun `a lost socket is reported before the request waiting on it fails`() {
        val client = conn.connected()
        var told = false
        client.addCloseListener { Thread.sleep(200); told = true }   // slow on purpose: the failed call must still come after it
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.DropConnection, times = 1)
        assertThrows(Exception::class.java) { client.getDsp(pid) }
        assertTrue(told)
    }

    @Test fun `a socket reset right after the save is re-read and the apply still completes with one save`() {
        // reads: before the save (pass), the read-back (reset), the app's final read (pass)
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Pass, times = 1)
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.DropConnection, times = 1)
        val rb = apply()
        assertEquals(1, saves().size, "the save is never sent twice")
        assertEquals(bands.size, rb.stored.size)
        assertTrue(drops.count >= 1); assertTrue(events.any { it.contains("MA socket lost") }, events.toString())
    }

    @Test fun `a socket reset at the app's final read-back is retried on a new connection`() {
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Pass, times = 2)
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.DropConnection, times = 1)
        val rb = apply()
        assertEquals(1, saves().size); assertEquals(bands.size, rb.stored.size)
    }

    @Test fun `when the read-back cannot be done at all the apply fails and settle reads the speaker and says it landed`() {
        // the read-back and its one retry both reset; the save itself had reached the speaker
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Pass, times = 1)
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.DropConnection, times = 2)
        assertThrows(Exception::class.java) { apply() }
        assertEquals(1, saves().size)
        val r = ApplyFlow.settle(conn, editor, pid, "Speaker 1", AppEq(bands))
        assertEquals(ApplyFlow.Settled.LANDED, r.state, r.text)
        assertTrue(r.text.contains("did land") && r.text.contains("Nothing is half-done"), r.text)
        // the undo entry of the write that landed was kept, so Undo still restores the speaker
        assertNotNull(dsp.lastSnapshot(pid))
        dsp.undo(pid)
        assertEquals(FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP).toString().replace("\"preset_id\":null", ""), fake.dsp.getValue(pid).toString().replace("\"preset_id\":null", ""))
    }

    @Test fun `settle says plainly when the apply did not land and when the speaker cannot be read`() {
        fake.fault("config/players/dsp/save", FakeMaServer.Fault.Error(7, "boom"))
        assertThrows(Exception::class.java) { apply() }
        val r = ApplyFlow.settle(conn, editor, pid, "Speaker 1", AppEq(bands))
        assertEquals(ApplyFlow.Settled.NOT_LANDED, r.state, r.text)
        assertTrue(r.text.contains("did not land"), r.text)
        // the speaker cannot be read twice in a row: reported, with what to do
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.DropConnection, times = 2)
        val u = ApplyFlow.settle(conn, editor, pid, "Speaker 1", AppEq(bands))
        assertEquals(ApplyFlow.Settled.UNREADABLE, u.state, u.text)
        assertTrue(u.text.contains("Undo"), u.text)
    }

    @Test fun `an undo whose verification read is reset is read again and ends restored`() {
        apply()
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.Pass, times = 1)    // the read before the restore
        fake.fault("config/players/dsp/get", FakeMaServer.Fault.DropConnection, times = 1)   // the read-back after it
        dsp.undo(pid)
        assertNull(dsp.lastSnapshot(pid), "the entry is used up only after the restore was verified")
        assertEquals(FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP).toString().replace("\"preset_id\":null", ""), fake.dsp.getValue(pid).toString().replace("\"preset_id\":null", ""))
    }

    // ------------------------------------------------------------------ 3: the step runner reports a drop plainly

    private val direct = Executor { it.run() }

    @Test fun `a step during which the socket was lost says so, whether it finished or not`() {
        val log = EventLog()
        val d = ConnectionDrops()
        val runner = JobRunner(log, direct, d) { it() }
        var ok: String? = null
        runner.run("Reading the speaker", { d.onEvent("MA socket lost: socket failure: Software caused connection abort"); 42 }, onSuccess = { ok = runner.lastDropNote }, onFailure = {})
        assertTrue(ok!!.contains("dropped the connection once during \"Reading the speaker\"") && ok!!.contains("finished"), ok)
        assertTrue(log.lines.any { it.contains("dropped the connection once") })
        var bad: String? = null
        runner.run("Applying", { d.onEvent("MA socket lost: a"); d.onEvent("MA socket lost: b"); error("boom") }, onSuccess = {}, onFailure = { bad = runner.lastDropNote })
        assertTrue(bad!!.contains("2 times during \"Applying\"") && bad!!.contains("did not finish"), bad)
        var none: String? = "x"
        runner.run("Quiet step", { 1 }, onSuccess = { none = runner.lastDropNote }, onFailure = {})
        assertNull(none, "no drop, no note")
        d.onEvent("MA connected: server 2.10"); assertEquals(3, d.count, "only lost sockets are counted")
    }
}
