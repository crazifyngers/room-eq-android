package app.roomeq.android.ui

import app.roomeq.android.engine.ApplyFlow
import app.roomeq.android.engine.StreamCheck
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/** v0.2.7 review leftovers: US spelling in every user-visible string, and the number formats / line-break glue. */
class LeftoversTest {
    private val NB = "\u00A0"

    private val british = Regex(
        "favour|\\bgrey|greyed|normalis|recognis|colour|behaviour|\\banalys(e|ed|es|ing)\\b|centre|cancelled|cancelling|optimis|organis|summaris|" +
            "initialis|digitis|visualis|licence|neighbour|honour|catalogue|whilst|programme",
        RegexOption.IGNORE_CASE,
    )
    private val literal = Regex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:[^\"\\\\\\n]|\\\\.)*\"")

    private fun sources(): List<File> = listOf("src/main", "../engine/src/main", "../core/src/main", "../ma-client/src/main")
        .map { File(it) }.filter { it.exists() }.flatMap { d -> d.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

    /** Strings, not identifiers or comments: a class called MeasurementCancelled stays; text a person reads is US spelling. */
    @Test fun `no British spelling in any user-visible string`() {
        val files = sources()
        assertTrue(files.size > 50, "source folders not found from ${File(".").absolutePath}")
        val hits = ArrayList<String>()
        for (f in files) {
            val text = f.readText().lines().joinToString("\n") { l -> if (l.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }) "" else l }
            for (m in literal.findAll(text)) {
                val lit = m.value
                if (lit.startsWith("\"") && lit.length < 4) continue
                // string templates hold code: only the text outside ${...} is read by people
                val shown = lit.replace(Regex("\\$\\{[^}]*\\}"), " ")
                british.find(shown)?.let { hits += "${f.path}: ${it.value} in ${lit.take(90)}" }
            }
        }
        assertTrue(hits.isEmpty(), hits.joinToString("\n"))
    }

    @Test fun `the apply refusal for an empty fit says nothing was changed on the speaker`() {
        assertEquals("No filters to apply; nothing was changed on the speaker.", ApplyFlow.check(emptyList(), 0.0, 48_000.0))
    }

    @Test fun `a raw sample rate is shown as kHz in the capture line and the stream check`() {
        assertEquals("USB mic; 48${NB}kHz PCM16; source MIC", FitText.captureLine("USB mic; 48000 Hz PCM16; source MIC"))
        assertEquals("44.1${NB}kHz", FitText.captureLine("44100 Hz"))
        assertEquals("no rate here, 120 Hz", FitText.captureLine("no rate here, 120 Hz"))   // 3 digits: a frequency, not a rate
        assertEquals("48${NB}kHz", app.roomeq.android.core.DisplayFmt.hz(48_000.0))
    }

    @Test fun `undo dates keep the time and AM or PM together`() {
        val ms = Calendar.getInstance(TimeZone.getTimeZone("America/New_York")).apply { clear(); set(2026, Calendar.DECEMBER, 3, 6, 58, 0) }.timeInMillis
        val old = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            val s = FitText.dateTime(ms)
            assertEquals("Dec 3, 2026, 6:58${NB}AM", s)
        } finally { TimeZone.setDefault(old) }
    }

    @Test fun `ranges and names that must not break across lines`() {
        assertEquals("100${NB}Hz${NB}to${NB}10${NB}kHz", Fmt.hzRange(100.0, 10000.0))
        assertEquals("10${NB}Hz${NB}to${NB}20${NB}kHz", app.roomeq.android.core.DisplayFmt.hzRange(10.0, 20000.0))
    }

    @Test fun `MLP has one definition`() {
        assertTrue(FitText.MLP_DEFINITION.startsWith("The main spot is where you usually listen"))
        assertTrue(FitText.MLP_DEFINITION.contains("Favor the main spot"))
    }
}
