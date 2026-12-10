package app.roomeq.android.engine

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** A speaker with exactly one applied curve and no saved Uncorrected preset: the set is Uncorrected + that curve, so it can be matched and compared. */
class OneCurveSetTest {
    private val fix = LevelMatchFixture(setPreamps = mapOf("Harman" to -2.5))
    private lateinit var room: LevelRoom
    private val kv = InMemoryKeyValue()

    @BeforeEach fun up() { fix.up(); room = LevelRoom(fix) }
    @AfterEach fun down() = fix.down()

    private fun flow() = LevelMatchFlow(fix.dsp, room, room, { "https://192.0.2.7:1/s/t/${it.fileName()}?v=abc" }, room, VolumeReader { VolumeReading(50.0, false) }, ComparisonMarker(kv))
    private fun req() = LevelMatchRequest(fix.pid, fix.speaker, 50.0, rate = 48_000, loHz = 40.0, hiHz = 16_000.0, mic = LevelRoom.USB_MIC)

    @Test fun `one applied curve plus Uncorrected is a set of two that level matches with the quietest at 0 dB`() {
        assertEquals(listOf("Harman"), fix.set().map { it.curve })           // before: the curve alone
        fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)                   // what the level-match flow does first (inside the one Save)
        assertEquals(listOf("Uncorrected", "Harman"), fix.set().map { it.curve })
        val r = flow().run(req())
        assertEquals(2, r.rows.size)
        assertEquals("Harman", r.referenceName)                               // Harman is 2.5 dB quieter than Uncorrected
        assertEquals(0.0, r.rows.first { it.curve == "Harman" }.gainDb)
        assertEquals(-2.5, r.rows.first { it.curve == "Uncorrected" }.gainDb, 0.2)
        assertTrue(r.rows.all { it.gainDb <= 0.0 })
        assertTrue(r.matched)
    }

    @Test fun `A-B and blind ABX start on Uncorrected and the one curve`() {
        fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)
        val u = fix.entry("Uncorrected"); val h = fix.entry("Harman")
        for (mode in listOf(ComparisonMode.SIGHTED, ComparisonMode.BLIND_ABX)) {
            val c = ComparisonController(fix.dsp, ComparisonMarker(kv), pause = {}, random = java.util.Random(3))
            c.start(fix.pid, u, h, mode)
            assertTrue(c.view().running, "$mode")
            c.stop()
        }
    }

    @Test fun `Uncorrected alone has nothing to match and says to apply a curve`() {
        fix.fake.presets.clear()
        fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)
        val e = assertThrows(IllegalArgumentException::class.java) { flow().run(req()) }
        assertEquals("Apply a curve first to compare it with Uncorrected.", e.message)
        assertFalse(e.message!!.contains("curves"))
        assertEquals(0, room.plays)
    }
}
