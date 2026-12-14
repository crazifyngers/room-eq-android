package app.roomeq.android.engine

import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.EqBand
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.FakeMaServer.Fault
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaCommandException
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.MaConnectionException
import app.roomeq.android.ma.MaGroupedPlayerException
import app.roomeq.android.ma.OurEq
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.Executor

/**
 * A Music Assistant socket that died while the app was in the background must not stop a measurement silently.
 * Real MaConnection/MaClient over TLS against the fake MA server, which closes sockets (with and without a close frame),
 * stays silent, or answers with errors; the simulated room stands in for speaker and mic.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResilienceTest {
    private val pid = "up_test1"
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
    private val settings = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT)

    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private lateinit var room: FakeRoom
    private lateinit var dsp: DspService
    private lateinit var engine: MeasurementEngine
    private var editor = DspEditor(InMemoryFingerprintStore())
    private var log = EventLog()

    @BeforeEach fun up() { build() }
    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun build(timeoutMs: Long = 2_000, configure: (FakeMaServer) -> Unit = {}) {
        log = EventLog(); editor = DspEditor(InMemoryFingerprintStore())
        fake = FakeMaServer()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50, powered = true, muted = false)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        configure(fake)
        fake.start()
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs, onEvent = { log.add(it) })
        room = FakeRoom(fake, pid, stimuli)
        dsp = DspService(conn, editor, InMemorySnapshotStore(), onEvent = { log.add(it) })
        engine = MeasurementEngine(conn, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(conn, it), room) }, { log.add(it) })
    }

    /** Replace the server with one configured differently (the default one is stopped first). */
    private fun rebuild(timeoutMs: Long = 2_000, configure: (FakeMaServer) -> Unit) { conn.close(); fake.stop(); build(timeoutMs, configure) }

    private fun waitUntil(ms: Long = 5_000, cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    private fun playMedia() = fake.commandsReceived("player_queues/play_media")
    private fun lines() = log.lines

    // ------------------------------------------------------------------ the incident: socket closed while the app was away

    @Test fun serverClosesTheSocketWithACloseFrame_preflightReconnects_andPlayMediaIsReceived() {
        conn.connected()
        assertEquals(1, fake.authCount.get())
        fake.closeAllSockets(1001, "going away")           // what MA does to a client that missed its heartbeat
        assertTrue(waitUntil { !conn.isOpen }, "the app must notice the close frame")

        val pf = engine.preflight(pid)                       // right before the confirmation dialog
        assertEquals("50", pf.volumeText)
        assertEquals(2, fake.authCount.get(), "preflight opened a new socket")

        val cap = engine.measureSweep(pid, null)
        assertNotNull(cap.result)
        assertEquals(1, playMedia().size, "play_media reached Music Assistant")
        println(lines().joinToString("\n"))
    }

    @Test fun serverDropsTheTcpConnectionWithoutACloseFrame_preflightReconnects_andPlayMediaIsReceived() {
        conn.connected()
        fake.dropAllSockets()
        assertTrue(waitUntil { !conn.isOpen })

        val pf = engine.preflight(pid)
        assertEquals("50", pf.volumeText)
        assertEquals(2, fake.authCount.get())

        engine.measureSweep(pid, null)
        assertEquals(1, playMedia().size)
    }

    @Test fun aHalfOpenSocketThatNeverAnswersIsReplacedByThePreflight() {
        conn.connected()
        fake.muteAllSockets()
        val pf = engine.preflight(pid)
        assertEquals("50", pf.volumeText)
        assertEquals(2, fake.authCount.get())
        assertTrue(lines().any { it.contains("timed out") && it.contains("reconnecting and retrying once") }, lines().toString())
    }

    @Test fun preflightThatCannotReadThePlayerFailsAndNothingIsPlayed() {
        conn.connected()
        fake.fault("players/get", Fault.Silent, times = 2)   // both the read and its single retry get no answer
        val e = assertThrows(MaConnectionException::class.java) { engine.preflight(pid) }
        assertTrue(e.message!!.contains("timed out"), e.message)
        assertTrue(playMedia().isEmpty())
    }

    // ------------------------------------------------------------------ the capture itself

    @Test fun captureIsRedoneOnceWhenTheServerClosesTheSocketAtPlayMedia() {
        conn.connected()
        fake.fault("player_queues/play_media", Fault.CloseConnection(1001, "going away"))
        val clearsBefore = fake.commandsReceived("player_queues/clear").size
        val cap = engine.measureSweep(pid, null)
        assertNotNull(cap.result)
        assertEquals(2, playMedia().size, "once on the dead socket, once more after reconnecting")
        assertEquals(2, fake.authCount.get())
        assertTrue(fake.commandsReceived("player_queues/clear").size >= clearsBefore + 2, "queue stopped+cleared after the abort and after the redo")
        assertEquals(1, room.plays, "only the second attempt reached the speaker")
        val l = lines()
        assertTrue(l.any { it.contains("Connection to Music Assistant failed during the sweep") }, l.toString())
        assertTrue(l.any { it.contains("Reconnecting, then stopping and clearing the queue") }, l.toString())
        assertTrue(l.any { it.contains("doing the sweep once more") }, l.toString())
    }

    @Test fun captureIsRedoneOnceWhenTheConnectionIsDroppedAtPlayMedia() {
        conn.connected()
        fake.fault("player_queues/play_media", Fault.DropConnection)
        engine.measureSweep(pid, null)
        assertEquals(2, playMedia().size)
        assertEquals(1, room.plays)
    }

    @Test fun captureIsRedoneOnceWhenPlayMediaGetsNoAnswerAtAll() {
        conn.connected()
        fake.fault("player_queues/play_media", Fault.Silent)
        engine.measureSweep(pid, null)
        assertEquals(2, playMedia().size)
        assertEquals(1, room.plays)
    }

    @Test fun aSecondFailureStopsWithTheError() {
        conn.connected()
        fake.fault("player_queues/play_media", Fault.DropConnection, times = 2)
        val clears = fake.commandsReceived("player_queues/clear").size
        val e = assertThrows(MaConnectionException::class.java) { engine.measureSweep(pid, null) }
        assertNotNull(e.message)
        assertEquals(2, playMedia().size, "exactly one retry")
        assertEquals(0, room.plays)
        assertTrue(fake.commandsReceived("player_queues/clear").size > clears, "and the queue was still stopped and cleared")
    }

    @Test fun aServerErrorOnPlayMediaIsNotRetried() {
        conn.connected()
        fake.fault("player_queues/play_media", Fault.Error(5, "Media not found"))
        val e = assertThrows(MaCommandException::class.java) { engine.measureSweep(pid, null) }
        assertEquals(5, e.errorCode)
        assertEquals(1, playMedia().size)
    }

    @Test fun theSocketDyingAfterPlayMediaStillStopsAndClearsOnANewOne() {
        conn.connected()
        // the socket dies after play_media was answered, while the sweep plays; only the final stop/clear notices
        val killer = object : StimulusPlayer {
            private val inner = RoomPlayer(MaStimulusPlayer(conn, pid), room)
            override fun play(url: String) { inner.play(url); fake.closeAllSockets(); assertTrue(waitUntil { !conn.isOpen }) }
            override fun stopAndClear() = inner.stopAndClear()
        }
        val e = MeasurementEngine(conn, dsp, editor, room, stimuli, room, { killer }, { log.add(it) })
        val cap = e.measureSweep(pid, null)
        assertNotNull(cap.result)
        assertEquals(1, playMedia().size, "the capture had its sound: no redo")
        assertTrue(fake.commandsReceived("player_queues/stop").isNotEmpty())
        assertTrue(fake.commandsReceived("player_queues/clear").isNotEmpty())
        assertTrue(fake.authCount.get() >= 2)
    }

    // ------------------------------------------------------------------ progress events: every step, each with a time

    @Test fun everyStepOfASweepIsAnEventWithALocalTime() {
        engine.preflight(pid)
        engine.prepare(pid, MeasureKind.RAW, 500, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        engine.measureSweep(pid, null)
        val l = lines()
        println(l.joinToString("\n"))
        val stamp = Regex("^\\d{1,2}:\\d\\d:\\d\\d [AP]M ")
        assertTrue(l.all { stamp.containsMatchIn(it) }, "every event starts with h:mm:ss AM: $l")
        fun has(s: String) = assertTrue(l.any { it.contains(s) }, "missing event '$s' in $l")
        has("MA connecting to wss://localhost")
        has("MA connected: server 2.10.8")
        has("Reading the speaker")
        has("Living Room: available, powered on, idle, volume 50\u00A0%")
        has("Reading the DSP config of Living Room")
        has("No fit of this app is switched on for Living Room")
        has("Settling for 0.5\u00A0s")
        has("Mic started (48\u00A0kHz)")
        has("Starting the test sound: https://ha.example.invalid/local/room-eq/roomeq-sweep-48k-5s-ref-v2.wav?v=c370a5a9cf2c")
        has("Test sound requested: https://ha.example.invalid/local/room-eq/roomeq-sweep-48k-5s-ref-v2.wav?v=c370a5a9cf2c")
        has("Sound detected ")
        has("Capture done")
        has("Stopping playback and clearing the queue")
        has("Queue stopped and cleared")
        val order = listOf("Mic started", "Starting the test sound", "Test sound requested", "Sound detected", "Capture done", "Queue stopped and cleared")
            .map { k -> l.indexOfFirst { it.contains(k) } }
        assertEquals(order.sorted(), order, "in the order they happen")
    }

    @Test fun switchingTheAppsEqOffIsAnEvent() {
        dsp.applyCorrection(pid, OurEq(listOf(EqBand(63.0, 4.0, -4.5)), preamp = 0.0))
        val prep = engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        assertTrue(prep.disabledOurs)
        assertTrue(lines().any { it.contains("Switched this app's fit off on Living Room") }, lines().toString())
        assertTrue(lines().any { it.contains("DSP: saving \"disable ours (raw measurement)\"") }, lines().toString())
        assertTrue(lines().any { it.contains("saved and read back OK") }, lines().toString())
    }

    @Test fun noSoundWithinTheTimeoutIsAnEventAndTheQueueIsStillCleared() {
        val silent = FakeRoom(fake, pid, stimuli, gainDb = -200.0)
        val e = MeasurementEngine(conn, dsp, editor, silent, stimuli, silent, { RoomPlayer(MaStimulusPlayer(conn, it), silent) }, { log.add(it) })
        val clears = fake.commandsReceived("player_queues/clear").size
        assertThrows(NoSignalException::class.java) { e.measureSweep(pid, null) }
        assertTrue(lines().any { it.contains("No sound within 20\u00A0s after the play command") }, lines().toString())
        assertEquals(clears + 1, fake.commandsReceived("player_queues/clear").size)
        assertEquals(1, playMedia().size, "no-sound is not a connection failure: no redo")
    }

    // ------------------------------------------------------------------ preflight

    @Test fun preflightReportsTheRealVolumeIntegerFiftyAsFifty() {
        val pf = engine.preflight(pid)
        assertEquals("50", pf.volumeText)
        assertEquals("Living Room: available, powered on, idle, volume 50\u00A0%", pf.summary)
        val msg = PlayConfirm.message("Living Room", pf, "3 sweeps of about 7 s per position", rawKind = true)
        assertTrue(msg.contains("at its current volume (50\u00A0%)"), msg)
        assertFalse(msg.contains("volume (?)"))
        assertTrue(msg.contains("This app's fit on Living Room (if present) is switched off first"))
    }

    @Test fun theConfirmationSaysTheVolumeIsTheOneForTheWholeSession() {
        val pf = engine.preflight(pid)
        val msg = PlayConfirm.message("Living Room", pf, "x", rawKind = false)
        assertTrue(msg.contains("at its current volume (50\u00A0%)"), msg)
        assertTrue(msg.contains("This volume is the one for the whole session: if it changes, the measurement stops and asks you to set it back."), msg)
        assertFalse(msg.contains("announcement", ignoreCase = true), msg)
    }

    @Test fun anUnreportedVolumeIsAQuestionMarkWithAWarning() {
        rebuild { it.players[pid] = FakeMaServer.player(pid, "Living Room") }
        val pf = engine.preflight(pid)
        assertEquals("?", pf.volumeText)
        assertTrue(pf.notes.any { it.contains("did not report a volume") }, pf.notes.toString())
    }

    @Test fun preflightRefusesAnUnavailableSpeaker() {
        rebuild { it.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50, available = false) }
        val e = assertThrows(PreflightBlockedException::class.java) { engine.preflight(pid) }
        assertTrue(e.message!!.contains("not available"), e.message)
    }

    @Test fun preflightRefusesAGroupedOrSyncedSpeaker() {
        rebuild { it.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50, syncedTo = "other") }
        val e = assertThrows(MaGroupedPlayerException::class.java) { engine.preflight(pid) }
        assertTrue(e.message!!.contains("grouped"), e.message)
    }

    @Test fun preflightRefusesAMutedSpeakerAndVolumeZero() {
        rebuild { it.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50, muted = true) }
        assertTrue(assertThrows(PreflightBlockedException::class.java) { engine.preflight(pid) }.message!!.contains("muted"))
        rebuild { it.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 0) }
        assertTrue(assertThrows(PreflightBlockedException::class.java) { engine.preflight(pid) }.message!!.contains("volume is 0"))
    }

    @Test fun preflightNotesAPoweredOffOrPlayingSpeakerButDoesNotBlock() {
        rebuild { it.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 40, powered = false, state = "playing") }
        val pf = engine.preflight(pid)
        assertEquals("40", pf.volumeText)
        assertTrue(pf.notes.any { it.contains("powered off") }, pf.notes.toString())
        assertTrue(pf.notes.any { it.contains("is playing right now") }, pf.notes.toString())
        assertTrue(PlayConfirm.message("Living Room", pf, "x", false).contains("powered off"))
    }

    // ------------------------------------------------------------------ prepare() never leaves our EQ off without telling

    @Test fun aFailedPrepareSwitchesOurEqBackOn() {
        dsp.applyCorrection(pid, OurEq(listOf(EqBand(63.0, 4.0, -4.5)), preamp = 0.0))
        val live = fake.dsp.getValue(pid)
        // prepare reads the DSP four times (the plan shown before, disable: read + read-back, then 'during'); fail the fourth read with a server error
        fake.fault("config/players/dsp/get", Fault.Pass, times = 3)
        fake.fault("config/players/dsp/get", Fault.Error(7, "boom"))
        val e = assertThrows(MaCommandException::class.java) { engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP) }
        assertEquals(7, e.errorCode)
        assertEquals(live.toString(), fake.dsp.getValue(pid).toString(), "this app's EQ is on again, exactly as before")
        assertTrue(lines().any { it.contains("switching it back on") }, lines().toString())
        assertTrue(lines().any { it.contains("This app's fit is switched back on") }, lines().toString())
    }

    // ------------------------------------------------------------------ failures are visible in the export

    private fun ctx(lastError: String? = null) =
        SessionExport.Context("v0.2.1", "host", "fake 48000 Hz", null, "fake 2.10.8", stimuli.sweepUrl, stimuli.pinkUrl, lastError = lastError)

    private fun export(): JsonObject =
        Json.parseToJsonElement(SessionExport.build(ctx(log.lastError), settings, null, null, emptyList(), null, log.lines)).jsonObject

    private val direct = Executor { it.run() }

    @Test fun aCommandErrorProducesAnErrorEventWithClassAndMessageInTheExport() {
        val runner = JobRunner(log, direct) { it() }
        var failure: Throwable? = null
        val started = runner.run("Reading Living Room", { conn.player("nobody") }, onSuccess = { throw AssertionError("must fail") }, onFailure = { failure = it })
        assertTrue(started)
        assertTrue(failure is MaCommandException, "$failure")
        val line = log.lastError!!
        assertTrue(
            Regex("^\\d{1,2}:\\d\\d:\\d\\d [AP]M ERROR Reading Living Room: MaCommandException: MA command 'players/get' failed \\(code 10\\): Player not found$").matches(line),
            line,
        )
        val o = export()
        assertTrue(o["events"]!!.jsonArray.any { it.jsonPrimitive.content == line }, "the ERROR event is in the export's events")
        assertEquals(line, o["last_error"]!!.jsonPrimitive.content)
        assertFalse(runner.busy)
    }

    @Test fun aCommandTimeoutProducesAnErrorEventWithClassAndMessageInTheExport() {
        rebuild(timeoutMs = 1_500) {}
        conn.connected()
        fake.fault("players/get", Fault.Silent, times = 2)   // the read and its one retry
        val runner = JobRunner(log, direct) { it() }
        var failure: Throwable? = null
        runner.run("Reading Living Room", { conn.player(pid) }, onSuccess = { throw AssertionError("must fail") }, onFailure = { failure = it })
        assertTrue(failure is MaConnectionException, "$failure")
        val line = log.lastError!!
        assertTrue(
            Regex("^\\d{1,2}:\\d\\d:\\d\\d [AP]M ERROR Reading Living Room: MaConnectionException: 'players/get' timed out after 1500 ms$").matches(line),
            line,
        )
        val o = export()
        assertTrue(o["events"]!!.jsonArray.any { it.jsonPrimitive.content == line })
        assertEquals(line, o["last_error"]!!.jsonPrimitive.content)
    }

    @Test fun aUserStopIsNotAnError() {
        val runner = JobRunner(log, direct) { it() }
        var failure: Throwable? = null
        runner.run("Measuring Spot 1", { throw MeasurementCancelled() }, onSuccess = { }, onFailure = { failure = it })
        assertTrue(failure is MeasurementCancelled)
        assertNull(log.lastError)
        assertTrue(lines().any { it.endsWith("Measuring Spot 1: stopped by the user") }, lines().toString())
    }

    @Test fun onlyOneJobRunsAtATime() {
        val pending = ArrayList<Runnable>()
        val runner = JobRunner(log, { pending += it }) { it() }
        assertTrue(runner.run("a", { 1 }, onSuccess = { }, onFailure = { }))
        assertTrue(runner.busy)
        assertFalse(runner.run("b", { 2 }, onSuccess = { }, onFailure = { }))
        pending.single().run()
        assertFalse(runner.busy)
    }

    @Test fun theExportCarriesVersionConnectionEventsAndTheCalibrationFile() {
        conn.connected(); fake.closeAllSockets(); waitUntil { !conn.isOpen }; conn.connected()
        val c = SessionExport.Context(
            "v0.2.1", "host", "fake 48000 Hz", "UMM-6_0000000_90deg.txt 5.00-20000 Hz", "fake 2.10.8", stimuli.sweepUrl, stimuli.pinkUrl,
            appVersionCode = 3,
            calFile = SessionExport.CalFileInfo("UMM-6_0000000_90deg.txt", "\"Sens Factor =-19.975dB, SERNO: 0000000\"", 512, 5.0, 20000.0, -19.975),
            lastError = "23:20:42 ERROR Reading Living Room: MaConnectionException: 'players/get' timed out after 10000 ms",
            connectionEvents = lines().filter { it.contains(" MA ") },
        )
        val txt = SessionExport.build(c, settings, null, null, emptyList(), null, lines())
        val o = Json.parseToJsonElement(txt).jsonObject
        assertEquals("v0.2.1", o["app"]!!.jsonPrimitive.content)
        assertEquals("3", o["app_version_code"]!!.jsonPrimitive.content)
        val cal = o["calibration_file"]!!.jsonObject
        assertEquals("UMM-6_0000000_90deg.txt", cal["display_name"]!!.jsonPrimitive.content)
        assertEquals("\"Sens Factor =-19.975dB, SERNO: 0000000\"", cal["first_header_line"]!!.jsonPrimitive.content)
        assertEquals("23:20:42 ERROR Reading Living Room: MaConnectionException: 'players/get' timed out after 10000 ms", o["last_error"]!!.jsonPrimitive.content)
        val connLines = (o["connection"] as JsonArray).map { it.jsonPrimitive.content }
        assertTrue(connLines.count { it.contains("MA connected:") } == 2, connLines.toString())
        assertTrue(connLines.any { it.contains("MA socket lost:") }, connLines.toString())
        assertFalse(txt.contains(fake.adminToken))
    }

    @Test fun theExportWithoutNewDataStillWorks() {
        val o = export()
        assertEquals("none", o["last_error"]!!.jsonPrimitive.content)
        assertTrue(o["connection"]!!.jsonArray.isEmpty())
        assertNull(o["stream"])
        assertNull(o["calibration_file"])
    }

    // ------------------------------------------------------------------ failures and stops around a measurement

    @Test fun aSwitchOffThatLandedButFailedToVerifyIsPutBackBeforeTheErrorIsShown() {
        dsp.applyCorrection(pid, OurEq(listOf(EqBand(63.0, 4.0, -4.5)), preamp = 0.0))
        val live = fake.dsp.getValue(pid)
        // the save lands, its answer is lost, and the read-back fails: ours is off on the speaker although prepare() failed
        fake.fault("config/players/dsp/save", Fault.ApplyThenSilent)
        fake.fault("config/players/dsp/get", Fault.Pass, times = 2)      // the live read, the re-read after the lost answer
        fake.fault("config/players/dsp/get", Fault.Error(7, "boom"))      // the read-back inside the write
        val e = assertThrows(MaCommandException::class.java) { engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP) }
        assertEquals(7, e.errorCode)
        assertEquals(live.toString(), fake.dsp.getValue(pid).toString(), "this app's EQ is on again, exactly as before")
        assertTrue(lines().any { it.contains("it may have been switched off: putting it back") }, lines().toString())
        assertTrue(lines().any { it.contains("This app's fit is switched back on") }, lines().toString())
    }

    @Test fun aStopPressedDuringAnEarlierMeasurementDoesNotAbortTheNextOne() {
        engine.cancel()
        engine.preflight(pid)                       // every new action starts clean
        val cap = engine.measureSweep(pid, null)
        assertNotNull(cap.result)
        engine.cancel()
        engine.levelCheck(1.0)
    }

    @Test fun aStopWhileAMeasurementRunsStillStopsIt() {
        lateinit var e: MeasurementEngine
        val stopper = object : StimulusPlayer {
            private val inner = RoomPlayer(MaStimulusPlayer(conn, pid), room)
            override fun play(url: String) { inner.play(url); e.cancel() }
            override fun stopAndClear() = inner.stopAndClear()
        }
        e = MeasurementEngine(conn, dsp, editor, room, stimuli, room, { stopper }, { log.add(it) })
        val clears = fake.commandsReceived("player_queues/clear").size
        assertThrows(MeasurementCancelled::class.java) { e.measureSweep(pid, null) }
        assertEquals(clears + 1, fake.commandsReceived("player_queues/clear").size, "and the queue was still cleared")
    }

    @Test fun aResultCallbackThatThrowsIsLoggedAndReportedNotLeftToCrashTheUiThread() {
        val runner = JobRunner(log, direct) { it() }
        var failure: Throwable? = null
        runner.run("Reading Living Room", { 42 }, onSuccess = { throw java.util.UnknownFormatConversionException("%") }, onFailure = { failure = it })
        assertTrue(failure is java.util.UnknownFormatConversionException, "$failure")
        val line = log.lastError!!
        assertTrue(line.contains("ERROR Reading Living Room (showing the result): UnknownFormatConversionException"), line)
        assertFalse(runner.busy)
    }

    @Test fun aQueueThatCouldNotBeClearedIsAWarningOnThePositionNotOnlyAProgressLine() {
        fake.fault("player_queues/stop", Fault.Error(4, "player is gone"))
        val pos = engine.measureSpot(pid, "Spot 1", true, 1, null, 0)
        assertTrue(pos.warnings.any { it.contains("could not be stopped and cleared") && it.contains("player is gone") }, pos.warnings.toString())
        assertTrue(lines().any { it.contains("Could not stop/clear the queue: MaCommandException") }, lines().toString())
        assertTrue(fake.commandsReceived("player_queues/clear").isNotEmpty(), "clear still ran after the failed stop")
    }

    @Test fun theSettleAfterARedoLetsTheRoomGoQuiet() {
        conn.connected()
        fake.fault("player_queues/play_media", Fault.DropConnection)
        engine.measureSweep(pid, null)
        assertTrue(lines().any { it.contains("letting the room go quiet for 2\u00A0s, then doing the sweep once more") }, lines().toString())
    }
}
