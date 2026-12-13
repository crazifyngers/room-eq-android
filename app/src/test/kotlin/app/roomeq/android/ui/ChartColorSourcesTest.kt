package app.roomeq.android.ui

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Chart code gets every colour from [Pal]: no colour literals, no index into a colour array, in the files that draw charts, legends and chips. */
class ChartColorSourcesTest {
    private val root = File("src/main/kotlin/app/roomeq/android")
    /** Files that draw charts, legends, chips or build their series. */
    private val files = listOf("ui/CurveView.kt", "ui/ResultsScreen.kt", "ui/CurvesScreen.kt", "ui/CurveSheets.kt", "ui/ResultsView.kt", "SessionActivity.kt", "capture/RtaView.kt", "ui/Shell.kt")
    private val literal = Regex("Color\\.(rgb|argb|parseColor)\\(|\\bColor\\(|0x[0-9A-Fa-f]{6,8}\\b|\\.series\\[|pal\\.series|Color\\.(RED|GREEN|BLUE|YELLOW|CYAN|MAGENTA|GRAY|DKGRAY|LTGRAY)\\b")
    /** Allowed exceptions, per file: the ripple highlight grey and the white/black contrast picks and transparent fills, none of them a chart colour. */
    private val allowed = mapOf(
        "ui/ResultsScreen.kt" to listOf("Color.argb(50, 128, 128, 128)", "Color.argb(60, 128, 128, 128)"),   // ripple highlight of a tappable row
        "ui/Shell.kt" to listOf("Color.argb(50, 128, 128, 128)"),                                            // ripple highlight
    )

    @Test fun `no colour literal and no series index in chart, legend or chip code`() {
        assertTrue(root.exists(), "source folder not found from ${File(".").absolutePath}")
        val hits = ArrayList<String>()
        for (name in files) {
            val f = File(root, name)
            if (!f.exists()) continue
            f.readLines().forEachIndexed { n, line ->
                if (line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }) return@forEachIndexed
                var l = line
                for (ok in allowed[name].orEmpty()) l = l.replace(ok, "")
                literal.find(l)?.let { hits += "$name:${n + 1}: ${it.value}" }
            }
        }
        assertTrue(hits.isEmpty(), hits.joinToString("\n"))
    }

    @Test fun `Pal has no series array`() {
        val text = File(root, "ui/Widgets.kt").readText()
        assertTrue(!Regex("val series\\s*=").containsMatchIn(text), "Pal.series came back")
    }
}
