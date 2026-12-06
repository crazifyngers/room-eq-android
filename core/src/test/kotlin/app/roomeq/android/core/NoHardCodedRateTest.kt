package app.roomeq.android.core

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Standing rule: no sample rate is hard-coded. Every rate comes from the session (the speaker's rate, the microphone's rate, the file's
 * rate). This scans the main code of every module for a literal common sample rate (48000, 44100, 96000, 88200, 192000, with or without
 * underscores) in code lines and fails on a new one. Comments and test code are not scanned (a test passes its rate explicitly).
 *
 * The files allowed to carry one, each for a stated reason:
 *  - LegacyRate.kt: the labelled fallback for saved sessions that stored no rate (all measured at 48 kHz).
 *  - Stimuli.kt: the hosted folder's fixed 48 kHz test sounds and their v1 file names (an optional legacy path).
 *  - PlayerRates.kt: Music Assistant's own setting values ("48000", "96000"), the lossy-codec cap it applies, and the rate assumed
 *    when the speaker reports none.
 * To add a file here, say why in this comment.
 */
class NoHardCodedRateTest {
    private val allowed = setOf("LegacyRate.kt", "Stimuli.kt", "PlayerRates.kt")
    private val literal = Regex("""(?<![\w.])(?:48_?000|44_?100|96_?000|88_?200|192_?000)(?![\w])""")

    private fun root(): File {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, "settings.gradle.kts").exists()) d = d.parentFile
        return d ?: error("repository root not found from ${File("").absolutePath}")
    }

    private fun isComment(t: String) = t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")

    @Test fun noMainCodeCarriesALiteralSampleRateOutsideTheAllowedFiles() {
        val found = mutableListOf<String>()
        var scanned = 0
        for (module in root().listFiles { f -> f.isDirectory }!!) {
            val main = File(module, "src/main")
            if (!main.isDirectory) continue
            main.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name !in allowed }.forEach { f ->
                scanned++
                f.readLines().forEachIndexed { i, line ->
                    val code = line.substringBefore("//").trim().let { if (isComment(line.trim())) "" else it }
                    if (literal.containsMatchIn(code)) found += "${f.relativeTo(root())}:${i + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue(scanned > 20, "the scan found only $scanned files; is the working directory wrong?")
        assertTrue(found.isEmpty(), "hard-coded sample rate in main code (read it from the session, or see the allowed files above):\n" + found.joinToString("\n"))
    }

    @Test fun theScannerCatchesALiteral() {
        assertTrue(literal.containsMatchIn("val x = 48_000.0"))
        assertTrue(literal.containsMatchIn("foo(sampleRate = 44100)"))
        assertTrue(!literal.containsMatchIn("val bytes = 480000"))
        assertTrue(!literal.containsMatchIn("val x = 148000.0"))
    }
}
