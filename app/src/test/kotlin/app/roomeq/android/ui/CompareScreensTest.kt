package app.roomeq.android.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.CompareActivity
import app.roomeq.android.HomeActivity
import app.roomeq.android.SafetyNotice
import app.roomeq.android.core.loudness.LevelMatch
import app.roomeq.android.engine.ComparisonMode
import app.roomeq.android.engine.ComparisonMusicText
import app.roomeq.android.engine.MusicKind
import app.roomeq.android.engine.MusicState
import app.roomeq.android.engine.NoMusicException
import app.roomeq.android.engine.SafetyResult
import org.junit.After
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.Executor

/** v0.4 Compare screens: hub states, the level-match dialogs, the A/B and blind screens, the safety notice. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CompareScreensTest {
    private val fx = CompareFixtures
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    @After fun clean() { SafetyNotice.take() }

    private fun compare(): CompareActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), CompareActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            .putExtra("player_id", "up_living").putExtra("name", "Living Room")
        return Robolectric.buildActivity(CompareActivity::class.java, i).setup().get().also { it.exec = Executor { r -> r.run() } }
    }

    private fun texts(v: View): List<String> = ShotKit.findAll(v, { it is TextView }).map { (it as TextView).text.toString() }
    private fun allText(v: View) = texts(v).joinToString("\n")
    /** The texts of the shell's header (title, then the line under it), without the arrow and the ⋯. */
    private fun headerTexts(a: CompareActivity): List<String> =
        ShotKit.findAll((a.shellView.root as android.view.ViewGroup).getChildAt(0), { it is TextView && it.visibility == View.VISIBLE && it.tag != "header-back" && it.tag != "header-menu" }).map { (it as TextView).text.toString() }
    private fun pickNames(sheetRoot: View, prefix: String): List<String> =
        ShotKit.findAll(sheetRoot, { (it.tag as? String)?.startsWith(prefix) == true }).sortedBy { (it.tag as String).removePrefix(prefix).toInt() }
            .map { row -> texts(row).first() }
    private fun buttons(v: View): List<Button> = ShotKit.findAll(v, { it is Button }).map { it as Button }
    private fun button(v: View, text: String) = buttons(v).first { it.text.toString() == text }
    private fun filled(b: Button) = b.background != null && b.typeface.isBold
    private fun latest(): AlertDialog = ShadowDialog.getLatestDialog() as AlertDialog

    // ---------------------------------------------------------------- hub

    @Test fun `hub matched says when, lists the set with gains and units, and Match levels is not the filled button`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val root = a.uiView.root; val t = allText(root)
        assertTrue(t, "Matched at 3:41\u00A0PM" in t)
        // the set with its gains is in the sheet of the level-match row, not on the page
        assertFalse(t, "Level match gain" in texts(root))
        val sheet = allText(a.hubViews!!.levelSheet().root); val sheetTexts = texts(a.hubViews!!.levelSheet().root)
        assertTrue(sheet, "Preset" in sheetTexts && "Level match gain" in sheetTexts)
        assertTrue(sheet, "-3.1\u00A0dB" in sheet && "-1.8\u00A0dB" in sheet && "0.0\u00A0dB" in sheet)
        assertTrue(sheet, "Uncorrected" in sheet && "B&K" in sheet && "Harman" in sheet)
        assertTrue(t, listOf("1. Level match", "2. A/B", "3. Blind test").all { it in t })
        assertTrue(t, "A\u00A0Uncorrected \u00b7 B\u00A0B&K" in t)
        assertTrue(button(root, "Match levels").isEnabled); assertFalse(filled(button(root, "Match levels")))
        assertTrue(filled(button(root, "Start A/B")))
        assertEquals("16\u00A0trials", (ShotKit.tagged(root, "trials-value") as TextView).text.toString())
    }

    @Test fun `hub needs re-match says so with the reason and offers the match as the filled button`() {
        val a = compare(); a.previewHub(fx.needsRematch(), fx.entries); settle()
        val root = a.uiView.root; val t = allText(root)
        assertTrue(t, "Needs a level match" in t)
        assertTrue(t, "Because a preset was added to the set (Harman)." in t)
        assertTrue(filled(button(root, "Match levels")))
        assertFalse(filled(button(root, "Start A/B")))
    }

    @Test fun `hub with one applied curve and no Uncorrected yet lists Uncorrected and can match and compare`() {
        val a = compare(); a.previewHub(fx.oneCurveHub(), fx.oneCurve); settle()
        val root = a.uiView.root; val t = allText(root)
        assertTrue(t, "Uncorrected" in t && "Harman" in t && "Apply a curve first" !in t)
        assertTrue(button(root, "Match levels").isEnabled)
        assertTrue(button(root, "Start A/B").isEnabled); assertTrue(button(root, "Start blind test").isEnabled)
        assertEquals(listOf("Uncorrected", "Harman"), pickNames(a.hubViews!!.presetsSheet().root, "pick-a-"))
        assertFalse(t, "only one curve" in t.lowercase())
    }

    @Test fun `hub with one applied curve and Uncorrected saved offers both in the pickers`() {
        val a = compare(); a.previewHub(fx.oneCurveMatchedHub(), fx.oneCurveSaved); settle()
        val root = a.uiView.root
        for (prefix in listOf("pick-a-", "pick-b-")) assertEquals(listOf("Uncorrected", "Harman"), pickNames(a.hubViews!!.presetsSheet().root, prefix))
        assertTrue(button(root, "Start A/B").isEnabled)
    }

    @Test fun `hub with no applied curve says to apply one and never calls Uncorrected a curve`() {
        val a = compare(); a.previewHub(fx.tooSmall(), listOf(fx.entries[0])); settle()
        val root = a.uiView.root; val t = allText(root)
        assertTrue(t, "Apply a curve first to compare it with Uncorrected." in t)
        assertFalse("the presets row is dead with one preset", ShotKit.tagged(root, "hub-presets")!!.isClickable)
        assertFalse(button(root, "Match levels").isEnabled)
        assertFalse(button(root, "Start A/B").isEnabled); assertFalse(button(root, "Start blind test").isEnabled)
    }

    @Test fun `starting A-B on a set that needs a re-match offers the match first instead of skipping it`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A")); a.runnerFactory = { r }
        a.previewHub(fx.needsRematch(), fx.entries); settle()
        button(a.uiView.root, "Start A/B").performClick(); settle()
        val d = latest(); assertTrue(d.isShowing)
        assertTrue(allText(d.window!!.decorView), "Match levels first?" in allText(d.window!!.decorView))
        assertTrue(filled(d.getButton(AlertDialog.BUTTON_POSITIVE)))
        assertFalse("nothing started", r.calls.contains("start"))
    }

    @Test fun `the trial stepper starts at 16 and stays between 8 and 32`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val root = a.uiView.root; val value = ShotKit.tagged(root, "trials-value") as TextView
        repeat(30) { ShotKit.tagged(root, "trials-plus").performClick() }
        assertEquals("32\u00A0trials", value.text.toString())
        repeat(40) { ShotKit.tagged(root, "trials-minus").performClick() }
        assertEquals("8\u00A0trials", value.text.toString())
    }

    @Test fun `two different presets are needed`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A")); a.runnerFactory = { r }
        a.previewHub(fx.matched(), fx.entries); settle()
        a.beginComparison(1, 1, ComparisonMode.SIGHTED, 16); settle()
        assertFalse(r.calls.contains("start"))
    }

    @Test fun `the presets sheet keeps A and B different and the row shows both`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val v = a.hubViews!!
        assertEquals(0 to 1, v.picks())
        val sh = v.presetsSheet()
        ShotKit.tagged(sh.root, "pick-b-0")!!.performClick(); settle()   // B takes A's preset: A moves to the one B had
        assertEquals(1 to 0, v.picks())
        assertTrue(allText(a.uiView.root), "A\u00A0B&K \u00b7 B\u00A0Uncorrected" in allText(a.uiView.root))
        ShotKit.tagged(sh.root, "pick-a-2")!!.performClick(); settle()
        assertEquals(2 to 0, v.picks())
        assertTrue(v.picks().let { it.first != it.second })
        // the redrawn hub (after a run) keeps the pair
        a.showHub(); settle()
        assertEquals(2 to 0, a.hubViews!!.picks())
    }

    @Test fun `A-B starts with the presets picked in the sheet`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A")); a.runnerFactory = { r }
        a.previewHub(fx.matched(), fx.entries); settle()
        ShotKit.tagged(a.hubViews!!.presetsSheet().root, "pick-b-2")!!.performClick(); settle()
        button(a.uiView.root, "Start A/B").performClick(); settle()
        assertTrue(r.calls.toString(), r.calls.contains("start"))
    }

    @Test fun `the hub has no Back to the speaker button and its header carries the back arrow, the speaker and one menu`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val root = a.shellView.root
        assertNull("hub-close is gone", ShotKit.find(root) { it.tag == "hub-close" })
        assertTrue(buttons(root).none { it.text.toString().startsWith("Back to the speaker") })
        assertEquals(1, ShotKit.findAll(root, { it.tag == "header-menu" }).size)
        assertEquals(View.VISIBLE, ShotKit.tagged(root, "header-back").visibility)
        assertEquals(listOf("Living Room", "Compare presets"), headerTexts(a))
        assertFalse("the title is not repeated in the column", texts(a.uiView.root).any { it == "Compare presets" || it == "Living Room" })
    }

    @Test fun `the menu holds the level-match note and the restart note, once each, and the page holds neither`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val page = allText(a.uiView.root)
        assertFalse(page, CompareText.LEVEL_NOTE in page || CompareText.RESTART_NOTE in page)
        ShotKit.tagged(a.shellView.root, "header-menu")!!.performClick(); settle()
        val d = ShadowDialog.getLatestDialog()!!.window!!.decorView
        val t = allText(d)
        assertEquals(t, 1, Regex(Regex.escape(CompareText.LEVEL_NOTE)).findAll(t).count())
        assertEquals(t, 1, Regex(Regex.escape(CompareText.RESTART_NOTE)).findAll(t).count())
        assertEquals(1, ShotKit.findAll(d, { it.tag == "menu-level-note" }).size)
    }

    @Test fun `the hub is at most two screens long`() {
        for ((name, st) in listOf("matched" to fx.matched(), "needs re-match" to fx.needsRematch(), "one curve" to fx.oneCurveHub())) {
            val a = compare(); a.previewHub(st, fx.entries); settle()
            val dm = a.resources.displayMetrics
            val col = a.uiView.col
            col.measure(View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val dp = col.measuredHeight / dm.density
            assertTrue("hub '$name' is ${dp.toInt()} dp tall, over two screens of 915 dp", col.measuredHeight <= 2 * 915 * dm.density)
        }
    }

    // ---------------------------------------------------------------- level-match dialogs

    private fun plainUi(): Pair<Activity, Ui> { val a = Robolectric.buildActivity(Activity::class.java).setup().get(); return a to Ui(a) }

    @Test fun `the start dialog says what plays and Start is the filled button`() {
        val (_, ui) = plainUi()
        val d = CompareDialogs.matchStart(ui, MatchStartInfo("Living Room", 3, "35\u00A0%", createsUncorrected = true), {}, {})!!; settle()
        val t = allText(d.window!!.decorView)
        assertTrue(t, "pink noise" in t && "at the current volume, 35\u00A0%" in t && "confirmed" !in t && "audible" in t && "no Uncorrected preset yet" in t)
        assertEquals("Start", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertTrue(filled(d.getButton(AlertDialog.BUTTON_POSITIVE))); assertFalse(filled(d.getButton(AlertDialog.BUTTON_NEGATIVE)))
    }

    @Test fun `the start dialog without a known volume says the speaker's current volume`() {
        val (_, ui) = plainUi()
        val d = CompareDialogs.matchStart(ui, MatchStartInfo("Living Room", 3, "", createsUncorrected = false), {}, {})!!; settle()
        val t = allText(d.window!!.decorView)
        assertTrue(t, "at the speaker's current volume." in t && "confirmed" !in t)
    }

    @Test fun `the automatic re-match asks first with Start filled and Later plain`() {
        val (_, ui) = plainUi(); var later = 0
        val d = CompareDialogs.matchStart(ui, MatchStartInfo("Living Room", 3, "35\u00A0%", false, auto = true, reason = "a preset was added to the set (Harman)"), {}, { later++ })!!; settle()
        assertTrue(allText(d.window!!.decorView).contains("need to be matched again"))
        assertTrue(filled(d.getButton(AlertDialog.BUTTON_POSITIVE))); assertFalse(filled(d.getButton(AlertDialog.BUTTON_NEGATIVE)))
        assertEquals("Later", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertEquals(1, later)
    }

    @Test fun `the result dialog shows the summary and the table, Save is filled and Discard is not`() {
        val (_, ui) = plainUi(); var saved = 0; var discarded = 0
        val d = CompareDialogs.matchResult(ui, resultInfo(), { saved++ }, { discarded++ })!!; settle()
        val v = d.window!!.decorView; val t = allText(v)
        assertTrue(t, "Finished" in t && "Uncorrected -3.1 dB, B&K -1.8 dB, Harman 0.0 dB (reference)".replace(" dB", "\u00A0dB") in t.replace(" dB", "\u00A0dB"))
        assertTrue(t, listOf("Preset", "Level at 0 dB", "Gain", "Check").all { h -> texts(v).any { it.replace('\u00A0', ' ') == h } })
        assertTrue(t, "Repeat differed by" in t && "may be less exact" in t)
        assertTrue(filled(d.getButton(AlertDialog.BUTTON_POSITIVE))); assertFalse(filled(d.getButton(AlertDialog.BUTTON_NEGATIVE)))
        assertEquals("Save", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString()); assertEquals("Discard", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertEquals(0, saved); assertEquals(1, discarded)
    }

    @Test fun `a failed or stopped match says so in plain words and the repeat button is not filled`() {
        val (_, ui) = plainUi()
        val d = CompareDialogs.matchEnded(ui, stopped = false, message = "The volume of Living Room changed from 35 % to 40 %.", onTryAgain = {}, onClose = {})!!; settle()
        val t = allText(d.window!!.decorView)
        assertTrue(t, "Level match failed" in t && "changed from 35 % to 40 %" in t)
        val close = d.getButton(AlertDialog.BUTTON_POSITIVE); val again = d.getButton(AlertDialog.BUTTON_NEGATIVE)
        assertEquals("Close", close.text.toString()); assertTrue(filled(close)); assertEquals(DialogRole.EXPECTED, close.tag)
        assertEquals("Try again", again.text.toString()); assertFalse(filled(again)); assertEquals(DialogRole.ALTERNATIVE, again.tag)
        val s = CompareDialogs.matchEnded(ui, stopped = true, message = "The level match was stopped.", onTryAgain = {}, onClose = {})!!; settle()
        assertTrue(allText(s.window!!.decorView).contains("Level match stopped"))
    }

    // ---------------------------------------------------------------- blind

    @Test fun `the blind stop confirm has no filled button, Stop is red and Keep going is quiet`() {
        val (act, ui) = plainUi(); var stopped = 0; var kept = 0
        val d = CompareDialogs.blindStop(ui, { stopped++ }, { kept++ })!!; settle()
        val t = allText(d.window!!.decorView)
        assertTrue(t, "Stop the blind test?" in t && "The answers so far are kept on this phone with this speaker, and are added to its next saved session." in t && "in the session." !in t)
        assertEquals("Keep going", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString()); assertEquals(DialogRole.CANCEL, d.getButton(AlertDialog.BUTTON_NEGATIVE).tag)
        assertEquals("Stop", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString()); assertEquals(DialogRole.DESTRUCTIVE, d.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        assertEquals(Pal.of(act).danger, d.getButton(AlertDialog.BUTTON_POSITIVE).currentTextColor)
        assertFalse("no button is filled", filled(d.getButton(AlertDialog.BUTTON_NEGATIVE)) || DialogRole.EXPECTED == d.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertEquals(0, stopped); assertEquals(1, kept)
    }

    @Test fun `the blind screen has no preset name and no gain anywhere while it runs`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 3, trials = 16, answered = 2, text = "Trial 3 of 16 (2 answered)"))
        a.injectRunner(r, ComparisonMode.BLIND_ABX, "Uncorrected", "Harman"); settle()
        val t = allText(a.window.decorView)
        assertTrue(t, "Trial 3 of 16" in t)
        for (secret in fx.curves + fx.fullNames + listOf("req", "dB", "gain", "Gain", "Now playing", "Live")) assertFalse("'$secret' on the blind screen:\n$t", t.contains(secret))
        assertTrue(t, "Each switch restarts the song for a moment; this is how Music Assistant applies a sound change." in t)
        for (b in listOf("A", "B", "X")) assertTrue(button(a.uiView.root, b).minimumHeight >= 48 * RuntimeEnvironment.getApplication().resources.displayMetrics.density.toInt())
    }

    @Test fun `X is A and X is B work only after X was played, and nothing says whether an answer was right`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 1, trials = 16, answered = 0, ans = false))
        a.injectRunner(r, ComparisonMode.BLIND_ABX, "Uncorrected", "Harman"); settle()
        assertFalse(button(a.uiView.root, "X is A").isEnabled); assertFalse(button(a.uiView.root, "X is B").isEnabled)
        r.v = fx.view(ComparisonMode.BLIND_ABX, trial = 1, trials = 16, answered = 0, ans = true); a.refreshRun(); settle()
        assertTrue(button(a.uiView.root, "X is A").isEnabled)
        button(a.uiView.root, "X is A").performClick(); settle()
        assertEquals(listOf("answer:true"), r.calls)
        val t = allText(a.window.decorView)
        assertFalse(t, t.contains("Correct") || t.contains("Wrong") || t.contains("Right?") || t.contains("score", ignoreCase = true))
    }

    @Test fun `the Stop button of the blind test asks first and keeps the run going on Keep going`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 4, trials = 16, answered = 3))
        a.injectRunner(r, ComparisonMode.BLIND_ABX, "Uncorrected", "Harman"); settle()
        button(a.uiView.root, "Stop the blind test").performClick(); settle()
        val d = latest(); assertTrue(d.isShowing)
        assertFalse(r.calls.contains("stop"))
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertFalse(r.calls.contains("stop"))
    }

    @Test fun `the blind result shows score, plain-words chance, the trial table, Done filled and Run again plain`() {
        val a = compare()
        a.previewBlindResult(CompareText.blindResult(fx.outcome(12, 16), "Uncorrected", "Harman")); settle()
        val root = a.uiView.root; val t = allText(root)
        assertTrue(t, "12 of 16 trials right" in t)
        assertTrue(t, "about a 4% chance by luck, so the difference is probably audible" in t)
        assertTrue(t, listOf("Trial", "X was", "Your answer", "Right?").all { it in texts(root) })
        assertTrue(filled(button(root, "Done"))); assertFalse(filled(button(root, "Run again")))
        val b = compare(); b.previewBlindResult(CompareText.blindResult(fx.outcome(9, 16), "Uncorrected", "Harman")); settle()
        assertTrue(allText(b.uiView.root), "no better than guessing" in allText(b.uiView.root))
    }

    // ---------------------------------------------------------------- A/B: leaving always stops

    @Test fun `the A-B screen shows the live preset and the notes, and back stops and restores`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "B"))
        a.injectRunner(r, ComparisonMode.SIGHTED, "Uncorrected", "Harman"); settle()
        val t = allText(a.window.decorView)
        assertTrue(t, "Now playing: Harman" in t)
        assertTrue(t, "Each switch restarts the song for a moment; this is how Music Assistant applies a sound change." in t && "your own music" in t && "level match gain is on" in t)
        assertTrue(button(a.uiView.root, "Stop and restore").isEnabled)
        @Suppress("DEPRECATION") a.onBackPressed(); settle()
        assertEquals(1, r.calls.count { it == "stop" })
    }

    @Test fun `leaving the A-B screen through home or destroy ends the run`() {
        val i = Intent(RuntimeEnvironment.getApplication(), CompareActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "up_living").putExtra("name", "Living Room")
        val c = Robolectric.buildActivity(CompareActivity::class.java, i).setup(); val a = c.get(); a.exec = Executor { it.run() }
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A"))
        a.injectRunner(r, ComparisonMode.SIGHTED, "Uncorrected", "Harman"); settle()
        c.pause().stop(); settle()
        assertTrue(r.calls.toString(), r.calls.contains("close"))
        val c2 = Robolectric.buildActivity(CompareActivity::class.java, i).setup(); val a2 = c2.get(); a2.exec = Executor { it.run() }
        val r2 = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A"))
        a2.injectRunner(r2, ComparisonMode.SIGHTED, "Uncorrected", "Harman"); settle()
        c2.destroy(); settle()
        assertTrue(r2.calls.toString(), r2.calls.contains("close"))
    }

    // ---------------------------------------------------------------- A/B and blind use the speaker's own music

    private val song = MusicState(MusicKind.PLAYING, "Song One", "The Band", 5)

    @Test fun `A-B with music playing names it, has no Play button and says no test sound is played`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A", music = song))
        a.injectRunner(r, ComparisonMode.SIGHTED, "Uncorrected", "Harman"); settle()
        val t = allText(a.uiView.root)
        assertTrue(t, "Playing: Song One \u2013 The Band" in t && "No test sound is played" in t)
        assertTrue(buttons(a.uiView.root).none { it.text.toString() == "Play" })
        assertTrue(button(a.uiView.root, "A: Uncorrected").isEnabled)
    }

    @Test fun `A-B with a paused queue shows what is queued, switching waits, and Play resumes it`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, a = false, b = false, live = "A", music = MusicState(MusicKind.QUEUED, "Song One", "The Band", 5), canPlay = true))
        a.injectRunner(r, ComparisonMode.SIGHTED, "Uncorrected", "Harman"); settle()
        val root = a.uiView.root; val t = allText(root)
        assertTrue(t, "Queued on Living Room: Song One \u2013 The Band" in t && "nothing plays until you press play" in t.lowercase())
        assertFalse(button(root, "A: Uncorrected").isEnabled); assertFalse(button(root, "B: Harman").isEnabled)
        assertEquals("nothing played yet", emptyList<String>(), r.calls.filter { it == "play" })
        button(root, "Play").performClick(); settle()
        assertEquals(1, r.calls.count { it == "play" })
    }

    @Test fun `blind test with a paused queue also waits for Play`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 1, trials = 16, answered = 0, a = false, b = false, x = false, music = MusicState(MusicKind.QUEUED, "Song One", null, 5), canPlay = true))
        a.injectRunner(r, ComparisonMode.BLIND_ABX, "Uncorrected", "Harman"); settle()
        val root = a.uiView.root; val t = allText(root)
        assertTrue(t, "Queued on Living Room: Song One" in t)
        assertFalse(ShotKit.tagged(root, "blind-a")!!.isEnabled)
        button(root, "Play").performClick(); settle()
        assertEquals(1, r.calls.count { it == "play" })
    }

    @Test fun `an empty queue shows the message with no Play button and starts nothing`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED), startFails = NoMusicException(ComparisonMusicText.startSomeMusic("Living Room")))
        a.runnerFactory = { r }
        a.beginComparison(0, 2, ComparisonMode.SIGHTED, 16); settle()
        val root = a.uiView.root; val t = allText(root)
        assertTrue(t, "Start some music on Living Room in Music Assistant, then come back" in t)
        assertTrue(buttons(root).none { it.text.toString() == "Play" })
        assertTrue(buttons(root).any { it.text.toString() == "Check again" })
        assertEquals(listOf("start"), r.calls)
        button(root, "Back").performClick(); settle()
        assertEquals(listOf("Living Room", "Compare presets"), headerTexts(a))
    }

    // ---------------------------------------------------------------- safety notice

    @Test fun `the safety notice is shown once`() {
        val i = Intent(RuntimeEnvironment.getApplication(), HomeActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
        val a = Robolectric.buildActivity(HomeActivity::class.java, i).setup().get(); settle()
        assertNull(a.safetyDialog)
        SafetyNotice.post(SafetyResult.LEFT_ON_MESSAGE)
        a.showSafetyNotice(); settle()
        val d = a.safetyDialog; assertNotNull(d); assertTrue(d!!.isShowing)
        val t = allText(d.window!!.decorView)
        assertTrue(t, "Level match gain was left on after an interrupted comparison; switched it off" in t)
        assertTrue(filled(d.getButton(AlertDialog.BUTTON_POSITIVE)))
        d.dismiss()
        a.showSafetyNotice(); settle()
        assertTrue("not shown again", a.safetyDialog === d)
        assertFalse(SafetyNotice.waiting)
    }

    // ---------------------------------------------------------------- fixtures

    private fun resultInfo(): MatchResultInfo {
        val gains = listOf(-3.1, -1.8, 0.0)
        val summary = LevelMatch.summaryText(fx.curves, gains)
        val rows = fx.curves.mapIndexed { i, c ->
            MatchResultRow(c, app.roomeq.android.core.DisplayFmt.db(-20.0 - gains[i]), app.roomeq.android.core.DisplayFmt.db(gains[i]) + if (i == 2) " (reference)" else "", if (i == 1) "Repeat differed by ${app.roomeq.android.core.DisplayFmt.db(0.15)}" else "OK")
        }
        return MatchResultInfo(true, summary, "All presets are within 0.2\u00A0dB of each other.\nB&K: its two measurements differed by 0.2\u00A0dB; the result may be less exact.\nSave these gains into the presets? Nothing is written until you confirm.", rows, true)
    }
}
