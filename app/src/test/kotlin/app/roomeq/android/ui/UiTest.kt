package app.roomeq.android.ui

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.SpeakerActivity
import app.roomeq.android.engine.AppEq
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionEvent
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.engine.appliedNodeId
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.passesOf
import app.roomeq.android.engine.addRefinePass
import app.roomeq.android.engine.curve
import app.roomeq.android.engine.syncTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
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

/**
 * UI tests: delete flows (session from the speaker page, curve with and without passes, newest pass only, on-speaker wording, Undo
 * after a delete), export to Downloads from the session menu, the Applied state, no auto-fit, stereo gating in the Before you measure
 * checklist and the 20-filter setting (a stepper in the fit settings sheet). The EQ tab's sheets are kit sheets over the content frame.
 * Nothing here reaches Music Assistant (preview mode).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class UiTest {
    private val controllers = ArrayList<ActivityController<*>>()
    // The expected clock texts are New York times (FakeSession.at). The app reads the default zone when it formats, so the test sets it
    // for every test and puts it back; without this the file only passed on a machine whose own zone was New York.
    private val savedZone = java.util.TimeZone.getDefault()
    @Before fun useNewYorkClock() = java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
    @After fun restoreZone() = java.util.TimeZone.setDefault(savedZone)
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun done() { controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear() }
    private fun text(v: View): String = (if (v is TextView) v.text.toString() + "\n" else "") + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { text(g.getChildAt(it)) } } ?: "")
    private fun dialogRoot(): View = ShadowDialog.getLatestDialog().window!!.decorView
    private fun lay(root: View) { val dm = RuntimeEnvironment.getApplication().resources.displayMetrics; ShotKit.layout(root, dm.widthPixels, dm.heightPixels) }
    /** A tree node of the EQ tab is tagged on the TreeNode, but its tap listener is on the card inside it. */
    private fun tap(root: View, tag: String) { lay(root); ShotKit.tagged(root, tag).let { (if (it is app.roomeq.android.ui.kit.TreeNode) it.card else it).performClick() }; settle() }
    private fun tapIn(tag: String) { ShotKit.tagged(dialogRoot(), tag).performClick(); settle() }
    /** The activity's content frame: the kit sheets of the EQ tab and the curve screen are views over it, not dialogs. */
    private fun content(a: SessionActivity): FrameLayout = a.findViewById(android.R.id.content)
    private fun tapSheet(a: SessionActivity, tag: String) { ShotKit.tagged(content(a), tag).performClick(); settle() }
    /** Presses the button called [label] of the latest role dialog (a role dialog's buttons are the platform's, with no tags). */
    private fun press(label: String) {
        val d = ShadowDialog.getLatestDialog() as android.app.AlertDialog
        listOf(android.app.AlertDialog.BUTTON_POSITIVE, android.app.AlertDialog.BUTTON_NEGATIVE, android.app.AlertDialog.BUTTON_NEUTRAL).mapNotNull { d.getButton(it) }
            .first { it.text.toString() == label }.performClick(); settle()
    }

    private fun live(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "up_test").putExtra("name", "Living Room")
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { settle() }
    }
    private fun saved(s: SavedSession, out: Map<String, app.roomeq.android.engine.FitOutcome>): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("id", s.id)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { it.previewSaved(s, out); settle() }
    }
    /** The speaker page of [playerId] (preview: nothing is read); the sessions come from previewSessions. */
    private fun speakerPage(playerId: String = FakeSession.NEUTRAL_ID, name: String = FakeSession.NEUTRAL_NAME): SpeakerActivity {
        val i = SpeakerActivity.intent(RuntimeEnvironment.getApplication(), playerId, name).putExtra(HomeActivity.EXTRA_PREVIEW, true)
        val c = Robolectric.buildActivity(SpeakerActivity::class.java, i); controllers += c
        return c.setup().get().also { it.nowMs = { FakeSession.NOW }; settle() }
    }

    // ------------------------------------------------------------------ speaker page: the speaker's sessions and delete

    @Test fun `speaker page lists its sessions, marks the one on the speaker, and deletes from the more button after a red confirm`() {
        val store = AppState.sessionStore
        val ids = listOf("20261205-090400-p-0001", "20261204-194000-p-0002")
        for (id in ids) store.save(SavedSession(id, 1L, 1L, "v0.3.1", 22, "player-1", "Speaker 1", "40", MeasureKind.RAW, SessionStatus.ENDED, app.roomeq.android.engine.SessionSettings("player-1", "Speaker 1")))
        val h = speakerPage()
        val list = FakeSession.summaries().take(2).mapIndexed { k, s -> app.roomeq.android.engine.SessionSummary(ids[k], s.createdAtMs, s.updatedAtMs, FakeSession.NEUTRAL_NAME, FakeSession.NEUTRAL_ID, s.kind, s.status, s.positions, s.targetName, s.applied, s.fits, s.appVersion, curves = s.curves, appliedAtMs = s.appliedAtMs) }
        h.previewSessions(list)
        val root = h.screenView.root; lay(root)
        val newest = text(ShotKit.tagged(root, "session-${ids[0]}")); val older = text(ShotKit.tagged(root, "session-${ids[1]}"))
        assertTrue(newest, newest.contains("Today \u00B7 9:04\u00A0AM") && newest.contains("2 curves"))
        assertTrue(older, older.contains("Yesterday \u00B7 7:40\u00A0PM") && older.contains("1 curve"))
        assertTrue("the newest apply is the one marked Applied", "Applied" in text(ShotKit.tagged(root, "session-${ids[0]}")))
        assertFalse("only the newest apply per speaker is marked Applied", "Applied" in text(ShotKit.tagged(root, "session-${ids[1]}")))
        // ⋯ opens the session menu (a sheet over the page); Delete asks first (a dialog); Keep keeps
        tap(root, "session-${ids[1]}-more")
        assertTrue(text(root).contains("Delete session"))
        tap(root, "menu-delete-session")
        val d = text(dialogRoot()); assertTrue(d, d.contains("Delete this session?") && d.contains("This can't be undone. The speaker's EQ is not changed."))
        val ask = ShadowDialog.getLatestDialog() as android.app.AlertDialog
        assertEquals("Delete is the red, never the filled button", DialogRole.DESTRUCTIVE, ask.getButton(android.app.AlertDialog.BUTTON_POSITIVE).tag)
        assertEquals("Delete", ask.getButton(android.app.AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals("Delete is red text on an outline, not filled", Pal.of(h).danger, ask.getButton(android.app.AlertDialog.BUTTON_POSITIVE).currentTextColor)
        assertEquals("Keep", ask.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).text.toString())
        ask.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertEquals(2, store.list().count { it.id in ids })
        // press and hold opens the same menu
        lay(root); assertTrue(ShotKit.tagged(root, "session-${ids[1]}").performLongClick()); settle()
        tap(root, "menu-delete-session")
        (ShadowDialog.getLatestDialog() as android.app.AlertDialog).getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertEquals("only that session's file is gone", listOf(ids[0]), store.list().map { it.id }.filter { it in ids })
        assertFalse(text(h.screenView.root).contains("Yesterday"))
        store.delete(ids[0]); done()
    }

    // ------------------------------------------------------------------ export to Downloads from the session's own menu

    @Test fun `the session menu exports to Download slash RoomEQ and says where`() {
        val media = ExportAndDeleteUiTest.FakeMedia()
        val ctx = RuntimeEnvironment.getApplication()
        media.attachInfo(ctx, android.content.pm.ProviderInfo().apply { authority = "media"; exported = true })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("media", media)
        val (s, out) = Fake.savedSession()
        val a = saved(s, out)
        tap(a.shellView.root, "header-menu")
        assertTrue(text(dialogRoot()).contains("Saves to Downloads/RoomEQ on this phone"))
        tapIn("menu-export")
        assertEquals("Download/RoomEQ/", media.inserted.single().getAsString("relative_path"))
        val name = media.inserted.single().getAsString("_display_name")
        assertTrue(name, name.startsWith("room-eq-Living") && name.endsWith(".json"))
        val banner = ShotKit.find(a.shellView.root) { it is BannerView } as BannerView
        assertTrue(banner.text.toString(), banner.text.toString().contains("Download/RoomEQ/$name"))
        done()
    }

    // ------------------------------------------------------------------ Applied state

    @Test fun `Apply is greyed and reads Applied with its time when the speaker has the choice, else it opens the change list`() {
        val (s, out) = Fake.savedSession()
        val a = saved(s, out)
        var appliedNow = true
        a.previewApplied = { _, _, want -> if (appliedNow) FakeSession.applied(want) else FakeSession.notApplied(AppEq(FakeSession.older(want.bands)), want) }
        a.showScreen("eq"); lay(a.shellView.root)
        val node = ShotKit.find(a.shellView.root) { (it.tag as? String)?.startsWith("node-") == true }!!.tag as String
        tap(a.shellView.root, node)
        val b = ShotKit.tagged(a.shellView.root, "apply") as TextView
        assertFalse("greyed", b.isEnabled)
        assertEquals("Applied \u00B7 9:14 AM", b.text.toString())
        assertFalse("Applied is said once, in the footer", text(a.shellView.root).contains("plays now") || text(a.shellView.root).contains("On speaker"))
        assertFalse("nothing says new", text(a.shellView.root).contains(Regex("\\bnew\\b")))
        appliedNow = false; a.showScreen("eq")
        val b2 = ShotKit.tagged(a.shellView.root, "apply") as TextView
        assertTrue(b2.isEnabled); assertTrue(b2.text.toString(), Regex("Apply \\d+ filters? to Living Room").matches(b2.text.toString().replace('\u00A0', ' ')))
        b2.performClick(); settle()
        // the Apply sheet lists what changes: the filters now against after, the speaker chain, the checks, and the button that writes
        val sh = ShotKit.find(content(a)) { it.tag == "sheet-apply" }; assertNotNull("Apply opens the Apply sheet", sh)
        val sheet = text(sh!!).replace('\u00A0', ' ')
        // the section labels are set in capitals (SectionLabel), the sheet's title is not
        assertTrue(sheet, sheet.contains("Apply to Living Room?") && sheet.contains("Filters: on the speaker now", ignoreCase = true) && sheet.contains("Speaker chain while playing", ignoreCase = true) && sheet.contains("Checks", ignoreCase = true))
        assertNotNull(ShotKit.tagged(sh, "apply-bands")); assertNotNull(ShotKit.tagged(sh, "apply-chain"))
        assertTrue(sheet, Regex("Apply \\d+ filters?").containsMatchIn((ShotKit.tagged(sh, "apply-confirm") as TextView).text.toString().replace('\u00A0', ' ')))
        done()
    }

    // ------------------------------------------------------------------ no auto-fit

    @Test fun `adding a curve or opening an unfitted one never starts a fit`() {
        val (s, out) = Fake.savedSession()
        val fits = s.fits.size
        val a = saved(s, out)
        a.showScreen("eq"); a.curvesScreen.showAddCurve(); settle()
        tapSheet(a, "opt-B&K"); tapSheet(a, "add-curve-confirm"); settle()
        assertEquals("no fit was added", fits, a.sessionRecord!!.fits.size)
        val id = a.curvesScreen.openNodeId!!
        assertNull(a.sessionRecord!!.chosenFit(id))
        val t = text(a.shellView.root)
        assertTrue(t, t.contains("Fit this curve") && t.contains("Nothing is fitted until you tap the button") && t.contains("Not fitted yet"))
        assertTrue("no progress panel", ShotKit.find(a.shellView.root) { it.tag == "fit-progress" } == null)
        // the tree and back again: still nothing running
        tap(a.shellView.root, "header-back"); tap(a.shellView.root, "node-$id")
        assertTrue(ShotKit.find(a.shellView.root) { it.tag == "fit-progress" } == null)
        done()
    }

    // ------------------------------------------------------------------ 20 filters per channel

    @Test fun `max filters goes from 1 to 20 and stops there, and the rule refuses 21`() {
        val (s, out) = Fake.savedSession()
        val a = saved(s, out)
        a.showScreen("eq"); a.curvesScreen.showAddCurve(); settle(); tapSheet(a, "opt-B&K"); tapSheet(a, "add-curve-confirm")
        val id = a.curvesScreen.openNodeId!!
        // the setting is a stepper in the fit settings sheet now (the unfitted screen has no steppers of its own)
        fun stepper(what: String) = ShotKit.find(a.curvesScreen.sheet!!) { it.contentDescription?.toString() == "$what Max filters" }!!
        tap(a.shellView.root, "fit-settings")
        assertNotNull("the fit settings sheet is open", ShotKit.find(content(a)) { it.tag == "sheet-fit-settings" })
        repeat(25) { stepper("Increase").performClick(); settle() }
        assertEquals("20", (ShotKit.tagged(a.curvesScreen.sheet!!, "set-max-filters-value") as TextView).text.toString())
        assertFalse("+ stops at 20", stepper("Increase").isEnabled)
        assertTrue("the sheet names the setting", text(a.curvesScreen.sheet!!).contains("Max filters"))
        assertEquals("kept with the curve", 20, a.sessionRecord!!.curve(id)!!.settings.maxFilters)
        // closing the sheet redraws the screen: the settings line says it
        a.curvesScreen.sheet!!.dismiss(); settle(); lay(a.shellView.root)
        assertTrue(text(ShotKit.tagged(a.shellView.root, "fit-settings")), text(ShotKit.tagged(a.shellView.root, "fit-settings")).replace('\u00A0', ' ').contains("≤ 20 filters"))
        // and the sheet opens again at 20, then down to 1 and stops
        tap(a.shellView.root, "fit-settings")
        assertEquals("20", (ShotKit.tagged(a.curvesScreen.sheet!!, "set-max-filters-value") as TextView).text.toString())
        repeat(25) { stepper("Decrease").takeIf { it.isEnabled }?.performClick(); settle() }
        assertEquals("1", (ShotKit.tagged(a.curvesScreen.sheet!!, "set-max-filters-value") as TextView).text.toString())
        assertFalse("- stops at 1", stepper("Decrease").isEnabled)
        assertEquals("kept with the curve", 1, a.sessionRecord!!.curve(id)!!.settings.maxFilters)
        // a stepper cannot type 21, so the rule is the settings' own: 0 and 21 are refused with a plain message
        assertEquals(1, FitLimits.MIN_FILTERS); assertEquals(20, FitLimits.MAX_FILTERS)
        val base = a.sessionRecord!!.curve(id)!!.settings
        for (bad in listOf(0, 21)) {
            val e = runCatching { base.copy(maxFilters = bad) }.exceptionOrNull()
            assertTrue("$bad is refused: $e", e is IllegalArgumentException && e.message!!.contains("Maximum filters") && e.message!!.contains("1 to 20"))
        }
        done()
    }

    // ------------------------------------------------------------------ stereo gating in the Before you measure checklist

    @Test fun `a stereo speaker must be answered before the first spot, a mono one is not asked`() {
        AppState.speakerLayouts.put("up_other", SpeakerLayout.ONE)   // another speaker's answer does not count
        val a = live(); a.previewMic(true, Fake.cal, "x.txt", Fake.level); a.previewVolume(40.0)
        a.previewChannels("stereo")
        // the Measure tab opens with the checklist (before the first spot there is nothing else to show)
        assertEquals("measure", a.screenKey)
        val t = text(a.shellView.root)
        assertTrue(t, t.contains("Before you measure", ignoreCase = true) && t.contains("Speaker type") && t.contains("Choose"))
        assertFalse("Measure waits for the answer", ShotKit.tagged(a.shellView.root, "measure").isEnabled)
        assertTrue(text(a.shellView.root).contains("Choose the speaker type first (Before you measure, Speaker type"))
        tap(a.shellView.root, "row-layout"); tapIn("layout-pair"); tapIn("done")
        assertEquals(SpeakerLayout.TWO_SIDES, AppState.speakerLayouts.get("up_test"))
        assertNull("the speaker type is answered, its row is gone", ShotKit.find(a.shellView.root) { it.tag == "row-layout" })
        assertFalse("still waits for Speakers", ShotKit.tagged(a.shellView.root, "measure").isEnabled)
        assertTrue(text(a.shellView.root).contains("Choose how the speakers are measured first (Before you measure, Speakers"))
        tap(a.shellView.root, "row-sweeps")
        assertTrue(text(a.measureTab.openSheet!!).contains("recommended"))
        ShotKit.tagged(a.measureTab.openSheet!!, "sweeps-individual").performClick(); settle()
        ShotKit.tagged(a.measureTab.openSheet!!, "done").performClick(); settle()
        assertTrue(text(a.shellView.root).contains("Individual"))
        assertTrue("ready", ShotKit.tagged(a.shellView.root, "measure").isEnabled)
        done()
        // a mono speaker: no question in the checklist, Measure ready
        val m = live(); m.previewMic(true, Fake.cal, "x.txt", Fake.level); m.previewChannels("mono")
        assertNull(ShotKit.find(m.shellView.root) { it.tag == "row-layout" }); assertNull(ShotKit.find(m.shellView.root) { it.tag == "row-sweeps" })
        val mt = text(m.shellView.root)
        assertTrue(mt, mt.contains("Before you measure", ignoreCase = true) && !mt.contains("Speaker type"))
        assertTrue(ShotKit.tagged(m.shellView.root, "measure").isEnabled)
        done()
        AppState.speakerLayouts.put("up_test", SpeakerLayout.ONE)
    }

    @Test fun `Individual Results have Left, Right and Both chips and the level difference`() {
        val (s, out) = FakeSession.stereoSession()
        val a = saved(s, out)
        a.showScreen("results"); lay(a.shellView.root)
        val t = text(a.shellView.root).replace('\u00A0', ' ')
        assertTrue(t, t.contains("Left") && t.contains("Right") && t.contains("Both"))
        assertTrue(t, t.contains("Right is") && t.contains("quieter than left") || t.contains("level-matched"))
        tap(a.shellView.root, "side-2")
        assertEquals(2, a.resultsSide)
        assertTrue(text(a.shellView.root).contains("Left and right, each the average of its spots"))
        done()
    }

    // ------------------------------------------------------------------ curve delete

    private fun passWorld(): Pair<SavedSession, Map<String, app.roomeq.android.engine.FitOutcome>> {
        val (s, out) = Fake.savedSession()
        s.syncTree()
        val c = s.curves.first { it.id == "curve-2" }
        s.addRefinePass(c.id, FakeSession.at(10, 5, 3), Fake.positions.take(2), appliedBands = out["fit-2"]!!.bands)
        s.addRefinePass(c.id, FakeSession.at(10, 30, 3), Fake.positions.take(1), appliedBands = out["fit-2"]!!.bands)
        return s to out
    }

    @Test fun `a plain curve asks once, a curve with passes asks twice and names the passes`() {
        val (s, out) = passWorld()
        s.events += SessionEvent(FakeSession.at(19, 30, 3), SavedSession.EVENT_APPLY, "fit-1", "applied x: 5 filters", s.chosenFit("curve-1")?.option)
        val a = saved(s, out)
        a.showScreen("eq"); tap(a.shellView.root, "node-curve-1"); tap(a.shellView.root, "header-menu")
        val items = ShotKit.findAll(dialogRoot(), { (it.tag as? String)?.startsWith("menu-") == true && !(it.tag as String).endsWith("-label") }).map { it.tag as String }
        assertEquals("the red deletes are last: the curve's, then the session's", listOf("menu-delete-curve", "menu-delete-session"), items.takeLast(2))
        tapIn("menu-delete-curve")
        val first = text(dialogRoot())
        assertTrue(first, first.contains("Delete this curve?") && first.contains("This curve is applied; deleting it does not change the speaker."))
        press("Keep"); assertNotNull(a.sessionRecord!!.curve("curve-1"))
        tap(a.shellView.root, "header-menu"); tapIn("menu-delete-curve"); press("Delete")
        assertNull("one confirm for a curve without passes", a.sessionRecord!!.curve("curve-1"))
        assertNull("no On-speaker node until the next Apply", a.sessionRecord!!.appliedNodeId)
        assertFalse(text(a.shellView.root).contains("On speaker"))
        // with passes: the first confirm, then the second naming them
        tap(a.shellView.root, "node-curve-2"); tap(a.shellView.root, "header-menu"); tapIn("menu-delete-curve")
        assertTrue(text(dialogRoot()).contains("This can't be undone. The speaker's EQ is not changed."))
        press("Delete")
        val second = text(dialogRoot()).replace('\u00A0', ' ')
        assertTrue(second, second.contains("Delete its refine passes too?") && second.contains("has 2 refine passes (measured 10:05 AM, 10:30 AM)") && second.contains("Delete curve and 2 refine passes"))
        assertNotNull("not deleted before the second confirm", a.sessionRecord!!.curve("curve-2"))
        press("Delete curve and 2 refine passes")
        assertNull(a.sessionRecord!!.curve("curve-2")); assertTrue(a.sessionRecord!!.passes.isEmpty())
        done()
    }

    @Test fun `only the newest pass can be deleted, and Undo stays after a delete`() {
        val (s, out) = passWorld()
        val a = saved(s, out)
        val passes = s.passesOf("curve-2")
        a.showScreen("eq"); tap(a.shellView.root, "node-${passes[0].id}"); tap(a.shellView.root, "header-menu")
        assertFalse("an older pass cannot go on its own", ShotKit.tagged(dialogRoot(), "menu-delete-pass").isClickable)
        assertTrue(text(dialogRoot()).contains("Only the newest refine pass can be deleted"))
        ShadowDialog.getLatestDialog().dismiss(); settle()
        a.curvesScreen.showTree(); tap(a.shellView.root, "node-${passes[1].id}"); tap(a.shellView.root, "header-menu"); tapIn("menu-delete-pass")
        assertTrue(text(dialogRoot()).contains("Delete this refine pass?")); press("Delete refine pass")
        assertEquals(listOf(passes[0].id), a.sessionRecord!!.passesOf("curve-2").map { it.id })
        assertEquals("the curve opens after its pass is gone", "curve-2", a.curvesScreen.openNodeId)
        // Undo history is on the phone by speaker, not by curve: the footer's Undo is still offered after a delete (it is not in the menu)
        AppState.snapshots.push(app.roomeq.android.ma.DspSnapshot("up_living", "apply test", 1L, kotlinx.serialization.json.buildJsonObject {}))
        a.showScreen("eq"); assertEquals("curve-2", a.curvesScreen.openNodeId)
        tap(a.shellView.root, "header-menu")
        assertFalse(text(dialogRoot()), text(dialogRoot()).contains("Undo last apply"))
        ShadowDialog.getLatestDialog().dismiss(); settle()
        done()
    }
}
