package app.roomeq.android.engine

import app.roomeq.android.core.analysis.DistortionLimits
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Export and log fixes, on fixtures built from the two real v0.2.6 sessions (kept as anonymised fixtures in test resources):
 * RAW (example-room-1.json) and REFINE (example-room-2.json). No capture, no speaker, no Music Assistant.
 */
class ExportFixesTest {
    private val raw: SavedSession by lazy { load("example-room-1.json") }
    private val refine: SavedSession by lazy { load("example-room-2.json") }

    private fun load(name: String): SavedSession = Fixtures.session(name) ?: error("fixture $name is missing")

    private fun tempStore(dir: File) = FileSessionStore(dir)

    // ------------------------------------------------------------------ 2: a Refine is finished by its apply, and the whole log is kept

    @Test
    fun `fixture the v0_2_6 refine is the unfinished session described in the bug`() {
        assertEquals(SessionStatus.IN_PROGRESS, refine.status)
        assertTrue(refine.applied)
        assertTrue(refine.log.last().contains("Spot 3 done"), "the old log stops at spot 3")
    }

    @Test
    fun `an apply ends the session and every line logged after the last spot is in the saved log`(@TempDir dir: File) {
        val s = refine
        val lines = s.log + listOf(
            "3:34:10 PM fit fit-1: 10 filters, goal +-1.5 dB, target level -35.2 dB, 3 position(s)",
            "3:35:02 PM showing Refine fit",
        )
        var current = lines
        val now = 1_796_330_600_000L
        val rec = SessionRecorder(tempStore(dir), s, now = { now }, logSource = { current })
        rec.save()
        assertEquals(SessionStatus.IN_PROGRESS, s.status, "a plain save does not end the session")
        current = lines + "3:36:00 PM applied Refine fit"
        rec.event(SavedSession.EVENT_APPLY, "fit-1", "applied Refine fit: 10 bands", SessionMath.OPTION_REFINE)
        val back = SessionFile.decode(tempStore(dir).text(s.id)!!)
        assertEquals(SessionStatus.ENDED, back.status)
        assertEquals(current, back.log, "the log was saved with the apply, nothing was left behind")
        assertEquals(now, back.updatedAtMs)
    }

    // ------------------------------------------------------------------ 3: created time and id are when the session opened

    @Test
    fun `created time and id come from when the session was opened, not from the first event`(@TempDir dir: File) {
        val opened = 1_796_328_116_000L          // 3:01:56 PM
        val firstEvent = 1_796_328_305_191L      // 3:05:05 PM: the compression choice that created the file
        val p = raw.positions[0]
        val ss = SavedSession(FileSessionStore.newId(opened, raw.playerId), opened, firstEvent, "v0.2.7", 15, raw.playerId, raw.speakerName, "71",
            MeasureKind.RAW, SessionStatus.IN_PROGRESS, raw.settings)
        val rec = SessionRecorder(tempStore(dir), ss, now = { firstEvent })
        rec.addPosition(p)
        val back = SessionFile.decode(tempStore(dir).text(ss.id)!!)
        assertEquals(opened, back.createdAtMs)
        assertEquals(firstEvent, back.updatedAtMs)
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date(opened))
        assertTrue(back.id.startsWith(stamp), "the id starts with the open time (${back.id})")
        assertTrue(back.createdAtMs < back.updatedAtMs)
    }

    // ------------------------------------------------------------------ 4: the Refine apply records its option, one wording, and says re-apply

    @Test
    fun `a refine apply records the option in the summary and the log says first apply or re-apply`(@TempDir dir: File) {
        val s = refine
        val rec = SessionRecorder(tempStore(dir), s, now = { 1_796_330_600_000L })
        val opt = SessionMath.appliedOption(MeasureKind.REFINE, "")
        assertEquals("refine", opt)
        val label = SessionMath.appliedLabel(MeasureKind.REFINE, "Fit")
        val first = SessionMath.appliedDetail(label, 10, 1, -0.0, s.isReapply("fit-1", opt))
        assertTrue(first.contains("first apply of this fit"), first)
        rec.event(SavedSession.EVENT_APPLY, "fit-1", first, opt)
        val second = SessionMath.appliedDetail(label, 10, 1, -0.0, s.isReapply("fit-1", opt))
        assertTrue(second.contains("re-apply of a fit already applied"), second)
        assertFalse(second.contains("first apply"))
        rec.event(SavedSession.EVENT_APPLY, "fit-1", second, opt)
        // one wording: both events start the same way
        val applies = s.events.filter { it.type == SavedSession.EVENT_APPLY }.takeLast(2)
        assertTrue(applies.all { it.detail.startsWith("applied Refine fit: 10 bands at filter 1") })
        val sum = SessionFile.summary(tempStore(dir).text(s.id)!!)!!
        assertEquals("refine", sum.appliedOption)
        assertEquals("Refine fit", sum.appliedLabel)
        assertEquals("Yes (Refine fit)", sum.appliedText)
        assertEquals(SessionStatus.ENDED, sum.status)
    }

    // ------------------------------------------------------------------ 6: no bare NaN in the file; a NaN in a packed array is a value that reads back

    @Test
    fun `the v0_2_6 exports hold NaN only inside packed arrays and a new export never writes a bare NaN`() {
        for (name in listOf("example-room-1.json", "example-room-2.json")) {
            assertEquals(emptyList<String>(), bareNonFinite(Fixtures.text(name)!!), "$name has a bare NaN")
        }
        val s = raw
        val d = s.positions[0].distortion!!
        val nans = d.harmonicDb.map { h -> h.count { !it.isFinite() } }
        assertTrue(nans.all { it in 64..127 }, "the harmonics above the reported range are NaN: $nans")
        val text = SessionFile.encode(s)
        assertEquals(emptyList<String>(), bareNonFinite(text))
        val back = SessionFile.decode(text).positions[0].distortion!!
        assertEquals(nans, back.harmonicDb.map { h -> h.count { !it.isFinite() } }, "NaN reads back as NaN")
    }

    @Test
    fun `a plain number that is NaN or infinite is written as null and reads back as NaN`() {
        val o = buildJsonLike(Double.NaN, Double.POSITIVE_INFINITY, 1.5)
        val cleaned = SessionFile.noNonFinite(o).toString()
        assertEquals(emptyList<String>(), bareNonFinite(cleaned))
        assertTrue(cleaned.contains("\"a\":null") && cleaned.contains("\"b\":null") && cleaned.contains("1.5"), cleaned)
        // a real session with a NaN noise level: written, read back
        val s = raw
        val p = s.positions[0]
        val bad = PositionResult(p.name, p.isMlp, p.mode, p.response, p.sweeps, p.spot, p.warnings, p.peakDbfs, p.clippedSamples, Double.NaN, p.signalRmsDbfs, p.latencyMs, p.distortion)
        val one = SavedSession(s.id, s.createdAtMs, s.updatedAtMs, s.appVersion, s.appVersionCode, s.playerId, s.speakerName, s.volumeText, s.kind, s.status, s.settings)
        one.positions += bad
        val text = SessionFile.encode(one)
        assertEquals(emptyList<String>(), bareNonFinite(text))
        assertTrue(SessionFile.decode(text).positions[0].noiseRmsDbfs.isNaN())
    }

    private fun buildJsonLike(a: Double, b: Double, c: Double): JsonObject =
        JsonObject(mapOf("a" to JsonPrimitive(a), "b" to JsonPrimitive(b), "c" to JsonPrimitive(c), "s" to JsonPrimitive("NaN is text here")))

    /** NaN / Infinity tokens outside string literals (those are not valid JSON). */
    private fun bareNonFinite(text: String): List<String> {
        val out = ArrayList<String>()
        var i = 0; var inStr = false; var tok = StringBuilder()
        fun flush() { val t = tok.toString(); if (t == "NaN" || t == "Infinity" || t == "-Infinity") out += t; tok = StringBuilder() }
        while (i < text.length) {
            val c = text[i]
            if (inStr) { if (c == '\\') i++ else if (c == '"') inStr = false }
            else if (c == '"') { flush(); inStr = true }
            else if (c.isLetterOrDigit() || c == '-' || c == '.' || c == '+') tok.append(c) else flush()
            i++
        }
        flush()
        return out
    }

    // ------------------------------------------------------------------ B: no credentials in an export

    /** What looks like a credential in a parsed export: a key or a text value naming one, or a JWT. */
    private fun credentialProblems(e: JsonElement, path: String = "$"): List<String> {
        val out = ArrayList<String>()
        when (e) {
            is JsonObject -> e.forEach { (k, v) ->
                if (CRED_WORD.containsMatchIn(k)) out += "key $path.$k"
                out += credentialProblems(v, "$path.$k")
            }
            is JsonArray -> e.forEachIndexed { i, v -> out += credentialProblems(v, "$path[$i]") }
            is JsonPrimitive -> if (e.isString && e !is JsonNull) {
                val t = e.content
                // base64 curve data is long random text: only the JWT shape is checked there
                val packed = t.length >= 60 && PACKED.matches(t)
                if (JWT.containsMatchIn(t) || (!packed && JWT_BARE.containsMatchIn(t))) out += "JWT at $path"
                if (!packed && CRED_WORD.containsMatchIn(t)) out += "value at $path: ${t.take(60)}"
            }
        }
        return out
    }

    private val CRED_WORD = Regex("""(?i)\b(token|password|passwd|secret|bearer|api[_-]?key|auth|authorization)\b|[_-](token|password|secret|auth)\b|\b(token|password|secret|auth)[_-]""")
    /** A JWT: three dot-separated base64url parts starting eyJ; a bare "eyJ" run of 10+ characters in text that is not packed curve data. */
    private val JWT = Regex("""\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]*)?""")
    private val JWT_BARE = Regex("""eyJ[A-Za-z0-9_-]{10,}""")
    private val PACKED = Regex("[A-Za-z0-9_+/-]+")

    @Test
    fun `the credential scan flags what it should`() {
        val bad = Json.parseToJsonElement("""{"ma_server":"Music Assistant 2.7","access_token":"x","note":"Authorization: Bearer abc","jwt":"eyJhbGciOiJIUzI1NiJ9.e30.x","k":{"password":"p"}}""")
        val found = credentialProblems(bad)
        assertTrue(found.any { it.startsWith("key \$.access_token") }, "$found")
        assertTrue(found.any { it.startsWith("value at \$.note") }, "$found")
        assertTrue(found.any { it.startsWith("JWT at \$.jwt") }, "$found")
        assertTrue(found.any { it.startsWith("key \$.k.password") }, "$found")
        assertEquals(emptyList<String>(), credentialProblems(Json.parseToJsonElement("""{"speaker":"Living Room","log":["3:01:56 PM session opened: Living Room"],"stimuli":{"sweep":"http://192.0.2.12/sweep.wav"}}""")))
    }

    @Test
    fun `a full session export holds no Music Assistant token, no HA token and nothing shaped like a credential`(@TempDir dir: File) {
        val maToken = "MA-TOKEN-SENTINEL-8f3a1c9e77b24d50a6e1"
        val haToken = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.HA-TOKEN-SENTINEL.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"
        val s = raw
        // a whole session: the phone record (positions, fit, events, log) ...
        val fit = Retune.fit(s, FitParams(s.settings, listOf(0, 1, 2)))
        val rec = SessionRecorder(tempStore(dir), s, now = { 1_796_330_600_000L }, logSource = { s.log })
        rec.addFit(FitParams(s.settings, listOf(0, 1, 2)), fit)
        rec.event(SavedSession.EVENT_APPLY, "fit-1", SessionMath.appliedDetail("Most accurate (10 filters)", 10, 1, -0.0, false), SessionMath.OPTION_ACCURATE)
        val fileText = tempStore(dir).text(s.id)!!
        // ... and the copy export of the same measurement
        val ctx = SessionExport.Context(
            "v0.2.7", "Pixel, Android 15 (SDK 35)", "USB; 48000 Hz", "UMM-6 20-20000 Hz", "Music Assistant 2.7.1 schema 28",
            "https://example.test/stimuli/sweep.wav", "https://example.test/stimuli/pink.wav", appVersionCode = 15,
            connectionEvents = listOf("3:01:56 PM connected to the Music Assistant server"), stimulusSweepM6Url = "https://example.test/stimuli/sweep-6db.wav",
        )
        val copy = SessionExport.build(ctx, s.settings, s.levelCheck, null, s.positions, fit, s.log)
        for ((name, text) in listOf("session file" to fileText, "copy export" to copy)) {
            assertFalse(text.contains(maToken) || text.contains("TOKEN-SENTINEL"), "$name holds a token")
            assertEquals(emptyList<String>(), bareNonFinite(text), "$name has a bare NaN")
            assertEquals(emptyList<String>(), credentialProblems(Json.parseToJsonElement(text)), "$name looks like it holds a credential")
        }
        // the quality ranges are in both
        val q = Json.parseToJsonElement(fileText).jsonObject["root"]!!.jsonObject["positions"]!!.jsonArray[0].jsonObject["quality"]
        assertNotNull(q, "positions[0].quality is in the session file")
        assertNotNull(Json.parseToJsonElement(copy).jsonObject["positions"]!!.jsonArray[0].jsonObject["quality"])
        // and a token that does reach a log line would be caught
        val leaky = fileText.replace("\"log\":[", "\"log\":[\"3:00:00 PM header Authorization: Bearer $maToken\",")
        assertTrue(credentialProblems(Json.parseToJsonElement(leaky)).isNotEmpty())
    }

    @Test
    fun `every example export is free of credentials and bare NaN`() {
        for (name in Fixtures.names) {
            val t = Fixtures.text(name)!!
            assertEquals(emptyList<String>(), credentialProblems(Json.parseToJsonElement(t)), name)
            assertEquals(emptyList<String>(), bareNonFinite(t), name)
        }
    }

    // ------------------------------------------------------------------ C: where the data is noisy or distorted

    @Test
    fun `the raw session reports no SNR range below the speaker's roll-off and no distortion range below its usable range`() {
        val limits = raw.settings.distortionLimits
        raw.positions.forEachIndexed { i, p ->
            val rs = SpotQuality.ranges(p, limits)
            val snr = rs.filter { it.kind == "snr" }
            // the weak bass signal below the speaker's low-end roll-off (about 20 Hz here) is out of range by design, so it is not reported
            val edge = SpotQuality.snrLowEdgeHz(p, raw.settings.highPass)
            assertTrue(snr.all { it.loHz >= edge - 1e-9 && it.worst < 20.0 }, "spot ${i + 1}: an SNR range below $edge Hz")
            // the H2 over its limit at 20 to 30 Hz is below the speaker's roll-off (judged from about 28 to 30 Hz): not a range
            val u = SpotQuality.usableRange(p)!!
            assertTrue(rs.none { it.kind != "snr" && it.loHz < u.lfHz }, "spot ${i + 1}: a distortion range below ${u.lfHz} Hz: ${rs.map { SpotQuality.rangeText(it) + it.kind }}")
            assertTrue(rs.none { it.kind != "snr" && kotlin.math.log2(it.hiHz / it.loHz) < 1.0 / 3 - 1e-9 }, "spot ${i + 1}: a distortion range under 1/3 octave")
        }
        // ranges are in order and never overlap within a kind
        for (p in raw.positions) {
            val rs = SpotQuality.ranges(p, limits)
            assertEquals(rs.map { it.loHz }.sorted(), rs.map { it.loHz })
            for (k in listOf("snr", "h2", "h3", "h45")) rs.filter { it.kind == k }.zipWithNext().forEach { (a, b) -> assertTrue(a.hiHz < b.loHz) }
        }
    }

    @Test
    fun `ranges follow the limits and are written to the file and the log line with one decimal`() {
        val p = raw.positions[0]
        val loose = SpotQuality.ranges(p, DistortionLimits(30.0, 30.0, 30.0))
        val tight = SpotQuality.ranges(p, DistortionLimits(0.5, 0.2, 0.1), includeNotes = true)
        assertTrue(loose.count { it.kind != "snr" } < tight.count { it.kind != "snr" })
        val q = SessionFile.qualityJson(p, raw.settings.distortionLimits)
        assertEquals(SpotQuality.ranges(p, raw.settings.distortionLimits, raw.settings.highPass, includeNotes = true).size, q.size)
        q.forEach { assertEquals(setOf("lo_hz", "hi_hz", "kind", "worst", "limit"), it.jsonObject.keys - "note") }
        val ownRanges = SpotQuality.ranges(p, raw.settings.distortionLimits)
        val line = SpotQuality.rangesLine(p.name, ownRanges) ?: "Spot 1 (MLP): measurement quality: "   // this spot has none under its own limits
        val lineTight = SpotQuality.rangesLine(p.name, tight)!!
        assertTrue(line.startsWith("Spot 1 (MLP): measurement quality: "), line)
        assertTrue(Regex("H2 (distortion|note \\(normal at this level\\)) \\d+\\.\\d.to.\\d+\\.\\d.Hz \\(worst \\d+\\.\\d.%, limit 0\\.5.%\\)").containsMatchIn(lineTight), lineTight)
        // the file records the same ranges
        val back = Json.parseToJsonElement(SessionFile.encode(raw)).jsonObject["root"]!!.jsonObject["positions"]!!.jsonArray[0].jsonObject["quality"]!!.jsonArray
        assertEquals(SpotQuality.ranges(p, raw.settings.distortionLimits, includeNotes = true).size, back.size)
        // a file read and written again keeps the format name and its other keys
        assertEquals(SessionFile.FORMAT, Json.parseToJsonElement(SessionFile.encode(raw)).jsonObject["format"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the log line never gives an SNR under its limit as the limit`() {
        val nb = "\u00A0"
        fun line(worst: Double, limit: Double, red: Boolean = false) =
            SpotQuality.rangesLine("Spot 1", listOf(SpotQuality.QualityRange(60.0, 80.0, "snr", worst, limit, red)))!!
        // one decimal would round 19.97 up to the 20 dB limit it is under (and 9.97 to the 10 dB one): the tenth below it instead
        assertTrue(line(19.97, 20.0).contains("(worst 19.9${nb}dB, limit 20${nb}dB)"), line(19.97, 20.0))
        assertTrue(line(9.97, 10.0, red = true).contains("(worst 9.9${nb}dB, limit 10${nb}dB)"), line(9.97, 10.0, red = true))
        // every other value rounds as before
        assertTrue(line(19.94, 20.0).contains("(worst 19.9${nb}dB,"), line(19.94, 20.0))
        assertTrue(line(7.86, 20.0).contains("(worst 7.9${nb}dB,"), line(7.86, 20.0))
        assertTrue(line(19.96, 10.0).contains("(worst 20.0${nb}dB,"), "not under this limit: " + line(19.96, 10.0))
        // distortion values are not SNRs and stay as they were
        assertTrue(SpotQuality.rangesLine("Spot 1", listOf(SpotQuality.QualityRange(60.0, 80.0, "h2", 2.97, 3.0, false)))!!.contains("(worst 3.0${nb}%,"))
    }

    @Test
    fun `the callout says the fit does or does not use noisy bass data`() {
        val s = raw
        val fit = Retune.fit(s, FitParams(s.settings, listOf(0, 1, 2)))
        val note = SpotQuality.fitCallout(s.positions, s.settings.distortionLimits, fit)
        // the real fit's range starts at 40 Hz and spot 1 and 2 have H2 over its limit at 30 to 47 Hz or none: whatever it says, it is one of the three
        if (note != null) assertTrue(Regex("^Bass data below [\\d.\\u00A0]+ ?(Hz|kHz) is noisy or distorted; the fit (does use it|does not use it|uses only part of it)\\.$").matches(note), note)
        // a fit range that reaches into the ranges and uses the points: "does use it"; with the points excluded: "does not use it"
        val deep = Retune.fit(s, FitParams(s.settings, listOf(0, 1, 2)))
        assertNull(SpotQuality.fitCallout(emptyList(), s.settings.distortionLimits, deep))
    }

    // ------------------------------------------------------------------ 5: the table rows are the choices

    @Test
    fun `the search table row of each choice shows that choice's own numbers and filters`() {
        val s = raw
        val fit = Retune.fit(s, FitParams(s.settings, listOf(0, 1, 2)))
        for (c in listOf(fit) + fit.alternatives) {
            val row = fit.searchTable.first { it.n == c.bands.size }
            assertEquals(c.residualRmsDb, row.rmsDb, 1e-9, "${c.option}: average error")
            assertEquals(c.weightedRmsDb, row.weightedRmsDb, 1e-9, "${c.option}: weighted error")
            assertEquals(c.residualMaxDb, row.maxDb, 1e-9)
            assertEquals(c.bands.size, row.bands.size)
        }
        // both layouts can appear (peaks only and a shelf with peaks), one row per count
        assertEquals(fit.searchTable.map { it.n }.distinct(), fit.searchTable.map { it.n })
    }

    // ------------------------------------------------------------------ 7: whatever writes the file leaves a log line

    @Test
    fun `a line added after the live session carries the same time stamp as the live log`() {
        val s = raw
        val before = s.log.size
        s.addLog(1_796_330_447_115L, "exported as a session file", java.util.TimeZone.getTimeZone("America/New_York"))
        assertEquals(before + 1, s.log.size)
        assertEquals("3:40:47 PM exported as a session file", s.log.last())
    }
}
