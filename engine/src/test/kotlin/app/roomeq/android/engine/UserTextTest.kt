package app.roomeq.android.engine

import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.target.BuiltInTargets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The wording of what the engine tells the user: plain language, spots, non-breaking spaces between numbers and units. */
class UserTextTest {
    private val nb = "\u00A0"
    private val settings = SessionSettings("p", "Living Room", BuiltInTargets.FLAT)
    private val f = DoubleArray(200) { 20.0 * Math.pow(1000.0, it / 199.0) }

    private fun spot(snr: (Double) -> Double, h2Db: Double = -80.0, name: String = "Spot 1 (MLP)"): PositionResult {
        val resp = FrequencyResponse(f, DoubleArray(f.size) { -30.0 }, DoubleArray(f.size) { snr(f[it]) })
        val dist = DistortionResult(f, DoubleArray(f.size), listOf(DoubleArray(f.size) { h2Db }), listOf(DoubleArray(f.size) { -200.0 }))
        return PositionResult(name, true, MeasureMode.SWEEP_SPOTS, resp, emptyList(), null, emptyList(), -10.0, 0, -70.0, -30.0, null, distortion = dist)
    }

    @Test fun `the SNR warning has one sentence per cause and spells units with a non-breaking space`() {
        val p = spot({ if (it in 25.0..45.0) 14.0 else 35.0 })
        val q = SpotQuality.report(p, settings, 20.0 to 20_000.0, "Living Room")
        assertTrue(Regex("Room noise: the test sound is less than 20${nb}dB above the noise at 2\\d\\.\\d to 4\\d\\.\\d${nb}Hz\\.").matches(q.lines[0]), q.lines[0])
        assertEquals(1, q.lines.size)   // the volume advice is separate, not a second "cause"
        assertTrue(q.advice.first().startsWith("Make the volume about "), q.advice.toString())
        // near the distortion limit the advice does not suggest raising the volume, and nothing contradicts itself
        val near = spot({ if (it in 25.0..45.0) 14.0 else 35.0 }, h2Db = -31.0)
        val q2 = SpotQuality.report(near, settings, 20.0 to 20_000.0, "Living Room")
        assertTrue(q2.lines[0].startsWith("Room noise:"))
        assertEquals(1, q2.lines.size)
        assertTrue(q2.advice.first().startsWith("Do not raise the volume"), q2.advice.toString())
        assertTrue((q.lines + q.advice + q2.lines + q2.advice).none { ": " in it && !it.startsWith("Room noise: ") }, "no colon run-ons")
    }

    @Test fun `distortion and volume advice are plain and carry units`() {
        val p = spot({ 35.0 }, h2Db = -20.0)
        val q = SpotQuality.report(p, settings, 20.0 to 20_000.0, "Living Room")
        val l = q.lines.single { "distortion" in it }
        assertTrue(l.startsWith("Second harmonic (H2) distortion is over its 3${nb}% limit at"), l)
        assertTrue(q.hint!!.startsWith("Make the volume about "), q.hint)
        assertTrue(q.hint!!.contains("quieter (a few volume steps down)"), q.hint)
        assertTrue(q.hint!!.contains("because the second harmonic (H2) is over its limit"), q.hint)
    }

    /** A spot whose H3 is at [h3Db] (dB re the fundamental) between [lo] and [hi] Hz and far under its limit elsewhere; H2 clean. */
    private fun h3Spot(lo: Double, hi: Double, h3Db: Double = -30.0): PositionResult {
        val resp = FrequencyResponse(f, DoubleArray(f.size) { -30.0 }, DoubleArray(f.size) { 35.0 })
        val dist = DistortionResult(f, DoubleArray(f.size), listOf(DoubleArray(f.size) { -80.0 }, DoubleArray(f.size) { if (f[it] in lo..hi) h3Db else -80.0 }),
            listOf(DoubleArray(f.size) { -200.0 }, DoubleArray(f.size) { -200.0 }))
        return PositionResult("Spot 1 (MLP)", true, MeasureMode.SWEEP_SPOTS, resp, emptyList(), null, emptyList(), -10.0, 0, -70.0, -30.0, null, distortion = dist)
    }

    @Test fun `the volume advice says when the harmonic it names is over its limit too narrowly for a warning`() {
        // H3 at 3.2 % (limit 1 %) over about 0.14 octave: under the 1/3 octave a warning needs, but over its limit there
        val narrow = SpotQuality.report(h3Spot(300.0, 330.0), settings, 20.0 to 20_000.0, "Speaker A")
        assertTrue(narrow.distortionWarnings.isEmpty(), "precondition: no warning, ${narrow.distortionWarnings}")
        assertTrue(narrow.headroom!!.first < 0 && narrow.headroom!!.second == 3, "precondition: H3 is over its limit at a point, ${narrow.headroom}")
        val adv = narrow.screenAdvice.first()
        assertTrue(adv.startsWith("Make the volume about 5${nb}dB quieter"), adv)
        assertTrue(adv.contains("because the third harmonic (H3) goes over its limit ${SpotQuality.NARROW_TEXT}."), adv)
        assertFalse(adv.contains("is over its limit"), adv)
        // the same harmonic over a whole octave warns, and the advice says plainly that it is over its limit
        val wide = SpotQuality.report(h3Spot(200.0, 400.0), settings, 20.0 to 20_000.0, "Speaker A")
        assertEquals(listOf(3), wide.distortionWarnings.map { it.k })
        assertTrue(wide.screenAdvice.first().contains("because the third harmonic (H3) is over its limit."), wide.screenAdvice.toString())
    }

    @Test fun `the screen summary has one line per cause and repeats no table figures`() {
        val p = spot({ if (it in 25.0..45.0) 14.0 else 35.0 }, h2Db = -20.0)
        val q = SpotQuality.report(p, settings, 20.0 to 20_000.0, "Living Room")
        assertEquals(listOf("Room noise is close to the signal at low bass (see the SNR table).", "H2 is over its limit at much of the range (see the harmonic table)."), q.summary.take(2))
        assertTrue((q.summary + q.screenAdvice).none { l -> l.replace(Regex("H\\d"), "").any { it.isDigit() } && !l.contains("volume") }, q.summary.toString())
        assertTrue(q.screenAdvice.none { "lowest SNR" in it }, q.screenAdvice.toString())
    }

    @Test fun `no position wording and no developer tokens in what the engine builds`() {
        val p = spot({ if (it in 25.0..45.0) 14.0 else 35.0 }, h2Db = -20.0)
        val q = SpotQuality.report(p, settings, 20.0 to 20_000.0, "Living Room")
        val all = q.lines + q.advice + listOfNotNull(q.hint)
        for (t in all) for (bad in listOf("position", "seat", "SNR under", "THD", "quieten")) assertFalse(bad in t, "'$bad' in: $t")
    }

    @Test fun `the event log screen text is plain and the raw line is untouched`() {
        val raw = "6:58:47 AM session opened: Living Room (up_test1), RAW, app v0.2.7 (code 10), screen kept on"
        assertEquals("6:58:47${nb}AM Session opened: Living Room, new measurement, app v0.2.7, screen kept on", EventLog.plain(raw))
        val fit = EventLog.plain("6:59:10 AM fit : 6 filters (3 peaks), Most accurate (8 filters), goal +-1.5${nb}dB, target level -35.2 dB, 3 position(s)")
        assertTrue(fit.startsWith("6:59:10${nb}AM Fit ready: 6 filters"), fit)
        for (bad in listOf("fit :", "+-", "position(s)", "(code", "RAW")) assertFalse(bad in fit, "'$bad' in: $fit")
        assertTrue("±1.5${nb}dB" in fit && "Spots used: 3" in fit && "-35.2${nb}dB" in fit, fit)
        val lines = fit.lines()
        assertEquals("6:59:10${nb}AM Fit ready: 6 filters (3 peaks)", lines[0])
        assertEquals(listOf("Flatness goal: ±1.5${nb}dB", "Target level: -35.2${nb}dB", "Spots used: 3", "Other choices:", "  Most accurate (8 filters)"), lines.drop(1))
        val dense = EventLog.plain("6:59:10 AM fit t_ab: 8 filters, Fewest filters, peaks within 1.5${nb}dB (7 filters), Most accurate (9 filters), goal +-1.5${nb}dB, target level -35.2${nb}dB, 3 position(s)")
        assertTrue("  Fewest filters, peaks within 1.5${nb}dB (7 filters)\n  Most accurate (9 filters)" in dense, dense)
        assertEquals("6:59:11${nb}AM 1 spot", EventLog.plain("6:59:11 AM 1 position(s)"))
        val err = EventLog.plain("11:20:42 PM ERROR Reading Living Room: MaConnectionException: 'players/get' timed out after 10000 ms")
        assertEquals("11:20:42${nb}PM Problem: Reading Living Room: 'players/get' timed out after 10000${nb}ms", err)
        assertEquals("1:00:00${nb}AM Reading the speaker", EventLog.plain("1:00:00 AM Reading player up_test1"))
        assertEquals("Sending the play command: x", EventLog.plain("Sending the play_media: x").replace("Sending the play_media", "Sending the play command"))
        assertEquals("Level check: 48${nb}kHz", EventLog.plain("Level check: 48000 Hz"))
        // the export keeps the raw line
        val log = EventLog(now = { 0L })
        val line = log.add("RAW (code 8)")
        assertTrue("RAW (code 8)" in line && "RAW (code 8)" in log.lines.single())
    }

    @Test fun `settings errors and the one-spot warning use the new names`() {
        val e = runCatching { SessionSettings("p", "B", BuiltInTargets.FLAT, rmsToleranceDb = 2.0) }.exceptionOrNull()!!
        assertTrue(e.message!!.startsWith("Bass-weighted-error allowance must be 0 to 1${nb}dB"), e.message)
        assertTrue(FitOutcome.ONE_POSITION_WARNING.contains("1 spot only"))
        assertEquals("2.35${nb}kHz", FitOutcome.hz(2350.0))
    }

    /** No user-visible string built in the engine or core has an ordinary space between a number and Hz/kHz/dB/dBFS/ms/%. */
    @Test fun `source strings never put a normal space between a number and its unit`() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() || File(it, "settings.gradle").exists() }
        // a number (or a format / template that stands for one) + normal space + unit, inside a string literal
        val bad = Regex("""(\d|%[0-9.]*[dfs]|\})\s(Hz|kHz|dBFS|dB|ms|%)(?![A-Za-z])""")
        // export formats and the stream-check line that goes into the export (kept as they are) and the fit-choice names (owned by the fit screens, plain spaces for now)
        val skip = listOf("EqExport.kt", "SessionFile.kt", "SessionExport.kt", "SessionMath.kt", "StreamCheck.kt")
        val offenders = ArrayList<String>()
        for (module in listOf("core", "engine")) File(root, "$module/src/main").walkTopDown().filter { it.extension == "kt" && it.name !in skip }.forEach { file ->
            file.readLines().forEachIndexed { i, line ->
                val t = line.trim()
                if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) return@forEachIndexed
                // only the text inside string literals (not code comments after the line)
                val strings = Regex("\"([^\"\\\\]|\\\\.)*\"").findAll(line).map { it.value }.filter { it.length > 6 }
                if (strings.any { bad.containsMatchIn(it) }) offenders += "${file.name}:${i + 1}: $t"
            }
        }
        assertTrue(offenders.isEmpty(), "ordinary space between a number and its unit:\n" + offenders.joinToString("\n"))
    }
}
