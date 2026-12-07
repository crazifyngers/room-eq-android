package app.roomeq.android.engine

import app.roomeq.android.core.analysis.Distortion
import app.roomeq.android.core.analysis.DistortionResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/** Distortion rule 2 in the report, the quality ranges and the saved file (the rule itself is tested in core). */
class BassH2NoteTest {
    private val session = Fixtures.session("example-room-3.json")
    private val base: PositionResult? = session?.positions?.firstOrNull { it.distortion != null }
    private val settings = SessionSettings(playerId = "p", speakerName = "Speaker")

    /** The spot's own grid with H2 at [pct] % over 70-120 Hz (else 0.5 %) and everything else far below any limit. */
    private fun h2(pct: Double, lo: Double = 70.0, hi: Double = 120.0): DistortionResult {
        val f = base!!.distortion!!.freqHz; val n = f.size
        fun arr(v: (Double) -> Double) = DoubleArray(n) { v(f[it]) }
        return DistortionResult(f, DoubleArray(n), listOf(arr { DistortionResult.db(if (it in lo..hi) pct else 0.5) }) + List(3) { arr { -120.0 } }, List(4) { arr { -300.0 } })
    }

    private fun report(p: PositionResult) = SpotQuality.report(p, settings, 20.0 to 20_000.0, "Speaker")

    @Test fun `5_4 percent H2 in the bass is a note and never a warning, line or volume command`() {
        assumeTrue(base != null)
        val p = base!!.copy(distortion = h2(5.4))
        val r = report(p)
        assertTrue(r.distortionWarnings.isEmpty())
        assertEquals(1, r.distortionNotes.size)
        assertTrue(r.lines.none { it.contains("harmonic", true) || it.contains("distortion", true) }, r.lines.toString())
        assertTrue(r.headroom!!.first > 0)
        assertTrue(r.advice.none { it.contains("quieter") }, r.advice.toString())
        val text = SpotQuality.noteText(r.distortionNotes[0])
        assertTrue(text.startsWith("H2 up to 5.4"), text); assertTrue(text.contains("normal at this level and mostly inaudible"))
        // the quality ranges: a note range only when asked for, never in the warning ranges
        assertTrue(SpotQuality.ranges(p, settings.distortionLimits).none { it.kind == "h2" })
        val notes = SpotQuality.ranges(p, settings.distortionLimits, includeNotes = true).filter { it.kind == "h2" }
        assertTrue(notes.isNotEmpty() && notes.all { it.note })
        // the saved file writes it flagged as a note
        val q = SessionFile.qualityJson(p, settings.distortionLimits)
        assertTrue(q.any { it.jsonObject["kind"]!!.jsonPrimitive.content == "h2" && it.jsonObject["note"]!!.jsonPrimitive.content == "true" })
    }

    @Test fun `11 percent H2 in the bass warns and turns the volume down`() {
        assumeTrue(base != null)
        val p = base!!.copy(distortion = h2(11.0))
        val r = report(p)
        assertEquals(listOf(2), r.distortionWarnings.map { it.k }); assertTrue(r.distortionNotes.isEmpty())
        assertTrue(r.headroom!!.first < 0)
        assertTrue(r.advice.any { it.contains("quieter") }, r.advice.toString())
        assertTrue(SpotQuality.ranges(p, settings.distortionLimits).any { it.kind == "h2" && !it.note })
    }

    @Test fun `H2 that rises sharply with level warns, and the quiet sweep survives the saved file`() {
        assumeTrue(base != null && session != null)
        val p = base!!.copy(distortion = h2(5.0), quietDistortion = Distortion.h2Only(h2(1.5)))
        val r = report(p)
        assertEquals(1, r.distortionWarnings.size); assertTrue(r.distortionWarnings[0].risesWithLevel)
        assertTrue(r.lines.any { it.contains("rises sharply with level") }, r.lines.toString())
        assertTrue(r.distortionNotes.isEmpty())
        // without the quiet sweep the same H2 is a note
        assertTrue(report(base.copy(distortion = h2(5.0))).distortionWarnings.isEmpty())
        // saved and read again: the quiet H2 is kept, the rule version is written, and an old file reads as rule 1
        session!!.positions[0] = p
        val text = SessionFile.encode(session)
        assertEquals(Distortion.RULE_VERSION.toString(), Json.parseToJsonElement(text).jsonObject["distortion_rule"]!!.jsonPrimitive.content)
        val back = SessionFile.decode(text)
        assertNotNull(back.positions[0].quietDistortion)
        assertEquals(Distortion.RULE_VERSION, back.savedDistortionRule)
        assertEquals(1, report(back.positions[0]).distortionWarnings.size)
        val old = SessionFile.decode(text.replace("\"distortion_rule\":2,", ""))
        assertEquals(1, old.savedDistortionRule)
    }
}
