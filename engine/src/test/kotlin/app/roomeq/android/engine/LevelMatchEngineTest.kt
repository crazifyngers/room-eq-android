package app.roomeq.android.engine

import app.roomeq.android.ma.FakeMaServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** v0.4: the level-match flow against a fake Music Assistant and a simulated room (no sound, no real speaker). */
class LevelMatchEngineTest {
    private val fix = LevelMatchFixture()
    private lateinit var room: LevelRoom
    private val kv = InMemoryKeyValue()
    private val log = ArrayList<String>()
    private var volumeReader: VolumeReader = VolumeReader { VolumeReading(50.0, false) }

    @BeforeEach fun up() { fix.up(); room = LevelRoom(fix) }
    @AfterEach fun down() = fix.down()

    private fun flow(noise: LevelNoiseSource = LevelNoiseSource { "https://192.0.2.7:1/s/t/${it.fileName()}?v=abc" }) =
        LevelMatchFlow(fix.dsp, room, room, noise, room, VolumeReader { volumeReader.read() }, ComparisonMarker(kv), progress = { log += it })

    private fun req(volume: Double = 50.0) = LevelMatchRequest(fix.pid, fix.speaker, volume, rate = 48_000, loHz = 40.0, hiHz = 16_000.0, mic = LevelRoom.USB_MIC)

    private fun row(r: LevelMatchResult, curve: String) = r.rows.first { it.curve == curve }

    @Test fun `quietest preset is the reference and the others are cut to it`() {
        val r = flow().run(req())
        assertEquals("Harman", r.referenceName)
        assertEquals(0.0, row(r, "Harman").gainDb)
        assertEquals(-2.5, row(r, "Uncorrected").gainDb, 0.2)   // Uncorrected is 2.5 dB louder than Harman
        assertEquals(-3.7, row(r, "Warm").gainDb, 0.2)          // Warm is 3.7 dB louder
        assertTrue(r.rows.all { it.gainDb <= 0.0 })
        assertTrue(r.matched); assertEquals(0, r.adjustmentPasses); assertEquals(1, r.verificationPasses)
        assertTrue(r.finalSpreadDb <= 0.2, "spread ${r.finalSpreadDb}")
        assertEquals(50.0, r.volume)
        // the levels at 0 dB differ by the known amounts
        assertEquals(2.5, row(r, "Uncorrected").levelAt0Db - row(r, "Harman").levelAt0Db, 0.2)
        assertEquals(3.7, row(r, "Warm").levelAt0Db - row(r, "Harman").levelAt0Db, 0.2)
        // the summary text of core, in the order of the set, with the reference marked
        assertTrue(r.summary.endsWith("(reference)") || r.summary.contains("(reference)"), r.summary)
        assertTrue(r.summary.startsWith("Uncorrected -2.") || r.summary.startsWith("Uncorrected -3."), r.summary)
        assertTrue(r.summary.contains("Harman 0.0\u00A0dB (reference)"), r.summary)
        assertTrue(r.dialogText().contains("Save these gains"))
        assertEquals("roomeq-pinkband-v1", r.noiseFile!!.substring(0, 18))
    }

    @Test fun `every preset is measured twice at 0 dB, then once with its gain on`() {
        val r = flow().run(req())
        // 3 presets x 2 at 0 dB + 3 verification measurements
        assertEquals(9, room.plays)
        // the first six plays had no gain on: the shift is the preamp of the preset only
        val s = room.shifts
        assertEquals(s[0], s[1], 1e-9); assertEquals(s[2], s[3], 1e-9); assertEquals(s[4], s[5], 1e-9)
        assertEquals(listOf(0.0, -2.5, 1.2), s.take(6).filterIndexed { i, _ -> i % 2 == 0 })
        // stopped and cleared after every play
        assertTrue(room.stops >= 9)
        assertTrue(r.rows.all { it.passes == 1 })
        // the mic and the noise were played at the same URL every time
        assertEquals(1, room.urls.toSet().size)
    }

    @Test fun `repeatability is reported and a difference above 0,1 dB is flagged`() {
        room.drift = { n -> if (n <= 6 && n % 2 == 0) 0.4 else 0.0 }
        val r = flow().run(req())
        assertTrue(r.rows.all { it.repeatabilityDb in 0.25..0.55 }, r.rows.joinToString { it.repeatabilityDb.toString() })
        assertTrue(r.rows.all { it.repeatabilityFlagged }); assertEquals(3, r.flagged.size)
        assertTrue(r.dialogText().contains("two measurements differed"))
        // and without drift nothing is flagged
        val ok = LevelMatchFixture().also { it.up() }
        try { val room2 = LevelRoom(ok, seed = 9)
            val r2 = LevelMatchFlow(ok.dsp, room2, room2, { "u" }, room2, { VolumeReading(50.0, false) }).run(req())
            assertTrue(r2.rows.all { it.repeatabilityDb < 0.15 }, r2.rows.joinToString { it.repeatabilityDb.toString() })
        } finally { ok.down() }
    }

    @Test fun `a gain that does less than it says is adjusted once and then verified`() {
        room.gainEffect = 0.8
        val r = flow().run(req())
        assertTrue(r.matched, "spread ${r.finalSpreadDb}"); assertEquals(1, r.adjustmentPasses); assertEquals(2, r.verificationPasses)
        assertTrue(r.rows.all { it.passes == 2 })
        assertEquals(-3.0, row(r, "Uncorrected").gainDb, 0.25)
        assertEquals(-4.4, row(r, "Warm").gainDb, 0.3)
        assertEquals(0.0, row(r, "Harman").gainDb)
    }

    @Test fun `gives up after two adjustments and says so`() {
        room.gainEffect = 0.0   // the gain does nothing at all
        val r = flow().run(req())
        assertFalse(r.matched); assertEquals(2, r.adjustmentPasses); assertEquals(3, r.verificationPasses)
        assertTrue(r.dialogText().contains("could not be brought within"))
        assertTrue(r.rows.all { it.gainDb <= 0.0 })
    }

    @Test fun `the run saves nothing, and the speaker is back as it was`() {
        val presetsBefore = fix.fake.presets.toMap()
        val r = flow().run(req())
        assertEquals(presetsBefore, fix.fake.presets.toMap())
        assertTrue(fix.liveEquals(fix.before), "live DSP: ${fix.fake.dsp[fix.pid]}")
        assertFalse(fix.liveGainOn())
        assertTrue(room.stops >= room.plays)
        assertNull(kv.get(ComparisonMarker.key(fix.pid)), "marker cleared")
        assertEquals(3, r.rows.size)
    }

    @Test fun `save writes the gains into the presets and they stay switched off`() {
        val watcher = PresetSetWatcher(kv)
        val f = flow()
        val r = f.run(req())
        val saved = f.save(r, watcher)
        assertEquals(3, saved.presetNames.size)
        for (curve in listOf("Uncorrected", "Harman", "Warm")) {
            assertFalse(fix.storedGainOn(curve), "$curve gain must be saved switched off")
            assertEquals(row(r, curve).gainDb, fix.storedGainDb(curve), 1e-9)
            assertTrue(fix.storedGainDb(curve) <= 0.0)
        }
        assertEquals(0.0, fix.storedGainDb("Harman"))
        // the set now reads as matched (saving gains is not a change of the presets)
        assertTrue(watcher.status(fix.pid, SetSnapshot.of(fix.set())) is MatchStatus.Matched)
        // the live DSP is still the one from before
        assertTrue(fix.liveEquals(fix.before))
    }

    @Test fun `save refuses a set that changed since it was measured`() {
        val f = flow()
        val r = f.run(req())
        // a curve is added to the set meanwhile
        fix.fake.presets["newxxxxx"] = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"name":"${fix.speaker} - req - Flat","preset_id":"newxxxxx","config":${fix.presetConfig(-1.0)}}""").let { it as kotlinx.serialization.json.JsonObject }
        val ex = assertThrows(LevelMatchStaleException::class.java) { f.save(r) }
        assertTrue(ex.message!!.contains("run the level match again"))
        assertFalse(fix.storedGainOn("Warm")); assertEquals(0.0, fix.storedGainDb("Warm"))
    }

    @Test fun `a moved volume aborts with plain words, restores the speaker and saves nothing`() {
        room.onPlay = { n -> if (n == 3) fix.fake.players[fix.pid] = FakeMaServer.player(fix.pid, fix.speaker, volume = 62) }
        volumeReader = VolumeReader.of(fix.conn, fix.pid)
        val presetsBefore = fix.fake.presets.toMap()
        val ex = assertThrows(LevelMatchVolumeMovedException::class.java) { flow().run(req()) }
        assertTrue(ex.message!!.contains("changed from") && ex.message!!.contains("50") && ex.message!!.contains("62"), ex.message)
        assertTrue(ex.message!!.contains("Nothing was saved"))
        assertEquals(presetsBefore, fix.fake.presets.toMap())
        assertTrue(fix.liveEquals(fix.before)); assertFalse(fix.liveGainOn())
        assertTrue(room.stops >= room.plays); assertNull(kv.get(ComparisonMarker.key(fix.pid)))
        assertEquals(3, room.plays, "no play after the volume moved")
    }

    @Test fun `a muted speaker aborts before any sound`() {
        volumeReader = VolumeReader { VolumeReading(50.0, true) }
        val ex = assertThrows(LevelMatchVolumeMovedException::class.java) { flow().run(req()) }
        assertTrue(ex.message!!.contains("muted"))
        assertEquals(0, room.plays); assertTrue(fix.liveEquals(fix.before))
    }

    @Test fun `an error in the middle restores the speaker and clears the queue`() {
        room.onPlay = { n -> if (n == 4) throw IllegalStateException("simulated failure") }
        assertThrows(IllegalStateException::class.java) { flow().run(req()) }
        assertTrue(fix.liveEquals(fix.before)); assertFalse(fix.liveGainOn())
        assertTrue(room.stops >= room.plays)
        assertNull(kv.get(ComparisonMarker.key(fix.pid)))
    }

    @Test fun `cancel ends the run, restores the speaker and saves nothing`() {
        val f = flow()
        room.onPlay = { n -> if (n == 2) f.cancel() }
        assertThrows(LevelMatchCancelled::class.java) { f.run(req()) }
        assertTrue(fix.liveEquals(fix.before)); assertTrue(room.stops >= room.plays)
        assertEquals(0.0, fix.storedGainDb("Uncorrected"))
    }

    @Test fun `marker is written before the first switch and the gain is on only while verifying`() {
        var markerAtFirstSwitch: String? = null
        val f = flow()
        room.onPlay = { n -> if (n == 1) markerAtFirstSwitch = kv.get(ComparisonMarker.key(fix.pid)) }
        f.run(req())
        assertNotNull(markerAtFirstSwitch)
        // the first six plays are at 0 dB: gain off; shifts of the last three include the gain
        assertEquals(setOf(0.0, -2.5, 1.2), room.shifts.take(6).toSet())
        assertTrue(room.shifts.drop(6).all { kotlin.math.abs(it - -2.5) < 0.2 }, room.shifts.toString())
    }

    @Test fun `a set of one preset has nothing to match`() {
        fix.fake.presets.keys.drop(1).forEach { fix.fake.presets.remove(it) }
        assertThrows(IllegalArgumentException::class.java) { flow().run(req()) }
        assertEquals(0, room.plays)
    }

    @Test fun `a measurement that lost samples is measured once more, the line says it in plain words`() {
        room.readErrorsAt = { n -> if (n == 1) 1 else 0 }
        val r = flow().run(req())
        assertTrue(r.matched)
        assertEquals(10, room.plays, "the first measurement was played twice")
        assertTrue(log.any { it.startsWith("Level match: ") && it.endsWith(": the microphone lost some samples; measuring it once more") }, log.toString())
        // the sample counts are not on that line (they are in the error, for the log and the export, when it fails)
        assertTrue(log.none { "read error" in it || "samples got" in it || "capture gap" in it }, log.filter { "read error" in it || "capture gap" in it }.toString())
    }

    @Test fun `a measurement that lost samples twice in a row ends the level match with the numbers of the second try`() {
        room.readErrorsAt = { n -> if (n <= 2) 1 else 0 }
        val e = assertThrows(CaptureGapException::class.java) { flow().run(req()) }
        assertEquals(2, room.plays)
        assertTrue(e.message!!.contains("two tries in a row"), e.message)
        val f = e.facts
        assertNotNull(f, "the facts of the second try were dropped")
        assertEquals(1, f!!.readErrors); assertEquals(0L, f.lostSamples)
    }
}
