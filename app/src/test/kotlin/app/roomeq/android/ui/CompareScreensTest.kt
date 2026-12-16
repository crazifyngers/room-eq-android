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
import app.roomeq.android.engine.MusicKind
import app.roomeq.android.engine.MusicState
import app.roomeq.android.engine.SafetyResult
import app.roomeq.android.ui.kit.KitButton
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

/**
 * Compare screens that AppCompareTest does not cover: the level-match dialogs and their roles, the sighted A/B screen and the speaker's own music,
 * the stop confirmations, leaving a run, and the safety notice. (The hub, the sheets, the blind trial and its result are in AppCompareTest.)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CompareScreensTest {
    private val fx = CompareFixtures
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    @After fun clean() { SafetyNotice.take() }

    private fun intent() = Intent(RuntimeEnvironment.getApplication(), CompareActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
        .putExtra("player_id", "up_speaker_a").putExtra("name", fx.SPEAKER)

    private fun compare(): CompareActivity = Robolectric.buildActivity(CompareActivity::class.java, intent()).setup().get().also { it.exec = Executor { r -> r.run() } }

    private fun texts(v: View): List<String> = ShotKit.findAll(v, { it is TextView }).map { (it as TextView).text.toString() }
    private fun allText(v: View) = texts(v).joinToString("\n")
    private fun tagged(a: CompareActivity, tag: String) = ShotKit.tagged(a.screenView.root, tag)
    private fun filled(b: Button) = b.background != null && b.typeface.isBold
    private fun latest(): AlertDialog = ShadowDialog.getLatestDialog() as AlertDialog
    private fun plainUi(): Pair<Activity, Ui> { val a = Robolectric.buildActivity(Activity::class.java).setup().get(); return a to Ui(a) }

    // ---------------------------------------------------------------- hub: starting a run

    @Test fun `starting A-B on a set that needs a level match offers the match first instead of skipping it`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A")); a.runnerFactory = { r }
        a.previewHub(fx.needsRematch(), fx.entries); settle()
        a.beginComparison(0, 1, ComparisonMode.SIGHTED, 16); settle()
        val d = latest(); assertTrue(d.isShowing)
        assertTrue(allText(d.window!!.decorView), "Match levels first?" in allText(d.window!!.decorView))
        assertTrue(filled(d.getButton(AlertDialog.BUTTON_POSITIVE)))
        assertFalse("nothing started", r.calls.contains("start"))
    }

    @Test fun `two different presets are needed`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A")); a.runnerFactory = { r }
        a.previewHub(fx.matched(), fx.entries); settle()
        a.beginComparison(1, 1, ComparisonMode.SIGHTED, 16); settle()
        assertFalse(r.calls.contains("start"))
    }

    @Test fun `A-B starts with the presets picked in the picker`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A")); a.runnerFactory = { r }
        a.previewHub(fx.matched(), fx.entries); settle()
        ShotKit.tagged(a.hubViews!!.pickSheet(true), "pick-b-2").performClick(); settle()
        tagged(a, "hub-ab-a").performClick(); settle()
        assertTrue(r.calls.toString(), r.calls.contains("start"))
    }

    @Test fun `the hub is at most two screens long`() {
        for ((name, st) in listOf("matched" to fx.matched(), "needs a level match" to fx.needsRematch(), "one curve" to fx.oneCurveHub())) {
            val a = compare(); a.previewHub(st, fx.entries); settle()
            val dm = a.resources.displayMetrics
            val col = a.screenView.content
            col.measure(View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            assertTrue("hub '$name' is ${(col.measuredHeight / dm.density).toInt()} dp tall, over two screens of 915 dp", col.measuredHeight <= 2 * 915 * dm.density)
        }
    }

    // ---------------------------------------------------------------- level-match dialogs

    @Test fun `the start dialog says what plays and Start is the filled button`() {
        val (_, ui) = plainUi()
        val d = CompareDialogs.matchStart(ui, MatchStartInfo(fx.SPEAKER, 3, "35\u00A0%", createsUncorrected = true), {}, {})!!; settle()
        val t = allText(d.window!!.decorView)
        assertTrue(t, "pink noise" in t && "at the current volume, 35\u00A0%" in t && "confirmed" !in t && "audible" in t && "no Uncorrected preset yet" in t)
        assertEquals("Start", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertTrue(filled(d.getButton(AlertDialog.BUTTON_POSITIVE))); assertFalse(filled(d.getButton(AlertDialog.BUTTON_NEGATIVE)))
    }

    @Test fun `the start text without a known volume says the speaker's current volume`() {
        val t = CompareText.startText(MatchStartInfo(fx.SPEAKER, 3, "", createsUncorrected = false))
        assertTrue(t, "at the speaker's current volume." in t && "confirmed" !in t && "pick here" in t)
    }

    @Test fun `the result dialog shows the summary and the gains as lines, Save is filled and Discard is not`() {
        val (_, ui) = plainUi(); var saved = 0; var discarded = 0
        val d = CompareDialogs.matchResult(ui, resultInfo(), { saved++ }, { discarded++ })!!; settle()
        val v = d.window!!.decorView; val t = allText(v).replace('\u00A0', ' ')
        assertTrue(t, "Finished" in t && "Uncorrected -3.1 dB, Curve 1 -1.8 dB, Curve 2 0.0 dB (reference)" in t)
        assertTrue(t, "Gain to save in each preset" in t && "Level at 0 dB" in t)
        val gains = ShotKit.findAll(ShotKit.tagged(v, "result-table"), { it is TextView }).map { (it as TextView).text.toString().replace('\u00A0', ' ') }
        assertEquals(listOf("Uncorrected", "-3.1 dB", "Curve 1", "-1.8 dB \u00b7 Repeat differed by " + app.roomeq.android.core.DisplayFmt.db(0.15).replace('\u00A0', ' '), "Curve 2", "0.0 dB (reference)"), gains)
        assertTrue(t, "may be less exact" in t)
        assertTrue(filled(d.getButton(AlertDialog.BUTTON_POSITIVE))); assertFalse(filled(d.getButton(AlertDialog.BUTTON_NEGATIVE)))
        assertEquals("Save", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString()); assertEquals("Discard", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertEquals(0, saved); assertEquals(1, discarded)
    }

    @Test fun `a failed or stopped match says so in plain words and the repeat button is not filled`() {
        val (_, ui) = plainUi()
        val d = CompareDialogs.matchEnded(ui, stopped = false, message = "The volume of ${fx.SPEAKER} changed from 35 % to 40 %.", onTryAgain = {}, onClose = {})!!; settle()
        val t = allText(d.window!!.decorView)
        assertTrue(t, "Level match failed" in t && "changed from 35 % to 40 %" in t)
        val close = d.getButton(AlertDialog.BUTTON_POSITIVE); val again = d.getButton(AlertDialog.BUTTON_NEGATIVE)
        assertEquals("Close", close.text.toString()); assertTrue(filled(close)); assertEquals(DialogRole.EXPECTED, close.tag)
        assertEquals("Try again", again.text.toString()); assertFalse(filled(again)); assertEquals(DialogRole.ALTERNATIVE, again.tag)
        val s = CompareDialogs.matchEnded(ui, stopped = true, message = "The level match was stopped.", onTryAgain = {}, onClose = {})!!; settle()
        assertTrue(allText(s.window!!.decorView).contains("Level match stopped"))
    }

    @Test fun `the refusal lists predicted and measured changes as lines and Close is the filled button`() {
        val (_, ui) = plainUi()
        val ref = RefusalInfo("Levels did not change between presets", "Levels did not change between presets, so the measurement is not trustworthy.",
            listOf(listOf("Curve 1", "-2.5\u00A0dB", "+0.0\u00A0dB")), "Change against Uncorrected")
        val d = CompareDialogs.matchRefused(ui, ref, {}, {}, onExport = {})!!; settle()
        val v = d.window!!.decorView; val t = allText(v).replace('\u00A0', ' ')
        assertTrue(t, "Not trustworthy: Levels did not change between presets" in t && "predicted -2.5 dB \u00b7 measured +0.0 dB" in t && "Change against Uncorrected" in t)
        assertEquals("Close", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString()); assertTrue(filled(d.getButton(AlertDialog.BUTTON_POSITIVE)))
        assertEquals(CompareDialogs.EXPORT_DETAILS, d.getButton(AlertDialog.BUTTON_NEUTRAL).text.toString()); assertFalse(filled(d.getButton(AlertDialog.BUTTON_NEUTRAL)))
    }

    // ---------------------------------------------------------------- blind: stop and the dialog roles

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

    // ---------------------------------------------------------------- A/B: leaving always stops

    private val song = MusicState(MusicKind.PLAYING, "Song One", "The Band", 5)

    @Test fun `the A-B screen shows the live preset and the notes, and back stops and restores`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "B"))
        a.injectRunner(r, ComparisonMode.SIGHTED, "Uncorrected", "Curve 2"); settle()
        val t = allText(a.window.decorView)
        assertTrue(t, "Now playing: Curve 2" in t)
        assertTrue(t, "Each switch restarts the song for a moment; this is how Music Assistant applies a sound change." in t && "your own music" in t && "level match gain is on" in t)
        assertEquals(listOf(false, true), listOf("ab-a", "ab-b").map { tagged(a, it).isSelected })
        assertTrue((tagged(a, "ab-stop") as KitButton).isEnabled)
        @Suppress("DEPRECATION") a.onBackPressed(); settle()
        assertEquals(1, r.calls.count { it == "stop" })
    }

    @Test fun `the two tiles switch the preset`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A"))
        a.injectRunner(r, ComparisonMode.SIGHTED, "Uncorrected", "Curve 2"); settle()
        tagged(a, "ab-b").performClick(); settle(); tagged(a, "ab-a").performClick(); settle()
        assertEquals(listOf("B", "A"), r.calls)
    }

    @Test fun `leaving the A-B screen through home or destroy ends the run`() {
        val c = Robolectric.buildActivity(CompareActivity::class.java, intent()).setup(); val a = c.get(); a.exec = Executor { it.run() }
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A"))
        a.injectRunner(r, ComparisonMode.SIGHTED, "Uncorrected", "Curve 2"); settle()
        c.pause().stop(); settle()
        assertTrue(r.calls.toString(), r.calls.contains("close"))
        val c2 = Robolectric.buildActivity(CompareActivity::class.java, intent()).setup(); val a2 = c2.get(); a2.exec = Executor { it.run() }
        val r2 = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A"))
        a2.injectRunner(r2, ComparisonMode.SIGHTED, "Uncorrected", "Curve 2"); settle()
        c2.destroy(); settle()
        assertTrue(r2.calls.toString(), r2.calls.contains("close"))
    }

    // ---------------------------------------------------------------- A/B and blind use the speaker's own music

    @Test fun `A-B with music playing names it, has no Play button and says no test sound is played`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A", music = song))
        a.injectRunner(r, ComparisonMode.SIGHTED, "Uncorrected", "Curve 2"); settle()
        val t = allText(a.screenView.root)
        assertTrue(t, "Playing: Song One \u2013 The Band" in t && "No test sound is played" in t)
        assertNull(ShotKit.find(a.screenView.root) { it.tag == "music-play" })
        assertTrue(tagged(a, "ab-a").isClickable)
    }

    @Test fun `A-B with a paused queue shows what is queued, switching waits, and Play resumes it`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, a = false, b = false, live = "A", music = MusicState(MusicKind.QUEUED, "Song One", "The Band", 5), canPlay = true))
        a.injectRunner(r, ComparisonMode.SIGHTED, "Uncorrected", "Curve 2"); settle()
        val t = allText(a.screenView.root)
        assertTrue(t, "Queued on ${fx.SPEAKER}: Song One \u2013 The Band" in t && "nothing plays until you press play" in t.lowercase())
        assertFalse(tagged(a, "ab-a").isClickable); assertFalse(tagged(a, "ab-b").isClickable)
        assertEquals("nothing played yet", emptyList<String>(), r.calls.filter { it == "play" })
        tagged(a, "music-play").performClick(); settle()
        assertEquals(1, r.calls.count { it == "play" })
    }

    @Test fun `blind test with a paused queue also waits for Play`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 1, trials = 16, answered = 0, a = false, b = false, x = false, music = MusicState(MusicKind.QUEUED, "Song One", null, 5), canPlay = true))
        a.injectRunner(r, ComparisonMode.BLIND_ABX, "Uncorrected", "Curve 2"); settle()
        val t = allText(a.screenView.root)
        assertTrue(t, "Queued on ${fx.SPEAKER}: Song One" in t)
        assertFalse(tagged(a, "blind-a").isClickable)
        tagged(a, "music-play").performClick(); settle()
        assertEquals(1, r.calls.count { it == "play" })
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
        return MatchResultInfo(true, summary, "All presets are within 0.2\u00A0dB of each other.\nCurve 1: its two measurements differed by 0.2\u00A0dB; the result may be less exact.\nSave these gains into the presets? Nothing is written until you confirm.", rows, true)
    }
}
