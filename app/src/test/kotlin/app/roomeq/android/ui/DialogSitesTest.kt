package app.roomeq.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A guard on [DialogRolesGalleryTest]: that test opens a hand-written list of dialogs, so a dialog added to the app is not in it unless
 * somebody adds it. This one reads the app source and fails when a dialog call site has no gallery step:
 *  - every call of `roleDialog`, `confirm`, `confirmFacts`, `confirmOverwrite`, `confirmDestructive`, `confirmChain`, `runningDialog`,
 *    `resultDialog` or `pickMany` outside Ui.kt whose title is a string literal must have that title (the text around any `$name`) in a
 *    gallery `Expect("...")`;
 *  - a call whose title is not a literal must be listed in [NON_LITERAL] with the gallery step that reaches it, and that step must exist;
 *  - no platform dialog is built anywhere except in the helper (Ui.kt) and the bottom sheet (Shell.kt).
 * `showError` is not listed: every error dialog is the same shape (Close filled, optional quiet Retry, Details), and the gallery opens
 * that shape through each of its paths. Bottom sheets have their own roles and are checked where they are built (Fit settings in
 * CurvesScreenTest; the delete sheets in StopConfirmTest and ExportAndDeleteUiTest).
 * The delete confirms of the EQ tab (CurveSheets.kt) are such call sites: the curve's title is a constant and the passes' title has a count in it, so
 * both are listed in [NON_LITERAL] with their gallery steps; "Delete this refine pass?" is a literal and has its Expect.
 * Run from the app module dir, like the gallery.
 */
class DialogSitesTest {
    private val main = File("src/main/kotlin/app/roomeq/android")
    private val gallery = File("src/test/kotlin/app/roomeq/android/ui/DialogRolesGalleryTest.kt")

    /** "file: first argument" -> the gallery step that opens it. */
    private val NON_LITERAL = mapOf(
        "UndoFlow.kt: CHANGED_TITLE" to "undo-live-changed",
        "SessionActivity.kt: q.first" to "change-volume-big-jump",
        "SessionActivity.kt: title" to "leave-the-session",
        "SessionActivity.kt: if (ok) Ui.Outcome.PASSED else Ui.Outcome.PROBLEMS" to "mic-check-passed",
        "SessionActivity.kt: PlayConfirm.title(speaker)" to "play-test-sounds",
        "SessionActivity.kt: t.chainTitle(plan, speaker)" to "chain-other-eq-switch-off",
        "SessionActivity.kt: t.REENABLE_TITLE" to "switch-other-eq-back-on",
        "CompareScreens.kt: CompareText.SAFETY_TITLE" to "safety-notice",
        "CompareScreens.kt: title" to "compare-problem-gains-not-saved",
        "CurveSheets.kt: DELETE_CURVE_TITLE" to "delete-curve-not-applied",
        "CurveSheets.kt: \"Delete its refine \${if (n == 1) \"pass\" else \"passes\"} too?\"" to "delete-curve-and-passes",
    )

    private val callNames = listOf("roleDialog", "confirm", "confirmFacts", "confirmOverwrite", "confirmDestructive", "confirmChain", "runningDialog", "resultDialog", "pickMany")
    private val call = Regex("""(?<![\w])(?:ui\.|Ui\(\w+\)\.)?\b(${callNames.joinToString("|")})\(\s*""")

    private class Site(val file: String, val line: Int, val name: String, val firstArg: String)

    private fun sourceFiles(): List<File> {
        assertTrue("run from the app module dir: ${main.absolutePath} not found", main.isDirectory)
        return main.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    /** The text of the first argument starting at [i]: up to the first comma or closing bracket outside brackets and strings. */
    private fun firstArg(t: String, i: Int): String {
        var depth = 0; var j = i; var inStr = false
        while (j < t.length) {
            val c = t[j]
            if (inStr) { if (c == '\\') { j += 2; continue }; if (c == '"') inStr = false }
            else when (c) {
                '"' -> inStr = true
                '(', '[', '{' -> depth++
                ')', ']', '}' -> { if (depth == 0) break; depth-- }
                ',' -> if (depth == 0) break
            }
            j++
        }
        return t.substring(i, j).trim()
    }

    private fun sites(): List<Site> = sourceFiles().filter { it.name != "Ui.kt" }.flatMap { f ->
        val t = f.readText()
        call.findAll(t).mapNotNull { m ->
            val lineStart = t.lastIndexOf('\n', m.range.first) + 1
            if (Regex("""\bfun\s""").containsMatchIn(t.substring(lineStart, m.range.first))) null   // a definition, not a call
            else Site(f.name, t.substring(0, m.range.first).count { it == '\n' } + 1, m.groupValues[1], firstArg(t, m.range.last + 1))
        }.toList()
    }

    private val literal = Regex(""""((?:[^"\\]|\\.)*)"""")
    private val pureLiteral = Regex("""(?:if \(.*?\) )?"(?:[^"\\]|\\.)*"(?: else "(?:[^"\\]|\\.)*")?""")

    /** The gallery's `Expect("title"` literals. */
    private fun galleryTitles(): List<String> = Regex("""Expect\("((?:[^"\\]|\\.)*)"""").findAll(gallery.readText()).map { it.groupValues[1] }.toList()
    private fun galleryText() = gallery.readText()
    private fun galleryStepNames(): List<String> = Regex("""g\.step\("([^"]*)"""").findAll(gallery.readText()).map { it.groupValues[1] }.toList()

    /** Does a gallery title fit the call site's title, with each `$name` / `${...}` standing for any text? */
    private fun fits(siteTitle: String, galleryTitle: String): Boolean {
        val parts = siteTitle.replace("\\'", "'").split(Regex("""\$\{[^}]*\}|\$\w+""")).map { Regex.escape(it) }
        return Regex("^" + parts.joinToString(".*") + "$").matches(galleryTitle.replace("\\'", "'"))
    }

    @Test fun `the scan finds the dialog call sites of the app`() {
        val s = sites()
        assertTrue("the scan found only ${s.size} dialog call sites; the pattern or the source path is wrong", s.size >= 35)
    }

    @Test fun `every dialog call site with a literal title has a gallery title`() {
        val titles = galleryTitles()
        val missing = ArrayList<String>()
        for (s in sites()) {
            if (!pureLiteral.matches(s.firstArg)) continue
            for (lit in literal.findAll(s.firstArg).map { it.groupValues[1] }) {
                if (titles.none { fits(lit, it) }) missing += "${s.file}:${s.line} ${s.name}(\"$lit\")"
            }
        }
        assertTrue("dialogs with no step in DialogRolesGalleryTest (add a g.step with Expect(\"<title>\" ...) for each):\n" + missing.joinToString("\n"), missing.isEmpty())
    }

    @Test fun `every CompareDialogs problem title is in the gallery`() {
        val problem = Regex("""CompareDialogs\.problem\(\s*\w+\s*,\s*("(?:[^"\\]|\\.)*")""")
        val text = galleryText()
        val found = sourceFiles().flatMap { f -> problem.findAll(f.readText()).map { f.name to it.groupValues[1] }.toList() }
        assertTrue("the scan found no CompareDialogs.problem calls", found.isNotEmpty())
        val missing = found.filter { (_, title) -> title !in text }.map { "${it.first}: ${it.second}" }
        assertTrue("CompareDialogs.problem titles with no gallery step:\n" + missing.joinToString("\n"), missing.isEmpty())
    }

    @Test fun `every dialog call site with a computed title is listed with a gallery step that exists`() {
        val steps = galleryStepNames()
        val computed = sites().filter { !pureLiteral.matches(it.firstArg) }
        val keys = computed.map { "${it.file}: ${it.firstArg}" }.toSet()
        val unlisted = keys - NON_LITERAL.keys
        assertTrue("dialog call sites with a computed title that NON_LITERAL does not list (add the gallery step that opens each):\n" + unlisted.joinToString("\n"), unlisted.isEmpty())
        val stale = NON_LITERAL.keys - keys
        assertTrue("NON_LITERAL lists call sites that no longer exist (remove them):\n" + stale.joinToString("\n"), stale.isEmpty())
        val noStep = NON_LITERAL.filter { (_, step) -> step !in steps && !galleryText().contains("\"$step\"") }
        assertTrue("NON_LITERAL names gallery steps that do not exist:\n" + noStep.entries.joinToString("\n") { "${it.key} -> ${it.value}" }, noStep.isEmpty())
    }

    @Test fun `no platform dialog is built outside the helper and the bottom sheet`() {
        val raw = Regex("""\bAlertDialog\.Builder\b|MaterialAlertDialogBuilder|\bandroid\.app\.Dialog\(|(?<![\w.])Dialog\(a[,)]""")
        val offenders = sourceFiles().filter { it.name != "Ui.kt" && it.name != "Shell.kt" }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, l -> if (raw.containsMatchIn(l)) "${f.name}:${i + 1}: ${l.trim()}" else null }
        }
        assertEquals("a dialog built by hand: use Ui.roleDialog so it gets the button roles:\n" + offenders.joinToString("\n"), emptyList<String>(), offenders)
    }
}
