package app.roomeq.android.engine

import app.roomeq.android.core.loudness.Abx
import app.roomeq.android.ma.FakeMaServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Random

/** Sighted A/B and blind ABX against a fake Music Assistant. */
class ComparisonControllerTest {
    private val fix = LevelMatchFixture()
    private val kv = InMemoryKeyValue()
    private val finished = ArrayList<ComparisonRunRecord>()
    private val pauses = ArrayList<Long>()
    private var reconnects = 0

    @BeforeEach fun up() { fix.up() }
    @AfterEach fun down() { fix.down() }

    private fun controller(seed: Long = 42) = ComparisonController(
        fix.dsp, ComparisonMarker(kv), pause = { pauses += it }, random = Random(seed), reconnect = { reconnects++; fix.conn.connected() }, onFinished = { finished += it },
    )

    private val a get() = fix.entry("Uncorrected")
    private val b get() = fix.entry("Harman")

    /** Which preset is live: the preamp of its parametric_eq. */
    private fun liveIsA(): Boolean {
        val pre = fix.fake.dsp.getValue(fix.pid)["filters"]!!.jsonArray.map { it.jsonObject }.first { it["type"]!!.jsonPrimitive.content == "parametric_eq" }["preamp"]!!.jsonPrimitive.doubleOrNull!!
        return pre == 0.0
    }

    private fun markerKey() = ComparisonMarker.key(fix.pid)

    @Test fun `gain is on while comparing, off and the old config back after, marker around it all`() {
        val c = controller()
        assertFalse(fix.liveGainOn())
        c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
        assertTrue(fix.liveGainOn()); assertNotNull(kv.get(markerKey())); assertTrue(liveIsA())
        c.pressB(); assertTrue(fix.liveGainOn()); assertFalse(liveIsA())
        c.pressA(); assertTrue(fix.liveGainOn()); assertTrue(liveIsA())
        val out = c.stop()
        assertFalse(fix.liveGainOn()); assertTrue(fix.liveEquals(fix.before), "live: ${fix.fake.dsp[fix.pid]}")
        assertNull(kv.get(markerKey()))
        assertEquals("ab", out!!.record.kind); assertEquals(2, out.record.switches); assertEquals(1, finished.size)
        assertEquals(a.presetId, out.record.presetAId)
        c.stop(); assertEquals(1, finished.size, "stop twice records once")
    }

    @Test fun `the marker is written before the first switch and cleared after the restore`() {
        var savesAtPut = -1; var savesAtRemove = -1
        val port = object : KeyValuePort {
            override fun get(key: String) = kv.get(key)
            override fun put(key: String, value: String) { savesAtPut = fix.fake.dspSaveCount(fix.pid); kv.put(key, value) }
            override fun remove(key: String) { savesAtRemove = fix.fake.dspSaveCount(fix.pid); kv.remove(key) }
        }
        val c = ComparisonController(fix.dsp, ComparisonMarker(port), pause = {}, random = Random(1))
        c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
        assertEquals(0, savesAtPut, "written before any save")
        c.pressB(); c.stop()
        assertEquals(3, savesAtRemove, "cleared after A, B and the restore were saved")
        assertNull(kv.get(markerKey()))
    }

    @Test fun `close restores like stop and an exception in a press restores before it is reported`() {
        val c = controller()
        c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
        // the server refuses the next save: the press fails, the speaker is put back, the failure is explained
        fix.fake.fault("config/players/dsp/save", FakeMaServer.Fault.Error(5, "no thanks"), times = 1)
        val ex = assertThrows(ComparisonInterruptedException::class.java) { c.pressB() }
        assertTrue(ex.restored, ex.message)
        assertFalse(fix.liveGainOn()); assertTrue(fix.liveEquals(fix.before)); assertNull(kv.get(markerKey()))
        assertFalse(c.isRunning); assertEquals(1, finished.size)
    }

    @Test fun `the gain is off after an exception thrown by the caller's own code mid-comparison`() {
        try {
            controller().use { c ->
                c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
                c.pressB()
                assertTrue(fix.liveGainOn())
                error("the screen crashed")
            }
            fail("expected an exception")
        } catch (e: IllegalStateException) { assertEquals("the screen crashed", e.message) }
        assertFalse(fix.liveGainOn()); assertTrue(fix.liveEquals(fix.before)); assertNull(kv.get(markerKey()))
    }

    @Test fun `an Error in a press puts the speaker back first and is rethrown unwrapped`() {
        val oom = OutOfMemoryError("test: no heap left")
        var failNextSwitchPause = false
        val c = ComparisonController(
            fix.dsp, ComparisonMarker(kv), random = Random(42), reconnect = { fix.conn.connected() }, onFinished = { finished += it },
            pause = { ms -> if (failNextSwitchPause && ms == ComparisonController.SWITCH_PAUSE_MS) { failNextSwitchPause = false; throw oom } },
        )
        c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
        failNextSwitchPause = true   // B is saved with the gain on, then the pause after the switch runs out of memory
        val thrown = assertThrows(OutOfMemoryError::class.java) { c.pressB() }
        assertSame(oom, thrown, "the same Error, not wrapped")
        assertFalse(fix.liveGainOn(), "gain off"); assertTrue(fix.liveEquals(fix.before), "endComparison(before) ran: ${fix.fake.dsp[fix.pid]}")
        assertNull(kv.get(markerKey())); assertFalse(c.isRunning); assertEquals(1, finished.size)
    }

    @Test fun `a lost connection restores after reconnecting and never repeats the failed switch`() {
        val c = controller()
        c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
        val savesBefore = fix.fake.dspSaveCount(fix.pid)
        // the connection drops when the switch is saved, and again when the DSP service repeats it once
        fix.fake.fault("config/players/dsp/save", FakeMaServer.Fault.DropConnection, times = 2)
        val ex = assertThrows(ComparisonInterruptedException::class.java) { c.pressB() }
        assertTrue(ex.restored, ex.message)
        assertEquals(savesBefore + 1, fix.fake.dspSaveCount(fix.pid), "only the restore saved; the switch was not repeated")
        assertTrue(fix.liveEquals(fix.before)); assertFalse(fix.liveGainOn()); assertNull(kv.get(markerKey()))
    }

    @Test fun `if even the restore fails the marker stays for the safety check`() {
        val c = controller()
        c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
        fix.fake.fault("config/players/dsp/save", FakeMaServer.Fault.Error(5, "refused"), times = 20)
        c.stop()
        assertTrue(fix.liveGainOn(), "the speaker could not be put back")
        assertNotNull(kv.get(markerKey()), "marker kept")
        assertTrue(c.view().statusText.contains("could not be put back"))
    }

    // ---------------------------------------------------------------- identical switch sequences

    private fun commandsOfPress(c: ComparisonController, press: () -> Unit): List<String> {
        fix.fake.received.clear()
        val saves = fix.fake.dspSaveCount(fix.pid)
        press()
        assertEquals(saves + 1, fix.fake.dspSaveCount(fix.pid), "one DSP save per press")
        return fix.fake.received.map { it["command"]!!.jsonPrimitive.content }
    }

    @Test fun `sighted every press makes the same calls, also when the target is what is live`() {
        val c = controller()
        c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
        val pausesBefore = pauses.size
        val different = commandsOfPress(c) { c.pressB() }
        val same = commandsOfPress(c) { c.pressB() }       // B again: already live
        val back = commandsOfPress(c) { c.pressA() }
        assertEquals(different, same); assertEquals(different, back)
        assertEquals(listOf(ComparisonController.SWITCH_PAUSE_MS), pauses.drop(pausesBefore).distinct(), "one fixed pause after every switch")
        assertEquals(3, pauses.size - pausesBefore)
        c.stop()
    }

    @Test fun `blind every press of A, B and X makes the same calls whatever X is`() {
        val c = controller()
        c.start(fix.pid, a, b, ComparisonMode.BLIND_ABX)
        val seqs = ArrayList<List<String>>()
        repeat(3) {
            seqs += commandsOfPress(c) { c.pressA() }
            seqs += commandsOfPress(c) { c.pressA() }     // same target again
            seqs += commandsOfPress(c) { c.pressB() }
            seqs += commandsOfPress(c) { c.pressX() }
            seqs += commandsOfPress(c) { c.pressX() }     // X again: the same as live
            c.answer(true)
        }
        assertEquals(1, seqs.distinct().size, seqs.distinct().toString())
        c.stop()
    }

    // ---------------------------------------------------------------- ABX

    /** Plays through [n] trials, pressing X once per trial and answering by what is actually live (peeking at the fake). */
    private fun playAll(c: ComparisonController, answerWrongAt: Set<Int> = emptySet()): List<Boolean> {
        val trials = c.view().trials!!
        val xs = ArrayList<Boolean>()
        for (t in 1..trials) {
            c.pressA(); c.pressB()
            c.pressX()
            val xIsA = liveIsA(); xs += xIsA
            c.answer(if (t in answerWrongAt) !xIsA else xIsA)
        }
        return xs
    }

    @Test fun `abx with seeded randomness, X hidden, all correct gives the binomial p and the plain verdict`() {
        val c = controller(seed = 7)
        c.start(fix.pid, a, b, ComparisonMode.BLIND_ABX)
        assertEquals(16, c.view().trials)
        val xs = playAll(c)
        val out = c.outcome()!!
        assertEquals(16, out.record.trialsAnswered); assertEquals(16, out.record.correct); assertTrue(out.record.completed)
        assertEquals(Abx.binomialPOneSided(16, 16), out.pValue!!, 0.0)
        assertEquals(Abx.verdictText(16, 16), out.verdict); assertEquals("16 of 16", out.scoreText)
        // what was played as X is what the log says X was
        assertEquals(xs, out.trialLog.map { it.xWasA })
        assertTrue(xs.contains(true) && xs.contains(false), "X must vary: $xs")
        // the saved record has the finished log
        assertTrue(out.record.trialLogJson!!.contains("\"xWasA\""))
        assertEquals(16, Json.parseToJsonElement(out.record.trialLogJson!!).jsonArray.size)
        // restored
        assertFalse(fix.liveGainOn()); assertTrue(fix.liveEquals(fix.before)); assertNull(kv.get(markerKey()))
        assertFalse(c.isRunning)
        // the same seed makes the same sequence; another seed another one
        val c2 = controller(seed = 7); c2.start(fix.pid, a, b, ComparisonMode.BLIND_ABX)
        assertEquals(xs, playAll(c2))
        val c3 = controller(seed = 8); c3.start(fix.pid, a, b, ComparisonMode.BLIND_ABX)
        assertNotEquals(xs, playAll(c3))
    }

    @Test fun `abx score is the answers that were right, p and verdict follow`() {
        val c = controller(seed = 3)
        c.start(fix.pid, a, b, ComparisonMode.BLIND_ABX, trials = 10)
        playAll(c, answerWrongAt = setOf(2, 5, 9))
        val out = c.outcome()!!
        assertEquals(7, out.record.correct); assertEquals(10, out.record.trialsAnswered)
        assertEquals(Abx.binomialPOneSided(7, 10), out.record.pValue!!, 0.0)
        assertEquals(Abx.verdictText(7, 10), out.record.verdict)
        assertEquals(listOf(2, 5, 9), out.trialLog.filter { !it.correct }.map { it.trial })
    }

    @Test fun `blind mode shows no right or wrong while it runs, and no live preset`() {
        val c = controller(seed = 11)
        c.start(fix.pid, a, b, ComparisonMode.BLIND_ABX, trials = 8)
        var v = c.view()
        assertNull(v.liveLabel); assertEquals(1, v.trial); assertEquals(0, v.answered); assertFalse(v.canAnswer)
        c.pressA(); v = c.view(); assertNull(v.liveLabel); assertFalse(v.canAnswer, "X not heard yet")
        c.pressX(); v = c.view(); assertTrue(v.canAnswer); assertNull(v.liveLabel)
        c.answer(true)
        v = c.view()
        assertEquals(2, v.trial); assertEquals(1, v.answered); assertFalse(v.canAnswer)
        assertFalse(v.statusText.contains("correct") || v.statusText.contains("wrong") || v.statusText.contains("score"), v.statusText)
        assertNull(c.outcome(), "no result until the end")
        assertTrue(finished.isEmpty())
        assertThrows(IllegalStateException::class.java) { c.answer(false) }   // X of trial 2 not heard
        c.stop()
        // an unfinished run keeps what was answered, marked not completed
        assertFalse(finished.single().completed); assertEquals(1, finished.single().trialsAnswered)
    }

    @Test fun `trial count is 8 to 32 and X exists only in blind mode`() {
        assertThrows(IllegalArgumentException::class.java) { controller().start(fix.pid, a, b, ComparisonMode.BLIND_ABX, trials = 7) }
        assertThrows(IllegalArgumentException::class.java) { controller().start(fix.pid, a, b, ComparisonMode.BLIND_ABX, trials = 33) }
        assertThrows(IllegalArgumentException::class.java) { controller().start(fix.pid, a, a, ComparisonMode.SIGHTED) }
        val c = controller(); c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
        assertThrows(IllegalStateException::class.java) { c.pressX() }
        assertEquals("A", c.view().liveLabel)
        c.stop()
        controller().apply { start(fix.pid, a, b, ComparisonMode.BLIND_ABX, trials = 32); assertEquals(32, view().trials); stop() }
        assertFalse(fix.liveGainOn())
    }
}
