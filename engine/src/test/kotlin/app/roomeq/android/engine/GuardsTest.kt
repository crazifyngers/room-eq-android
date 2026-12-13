package app.roomeq.android.engine

import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.QueueFixtures.PID
import app.roomeq.android.engine.QueueFixtures.queue
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.EqBand
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.FakeMaServer.Fault
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.OurEq
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Measurement guards (v0.2.1, v0.2.2), end to end against the fake Music Assistant server and the simulated room: what the preflight
 * refuses, how the engine makes sure the test sound is what plays (an announcement is caught by the queue not taking the command: the
 * flag itself is not on the API), what it does when the speaker changes under a capture or away from the volume the user confirmed,
 * and when the stream check runs, polls, stops, asks the user or only marks the result unverified.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GuardsTest {
    private val pid = PID
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
    private val ours = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")), preamp = 0.0)

    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private lateinit var room: FakeRoom
    private lateinit var dsp: DspService
    private lateinit var engine: MeasurementEngine
    private var editor = DspEditor(InMemoryFingerprintStore())
    private var log = EventLog()

    @BeforeEach fun up() {
        log = EventLog(); editor = DspEditor(InMemoryFingerprintStore())
        fake = FakeMaServer()
        fake.players[pid] = player()
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        // the queue as MA reports it for a sound effect playing through the speaker's CURRENT saved DSP chain
        fake.queueProvider = { queue(dsp = fake.dsp[pid]) }
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000, onEvent = { log.add(it) })
        room = FakeRoom(fake, pid, stimuli)
        dsp = DspService(conn, editor, InMemorySnapshotStore(), onEvent = { log.add(it) })
        engine = MeasurementEngine(conn, dsp, editor, room, stimuli, room, { RoomPlayer(MaStimulusPlayer(conn, it), room) }, { log.add(it) })
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun player(volume: Int = 50, muted: Boolean = false, state: String = "idle", extra: String = "") =
        FakeMaServer.player(pid, "Living Room", volume = volume, powered = true, muted = muted, state = state, extraJson = extra)

    private fun playMedia() = fake.commandsReceived("player_queues/play_media")
    private fun clears() = fake.commandsReceived("player_queues/clear").size
    private fun lines() = log.lines
    private fun streamLines() = lines().filter { it.contains("Stream check: ") }
    private fun queueReads() = fake.commandsReceived("player_queues/get").size

    /** The saved DSP switched off (DSP-level `enabled` false): nothing Music Assistant could silently drop from the plan. */
    private fun dspOff() { fake.dsp[pid] = JsonObject(fake.dsp.getValue(pid) + ("enabled" to JsonPrimitive(false))) }

    // ------------------------------------------------------------------ B4: preflight refuses repeat and an announcement

    @Test fun preflightStopsWhenRepeatIsOnAndDoesNotChangeIt() {
        for (mode in listOf("one", "all")) {
            fake.queueProvider = { queue(repeat = mode) }
            val e = assertThrows(PreflightBlockedException::class.java) { engine.preflight(pid) }
            assertEquals("Repeat is on for Living Room in Music Assistant: turn it off and try again", e.message)
        }
        fake.queueProvider = { queue(repeat = "weird") }
        assertTrue(assertThrows(PreflightBlockedException::class.java) { engine.preflight(pid) }.message!!.contains("'weird'"))
        assertTrue(fake.received.none { it["command"]!!.jsonPrimitive.content in setOf("player_queues/repeat", "player_queues/play_media") }, "nothing was changed or played")
        fake.queueProvider = { queue(repeat = "off") }
        assertEquals("50", engine.preflight(pid).volumeText)
        fake.queueProvider = { null }                       // a queue MA does not know yet is not a repeat queue
        assertEquals("50", engine.preflight(pid).volumeText)
    }

    @Test fun noTextClaimsAnAnnouncementCheck() {
        // Music Assistant 2.10.14 keeps its announcement flag off the API (server models/player.py:1458-1466): what guards against an
        // announcement is that the queue must take the play command, plus the volume and mute compare. Nothing says otherwise.
        val pf = engine.preflight(pid)
        val text = lines().joinToString("\n") + "\n" + PlayConfirm.message("Living Room", pf, "3 sweeps", true) + "\n" + pf.summary + pf.notes
        assertFalse(text.contains("announcement", ignoreCase = true), text)
        engine.measureSweep(pid, null)
        assertTrue(lines().none { it.contains("announcement", ignoreCase = true) }, lines().toString())
        // the server-only flag is not read: a player that happened to carry it is not blocked by it
        fake.players[pid] = player(extra = ""","extra_data":{"announcement_in_progress":true}""")
        assertEquals("50", engine.preflight(pid).volumeText)
    }

    // ------------------------------------------------------------------ B5: playing within about 6 s, and it is the test sound

    @Test fun aSpeakerThatNeverStartsPlayingStopsTheCaptureAfterAboutSixSecondsNotTwenty() {
        fake.playOnPlayMedia = false                        // accepted, ignored: what MA does during an announcement
        val before = clears()
        val e = assertThrows(PlaybackNotStartedException::class.java) { engine.measureSweep(pid, null) }
        assertEquals("Music Assistant did not start playing on Living Room (an announcement, or the file could not be fetched)", e.message)
        assertEquals(1, playMedia().size, "not retried: this is not a connection failure")
        assertEquals(before + 1, clears(), "the queue is still stopped and cleared")
        assertTrue(room.nowMs() in 6_000..12_000, "pre-roll plus the 6 s wait, not the 20 s acoustic timeout: ${room.nowMs()} ms")
        assertTrue(lines().none { it.contains("No sound within") })
    }

    @Test fun aSpeakerThatPlaysSomethingElseIsNotMistakenForTheTestSound() {
        // an announcement is playing: MA ignored our queue command, the player is "playing" the announcement
        fake.queueProvider = { queue(itemName = "Announcement", itemId = "tts://abc") }
        val e = assertThrows(PlaybackNotStartedException::class.java) { engine.measureSweep(pid, null) }
        assertEquals(
            "Music Assistant is playing something else on Living Room ('Announcement'), not the test sound: the queue did not take the command (an announcement, or another source took over)",
            e.message,
        )
        assertEquals(1, playMedia().size)
    }

    // ------------------------------------------------------------------ item 1: play_media ignored on an empty queue

    @Test fun anIgnoredPlayMediaOnAnEmptyQueueStopsEvenWhenThePlayerReportsPlaying() {
        // an announcement plays: MA ignores the queue command, nothing is queued, the player reports "playing" the announcement
        fake.playOnPlayMedia = false
        fake.players[pid] = player(state = "playing")
        fake.queueProvider = { queue(currentItem = false, state = "idle", dsp = fake.dsp[pid]) }
        val before = clears()
        val e = assertThrows(PlaybackNotStartedException::class.java) { engine.measureSweep(pid, null) }
        assertEquals(
            "Music Assistant reports Living Room playing, but its queue has no current item: the queue did not take the command (an announcement, or another source took over)",
            e.message,
        )
        assertEquals(1, playMedia().size, "not retried")
        assertEquals(before + 1, clears(), "the queue is still stopped and cleared")
        assertTrue(room.nowMs() in 6_000..12_000, "stopped after about 6 s, not at the 20 s acoustic timeout: ${room.nowMs()} ms")
    }

    @Test fun aQueueMusicAssistantDoesNotKnowAtAllStillProvesNothing() {
        fake.queueProvider = null                                       // player_queues/get answers null: no evidence either way
        assertNotNull(engine.measureSweep(pid, null).result)
    }

    @Test fun aNewQueueItemIsTheTestSoundWhateverMusicAssistantCallsIt() {
        // MA names the item by some other rule than the URL: a new queue item id after play_media is enough, no false stop
        val reads = AtomicInteger()
        fake.queueProvider = {
            if (reads.incrementAndGet() == 1) queue(itemName = "Old song", itemId = "spotify--1", queueItemId = "old", dsp = fake.dsp[pid])
            else queue(itemName = "Some Title", itemId = "builtin--xyz", queueItemId = "new", dsp = fake.dsp[pid])
        }
        val cap = engine.measureSweep(pid, null)
        assertNotNull(cap.result)
        assertEquals(1, playMedia().size)
    }

    @Test fun repeatTurnedOnBetweenSweepsStopsTheNextCapture() {
        engine.measureSweep(pid, null)
        fake.queueProvider = { queue(repeat = "all", dsp = fake.dsp[pid]) }
        val e = assertThrows(PreflightBlockedException::class.java) { engine.measureSweep(pid, null) }
        assertEquals("Repeat is on for Living Room in Music Assistant: turn it off and try again", e.message)
        assertEquals(1, playMedia().size, "nothing was played into a looping queue")
    }

    @Test fun aSlowStartIsWaitedForAndReported() {
        fake.playOnPlayMedia = false
        val sawPlay = AtomicBoolean(); val gets = AtomicInteger()
        fake.onReceive = { cmd, _ ->
            if (cmd == "player_queues/play_media") sawPlay.set(true)
            if (cmd == "players/get" && sawPlay.get() && gets.incrementAndGet() == 3) fake.players[pid] = player(state = "playing")
        }
        val cap = engine.measureSweep(pid, null)
        assertNotNull(cap.result)
        assertTrue(lines().any { it.contains("Music Assistant reports Living Room playing after 0.6\u00A0s") }, lines().toString())
    }

    @Test fun thePlayingStateIsReportedInTheEventsOfANormalCapture() {
        engine.measureSweep(pid, null)
        assertTrue(lines().any { it.contains("Waiting for Music Assistant to report Living Room playing the test sound") })
        assertTrue(lines().any { it.contains("Music Assistant reports Living Room playing after 0\u00A0s") })
        assertTrue(lines().any { it.endsWith("Before the capture: volume 50\u00A0%, idle") }, lines().toString())
    }

    // ------------------------------------------------------------------ B6: the speaker changes under a capture

    @Test fun aVolumeChangedWhileTheSoundStartsDiscardsTheCaptureAndItIsDoneOnceMore() {
        val n = AtomicInteger()
        fake.onReceive = { cmd, _ -> if (cmd == "player_queues/play_media" && n.incrementAndGet() == 1) fake.players[pid] = player(volume = 30) }
        val cap = engine.measureSweep(pid, null)
        assertNotNull(cap.result)
        assertEquals(2, playMedia().size)
        assertTrue(lines().any { it.contains("Discarding this capture: the volume of Living Room changed from 50\u00A0% to 30\u00A0%") }, lines().toString())
        assertTrue(lines().any { it.contains("doing the sweep once more") })
        assertTrue(lines().any { it.contains("Before the capture: volume 30\u00A0%") }, "the redo starts from the new volume")
    }

    @Test fun aMuteDuringTheCaptureDiscardsItAndTheRedoStopsBecauseTheSpeakerIsMuted() {
        val n = AtomicInteger()
        fake.onReceive = { cmd, _ -> if (cmd == "player_queues/play_media" && n.incrementAndGet() == 1) fake.players[pid] = player(muted = true) }
        val e = assertThrows(PreflightBlockedException::class.java) { engine.measureSweep(pid, null) }
        assertEquals("Living Room is muted in Music Assistant. Unmute it, then check again.", e.message)
        assertTrue(lines().any { it.contains("Discarding this capture: Living Room was muted") }, lines().toString())
        assertEquals(1, playMedia().size)
    }

    @Test fun aSpeakerThatChangesOnEveryTryStopsWithTheError() {
        val n = AtomicInteger()
        fake.onReceive = { cmd, _ -> if (cmd == "player_queues/play_media") fake.players[pid] = player(volume = 50 - 10 * n.incrementAndGet()) }
        val e = assertThrows(CaptureDisturbedException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(e.message!!.contains("changed from 40\u00A0% to 30\u00A0%") && e.message!!.contains("two tries in a row") && e.message!!.contains("leave the speaker's volume and mute alone"), e.message)
        assertEquals(2, playMedia().size)
        assertTrue(lines().any { it.contains("Discarding this capture again") })
    }

    @Test fun aPlayerUpdatedEventDuringTheCaptureIsEnoughToDiscardIt() {
        val n = AtomicInteger()
        fake.onReceive = { cmd, _ -> if (cmd == "player_queues/play_media" && n.incrementAndGet() == 1) fake.pushEvent("player_updated", pid, FakeMaServer.obj("""{"player_id":"$pid","volume_level":20,"volume_muted":false}""")) }
        engine.measureSweep(pid, null)
        assertEquals(2, playMedia().size)
        assertTrue(lines().any { it.contains("Discarding this capture: the volume of Living Room changed from 50\u00A0% to 20\u00A0% (reported by Music Assistant)") }, lines().toString())
    }

    @Test fun anEventForAnotherPlayerOrWithTheSameVolumeIsIgnored() {
        val n = AtomicInteger()
        fake.onReceive = { cmd, _ ->
            if (cmd == "player_queues/play_media" && n.incrementAndGet() == 1) {
                fake.pushEvent("player_updated", "someone-else", FakeMaServer.obj("""{"volume_level":5}"""))
                fake.pushEvent("player_updated", pid, FakeMaServer.obj("""{"volume_level":50,"volume_muted":false,"elapsed_time":3.0}"""))
                fake.pushEvent("queue_updated", pid, FakeMaServer.obj("""{"volume_level":5}"""))
            }
        }
        engine.measureSweep(pid, null)
        assertEquals(1, playMedia().size, "no redo")
    }

    /** The queue as MA reports it while the pink noise plays (the moving-mic stimulus has its own file name). */
    private fun pinkQueue(extra: (JsonObject) -> JsonObject = { it }): () -> JsonObject = {
        val f = StimulusSpec.PINK_FILE
        extra(queue(itemName = f, itemId = "https://ha.example.invalid/local/room-eq/$f?v=f6b6c587f6a4", dsp = fake.dsp[pid]))
    }

    @Test fun theMovingMicCaptureIsDiscardedAsSoonAsTheSpeakerChanges() {
        fake.queueProvider = { pinkQueue()() }
        val n = AtomicInteger()
        fake.onReceive = { cmd, _ -> if (cmd == "player_queues/play_media" && n.incrementAndGet() == 1) fake.pushEvent("player_updated", pid, FakeMaServer.obj("""{"volume_level":10}""")) }
        val p = engine.measureMovingMic(pid, "MMM", false, 10.0, null)
        assertNotNull(p.response)
        assertEquals(2, playMedia().size)
        assertTrue(lines().any { it.contains("Discarding this capture") && it.contains("reported by Music Assistant") }, lines().toString())
    }

    // ------------------------------------------------------------------ B7: the stream check

    @Test fun theStreamCheckLineReadsTheWayTheUserWillCheckIt() {
        engine.measureSweep(pid, null)
        val r = engine.streamCheck!!
        assertEquals(StreamVerdict.OK, r.verdict, r.problems.toString())
        assertTrue(lines().any { it.endsWith("Stream check: OK: sound effect, normalization disabled, crossfade disabled, DSP enabled with 2 filters, 48\u00A0kHz") }, streamLines().toString())
    }

    @Test fun theStreamCheckWaitsForAudioProcessingToAttach() {
        val reads = AtomicInteger()
        fake.queueProvider = { queue(apPresent = reads.incrementAndGet() >= 4, dsp = fake.dsp[pid]) }
        engine.measureSweep(pid, null)
        assertEquals(StreamVerdict.OK, engine.streamCheck!!.verdict)
        assertEquals(4, queueReads(), "the baseline read, the read that confirmed playing, then every 300 ms until it attached")
    }

    @Test fun audioProcessingThatNeverAttachesWithTheSavedDspOffIsUnverifiedAfterAboutFiveSecondsAndTheMeasurementGoesOn() {
        dspOff()
        fake.queueProvider = { queue(apPresent = false, dsp = fake.dsp[pid]) }
        val cap = engine.measureSweep(pid, null)
        assertNotNull(cap.result, "the capture is kept")
        val r = engine.streamCheck!!
        assertEquals(StreamVerdict.UNVERIFIED, r.verdict)
        assertTrue(r.unverifiedBecause!!.contains("audio_processing did not attach"), r.unverifiedBecause)
        assertTrue(queueReads() in 18..21, "baseline + playing + polled every 300 ms for about 5 s: ${queueReads()} reads")
        assertTrue(lines().any { it.contains("Stream check: UNVERIFIED (streamdetails.audio_processing did not attach") }, streamLines().toString())
        assertNull(engine.measureAnyway, "nothing was asked: there is no EQ to lose")
        val ctx = SessionExport.Context("v0.2.2", "host", "fake", null, "fake", stimuli.sweepUrl, stimuli.pinkUrl, stream = r)
        val o = Json.parseToJsonElement(SessionExport.build(ctx, SessionSettings(pid, "Living Room", BuiltInTargets.FLAT), null, null, emptyList(), null, emptyList())).jsonObject
        assertEquals("unverified", o["stream"]!!.jsonObject["verdict"]!!.jsonPrimitive.content)
        assertFalse(o.containsKey("measure_anyway"))
    }

    @Test fun afterTwoUnverifiedChecksTheWaitIsSkippedAndTheNextCaptureStaysQuick() {
        dspOff()
        fake.queueProvider = { queue(apPresent = false, dsp = fake.dsp[pid]) }
        engine.measureSweep(pid, null); engine.measureSweep(pid, null)
        val before = queueReads()
        engine.measureSweep(pid, null)
        assertEquals(3, queueReads() - before, "baseline, the read that confirms playing, one plain read: no 5 s of polling")
        assertEquals(StreamVerdict.UNVERIFIED, engine.streamCheck!!.verdict)
    }

    // ------------------------------------------------------------------ item 3: never silently continue without the speaker's EQ

    @Test fun audioProcessingThatNeverAttachesWithTheSavedDspOnStopsAndAsksInsteadOfMeasuring() {
        // Music Assistant swallows a DSP plan error and plays without DSP (server providers/sendspin/playback.py:1234-1236); audio_processing stays null
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)                         // as the app does before the first capture
        fake.queueProvider = { queue(apPresent = false) }
        val before = clears()
        val e = assertThrows(StreamUnconfirmedException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(
            e.message!!.startsWith("Music Assistant didn't report how it processed the test sound, so I can't confirm Living Room's fit was applied"),
            e.message,
        )
        assertTrue(e.message!!.contains("a raw measurement would then be of Living Room without its own filters (2 enabled filters would be missing)"), e.message)
        assertTrue(e.message!!.endsWith("Nothing was measured."), e.message)
        assertEquals(StreamVerdict.UNVERIFIED, e.result.verdict)
        assertEquals(1, playMedia().size, "one sound, then stopped")
        assertEquals(before + 1, clears(), "the queue is stopped and cleared")
        assertTrue(fake.commandsReceived("player_queues/stop").isNotEmpty())
        assertTrue(queueReads() in 18..21, "it waited about 5 s for the processing to attach first: ${queueReads()} reads")
        assertNull(engine.measureAnyway, "nothing is chosen until the user says so")
    }

    @Test fun stopKeepsAskingAndMeasureAnywayGoesOnWithoutAskingAgainAndIsRecorded() {
        fake.queueProvider = { queue(apPresent = false) }
        val e = assertThrows(StreamUnconfirmedException::class.java) { engine.measureSweep(pid, null) }
        // "Stop": the user measures again later and is asked again
        assertThrows(StreamUnconfirmedException::class.java) { engine.measureSweep(pid, null) }
        assertNull(engine.measureAnyway)
        // "Measure anyway"
        engine.acceptUnverifiedStream(e)
        assertTrue(engine.measureAnyway!!.startsWith("Music Assistant didn't report how it processed the test sound"), engine.measureAnyway)
        assertTrue(lines().any { it.contains("Measure anyway chosen") }, lines().toString())
        val reads = queueReads()
        val cap = engine.measureSweep(pid, null)
        assertNotNull(cap.result)
        assertEquals(3, queueReads() - reads, "no 5 s wait again: baseline, the read that confirms playing, one plain read")
        assertEquals(StreamVerdict.UNVERIFIED, engine.streamCheck!!.verdict)
        assertTrue(lines().any { it.contains("not confirmed, measuring anyway as you chose") }, lines().toString())
        engine.measureSweep(pid, null)                                  // and the next one too
        // the session flag is in the export
        val ctx = SessionExport.Context("v0.2.2", "host", "fake", null, "fake", stimuli.sweepUrl, stimuli.pinkUrl, stream = engine.streamCheck, measureAnyway = engine.measureAnyway)
        val o = Json.parseToJsonElement(SessionExport.build(ctx, SessionSettings(pid, "Living Room", BuiltInTargets.FLAT), null, null, emptyList(), null, emptyList())).jsonObject
        val m = o["measure_anyway"]!!.jsonObject
        assertEquals("true", m["chosen"]!!.jsonPrimitive.content)
        assertTrue(m["not_confirmed"]!!.jsonPrimitive.content.contains("can't confirm Living Room's fit was applied"), m.toString())
    }

    @Test fun aRefineCaptureWhoseDspPlanIsNeverReportedAsksAndCountsOurFilter() {
        dsp.applyCorrection(pid, ours)
        engine.prepare(pid, MeasureKind.REFINE, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        fake.queueProvider = { queue(apPresent = false) }
        val e = assertThrows(StreamUnconfirmedException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(e.message!!.contains("a refine measurement would then be of Living Room without this app's fit (3 enabled filters would be missing)"), e.message)
        // a raw measurement of the same speaker with ours off: the speaker's own filters are what would be missing
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        val e2 = assertThrows(StreamUnconfirmedException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(e2.message!!.contains("without its own filters (2 enabled filters would be missing)"), e2.message)
    }

    @Test fun aRawCaptureWithNothingOnTheSpeakerButOursSwitchedOffIsOnlyUnverified() {
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.EMPTY_DSP)
        dsp.applyCorrection(pid, ours)                                  // the speaker's DSP held nothing of its own
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)                         // ours is switched off: no filter that MA would keep
        fake.queueProvider = { queue(apPresent = false, dsp = fake.dsp[pid]) }
        val cap = engine.measureSweep(pid, null)
        assertNotNull(cap.result)
        assertEquals(StreamVerdict.UNVERIFIED, engine.streamCheck!!.verdict)
        assertNull(engine.measureAnyway)
    }

    @Test fun aQueueThatReportsNoDspPlanAtAllIsTreatedLikeOneThatNeverAttached() {
        fake.queueProvider = { queue(outputs = false, dsp = fake.dsp[pid]) }      // audio_processing is there, its outputs are empty
        assertThrows(StreamUnconfirmedException::class.java) { engine.measureSweep(pid, null) }
    }

    @Test fun aQueueReadThatFailsWithTheSavedDspOnAsksToo() {
        fake.queueProvider = { queue(apPresent = false) }
        fake.fault("player_queues/get", Fault.Pass, times = 2)                       // the baseline read and the read that confirms playing
        fake.fault("player_queues/get", Fault.Error(9, "queue broke"))                // the first poll
        val e = assertThrows(StreamUnconfirmedException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(e.message!!.contains("(could not read the queue: MaCommandException"), e.message)
        assertTrue(e.result.notes.single().startsWith("could not read the queue: MaCommandException"), e.result.notes.toString())
    }

    @Test fun theCheckRunsOnTheFirstStimulusAndAgainOnlyAfterTheDspChanged() {
        engine.measureSweep(pid, null)
        assertEquals(1, streamLines().count { it.contains("Stream check: OK") })
        engine.measureSweep(pid, null)
        assertEquals(1, streamLines().count { it.contains("Stream check: OK") }, "same DSP: not checked again")
        dsp.applyCorrection(pid, ours)                                  // Apply
        engine.measureSweep(pid, null)
        assertEquals(2, streamLines().count { it.contains("Stream check: OK") }, "the first stimulus after a DSP change is checked")
        assertTrue(streamLines().last().contains("DSP enabled with 3 filters"), streamLines().last())
        engine.measureSweep(pid, null)
        assertEquals(2, streamLines().count { it.contains("Stream check: OK") })
        dsp.undo(pid)                                                   // Undo is a DSP change too
        engine.measureSweep(pid, null)
        assertEquals(3, streamLines().count { it.contains("Stream check: OK") })
        assertTrue(streamLines().last().contains("DSP enabled with 2 filters"), streamLines().last())
    }

    @Test fun aDspPlanThatIsNotTheSavedOneStopsTheSessionAndTheQueueIsCleared() {
        fake.queueProvider = { queue(dspJson = """{"state":"enabled","input_gain":0.0,"filters":[],"output_gain":0.0,"preset_id":null}""") }
        val before = clears()
        val e = assertThrows(StreamCheckException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(e.message!!.contains("lacks the parametric_eq filter"), e.message)
        assertTrue(e.message!!.contains("Check Living Room's DSP in Music Assistant") && e.message!!.endsWith("Nothing was measured."), e.message)
        assertEquals(before + 1, clears())
        assertEquals(1, playMedia().size)
        assertEquals(StreamVerdict.STOP, engine.streamCheck!!.verdict)
    }

    @Test fun aRawCaptureIsCheckedAgainstOursBeingOff() {
        dsp.applyCorrection(pid, ours)                                  // ours is on the speaker
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)                         // the app switches it off for the raw measurement
        engine.measureSweep(pid, null)
        assertEquals(StreamVerdict.OK, engine.streamCheck!!.verdict, engine.streamCheck!!.problems.toString())
        assertTrue(streamLines().last().contains("DSP enabled with 2 filters"), "ours is not in the plan: ${streamLines().last()}")
    }

    @Test fun aRawCaptureWhoseStalePlanStillHasOursIsStopped() {
        dsp.applyCorrection(pid, ours)
        val onConfig = fake.dsp.getValue(pid)
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        fake.queueProvider = { queue(dsp = onConfig) }                  // MA keeps applying the plan that has ours in it
        val e = assertThrows(StreamCheckException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(e.message!!.contains("still applying this app's fit on Living Room during a raw measurement"), e.message)
        assertEquals(1, playMedia().size)
    }

    @Test fun measuringRawAfterApplyIsStoppedBecauseOursIsOnAgain() {
        dsp.applyCorrection(pid, ours)
        engine.prepare(pid, MeasureKind.RAW, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        engine.measureSweep(pid, null)                                  // fine: ours is off
        dsp.applyCorrection(pid, ours, "apply")                         // the user pressed Apply, then measures another raw position
        val e = assertThrows(StreamCheckException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(e.message!!.contains("this app's fit is switched on in Living Room's DSP while a raw measurement runs"), e.message)
    }

    @Test fun aRefineCaptureIsCheckedAgainstOursBeingOn() {
        dsp.applyCorrection(pid, ours)
        engine.prepare(pid, MeasureKind.REFINE, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        engine.measureSweep(pid, null)
        assertEquals(StreamVerdict.OK, engine.streamCheck!!.verdict, engine.streamCheck!!.problems.toString())
        assertTrue(streamLines().last().contains("DSP enabled with 3 filters"), streamLines().last())
    }

    @Test fun aRefineCaptureWhoseStalePlanLacksOursIsStopped() {
        dsp.applyCorrection(pid, ours)
        engine.prepare(pid, MeasureKind.REFINE, 0, otherEq = app.roomeq.android.ma.OtherEqMode.KEEP)
        val withoutOurs = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.queueProvider = { queue(dsp = withoutOurs) }
        val e = assertThrows(StreamCheckException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(e.message!!.contains("not applying this app's fit on Living Room during a refine measurement"), e.message)
    }

    @Test fun crossfadeRepeatAndMediaTypeStopTheSessionAtTheFirstStimulus() {
        fake.queueProvider = { queue(crossfade = "smart_crossfade", dsp = fake.dsp[pid]) }
        assertTrue(assertThrows(StreamCheckException::class.java) { engine.measureSweep(pid, null) }.message!!.contains("crossfade is on"))
        fake.queueProvider = { queue(mediaType = "track", dsp = fake.dsp[pid]) }
        val e = assertThrows(StreamCheckException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(e.message!!.startsWith("Music Assistant treated the test sound as track, not a sound effect."), e.message)
        // repeat is refused before the capture starts (nothing is played into a looping queue); the stream check has the same rule too
        fake.queueProvider = { queue(repeat = "all", dsp = fake.dsp[pid]) }
        val before = playMedia().size
        assertEquals("Repeat is on for Living Room in Music Assistant: turn it off and try again", assertThrows(PreflightBlockedException::class.java) { engine.measureSweep(pid, null) }.message)
        assertEquals(before, playMedia().size)
    }

    @Test fun normalizationOnStopsTheSessionAtTheFirstSweepAndStopsAndClearsTheQueue() {
        fake.queueProvider = { queue(mode = "dynamic", apNorm = QueueFixtures.norm("dynamic", "null"), dsp = fake.dsp[pid]) }
        val before = clears()
        val e = assertThrows(StreamCheckException::class.java) { engine.measureSweep(pid, null) }
        assertTrue(e.message!!.contains("Turn off volume normalization for Living Room"), e.message)
        assertTrue(e.message!!.contains("normalization is on"), e.message)
        assertEquals(StreamVerdict.STOP, engine.streamCheck!!.verdict)
        assertEquals(1, playMedia().size, "one sound only, then stopped")
        assertEquals(before + 1, clears())
        assertTrue(fake.commandsReceived("player_queues/stop").isNotEmpty())
        assertTrue(streamLines().any { it.contains("Stream check: STOPPED: volume normalization is on") }, streamLines().toString())
    }

    @Test fun afterAStopTheUserFixesMaAndTheNextAttemptPasses() {
        fake.queueProvider = { queue(mode = "dynamic", dsp = fake.dsp[pid]) }
        assertThrows(StreamCheckException::class.java) { engine.measureSweep(pid, null) }
        fake.queueProvider = { queue(mode = "disabled", dsp = fake.dsp[pid]) }      // normalization switched off in MA
        engine.measureSweep(pid, null)
        assertEquals(StreamVerdict.OK, engine.streamCheck!!.verdict)
    }

    @Test fun aQueueReadThatFailsWithTheSavedDspOffDoesNotStopTheMeasurementButLeavesATraceInTheExport() {
        dspOff()
        fake.queueProvider = { queue(apPresent = false, dsp = fake.dsp[pid]) }
        fake.fault("player_queues/get", Fault.Pass, times = 2)                       // the baseline read and the read that confirms playing
        fake.fault("player_queues/get", Fault.Error(9, "queue broke"))                // the first poll
        engine.measureSweep(pid, null)
        val r = engine.streamCheck!!
        assertEquals(StreamVerdict.UNVERIFIED, r.verdict)
        assertTrue(r.notes.single().startsWith("could not read the queue: MaCommandException"), r.notes.toString())
        assertTrue(lines().any { it.contains("Stream check could not read the queue (MaCommandException") }, lines().toString())
        fake.queueProvider = { queue(mode = "disabled", dsp = fake.dsp[pid]) }
        engine.measureSweep(pid, null)
        assertEquals(StreamVerdict.OK, engine.streamCheck!!.verdict)
    }

    @Test fun movingMicChecksTheStreamToo() {
        val f = StimulusSpec.PINK_FILE
        fake.queueProvider = { queue(mode = "fixed_gain", gain = "-1.5", itemName = f, itemId = "https://ha.example.invalid/local/room-eq/$f?v=f6b6c587f6a4", dsp = fake.dsp[pid]) }
        assertThrows(StreamCheckException::class.java) { engine.measureMovingMic(pid, "MMM", false, 20.0, null) }
        assertEquals(1, playMedia().size)
    }

    @Test fun theExportCarriesTheStreamInfoAndTheLine() {
        engine.measureSweep(pid, null)
        val ctx = SessionExport.Context("v0.2.2", "host", "fake", null, "fake", stimuli.sweepUrl, stimuli.pinkUrl, stream = engine.streamCheck)
        val o = Json.parseToJsonElement(SessionExport.build(ctx, SessionSettings(pid, "Living Room", BuiltInTargets.FLAT), null, null, emptyList(), null, emptyList())).jsonObject
        val s = o["stream"]!!.jsonObject
        assertEquals("ok", s["verdict"]!!.jsonPrimitive.content)
        assertEquals("OK: sound effect, normalization disabled, crossfade disabled, DSP enabled with 2 filters, 48\u00A0kHz", s["line"]!!.jsonPrimitive.content)
        val rep = s["reported"]!!.jsonObject
        assertEquals("disabled", rep["volume_normalization_mode"]!!.jsonPrimitive.content)
        assertEquals("sound_effect", rep["media_type"]!!.jsonPrimitive.content)
        assertEquals("48000", rep["output_format"]!!.jsonObject["sample_rate"]!!.jsonPrimitive.content)
        assertTrue(s["current_item_raw"]!!.jsonObject.containsKey("streamdetails"))
        assertFalse(s["notes"]!!.toString().isEmpty())
    }

    // ------------------------------------------------------------------ a speaker that is not a JSON object we know

    @Test fun anEngineWithoutAQueueProviderStillWorksOnAnUnknownQueue() {
        fake.queueProvider = null                                       // the plain fake: player_queues/get answers null
        val cap = engine.measureSweep(pid, null)
        assertNotNull(cap.result)
        assertEquals(StreamVerdict.UNVERIFIED, engine.streamCheck!!.verdict)
        val o: JsonObject = engine.streamCheck!!.toJson()
        assertEquals("unverified", o["verdict"]!!.jsonPrimitive.content)
    }

    // ------------------------------------------------------------------ item 4: a volume or mute that was not reported before is no reference

    @Test fun aSpeakerThatReportsNoVolumeBeforeIsNotDiscardedWhenAVolumeAppearsLater() {
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", powered = true, state = "idle")           // no volume_level, no volume_muted
        fake.onReceive = { cmd, _ ->
            if (cmd == "player_queues/play_media") {
                fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50, powered = true, muted = false, state = "idle")
                fake.pushEvent("player_updated", pid, FakeMaServer.obj("""{"player_id":"$pid","volume_level":50,"volume_muted":false}"""))
            }
        }
        assertNotNull(engine.measureSweep(pid, null).result)
        assertEquals(1, playMedia().size, "no redo")
        assertTrue(lines().none { it.contains("Discarding this capture") }, lines().toString())
    }

    @Test fun aSpeakerThatReportsNoMuteBeforeIsNotDiscardedWhenAMuteStateAppearsLater() {
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50, powered = true, state = "idle")   // no volume_muted
        fake.onReceive = { cmd, _ ->
            if (cmd == "player_queues/play_media") {
                fake.players[pid] = player()
                fake.pushEvent("player_updated", pid, FakeMaServer.obj("""{"player_id":"$pid","volume_level":50,"volume_muted":false}"""))
            }
        }
        assertNotNull(engine.measureSweep(pid, null).result)
        assertEquals(1, playMedia().size, "no redo")
    }

    // ------------------------------------------------------------------ item 6: the volume of the whole session

    @Test fun everyCaptureIsComparedWithTheVolumeTheUserConfirmed() {
        engine.confirmSession(engine.preflight(pid))
        engine.measureSweep(pid, null)                                  // 50: fine
        fake.players[pid] = player(volume = 40)
        val before = playMedia().size
        val e = assertThrows(SessionVolumeChangedException::class.java) { engine.measureSweep(pid, null) }
        assertEquals("The volume changed from 50\u00A0% to 40\u00A0% since you confirmed it. Set it back to 50\u00A0% and try again, or start a new session.", e.message)
        assertEquals(before, playMedia().size, "nothing was played")
        // the preflight before the next position says the same, and nothing is redone silently
        val again = assertThrows(SessionVolumeChangedException::class.java) { engine.preflight(pid) }
        assertEquals(e.message, again.message)
        // set back: the retry goes on
        fake.players[pid] = player(volume = 50)
        engine.preflight(pid)
        assertNotNull(engine.measureSweep(pid, null).result)
    }

    @Test fun theConfirmedVolumeCoversMovingMicCapturesToo() {
        fake.queueProvider = { pinkQueue()() }
        engine.confirmSession(engine.preflight(pid))
        fake.players[pid] = player(volume = 20)
        val e = assertThrows(SessionVolumeChangedException::class.java) { engine.measureMovingMic(pid, "MMM", false, 10.0, null) }
        assertTrue(e.message!!.startsWith("The volume changed from 50\u00A0% to 20\u00A0% since you confirmed it"), e.message)
        assertTrue(playMedia().isEmpty())
    }

    @Test fun aVolumeThatChangedDuringACaptureAndStayedChangedIsNotRedoneSilently() {
        engine.confirmSession(engine.preflight(pid))
        val n = AtomicInteger()
        fake.onReceive = { cmd, _ -> if (cmd == "player_queues/play_media" && n.incrementAndGet() == 1) fake.players[pid] = player(volume = 30) }
        val e = assertThrows(SessionVolumeChangedException::class.java) { engine.measureSweep(pid, null) }
        assertEquals("The volume changed from 50\u00A0% to 30\u00A0% since you confirmed it. Set it back to 50\u00A0% and try again, or start a new session.", e.message)
        assertEquals(1, playMedia().size, "no second try at the new volume")
        assertTrue(lines().any { it.contains("Discarding this capture: the volume of Living Room changed from 50\u00A0% to 30\u00A0%") }, lines().toString())
        assertTrue(fake.commandsReceived("player_queues/stop").isNotEmpty(), "the discarded capture's queue was stopped")
    }

    @Test fun aVolumeBlipThatIsBackBeforeTheRedoIsStillRedoneOnce() {
        engine.confirmSession(engine.preflight(pid))
        val n = AtomicInteger()
        fake.onReceive = { cmd, _ ->
            if (cmd == "player_queues/play_media" && n.incrementAndGet() == 1) fake.players[pid] = player(volume = 30)
            if (cmd == "player_queues/stop" && n.get() == 1) fake.players[pid] = player(volume = 50)       // put back before the redo
        }
        assertNotNull(engine.measureSweep(pid, null).result)
        assertEquals(2, playMedia().size)
        assertTrue(lines().any { it.contains("Discarding this capture: the volume of Living Room changed from 50\u00A0% to 30\u00A0%") }, lines().toString())
    }

    @Test fun aSpeakerThatReportedNoVolumeAtTheConfirmationHasNoBaseline() {
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", powered = true, muted = false, state = "idle")
        val pf = engine.preflight(pid)
        assertEquals("?", pf.volumeText)
        engine.confirmSession(pf)
        fake.players[pid] = player(volume = 30)
        assertNotNull(engine.measureSweep(pid, null).result)
    }

    @Test fun theSessionVolumeAndAMuteAreStillStoppedByTheirOwnMessages() {
        engine.confirmSession(engine.preflight(pid))
        fake.players[pid] = player(muted = true)
        assertEquals("Living Room is muted in Music Assistant. Unmute it, then check again.", assertThrows(PreflightBlockedException::class.java) { engine.preflight(pid) }.message)
        assertEquals("Living Room is muted in Music Assistant. Unmute it, then check again.", assertThrows(PreflightBlockedException::class.java) { engine.measureSweep(pid, null) }.message)
        assertTrue(lines().any { it.contains("Volume for this session: 50\u00A0%") }, lines().toString())
    }
}
