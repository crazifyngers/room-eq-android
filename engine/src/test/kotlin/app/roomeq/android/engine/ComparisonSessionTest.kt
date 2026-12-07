package app.roomeq.android.engine

import app.roomeq.android.core.loudness.AbxPlan
import app.roomeq.android.core.loudness.AbxSession
import app.roomeq.android.core.target.BuiltInTargets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.Random

/** v0.4: level matches and A/B / blind ABX runs in the session model, the session file and the export. */
class ComparisonSessionTest {
    private fun session() = SavedSession("id1", 1, 2, "0.4.0-test", 40, "pid", "Living Room", "50", MeasureKind.RAW, SessionStatus.ENDED,
        SessionSettings("pid", "Living Room", BuiltInTargets.FLAT))

    private fun matchRecord() = LevelMatchRecord(
        1_000, 61_000, "pid", "Living Room", 50.0, "p-ref", "Harman",
        listOf(
            LevelMatchPresetRecord("p1", "Living Room - req - Uncorrected", -20.1, -2.5, -22.6, 0.04, false, 0.06, 1),
            LevelMatchPresetRecord("p-ref", "Living Room - req - Harman", -22.6, 0.0, -22.6, 0.15, true, 0.09, 2),
        ),
        1, 2, true, 0.1, 40.0, 16_000.0, 48_000, "roomeq-pinkband-v1-abc-45s-48k.wav", "ab".repeat(32),
        "Uncorrected -2.5\u00A0dB, Harman 0.0\u00A0dB (reference)", saved = true, savedAtMs = 70_000, notes = listOf("a note"),
    )

    private fun abxRecord(): ComparisonRunRecord {
        val s = AbxSession(AbxPlan(8, Random(1)))
        repeat(8) { i -> s.recordSwitch(); s.answer(i % 2 == 0); if (!s.finished) s.nextTrial() }
        return ComparisonRunRecord("abx", 100_000, 190_000, "pid", "Living Room", "p1", "Living Room - req - Uncorrected", "p-ref", "Living Room - req - Harman",
            true, 8, s.answeredCount, s.correctCount, s.pValue(), s.verdict(), 8, s.logJson())
    }

    private fun abRecord() = ComparisonRunRecord("ab", 200_000, 260_000, "pid", "Living Room", "p1", "Living Room - req - Uncorrected", "p-ref", "Living Room - req - Harman",
        false, 0, 0, 0, null, null, 12, null)

    @Test fun `level matches and runs survive save and load`() {
        val s = session()
        s.levelMatches += matchRecord(); s.comparisons += abxRecord(); s.comparisons += abRecord()
        val back = SessionFile.decode(SessionFile.encode(s))
        assertEquals(listOf(matchRecord()), back.levelMatches)
        assertEquals(s.comparisons, back.comparisons)
        // the saved text is stable: encode(decode(x)) == x
        assertEquals(SessionFile.encode(s), SessionFile.encode(back))
        // details that matter: the trial log with X, the gains, the volume
        val r = back.comparisons[0]
        assertEquals(8, Json.parseToJsonElement(r.trialLogJson!!).jsonArray.size)
        assertTrue(r.trialLogJson!!.contains("\"xWasA\""))
        assertEquals(50.0, back.levelMatches[0].volume); assertEquals(-2.5, back.levelMatches[0].presets[0].gainDb)
        assertTrue(back.levelMatches[0].presets[1].repeatabilityFlagged)
    }

    @Test fun `an older file without the section loads, with none`() {
        val s = session()
        val text = SessionFile.encode(s)
        assertFalse(text.contains("\"comparison\""), "nothing is written when there is nothing")
        val back = SessionFile.decode(text)
        assertTrue(back.levelMatches.isEmpty() && back.comparisons.isEmpty())
        assertEquals(SessionFile.FORMAT, SessionFile.decode(text).readFormat, "format number unchanged: the section is additive")
        // a file with the section removed from a session that had it
        s.levelMatches += matchRecord()
        val o = Json.parseToJsonElement(SessionFile.encode(s)).jsonObject
        val without = JsonObject(o.filterKeys { it != "comparison" }).toString()
        assertTrue(SessionFile.decode(without).levelMatches.isEmpty())
    }

    @Test fun `NaN values are written as null and read back, a damaged record is skipped`() {
        val s = session()
        s.levelMatches += matchRecord().copy(finalSpreadDb = Double.NaN)
        val back = SessionFile.decode(SessionFile.encode(s))
        assertTrue(back.levelMatches.single().finalSpreadDb.isNaN())
        // one record without its mandatory fields does not take the file down
        val o = Json.parseToJsonElement(SessionFile.encode(session().also { it.levelMatches += matchRecord(); it.comparisons += abRecord() })).jsonObject
        val sec = o["comparison"]!!.jsonObject
        val broken = JsonObject(o + ("comparison" to JsonObject(sec + ("runs" to kotlinx.serialization.json.JsonArray(listOf(JsonObject(mapOf("kind" to JsonPrimitive("abx")))))))))
        val back2 = SessionFile.decode(broken.toString())
        assertEquals(1, back2.levelMatches.size); assertTrue(back2.comparisons.isEmpty())
    }

    @Test fun `the export has a comparison section, and only for a session that has records`() {
        val ctx = SessionExport.Context("v0.4.0-test", "Test phone", "USB mic", null, "Music Assistant", "u1", "u2")
        fun export(s: SavedSession) = Json.parseToJsonElement(SessionExport.build(ctx, s.settings, null, null, emptyList(), null, emptyList(), s)).jsonObject
        assertNull(export(session())["comparison"])
        val s = session(); s.levelMatches += matchRecord(); s.comparisons += abxRecord(); s.comparisons += abRecord()
        val c = export(s)["comparison"]!!.jsonObject
        val m = c["level_matches"]!!.jsonArray.single().jsonObject
        assertEquals("Harman", m["reference"]!!.jsonPrimitive.content); assertEquals(50.0, m["volume"]!!.jsonPrimitive.doubleOrNull)
        assertEquals(2, m["presets"]!!.jsonArray.size); assertEquals(-2.5, m["presets"]!!.jsonArray[0].jsonObject["gain_db"]!!.jsonPrimitive.doubleOrNull)
        assertEquals("true", m["saved"]!!.jsonPrimitive.content); assertEquals(2, m["verification_passes"]!!.jsonPrimitive.content.toInt())
        val runs = c["runs"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("abx", "ab"), runs.map { it["kind"]!!.jsonPrimitive.content })
        assertEquals(8, runs[0]["trial_log"]!!.jsonArray.size); assertNotNull(runs[0]["p_value"]); assertNotNull(runs[0]["verdict"])
        assertNull(runs[1]["trial_log"]); assertEquals("12", runs[1]["switches"]!!.jsonPrimitive.content)
        // the export of a reopened session holds the same
        assertEquals(c, Json.parseToJsonElement(SessionExport.build(ctx, s.settings, null, null, emptyList(), null, emptyList(), SessionFile.decode(SessionFile.encode(s)))).jsonObject["comparison"]!!.jsonObject)
    }

    @Test fun `a blind run puts X into no record until the run is finished`() {
        val fix = LevelMatchFixture(); fix.up()
        try {
            val s = session()
            val c = ComparisonController(fix.dsp, ComparisonMarker(InMemoryKeyValue()), pause = {}, random = Random(5), onFinished = { s.comparisons += it })
            c.start(fix.pid, fix.entry("Uncorrected"), fix.entry("Harman"), ComparisonMode.BLIND_ABX, trials = 8)
            c.pressA(); c.pressX(); c.answer(true)
            // mid-run: nothing in the session, nothing in the view
            assertTrue(s.comparisons.isEmpty())
            assertFalse(SessionFile.encode(s).contains("xWasA"))
            val v = c.view()
            assertFalse(v.toString().contains("xWasA")); assertNull(v.liveLabel)
            repeat(7) { c.pressX(); c.answer(false) }
            // finished: the record has the log, with X
            val rec = s.comparisons.single()
            assertTrue(rec.completed); assertEquals(8, rec.trialsAnswered)
            assertTrue(SessionFile.encode(s).contains("xWasA"))
            assertEquals(rec, SessionFile.decode(SessionFile.encode(s)).comparisons.single())
        } finally { fix.down() }
    }
}
