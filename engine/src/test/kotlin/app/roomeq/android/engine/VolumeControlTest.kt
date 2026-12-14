package app.roomeq.android.engine

import app.roomeq.android.engine.QueueFixtures.PID
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.MaGroupedPlayerException
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** v0.2.8: the volume control: the rules (pure) and the engine's write, read-back and session-volume update against the fake server. */
class VolumeControlTest {
    private val pid = PID
    private val stimuli = StimulusSet.of("https://ha.example.invalid/local/room-eq/", StimulusSpec.pinkPeriod(48_000), "c370a5a9cf2c4e57", "f6b6c587f6a4366d")
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private lateinit var engine: MeasurementEngine
    private var log = EventLog()

    @BeforeEach fun up() {
        log = EventLog()
        fake = FakeMaServer()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 32, powered = true)
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        fake.queueProvider = { QueueFixtures.queue(dsp = fake.dsp[pid]) }
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000, onEvent = { log.add(it) })
        val room = FakeRoom(fake, pid, stimuli)
        val dsp = DspService(conn, DspEditor(InMemoryFingerprintStore()), InMemorySnapshotStore(), onEvent = { log.add(it) })
        engine = MeasurementEngine(conn, dsp, DspEditor(InMemoryFingerprintStore()), room, stimuli, room, { RoomPlayer(MaStimulusPlayer(conn, it), room) }, { log.add(it) })
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun sets() = fake.commandsReceived("players/cmd/volume_set")

    // ---- the rules
    @Test fun lockedWhileBusyAndAfterTheFirstSpot() {
        assertNull(VolumeRules.fixedNote(0, false))
        assertTrue(VolumeRules.fixedNote(0, true)!!.contains("being measured"))
        assertTrue(VolumeRules.fixedNote(1, false)!!.contains("1 spot "))
        assertTrue(VolumeRules.fixedNote(3, false)!!.contains("3 spots"))
        assertNotNull(VolumeRules.fixedNote(2, true))
    }

    @Test fun stepIsOneAndStaysInRange() {
        assertEquals(33, VolumeRules.stepped(32.0, +1)); assertEquals(31, VolumeRules.stepped(32.0, -1))
        assertEquals(100, VolumeRules.stepped(100.0, +1)); assertEquals(0, VolumeRules.stepped(0.0, -1))
        assertEquals(33, VolumeRules.stepped(32.4, +1), "rounds the read value first")
        assertEquals(33, VolumeRules.stepped(32.0, 5), "never more than one step")
        assertNull(VolumeRules.stepped(null, 1))
    }

    @Test fun parseTakesWholeNumbersInRangeOnly() {
        assertEquals(40, VolumeRules.parse(" 40 ")); assertEquals(40, VolumeRules.parse("40 %")); assertEquals(0, VolumeRules.parse("0")); assertEquals(100, VolumeRules.parse("100"))
        for (bad in listOf("", "abc", "-1", "101", "4.5", "1e2")) assertNull(VolumeRules.parse(bad), bad)
    }

    @Test fun bigJumpAsksAndASmallOneDoesNot() {
        assertNull(VolumeRules.question("Living Room", 32.0, 33, null))
        assertNull(VolumeRules.question("Living Room", 32.0, 42, null), "exactly 10 is not more than 10")
        val unknown = VolumeRules.question("Living Room", null, 90, null)
        assertNotNull(unknown, "an unknown current volume asks: nothing says the typed value is a small change")
        assertEquals("Set Living Room to 90\u00A0%?", unknown!!.first)
        assertTrue(unknown.second.contains("not known"), unknown.second)
        assertNull(VolumeRules.stepped(null, 1), "a -/+ tap with no known volume does nothing, so it never writes")
        val q = VolumeRules.question("Living Room", 32.0, 93, null)!!
        assertEquals("Set Living Room to 93\u00A0%?", q.first)
        assertTrue(q.second.contains("jump of 61"), q.second)
        assertNotNull(VolumeRules.question("Living Room", 32.0, 21, null))
    }

    @Test fun afterTheTestSoundsAreConfirmedASmallStepStillDoesNotAsk() {
        for (target in listOf(31, 33, 42, 22)) assertNull(VolumeRules.question("Living Room", 32.0, target, 32.0), "step to $target")
    }

    @Test fun aBigJumpAfterConfirmationSaysEverySpotUsesTheNewVolume() {
        val q = VolumeRules.question("Living Room", 32.0, 60, 32.0)!!
        assertEquals("Set Living Room to 60\u00A0%?", q.first)
        assertTrue(q.second.contains("jump of 28") && q.second.contains("Every spot of this session will be measured at 60\u00A0%"), q.second)
        assertTrue(q.second.split(" ").size <= 30, "short: ${q.second}")
        assertFalse(VolumeRules.question("Living Room", 32.0, 60, null)!!.second.contains("Every spot"), "nothing confirmed yet, nothing to add")
    }

    @Test fun sixDbDownIsHalfThePercentAndNeverZeroOrUp() {
        assertEquals(20, VolumeRules.sixDbDown(40.0)); assertEquals(18, VolumeRules.sixDbDown(35.4)); assertEquals(1, VolumeRules.sixDbDown(2.0))
        assertNull(VolumeRules.sixDbDown(1.0), "cannot go lower than 1"); assertNull(VolumeRules.sixDbDown(0.0)); assertNull(VolumeRules.sixDbDown(null))
    }

    @Test fun aDroppedSpotIsComparedOnTheSideThatFired() {
        val left = DroppedSpot(-20.0, Side.L); val right = DroppedSpot(-26.0, Side.R); val combined = DroppedSpot(-20.0, null)
        assertEquals(-6.0, left.changeDb(-26.0, -40.0), 1e-9, "left fired: the new left is compared")
        assertEquals(-5.0, right.changeDb(-30.0, -31.0), 1e-9, "right fired: the new right is compared, not the left")
        assertEquals(-6.0, combined.changeDb(-26.0, null), 1e-9)
        assertEquals(-4.0, right.changeDb(-30.0, null), 1e-9, "no right side measured: falls back to the only level there is")
    }

    // ---- turn down 6 dB
    private fun playsOrStops() = fake.received.filter { it["command"]!!.jsonPrimitive.content in setOf("player_queues/play_media", "players/cmd/play", "players/cmd/stop") }

    @Test fun turnDownGoesToHalfOfTheLiveVolumeAndPlaysNothing() {
        val c = engine.turnDownSixDb(pid)
        assertTrue(c.applied); assertEquals(16, c.requested); assertEquals(32.0, c.before)
        assertEquals(1, sets().size)
        assertTrue(playsOrStops().isEmpty(), "nothing plays")
    }

    @Test fun turnDownUsesTheVolumeNowNotTheOneAScreenShowedEarlier() {
        // the dialog was opened at 40 % (it would offer 20 %); the speaker is turned down to 10 % before the tap
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 10, powered = true)
        val c = engine.turnDownSixDb(pid)
        assertEquals(5, c.requested, "half of the live 10 %, never the 20 % the dialog showed")
        assertEquals(1, sets().size, "one write")
        assertEquals("5", sets()[0]["args"]!!.jsonObject["volume_level"]!!.jsonPrimitive.content)
        assertTrue(playsOrStops().isEmpty())
    }

    @Test fun turnDownRefusesWhenItCannotGoLowerAndWritesNothing() {
        for (v in listOf(1, 0)) {
            fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = v, powered = true)
            val e = assertThrows(VolumeNotLowerException::class.java) { engine.turnDownSixDb(pid) }
            assertTrue(e.message!!.contains("Nothing was changed"), e.message)
        }
        assertEquals(0, sets().size, "no write")
        assertTrue(playsOrStops().isEmpty(), "nothing plays")
    }

    @Test fun turnDownNeverEndsAboveTheVolumeTheSessionWasConfirmedAt() {
        engine.confirmSession(engine.preflight(pid))   // confirmed at 32 %
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 80, powered = true)   // raised by someone meanwhile
        val e = assertThrows(VolumeNotLowerException::class.java) { engine.turnDownSixDb(pid) }
        assertTrue(e.message!!.contains("you confirmed") && e.message!!.contains("Nothing was changed"), e.message)
        assertEquals(0, sets().size, "no write: half of 80 is 40, still above the confirmed 32")
        assertTrue(playsOrStops().isEmpty(), "nothing plays")
        assertEquals(32.0, engine.confirmedVolume, "the session volume is not moved")
    }

    @Test fun turnDownBelowTheConfirmedVolumeStillWorks() {
        engine.confirmSession(engine.preflight(pid))   // confirmed at 32 %
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 10, powered = true)   // turned down meanwhile
        assertEquals(5, engine.turnDownSixDb(pid).requested)
        assertEquals(5.0, engine.confirmedVolume)
    }

    @Test fun turnDownKeepsTheSessionVolumeInStep() {
        engine.confirmSession(engine.preflight(pid))
        engine.turnDownSixDb(pid)
        assertEquals(16.0, engine.confirmedVolume)
        assertDoesNotThrow { engine.preflight(pid) }
    }

    // ---- the write
    @Test fun writesOnceReadsBackAndLogsWithoutPlaying() {
        val c = engine.setVolume(pid, 35)
        assertTrue(c.applied); assertEquals(35.0, c.readBack); assertEquals(32.0, c.before)
        val s = sets(); assertEquals(1, s.size, "one call")
        assertEquals(pid, s[0]["args"]!!.jsonObject["player_id"]!!.jsonPrimitive.content)
        assertEquals("35", s[0]["args"]!!.jsonObject["volume_level"]!!.jsonPrimitive.content)
        assertEquals(33.0, engine.setVolume(pid, 33).readBack)
        assertTrue(fake.received.none { it["command"]!!.jsonPrimitive.content in setOf("player_queues/play_media", "players/cmd/play", "players/cmd/stop") }, "nothing plays")
        assertTrue(log.lines.any { it.contains("Volume of Living Room set from the app: asked 33") && it.contains("now reports 33") }, log.lines.toString())
    }

    @Test fun beforeTheSessionIsConfirmedTheSessionVolumeIsNotTouched() {
        engine.setVolume(pid, 40)
        assertNull(engine.confirmedVolume)
        assertTrue(log.lines.none { it.contains("the session's volume is now") })
    }

    @Test fun afterConfirmingTheChangeBecomesTheSessionVolumeSoNothingTripsLater() {
        engine.confirmSession(engine.preflight(pid))
        assertEquals(32.0, engine.confirmedVolume)
        engine.setVolume(pid, 45)
        assertEquals(45.0, engine.confirmedVolume)
        assertDoesNotThrow { engine.preflight(pid) }
        assertTrue(log.lines.any { it.contains("the session's volume is now 45\u00A0%") }, log.lines.toString())
        // a change made in Music Assistant itself is still caught
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50, powered = true)
        assertThrows(SessionVolumeChangedException::class.java) { engine.preflight(pid) }
    }

    @Test fun aSpeakerThatIgnoresTheCommandIsAnErrorWithTheRealValue() {
        fake.volumeSetBehavior = { _, _ -> null }   // the device keeps its volume
        val e = assertThrows(VolumeNotAppliedException::class.java) { engine.setVolume(pid, 40, waitMs = 300, pollMs = 50) }
        assertTrue(e.message!!.contains("did not take 40\u00A0%") && e.message!!.contains("reports 32\u00A0%"), e.message)
        assertEquals(1, sets().size, "no second write")
        assertTrue(log.lines.any { it.contains("NOT what was asked") })
    }

    @Test fun aServerThatClampsOrRoundsIsReportedAsNotApplied() {
        fake.volumeSetBehavior = { _, asked -> asked - 1 }
        assertThrows(VolumeNotAppliedException::class.java) { engine.setVolume(pid, 40, waitMs = 300, pollMs = 50) }
    }

    @Test fun anUnavailableOrGroupedSpeakerIsRefusedBeforeAnyWrite() {
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 32, available = false)
        assertThrows(PreflightBlockedException::class.java) { engine.setVolume(pid, 40) }
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 32, syncedTo = "other")
        assertThrows(MaGroupedPlayerException::class.java) { engine.setVolume(pid, 40) }
        assertEquals(0, sets().size)
    }

    @Test fun aLostAnswerIsNotRetried() {
        fake.fault("players/cmd/volume_set", FakeMaServer.Fault.ApplyThenSilent)
        assertThrows(Exception::class.java) { engine.setVolume(pid, 40) }
        assertEquals(1, sets().size, "one call, no automatic repeat")
    }
}
