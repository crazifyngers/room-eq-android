package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.CompareActivity
import app.roomeq.android.CompareBridge
import app.roomeq.android.HomeActivity
import app.roomeq.android.engine.InputDeviceId
import app.roomeq.android.engine.LevelMatchOutcome
import app.roomeq.android.engine.LevelMatchRecord
import app.roomeq.android.engine.LEVEL_MATCH_ATTEMPTS_KEPT
import app.roomeq.android.engine.SavedSession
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
import java.util.concurrent.Executor

/** The dialogs of a refused or failed level match (Export details) and the microphone step before a level match. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class LevelAttemptsUiTest {
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    @After fun clean() { CompareBridge.clear() }

    private val umm6 = InputDeviceId(12, "UMM-6", "USB_DEVICE", true)
    private val phone = InputDeviceId(3, "Built-in mic", "BUILTIN_MIC", false)
    private val other = InputDeviceId(15, "Studio USB", "USB_DEVICE", true)
    private val green = MicCalState(Tone.OK, "\u2713 Calibration file loaded: umm6.txt (20\u00A0Hz\u201320\u00A0kHz). The levels are corrected for this mic.")
    private val amber = MicCalState(Tone.WARN, "No calibration file for this input: the levels are relative to the mic.")
    private val red = MicCalState(Tone.ERROR, "The stored calibration file cannot be used: bad line. Load the mic's file again.")
    private val mics = listOf(
        PickerMic(phone, "${phone.name} (BUILTIN_MIC, id 3)", amber),
        PickerMic(other, "[USB] ${other.name} (USB_DEVICE, id 15)", red),
        PickerMic(umm6, "[USB] ${umm6.name} (USB_DEVICE, id 12)", green),
    )

    private fun compare(extra: Intent.() -> Unit = {}): CompareActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), CompareActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            .putExtra("player_id", "up_speaker_a").putExtra("name", "Speaker A").apply(extra)
        return Robolectric.buildActivity(CompareActivity::class.java, i).setup().get().also { it.exec = Executor { r -> r.run() } }
    }

    private fun texts(v: View): List<String> = ShotKit.findAll(v, { it is TextView }).map { (it as TextView).text.toString() }
    private fun filled(b: Button) = b.background != null && b.typeface.isBold
    private fun row(v: View, tag: String) = ShotKit.tagged(v, tag)!!

    // ---------------------------------------------------------------- the dialog buttons

    private val refusal = RefusalInfo("Levels did not change between presets", "Levels did not change between presets, so the measurement is not trustworthy.",
        listOf(listOf("Harman", "-2.5\u00A0dB", "+0.0\u00A0dB")), "Change against Uncorrected")

    @Test fun `a refused level match offers Export details, which is not the filled button, and Close is`() {
        val a = compare(); settle()
        var exported = 0; var closed = 0; var again = 0
        val d = CompareDialogs.matchRefused(a.uiView, refusal, { again++ }, { closed++ }, onExport = { exported++ })!!; settle()
        val export = d.getButton(AlertDialog.BUTTON_NEUTRAL)
        assertEquals("Export details", export.text.toString())
        assertFalse("Export details is not filled", filled(export))
        assertTrue("Close is the filled default", filled(d.getButton(AlertDialog.BUTTON_POSITIVE)))
        assertEquals("Close", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertFalse(filled(d.getButton(AlertDialog.BUTTON_NEGATIVE))); assertEquals("Try again", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        export.performClick(); settle()
        assertEquals(1, exported); assertEquals(0, closed); assertEquals(0, again)
    }

    @Test fun `a failed level match offers Export details and Close is the filled default, and a stopped one has no export button`() {
        val a = compare(); settle()
        var exported = 0
        val failed = CompareDialogs.matchEnded(a.uiView, stopped = false, message = "The microphone stopped delivering audio.\n\nNothing was saved.", onTryAgain = {}, onClose = {}, onExport = { exported++ })!!; settle()
        val export = failed.getButton(AlertDialog.BUTTON_NEUTRAL)
        assertEquals("Export details", export.text.toString()); assertFalse(filled(export))
        assertEquals("Close", failed.getButton(AlertDialog.BUTTON_POSITIVE).text.toString()); assertTrue(filled(failed.getButton(AlertDialog.BUTTON_POSITIVE)))
        assertEquals(DialogRole.EXPECTED, failed.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        assertEquals("Try again", failed.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString()); assertFalse(filled(failed.getButton(AlertDialog.BUTTON_NEGATIVE)))   // Try again is plain
        assertEquals(DialogRole.ALTERNATIVE, failed.getButton(AlertDialog.BUTTON_NEGATIVE).tag); assertEquals(DialogRole.ALTERNATIVE, export.tag)
        export.performClick(); settle(); assertEquals(1, exported)
        failed.dismiss()
        val stopped = CompareDialogs.matchEnded(a.uiView, stopped = true, message = "Stopped.", onTryAgain = {}, onClose = {})!!; settle()
        assertEquals(View.GONE, stopped.getButton(AlertDialog.BUTTON_NEUTRAL).visibility)
    }

    @Test fun `the summary names the microphone the levels were measured with`() {
        val a = compare(); settle()
        val info = MatchResultInfo(true, "Uncorrected -2.5 dB, Harman 0.0 dB (reference)", "All presets are within 0.2\u00A0dB of each other.", emptyList(), false, inputText = "UMM-6 (USB)")
        CompareDialogs.matchResult(a.uiView, info, {}, {})!!; settle()
        val d = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        val line = (ShotKit.tagged(d.window!!.decorView, "result-input") as TextView).text.toString()
        assertEquals("Measured with: UMM-6 (USB)", line)
    }

    // ---------------------------------------------------------------- the microphone step

    /**
     * The microphone choice as the app shows it: inside the Level match sheet of the hub ([CompareScreens.levelMatchSheet] with a
     * [MicPicker] added to it). [onStart] gets the input the user starts with; [onLater] runs when the sheet closes without a start.
     */
    private fun levelSheet(a: CompareActivity, all: List<PickerMic>, sessionKey: String?, onStart: (PickerMic) -> Unit = {}, onLater: () -> Unit = {}): Pair<MicPicker, app.roomeq.android.ui.kit.BottomSheetView> {
        val p = MicPicker(a)
        val sh = CompareScreens.levelMatchSheet(a.screenView, CompareFixtures.needsRematch(), MatchStartInfo("Speaker A", 3, "35\u00A0%", false), p, all, sessionKey, onStart, onLater)
        settle()
        return p to sh
    }

    /** The sheet's start button ("Match levels"). */
    private fun go(sh: View) = row(sh, "match-go") as Button

    @Test fun `the picker starts on the session mic, lists every input clearly and shows its calibration state`() {
        val a = compare { putExtra(CompareActivity.EXTRA_MIC, umm6.key) }; settle()
        a.micChoices = { mics }
        a.previewHub(CompareFixtures.needsRematch(), CompareFixtures.entries); settle()
        a.askMatch(auto = false); settle()
        val p = a.micPicker!!
        assertEquals("the session's mic is preselected, not the first row", 2, p.selected)
        val root: View = a.levelSheet!!
        val t = texts(root)
        assertTrue(t.toString(), "Phone microphone" in t && "Studio USB (USB)" in t && "UMM-6 (USB) \u00B7 session mic" in t)
        assertTrue(t.toString(), "[USB] UMM-6 (USB_DEVICE, id 12)" in t && "Built-in mic (BUILTIN_MIC, id 3)" in t)   // the mic check's own names stay as the second line
        val cal = row(root, "cal-status") as TextView
        assertTrue(cal.text.toString(), cal.text.startsWith("Calibration file loaded"))
        assertEquals(setOf(Tone.OK, Tone.WARN, Tone.ERROR), mics.map { it.cal.tone }.toSet())
    }

    @Test fun `without the session mic in the list the picker takes the first USB input`() {
        assertEquals(1, MicPickerText.defaultIndex(mics.filter { it.id != umm6 }, "Gone|USB_DEVICE"))
        assertEquals(2, MicPickerText.defaultIndex(mics, umm6.key))
        assertEquals(0, MicPickerText.defaultIndex(mics.filter { !it.id.usb }, null))
    }

    @Test fun `any measuring input is used at once, with no session-mic warning or confirmation`() {
        val a = compare(); settle()
        val picked = ArrayList<InputDeviceId>()
        val (_, root) = levelSheet(a, mics, umm6.key, onStart = { m -> picked += m.id })
        (row(root, "mic-0")).performClick(); settle()
        assertTrue("no session-mic warning", ShotKit.findAll(root, { (it.tag as? String)?.startsWith("mic-warning") == true }).isEmpty())
        assertFalse(texts(root).toString(), texts(root).any { it.contains("not the microphone the session was measured with") })
        assertTrue((row(root, "cal-status") as TextView).text.startsWith("No calibration file"))
        go(root).performClick(); settle()
        assertEquals(listOf(phone), picked)
        assertFalse("the sheet closed by itself", root.isShowing)
        assertTrue(texts(root).toString(), texts(root).any { it == MicPickerText.NOTE })
    }

    @Test fun `the picker offers inputs that hear the room and leaves out the phone's own output and voice links`() {
        val submix = PickerMic(InputDeviceId(33, "Pixel", "REMOTE_SUBMIX", false), "Pixel (REMOTE_SUBMIX, id 33)", mics[0].cal)
        val sco = PickerMic(InputDeviceId(40, "Buds", "BLUETOOTH_SCO", false), "Buds (BLUETOOTH_SCO, id 40)", mics[0].cal)
        val tel = PickerMic(InputDeviceId(41, "Modem", "TELEPHONY", false), "Modem (TELEPHONY, id 41)", mics[0].cal)
        assertEquals(mics, MicPickerText.offered(mics + submix + sco + tel))
        val a = compare(); settle()
        val (p, sh) = levelSheet(a, listOf(submix) + mics, umm6.key)
        assertFalse(texts(sh).toString(), texts(sh).any { it.contains("REMOTE_SUBMIX") })
        assertEquals("the session mic is still preselected", 2, p.selected)
    }

    @Test fun `the session mic is used at once and Cancel picks nothing`() {
        val a = compare(); settle()
        val picked = ArrayList<InputDeviceId>(); var cancelled = 0
        val (_, first) = levelSheet(a, mics, umm6.key, onStart = { m -> picked += m.id }, onLater = { cancelled++ })
        go(first).performClick(); settle()
        assertEquals(listOf(umm6), picked); assertEquals("a start is not a cancel", 0, cancelled)
        val (_, second) = levelSheet(a, mics, umm6.key, onStart = { m -> picked += m.id }, onLater = { cancelled++ })
        (row(second, "match-cancel") as Button).performClick(); settle()
        assertEquals(1, cancelled); assertEquals(1, picked.size)
    }

    // ---------------------------------------------------------------- the bridge keeps the newest ten

    private fun rec(i: Int) = LevelMatchRecord.stopped("pid", "Speaker A", 1_000L * i, 1_000L * i + 5, LevelMatchOutcome.REFUSED, "reason $i", 50.0)

    @Test fun `the Compare screen's bridge holds the newest ten attempts and hands them to the session`() {
        for (i in 1..12) CompareBridge.add(rec(i))
        assertEquals(LEVEL_MATCH_ATTEMPTS_KEPT, CompareBridge.pendingFor("pid").size)
        assertEquals(3_000L, CompareBridge.pendingFor("pid").first().startedAtMs)
        CompareBridge.add(rec(12).copy(outcome = LevelMatchOutcome.SAVED))   // the same attempt decided later replaces it
        assertEquals(10, CompareBridge.pendingFor("pid").size); assertEquals(LevelMatchOutcome.SAVED, CompareBridge.pendingFor("pid").last().outcome)
        val s = SavedSession("id1", 1, 2, "t", 40, "pid", "Speaker A", "50", app.roomeq.android.engine.MeasureKind.RAW, app.roomeq.android.engine.SessionStatus.IN_PROGRESS,
            app.roomeq.android.engine.SessionSettings("pid", "Speaker A", app.roomeq.android.core.target.BuiltInTargets.FLAT))
        assertTrue(CompareBridge.drainInto(s)); assertEquals(10, s.levelMatches.size); assertTrue(CompareBridge.pendingFor("pid").isEmpty())
        assertNotNull(s.levelMatches.last())
    }
}
