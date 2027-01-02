package app.roomeq.android.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.view.View
import android.widget.ScrollView
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.CompareActivity
import app.roomeq.android.HomeActivity
import app.roomeq.android.MeterCalActivity
import app.roomeq.android.SafetyNotice
import app.roomeq.android.SessionActivity
import app.roomeq.android.SettingsActivity
import app.roomeq.android.SpeakerActivity
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.loudness.LevelMatch
import app.roomeq.android.engine.CaptureCutShortException
import app.roomeq.android.engine.ConditionCheck
import app.roomeq.android.engine.ConditionMismatch
import app.roomeq.android.engine.HighPassChainNeedsConfirmException
import app.roomeq.android.engine.LevelCheck
import app.roomeq.android.engine.LevelMatchUntrustworthyException
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeterCalMeasurement
import app.roomeq.android.engine.PlayConfirm
import app.roomeq.android.engine.PreflightResult
import app.roomeq.android.engine.QuietSpot
import app.roomeq.android.engine.RateCheck
import app.roomeq.android.engine.SafetyResult
import app.roomeq.android.engine.StreamCheck
import app.roomeq.android.engine.StreamCheckResult
import app.roomeq.android.engine.StreamResampledException
import app.roomeq.android.engine.StreamUnconfirmedException
import app.roomeq.android.engine.VolumeRules
import app.roomeq.android.engine.addRefinePass
import app.roomeq.android.engine.passesOf
import app.roomeq.android.engine.syncTree
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspSetup
import app.roomeq.android.ma.DspSnapshot
import app.roomeq.android.ma.NativeRate
import app.roomeq.android.ma.OurFingerprint
import app.roomeq.android.ma.SetupPlan
import app.roomeq.android.ma.UndoResult
import app.roomeq.android.ui.DialogRole.ALTERNATIVE
import app.roomeq.android.ui.DialogRole.CANCEL
import app.roomeq.android.ui.DialogRole.DESTRUCTIVE
import app.roomeq.android.ui.DialogRole.EXPECTED
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.Executor

/**
 * The gallery of every dialog of the app, light and dark, at phone size (412 x 915 dp, 420 dpi), each over the dimmed screen colour, into
 * build/screenshots/dialogs-roles/<light|dark>/NN-name.png (cwd = the app module dir). For each dialog the test
 *  (1) reaches it through the app's own code (see "How each dialog is reached"),
 *  (2) checks the buttons against a table: title, and for the positive / negative / neutral slot the label and the DialogRole (the role is the
 *      button's `tag`, set by Ui.roleDialog when the dialog is shown); a slot that is not in the table must not show a button,
 *  (3) checks the rules that hold for every dialog:
 *        - at most one EXPECTED (filled) button; at most one DESTRUCTIVE; 1 to 3 visible buttons, each carrying a DialogRole tag;
 *        - a dialog with a DESTRUCTIVE button has no EXPECTED button;
 *        - Run again / Try again / Retry / Keep anyway / Measure anyway / Apply anyway / Overwrite / Undo anyway (and Export details) are never EXPECTED;
 *        - the buttons of a Delete / Stop confirm (title starts with "Delete" or "Stop") are never EXPECTED;
 *        - left to right the roles never decrease in DialogRole.order: checked on the platform slots (neutral, negative, positive) and, when
 *          the buttons sit in one row, on their laid-out x positions (a stacked button bar is noted in _index.txt, not failed);
 *        - every visible button is at least 48 dp tall after layout;
 *  (4) checks how the button looks, read from the real view: EXPECTED = bold, `background` is a GradientDrawable whose `color` is pal.accent,
 *      text pal.onAccent; DESTRUCTIVE = bold, a GradientDrawable whose `color` is transparent (alpha 0, so neither pal.accent nor pal.danger
 *      as a fill), text pal.danger; CANCEL / ALTERNATIVE = no accent or danger fill, not bold, text pal.accent (a text button). (The red outline is not readable from a
 *      GradientDrawable: it is not checked here.)
 *  (5) saves the PNG (also when a rule is broken, so the picture can be looked at).
 * One failing dialog never stops the others: every problem is collected, written to _failures.txt, and the test FAILS at the end if there is any.
 * _index.txt lists every dialog with OK / RULES BROKEN / FAILED, how it was reached and its buttons left to right; _notes.txt lists the dialogs
 * for which the real path failed and the replica stood in. Fixtures are neutral ("Living Room", "Speaker 2"); nothing reaches Music Assistant.
 *
 * How each dialog is reached ("app" = the app's own code builds the dialog; it is read back with ShadowDialog.getLatestDialog()):
 *  - app, internal / public entry point: Ui.showError, Ui.confirmFacts, Ui.runningDialog (the call site of "Checking the mic" is copied),
 *    Ui.run with a throwing job (the real failure path), SessionActivity.askStop / deleteSession / requestVolume / reenableDialog / onBackPressed /
 *    micResultFinished / micResultStopped / micResultFailed, MeasureTab.askDeleteSpot (a.measureTab), SpeakerActivity.askDelete,
 *    SettingsActivity.askForgetToken / previewCalImportError, CompareDialogs.*, MeterCalActivity.askReading, HomeActivity.showSafetyNotice,
 *    CurvesScreen.confirmDeleteCurve / confirmDeletePasses / confirmDeletePass (CurveSheets.kt; a CurvesScreen bound on a plain activity,
 *    the way CurvesScreenTest builds one: red Delete outline, quiet Keep, nothing filled).
 *  - app, private method called by reflection on the real Activity: SessionActivity.askChain / askResampled / askCompression /
 *    askMeasureAnyway / restoreCondition / newSessionWithOtherConditions, SettingsActivity.askSaveDump,
 *    MeterCalActivity.askClear / save / showStopped / showFailed / showDiscarded / start (with a no-op executor).
 *  - REPLICA (the dialog is built inside a lambda that needs a live Music Assistant, so the same Ui helper is called with the same literals):
 *    Play test sounds (x2), Overwrite the preset?, Turn on Music Assistant's DSP?, Undo? (Undo anyway), Save preset?, The speaker's other EQ
 *    changed. A replica also stands in when a real path throws (written to _notes.txt). Because a replica proves nothing about the app's code, the
 *    test also reads the app's source (src/main/kotlin/app/roomeq/android/...) and fails when a replica's literals (title, labels, roles) are no
 *    longer in it ("replica drift").
 */
@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class DialogRolesGalleryTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = gallery("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = gallery("dark")

    private val controllers = ArrayList<ActivityController<*>>()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    // ------------------------------------------------------------------ the table

    /** What a dialog must show: its [title] and, per platform slot, the label and role of the visible button (null: no button in that slot). */
    private class Expect(
        val title: String,
        val positive: Pair<String, DialogRole>? = null,
        val negative: Pair<String, DialogRole>? = null,
        val neutral: Pair<String, DialogRole>? = null,
    )

    /** A button that no dialog may ever show as the filled (EXPECTED) one: a repeat or a "do it anyway". */
    private val neverExpected = setOf("Run again", "Try again", "Retry", "Keep anyway", "Turn down 6\u00A0dB and measure again", "Measure anyway", "Apply anyway", "Overwrite", "Undo anyway", "Export details")

    // ------------------------------------------------------------------ activities

    private fun <A : Activity> build(cls: Class<A>, i: Intent?): A {
        val c = if (i == null) Robolectric.buildActivity(cls) else Robolectric.buildActivity(cls, i)
        controllers += c
        return c.setup().get().also { settle() }
    }

    private fun intentOf(cls: Class<*>) = Intent(RuntimeEnvironment.getApplication(), cls).putExtra(HomeActivity.EXTRA_PREVIEW, true)

    private fun plain(): Activity = build(Activity::class.java, null)
    private fun session(): SessionActivity = build(SessionActivity::class.java, intentOf(SessionActivity::class.java).putExtra("player_id", "up_living").putExtra("name", "Living Room").putExtra("kind", "RAW"))
    /** A speaker's page of a neutral speaker ([PAGE_ID], [PAGE_NAME]). */
    private fun speakerPage(): SpeakerActivity = build(SpeakerActivity::class.java, intentOf(SpeakerActivity::class.java).putExtra(SpeakerActivity.EXTRA_PLAYER, PAGE_ID).putExtra(SpeakerActivity.EXTRA_NAME, PAGE_NAME)).also { it.nowMs = { FakeSession.NOW } }
    private fun settings(): SettingsActivity = build(SettingsActivity::class.java, intentOf(SettingsActivity::class.java)).also { it.nowMs = { FakeSession.NOW } }
    private fun home(): HomeActivity = build(HomeActivity::class.java, intentOf(HomeActivity::class.java)).also { it.nowMs = { FakeSession.NOW } }
    private fun compare(): CompareActivity = build(CompareActivity::class.java, intentOf(CompareActivity::class.java).putExtra("player_id", "up_living").putExtra("name", "Living Room")).also {
        it.exec = Executor { r -> r.run() }
        it.previewHub(CompareFixtures.matched(), CompareFixtures.entries); settle()
    }
    private fun meterCal(): MeterCalActivity = build(MeterCalActivity::class.java, intentOf(MeterCalActivity::class.java).putExtra("player_id", "up_living").putExtra("name", "Living Room")).also {
        it.previewState("[USB] USB Measurement Mic (usb device, id 12)", "7001234", -25.014, null, "35 %"); settle()
    }

    private fun destroyAll() { controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear(); settle() }

    // ------------------------------------------------------------------ reflection and dialogs

    /** Calls the (private) method [name] with [args] on [target]; the method is found by name and argument count (a default argument counts: pass it). */
    private fun call(target: Any, name: String, vararg args: Any?): Any? {
        val m = target.javaClass.declaredMethods.firstOrNull { it.name == name && it.parameterCount == args.size }
            ?: error("no method $name with ${args.size} arguments on ${target.javaClass.simpleName}")
        m.isAccessible = true
        try { return m.invoke(target, *args) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val f = target.javaClass.getDeclaredField(name); f.isAccessible = true; f.set(target, value)
    }

    private fun latestDialog(): Dialog? = runCatching { ShadowDialog.getLatestDialog() }.getOrNull()

    /** Runs [block] and returns the dialog it opened (null when none was opened). */
    private fun opened(block: () -> Unit): Dialog? {
        val before = latestDialog()
        block(); settle()
        return latestDialog()?.takeIf { it !== before }
    }

    private fun dismissAll() {
        runCatching { ShadowDialog.getShownDialogs().toList().forEach { runCatching { it.dismiss() } } }
        settle()
    }

    /** Pumps the main looper (a job reports back from the worker thread through it) until [cond] holds or [ms] passed. */
    private fun waitFor(ms: Long = 15_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > end) return false
            Thread.sleep(25); settle()
        }
        return true
    }

    private val noop: () -> Unit = {}

    private fun norm(s: String) = s.replace('\u00A0', ' ').replace('\u202F', ' ').trim()

    /** The texts of the views that are visible (a GONE view hides its whole subtree), in tree order. */
    private fun visibleTexts(v: View, out: MutableList<String> = ArrayList()): List<String> {
        if (v.visibility != View.VISIBLE) return out
        if (v is TextView && v.text.isNotEmpty()) out += v.text.toString()
        if (v is ViewGroup) for (i in 0 until v.childCount) visibleTexts(v.getChildAt(i), out)
        return out
    }

    // ------------------------------------------------------------------ fixtures (neutral)

    private val speaker = "Living Room"
    private fun preflight() = PreflightResult(Fake.players()[1], "32", emptyList())
    private fun dspOffPlan() = SetupPlan(
        changed = true, dspWasOff = true,
        chain = listOf("high-pass 24 dB/oct Butterworth at 30\u00A0Hz (this app)", "parametric EQ with 5 bands (other EQ, kept)"),
        others = listOf("parametric EQ with 5 bands"),
    )
    /** Nothing to switch on or off: the chain question with the plain "Measure" button. */
    private fun checkChainPlan() = SetupPlan(changed = false, dspWasOff = false, chain = listOf("high-pass 24 dB/oct Butterworth at 30\u00A0Hz (this app)"), others = emptyList())

    private fun levelResultInfo(): MatchResultInfo {
        val names = listOf("Uncorrected", "B&K", "Harman"); val gains = listOf(-3.1, -1.8, 0.0)
        val rows = names.mapIndexed { i, c ->
            MatchResultRow(c, DisplayFmt.db(-20.0 - gains[i]), DisplayFmt.db(gains[i]) + if (i == 2) " (reference)" else "", if (i == 1) "Repeat differed by ${DisplayFmt.db(0.15)}" else "OK")
        }
        return MatchResultInfo(true, LevelMatch.summaryText(names, gains),
            "All presets are within 0.2\u00A0dB of each other.\nSave these gains into the presets? Nothing is written until you confirm.", rows, false,
            listOf(listOf("Uncorrected", DisplayFmt.dbSigned(0.0), DisplayFmt.dbSigned(0.0), "\u224871\u00A0dB\u00A0SPL"), listOf("B&K", DisplayFmt.dbSigned(-1.3), DisplayFmt.dbSigned(-1.6), "\u224870\u00A0dB\u00A0SPL"), listOf("Harman", DisplayFmt.dbSigned(-3.0), DisplayFmt.dbSigned(-2.7), "\u224868\u00A0dB\u00A0SPL")),
            "Change against Uncorrected", "USB Measurement Mic (USB)")
    }

    private fun refusalInfo() = RefusalInfo(LevelMatchUntrustworthyException.TITLE,
        CompareText.refusal(LevelMatchUntrustworthyException("Uncorrected", listOf())).message,
        listOf(listOf("Uncorrected", DisplayFmt.dbSigned(0.0), DisplayFmt.dbSigned(0.0)), listOf("B&K", DisplayFmt.dbSigned(-1.6), DisplayFmt.dbSigned(0.1)), listOf("Harman", DisplayFmt.dbSigned(-2.7), DisplayFmt.dbSigned(-0.1))),
        "Change against Uncorrected")

    // ---- the delete confirms of the EQ tab's curves (CurveSheets.kt): built by a CurvesScreen on a plain activity, as CurvesScreenTest does

    /** The CurvesScreen of the last [curvesActivity]. */
    private var curves: CurvesScreen? = null

    /**
     * A plain activity with a [CurvesScreen] bound to the saved test session (curve-1 is on the speaker). [passes]: curve-2 has two refine passes
     * (the newest one is [newestPass]).
     */
    private fun curvesActivity(passes: Boolean): Activity {
        val a = plain()
        val (s, out) = Fake.savedSession()
        s.syncTree()
        if (passes) {
            s.addRefinePass("curve-2", FakeSession.at(10, 5, 3), Fake.positions.take(2), appliedBands = out["fit-2"]!!.bands)
            s.addRefinePass("curve-2", FakeSession.at(10, 30, 3), Fake.positions.take(1), appliedBands = out["fit-2"]!!.bands)
        }
        val ui = Ui(a); val shell = Shell(a, ui)
        shell.header("Speaker A", "Session 2:05 PM", null)
        val screen = CurvesScreen(a, ui, shell)
        screen.bind(CurvesState(s, "Speaker A"), CurvesActions())
        curves = screen
        return a
    }
    private val newestPass: String get() = curves!!.session.passesOf("curve-2").last().id

    /** [d] (what the app opened) must also say [text] in its body: the table checks the title and the buttons, this the wording. */
    private fun saying(d: Dialog?, text: String): Dialog? {
        checkNotNull(d) { "the app showed no dialog" }
        check(visibleTexts(d.window!!.decorView).any { norm(it) == norm(text) }) { "the dialog does not say '$text': ${visibleTexts(d.window!!.decorView)}" }
        return d
    }

    private val goodLevel = LevelCheck(-71.4, -52.3, 0, 48000, emptyList())
    private val badLevel = LevelCheck(-38.0, -1.0, 12, 48000, listOf("x"))

    // ------------------------------------------------------------------ the gallery

    private inner class Gallery(val tag: String) {
        val out = File("build/screenshots/dialogs-roles/$tag").apply { deleteRecursively(); mkdirs() }
        /** Every broken rule, every dialog that could not be built, every replica drift: the test fails at the end when this is not empty. */
        val problems = ArrayList<String>()
        private val index = StringBuilder()
        private val notes = StringBuilder()
        /** One more look at a laid-out dialog (its step name, its decor view, its buttons); what it adds to [problems] counts for that dialog. */
        var alsoCheck: ((String, View, List<Seen>) -> Unit)? = null
        var n = 0; var ok = 0

        private fun why(e: Throwable) = "${e.javaClass.simpleName}: ${(e.message ?: "(no message)").lineSequence().first()}" +
            " @ " + e.stackTrace.take(3).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }

        /**
         * One dialog: [make] builds the screen, [real] opens the dialog through the app's code (null / a throw = it did not open), [replica] (optional)
         * stands in when [real] throws. [via] says in the index how the dialog is reached.
         */
        fun step(name: String, expect: Expect, make: () -> Activity, replica: ((Activity) -> Dialog?)? = null, via: String = "app", real: (Activity) -> Dialog?) {
            n++
            val base = "%02d-%s".format(n, name)
            var how = via
            try {
                val a = make()
                val d = try { real(a) ?: error("the app showed no dialog") } catch (e: Throwable) {
                    if (replica == null) throw e
                    notes.append("$base: real path failed (${why(e)}); replica used\n"); how = "replica (real path failed)"
                    dismissAll()
                    replica(a) ?: error("the replica showed no dialog")
                }
                val ad = d as? AlertDialog ?: error("the dialog is a ${d.javaClass.name}, not an AlertDialog")
                settle()   // the show listener (button tags and looks, the dialog surface) runs on the looper
                val dv = layoutDialog(a, ad)
                val seen = seenButtons(ad, dv)
                val before = problems.size
                alsoCheck?.invoke(base, dv, seen)
                problems += verify(base, a, dv, seen, expect)
                val found = problems.subList(before, problems.size).toList()
                if (found.isEmpty()) ok++
                index.append("$base ${if (found.isEmpty()) "OK" else "RULES BROKEN"} [$how] ${describe(seen)}\n")
                drawDialog(a, dv, File(out, "$base.png"))
                // CI keeps build/screenshots-*: the leave and DSP questions are looked at there
                if (name.startsWith("leave-") || name == "chain-dsp-off" || name == "turn-on-dsp")
                    File(out, "$base.png").copyTo(File("build/screenshots-0.5.2/$tag/$base.png"), overwrite = true)
            } catch (e: Throwable) {
                problems += "$base: could not be checked: ${why(e)}"; index.append("$base FAILED [$how]\n")
            } finally {
                runCatching { dismissAll() }; runCatching { destroyAll() }
            }
        }

        /** Each of [snippets] must still be in the app source [file]: a replica copies those literals. */
        fun replicaGuard(file: String, snippets: List<String>) {
            val f = File("src/main/kotlin/app/roomeq/android/$file")
            if (!f.isFile) { problems += "replica guard: ${f.path} not found (cwd ${File(".").absoluteFile.normalize()}); run the test from the app module dir"; return }
            val text = f.readText().replace(Regex("\\s+"), " ")
            snippets.filter { it.replace(Regex("\\s+"), " ") !in text }.forEach { problems += "replica drift: $file no longer contains `$it`; the gallery's replica of that dialog is stale" }
        }

        fun finish() {
            File(out, "_index.txt").writeText(index.toString())
            File(out, "_failures.txt").writeText(problems.joinToString("\n"))
            if (notes.isNotEmpty()) File(out, "_notes.txt").writeText(notes.toString())
            println("DialogRolesGallery[$tag]: $ok of $n dialogs clean, ${problems.size} problem(s); see ${out.path}/_failures.txt and _index.txt")
        }
    }

    // ------------------------------------------------------------------ looking at a dialog

    /** One visible platform button: the slot it sits in, its label, its role (the `tag`), and where it was laid out (x, y in the window). */
    private class Seen(val slot: String, val button: Button, val label: String, val role: DialogRole?, val x: Int, val y: Int)

    private fun origin(v: View, root: View): Pair<Int, Int> {
        var x = 0; var y = 0; var c: View? = v
        while (c != null && c !== root) { x += c.left; y += c.top; c = c.parent as? View }
        return x to y
    }

    /** The visible buttons, left to right as the platform places them: neutral, negative, positive. */
    private fun seenButtons(d: AlertDialog, root: View): List<Seen> =
        listOf(AlertDialog.BUTTON_NEUTRAL to "neutral", AlertDialog.BUTTON_NEGATIVE to "negative", AlertDialog.BUTTON_POSITIVE to "positive").mapNotNull { (which, slot) ->
            val b = d.getButton(which) ?: return@mapNotNull null
            if (b.visibility != View.VISIBLE) return@mapNotNull null
            val (x, y) = origin(b, root)
            Seen(slot, b, norm(b.text.toString()), b.tag as? DialogRole, x, y)
        }

    private fun describe(seen: List<Seen>): String =
        seen.joinToString(" | ") { "${it.label}[${it.role ?: "NO ROLE"}]" } + if (seen.size > 1 && seen.map { it.y }.distinct().size > 1) " (stacked)" else ""

    /** The fill colour of a button background that is a GradientDrawable (null: no such background or no colour). */
    private fun fillOf(b: Button): Int? = (b.background as? GradientDrawable)?.color?.defaultColor

    private fun verify(base: String, a: Activity, dv: View, seen: List<Seen>, e: Expect): List<String> {
        val p = ArrayList<String>()
        fun bad(m: String) { p += "$base: $m" }
        val pal = Pal.of(a)

        // which dialog is this: the first visible text is the title
        val title = visibleTexts(dv).firstOrNull()?.let(::norm) ?: ""
        if (title != norm(e.title)) bad("the title is '$title', expected '${norm(e.title)}'")

        // plain words: no exception class name or `Class: message` in anything visible (raw text belongs under a closed Details row)
        visibleTexts(dv).filter { Regex("""\b\w*(Exception|Error)\b""").containsMatchIn(it) }.forEach { bad("raw exception text is visible: '${it.take(80)}'") }

        // the table: label and role of every slot
        for ((slot, want) in listOf("neutral" to e.neutral, "negative" to e.negative, "positive" to e.positive)) {
            val got = seen.firstOrNull { it.slot == slot }
            when {
                want == null && got != null -> bad("the $slot slot shows '${got.label}' [${got.role}] but the table has no button there")
                want != null && got == null -> bad("the $slot slot shows no button, expected '${want.first}' [${want.second}]")
                want != null && got != null -> {
                    if (got.label != norm(want.first)) bad("the $slot button is '${got.label}', expected '${norm(want.first)}'")
                    if (got.role != want.second) bad("the $slot button '${got.label}' has role ${got.role}, expected ${want.second}")
                }
            }
        }

        // the rules of every dialog
        seen.filter { it.role == null }.forEach { bad("button '${it.label}' carries no DialogRole tag") }
        val roles = seen.mapNotNull { it.role }
        if (seen.isEmpty() || seen.size > 3) bad("${seen.size} visible buttons (a dialog has 1 to 3)")
        if (roles.count { it == EXPECTED } > 1) bad("more than one EXPECTED (filled) button")
        if (roles.count { it == DESTRUCTIVE } > 1) bad("more than one DESTRUCTIVE button")
        if (EXPECTED in roles && DESTRUCTIVE in roles) bad("a dialog with a DESTRUCTIVE button has an EXPECTED button")
        seen.filter { it.role == EXPECTED && it.label in neverExpected }.forEach { bad("'${it.label}' is EXPECTED (a repeat or a 'do it anyway' is never the filled button)") }
        if ((title.startsWith("Delete") || title.startsWith("Stop")) && EXPECTED in roles) bad("a '$title' confirm has an EXPECTED button")
        if (roles.zipWithNext().any { (l, r) -> l.order > r.order }) bad("left to right the slot roles are ${roles.joinToString(", ")}, not in DialogRole.order")
        if (seen.size > 1 && seen.map { it.y }.distinct().size == 1) {
            val byX = seen.sortedBy { it.x }.mapNotNull { it.role }
            if (byX.zipWithNext().any { (l, r) -> l.order > r.order }) bad("laid out left to right the roles are ${byX.joinToString(", ")}, not in DialogRole.order")
        }
        val min = a.dp(48)
        seen.filter { it.button.height < min }.forEach { bad("button '${it.label}' is ${it.button.height} px tall, less than 48 dp ($min px)") }

        // how each button looks (the app's rule: EXPECTED is the only filled button; DESTRUCTIVE is red text on a transparent fill, never filled)
        for (s in seen) {
            val role = s.role ?: continue
            val b = s.button; val fill = fillOf(b)
            when (role) {
                EXPECTED -> {
                    if (b.background !is GradientDrawable) bad("EXPECTED '${s.label}' has no GradientDrawable background (${b.background?.javaClass?.simpleName})")
                    else if (fill != pal.accent) bad("EXPECTED '${s.label}' is not filled with pal.accent (fill ${fill?.let { "#%08X".format(it) }})")
                    if (b.currentTextColor != pal.onAccent) bad("EXPECTED '${s.label}' text is not pal.onAccent")
                    if (!b.typeface.isBold) bad("EXPECTED '${s.label}' is not bold")
                }
                DESTRUCTIVE -> {
                    if (b.background !is GradientDrawable) bad("DESTRUCTIVE '${s.label}' has no GradientDrawable background (${b.background?.javaClass?.simpleName})")
                    else if (fill == null || Color.alpha(fill) != 0) bad("DESTRUCTIVE '${s.label}' is filled (fill ${fill?.let { "#%08X".format(it) }}); it must be transparent")
                    if (fill == pal.accent || fill == pal.danger) bad("DESTRUCTIVE '${s.label}' is filled with the accent or the danger colour")
                    if (b.currentTextColor != pal.danger) bad("DESTRUCTIVE '${s.label}' text is not pal.danger")
                    if (!b.typeface.isBold) bad("DESTRUCTIVE '${s.label}' is not bold")
                }
                CANCEL, ALTERNATIVE -> {
                    if (fill != null && Color.alpha(fill) != 0) bad("$role '${s.label}' has a fill (${"#%08X".format(fill)}); only EXPECTED is filled")
                    if (b.currentTextColor != pal.accent) bad("$role '${s.label}' text is not pal.accent (a quiet text button)")
                    if (b.typeface?.isBold == true) bad("$role '${s.label}' is bold; only EXPECTED and DESTRUCTIVE are")
                }
            }
        }
        return p
    }

    /** Measures and lays the dialog's window out as the shot shows it (90 % of the screen width, at most 90 % of its height); returns its decor view. */
    private fun layoutDialog(a: Activity, d: Dialog): View {
        val dm = a.resources.displayMetrics
        val dv = d.window!!.decorView
        dv.measure(MeasureSpec.makeMeasureSpec((dm.widthPixels * 0.9).toInt(), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec((dm.heightPixels * 0.9).toInt(), MeasureSpec.AT_MOST))
        dv.layout(0, 0, dv.measuredWidth, dv.measuredHeight)
        return dv
    }

    private fun drawDialog(a: Activity, dv: View, f: File) {
        val dm = a.resources.displayMetrics
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Pal.of(a).bg); c.drawColor(Color.argb(150, 0, 0, 0))
        c.translate(((dm.widthPixels - dv.measuredWidth) / 2).toFloat(), ((dm.heightPixels - dv.measuredHeight) / 2).toFloat()); dv.draw(c)
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()   // native memory: free it now
        assertTrue("${f.name} is empty", f.length() > 1000)
    }

    // ------------------------------------------------------------------ leaving a session (three ways, one question of three buttons)

    /** The speaker had this app's fit on, and a write since then switched it off: leaving asks. */
    private fun needsRestore(a: Activity) {
        val pid = "up_living"
        val on = Fake.dsp()
        val fit = (on["filters"] as JsonArray)[0] as JsonObject
        val was = DspSnapshot(pid, "before this session", 1L, on, OurFingerprint(pid, 0, DspEditor.hashOf(fit)), ownershipKnown = true)
        while (AppState.snapshots.pop(pid) != null) { }
        AppState.snapshots.push(DspSnapshot(pid, "disable ours", 2L, on, written = JsonObject(on + ("enabled" to JsonPrimitive(false)))))
        setField(a, "setupBefore", DspSetup(was, null))
    }

    private fun chainDspOffStep(g: Gallery) {
        g.step("chain-dsp-off", Expect(OtherEqText.chainTitle(dspOffPlan(), speaker), positive = OtherEqText.chainButton(dspOffPlan()) to EXPECTED, negative = "Cancel" to CANCEL), make = ::session, via = "app: SessionActivity.askChain") { a ->
            val s = a as SessionActivity
            call(s, "askChain", HighPassChainNeedsConfirmException(dspOffPlan(), speaker), noop); settle(); s.chainDialog
        }
    }

    private fun turnOnDspStep(g: Gallery) {
        g.step("turn-on-dsp", Expect("Turn on Music Assistant's DSP?", positive = "Cancel" to EXPECTED, negative = "Apply and turn them on" to ALTERNATIVE), make = ::session, via = "REPLICA: Ui.confirmOverwrite as in writeApply") { a ->
            opened { (a as SessionActivity).uiView.confirmOverwrite("Turn on Music Assistant's DSP?",
                "Music Assistant's DSP is off for this speaker. Applying turns it on, which also turns on: parametric EQ with 5 bands; tone control (bass +2 dB, treble 0 dB).",
                ok = "Apply and turn them on", cancel = "Cancel") {} }
        }
    }

    private fun leaveSteps(g: Gallery) {
        g.step("leave-the-session", Expect("Leave the session?", positive = "Put them back and leave" to EXPECTED, negative = "Leave as it is" to ALTERNATIVE, neutral = "Cancel" to CANCEL), make = ::session, via = "app: SessionActivity.onBackPressed") { a ->
            needsRestore(a)
            opened { a.onBackPressed() }
        }
        g.step("leave-the-session-header", Expect("Leave the session?", positive = "Put them back and leave" to EXPECTED, negative = "Leave as it is" to ALTERNATIVE, neutral = "Cancel" to CANCEL), make = ::session, via = "app: SessionActivity.leaveSession") { a ->
            needsRestore(a); opened { call(a, "leaveSession") }
        }
        g.step("leave-this-session-new-conditions", Expect("Leave this session?", positive = "Put them back and leave" to EXPECTED, negative = "Leave as it is" to ALTERNATIVE, neutral = "Cancel" to CANCEL), make = ::session, via = "app: SessionActivity.newSessionWithOtherConditions") { a ->
            needsRestore(a); opened { call(a, "newSessionWithOtherConditions") }
        }
    }

    @Test @Config(qualifiers = "w360dp-h640dp-notnight-xhdpi") fun leaveOnASmallScreen() = leaveFits("leave-small")
    @Test @Config(qualifiers = "w360dp-h640dp-notnight-xhdpi", fontScale = 2f) fun leaveWithVeryLargeText() = leaveFits("leave-very-large")
    @Test @Config(qualifiers = "w360dp-h640dp-night-xhdpi", fontScale = 2f) fun leaveWithVeryLargeTextDark() = leaveFits("leave-very-large-dark")

    private fun leaveFits(tag: String) = fits(tag) { leaveSteps(it) }

    @Test @Config(qualifiers = "w360dp-h640dp-notnight-xhdpi", fontScale = 2f) fun dspQuestionsWithVeryLargeText() = dspFits("dsp-very-large")
    @Test @Config(qualifiers = "w360dp-h640dp-night-xhdpi", fontScale = 2f) fun dspQuestionsWithVeryLargeTextDark() = dspFits("dsp-very-large-dark")

    private fun dspFits(tag: String) = fits(tag) { chainDspOffStep(it); turnOnDspStep(it) }

    /** [steps] at 360 dp: the roles as in the gallery, every button whole, unclipped and clear of the others, and no words cut that cannot be scrolled to. */
    private fun fits(tag: String, steps: (Gallery) -> Unit) {
        val g = Gallery(tag)
        g.alsoCheck = { base, dv, seen ->
            fun within(v: View): Rect { val (x, y) = origin(v, dv); return Rect(x, y, x + v.width, y + v.height) }
            for ((i, s) in seen.withIndex()) {
                val b = s.button; val mine = within(b)
                var up = b.parent as? View
                while (up != null) {   // the button bar sits in a ScrollView: a button out of its sight counts as clipped
                    if (!within(up).contains(mine)) g.problems += "$base: '${s.label}' $mine is cut off by ${up.javaClass.simpleName} ${within(up)}"
                    if (up === dv) break
                    up = up.parent as? View
                }
                val words = b.layout
                if (words.height > b.height - b.compoundPaddingTop - b.compoundPaddingBottom) g.problems += "$base: the words of '${s.label}' are cut in height"
                if ((0 until words.lineCount).any { words.getLineWidth(it) > b.width - b.compoundPaddingLeft - b.compoundPaddingRight + 1 || words.getEllipsisCount(it) > 0 })
                    g.problems += "$base: the words of '${s.label}' are cut in width"
                for (o in seen.drop(i + 1)) if (Rect.intersects(mine, within(o.button))) g.problems += "$base: '${s.label}' lies over '${o.label}'"
            }
            fun words(v: View) {
                if (v.visibility != View.VISIBLE || v is ScrollView) return
                if (v is TextView && v !is Button && v.text.isNotEmpty()) {
                    val mine = within(v)
                    if ((v.layout?.height ?: 0) > v.height) g.problems += "$base: words cut in height: '${v.text}'"
                    var up = v.parent as? View
                    while (up != null) {
                        if (!within(up).contains(mine)) { g.problems += "$base: '${v.text}' is cut off by ${up.javaClass.simpleName}"; break }
                        if (up === dv) break
                        up = up.parent as? View
                    }
                }
                if (v is ViewGroup) for (c in 0 until v.childCount) words(v.getChildAt(c))
            }
            words(dv)
        }
        try { steps(g) } finally { g.finish() }
        assertTrue("${g.problems.size} problem(s) in the $tag dialogs; see ${g.out.path}/_failures.txt:\n" + g.problems.joinToString("\n"), g.problems.isEmpty())
    }

    // ------------------------------------------------------------------ the dialogs

    private fun gallery(tag: String) {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        val g = Gallery(tag)
        try { galleryDialogs(g) } finally { g.finish() }
        assertTrue("${g.problems.size} problem(s) in the $tag dialog gallery (${g.ok} of ${g.n} dialogs clean); see ${g.out.path}/_failures.txt:\n" + g.problems.joinToString("\n"), g.problems.isEmpty())
    }

    private fun galleryDialogs(g: Gallery) {
        // ---- replicas must still match the app source
        g.replicaGuard("SessionActivity.kt", listOf(
            "ui.runningDialog(\"Checking the mic\",",
            "ui.confirm(PlayConfirm.title(speaker), PlayConfirm.message(speaker, pf, what, true), \"Play test sounds\")",
            "ui.confirm(PlayConfirm.title(speaker), PlayConfirm.message(speaker, pf, what, false), \"Play test sounds\")",
            "ui.confirmOverwrite(\"Overwrite the preset?\", \"A preset named \${existing.name} already exists on this speaker. Overwrite it?\")",
            "ui.confirmOverwrite(\"Turn on Music Assistant's DSP?\",",
            "ok = \"Apply and turn them on\", cancel = \"Cancel\")",
            "ui.confirm(\"Save preset?\",",
            "\"Save\") { go() }",
            "ui.roleDialog(\"The speaker's other EQ changed\",",
            "DialogButton(\"Measure again\", DialogRole.EXPECTED)",
            "DialogButton(\"Apply anyway\", DialogRole.ALTERNATIVE)",
        ))

        // ---- 1. the Ui helpers
        g.step("mic-check-running", Expect("Checking the mic", positive = "Stop" to CANCEL), make = ::plain, via = "app: Ui.runningDialog (call site copied)") { a ->
            Ui(a).runningDialog("Checking the mic", "Listening for ${Fmt.withUnit("3", "s")}. Stay quiet until this finishes.") {}
        }
        g.step("error-with-retry", Expect("Setting the volume of $speaker failed", positive = "Close" to EXPECTED, negative = "Retry" to ALTERNATIVE), make = ::plain, via = "app: Ui.showError") { a ->
            opened { Ui(a).showError("Setting the volume of $speaker failed", "$speaker did not change to 40\u00A0%. Music Assistant still reports 32\u00A0%. Set the volume in Music Assistant, then try again.", retry = noop) }
        }
        g.step("error-without-retry", Expect("Could not read the file", positive = "Close" to EXPECTED), make = ::plain, via = "app: Ui.showError") { a ->
            opened { Ui(a).showError("Could not read the file", "The file could not be read as a session. It may be damaged or from another app.") }
        }
        g.step("error-with-details", Expect("Setting the volume of $speaker failed", positive = "Close" to EXPECTED, negative = "Retry" to ALTERNATIVE), make = ::plain, via = "app: Ui.showError (Details closed)") { a ->
            opened { Ui(a).showError("Setting the volume of $speaker failed", "$speaker did not change to 40\u00A0%. Music Assistant still reports 32\u00A0%. Set the volume in Music Assistant, then try again.", retry = noop,
                details = "VolumeNotAppliedException: $speaker did not take 40\u00A0%: Music Assistant now reports 32\u00A0%.") }
        }
        g.step("error-from-ui-run", Expect("Reading $speaker failed", positive = "Close" to EXPECTED, negative = "Retry" to ALTERNATIVE), make = ::plain, via = "app: Ui.run with a job that throws") { a ->
            val ui = Ui(a)
            val before = latestDialog()
            ui.run<Unit>("Reading $speaker", { throw IllegalStateException("could not open the mic") }, retry = noop) { }
            waitFor { latestDialog() !== before }; settle()
            ui.shutdown()
            latestDialog()?.takeIf { it !== before }
        }
        g.step("confirm-facts-with-filters", Expect("Apply this fit to $speaker?", positive = "Apply" to EXPECTED, negative = "Cancel" to CANCEL), make = ::plain, via = "app: Ui.confirmFacts") { a ->
            Ui(a).confirmFacts("Apply this fit to $speaker?", listOf("Curve" to "Harman", "Filters" to "3", "Highest boost" to "+3.0\u00A0dB"),
                "Nothing plays. The filters replace this app's earlier EQ on $speaker.", "Apply", listOf("Peak 63 Hz, +3.0 dB, Q 4.2", "Peak 120 Hz, -4.5 dB, Q 3.1", "High shelf 9000 Hz, -1.5 dB")) {}
        }

        // ---- 2. the mic check
        g.step("mic-check-passed", Expect(Ui.Outcome.PASSED.title, positive = "Done" to EXPECTED, negative = "Run again" to ALTERNATIVE), make = ::session, via = "app: SessionActivity.micResultFinished") { a -> (a as SessionActivity).micResultFinished(goodLevel) }
        g.step("mic-check-problems", Expect(Ui.Outcome.PROBLEMS.title, positive = "Done" to EXPECTED, negative = "Run again" to ALTERNATIVE), make = ::session, via = "app: SessionActivity.micResultFinished") { a -> (a as SessionActivity).micResultFinished(badLevel) }
        g.step("mic-check-stopped", Expect(Ui.Outcome.STOPPED.title, positive = "Done" to EXPECTED, negative = "Run again" to ALTERNATIVE), make = ::session, via = "app: SessionActivity.micResultStopped") { a -> (a as SessionActivity).micResultStopped() }
        g.step("mic-check-failed", Expect(Ui.Outcome.FAILED.title, positive = "Done" to EXPECTED, negative = "Run again" to ALTERNATIVE), make = ::session, via = "app: SessionActivity.micResultFailed") { a ->
            (a as SessionActivity).micResultFailed("The phone could not open the microphone. Check that no other app is using it and that the mic is plugged in, then try again.", "IllegalStateException: could not open the mic")
        }

        // ---- 3. SessionActivity
        g.step("stop-measuring", Expect("Stop measuring?", positive = "Stop" to DESTRUCTIVE, negative = "Keep measuring" to CANCEL), make = ::session, via = "app: SessionActivity.askStop") { a ->
            (a as SessionActivity).let { it.previewMeasuring(true); settle(); it.askStop() }
        }
        g.step("delete-session-from-session", Expect("Delete this session?", positive = "Delete" to DESTRUCTIVE, negative = "Keep" to CANCEL), make = ::session, via = "app: SessionActivity.deleteSession") { a ->
            val s = a as SessionActivity
            s.previewSession(Fake.liveSession()); settle()
            opened { s.deleteSession() }
        }
        g.step("delete-session-from-speaker", Expect("Delete this session?", positive = "Delete" to DESTRUCTIVE, negative = "Keep" to CANCEL), make = ::speakerPage, via = "app: SpeakerActivity.askDelete") { a ->
            (a as SpeakerActivity).askDelete(FakeSession.summaries()[0])
        }
        g.step("session-import-error", Expect("Session file", positive = "Close" to EXPECTED), make = ::speakerPage, via = "app: SpeakerActivity.showImportError (Ui.showError with Details)") { a ->
            opened { (a as SpeakerActivity).showImportError("session-a.json", app.roomeq.android.engine.SessionFileException("This is not a session file (not valid JSON).")) }
        }

        // ---- 3b. deleting on the EQ tab (CurveSheets.kt): the red Delete is an outline (DESTRUCTIVE), Keep is quiet (CANCEL), nothing is filled
        g.step("delete-curve-not-applied", Expect(DELETE_CURVE_TITLE, positive = "Delete" to DESTRUCTIVE, negative = "Keep" to CANCEL), make = { curvesActivity(passes = false) }, via = "app: CurvesScreen.confirmDeleteCurve (curve not on the speaker)") { _ ->
            saying(opened { curves!!.confirmDeleteCurve("curve-2") }, DELETE_CURVE_TEXT)
        }
        g.step("delete-curve-applied", Expect(DELETE_CURVE_TITLE, positive = "Delete" to DESTRUCTIVE, negative = "Keep" to CANCEL), make = { curvesActivity(passes = false) }, via = "app: CurvesScreen.confirmDeleteCurve (curve on the speaker)") { _ ->
            saying(opened { curves!!.confirmDeleteCurve("curve-1") }, DELETE_CURVE_APPLIED)
        }
        g.step("delete-curve-and-passes", Expect("Delete its refine passes too?", positive = "Delete curve and 2 refine passes" to DESTRUCTIVE, negative = "Keep" to CANCEL), make = { curvesActivity(passes = true) }, via = "app: CurvesScreen.confirmDeletePasses (the second confirm of a curve with two passes)") { _ ->
            opened { curves!!.confirmDeletePasses("curve-2") }
        }
        g.step("delete-refine-pass", Expect("Delete this refine pass?", positive = "Delete refine pass" to DESTRUCTIVE, negative = "Keep" to CANCEL), make = { curvesActivity(passes = true) }, via = "app: CurvesScreen.confirmDeletePass (the newest pass)") { _ ->
            opened { curves!!.confirmDeletePass(newestPass) }
        }

        fun whatText(): String {
            val s = Fake.settings
            return "${s.sweepsPerSpot} sweeps of about ${Fmt.withUnit("7", "s")} per spot (each after ${Fmt.withUnit("3", "s")} of listening to the room), with a ${Fmt.withUnit((s.nudgePauseMs / 1000).toString(), "s")} pause to nudge the mic; " +
                "the first spot starts with three sweeps with the mic held still (the second the same again, the third ${Fmt.dbU(6.0)} quieter, same volume setting: compression check)"
        }
        g.step("play-test-sounds", Expect(PlayConfirm.title(speaker), positive = "Play test sounds" to EXPECTED, negative = "Cancel" to CANCEL), make = ::session, via = "REPLICA: Ui.confirm as in preflightThenMeasure") { a ->
            opened { (a as SessionActivity).uiView.confirm(PlayConfirm.title(speaker), PlayConfirm.message(speaker, preflight(), whatText(), true), "Play test sounds") {} }
        }
        g.step("play-test-sounds-refine", Expect(PlayConfirm.title(speaker), positive = "Play test sounds" to EXPECTED, negative = "Cancel" to CANCEL), make = ::session, via = "REPLICA: Ui.confirm as in preflightThenRefine") { a ->
            val what = "this curve's fit (Harman) is put on $speaker first, then every spot is measured again with it on: 3 sweeps per spot, no compression check"
            opened { (a as SessionActivity).uiView.confirm(PlayConfirm.title(speaker), PlayConfirm.message(speaker, preflight(), what, false), "Play test sounds") {} }
        }
        g.step("chain-other-eq-switch-off", Expect(OtherEqText.chainTitle(Fake.otherEqPlan, speaker), positive = OtherEqText.chainButton(Fake.otherEqPlan) to EXPECTED, negative = "Cancel" to CANCEL), make = ::session, via = "app: SessionActivity.askChain") { a ->
            val s = a as SessionActivity
            call(s, "askChain", HighPassChainNeedsConfirmException(Fake.otherEqPlan, speaker), noop); settle(); s.chainDialog
        }
        chainDspOffStep(g)
        g.step("chain-check", Expect(OtherEqText.chainTitle(checkChainPlan(), speaker), positive = OtherEqText.chainButton(checkChainPlan()) to EXPECTED, negative = "Cancel" to CANCEL), make = ::session, via = "app: SessionActivity.askChain") { a ->
            val s = a as SessionActivity
            call(s, "askChain", HighPassChainNeedsConfirmException(checkChainPlan(), speaker), noop); settle(); s.chainDialog
        }
        g.step("overwrite-preset", Expect("Overwrite the preset?", positive = "Cancel" to EXPECTED, negative = "Overwrite" to ALTERNATIVE), make = ::session, via = "REPLICA: Ui.confirmOverwrite as in applyNode / savePreset") { a ->
            opened { (a as SessionActivity).uiView.confirmOverwrite("Overwrite the preset?", "A preset named ${DspEditor.presetName(speaker, "Harman")} already exists on this speaker. Overwrite it?") {} }
        }
        turnOnDspStep(g)
        // SessionActivity.undo has no plain 'Undo?' question any more: the Undo button says what it restores, only the changed-speaker question below remains
        g.step("undo-live-changed", Expect("Undo?", positive = "Keep current settings" to EXPECTED, negative = "Undo anyway" to ALTERNATIVE), make = ::session, via = "app: UndoFlow.handle (the one helper of the start screen and the session)") { a ->
            opened { UndoFlow.handle((a as SessionActivity).uiView, UndoResult.LiveChanged("settings changed: input_gain"), undoForced = {}, onNothing = {}, onRestored = {}) }
        }
        // The speaker page's Undo is a bottom sheet (SpeakerActivity.undoSheet), not a dialog: it is checked in AppHomeSpeakerTest.
        g.step("save-preset", Expect("Save preset?", positive = "Save" to EXPECTED, negative = "Cancel" to CANCEL), make = ::session, via = "REPLICA: Ui.confirm as in savePreset") { a ->
            opened { (a as SessionActivity).uiView.confirm("Save preset?", "Saves $speaker's whole current sound-processing chain (with this app's fit on) as the Music Assistant preset \"${DspEditor.presetName(speaker, "Harman")}\".", "Save") {} }
        }
        g.step("switch-other-eq-back-on", Expect(OtherEqText.REENABLE_TITLE, positive = "Switch on" to EXPECTED, negative = "Cancel" to CANCEL), make = ::session, via = "app: SessionActivity.reenableDialog") { a ->
            (a as SessionActivity).reenableDialog(Fake.otherEqState.switchedOff)
        }
        g.step("restore-session-conditions", Expect("Restore the session's conditions?", positive = "Restore" to EXPECTED, negative = "Cancel" to CANCEL), replica = { a ->
            opened { (a as SessionActivity).uiView.confirm("Restore the session's conditions?", "The volume of $speaker is 45\u00A0% now; the session was measured at 32\u00A0%.\n\nSet the volume back to 32\u00A0%. Nothing plays.", "Restore") {} }
        }, make = ::session, via = "app: SessionActivity.restoreCondition") { a ->
            setField(a, "refineCheck", ConditionCheck(listOf(ConditionMismatch(ConditionMismatch.Kind.VOLUME, "The volume of $speaker is 45\u00A0% now; the session was measured at 32\u00A0%.", ConditionMismatch.Restore.Volume(32)))))
            setField(a, "refineCurve", "curve-1")
            opened { call(a, "restoreCondition", "VOLUME") }
        }
        leaveSteps(g)
        val bigJump = VolumeRules.question(speaker, 32.0, 80, null)!!
        g.step("change-volume-big-jump", Expect(bigJump.first, positive = "Set ${DisplayFmt.volume("80")}" to EXPECTED, negative = "Cancel" to CANCEL), replica = { a ->
            opened { (a as SessionActivity).uiView.confirm(bigJump.first, bigJump.second, "Set ${DisplayFmt.volume("80")}") {} }
        }, make = ::session, via = "app: SessionActivity.requestVolume") { a -> (a as SessionActivity).let { it.previewVolume(32.0); settle(); opened { it.requestVolume(80, tap = false) } } }
        val confirmedJump = VolumeRules.question(speaker, 32.0, 60, 32.0)!!
        g.step("change-volume-big-jump-confirmed-session", Expect(confirmedJump.first, positive = "Set ${DisplayFmt.volume("60")}" to EXPECTED, negative = "Cancel" to CANCEL), make = ::session, via = "REPLICA: Ui.confirm as in requestVolume (test sounds confirmed at 32 %, jump of 28)") { a ->
            opened { (a as SessionActivity).uiView.confirm(confirmedJump.first, confirmedJump.second, "Set ${DisplayFmt.volume("60")}") {} }
        }

        // ---- 4. Settings and HomeActivity
        g.step("heap-dump-save", Expect("Save the heap dump", positive = "Save" to EXPECTED, negative = "Cancel" to CANCEL), make = ::settings, via = "app: SettingsActivity.askSaveDump") { a -> opened { call(a, "askSaveDump") } }
        g.step("forget-token", Expect("Forget the token?", positive = "Forget token" to DESTRUCTIVE, negative = "Keep" to CANCEL), make = ::settings, via = "app: SettingsActivity.askForgetToken") { a -> (a as SettingsActivity).askForgetToken() }
        g.step("calibration-import-error", Expect("Not a calibration file", positive = "Close" to EXPECTED), make = ::settings, via = "app: SettingsActivity.previewCalImportError (Ui.showError with Details)") { a ->
            opened { (a as SettingsActivity).previewCalImportError() }
        }
        g.step("safety-notice", Expect(CompareText.SAFETY_TITLE, positive = "OK" to EXPECTED), make = ::home, via = "app: HomeActivity.showSafetyNotice") { a ->
            SafetyNotice.post(SafetyResult.LEFT_ON_MESSAGE); (a as HomeActivity).showSafetyNotice(); settle(); a.safetyDialog
        }

        // ---- 5. Compare: level match and blind test
        g.step("level-match-finished", Expect("Level match finished", positive = "Save" to EXPECTED, negative = "Discard" to CANCEL), make = ::compare, via = "app: CompareDialogs.matchResult") { a ->
            CompareDialogs.matchResult((a as CompareActivity).uiView, levelResultInfo(), {}, {})
        }
        g.step("level-match-refused", Expect("Level match stopped", positive = "Close" to EXPECTED, negative = "Try again" to ALTERNATIVE, neutral = CompareDialogs.EXPORT_DETAILS to ALTERNATIVE), make = ::compare, via = "app: CompareDialogs.matchRefused") { a ->
            CompareDialogs.matchRefused((a as CompareActivity).uiView, refusalInfo(), {}, {}, onExport = {})
        }
        g.step("level-match-stopped", Expect("Level match stopped", positive = "Close" to EXPECTED, negative = "Try again" to ALTERNATIVE), make = ::compare, via = "app: CompareDialogs.matchEnded") { a ->
            CompareDialogs.matchEnded((a as CompareActivity).uiView, stopped = true, message = "The level match was stopped.", onTryAgain = {}, onClose = {})
        }
        g.step("level-match-failed", Expect("Level match failed", positive = "Close" to EXPECTED, negative = "Try again" to ALTERNATIVE, neutral = CompareDialogs.EXPORT_DETAILS to ALTERNATIVE), make = ::compare, via = "app: CompareDialogs.matchEnded (export and Details)") { a ->
            CompareDialogs.matchEnded((a as CompareActivity).uiView, stopped = false, message = "The volume of $speaker changed from 35\u00A0% to 40\u00A0%.", onTryAgain = {}, onClose = {}, onExport = {},
                details = "LevelMatchVolumeMovedException: The volume of $speaker changed from 35\u00A0% to 40\u00A0% during the level match.")
        }
        g.step("level-match-stop-confirm", Expect("Stop the level match?", positive = "Stop" to DESTRUCTIVE, negative = "Keep going" to CANCEL), make = ::compare, via = "app: CompareDialogs.matchStop") { a ->
            CompareDialogs.matchStop((a as CompareActivity).uiView, {})
        }
        g.step("level-match-first", Expect("Match levels first?", positive = "Match levels" to EXPECTED, negative = "Cancel" to CANCEL), make = ::compare, via = "app: CompareDialogs.matchFirst") { a ->
            CompareDialogs.matchFirst((a as CompareActivity).uiView, {})
        }
        g.step("blind-test-stop-confirm", Expect("Stop the blind test?", positive = "Stop" to DESTRUCTIVE, negative = "Keep going" to CANCEL), make = ::compare, via = "app: CompareDialogs.blindStop") { a ->
            CompareDialogs.blindStop((a as CompareActivity).uiView, {})
        }
        listOf(
            Triple("compare-problem-gains-not-saved", "The gains were not saved", "Music Assistant did not accept the change to the presets. Nothing was changed on $speaker."),
            Triple("compare-problem-did-not-start", "The comparison did not start", "$speaker could not be switched to the first preset, so nothing was changed."),
            Triple("compare-problem-music-not-playing", "The music is not playing", "Press Play to resume the queue."),
            Triple("compare-problem-stopped", "The comparison stopped", "The comparison stopped because a step failed. The speaker is back as it was."),
        ).forEach { (name, title, msg) ->
            g.step(name, Expect(title, positive = "OK" to EXPECTED), make = ::compare, via = "app: CompareDialogs.problem (with Details)") { a ->
                CompareDialogs.problem((a as CompareActivity).uiView, title, msg, "MaConnectionException: 'players/get' timed out after 15000 ms")
            }
        }

        // ---- 6. SPL calibration (MeterCalActivity)
        g.step("spl-clear-calibration", Expect("Clear the calibration?", positive = "Clear" to DESTRUCTIVE, negative = "Keep it" to CANCEL), make = ::meterCal, via = "app: MeterCalActivity.askClear") { a -> opened { call(a, "askClear") } }
        g.step("spl-calibrating", Expect("Calibrating", positive = "Stop" to CANCEL), make = ::meterCal, via = "app: MeterCalActivity.start (no-op executor)") { a ->
            val m = a as MeterCalActivity
            m.exec = Executor { }   // the run itself never starts: only the running dialog is wanted
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO)
            setField(m, "volumeValue", 35.0)
            opened { call(m, "start") }
        }
        val meter = MeterCalMeasurement(-38.5, -70.0, -20.0, 0.4, 15.0)
        g.step("spl-meter-reading", Expect("Meter reading", positive = "Save" to EXPECTED, negative = "Discard" to CANCEL), make = ::meterCal, via = "app: MeterCalActivity.askReading") { a ->
            (a as MeterCalActivity).let { it.askReading(meter); settle(); it.dialog }
        }
        g.step("spl-calibration-finished", Expect("Calibration finished", positive = "Done" to EXPECTED, negative = "Calibrate again" to ALTERNATIVE), make = ::meterCal, via = "app: MeterCalActivity.save") { a -> opened { call(a, "save", meter, 74.0) } }
        g.step("spl-calibration-stopped", Expect("Calibration stopped", positive = "Close" to EXPECTED, negative = "Try again" to ALTERNATIVE), make = ::meterCal, via = "app: MeterCalActivity.showStopped") { a -> opened { call(a, "showStopped") } }
        g.step("spl-calibration-failed", Expect("Calibration failed", positive = "Close" to EXPECTED, negative = "Try again" to ALTERNATIVE), make = ::meterCal, via = "app: MeterCalActivity.showFailed (with Details)") { a ->
            opened { call(a, "showFailed", "The phone could not open the microphone. Check that no other app is using it and that the mic is plugged in, then try again.", "IllegalStateException: could not open the mic") }
        }
        g.step("spl-nothing-stored", Expect("Nothing stored", positive = "Done" to EXPECTED), make = ::meterCal, via = "app: MeterCalActivity.showDiscarded") { a -> opened { call(a, "showDiscarded") } }

        // ---- 7. the four ex-raw dialogs of SessionActivity
        val resampled = StreamResampledException("resampled", StreamCheckResult.unread("test://sound", "resampled"), RateCheck(48000, 44100, 44100, 44100, false, "flac"))
        g.step("resampled-test-sound-with-rate", Expect("Music Assistant resampled the test sound", positive = "Use ${NativeRate.khz(44100)}" to EXPECTED, negative = "Measure anyway" to ALTERNATIVE, neutral = "Stop" to CANCEL), make = ::session, via = "app: SessionActivity.askResampled (a rate is offered)") { a ->
            opened { call(a, "askResampled", "Spot 1 (MLP)", resampled, noop) }
        }
        val noRate = StreamResampledException("resampled", StreamCheckResult.unread("test://sound", "resampled"), RateCheck(48000, 44100, null, null, null, null))
        g.step("resampled-test-sound-no-rate", Expect("Music Assistant resampled the test sound", positive = "Stop" to EXPECTED, negative = "Measure anyway" to ALTERNATIVE), make = ::session, via = "app: SessionActivity.askResampled (no rate to offer: Stop is the safe default)") { a ->
            opened { call(a, "askResampled", "Spot 1 (MLP)", noRate, noop) }
        }
        g.step("spot-cut-short", Expect("The speaker stopped too early", positive = "Try again" to ALTERNATIVE, negative = "Stop" to CANCEL), make = ::session, via = "app: SessionActivity.askCutShort") { a ->
            opened { call(a, "askCutShort", "Spot 2", CaptureCutShortException(), null, noop) }
        }
        g.step("spot-much-quieter", Expect("A spot is much quieter", positive = "Measure again" to ALTERNATIVE, negative = "Keep" to CANCEL), make = ::session, via = "app: SessionActivity.askQuiet") { a ->
            opened { call(a, "askQuiet", QuietSpot("Spot 2", null, 12.0), "To measure it again, put the mic back where it was for this spot.", noop, noop) }
        }
        g.step("compression-found", Expect("$speaker compresses at this volume", positive = "Drop this spot" to EXPECTED, negative = "Turn down 6\u00A0dB and measure again" to ALTERNATIVE, neutral = "Keep anyway" to ALTERNATIVE), make = ::session, via = "app: SessionActivity.askCompression (volume known: three actions)") { a ->
            (a as SessionActivity).previewVolume(40.0); settle()
            opened { call(a, "askCompression", Fake.settings, "Spot 1 (MLP)", true, Fake.compressionVariants[1], noop) }
        }
        g.step("compression-found-volume-unknown", Expect("$speaker compresses at this volume", positive = "Drop this spot" to EXPECTED, negative = "Keep anyway" to ALTERNATIVE), make = ::session, via = "app: SessionActivity.askCompression (volume not read: two actions)") { a ->
            opened { call(a, "askCompression", Fake.settings, "Spot 1 (MLP)", true, Fake.compressionVariants[1], noop) }
        }
        g.step("delete-spot", Expect("Delete Spot 3?", positive = "Delete" to DESTRUCTIVE, negative = "Keep" to CANCEL), make = ::session, via = "app: MeasureTab.askDeleteSpot (from a spot's menu)") { a ->
            (a as SessionActivity).previewSession(Fake.liveSession()); settle(); a.measureTab.askDeleteSpot(a.sessionRecord!!.positions.last().spotId)
        }
        g.step("cant-confirm-eq", Expect("Can't confirm $speaker's EQ", positive = "Stop" to EXPECTED, negative = "Measure anyway" to ALTERNATIVE), make = ::session, via = "app: SessionActivity.askMeasureAnyway (with Details)") { a ->
            val e = StreamUnconfirmedException(StreamCheck.unconfirmedMessage(speaker, 3, MeasureKind.RAW, null), StreamCheckResult.unread("test://sound", "no audio_processing reported"))
            opened { call(a, "askMeasureAnyway", "Spot 1 (MLP)", e, noop) }
        }
        g.step("other-eq-changed", Expect("The speaker's other EQ changed", positive = "Measure again" to EXPECTED, negative = "Apply anyway" to ALTERNATIVE), make = ::session, via = "REPLICA: Ui.roleDialog as in applyNodeChecked (stale guard)") { a ->
            val ui = (a as SessionActivity).uiView
            opened {
                ui.roleDialog("The speaker's other EQ changed",
                    listOf(ui.dialogText("$speaker's other EQ changed since this measurement, so the result may be wrong. Measure again, or apply anyway.")),
                    listOf(DialogButton("Measure again", EXPECTED), DialogButton("Apply anyway", ALTERNATIVE)), details = "DSP input gain: 0 -> 3\n1 other filter(s) then, 2 now")
            }
        }
    }

    // ------------------------------------------------------------------ the Details expander and the plain words of a failed job

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the Details expander hides the raw text until its toggle is tapped`() {
        try {
            val a = plain()
            val raw = "VolumeNotAppliedException: Living Room did not take 40\u00A0%: Music Assistant now reports 32\u00A0%."
            val d = opened { Ui(a).showError("Setting the volume of $speaker failed", "Living Room did not change to 40\u00A0%. Set the volume in Music Assistant, then try again.", retry = noop, details = raw) }
            assertNotNull("the error dialog opened", d)
            val dv = d!!.window!!.decorView

            val toggle = ShotKit.find(dv) { it.tag == "details-toggle" } as? TextView
            val text = ShotKit.find(dv) { it.tag == "details-text" } as? TextView
            assertNotNull("the dialog has a view tagged 'details-toggle'", toggle)
            assertNotNull("the dialog has a view tagged 'details-text'", text)
            assertTrue("the toggle is a visible 'Details' row: ${toggle!!.text}", toggle.visibility == View.VISIBLE && toggle.text.toString().startsWith("Details"))
            // closed at the start: the raw text is there but hidden, and nothing visible shows it
            assertEquals(View.GONE, text!!.visibility)
            assertEquals(raw, text.text.toString())
            assertTrue("the raw text is not visible before the toggle is tapped: ${visibleTexts(dv)}", visibleTexts(dv).none { "VolumeNotAppliedException" in it })
            val closedLabel = toggle.text.toString()

            // tap: the raw text shows
            toggle.performClick(); settle()
            assertEquals(View.VISIBLE, text.visibility)
            assertEquals(raw, text.text.toString())
            assertTrue("the raw text is visible after the tap: ${visibleTexts(dv)}", raw in visibleTexts(dv))
            assertTrue("the toggle changes its arrow when open", toggle.text.toString() != closedLabel)

            // tap again: hidden again
            toggle.performClick(); settle()
            assertEquals(View.GONE, text.visibility)
            assertTrue(visibleTexts(dv).none { "VolumeNotAppliedException" in it })
            assertEquals(closedLabel, toggle.text.toString())

            // the plain words, the buttons and their roles are untouched by the expander
            val ad = d as AlertDialog
            assertEquals(EXPECTED, ad.getButton(AlertDialog.BUTTON_POSITIVE).tag)
            assertEquals("Close", ad.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
            assertEquals(ALTERNATIVE, ad.getButton(AlertDialog.BUTTON_NEGATIVE).tag)
            assertEquals("Retry", ad.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
            dismissAll()

            // without details there is no expander at all
            val d2 = opened { Ui(a).showError("Could not read the file", "The file could not be read as a session.") }
            assertNotNull(d2)
            assertNull("no toggle without details", ShotKit.find(d2!!.window!!.decorView) { it.tag == "details-toggle" })
            assertNull("no hidden text without details", ShotKit.find(d2.window!!.decorView) { it.tag == "details-text" })
        } finally { dismissAll(); destroyAll() }
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `a failed job shows plain words in the banner and the dialog and the raw exception only under Details`() {
        var ui: Ui? = null
        try {
            val a = plain()
            val u = Ui(a); ui = u
            val before = latestDialog()
            var retried = 0
            // the job fails on the worker thread; Ui.run reports on the main looper (banner, error dialog)
            u.run<Unit>("Reading $speaker", { throw IllegalStateException("could not open the mic") }, retry = { retried++ }) { }
            assertTrue("the failure reached the screen", waitFor { latestDialog() !== before && latestDialog()!!.isShowing })
            val d = latestDialog() as AlertDialog
            val dv = d.window!!.decorView

            // the raw text is: the exception class, and the engine's own sentence "could not open the mic" ("microphone" in the plain words is fine: \b)
            val rawSentence = Regex("could not open the mic\\b")
            fun assertNoRaw(where: String, shown: String) {
                assertFalse("$where shows the exception class: $shown", "IllegalStateException" in shown)
                assertFalse("$where shows the raw sentence: $shown", rawSentence.containsMatchIn(shown))
            }

            // the banner
            val banner = u.banner
            assertEquals(View.VISIBLE, banner.visibility)
            val bannerText = banner.text.toString()
            assertTrue("the banner says what failed: $bannerText", "Reading $speaker failed" in bannerText)
            assertNoRaw("the banner", bannerText)

            // the dialog body (everything visible, Details closed)
            val body = visibleTexts(dv).joinToString("\n")
            assertTrue("the dialog is titled for the step: $body", visibleTexts(dv).first() == "Reading $speaker failed")
            assertTrue("the dialog says it in plain words: $body", "The phone could not open the microphone" in body)
            assertNoRaw("the dialog body", body)

            // the raw text is under Details
            val toggle = ShotKit.find(dv) { it.tag == "details-toggle" }
            val text = ShotKit.find(dv) { it.tag == "details-text" } as? TextView
            assertNotNull("the dialog has a Details expander", toggle)
            assertNotNull(text)
            assertEquals(View.GONE, text!!.visibility)
            assertTrue("Details holds the class and the raw sentence: ${text.text}", "IllegalStateException" in text.text && "could not open the mic" in text.text)
            toggle!!.performClick(); settle()
            assertEquals(View.VISIBLE, text.visibility)
            assertTrue("after the tap the raw text is visible: ${visibleTexts(dv)}", visibleTexts(dv).any { "IllegalStateException: could not open the mic" in it })

            // Close is the expected button, Retry the quiet one and it retries
            assertEquals(EXPECTED, d.getButton(AlertDialog.BUTTON_POSITIVE).tag); assertEquals("Close", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
            assertEquals(ALTERNATIVE, d.getButton(AlertDialog.BUTTON_NEGATIVE).tag); assertEquals("Retry", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
            d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
            assertEquals(1, retried)
        } finally { runCatching { ui?.shutdown() }; dismissAll(); destroyAll() }
    }

    private companion object {
        /** The neutral speaker of the speaker-page steps. */
        const val PAGE_ID = "up_speaker_a"
        const val PAGE_NAME = "Speaker A"
    }
}
