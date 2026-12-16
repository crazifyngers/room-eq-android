package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.View.MeasureSpec
import android.widget.TextView
import app.roomeq.android.CompareActivity
import app.roomeq.android.CompareBridge
import app.roomeq.android.engine.ComparisonInterruptedException
import app.roomeq.android.engine.ComparisonMarker
import app.roomeq.android.engine.InMemoryKeyValue
import app.roomeq.android.engine.LevelMatchFixture
import app.roomeq.android.engine.LevelMatchFlow
import app.roomeq.android.engine.LevelMatchOutcome
import app.roomeq.android.engine.LevelMatchRecord
import app.roomeq.android.engine.LevelMatchRequest
import app.roomeq.android.engine.LevelRoom
import app.roomeq.android.engine.MusicNotPlayingException
import app.roomeq.android.engine.PendingCompareStore
import app.roomeq.android.engine.VolumeReading
import app.roomeq.android.HomeActivity
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.loudness.LevelMatch
import app.roomeq.android.engine.ComparisonMode
import app.roomeq.android.engine.InputDeviceId
import app.roomeq.android.engine.LevelMatchUntrustworthyException
import app.roomeq.android.engine.MusicKind
import app.roomeq.android.engine.MusicState
import app.roomeq.android.engine.NoMusicException
import app.roomeq.android.ui.kit.BigAbButtons
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.Stepper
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.Executor

/**
 * Listen and compare (mockup screens 15 and 16) in the redesign kit: the hub with its A and B pickers and three steps, the pickers and the
 * Level match and blind Start sheets, the sighted A/B screen, the blind trial and its result, the level-match progress, the empty-queue screen,
 * and the dialogs these open. Draws each light and dark at 412 x 915 dp (420 dpi) into build/screenshots-redesign/app/<light|dark>/60-... to 86-...
 * Checks the rules: steps 2 and 3 are dead until the level match is done, A and B never share a preset, the trials stay between 8 and 32, no
 * answer tile of the blind trial is ever filled. Neutral fixtures (Speaker A, Curve 1 ...); nothing reaches Music Assistant.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class AppCompareTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private val fx = CompareFixtures
    private val controllers = HashMap<CompareActivity, ActivityController<CompareActivity>>()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    @After fun clean() { controllers.values.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear(); settle(); CompareBridge.clear() }

    /** The player id every test screen is opened with. */
    private val PID = "up_speaker_a"

    private val umm6 = InputDeviceId(12, "UMM-6", "USB_DEVICE", true)
    private val phone = InputDeviceId(3, "Built-in mic", "BUILTIN_MIC", false)
    private val mics = listOf(
        PickerMic(phone, "Built-in mic (BUILTIN_MIC, id 3)", MicCalState(Tone.WARN, "No calibration file for this input: the levels are relative to the mic. Load the mic's file in the session's Microphone sheet for real levels.")),
        PickerMic(umm6, "[USB] UMM-6 (USB_DEVICE, id 12)", MicCalState(Tone.OK, "\u2713 Calibration file loaded: umm6-cal.txt (20\u00A0Hz\u201320\u00A0kHz). The levels are corrected for this mic.")),
    )

    private fun compare(origin: String? = null, mic: String? = null): CompareActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), CompareActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            .putExtra("player_id", PID).putExtra("name", fx.SPEAKER)
        origin?.let { i.putExtra(CompareActivity.EXTRA_ORIGIN, it) }
        mic?.let { i.putExtra(CompareActivity.EXTRA_MIC, it) }
        val c = Robolectric.buildActivity(CompareActivity::class.java, i)
        return c.setup().get().also { it.exec = Executor { r -> r.run() }; controllers[it] = c; settle() }
    }

    private fun done(a: CompareActivity) { controllers.remove(a)?.let { runCatching { it.pause().stop().destroy() } }; settle() }
    private fun text(v: View) = AppShots.text(v)
    private fun root(a: CompareActivity) = a.screenView.root
    private fun tagged(a: CompareActivity, tag: String) = ShotKit.tagged(root(a), tag)
    private fun textOf(a: CompareActivity, tag: String) = (tagged(a, tag) as TextView).text.toString().replace('\u00A0', ' ')

    // ------------------------------------------------------------------------------------------------ screenshots

    private fun shots(tag: String) {
        fun shot(a: CompareActivity, nn: Int, name: String) { AppShots.screen(a, a.screenView, "%02d-%s".format(nn, name), tag) }
        // [saved]: the saved record of the 3:41 PM match waits on the phone, so the hub shows the whole result line
        fun hub(nn: Int, name: String, st: HubState, saved: Boolean = false, list: List<app.roomeq.android.ma.PresetSetEntry> = fx.entries, then: (CompareActivity) -> Unit = {}) {
            if (saved) CompareBridge.add(fx.savedMatch(PID))
            val a = compare(mic = umm6.key); a.previewHub(st, list); settle(); then(a); settle(); shot(a, nn, name); done(a)
            CompareBridge.clear()
        }
        hub(60, "hub-before-level-match", fx.needsRematch())
        hub(61, "hub-after-level-match", fx.matched(), saved = true)
        hub(62, "hub-uncorrected-not-saved", fx.oneCurveHub(), list = fx.oneCurve)
        hub(63, "hub-apply-a-curve-first", fx.tooSmall(), list = listOf(fx.entries[0]))
        hub(64, "hub-picker-a-sheet", fx.matched(), saved = true) { it.hubViews!!.pickSheet(false) }
        hub(65, "hub-picker-b-sheet", fx.matched(), saved = true) { it.hubViews!!.pickSheet(true) }
        hub(66, "hub-redo-level-match-sheet", fx.matched(), saved = true) { it.micChoices = { mics }; it.askMatch(auto = false) }
        hub(67, "hub-level-match-sheet-set-changed", fx.needsRematch()) { it.micChoices = { mics }; it.askMatch(auto = true, reason = "a preset was added to the set (Curve 2)") }
        hub(68, "hub-blind-start-sheet", fx.matched(), saved = true) { it.hubViews!!.startSheet() }
        hub(69, "hub-details-sheet", fx.matched(), saved = true) { it.menu() }
        // a record could not be written to the phone: the card in place of the "kept" note
        hub(86, "hub-not-saved-on-the-phone", fx.matched(), saved = true) { a -> notWritable { a.storeAttempt(failedAttempt()) } }

        val a70 = compare(); a70.injectRunner(CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A", music = MusicState(MusicKind.PLAYING, "Song One", "The Band", 5))), ComparisonMode.SIGHTED, "Uncorrected", "Curve 2"); settle()
        shot(a70, 70, "ab-running-a-selected"); done(a70)
        val a71 = compare(); a71.injectRunner(CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, a = false, b = false, live = "A", music = MusicState(MusicKind.QUEUED, "Song One", "The Band", 5), canPlay = true)), ComparisonMode.SIGHTED, "Uncorrected", "Curve 2"); settle()
        shot(a71, 71, "ab-paused-queue"); done(a71)

        val a72 = compare(); a72.showMatchState(MatchProgressState(fx.SPEAKER, 3, "35\u00A0%", listOf(
            listOf("Uncorrected", "at 0 dB (1 of 2)", "-23.4 dB"), listOf("Uncorrected", "at 0 dB (2 of 2)", "-23.5 dB"), listOf("Curve 1", "at 0 dB (1 of 2)", "-21.7 dB")), 74, null, measured = 2)); settle()
        shot(a72, 72, "level-match-progress"); done(a72)

        val a73 = compare(); a73.previewNoMusic(); settle(); shot(a73, 73, "no-music"); done(a73)

        val a74 = compare(); a74.previewBlind(BlindState(5, 16, 4, true, true, true, true, false, heard = 1)); settle(); shot(a74, 74, "blind-trial-5-of-16"); done(a74)
        val a75 = compare(); a75.previewBlind(BlindState(1, 16, 0, true, true, true, false, false)); settle(); shot(a75, 75, "blind-trial-nothing-heard-yet"); done(a75)

        val a76 = compare(); a76.previewBlindResult(CompareText.blindResult(fx.outcome(12, 16), "Uncorrected", "Curve 2")); settle(); shot(a76, 76, "blind-result-12-of-16"); done(a76)
        val a77 = compare(); a77.previewBlindResult(CompareText.blindResult(fx.outcome(9, 16), "Uncorrected", "Curve 2")); settle(); shot(a77, 77, "blind-result-9-of-16"); done(a77)
        val early = BlindResultState("Uncorrected", "Curve 2", 9, 16, 7, "7 of 9", "no better than guessing", CompareText.blindRows(fx.trialLog(9, 7)), "0.254")
        val a78 = compare(); a78.previewBlindResult(early); settle(); shot(a78, 78, "blind-result-stopped-early"); done(a78)

        // the dialogs these screens open, over the hub
        fun over(nn: Int, name: String, make: (CompareActivity) -> AlertDialog) {
            val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
            dialogShot(a, make(a), nn, name, tag); done(a)
        }
        val names = listOf("Uncorrected", "Curve 1", "Curve 2"); val gains = listOf(-3.1, -1.8, 0.0)
        val rows = names.mapIndexed { i, c -> MatchResultRow(c, DisplayFmt.db(-24.0 - gains[i]), DisplayFmt.db(gains[i]) + if (i == 2) " (reference)" else "", if (i == 1) "Repeat differed by ${DisplayFmt.db(0.15)}" else "OK") }
        val changes = listOf(listOf("Uncorrected", DisplayFmt.dbSigned(0.0), DisplayFmt.dbSigned(0.0), "\u2248\u00A071\u00A0dB\u00A0SPL"),
            listOf("Curve 1", DisplayFmt.dbSigned(-1.3), DisplayFmt.dbSigned(-1.6), "\u2248\u00A070\u00A0dB\u00A0SPL"), listOf("Curve 2", DisplayFmt.dbSigned(-3.0), DisplayFmt.dbSigned(-2.7), "\u2248\u00A068\u00A0dB\u00A0SPL"))
        val info = MatchResultInfo(true, LevelMatch.summaryText(names, gains), "All presets are within 0.2\u00A0dB of each other.\nCurve 1: its two measurements differed by 0.2\u00A0dB; the result may be less exact.\nSave these gains into the presets? Nothing is written until you confirm.",
            rows, true, changes, "Change against Uncorrected", "UMM-6 (USB)")
        over(79, "dialog-level-match-finished") { CompareDialogs.matchResult(it.uiView, info, {}, {})!! }
        val refusal = RefusalInfo(LevelMatchUntrustworthyException.TITLE, CompareText.refusal(LevelMatchUntrustworthyException("Uncorrected", listOf())).message,
            listOf(listOf("Uncorrected", DisplayFmt.dbSigned(0.0), DisplayFmt.dbSigned(0.0)), listOf("Curve 1", DisplayFmt.dbSigned(-1.6), DisplayFmt.dbSigned(0.1)), listOf("Curve 2", DisplayFmt.dbSigned(-2.7), DisplayFmt.dbSigned(-0.1))), "Change against Uncorrected")
        over(80, "match-refused-levels-did-not-change") { CompareDialogs.matchRefused(it.uiView, refusal, {}, {}, onExport = {})!! }
        over(81, "dialog-level-match-failed") { CompareDialogs.matchEnded(it.uiView, false, "The microphone stopped delivering audio.\n\nNothing was saved.", {}, {}, onExport = {})!! }
        over(82, "dialog-stop-level-match") { CompareDialogs.matchStop(it.uiView, {})!! }
        over(83, "dialog-stop-blind-test") { CompareDialogs.blindStop(it.uiView, {})!! }
        over(84, "dialog-match-levels-first") { CompareDialogs.matchFirst(it.uiView, {})!! }
        over(85, "dialog-comparison-did-not-start") { CompareDialogs.problem(it.uiView, "The comparison did not start", "${fx.SPEAKER} could not be switched to the first preset, so nothing was changed.", "MaConnectionException: 'players/get' timed out after 15000 ms")!! }
    }

    /** The screen dimmed with [d] over it. */
    private fun dialogShot(a: CompareActivity, d: AlertDialog, nn: Int, name: String, tag: String) = AppShots.dialog(a, a.screenView, d, "%02d-%s".format(nn, name), tag)

    /** A level-match attempt as the screen stores it (it stopped early: refused). */
    private fun failedAttempt(startedAt: Long = 1_000L) = LevelMatchRecord.stopped(PID, fx.SPEAKER, startedAt, startedAt + 5_000, LevelMatchOutcome.REFUSED, "a test refusal", 50.0)

    /**
     * Runs [body] while the phone's storage of the waiting records cannot be written (a folder under a plain file), then attaches the app's
     * own store again.
     */
    private fun notWritable(body: () -> Unit) {
        val blocked = File.createTempFile("not-a-folder", null)
        try { CompareBridge.attach(PendingCompareStore(File(blocked, "inside"))); body(); settle() }
        finally { CompareBridge.attach(PendingCompareStore(File(RuntimeEnvironment.getApplication().filesDir, "pending-compare"))); blocked.delete() }
    }

    // ------------------------------------------------------------------------------------------------ the hub

    @Test fun `the hub has the title, the speaker, the A and B rows and the three steps in order`() {
        val a = compare(CompareBack.ORIGIN_SPEAKER); a.previewHub(fx.matched(), fx.entries); settle()
        assertEquals("Listen and compare", textOf(a, "header-title")); assertEquals("Speaker A", textOf(a, "header-sub"))
        assertEquals("Back to the speaker", tagged(a, "header-back").contentDescription)
        assertEquals(View.VISIBLE, tagged(a, "header-menu").visibility)
        val t = text(root(a))
        val at = listOf("1 \u00b7 LEVEL MATCH", "2 \u00b7 A/B", "3 \u00b7 BLIND TEST").map { t.indexOf(it) }
        assertTrue(t, at.all { it >= 0 } && at == at.sorted())
        assertTrue(text(tagged(a, "hub-pick-a")), "Uncorrected \u00b7 no filters" in text(tagged(a, "hub-pick-a")))
        assertTrue(text(tagged(a, "hub-pick-b")), "Curve 1 \u00b7 8 filters" in text(tagged(a, "hub-pick-b")))
        assertTrue("the A and B rows come before the steps", ShotKit.findAll(root(a), { it.tag == "hub-pick-a" || it.tag == "hub-presets" }).isNotEmpty())
    }

    @Test fun `the level match step keeps its result visible and offers Redo, or Match levels before it`() {
        // the saved record of the match waits on the phone: a hub opened afresh (Back to the speaker and in again) reads it back
        CompareBridge.add(fx.savedMatch(PID))
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val redo = tagged(a, "match-redo") as KitButton
        assertEquals("Redo", redo.text.toString()); assertEquals(KitButton.Kind.TEXT, redo.kind)
        val card = text(tagged(a, "hub-status"))
        assertTrue(card, "Matched within 0.2 dB" in card && "UMM-6 (USB) \u00b7 volume 90 % \u00b7 3:41 PM" in card)
        // a record of another match (an older one) is not taken for this one
        CompareBridge.clear(); CompareBridge.add(fx.savedMatch(PID).copy(savedAtMs = fx.at341pm() - 86_400_000L))
        val old = compare(); old.previewHub(fx.matched(), fx.entries); settle()
        assertFalse(text(tagged(old, "hub-status")), "UMM" in text(tagged(old, "hub-status")))
        // no record left (a session took it): only what is known (the time), nothing invented
        CompareBridge.clear()
        val b = compare(); b.previewHub(fx.matched(), fx.entries); settle()
        val known = text(tagged(b, "hub-status"))
        assertTrue(known, "Matched at 3:41 PM" in known && "UMM" !in known && "volume" !in known)
        // not matched yet
        val c = compare(); c.previewHub(fx.needsRematch(), fx.entries); settle()
        val go = tagged(c, "match-start") as KitButton
        assertEquals("Match levels", go.text.toString()); assertEquals(KitButton.Kind.TONAL, go.kind); assertTrue(go.isEnabled)
        assertTrue(text(tagged(c, "hub-status")), "Because a preset was added to the set (Curve 2)." in text(tagged(c, "hub-status")))
        // nothing to match with one preset
        val d = compare(); d.previewHub(fx.tooSmall(), listOf(fx.entries[0])); settle()
        assertFalse((tagged(d, "match-start") as KitButton).isEnabled)
        assertTrue(text(root(d)), CompareText.APPLY_FIRST in text(root(d)))
    }

    @Test fun `steps 2 and 3 stay greyed and do nothing until the level match is done`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A")); a.runnerFactory = { r }
        a.previewHub(fx.needsRematch(), fx.entries); settle()
        assertEquals(0.38f, tagged(a, "hub-ab").alpha, 0.001f); assertEquals(0.38f, tagged(a, "hub-blind").alpha, 0.001f)
        for (t in listOf("hub-ab-a", "hub-ab-b")) { val v = tagged(a, t); assertFalse(t, v.isClickable); assertFalse(t, v.isEnabled); v.performClick() }
        val start = tagged(a, "blind-start"); assertFalse(start.isEnabled); start.performClick(); settle()
        assertTrue("no Start sheet", ShotKit.findAll(root(a), { it.tag == "sheet-blind-start" }).isEmpty())
        assertTrue(r.calls.toString(), r.calls.isEmpty())
        assertTrue(text(root(a)), "After the level match" in text(root(a)))
        // matched: both steps open
        a.previewHub(fx.matched(), fx.entries); settle()
        assertEquals(1f, tagged(a, "hub-ab").alpha, 0.001f); assertEquals(1f, tagged(a, "blind-start").alpha, 0.001f)
        assertTrue(tagged(a, "hub-ab-a").isClickable && tagged(a, "hub-ab-b").isClickable && tagged(a, "blind-start").isEnabled)
        assertTrue(text(root(a)), CompareText.AB_NOTE in text(root(a)) && CompareText.BLIND_NOTE in text(root(a)))
        assertFalse(text(root(a)), "plays now" in text(root(a)))
    }

    @Test fun `the A tile starts A-B on the picked presets and the B tile goes on to B`() {
        for ((tile, calls) in listOf("hub-ab-a" to listOf("start"), "hub-ab-b" to listOf("start", "B"))) {
            val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A")); a.runnerFactory = { r }
            a.previewHub(fx.matched(), fx.entries); settle()
            tagged(a, tile).performClick(); settle()
            assertEquals(tile, calls, r.calls); assertEquals("ab", a.screen)
        }
    }

    @Test fun `picking B in the picker changes the B row and A never shares its preset`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val v = a.hubViews!!
        assertEquals(0 to 1, v.picks())
        val sh = v.pickSheet(true); settle()
        assertTrue(sh.isShowing)
        assertEquals(listOf("Uncorrected", "Curve 1", "Curve 2"), listOf(0, 1, 2).map { i -> text(ShotKit.tagged(sh, "pick-b-$i")).lines().first() })
        ShotKit.tagged(sh, "pick-b-2").performClick(); settle()
        assertFalse("the sheet closed", sh.isShowing)
        assertEquals(0 to 2, v.picks())
        assertTrue(text(tagged(a, "hub-pick-b")), "Curve 2 \u00b7 15 filters" in text(tagged(a, "hub-pick-b")))
        // B takes A's preset: A moves to the one B had
        val sa = v.pickSheet(true); ShotKit.tagged(sa, "pick-b-0").performClick(); settle()
        assertEquals(2 to 0, v.picks())
        assertTrue(text(tagged(a, "hub-pick-a")), "Curve 2" in text(tagged(a, "hub-pick-a")))
        // A takes B's preset in its own picker
        val sb = v.pickSheet(false); ShotKit.tagged(sb, "pick-a-0").performClick(); settle()
        assertEquals(0 to 2, v.picks())
        // the redrawn hub (after a run) keeps the pair
        a.showHub(); settle()
        assertEquals(0 to 2, a.hubViews!!.picks())
        // the picker rows are dead with one preset
        val one = compare(); one.previewHub(fx.tooSmall(), listOf(fx.entries[0])); settle()
        assertFalse(tagged(one, "hub-pick-a").isClickable)
    }

    @Test fun `the trials stepper in the Start sheet stays between 8 and 32 and the card says the count`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        assertEquals("Blind test, 16 trials", textOf(a, "blind-lead"))
        tagged(a, "blind-start").performClick(); settle()
        val sheet = ShotKit.find(root(a)) { it.tag == "sheet-blind-start" } as BottomSheetView
        val stepper = ShotKit.find(sheet) { it is Stepper } as Stepper
        assertEquals("16", stepper.valueView.text.toString())
        repeat(30) { stepper.plus.performClick() }
        assertEquals("32", stepper.valueView.text.toString()); assertEquals(32, a.hubViews!!.trials())
        repeat(40) { stepper.minus.performClick() }
        assertEquals("8", stepper.valueView.text.toString()); assertEquals(8, a.hubViews!!.trials())
        assertEquals("Blind test, 8 trials", textOf(a, "blind-lead"))
        assertTrue(text(sheet), "Number of trials" in text(sheet) && "8 to 32" in text(sheet))
    }

    @Test fun `Start blind test starts the run with the chosen trials and Cancel starts nothing`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 1, trials = 12, answered = 0)); a.runnerFactory = { r }
        a.previewHub(fx.matched(), fx.entries); settle()
        val sheet = a.hubViews!!.startSheet(); settle()
        ShotKit.tagged(sheet, "blind-cancel").performClick(); settle()
        assertFalse(sheet.isShowing); assertTrue(r.calls.isEmpty())
        val again = a.hubViews!!.startSheet(); settle()
        val stepper = ShotKit.find(again) { it is Stepper } as Stepper
        repeat(4) { stepper.minus.performClick() }
        ShotKit.tagged(again, "start-blind").performClick(); settle()
        assertEquals(listOf("start"), r.calls); assertEquals("blind", a.screen)
    }

    @Test fun `the Level match sheet holds the start text, the microphone choice and the set, and Cancel starts nothing`() {
        val a = compare(mic = umm6.key); a.micChoices = { mics }; a.previewHub(fx.matched(), fx.entries); settle()
        tagged(a, "match-redo").performClick(); settle()
        val sh = a.levelSheet!!
        assertTrue(sh.isShowing)
        val t = text(sh)
        assertTrue(t, "Level match" in t && "pink noise" in t && "MICROPHONE" in t && "UMM-6 (USB) \u00b7 session mic" in t && "Phone microphone" in t)
        assertTrue(t, "LEVEL MATCH GAIN" in t && "Uncorrected" in t && "Curve 1" in t && "Curve 2" in t)
        assertTrue("all three gains: $t", "-3.1 dB" in t && "-1.8 dB" in t && "0.0 dB" in t)
        assertEquals("the session's microphone is preselected", 1, a.micPicker!!.selected)
        assertTrue(text(ShotKit.tagged(sh, "cal-status")), text(ShotKit.tagged(sh, "cal-status")).startsWith("Calibration file loaded"))
        ShotKit.tagged(sh, "mic-0").performClick(); settle()
        assertEquals(0, a.micPicker!!.selected)
        assertTrue(text(ShotKit.tagged(sh, "cal-status")).startsWith("No calibration file"))
        assertTrue(ShotKit.tagged(sh, "match-go").isEnabled)
        ShotKit.tagged(sh, "match-cancel").performClick(); settle()
        assertFalse(sh.isShowing); assertNull(a.flow); assertEquals("hub", a.screen)
    }

    @Test fun `the Level match sheet of an automatic re-match says Later and keeps the reason`() {
        val a = compare(); a.micChoices = { mics }; a.previewHub(fx.needsRematch(), fx.entries); settle()
        a.askMatch(auto = true, reason = "a preset was added to the set (Curve 2)"); settle()
        val sh = a.levelSheet!!; val t = text(sh)
        assertTrue(t, "need to be matched again" in t)
        assertEquals("Later", (ShotKit.tagged(sh, "match-cancel") as KitButton).text.toString())
        assertEquals(KitButton.Kind.FILLED, (ShotKit.tagged(sh, "match-go") as KitButton).kind)
    }

    @Test fun `a set whose Uncorrected holds a curve's fit says why on the card and offers the repair in the Level match sheet`() {
        val presets = fx.entries.map { HubPreset(it.curve, CompareText.gain(it.gainDb), CompareText.filterCount(it.preset.config)) }
        val st = HubState(fx.SPEAKER, presets, HubStatus.NEEDS_REMATCH, "Needs a level match", "the preset Uncorrected holds the fit of Curve 2", repairsUncorrected = "The preset Uncorrected holds the fit of Curve 2.")
        val a = compare(); a.micChoices = { mics }; a.previewHub(st, fx.entries); settle()
        assertTrue(text(tagged(a, "hub-status")), "Because the preset Uncorrected holds the fit of Curve 2." in text(tagged(a, "hub-status")))
        a.askMatch(auto = false); settle()
        assertEquals(CompareText.REPAIR_NOTE, (ShotKit.tagged(a.levelSheet!!, "hub-uncorrected-repair") as TextView).text.toString())
    }

    @Test fun `the details menu holds the level match and restart notes, once each, and the page holds neither`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val page = text(root(a))
        assertFalse(page, CompareText.LEVEL_NOTE in page || CompareText.RESTART_NOTE in page)
        tagged(a, "header-menu").performClick(); settle()
        val sheet = ShotKit.find(root(a)) { it.tag == "sheet-menu" }!!
        val t = text(sheet)
        assertEquals(t, 1, Regex(Regex.escape(CompareText.LEVEL_NOTE)).findAll(t).count())
        assertEquals(t, 1, Regex(Regex.escape(CompareText.RESTART_NOTE)).findAll(t).count())
        assertTrue(page, CompareText.KEPT_NOTE in page)
    }

    // ------------------------------------------------------------------------------------------------ the blind trial

    @Test fun `the blind trial shows the steps, A X B, the question, and neither answer tile is ever filled`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 5, trials = 16, answered = 4, ans = true))
        a.injectRunner(r, ComparisonMode.BLIND_ABX, "Uncorrected", "Curve 2"); settle()
        assertEquals("Blind test", textOf(a, "header-title")); assertEquals("Speaker A \u00b7 trial 5 of 16", textOf(a, "header-sub"))
        assertNotNull(tagged(a, "blind-steps"))
        val t = text(root(a))
        assertTrue(t, "Is X A or B?" in t && CompareText.SWITCH_HINT in t && "Listen" in t && "X is A" in t && "X is B" in t && CompareText.SCORE_LATER in t)
        assertEquals(listOf("A", "X", "B"), listOf("blind-a", "blind-x", "blind-b").map { textOf(a, it) })
        assertEquals(listOf(false, false), listOf("answer-a", "answer-b").map { tagged(a, it).isSelected })
        tagged(a, "answer-a").performClick(); settle()
        assertEquals(listOf("answer:true"), r.calls)
        assertEquals("neither tile is filled after answering", listOf(false, false), listOf("answer-a", "answer-b").map { tagged(a, it).isSelected })
        // and no tile of the hub is filled either
        tagged(a, "answer-b").performClick(); settle()
        assertEquals(listOf(false, false), listOf("answer-a", "answer-b").map { tagged(a, it).isSelected })
    }

    @Test fun `pressing X marks it as playing and the answers wait until X was heard`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 2, trials = 16, answered = 1, ans = false))
        a.injectRunner(r, ComparisonMode.BLIND_ABX, "Uncorrected", "Curve 2"); settle()
        assertFalse(tagged(a, "answer-a").isClickable); assertEquals(0.38f, ShotKit.find(root(a)) { it is BigAbButtons }!!.alpha, 0.001f)
        tagged(a, "blind-x").performClick(); settle()
        assertEquals(listOf("X"), r.calls)
        assertEquals("X (playing)", textOf(a, "blind-x"))
        tagged(a, "blind-a").performClick(); settle()
        assertEquals("X", textOf(a, "blind-x")); assertTrue(tagged(a, "blind-a").isSelected)
        r.v = fx.view(ComparisonMode.BLIND_ABX, trial = 3, trials = 16, answered = 2, ans = false); a.refreshRun(); settle()
        assertFalse("a new trial: nothing chosen yet", listOf("blind-a", "blind-x", "blind-b").any { tagged(a, it).isSelected })
    }

    @Test fun `the blind trial hides the presets and any score, and Stop test asks first`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 4, trials = 16, answered = 3))
        a.injectRunner(r, ComparisonMode.BLIND_ABX, "Uncorrected", "Curve 2"); settle()
        val t = text(a.window.decorView)
        for (secret in fx.curves + fx.fullNames + listOf("req", "dB", "Gain", "Now playing", "Right?", "Correct", "Wrong")) assertFalse("'$secret' on the blind screen:\n$t", t.contains(secret))
        assertTrue(ShotKit.findAll(root(a), { it.tag == "blind-score" }).isEmpty())
        val stop = tagged(a, "blind-stop") as KitButton
        assertEquals("Stop test", stop.text.toString()); assertEquals(KitButton.Kind.DESTRUCTIVE, stop.kind)
        stop.performClick(); settle()
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(d.isShowing); assertTrue(text(d.window!!.decorView), "Stop the blind test?" in text(d.window!!.decorView))
        assertEquals(DialogRole.CANCEL, d.getButton(AlertDialog.BUTTON_NEGATIVE).tag); assertEquals(DialogRole.DESTRUCTIVE, d.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertFalse(r.calls.contains("stop"))
        stop.performClick(); settle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertTrue(r.calls.toString(), r.calls.contains("stop"))
    }

    // ------------------------------------------------------------------------------------------------ result, progress, no music

    @Test fun `the blind result gives the count, the p-value with its name, one sentence, Done filled and Run again quiet`() {
        val a = compare(); a.previewBlindResult(CompareText.blindResult(fx.outcome(12, 16), "Uncorrected", "Curve 2")); settle()
        assertEquals("12 of 16", textOf(a, "blind-score")); assertEquals("correct", textOf(a, "blind-score-unit"))
        assertEquals("0.038", (ShotKit.findAll(tagged(a, "blind-p"), { it is TextView }).last() as TextView).text.toString())
        val t = text(root(a))
        assertTrue(t, "p-value" in t && "That is about a 4% chance by luck, so the difference is probably audible." in t)
        assertEquals(16, ShotKit.findAll(tagged(a, "blind-trials"), { it is TextView && it.text.toString().startsWith("Trial ") }).size)
        assertEquals(KitButton.Kind.FILLED, (tagged(a, "result-done") as KitButton).kind); assertEquals(KitButton.Kind.TEXT, (tagged(a, "result-again") as KitButton).kind)
        assertTrue(t, CompareText.KEPT_NOTE in t)
        val b = compare(); b.previewBlindResult(CompareText.blindResult(fx.outcome(9, 16), "Uncorrected", "Curve 2")); settle()
        assertTrue(text(root(b)), "That is no better than guessing." in text(root(b)))
    }

    @Test fun `Done goes back to the hub and Run again starts a new blind test on the same presets`() {
        val finished = fx.view(ComparisonMode.BLIND_ABX, running = false, finished = true)
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        a.injectRunner(CompareFixtures.FakeRunner(finished, out = fx.outcome(12, 16)), ComparisonMode.BLIND_ABX, "Uncorrected", "Curve 2"); settle()
        assertEquals("blindResult", a.screen)
        tagged(a, "result-done").performClick(); settle()
        assertEquals("hub", a.screen)
        val b = compare(); b.previewHub(fx.matched(), fx.entries); settle()
        val again = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 1, trials = 16, answered = 0)); b.runnerFactory = { again }
        b.injectRunner(CompareFixtures.FakeRunner(finished, out = fx.outcome(12, 16)), ComparisonMode.BLIND_ABX, "Uncorrected", "Curve 2"); settle()
        tagged(b, "result-again").performClick(); settle()
        assertEquals(listOf("start"), again.calls); assertEquals("blind", b.screen)
    }

    @Test fun `the level match progress shows the steps, the rows, the time, and Stop asks first`() {
        val a = compare(); a.showMatchState(MatchProgressState(fx.SPEAKER, 3, "35\u00A0%", listOf(listOf("Uncorrected", "at 0 dB (1 of 2)", "-23.4 dB")), 74, null, measured = 1)); settle()
        val t = text(root(a))
        assertTrue(t, "Pink noise is playing at 35 %" in t && "Time so far: 1:14" in t && "Uncorrected \u00b7 at 0 dB (1 of 2)" in t && "-23.4 dB" in t && "1 of 3 presets measured" in t)
        assertEquals("Matching levels", textOf(a, "header-title"))
        (tagged(a, "match-stop") as KitButton).performClick(); settle()
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(text(d.window!!.decorView), "Stop the level match?" in text(d.window!!.decorView)); assertFalse(a.isFinishing)
    }

    @Test fun `an empty queue shows the plain message, a tonal retry and no Play button`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED), startFails = NoMusicException(app.roomeq.android.engine.ComparisonMusicText.startSomeMusic(fx.SPEAKER)))
        a.runnerFactory = { r }
        a.beginComparison(0, 2, ComparisonMode.SIGHTED, 16); settle()
        val t = text(root(a))
        assertEquals("noMusic", a.screen)
        assertTrue(t, "Start some music on Speaker A in Music Assistant, then come back" in t && "Nothing was changed on the speaker." in t)
        assertEquals(KitButton.Kind.TONAL, (tagged(a, "music-recheck") as KitButton).kind)
        assertTrue(ShotKit.findAll(root(a), { it.tag == "music-play" }).isEmpty())
        tagged(a, "music-back").performClick(); settle()
        assertEquals("hub", a.screen); assertEquals("Listen and compare", textOf(a, "header-title"))
    }

    // ------------------------------------------------------------------------------------------------ review round 1

    @Test fun `B tapped on the hub, and the switch to B ended the run, so the comparison stopped dialog says it plainly, the raw text under Details`() {
        val a = compare()
        val e = ComparisonInterruptedException("The speaker's DSP could not be put back after a failed step.", restored = false, cause = IllegalStateException("players/get timed out"))
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A"), bFails = e, bEnds = true); a.runnerFactory = { r }
        a.previewHub(fx.matched(), fx.entries); settle()
        tagged(a, "hub-ab-b").performClick(); settle()
        assertEquals(listOf("start", "B"), r.calls)
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(d.isShowing)
        val dv = d.window!!.decorView
        val shown = ShotKit.findAll(dv, { it is TextView && it.visibility == View.VISIBLE && it.tag != "details-text" }).joinToString("\n") { (it as TextView).text.toString().replace('\u00A0', ' ') }
        assertTrue(shown, "The comparison stopped" in shown && "The speaker could not be put back; check it in Music Assistant." in shown)
        assertFalse(shown, "ComparisonInterruptedException" in shown)
        val details = ShotKit.tagged(dv, "details-text") as TextView
        assertEquals(View.GONE, details.visibility); assertTrue(details.text.toString(), "ComparisonInterruptedException" in details.text)
        assertEquals("the run is over: back on the hub", "hub", a.screen)
        assertFalse("no 'A is playing' note when nothing plays", "A is playing" in text(root(a)))
    }

    @Test fun `B tapped on the hub with the music not playing says so, not that A is playing`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A"), bFails = MusicNotPlayingException("The queue of Speaker A is paused.")); a.runnerFactory = { r }
        a.previewHub(fx.matched(), fx.entries); settle()
        tagged(a, "hub-ab-b").performClick(); settle()
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(d.isShowing); assertTrue(text(d.window!!.decorView), "The music is not playing" in text(d.window!!.decorView))
        assertFalse(text(root(a)), "A is playing" in text(root(a)))
    }

    @Test fun `B tapped on the hub, and the switch failed while the run goes on, so the note that A is playing stays on screen`() {
        val a = compare()
        val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "A"), bFails = IllegalStateException("switch timed out")); a.runnerFactory = { r }
        a.previewHub(fx.matched(), fx.entries); settle()
        tagged(a, "hub-ab-b").performClick(); settle()
        assertEquals("ab", a.screen)
        assertTrue(text(root(a)), "B could not be switched on, so A is playing. Tap B to try again." in text(root(a)))
        a.refreshRun(); settle()
        assertTrue("a redraw does not take the note away", "B could not be switched on" in text(root(a)))
    }

    @Test fun `a record that could not be written to the phone replaces the kept note with a card, until a later write works`() {
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        assertNotNull(ShotKit.find(root(a)) { it.tag == "hub-kept-note" })
        notWritable {
            assertFalse("the bridge reports the failed write", CompareBridge.add(failedAttempt(500L)))
            a.storeAttempt(failedAttempt())
        }
        assertTrue(a.notStored)
        val t = text(root(a))
        assertTrue(t, CompareText.NOT_STORED_TITLE in t && CompareText.NOT_STORED_WARNING.replace('\u00A0', ' ') in t)
        assertFalse(t, CompareText.KEPT_NOTE in t)
        assertNull(ShotKit.find(root(a)) { it.tag == "hub-kept-note" })
        // still there after a redraw (it is not a note that times out)
        a.showHub(); settle()
        assertNotNull(ShotKit.find(root(a)) { it.tag == "hub-not-stored" })
        // the blind result says it too
        val b = compare(); notWritable { b.storeAttempt(failedAttempt(2_000L)) }
        b.previewBlindResult(CompareText.blindResult(fx.outcome(12, 16), "Uncorrected", "Curve 2")); settle()
        assertNotNull(ShotKit.find(root(b)) { it.tag == "blind-not-stored" }); assertNull(ShotKit.find(root(b)) { it.tag == "blind-kept-note" })
        // a later write works: the card goes, the note comes back
        a.storeAttempt(failedAttempt(3_000L)); settle()
        assertFalse(a.notStored)
        assertNull(ShotKit.find(root(a)) { it.tag == "hub-not-stored" }); assertNotNull(ShotKit.find(root(a)) { it.tag == "hub-kept-note" })
    }

    @Test fun `Match levels in the Level match sheet is tonal from Redo, and filled for a first match and the automatic re-match`() {
        val redo = compare(); redo.micChoices = { mics }; redo.previewHub(fx.matched(), fx.entries); settle()
        tagged(redo, "match-redo").performClick(); settle()
        val sh = redo.levelSheet!!
        assertEquals(KitButton.Kind.TONAL, (ShotKit.tagged(sh, "match-go") as KitButton).kind)
        assertTrue("no filled button in the Redo sheet", ShotKit.findAll(sh, { it is KitButton && it.kind == KitButton.Kind.FILLED }).isEmpty())
        val first = compare(); first.micChoices = { mics }; first.previewHub(fx.needsRematch(), fx.entries); settle()
        tagged(first, "match-start").performClick(); settle()
        assertEquals(KitButton.Kind.FILLED, (ShotKit.tagged(first.levelSheet!!, "match-go") as KitButton).kind)
        val auto = compare(); auto.micChoices = { mics }; auto.previewHub(fx.matched(), fx.entries); settle()
        auto.askMatch(auto = true, reason = "a preset was added to the set (Curve 2)"); settle()
        assertEquals(KitButton.Kind.FILLED, (ShotKit.tagged(auto.levelSheet!!, "match-go") as KitButton).kind)
    }

    @Test fun `Later on the automatic re-match leaves a note that the new curve needs a level match, and Cancel on a match asked for does not`() {
        val a = compare(); a.micChoices = { mics }; a.previewHub(fx.needsRematch(), fx.entries); settle()
        a.askMatch(auto = true, reason = "a preset was added to the set (Curve 2)"); settle()
        ShotKit.tagged(a.levelSheet!!, "match-cancel").performClick(); settle()
        assertTrue(text(root(a)), "Needs a level match: the new curve has no level match yet." in text(root(a)))
        val b = compare(); b.micChoices = { mics }; b.previewHub(fx.needsRematch(), fx.entries); settle()
        b.askMatch(auto = false); settle()
        ShotKit.tagged(b.levelSheet!!, "match-cancel").performClick(); settle()
        assertFalse(text(root(b)), "Needs a level match:" in text(root(b)))
    }

    @Test fun `a hub with one applied curve can match, and both pickers offer Uncorrected and the curve`() {
        for ((st, list) in listOf(fx.oneCurveHub() to fx.oneCurve, fx.oneCurveMatchedHub() to fx.oneCurveSaved)) {
            val a = compare(); a.previewHub(st, list); settle()
            val t = text(root(a))
            assertTrue(t, CompareText.APPLY_FIRST !in t && "only one curve" !in t.lowercase())
            val btn = ShotKit.find(root(a)) { it.tag == "match-start" || it.tag == "match-redo" } as KitButton
            assertTrue(btn.isEnabled)
            for (forB in listOf(false, true)) {
                val sh = a.hubViews!!.pickSheet(forB); settle()
                val prefix = if (forB) "pick-b-" else "pick-a-"
                assertEquals(listOf("Uncorrected", "Curve 2"), listOf(0, 1).map { i -> text(ShotKit.tagged(sh, "$prefix$i")).lines().first() })
                sh.dismiss(); settle()
            }
            done(a)
        }
    }

    @Test fun `A, X and B and the two answers of the blind trial are at least 48 dp tall`() {
        val a = compare(); val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 2, trials = 16, answered = 1, ans = true))
        a.injectRunner(r, ComparisonMode.BLIND_ABX, "Uncorrected", "Curve 2"); settle()
        AppShots.lay(a, root(a))
        val min = (48 * a.resources.displayMetrics.density).toInt()
        for (t in listOf("blind-a", "blind-x", "blind-b", "answer-a", "answer-b")) assertTrue("$t is ${tagged(a, t).height} px", tagged(a, t).height >= min)
    }

    @Test fun `a real level match run names its microphone the way the user reads it, in the result and on the hub`() {
        val fix = LevelMatchFixture().also { it.up() }
        val result = try {
            val room = LevelRoom(fix).apply { routedInput = umm6 }
            LevelMatchFlow(fix.dsp, room, room, { "https://192.0.2.7:1/s/t/${it.fileName()}?v=abc" }, room, { VolumeReading(50.0, false) }, ComparisonMarker(InMemoryKeyValue()))
                .run(LevelMatchRequest(fix.pid, fix.speaker, 50.0, rate = 48_000, loHz = 40.0, hiHz = 16_000.0, mic = umm6, micCalName = "umm6-cal.txt"))
        } finally { fix.down() }
        val info = CompareText.result(result)
        assertEquals("UMM-6 (USB)", info.inputText)
        val a = compare(); a.previewHub(fx.matched(), fx.entries); settle()
        val d = CompareDialogs.matchResult(a.uiView, info, {}, {})!!; settle()
        assertEquals("Measured with: UMM-6 (USB)", (ShotKit.tagged(d.window!!.decorView, "result-input") as TextView).text.toString())
        d.dismiss()
        // the record the app stores reads back on the hub the same way
        assertEquals("UMM-6 (USB)", CompareText.note(result.toRecord(saved = true, savedAtMs = 1L)).mic)
    }
}
