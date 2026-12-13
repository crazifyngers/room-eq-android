package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.target.BuiltInTargets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * What the session screen's Export writes must import again as the whole session ([SessionFile.EXPORT_RECORD_KEY] holds the saved record), on this
 * phone or another one; an export made before that (format room-eq-session-1 without the record) is still refused with the old-export message.
 * Neutral fixtures: made-up rooms, documentation addresses.
 */
class ExportRoundTripTest {
    private val pid = "player-1"
    private val grid = LogGrid.forSampleRate(48_000)
    private val flat = SessionSettings(pid, "Speaker 1", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)
    private val ctx = SessionExport.Context("v0.4-test", "Test phone", "USB mic; 48 kHz", null, "Music Assistant test", "https://192.0.2.10:42603/s/Tok3nAbc/sweep.wav", "https://192.0.2.10:42603/s/Tok3nAbc/pink.wav")

    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f); val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }

    private fun spot(name: String, side: Side? = null, levelDb: Double = -30.0): PositionResult {
        val base = DoubleArray(grid.size) { i -> levelDb + resonance(grid[i], 48.0, 9.0, 6.0) + resonance(grid[i], 2400.0, -4.0, 3.0) - 10 * log10(1 + (30.0 / grid[i]).pow(4)) }
        val sweeps = (0 until 3).map { SweepResult(FrequencyResponse(grid, base.copyOf(), DoubleArray(grid.size) { 40.0 }), 48_000, 0, 0.3, 100) }
        val sp = SpotAverage.average(sweeps)
        return PositionResult(name, name.endsWith("1"), MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings, -12.0, 0, -70.0, -30.0, 42L, side = side)
    }

    private fun session(s: SessionSettings = flat) =
        SavedSession("20261205-120000-$pid-0001", 1_000L, 1_000L, "v0.4-test", 22, pid, "Speaker 1", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, s)

    private fun export(s: SavedSession): String {
        val fit = s.fits.lastOrNull()?.let { Retune.show(s, it) }
        return SessionExport.build(ctx, s.settings, s.levelCheck, null, s.positions, fit, s.log, s)
    }

    /** The two sessions are the same saved record, byte for byte (the encoding is deterministic and holds every spot, curve, fit, band and setting). */
    private fun assertSameSession(a: SavedSession, b: SavedSession) {
        assertEquals(a.positions.size, b.positions.size); assertEquals(a.curves.size, b.curves.size); assertEquals(a.fits.size, b.fits.size)
        for (i in a.fits.indices) assertEquals(a.fits[i].bands, b.fits[i].bands, "bands of fit $i")
        assertEquals(a.settings.copy(target = b.settings.target), b.settings); assertEquals(a.settings.target.name, b.settings.target.name); assertEquals(a.applied, b.applied); assertEquals(a.appliedNodeId, b.appliedNodeId)
        val ea = SessionFile.encode(a); val eb = SessionFile.encode(b)
        val at = ea.zip(eb).indexOfFirst { (x, y) -> x != y }.let { if (it < 0 && ea.length != eb.length) minOf(ea.length, eb.length) else it }
        assertTrue(at < 0, "the saved records differ at char $at: <${ea.substring(maxOf(0, at - 60), minOf(ea.length, at + 60))}> vs <${eb.substring(maxOf(0, at - 60), minOf(eb.length, at + 60))}>")
    }

    @Test fun `a mono session's export imports as the same session`() {
        for (name in listOf("example-room-1.json", "example-room-2.json", "example-room-3.json")) {
            val s = Fixtures.session(name)!!
            val txt = export(s)
            val o = Json.parseToJsonElement(txt).jsonObject
            assertEquals("room-eq-session-1", o["format"]!!.jsonPrimitive.content, "the export's own format field is unchanged")
            assertNotNull(o[SessionFile.EXPORT_RECORD_KEY], name)
            println("$name: export ${txt.length} chars, saved record ${SessionFile.encode(s).length} chars")
            val back = SessionFile.decode(txt)
            // the log is the one thing the export rewrites (addresses and the host leave it); every line is the saved line or the same line redacted
            assertEquals(s.log.size, back.log.size)
            s.log.zip(back.log).forEach { (was, now) -> assertTrue(was == now || now.contains("<") && now.length <= was.length + 12, "$was -> $now") }
            assertTrue(s.log.zip(back.log).any { (was, now) -> was != now } || name != "example-room-2.json", "the fixture's host line is redacted")
            back.log = s.log
            assertSameSession(s, back)
        }
        val s = Fixtures.session("example-room-1.json")!!
        assertTrue(s.fits.isNotEmpty() && s.applied && s.curves.isNotEmpty(), "the fixture has a fit and an applied state to carry")
    }

    @Test fun `a stereo (individual) session's export imports as the same session`() {
        val st = flat.copy(matchSideLevels = true)
        val s = session(st).also { it.channelMode = ChannelMode.INDIVIDUAL; it.outputChannels = "stereo"; it.speakerLayout = "pair" }
        for (i in 1..3) { s.positions += spot("Spot $i", Side.L); s.positions += spot("Spot $i", Side.R, levelDb = -32.0) }
        val so = Retune.fitSides(s, FitParams(st, s.positions.indices.toList()))
        s.fits += Retune.toStoredStereo("fit-1", 2_000L, so)
        val back = SessionFile.decode(export(s))
        assertEquals(ChannelMode.INDIVIDUAL, back.channelMode)
        assertEquals(6, back.positions.size)
        assertNotNull(back.fits.single().right, "the right side's fit is carried")
        assertSameSession(SessionFile.decode(SessionFile.encode(s)), back)
    }

    @Test fun `a combined (stereo output) mono-speaker session round trips with a log and a stream line`() {
        val s = session().also { it.channelMode = ChannelMode.COMBINED; it.outputChannels = "stereo"; it.streamLine = "Stream check: OK"; it.log = listOf("9:00:00 AM session opened") }
        s.positions += spot("Spot 1"); s.positions += spot("Spot 2"); s.positions += spot("Spot 3")
        s.fits += Retune.toStored("fit-1", 2_000L, FitParams(flat, listOf(0, 1, 2)), Retune.fit(s, FitParams(flat, listOf(0, 1, 2))))
        assertSameSession(SessionFile.decode(SessionFile.encode(s)), SessionFile.decode(export(s)))
    }

    @Test fun `the old session-1 export still gets the old export message, and so does one with a record that is not a session`() {
        val old = Fixtures.text("example-room-4-legacy.json")!!
        val e = assertThrows(SessionFileException::class.java) { SessionFile.decode(old) }
        assertEquals(SessionFile.OLD_FORMAT_MESSAGE, e.message)
        // an export made without a session (nothing saved yet) has no record either
        val none = SessionExport.build(ctx, flat, null, null, emptyList(), null, emptyList())
        assertFalse(Json.parseToJsonElement(none).jsonObject.containsKey(SessionFile.EXPORT_RECORD_KEY))
        assertEquals(SessionFile.NO_SESSION_MESSAGE, assertThrows(SessionFileException::class.java) { SessionFile.decode(none) }.message, "an export made now without a session says so, not that it is old")
        assertFalse(SessionFile.NO_SESSION_MESSAGE.contains("low-resolution"))
        // the old export is told apart by the marker: the same file without it is the old export
        val withoutMarker = JsonObject(Json.parseToJsonElement(none).jsonObject - SessionFile.EXPORT_NO_SESSION_KEY).toString()
        assertEquals(SessionFile.OLD_FORMAT_MESSAGE, assertThrows(SessionFileException::class.java) { SessionFile.decode(withoutMarker) }.message)
        // a record that is not a session record is refused, not read as one
        val bad = JsonObject(Json.parseToJsonElement(old).jsonObject + (SessionFile.EXPORT_RECORD_KEY to buildJsonObject { put("format", "room-eq-session-1") })).toString()
        assertEquals(SessionFile.OLD_FORMAT_MESSAGE, assertThrows(SessionFileException::class.java) { SessionFile.decode(bad) }.message)
    }

    @Test fun `an export redacted of addresses and the token path still imports, with its curve data untouched`(@TempDir dir: File) {
        val s = Fixtures.session("example-room-1.json")!!
        s.log = listOf(
            "9:00:00 AM MA connecting to ws://192.0.2.5:8095/ws",
            "9:00:05 AM Test sounds: started the https server at 192.0.2.10 (private network), port 42603",
            "9:00:09 AM sweep served: https://192.0.2.10:42603/s/Tok3nAbc/sweep.wav to 192.0.2.77",
        )
        s.streamLine = "Stream check: OK, played from https://192.0.2.10:42603/s/Tok3nAbc/sweep.wav"
        val txt = export(s)
        for (secret in listOf("192.0.2.5", "192.0.2.10", "192.0.2.77", "Tok3nAbc")) assertFalse(txt.contains(secret), "$secret left in the export")
        val back = SessionFile.decode(txt)
        assertEquals(3, back.log.size); assertTrue(back.log[0].contains("<ma-host>"), back.log[0])
        assertTrue(back.log.none { it.contains("Tok3nAbc") || it.contains("192.0.2.") }); assertTrue(back.streamLine!!.contains("/s/<redacted>"), back.streamLine)
        // only the redacted text differs: curves, fits, bands and settings are the saved ones
        val same = SessionFile.decode(SessionFile.encode(s))
        back.log = same.log; back.streamLine = same.streamLine
        assertSameSession(same, back)
        // the phone's own store takes the file: listed, with its spots and fits
        val store = FileSessionStore(dir)
        val (imp, had) = store.import(txt)
        assertFalse(had); assertEquals(s.positions.size, imp.positions.size); assertTrue(imp.imported)
        assertEquals(1, store.list().size); assertEquals(s.fits.size, store.list().single().fits)
        assertTrue(store.import(txt).second, "the same file again changes nothing")
    }

    @Test fun `redacting a record leaves packed curve data alone even when it holds a token-like path`() {
        val packed = "AAAA/s/AbCdEf12+/s/XyZ0"
        val rec = buildJsonObject {
            put("phone", "Test phone, Android 15"); put("db", packed); put("note", "x")
            put("log", Json.parseToJsonElement("""["seen at 192.0.2.9 /s/Secret99"]"""))
            put("calibration", Json.parseToJsonElement("""{"freq_hz":"$packed","db":"$packed","name":"mic at 192.0.2.9"}"""))
        }
        val red = ExportRedactor(listOf("started the https server at 192.0.2.9")).record(rec, skipKeys = setOf("phone"))
        assertEquals(packed, red["db"]!!.jsonPrimitive.content)
        val cal = red["calibration"]!!.jsonObject
        assertEquals(packed, cal["freq_hz"]!!.jsonPrimitive.content); assertEquals(packed, cal["db"]!!.jsonPrimitive.content)
        assertEquals("mic at <phone>", cal["name"]!!.jsonPrimitive.content)
        assertEquals("seen at <phone> /s/<redacted>", (red["log"] as kotlinx.serialization.json.JsonArray)[0].jsonPrimitive.content)
        assertEquals(JsonPrimitive("Test phone, Android 15"), red["phone"])
    }

    /** A session whose speaker id is [pid], with three spots and a fit, and a log whose connection line names [maHost]. */
    private fun sessionOf(pid: String, log: List<String>): SavedSession {
        val st = SessionSettings(pid, "Speaker 1", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)
        val s = SavedSession("20261205-120000-x-0001", 1_000L, 1_000L, "v0.4-test", 22, pid, "Speaker 1", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, st)
        for (i in 1..3) s.positions += spot("Spot $i")
        s.fits += Retune.toStored("fit-1", 2_000L, FitParams(st, listOf(0, 1, 2)), Retune.fit(s, FitParams(st, listOf(0, 1, 2))))
        s.log = log
        return s
    }

    @Test fun `the redaction never rewrites the speaker id, even when the Music Assistant host is a prefix of it or the id holds an address`() {
        // the host is read from the connection line; with a bare host name it is a whole word inside "music_room"
        val s = sessionOf("music_room", listOf("9:00:00 AM MA connecting to ws://music:8095/ws"))
        val back = SessionFile.decode(export(s))
        assertEquals("music_room", back.playerId); assertEquals("music_room", back.settings.playerId)
        assertTrue(back.log.single().contains("<ma-host>"), "the log line itself is still redacted: ${back.log.single()}")
        back.log = s.log
        assertSameSession(s, back)
        // a speaker id that contains an address
        val ip = sessionOf("dev-192.0.2.44", listOf("9:00:00 AM Test sounds: started the https server at 192.0.2.44 (private network), port 42603"))
        val back2 = SessionFile.decode(export(ip))
        assertEquals("dev-192.0.2.44", back2.playerId)
        assertEquals("dev-192.0.2.44", back2.settings.playerId)
        back2.log = ip.log
        assertSameSession(ip, back2)
        // the id stays what the saved record said, so the phone's own store links it to the same speaker
        assertEquals(ip.playerId, Json.parseToJsonElement(export(ip)).jsonObject[SessionFile.EXPORT_RECORD_KEY]!!.jsonObject["player_id"]!!.jsonPrimitive.content)
    }
}
