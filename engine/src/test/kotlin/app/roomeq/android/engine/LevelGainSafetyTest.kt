package app.roomeq.android.engine

import app.roomeq.android.ma.FakeMaServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Random

/** v0.4: the level-match gain is never left on; the re-match trigger and its status. */
class LevelGainSafetyTest {
    private val fix = LevelMatchFixture()
    private val kv = InMemoryKeyValue()
    private val log = EventLog()

    @BeforeEach fun up() { fix.up() }
    @AfterEach fun down() { fix.down() }

    private fun safety() = LevelGainSafety(fix.dsp, log)

    @Test fun `a crash left the gain on - it is switched off, logged and reported once`() {
        // a comparison of an earlier run of the app: gain on, a marker from another process
        fix.dsp.switchComparison(fix.pid, fix.entry("Harman").preset, gainOn = true)
        kv.put(ComparisonMarker.key(fix.pid), "some-dead-process|${fix.pid}|1234")
        assertTrue(fix.liveGainOn())
        fix.fake.resetCounters()
        val r = safety().check(fix.pid, kv)
        assertTrue(r.switchedOff); assertEquals("Level match gain was left on after an interrupted comparison; switched it off", r.message)
        assertFalse(fix.liveGainOn())
        assertEquals(1, fix.fake.dspSaveCount(fix.pid), "one save, only the gain")
        assertTrue(log.lines.any { it.contains("left on") && it.contains("switched it off") }, log.lines.toString())
        assertNull(kv.get(ComparisonMarker.key(fix.pid)), "the stale marker is cleared")
        // the rest of the chain is as the interrupted comparison left it (only the gain filter changed)
        assertEquals(listOf("parametric_eq", "gain", "safety_limiter"), fix.fake.dsp.getValue(fix.pid).filterTypes())
        // a second check finds nothing and writes nothing
        fix.fake.resetCounters()
        val again = safety().check(fix.pid, kv)
        assertFalse(again.switchedOff); assertNull(again.message); assertEquals(0, fix.fake.dspSaveCount(fix.pid))
    }

    @Test fun `a crash without any marker (cleared preferences) is handled the same way`() {
        fix.dsp.switchComparison(fix.pid, fix.entry("Uncorrected").preset, gainOn = true)
        val r = safety().check(fix.pid, kv)
        assertTrue(r.switchedOff); assertFalse(fix.liveGainOn())
    }

    @Test fun `a comparison that really runs in this process is left alone`() {
        val c = ComparisonController(fix.dsp, ComparisonMarker(kv), pause = {}, random = Random(1))
        c.start(fix.pid, fix.entry("Uncorrected"), fix.entry("Harman"), ComparisonMode.BLIND_ABX)
        assertTrue(fix.liveGainOn())
        fix.fake.resetCounters()
        val r = safety().check(fix.pid, kv)
        assertFalse(r.switchedOff); assertNull(r.message)
        assertTrue(fix.liveGainOn(), "gain stays on while the comparison runs")
        assertEquals(0, fix.fake.dspSaveCount(fix.pid)); assertTrue(fix.fake.received.none { it["command"].toString().contains("dsp/get") }, "not even read")
        assertNotNull(kv.get(ComparisonMarker.key(fix.pid)))
        c.stop()
        assertFalse(fix.liveGainOn())
    }

    @Test fun `nothing on - nothing is written`() {
        fix.fake.resetCounters()
        val r = safety().check(fix.pid, kv)
        assertFalse(r.switchedOff); assertNull(r.message); assertFalse(r.failed)
        assertEquals(0, fix.fake.dspSaveCount(fix.pid))
        assertTrue(log.lines.isEmpty())
    }

    @Test fun `a gain that is present but off is left as it is`() {
        fix.dsp.switchComparison(fix.pid, fix.entry("Harman").preset, gainOn = false)
        fix.fake.resetCounters()
        assertFalse(safety().check(fix.pid, kv).switchedOff)
        assertEquals(0, fix.fake.dspSaveCount(fix.pid))
    }

    @Test fun `a failing check is reported, logged and does not throw`() {
        fix.dsp.switchComparison(fix.pid, fix.entry("Harman").preset, gainOn = true)
        fix.fake.fault("config/players/dsp/save", FakeMaServer.Fault.Error(5, "refused"), times = 5)
        val r = safety().check(fix.pid, kv)
        assertTrue(r.failed); assertFalse(r.switchedOff)
        assertTrue(log.lastError != null)
        assertTrue(fix.liveGainOn(), "still on: the next connect tries again")
    }

    // ---------------------------------------------------------------- re-match trigger

    private fun snap() = SetSnapshot.of(fix.set())

    private fun addPreset(curve: String, preamp: Double) {
        fix.fake.presets["add$curve"] = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"name":"${fix.speaker} - req - $curve","preset_id":"add$curve","config":${fix.presetConfig(preamp)}}""") as kotlinx.serialization.json.JsonObject
    }

    @Test fun `applying a new curve needs a re-match`() {
        val w = PresetSetWatcher(kv)
        val before = snap(); w.recordMatch(fix.pid, before, 1_000)
        assertTrue(w.status(fix.pid, before) is MatchStatus.Matched)
        addPreset("Flat", -1.0)
        val after = snap()
        assertTrue(w.needsRematch(before, after))
        val st = w.status(fix.pid, after)
        assertTrue(st is MatchStatus.NeedsRematch); assertEquals("Needs a level match", w.statusText(st))
        assertTrue((st as MatchStatus.NeedsRematch).reason.contains("Flat"))
        val started = ArrayList<String>()
        assertTrue(w.onSetChanged(fix.pid, before, after) { started += it }); assertEquals(listOf(fix.pid), started)
    }

    @Test fun `deleting a preset needs a re-match`() {
        val w = PresetSetWatcher(kv)
        val before = snap(); w.recordMatch(fix.pid, before, 1_000)
        fix.dsp.deleteSetPreset(fix.entry("Warm").preset)
        val after = snap()
        assertEquals(2, after.size)
        assertTrue(w.needsRematch(before, after))
        assertTrue(w.status(fix.pid, after) is MatchStatus.NeedsRematch)
    }

    @Test fun `changing the content of a preset needs a re-match, changing only its gain does not`() {
        val w = PresetSetWatcher(kv)
        val before = snap(); w.recordMatch(fix.pid, before, 1_000)
        fix.dsp.saveMatchedGain(fix.entry("Warm").preset, -3.0)
        assertFalse(w.needsRematch(before, snap())); assertTrue(w.status(fix.pid, snap()) is MatchStatus.Matched)
        // a new correction EQ in a preset
        val id = fix.entry("Warm").presetId
        fix.fake.presets[id] = kotlinx.serialization.json.Json.parseToJsonElement("""{"name":"${fix.speaker} - req - Warm","preset_id":"$id","config":${fix.presetConfig(2.0)}}""") as kotlinx.serialization.json.JsonObject
        assertTrue(w.needsRematch(before, snap())); assertTrue(w.status(fix.pid, snap()) is MatchStatus.NeedsRematch)
    }

    @Test fun `unchanged means matched, with the time of the match`() {
        val zone = java.util.TimeZone.getTimeZone("UTC")
        val w = PresetSetWatcher(kv, zone)
        val s = snap()
        assertTrue(w.status(fix.pid, s) is MatchStatus.NeedsRematch, "never matched")
        w.recordMatch(fix.pid, s, 15 * 3_600_000L + 41 * 60_000L)
        val st = w.status(fix.pid, snap())
        assertTrue(st is MatchStatus.Matched); assertEquals(15 * 3_600_000L + 41 * 60_000L, (st as MatchStatus.Matched).atMs)
        assertEquals("Matched at 3:41\u00A0PM", w.statusText(st))
        assertFalse(w.needsRematch(s, snap()))
        var called = false
        assertFalse(w.onSetChanged(fix.pid, s, snap()) { called = true }); assertFalse(called)
        // the match survives a new watcher over the same store (the app restarted)
        assertTrue(PresetSetWatcher(kv, zone).status(fix.pid, snap()) is MatchStatus.Matched)
    }

    @Test fun `a set of one preset needs no match`() {
        val w = PresetSetWatcher(kv)
        val before = snap()
        fix.fake.presets.keys.drop(1).forEach { fix.fake.presets.remove(it) }
        assertEquals(1, snap().size)
        assertFalse(w.needsRematch(before, snap())); assertEquals(MatchStatus.NotNeeded, w.status(fix.pid, snap()))
    }
}
