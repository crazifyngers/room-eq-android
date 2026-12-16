package app.roomeq.android.ui

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Chart code gets every colour from [Pal] or the design tokens: no colour literals, no index into a colour array. Every Kotlin file of the app is
 * scanned, so a new or renamed file is checked without anyone listing it; the only exceptions are the [Pal] definition, the two theme blocks of
 * the tokens and the exact strings of [allowed].
 */
class ChartColorSourcesTest {
    private val root = File("src/main/kotlin")
    private val literal = Regex("Color\\.(rgb|argb|parseColor)\\(|\\bColor\\(|0x[0-9A-Fa-f]{6,8}\\b|\\.series\\[|pal\\.series|Color\\.(RED|GREEN|BLUE|YELLOW|CYAN|MAGENTA|GRAY|DKGRAY|LTGRAY)\\b")

    /** The file that defines [Pal]; the colour values live in its `class Pal(` block (first line of the class up to the closing brace in column 0) and nowhere else. */
    private val palFile = "app/roomeq/android/ui/Widgets.kt"

    /** The design tokens: the theme colours are written once, in its `val light = Scheme(` and `val dark = Scheme(` blocks (up to the line `    )`). */
    private val tokensFile = "app/roomeq/android/ui/kit/Tokens.kt"

    /**
     * Allowed exceptions, per file (path under src/main/kotlin), as exact strings that are cut out of a line before it is checked. Each entry needs a one-line
     * reason; a path or string that no longer exists fails the test, so an entry cannot outlive its code. None are needed today: the ripple grey is [Pal.ripple].
     */
    private val allowed: Map<String, List<String>> = mapOf()

    private fun kotlinFiles(): List<File> = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()
    private fun rel(f: File) = f.relativeTo(root).path.replace(File.separatorChar, '/')

    @Test fun `no colour literal and no series index in any main source file`() {
        assertTrue(root.exists(), "source folder not found from ${File(".").absolutePath}")
        val files = kotlinFiles().associateBy { rel(it) }
        assertTrue(files.size > 20, "the scan found only ${files.size} Kotlin files under ${root.absolutePath}")

        val problems = ArrayList<String>()
        if (palFile !in files) problems += "$palFile: the file that defines Pal does not exist (renamed? update palFile)"
        for ((path, strings) in allowed) {
            val f = files[path]
            if (f == null) { problems += "$path: named in the allow-list but does not exist (renamed or deleted? update or drop the entry)"; continue }
            val text = f.readText()
            for (s in strings) if (s !in text) problems += "$path: allow-list entry no longer occurs: $s"
        }

        var palStart = false; var palEnd = false; var schemes = 0
        for ((path, f) in files) {
            var inPal = false; var inScheme = false
            f.readLines().forEachIndexed { n, line ->
                if (path == palFile) {
                    if (line.startsWith("class Pal(")) { inPal = true; palStart = true }
                    if (inPal) { if (line == "}") { inPal = false; palEnd = true }; return@forEachIndexed }
                }
                if (path == tokensFile) {
                    if (line.startsWith("    val light = Scheme(") || line.startsWith("    val dark = Scheme(")) { inScheme = true; schemes++ }
                    if (inScheme) { if (line == "    )") inScheme = false; return@forEachIndexed }
                }
                if (line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }) return@forEachIndexed
                var l = line
                for (ok in allowed[path].orEmpty()) l = l.replace(ok, "")
                literal.find(l)?.let { problems += "$path:${n + 1}: colour literal or series index ${it.value}" }
            }
        }
        if (palFile in files && !(palStart && palEnd)) problems += "$palFile: the class Pal block was not found (start=$palStart, end=$palEnd)"
        if (tokensFile !in files) problems += "$tokensFile: the design tokens file does not exist (renamed? update tokensFile)"
        else if (schemes != 2) problems += "$tokensFile: expected the light and the dark Scheme blocks, found $schemes"
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test fun `Pal has no series array`() {
        val text = File(root, palFile).readText()
        assertTrue(!Regex("val series\\s*=").containsMatchIn(text), "Pal.series came back")
    }
}
