package app.roomeq.android.engine

import app.roomeq.android.core.target.BuiltInTargets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExportRedactorTest {
    private val token = "0123456789abcdef0123456789abcdef"
    private val sweep = "https://192.168.1.50:41234/s/$token/sweep.wav?v=abc"
    private val pink = "https://192.168.1.50:41234/s/$token/pink.wav?v=abc"
    private val events = listOf(
        "12:00:01 MA connecting to wss://ma.example.test:8095 (first connect)",
        "12:00:02 Test sounds: serving over https on 192.168.1.50:41234 (private network only), 3 files",
        "12:00:03 Test sounds: GET sweep.wav (whole file) to 10.0.0.7",
        "12:00:04 Test sounds: refused a connection from 10.0.0.9 (too many open connections)",
        "12:00:05 Test sounds: GET pink.wav (whole file) to 10.0.0.7",
        "12:00:06 Test sounds: refused a connection from 203.0.113.5 (not a private address)",
    )

    private fun export(): String {
        val ctx = SessionExport.Context("v0.3.7", "Example Phone", "capture", null, "2.7.1", sweep, pink,
            connectionEvents = listOf(events[0]), lastError = "12:00:07 ERROR GET $sweep failed",
            stimulusSha256 = mapOf("sweep.wav" to "a".repeat(64)))
        return SessionExport.build(ctx, SessionSettings("p1", "Living Room", BuiltInTargets.FLAT), null, null, emptyList(), null, events)
    }

    @Test
    fun `an http test-sound URL loses its address and token, and the serving line labels the phone`() {
        val t = "0123456789abcdef0123456789abcdef"
        val lines = listOf(
            "12:00:02 Test sounds: serving over plain http on 192.168.1.50:41234 (private network only), 3 files",
            "12:00:03 Starting the test sound: http://192.168.1.50:41234/s/$t/sweep.wav?v=abc",
        )
        val r = ExportRedactor(lines)
        assertEquals("12:00:02 Test sounds: serving over plain http on <phone>:41234 (private network only), 3 files", r.text(lines[0]))
        assertEquals("12:00:03 Starting the test sound: http://<phone>:41234/s/<redacted>/sweep.wav?v=abc", r.text(lines[1]))
    }

    @Test
    fun `the export has no raw address, host or token and keeps ports, names, device model and server version`() {
        val txt = export()
        for (bad in listOf("192.168.1.50", "10.0.0.7", "10.0.0.9", "203.0.113.5", "ma.example.test", token))
            assertFalse(txt.contains(bad), "leaked $bad")
        assertTrue(txt.contains(":41234") && txt.contains("sweep.wav"))
        val o = Json.parseToJsonElement(txt).jsonObject
        assertEquals("Example Phone", o["phone"]!!.jsonPrimitive.content)
        assertEquals("2.7.1", o["ma_server"]!!.jsonPrimitive.content)
        assertEquals("a".repeat(64), o["stimuli"]!!.jsonObject["sha256"]!!.jsonObject["sweep.wav"]!!.jsonPrimitive.content)
    }

    @Test
    fun `labels are consistent across the whole file`() {
        val o = Json.parseToJsonElement(export()).jsonObject
        val serving = o["serving_log"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(serving[0].contains("on <phone>:41234"), serving[0])
        assertEquals(serving[1].substringAfter(" to "), serving[3].substringAfter(" to "))
        assertTrue(serving[1].endsWith("to <peer-1>"), serving[1])
        assertTrue(serving[2].contains("from <peer-2>"), serving[2])
        assertTrue(serving[4].contains("from <peer-3>"), serving[4])
        assertTrue(o["stimuli"]!!.jsonObject["sweep"]!!.jsonPrimitive.content.startsWith("https://<phone>:41234/s/<redacted>/sweep.wav"))
        assertTrue(o["connection"]!!.jsonArray[0].jsonPrimitive.content.contains("wss://<ma-host>:8095"))
        assertTrue(o["events"]!!.jsonArray.map { it.jsonPrimitive.content }.any { it.contains("<peer-1>") })
    }

    @Test
    fun `token-like strings and bearer values are removed too`() {
        val r = ExportRedactor(emptyList())
        assertEquals("auth <redacted>", r.text("auth ${"x".repeat(40)}"))
        assertEquals("token <redacted>", r.text("token=secret123"))
    }

    private fun attempt() = LevelMatchRecord(
        1_000, 61_000, "pid", "Speaker", 50.0, "p-ref", "Harman",
        listOf(LevelMatchPresetRecord("p1", "Uncorrected", -20.1, -2.5, -22.6, 0.04, false, 0.06, 1)),
        1, 2, true, 0.1, 40.0, 16_000.0, 48_000, null, null, "summary",
    )

    @Test
    fun `the level-match details export has no address, host or token path either`() {
        val log = events + "12:00:08 Unable to resolve host ma.example.test" + "12:00:09 GET $sweep failed"
        val txt = SessionExport.levelMatchAttempts("v0.3.7", "Example Phone", "Speaker", listOf(attempt()), log, "Music Assistant 2.7.1")
        for (bad in listOf("192.168.1.50", "10.0.0.7", "10.0.0.9", "203.0.113.5", "ma.example.test", token))
            assertFalse(txt.contains(bad), "leaked $bad")
        val o = Json.parseToJsonElement(txt).jsonObject
        assertEquals("Example Phone", o["phone"]!!.jsonPrimitive.content)
        assertEquals("Music Assistant 2.7.1", o["ma_server"]!!.jsonPrimitive.content)
        val ev = o["events"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(ev[2].contains("to <peer-1>") && ev[4].contains("to <peer-1>"), ev.toString())
        assertTrue(o["comparison"]!!.jsonObject["level_matches"]!!.jsonArray.size == 1)
    }

    @Test
    fun `the configured Music Assistant address is removed even when no log line announces it`() {
        val log = listOf("12:00:08 Unable to resolve host ma.example.test", "12:00:09 wss://ma.example.test:8095/ws closed")
        assertTrue(ExportRedactor(log).text(log[0]).contains("ma.example.test"), "without the setting the host is not known")
        val r = ExportRedactor(log, maUrls = listOf("https://ma.example.test:8095"))
        assertEquals("12:00:08 Unable to resolve host <ma-host>", r.text(log[0]))
        assertEquals("12:00:09 wss://<ma-host>:8095/ws closed", r.text(log[1]))
        // a configured address that is an IP is replaced as the host, not labelled
        assertEquals("connect <ma-host>:8095", ExportRedactor(emptyList(), listOf("https://10.0.0.50:8095")).text("connect 10.0.0.50:8095"))
    }

    @Test
    fun `the test-sound path is replaced once and a long token elsewhere is still removed`() {
        val r = ExportRedactor(emptyList())
        assertEquals("GET /s/<redacted>/sweep.wav and <redacted>", r.text("GET /s/$token/sweep.wav and ${"Z".repeat(33)}"))
        assertEquals("/s/<redacted>", CrashStore.redact("/s/$token"))
    }
}
