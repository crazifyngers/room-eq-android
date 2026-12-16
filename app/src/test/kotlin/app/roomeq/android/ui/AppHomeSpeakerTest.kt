package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.SettingsActivity
import app.roomeq.android.SpeakerActivity
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionFileException
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspSnapshot
import app.roomeq.android.ma.MaPlayer
import app.roomeq.android.ma.OurFingerprint
import app.roomeq.android.ma.UndoResult
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.KitButton
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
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
import java.util.Calendar
import java.util.TimeZone

/**
 * The speakers list and a speaker's page in the redesign kit (mockup screens 1 and 2, 2026-12): screenshots 01 to 18 light and dark into
 * app/build/screenshots-redesign/app/<light|dark>/, and the behaviour of each: a row opens its speaker, the gear opens Settings, Reconnect is
 * there when the connection is down, the empty state has exactly one filled button, a stored-only speaker says "Not connected" after a failed
 * reconnect, the speaker page's New measurement, session rows (tap, ⋯, press and hold), the Undo sheet and Back. Neutral fixtures (Speaker A ...);
 * nothing reaches Music Assistant.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class AppHomeSpeakerTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private val controllers = ArrayList<ActivityController<*>>()
    private val savedZone: TimeZone = TimeZone.getDefault()
    private val zone: TimeZone = TimeZone.getTimeZone("America/New_York")
    @Before fun useNewYorkClock() { TimeZone.setDefault(zone); AppState.init(RuntimeEnvironment.getApplication()); forgetSpeakers() }
    /** AppState's stores outlive a test in the same JVM: take back what a test put in them. */
    private fun forgetSpeakers() = listOf(A, B, C).forEach { id ->
        while (AppState.snapshots.pop(id) != null) { }
        AppState.fingerprints.remove(id)
        AppState.prefs.edit().remove("speaker_layout.$id").commit()
    }
    @After fun cleanUp() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear()
        forgetSpeakers()
        AppState.crashes(RuntimeEnvironment.getApplication()).dismiss()
        TimeZone.setDefault(savedZone)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun at(h: Int, m: Int, day: Int = 5): Long = Calendar.getInstance(zone).apply { clear(); set(2026, Calendar.DECEMBER, day, h, m, 0) }.timeInMillis
    private val now get() = at(9, 41)
    private fun preview(cls: Class<*>) = Intent(RuntimeEnvironment.getApplication(), cls).putExtra(HomeActivity.EXTRA_PREVIEW, true)
    private fun lay(root: View) { val dm = RuntimeEnvironment.getApplication().resources.displayMetrics; ShotKit.layout(root, dm.widthPixels, dm.heightPixels) }
    private fun tap(root: View, tag: String) { lay(root); ShotKit.tagged(root, tag).performClick(); settle() }
    private fun find(root: View, tag: String): View? = ShotKit.find(root) { it.tag == tag }
    private fun text(v: View): String = AppShots.text(v)
    private fun filledButtons(root: View): List<View> = ShotKit.findAll(root, { it is KitButton && it.kind == KitButton.Kind.FILLED })

    // ------------------------------------------------------------------------------------------------ neutral fixtures

    private fun players(): List<MaPlayer> = Fake.players()[2].let { p ->
        listOf(
            p.copy(playerId = A, name = "Speaker A", playbackState = "idle"),
            p.copy(playerId = B, name = "Speaker B", playbackState = "idle"),
            p.copy(playerId = C, name = "Speaker C", playbackState = "idle"),
            p.copy(playerId = E, name = "Speaker E", playbackState = "idle", available = false),
        )
    }

    /** Speaker A: on, with an earlier session; Speaker B (a stereo pair): on; Speaker C: never measured; Speaker D: only this phone knows it. */
    private fun summaries(): List<SessionSummary> = listOf(
        SessionSummary("sa1", at(18, 58, 4), at(19, 10, 4), "Speaker A", A, MeasureKind.RAW, SessionStatus.ENDED, 3, "Harman", true, 2, "v0.3.8",
            appliedOption = SessionMath.OPTION_ACCURATE, appliedLabel = "Most accurate (4 filters)", curves = 1, appliedAtMs = at(9, 14)),
        SessionSummary("sa2", at(16, 2, 4), at(16, 20, 4), "Speaker A", A, MeasureKind.RAW, SessionStatus.ENDED, 1, "Flat", false, 2, "v0.3.8", curves = 2),
        SessionSummary("sa3", at(21, 40, 3), at(21, 55, 3), "Speaker A", A, MeasureKind.RAW, SessionStatus.ENDED, 2, "Flat", false, 1, "v0.3.8", curves = 1),
        SessionSummary("sb1", at(21, 40, 3), at(21, 55, 3), "Speaker B", B, MeasureKind.RAW, SessionStatus.ENDED, 2, "Harman", true, 1, "v0.3.8",
            appliedOption = SessionMath.OPTION_ACCURATE, appliedLabel = "Most accurate (10 filters)", curves = 1, appliedAtMs = at(22, 3, 3)),
        SessionSummary("sd1", at(20, 10, 2), at(20, 30, 2), "Speaker D", D, MeasureKind.RAW, SessionStatus.ENDED, 2, "Flat", false, 1, "v0.3.8", curves = 1),
    )

    private fun <T : android.app.Activity> build(cls: Class<T>, i: Intent): T {
        val c = Robolectric.buildActivity(cls, i); controllers += c
        return c.setup().get().also { settle() }
    }

    /** The speakers list, connected, with the fixtures above (a pair, a never-measured speaker, an unavailable one and a stored-only one). */
    private fun home(withList: Boolean = true): HomeActivity {
        AppState.speakerLayouts.put(B, SpeakerLayout.TWO_SIDES)
        return build(HomeActivity::class.java, preview(HomeActivity::class.java)).also {
            it.nowMs = { now }
            if (withList) it.showPlayers("2.7.0", players())
            it.previewSessions(summaries()); settle()
        }
    }

    private fun speaker(id: String = A, name: String = "Speaker A"): SpeakerActivity =
        build(SpeakerActivity::class.java, SpeakerActivity.intent(RuntimeEnvironment.getApplication(), id, name).putExtra(HomeActivity.EXTRA_PREVIEW, true)).also {
            it.nowMs = { now }; it.previewSessions(summaries()); settle()
        }

    /** The undo entry of Speaker A (a setup with 5 enabled filters, saved at 9:14 AM) and this app's fit found in the DSP the page reads. */
    private fun undoEntry() = AppState.snapshots.push(DspSnapshot(A, "apply Harman (saved session)", at(9, 14), Fake.dsp()))
    private fun ownership() = AppState.fingerprints.put(OurFingerprint(A, 0, DspEditor.hashOf(Fake.dsp()["filters"]!!.jsonArray[0].jsonObject)))

    // ------------------------------------------------------------------------------------------------ screenshots

    private fun shots(tag: String) {
        undoEntry(); ownership()
        // 1 · the speakers list: connected, then connecting, then looking for speakers
        val h = home()
        AppShots.screen(h, h.screenView, "01-home-connected", tag)
        h.previewConnecting(); AppShots.screen(h, h.screenView, "02-home-connecting", tag)
        val h2 = home(withList = false); h2.previewSessions(emptyList()); h2.previewConnecting()
        AppShots.screen(h2, h2.screenView, "03-home-looking-for-speakers", tag)
        // the connection is down: first connect failed (stored speakers only), and a later one failed after the list was shown
        val h3 = home(withList = false); h3.previewConnectError()
        AppShots.screen(h3, h3.screenView, "04-home-reconnect", tag)
        val h4 = home(); h4.previewConnectFailedAgain()
        AppShots.screen(h4, h4.screenView, "05-home-reconnect-after-list", tag)
        // Music Assistant not set up; set up but no speakers; a crash last time
        val h5 = home(withList = false); h5.previewSessions(emptyList()); h5.previewNoMusicAssistant()
        AppShots.screen(h5, h5.screenView, "06-home-empty-state", tag)
        val h6 = home(withList = false); h6.previewSessions(emptyList()); h6.showPlayers("2.7.0", emptyList())
        AppShots.screen(h6, h6.screenView, "07-home-no-speakers", tag)
        AppState.crashes(RuntimeEnvironment.getApplication()).write("main", IllegalStateException("test crash"))
        val h7 = home(); AppShots.screen(h7, h7.screenView, "08-home-crash", tag)
        AppState.crashes(RuntimeEnvironment.getApplication()).dismiss()
        // 2 · a speaker's page: what is on it, sessions, tools; then nothing on it and no sessions
        val sp = speaker()
        sp.previewDsp(Fake.dsp()); sp.previewChannels("stereo")
        AppShots.screen(sp, sp.screenView, "09-speaker-page", tag)
        val none = speaker(C, "Speaker C"); none.previewSessions(emptyList())
        AppShots.screen(none, none.screenView, "10-speaker-nothing-on-it", tag)
        // its sheets
        sp.undoSheet(); AppShots.screen(sp, sp.screenView, "11-speaker-undo-sheet", tag); sp.lastSheet!!.dismiss()
        sp.speakerMenu(); AppShots.screen(sp, sp.screenView, "12-speaker-menu", tag); sp.lastSheet!!.dismiss()
        sp.sessionMenu(summaries()[0]); AppShots.screen(sp, sp.screenView, "13-speaker-session-menu", tag); sp.lastSheet!!.dismiss()
        sp.dspSheet(); AppShots.screen(sp, sp.screenView, "14-speaker-dsp", tag); sp.lastSheet!!.dismiss()
        sp.speakerTypeSheet(); AppShots.screen(sp, sp.screenView, "15-speaker-type", tag); sp.lastSheet!!.dismiss()
        val unread = speaker(); unread.dspSheet(); AppShots.screen(unread, unread.screenView, "16-speaker-dsp-not-read", tag)
        // the dialogs of the page: a session file that was refused, and the Delete confirm (mockup 14's destructive example)
        sp.showImportError("session-a.json", SessionFileException("This is not a session file (not valid JSON)."))
        AppShots.dialog(sp, sp.screenView, ShadowDialog.getLatestDialog() as AlertDialog, "17-speaker-session-import-error", tag)
        AppShots.dialog(sp, sp.screenView, sp.askDelete(summaries()[1]), "18-speaker-delete-session-confirm", tag)
    }

    // ------------------------------------------------------------------------------------------------ the speakers list

    @Test fun `a row opens its speaker's page with the player id and the gear opens Settings`() {
        val h = home()
        lay(h.screenView.root)
        assertEquals("Room EQ", (ShotKit.tagged(h.screenView.root, "header-title") as android.widget.TextView).text.toString())
        tap(h.screenView.root, "speaker-$A")
        val toSpeaker = shadowOf(h).nextStartedActivity
        assertEquals(SpeakerActivity::class.java.name, toSpeaker.component!!.className)
        assertEquals(A, toSpeaker.getStringExtra(SpeakerActivity.EXTRA_PLAYER))
        assertEquals("Speaker A", toSpeaker.getStringExtra(SpeakerActivity.EXTRA_NAME))
        tap(h.screenView.root, "header-settings")
        assertEquals(SettingsActivity::class.java.name, shadowOf(h).nextStartedActivity.component!!.className)
    }

    @Test fun `each row says what is on its speaker, and a quiet line under the list says connected`() {
        val h = home(); lay(h.screenView.root)
        val a = text(ShotKit.tagged(h.screenView.root, "speaker-$A"))
        assertTrue(a, a.contains("Speaker A") && a.contains("Room EQ on · Harman · 4 filters") && a.contains("Applied 9:14 AM"))
        assertNotNull("Room EQ on: the teal tile", ShotKit.find(ShotKit.tagged(h.screenView.root, "speaker-$A")) { it.tag == "lead-ok" })
        val pair = text(ShotKit.tagged(h.screenView.root, "speaker-$B"))
        assertTrue(pair, pair.contains("Stereo pair"))
        val never = text(ShotKit.tagged(h.screenView.root, "speaker-$C"))
        assertTrue(never, never.contains("Not measured yet"))
        assertNotNull("never measured: the grey tile", ShotKit.find(ShotKit.tagged(h.screenView.root, "speaker-$C")) { it.tag == "lead-neutral" })
        val away = text(ShotKit.tagged(h.screenView.root, "speaker-$E"))
        assertTrue(away, away.contains("Unavailable"))
        val stored = text(ShotKit.tagged(h.screenView.root, "speaker-$D"))
        assertTrue(stored, stored.contains("Speaker D") && stored.contains("Not in Music Assistant"))
        assertEquals("4 speakers from Music Assistant · connected", text(ShotKit.tagged(h.screenView.root, "conn-line")).trim())
        assertNull("no banner while connected", find(h.screenView.root, "conn-banner"))
        assertNull("no bottom bar on the speakers list", h.screenView.bar)
        h.previewConnecting(); lay(h.screenView.root)
        assertEquals("Connecting to Music Assistant…", text(ShotKit.tagged(h.screenView.root, "conn-line")).trim())
    }

    @Test fun `a connection that is down shows the banner with Reconnect instead of the quiet line`() {
        val h = home(withList = false); h.previewConnectError(); lay(h.screenView.root)
        assertNotNull(find(h.screenView.root, "conn-banner"))
        val reconnect = ShotKit.tagged(h.screenView.root, "reconnect")
        assertEquals("Reconnect", (reconnect as android.widget.TextView).text.toString())
        assertNull("the banner replaces the line", find(h.screenView.root, "conn-line"))
        assertTrue(text(ShotKit.tagged(h.screenView.root, "conn-banner")).contains("The connection log is in Settings \u203A Diagnostics."))
        assertTrue("Reconnect is not the screen's one filled button", filledButtons(h.screenView.root).isEmpty())
        // the stored speakers stay listed, each marked not connected
        assertTrue(text(ShotKit.tagged(h.screenView.root, "speaker-$A")).contains("Not connected"))
    }

    @Test fun `before Music Assistant is set up the empty state has one filled button and it opens Settings`() {
        val h = home(withList = false); h.previewSessions(emptyList()); h.previewNoMusicAssistant(); lay(h.screenView.root)
        assertNotNull(find(h.screenView.root, "no-speakers"))
        val filled = filledButtons(h.screenView.root)
        assertEquals("exactly one filled button on the screen", 1, filled.size)
        assertEquals("open-settings", filled.single().tag)
        assertEquals("Connect Music Assistant", (filled.single() as android.widget.TextView).text.toString())
        assertNull("no Reconnect before it is set up", find(h.screenView.root, "reconnect"))
        assertNull(find(h.screenView.root, "conn-line"))
        tap(h.screenView.root, "open-settings")
        assertEquals(SettingsActivity::class.java.name, shadowOf(h).nextStartedActivity.component!!.className)
    }

    @Test fun `set up but no speakers, and looking for them, each say so`() {
        val h = home(withList = false); h.previewSessions(emptyList()); h.showPlayers("2.7.0", emptyList()); lay(h.screenView.root)
        assertTrue(text(ShotKit.tagged(h.screenView.root, "no-speakers")).contains("Music Assistant reports no players."))
        h.previewConnecting(); lay(h.screenView.root)
        assertTrue(text(ShotKit.tagged(h.screenView.root, "no-speakers")).contains("Looking for speakers…"))
    }

    @Test fun `a crash last time is a row that opens Settings`() {
        AppState.crashes(RuntimeEnvironment.getApplication()).write("main", IllegalStateException("test crash"))
        val h = home(); lay(h.screenView.root)
        assertTrue(text(ShotKit.tagged(h.screenView.root, "crash")).contains("The app closed unexpectedly last time"))
        tap(h.screenView.root, "crash")
        assertEquals(SettingsActivity::class.java.name, shadowOf(h).nextStartedActivity.component!!.className)
    }

    @Test fun `a speaker that Music Assistant does not list says Not connected, not Not in Music Assistant, after a later connect failed`() {
        val h = home(withList = false)
        h.showPlayers("2.7.0", players().filter { it.playerId != A }); lay(h.screenView.root)
        assertTrue(text(ShotKit.tagged(h.screenView.root, "speaker-$A")).contains("Not in Music Assistant"))
        // the next connect fails: only the error flag is set, the speakers and the server version stay
        h.previewConnectFailedAgain(); lay(h.screenView.root)
        val row = text(ShotKit.tagged(h.screenView.root, "speaker-$A"))
        assertTrue(row, row.contains("Not connected"))
        assertFalse(row, row.contains("Not in Music Assistant"))
        assertNotNull("and the banner offers Reconnect", find(h.screenView.root, "reconnect"))
        assertNull("the line no longer says connected", find(h.screenView.root, "conn-line"))
    }

    // ------------------------------------------------------------------------------------------------ the speaker's page

    @Test fun `the speaker page has the state card with a named Undo, sessions and tools, and New measurement opens a session of the speaker`() {
        undoEntry(); ownership()
        val sp = speaker(); sp.previewDsp(Fake.dsp()); lay(sp.screenView.root)
        assertEquals("Speaker A", (ShotKit.tagged(sp.screenView.root, "header-title") as android.widget.TextView).text.toString())
        assertEquals("Speaker type not set · Music Assistant", (ShotKit.tagged(sp.screenView.root, "header-sub") as android.widget.TextView).text.toString())
        val state = text(ShotKit.tagged(sp.screenView.root, "state-now"))
        assertTrue(state, state.contains("Harman · 4 filters") && state.contains("Applied 9:14 AM from the session of yesterday") && state.contains("Read from the speaker: this app's fit, 4 filters"))
        assertEquals("Undo: restore 5 filters", text(ShotKit.tagged(sp.screenView.root, "state-undo")).trim())
        val sessionRow = text(ShotKit.tagged(sp.screenView.root, "session-sa1"))
        assertTrue(sessionRow, sessionRow.contains("Yesterday · 6:58 PM") && sessionRow.contains("3 spots · 1 curve") && sessionRow.contains("Applied"))
        assertFalse("only the one on the speaker has the badge", text(ShotKit.tagged(sp.screenView.root, "session-sa2")).contains("Applied"))
        assertTrue(text(ShotKit.tagged(sp.screenView.root, "tool-compare")).contains("Level match, A/B, blind test"))
        assertTrue(text(ShotKit.tagged(sp.screenView.root, "tool-dsp")).contains("Room EQ 4 filters"))
        assertNull("sessions of other speakers are not listed", find(sp.screenView.root, "session-sb1"))
        tap(sp.screenView.root, "new-measurement")
        val toSession = shadowOf(sp).nextStartedActivity
        assertEquals(SessionActivity::class.java.name, toSession.component!!.className)
        assertEquals(A, toSession.getStringExtra("player_id"))
        assertEquals(1, filledButtons(sp.screenView.root).size)
    }

    @Test fun `nothing on the speaker shows a plain card without Undo`() {
        val sp = speaker(C, "Speaker C"); sp.previewSessions(emptyList()); lay(sp.screenView.root)
        assertTrue(text(ShotKit.tagged(sp.screenView.root, "state-now")).contains("Not measured yet"))
        assertNull("nothing to undo", find(sp.screenView.root, "state-undo"))
        assertTrue(text(ShotKit.tagged(sp.screenView.root, "no-sessions")).contains("New measurement starts one."))
        val a = speaker(); a.previewSessions(summaries().filter { it.id == "sa2" }); lay(a.screenView.root)
        assertTrue(text(ShotKit.tagged(a.screenView.root, "state-now")).contains("No Room EQ on the speaker"))
        assertNull(find(a.screenView.root, "state-undo"))
    }

    @Test fun `a session row opens the saved session, its more button and a long press open the menu, and Export starts the export`() {
        val sp = speaker()
        tap(sp.screenView.root, "session-sa1")
        val open = shadowOf(sp).nextStartedActivity
        assertEquals(SessionActivity::class.java.name, open.component!!.className)
        assertEquals("sa1", open.getStringExtra("id"))
        assertNull(open.getStringExtra(SessionActivity.EXTRA_THEN))
        tap(sp.screenView.root, "session-sa2-more")
        assertEquals("sheet-session-menu", sp.lastSheet!!.tag)
        assertTrue(sp.lastSheet!!.isShowing)
        val menu = sp.screenView.root
        assertNotNull(find(menu, "menu-export")); assertNotNull(find(menu, "menu-delete-session"))
        tap(menu, "menu-export")
        val export = shadowOf(sp).nextStartedActivity
        assertEquals("sa2", export.getStringExtra("id")); assertEquals(SessionActivity.THEN_EXPORT, export.getStringExtra(SessionActivity.EXTRA_THEN))
        lay(sp.screenView.root)
        assertTrue(ShotKit.tagged(sp.screenView.root, "session-sa3").performLongClick()); settle()
        assertEquals("sheet-session-menu", sp.lastSheet!!.tag); assertTrue(sp.lastSheet!!.isShowing)
        assertTrue(text(sp.lastSheet!!).contains("Dec 3 · 9:40 PM"))
    }

    @Test fun `Delete session asks with a quiet Keep and a red Delete, and the question names what is lost`() {
        val sp = speaker()
        val s = summaries()[1]
        sp.sessionMenu(s); tap(sp.screenView.root, "menu-delete-session")
        val d = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        val body = AppShots.text(d.window!!.decorView)
        assertTrue(body, body.contains("Delete this session?") && body.contains("This can't be undone.") && body.contains("The speaker's EQ is not changed.") && body.contains("Speaker A"))
        assertEquals("Delete", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals(DialogRole.DESTRUCTIVE, d.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        assertEquals("Keep", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        assertEquals(DialogRole.CANCEL, d.getButton(AlertDialog.BUTTON_NEGATIVE).tag)
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
    }

    @Test fun `Undo opens a short sheet that says what it restores, and Keep closes it without undoing`() {
        undoEntry()
        val sp = speaker(); lay(sp.screenView.root)
        assertNull("no sheet before the tap", sp.lastSheet)
        tap(sp.screenView.root, "state-undo")
        val sh = sp.lastSheet!!
        assertTrue(sh.isShowing)
        assertEquals("sheet-undo", sh.tag)
        val t = text(sh)
        assertTrue(t, t.contains("Undo the last change?") && t.contains("Applying Harman") && t.contains("5 filters") && t.contains("writes the speaker's DSP"))
        assertEquals("Keep", text(ShotKit.tagged(sh, "undo-keep")).trim())
        assertEquals("Undo", text(ShotKit.tagged(sh, "undo-confirm")).trim())
        assertEquals("the sheet's Undo is the one filled button", KitButton.Kind.FILLED, (ShotKit.tagged(sh, "undo-confirm") as KitButton).kind)
        assertEquals("quiet Keep", KitButton.Kind.TEXT, (ShotKit.tagged(sh, "undo-keep") as KitButton).kind)
        ShotKit.tagged(sh, "undo-keep").performClick(); settle()
        assertFalse(sh.isShowing)
        assertNotNull("nothing was undone: the entry is still stored", AppState.snapshots.last(A))
        assertEquals("apply Harman (saved session)", AppState.snapshots.last(A)!!.label)
        // the system Back closes an open sheet first
        sp.undoSheet(); assertTrue(sp.lastSheet!!.isShowing)
        @Suppress("DEPRECATION") sp.onBackPressed(); settle()
        assertFalse(sp.lastSheet!!.isShowing); assertFalse(sp.isFinishing)
        assertFalse("no sheet is left to close", BottomSheetView.handleBack(sp.screenView.root))
    }

    @Test fun `the sheet's Undo asks the speaker for a checked undo, not a forced one, and says what it restored`() {
        undoEntry()
        val sp = speaker(); lay(sp.screenView.root)
        val asked = ArrayList<Boolean>()
        sp.undoer = { force -> asked += force; UndoResult.Restored(Fake.dsp()) }
        tap(sp.screenView.root, "state-undo")
        val sh = sp.lastSheet!!
        ShotKit.tagged(sh, "undo-confirm").performClick(); settle()
        // the work runs on the screen's worker thread
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline && !text(sp.screenView.root).contains("Restored Speaker A")) { Thread.sleep(20); settle() }
        assertEquals("one undo, checked against what this app wrote", listOf(false), asked)
        assertFalse(sh.isShowing)
        assertTrue(text(sp.screenView.root), text(sp.screenView.root).contains("Restored Speaker A's setup from before \"apply Harman (saved session)\"."))
    }

    @Test fun `the import error and the Delete confirm of the page keep their roles`() {
        val sp = speaker()
        sp.showImportError("session-a.json", SessionFileException("This is not a session file (not valid JSON).")); settle()   // the roles are set by the show listener
        val err = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals("Close", err.getButton(AlertDialog.BUTTON_POSITIVE).text.toString()); assertEquals(DialogRole.EXPECTED, err.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        val shown = AppShots.text(err.window!!.decorView)
        assertTrue(shown, shown.contains("session-a.json was not imported and nothing on this phone was changed."))
        err.dismiss()
        val del = sp.askDelete(summaries()[1])!!; settle()
        assertEquals(DialogRole.DESTRUCTIVE, del.getButton(AlertDialog.BUTTON_POSITIVE).tag); assertEquals(DialogRole.CANCEL, del.getButton(AlertDialog.BUTTON_NEGATIVE).tag)
        del.dismiss()
    }

    @Test fun `the back arrow finishes the page and the header menu opens Speaker type and Import session`() {
        val sp = speaker(); lay(sp.screenView.root)
        assertEquals("Back to the speakers", ShotKit.tagged(sp.screenView.root, "header-back").contentDescription)
        tap(sp.screenView.root, "header-menu")
        assertEquals("sheet-speaker-menu", sp.lastSheet!!.tag)
        assertNotNull(find(sp.screenView.root, "menu-speaker-type")); assertNotNull(find(sp.screenView.root, "menu-import"))
        tap(sp.screenView.root, "menu-speaker-type")
        assertEquals("sheet-layout", sp.lastSheet!!.tag)
        assertFalse("Done waits for an answer", ShotKit.tagged(sp.screenView.root, "done").isEnabled)
        tap(sp.screenView.root, "layout-pair")
        assertTrue(ShotKit.tagged(sp.screenView.root, "done").isEnabled)
        tap(sp.screenView.root, "done")
        assertEquals(SpeakerLayout.TWO_SIDES, AppState.speakerLayouts.get(A))
        assertFalse(sp.lastSheet!!.isShowing)
        assertEquals("the header follows the answer", "Stereo pair · Music Assistant", (ShotKit.tagged(sp.screenView.root, "header-sub") as android.widget.TextView).text.toString())
        tap(sp.screenView.root, "header-back")
        assertTrue(sp.isFinishing)
    }

    @Test fun `the Speaker DSP sheet lists the chain as numbered steps and the speaker's channels, read only`() {
        ownership()
        val sp = speaker(); sp.previewDsp(Fake.dsp()); sp.previewChannels("stereo")
        val sh = sp.dspSheet()
        assertTrue(sh.isShowing); assertEquals("sheet-dsp", sh.tag)
        val one = text(ShotKit.tagged(sh, "chain-1")); val two = text(ShotKit.tagged(sh, "chain-2")); val three = text(ShotKit.tagged(sh, "chain-3"))
        assertTrue(one, one.contains("1 · Room EQ") && one.contains("4 filters"))
        assertTrue(two, two.contains("2 · Tone control") && two.contains("off"))
        assertTrue(three, three.contains("3 · Parametric EQ") && three.contains("on"))
        assertEquals("Speaker channels (read-only)\nStereo", text(ShotKit.tagged(sh, "dsp-channels")).trim())
        assertTrue(text(ShotKit.tagged(sh, "dsp-enabled")).contains("On"))
        assertNotNull("this app's fit is listed", find(sh, "fit-1"))
        // before the speaker is read, the sheet says so and still shows the channels row
        val early = speaker(); val e = early.dspSheet()
        assertTrue(text(ShotKit.tagged(e, "dsp-channels")).contains("Not read"))
        assertNull(find(e, "chain-1"))
        early.previewChannels(null)
        val again = early.dspSheet()
        assertTrue(text(ShotKit.tagged(again, "dsp-channels")).contains("Not reported"))
    }

    companion object {
        const val A = "up_speaker_a"
        const val B = "up_speaker_b"
        const val C = "up_speaker_c"
        const val D = "up_speaker_d"
        const val E = "up_speaker_e"
    }
}
