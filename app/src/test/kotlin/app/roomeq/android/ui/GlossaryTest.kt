package app.roomeq.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * One glossary across every string the user can read (README, "Words the app uses"). A retired variant in a string literal of any module's
 * main source fails the build. Text outside `${}` templates counts; comments, identifiers and JSON keys are not strings a person reads.
 */
class GlossaryTest {
    private val literal = Regex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:[^\"\\\\\\n]|\\\\.)*\"")

    /** The retired variants, each with the word that replaces it. */
    private val retired: List<Pair<Regex, String>> = listOf(
        Regex("\\bMLP\\b") to "main spot",
        Regex("main seat", RegexOption.IGNORE_CASE) to "main spot",
        Regex("listening (position|spot)", RegexOption.IGNORE_CASE) to "main spot",
        Regex("\\bseats?\\b", RegexOption.IGNORE_CASE) to "spot",
        Regex("\\bpositions?\\b", RegexOption.IGNORE_CASE) to "spot",
        Regex("\\bon speaker\\b", RegexOption.IGNORE_CASE) to "Applied",
        Regex("plays now", RegexOption.IGNORE_CASE) to "Applied",
        Regex("level-match(?!ed)", RegexOption.IGNORE_CASE) to "level match",
        Regex("re-?match", RegexOption.IGNORE_CASE) to "Needs a level match",
        Regex("\\bABX\\b") to "blind test",
        Regex("\\b(Strict|Relaxed|Best)\\b") to "a plain description of the option",
        Regex("\\bbest\\b", RegexOption.IGNORE_CASE) to "the fit so far",
        Regex("(?<![-\\w])pass(es)? ?\\d|\\(pass ", RegexOption.IGNORE_CASE) to "refine pass (or round, for a level match)",
        Regex("cancel(l?ed)? (the )?fit|fit (was )?cancel(l?ed)", RegexOption.IGNORE_CASE) to "Stop / stopped",
        Regex("this app's EQ|this EQ\\b|apply correction", RegexOption.IGNORE_CASE) to "fit",
    )

    /**
     * Strings that must keep a retired spelling, with the reason: file name and the exact literal. The reader of an old saved session, an
     * event line or an export has to match the text older builds wrote, and a JSON key is data, not text a person reads.
     */
    private val allowed: Set<Pair<String, String>> = setOf(
        "SpotNames.kt" to " (MLP)",                                   // legacy stored name of the main spot
        "CompareActivity.kt" to "rematch",                            // an intent extra key
        "CurvesScreen.kt" to "best-so-far",                           // a view tag
        "SessionMath.kt" to "best",                                   // a stored fit-choice key
    )

    private fun sources(): List<File> = listOf("src/main", "../engine/src/main", "../core/src/main", "../ma-client/src/main")
        .map { File(it) }.filter { it.exists() }.flatMap { d -> d.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

    private fun isData(f: File, lit: String) = (f.name to lit.trim('"')) in allowed ||
        // the readers of older builds' step texts keep the old words next to the new ones
        (f.name == "StepChecklist.kt" && "EQ" in lit && lit.contains("this app's EQ", ignoreCase = true)) ||
        // the reader of event lines written before the rename keeps the old words
        (f.name == "EventLog.kt" && "position" in lit.lowercase()) ||
        // JSON keys, format ids and view tags: one lowercase token
        Regex("\"[a-z0-9]+(-[a-z0-9]+)*\"").matches(lit)

    @Test fun `no retired variant in any string the user can read`() {
        val files = sources()
        assertTrue(files.size > 50, "source folders not found from ${File(".").absolutePath}")
        val hits = ArrayList<String>()
        for (f in files) {
            val text = f.readText().lines().joinToString("\n") { l -> if (l.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }) "" else l }
            for (m in literal.findAll(text)) {
                val lit = m.value
                if (lit.startsWith("\"") && lit.length < 4) continue
                if (isData(f, lit)) continue
                // text outside ${...}; a template cut by a nested quote ends at its "${"
                val shown = lit.replace(Regex("\\$\\{[^}]*\\}"), " ").substringBefore("\${")
                for ((re, instead) in retired) re.find(shown)?.let { hits += "${f.path}: '${it.value}' (say: $instead) in ${lit.take(90)}" }
            }
        }
        assertTrue(hits.isEmpty(), "retired words:\n" + hits.joinToString("\n"))
    }

    @Test fun `the glossary is in the README and names each retired word`() {
        val readme = listOf("../README.md", "README.md").map { File(it) }.first { it.exists() }.readText()
        val section = readme.substringAfter("## Words the app uses").substringBefore("\n## ")
        for (w in listOf("main spot", "refine pass", "Applied", "level match", "blind test", "Stop", "MLP", "On speaker", "ABX")) assertTrue(w in section, "README glossary lacks '$w'")
    }

    @Test fun `the stored main spot name reads the same as a new one`() {
        val n = app.roomeq.android.engine.SpotNames
        assertEquals("Spot 1", n.plain("Spot 1 (MLP)")); assertEquals("Spot 1", n.plain("Spot 1" + n.MAIN_SUFFIX)); assertEquals("Spot 2", n.plain("Spot 2"))
        assertTrue(n.isMain("Spot 1 (MLP)") && n.isMain("Spot 1 (main spot)") && !n.isMain("Spot 2"))
    }
}
