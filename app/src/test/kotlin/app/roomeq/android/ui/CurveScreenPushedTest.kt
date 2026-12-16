package app.roomeq.android.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.AppEq
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.FitParams
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.addCurve
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.displayName
import app.roomeq.android.engine.addFit
import app.roomeq.android.engine.syncTree
import app.roomeq.android.ma.DspSnapshot
import app.roomeq.android.ma.UndoResult
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.TreeNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

/**
 * The Curve screen as a pushed screen of the session (header: curve name, "<speaker> · session <time>", ‹ back to the tree, one ⋯ with every item; the bottom bar is hidden while it is open),
 * the footer (greyed "Applied · time" with an outlined Undo beside it that opens the Undo sheet), "From N spots" and the fewer-than-3-spots warning in the fit-screen order.
 * The sheets (Apply, Undo, Fit settings, Add a curve) are kit bottom sheets shown over the activity's content frame; only the ⋯ menu is still a dialog.
 * Real SessionActivity in preview mode; nothing reaches Music Assistant. Screenshots: build/screenshots-0.2.9/<light|dark>/cur-*.png.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class CurveScreenPushedTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private val controllers = ArrayList<ActivityController<*>>()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun done() { controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear(); while (AppState.snapshots.pop("up_living") != null) { } }
    private fun lay(root: View) { val dm = RuntimeEnvironment.getApplication().resources.displayMetrics; ShotKit.layout(root, dm.widthPixels, dm.heightPixels) }
    /** A tree node of the EQ tab is tagged on the TreeNode, but its tap listener is on the card inside it. */
    private fun click(v: View) { (if (v is TreeNode) v.card else v).performClick() }
    private fun tap(a: SessionActivity, tag: String) { lay(a.shellView.root); click(ShotKit.tagged(a.shellView.root, tag)); settle() }
    private fun dialogRoot(): View = ShadowDialog.getLatestDialog().window!!.decorView
    /** The latest dialog shown, or null when none was (getLatestDialog may throw then). */
    private fun latestDialog() = runCatching { ShadowDialog.getLatestDialog() }.getOrNull()
    private fun tapIn(tag: String) { ShotKit.tagged(dialogRoot(), tag).performClick(); settle() }
    private fun text(v: View): String = (if (v is TextView) v.text.toString() + "\n" else "") + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { text(g.getChildAt(it)) } } ?: "")
    private fun plain(s: String) = s.replace('\u00A0', ' ')
    private fun latestSheet(): View { settle(); return ShotKit.find(dialogRoot()) { (it.tag as? String)?.startsWith("sheet") == true }!! }
    /** The activity's content frame: the kit sheets (tag "sheet-overlay" around the sheet) are shown in it, and the screen itself is in it. */
    private fun content(a: Activity): FrameLayout = a.findViewById(android.R.id.content)
    private fun sheetIn(a: Activity, tag: String): View? = ShotKit.find(content(a)) { it.tag == tag }
    private fun tapSheet(a: Activity, tag: String) { ShotKit.tagged(content(a), tag).performClick(); settle() }
    private fun closeSheet(a: SessionActivity) { a.curvesScreen.sheet?.dismiss(); settle() }
    private fun closeDialog() { ShadowDialog.getLatestDialog()?.dismiss(); settle() }
    private fun header(a: SessionActivity): ViewGroup = a.shellView.root.getChildAt(0) as ViewGroup
    private fun tagsOf(v: View, pred: (String) -> Boolean) = ShotKit.findAll(v, { (it.tag as? String)?.let(pred) == true }).map { it.tag as String }

    private val takenAt get() = FakeSession.at(9, 10)
    /** The speaker's last undo entry; by default the apply of curve-1 (the label the app writes: `apply <curve name> (<how>)`). */
    private fun snapshot(label: String? = null, s: SavedSession? = null) =
        AppState.snapshots.push(DspSnapshot("up_living", label ?: "apply ${s!!.let { x -> x.displayName(x.curveOf("curve-1")!!) }} (saved session)", takenAt, Fake.dsp()))

    /** The fake saved session. curve-1 was fitted from 3 spots, curve-2 (Harman) from 2; [oneSpot] adds curve-3, fitted from 1 spot. */
    private fun world(oneSpot: Boolean = false): Pair<SavedSession, Map<String, FitOutcome>> {
        val (s, out) = Fake.savedSession()
        val o = HashMap(out)
        s.syncTree()
        if (oneSpot) {
            val c = s.addCurve(Fake.settings.copy(target = BuiltInTargets.BK_1974), 1_764_000_000_000L)
            val p = FitParams(c.settings, listOf(0)); val fo = Retune.fit(s, p)
            s.addFit(Retune.toStored("fit-9", 1_764_000_100_000L, p, fo), c.id); o["fit-9"] = fo
        }
        return s to o
    }

    /** [undo]: the speaker has an undo entry (saved at [takenAt]), so the applied footer offers Undo. */
    private fun saved(s: SavedSession, out: Map<String, FitOutcome>, applied: Boolean? = null, undo: Boolean = false, undoLabel: String? = null): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("id", s.id)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also {
            if (undo) snapshot(undoLabel, s) else while (AppState.snapshots.pop("up_living") != null) { /* none left over from another test */ }
            if (applied != null) it.previewApplied = { _, _, want -> if (applied) FakeSession.applied(want) else FakeSession.notApplied(AppEq(FakeSession.older(want.bands)), want) }
            it.previewSaved(s, out); settle()
        }
    }

    private fun openCurve(a: SessionActivity, id: String) { a.showScreen("eq"); a.curvesScreen.showTree(); tap(a, "node-$id") }

    // ------------------------------------------------------------------------------------------------------------ the pushed screen

    @Test fun `the header shows the curve and its back goes to the tree, on the tree it goes to the speaker`() {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        val (s, out) = world(); val a = saved(s, out)
        a.showScreen("eq"); lay(a.shellView.root)
        val back = ShotKit.tagged(a.shellView.root, "header-back")
        assertEquals("Back to the speaker", back.contentDescription)
        assertTrue(plain(text(header(a))).contains("Living Room"))
        assertEquals("the bar is there on the EQ tab", listOf("bar-measure", "bar-results", "bar-eq"), tagsOf(a.shellView.root) { it.startsWith("bar-") })
        tap(a, "node-curve-2")
        assertEquals("curve-2", a.curvesScreen.openNodeId)
        assertTrue("the bar is hidden while a curve is open", tagsOf(a.shellView.root) { it.startsWith("bar-") }.isEmpty())
        val h = plain(text(header(a)))
        assertTrue(h, h.contains("Harman\n") && h.contains("Living Room · session 6:58 PM"))
        assertFalse("no Session pill on a curve", h.contains("Session 6:58"))
        assertEquals("Back to all curves", ShotKit.tagged(a.shellView.root, "header-back").contentDescription)
        assertFalse("the chip is gone", plain(text(a.shellView.root)).contains("All curves"))
        assertTrue("no chip, no second menu", tagsOf(a.shellView.root) { it == "back" || it == "menu" || it == "node-name" }.isEmpty())
        // ‹ goes to the tree, not to the speaker
        tap(a, "header-back")
        assertNull(a.curvesScreen.openNodeId); assertFalse(a.isFinishing)
        assertEquals("Back to the speaker", ShotKit.tagged(a.shellView.root, "header-back").contentDescription)
        assertTrue(plain(text(header(a))).contains("Living Room"))
        assertTrue("the bar is back on the tree", tagsOf(a.shellView.root) { it == "bar-eq" }.size == 1)
        // on the tree it goes back to the speaker's page (the session closes)
        tap(a, "header-back")
        assertTrue("the speaker", a.isFinishing)
        done()
    }

    @Test fun `the system Back key still goes from a curve to the tree`() {
        val (s, out) = world(); val a = saved(s, out)
        openCurve(a, "curve-2"); assertEquals("curve-2", a.curvesScreen.openNodeId)
        @Suppress("DEPRECATION") a.onBackPressed(); settle()
        assertNull(a.curvesScreen.openNodeId); assertFalse(a.isFinishing)
        done()
    }

    @Test fun `the header shows the curve on the EQ tab only and a refine pass by its full name`() {
        val (s, out) = world(); val a = saved(s, out)
        openCurve(a, "curve-2")
        a.showScreen("results")
        assertTrue(plain(text(header(a))).contains("volume"))   // the session header again
        a.showScreen("eq")
        assertTrue(plain(text(header(a))).contains("Harman\n"))
        done()
    }

    @Test fun `one more menu in the header holds the curve items and the session items, the red deletes last, and no Undo`() {
        val (s, out) = world()
        val a = saved(s, out, applied = true, undo = true)
        openCurve(a, "curve-2")
        assertEquals("exactly one ⋯ on the screen", 1, ShotKit.findAll(a.shellView.root, { it is TextView && it.text.toString() == "\u22EF" }).size)
        tap(a, "header-menu")
        val t = plain(text(dialogRoot()))
        listOf("Refine this curve", "Copy filters as text", "Save as preset", "Rename curve", "Delete curve", "Export session", "Export to…", "Session details", "Delete session", "This curve", "Session").forEach {
            assertTrue("$it in: $t", t.contains(it))
        }
        assertFalse("Compare curves is on the EQ tab now, not in the curve's menu: $t", t.contains("Compare curves"))
        assertFalse(t, t.contains("Undo"))
        assertFalse("Listen and compare lives on the speaker's page now: $t", t.contains("Compare presets"))
        val items = tagsOf(dialogRoot()) { it.startsWith("menu-") && !it.endsWith("-label") && it != "menu-group" }
        assertEquals(items.toString(), listOf("menu-delete-curve", "menu-delete-session"), items.takeLast(2))
        assertTrue("curve items come before session items", items.indexOf("menu-preset") < items.indexOf("menu-export"))
        assertEquals("the curve's own items first, in order: $items", listOf("menu-refine", "menu-rename", "menu-copy", "menu-preset"), items.filter { it in setOf("menu-refine", "menu-rename", "menu-copy", "menu-preset") })
        assertTrue(items.toString(), "menu-session-details" in items && "menu-compare-presets" !in items && items.indexOf("menu-session-details") < items.indexOf("menu-delete-curve"))
        val pal = Pal.of(a)
        assertEquals(pal.danger, (ShotKit.tagged(dialogRoot(), "menu-delete-curve-label") as TextView).currentTextColor)
        assertEquals(pal.danger, (ShotKit.tagged(dialogRoot(), "menu-delete-session-label") as TextView).currentTextColor)
        assertTrue("no Compare curves item on a curve ($items)", "menu-compare" !in items)
        // the items still work: Delete session asks first
        tapIn("menu-delete-session")
        val d = plain(text(dialogRoot())); assertTrue(d, d.contains("Delete this session?"))
        closeDialog()
        // the tree: the session menu as before
        a.curvesScreen.showTree(); tap(a, "header-menu")
        val tt = plain(text(dialogRoot()))
        assertTrue(tt, tt.contains("Export session") && tt.contains("Session details") && tt.contains("Delete session") && !tt.contains("Compare curves") && !tt.contains("Rename curve") && !tt.contains("Compare presets"))
        assertEquals(listOf("menu-export", "menu-export-to", "menu-session-details", "menu-delete-session"), tagsOf(dialogRoot()) { it.startsWith("menu-") && !it.endsWith("-label") && it != "menu-group" })
        done()
    }

    // ------------------------------------------------------------------------------------------------------------ footer

    @Test fun `when applied there is a greyed Applied button with its time and an Undo button beside it that opens the sheet saying what it restores`() {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        val (s, out) = world()
        val a = saved(s, out, applied = true, undo = true)
        openCurve(a, "curve-1")
        val ap = ShotKit.tagged(a.shellView.root, "apply") as TextView
        assertFalse("greyed", ap.isEnabled); assertEquals("Applied · 9:14 AM", ap.text.toString())
        val un = ShotKit.tagged(a.shellView.root, "undo") as TextView
        assertTrue(un.isEnabled)
        assertEquals("the button says only Undo; the sheet says what it restores", "Undo", plain(un.text.toString()))
        lay(a.shellView.root)
        assertSame("Applied and Undo sit in one row", ap.parent, un.parent)
        assertTrue("Undo is to the right of Applied (${ap.left}..${ap.right} / ${un.left}..${un.right})", un.left >= ap.right)
        val dp48 = RuntimeEnvironment.getApplication().resources.displayMetrics.density * 48
        assertTrue("Applied >= 48 dp tall: ${ap.height}", ap.height >= dp48); assertTrue("Undo >= 48 dp tall: ${un.height}", un.height >= dp48)
        // the sheet it opens: what Undo puts back, before anything is written
        tap(a, "undo")
        val sh = sheetIn(a, "sheet-undo"); assertNotNull("Undo opens the Undo sheet", sh)
        val st = plain(text(sh!!))
        assertTrue(st, st.contains("Undo on Living Room?") && st.contains("before 9:10 AM"))
        assertTrue("it says what it restores: $st", st.contains("Restores"))
        assertNotNull(ShotKit.tagged(sh, "undo-confirm")); assertNotNull(ShotKit.tagged(sh, "undo-cancel"))
        closeSheet(a)
        val t = plain(text(a.shellView.root))
        assertFalse(t, t.contains("On speaker") || t.contains("plays now") || t.contains(Regex("\\bnew\\b")))
        assertFalse("no Undo last apply anywhere", t.contains("Undo last apply"))
        done()
    }

    @Test fun `the footer offers Undo only when the last entry is the apply of this curve, not a switch-off or another curve's apply`() {
        val (s, out) = world()
        val other = s.displayName(s.curveOf("curve-2")!!)
        for (label in listOf("disable ours (raw measurement)", "switch other EQ back on", "apply $other (saved session)", "re-enable ours (refine measurement)")) {
            val a = saved(s, out, applied = true, undo = true, undoLabel = label)
            openCurve(a, "curve-1")
            val ap = ShotKit.tagged(a.shellView.root, "apply") as TextView
            assertFalse("$label: greyed", ap.isEnabled); assertTrue("$label: Applied", ap.text.toString().startsWith("Applied"))
            assertTrue("$label: no Undo that would undo something else", tagsOf(a.shellView.root) { it == "undo" }.isEmpty())
            lay(a.shellView.root)   // the footer was redrawn by the tap: widths exist only after a layout pass
            assertTrue("$label: Applied takes the whole row (${ap.width} of ${a.shellView.root.width})", ap.width > a.shellView.root.width * 0.9)
            done()
        }
        // and the apply of this very curve does offer it
        val a = saved(s, out, applied = true, undo = true)
        openCurve(a, "curve-1")
        assertEquals(1, tagsOf(a.shellView.root) { it == "undo" }.size)
        done()
    }

    @Test fun `the undo offer matches the apply label of exactly this curve`() {
        assertTrue(UndoOffer.isApplyOf("apply Harman (saved session)", "Harman"))
        assertTrue(UndoOffer.isApplyOf("apply Harman (raw)", "Harman"))
        assertFalse(UndoOffer.isApplyOf("apply Harman 2 (raw)", "Harman"))
        assertFalse(UndoOffer.isApplyOf("disable ours (raw measurement)", "Harman"))
        assertFalse(UndoOffer.isApplyOf(null, "Harman")); assertFalse(UndoOffer.isApplyOf("apply Harman (raw)", null))
    }

    @Test fun `applied with nothing to undo the Applied button takes the whole row`() {
        val (s, out) = world(); val a = saved(s, out, applied = true)   // no snapshot pushed
        openCurve(a, "curve-1")
        val ap = ShotKit.tagged(a.shellView.root, "apply") as TextView
        assertFalse(ap.isEnabled)
        assertTrue(tagsOf(a.shellView.root) { it == "undo" }.isEmpty())
        lay(a.shellView.root)   // the footer was redrawn by the tap: widths exist only after a layout pass
        assertTrue("${ap.width} of ${a.shellView.root.width}", ap.width > a.shellView.root.width * 0.9)
        done()
    }

    @Test fun `when not applied there is one filled Apply button, no Undo`() {
        val (s, out) = world(); val a = saved(s, out, applied = false, undo = true)
        openCurve(a, "curve-1")
        val ap = ShotKit.tagged(a.shellView.root, "apply") as TextView
        assertTrue(ap.isEnabled); assertTrue(ap.text.toString(), Regex("Apply \\d+ filters? to Living Room").matches(plain(ap.text.toString())))
        assertTrue("Undo belongs to the applied state", tagsOf(a.shellView.root) { it == "undo" }.isEmpty())
        done()
    }

    @Test fun `tapping Undo opens the Undo sheet, and only the sheet's Undo runs it`() {
        val (s, out) = world(); val a = saved(s, out, applied = true, undo = true)
        openCurve(a, "curve-1")
        val dialogBefore = runCatching { ShadowDialog.getLatestDialog() }.getOrNull()
        tap(a, "undo")
        assertNotNull("the sheet opens", sheetIn(a, "sheet-undo"))
        assertSame("nothing was undone by the first tap: no dialog, no work", dialogBefore, runCatching { ShadowDialog.getLatestDialog() }.getOrNull())
        // Cancel closes it and still undoes nothing
        tapSheet(a, "undo-cancel")
        assertNull(sheetIn(a, "sheet-undo")); assertSame(dialogBefore, runCatching { ShadowDialog.getLatestDialog() }.getOrNull())
        tap(a, "undo"); assertNotNull(sheetIn(a, "sheet-undo"))
        tapSheet(a, "undo-confirm")
        assertNull("the sheet closes on Undo", sheetIn(a, "sheet-undo"))
        // the work runs on the screen's worker thread; with no speaker connected it ends in an error dialog, which proves it started
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline && latestDialog()?.isShowing != true) { Thread.sleep(50); settle() }
        val d = latestDialog()
        val shown = if (d != null && d.isShowing) plain(text(dialogRoot())) else ""
        val banner = plain(a.uiView.banner.text.toString())   // "Undoing…" while it runs, "Undoing failed: …" after
        assertFalse("no 'Restore ... DSP setup from before' question: $shown", shown.contains("Restore") && shown.contains("from before"))
        assertTrue("the undo was started by the sheet's Undo: dialog '$shown', banner '$banner'", shown.contains("Undoing") || banner.contains("Undoing"))
        done()
    }

    @Test fun `when the live DSP differs from what the app wrote the Undo anyway question is asked`() {
        val (s, out) = world(); val a = saved(s, out, applied = true, undo = true)
        openCurve(a, "curve-1")
        val snap = AppState.snapshots.last("up_living")!!
        a.undoResult(snap, UndoResult.LiveChanged("settings changed: input_gain"), force = false); settle()
        val dlg = ShadowDialog.getLatestDialog() as AlertDialog
        val t = plain(text(dialogRoot()))
        assertTrue(t, t.contains("Undo?") && t.contains("The speaker's DSP changed after this app applied its fit"))
        assertEquals("Keep current settings", dlg.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals(DialogRole.EXPECTED, dlg.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        val any = listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).map { dlg.getButton(it) }.single { it.text.toString() == "Undo anyway" }
        assertEquals(DialogRole.ALTERNATIVE, any.tag)
        done()
    }

    // ------------------------------------------------------------------------------------------------------------ from N spots

    @Test fun `the fit screen says From N spots under the settings and target lines, with the fit range, and the warning before the chart at 1 and 2 spots but not at 3`() {
        val (s, out) = world(oneSpot = true); val a = saved(s, out)
        val warning = "A fit from fewer than 3 spots fits the bass modes of one spot and may not suit other spots."
        for ((id, n, lead) in listOf(Triple("curve-3", 1, "From 1 spot"), Triple("curve-2", 2, "From 2 spots"), Triple("curve-1", 3, "From 3 spots"))) {
            openCurve(a, id)
            val from = plain((ShotKit.tagged(a.shellView.root, "from-spots") as TextView).text.toString())
            assertTrue(from, from.startsWith("$lead · fit range ") && from.contains(" Hz–") && from.endsWith("kHz"))   // an en dash between the two ends
            assertFalse("no planned count, no N of M: $from", from.contains(" of "))
            val all = ShotKit.findAll(a.shellView.root, { true }); val order = all.mapNotNull { it.tag as? String }
            // the fit-screen order: settings line, target, From N spots, (the warning,) the chart, then the choices
            val inOrder = listOf("fit-settings", "target-line", "from-spots") + (if (n < 3) listOf("few-spots-warning") else emptyList()) + listOf("chart", "seg-0")
            val at = inOrder.map { order.indexOf(it) }
            assertTrue("every one of $inOrder is on the screen: $order", at.all { it >= 0 })
            assertEquals("in this order: $inOrder at $at in $order", at.sorted(), at)
            val row = plain(text(ShotKit.tagged(a.shellView.root, "fit-settings")))
            assertFalse("the range moved out of the settings line: $row", row.contains("fit range") || Regex("fit \\d").containsMatchIn(row))
            val warn = tagsOf(a.shellView.root) { it == "few-spots-warning" }
            if (n < 3) {
                assertEquals(1, warn.size)
                val card = ShotKit.tagged(a.shellView.root, "few-spots-warning")   // the amber card: title "From 2 spots", then the warning
                val w = ShotKit.find(card) { it is TextView && it.text.toString() == warning } as TextView?
                assertNotNull("the card says: $warning", w)
                assertTrue("titled with the count: ${plain(text(card))}", plain(text(card)).startsWith(lead))
                assertFalse("no 'Warning:' lead", w!!.text.toString().startsWith("Warning") || plain(text(card)).startsWith("Warning"))
                assertTrue("before the chart, which comes before the choices: $order", order.indexOf("few-spots-warning") < order.indexOf("chart") && order.indexOf("chart") < order.indexOf("seg-0"))
            } else assertTrue(warn.isEmpty())
            a.curvesScreen.showTree()
        }
        done()
    }

    @Test fun `the Apply sheet says From N spots and the warning under it, and Apply stays enabled`() {
        val (s, out) = world(oneSpot = true); val a = saved(s, out, applied = false)
        val warning = "A fit from fewer than 3 spots fits the bass modes of one spot and may not suit other spots."
        for ((id, text) in listOf("curve-3" to "From 1 spot", "curve-2" to "From 2 spots", "curve-1" to "From 3 spots")) {
            openCurve(a, id); tap(a, "apply")
            val root = sheetIn(a, "sheet-apply")!!   // a kit sheet over the content frame, not a dialog
            assertEquals(text, plain((ShotKit.tagged(root, "apply-from-spots") as TextView).text.toString()))
            val order = ShotKit.findAll(root, { true }).mapNotNull { it.tag as? String }
            if (text != "From 3 spots") {
                val card = ShotKit.tagged(root, "apply-few-spots")   // amber card: "From N spots" title, then the warning
                assertNotNull(warning, ShotKit.find(card) { it is TextView && it.text.toString() == warning })
                // under "From N spots", before the filter table (apply-diff is the sheet's whole body, so the table is the next marker)
                assertTrue(order.toString(), order.indexOf("apply-from-spots") < order.indexOf("apply-few-spots") && order.indexOf("apply-few-spots") < order.indexOf("apply-bands"))
            } else assertTrue(tagsOf(root) { it == "apply-few-spots" }.isEmpty())
            assertTrue("Apply is never blocked", ShotKit.tagged(root, "apply-confirm").isEnabled)
            tapSheet(a, "apply-cancel"); assertNull(sheetIn(a, "sheet-apply")); a.curvesScreen.showTree()
        }
        done()
    }

    @Test fun `the tree has no On speaker pill and keeps the Applied wording of its rows`() {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        val (s, out) = world(); val a = saved(s, out, applied = true)
        a.showScreen("eq"); a.curvesScreen.showTree(); lay(a.shellView.root)
        val t = plain(text(a.shellView.root))
        assertFalse(t, t.contains("On speaker"))
        // the Applied wording: the state card's "Applied 7:04 PM" and the Applied badge on the curve's row (the old one-line "Applied 9:14 AM · 15 filters" is gone)
        assertTrue(t, Regex("Applied \\d+:\\d\\d [AP]M").containsMatchIn(t))
        val row = plain(text(ShotKit.tagged(a.shellView.root, "node-curve-1")))
        assertTrue(row, row.contains("Applied") && Regex("\\d+ filters?").containsMatchIn(row))
        done()
    }

    @Test fun `the tree starts with the On the speaker now card, with Undo only when the speaker has an undo entry`() {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        val (s, out) = world(); val a = saved(s, out, applied = true)   // the session applied curve-1; no undo entry
        a.showScreen("eq"); a.curvesScreen.showTree(); lay(a.shellView.root)
        val t = plain(text(a.shellView.root))
        assertTrue(t, t.contains("On the speaker now", ignoreCase = true))   // the card's heading is set in capitals
        val order = ShotKit.findAll(a.shellView.root, { true }).mapNotNull { it.tag as? String }
        assertTrue("the card comes before Measurement (the root of the tree): $order", order.indexOf("eq-on-speaker") in 0 until order.indexOf("root"))
        val card = plain(text(ShotKit.tagged(a.shellView.root, "eq-on-speaker")))
        assertTrue(card, card.contains(plain(a.curvesScreen.nodeName("curve-1"))) && card.contains("Applied "))
        assertTrue("nothing to undo: no Undo button", tagsOf(a.shellView.root) { it == "eq-undo" }.isEmpty())
        done()
        val b = saved(s, out, applied = true, undo = true)
        b.showScreen("eq"); b.curvesScreen.showTree(); lay(b.shellView.root)
        val un = ShotKit.tagged(b.shellView.root, "eq-undo") as TextView
        assertEquals("Undo", plain(un.text.toString())); assertTrue(un.isEnabled)
        tap(b, "eq-undo")   // it opens the Undo sheet, it does not undo
        assertNotNull(sheetIn(b, "sheet-undo")); closeSheet(b)
        done()
    }

    @Test fun `the EQ tab offers no Undo for an undo entry this session did not write`() {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        // this session applied curve-1, but the speaker's last undo entry is another session's apply: Undo is the speaker page's, not this tab's
        val (s, out) = world(); val a = saved(s, out, applied = true, undo = true, undoLabel = "apply Another curve (saved session)")
        a.showScreen("eq"); a.curvesScreen.showTree(); lay(a.shellView.root)
        assertNotNull(ShotKit.find(a.shellView.root) { it.tag == "eq-on-speaker" })
        assertTrue("no Undo beside this session's node", tagsOf(a.shellView.root) { it == "eq-undo" }.isEmpty())
        // the same for a raw measurement's switch-off
        done()
        val b = saved(s, out, applied = true, undo = true, undoLabel = "disable ours (raw)")
        b.showScreen("eq"); b.curvesScreen.showTree(); lay(b.shellView.root)
        assertTrue(tagsOf(b.shellView.root) { it == "eq-undo" }.isEmpty())
        done()
    }

    @Test fun `an unfitted curve keeps its Not fitted yet pill`() {
        val (s, out) = world(); val a = saved(s, out)
        a.showScreen("eq"); a.curvesScreen.showAddCurve(); settle(); tapSheet(a, "opt-B&K"); tapSheet(a, "add-curve-confirm")
        lay(a.shellView.root)
        assertEquals("Not fitted yet", (ShotKit.tagged(a.shellView.root, "node-pill") as TextView).text.toString())
        // no fit yet: the From line names the spots the fit WILL use (it still has no fit range to claim from a result), and the target line says so
        val from = plain((ShotKit.tagged(a.shellView.root, "from-spots") as TextView).text.toString())
        assertTrue(from, from.startsWith("From ${a.sessionRecord!!.positions.size} spot"))
        assertTrue(plain((ShotKit.tagged(a.shellView.root, "target-line") as TextView).text.toString()).endsWith("not fitted yet"))
        assertTrue("nothing to apply or undo before the fit", tagsOf(a.shellView.root) { it == "apply" || it == "undo" || it == "chart" || it == "seg-0" }.isEmpty())
        done()
    }

    // ------------------------------------------------------------------------------------------------------------ screenshots

    private lateinit var tag: String
    private fun screen(a: Activity, shell: Shell, name: String, full: Boolean = false) { shell.show(); ShotKit.screen(a, shell, "cur-$name", tag); if (full) ShotKit.full(a, shell, "cur-$name", tag) }
    /** A dialog-based sheet (the ⋯ menu). */
    private fun sheet(a: Activity, shell: Shell, name: String) { ShotKit.sheetView(a, shell, latestSheet(), "cur-$name", tag); closeDialog() }
    /** The kit sheet the curve screen just showed (Apply, Undo, Fit settings...): a view over the content frame. */
    private fun kitSheet(a: SessionActivity, name: String) { settle(); val sh: BottomSheetView = a.curvesScreen.sheet!!; ShotKit.sheetView(a, a.shellView, sh, "cur-$name", tag); closeSheet(a) }

    private fun shots(t: String) {
        tag = t
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        ShotKit.dir(tag).listFiles()?.filter { it.name.startsWith("cur-") }?.forEach { it.delete() }
        run {   // (a) applied: greyed Applied + Undo, the menu merged, the tree
            val (s, out) = world(); val a = saved(s, out, applied = true, undo = true)
            openCurve(a, "curve-1"); screen(a, a.shellView, "01-curve-applied-undo", full = true)
            tap(a, "header-menu"); sheet(a, a.shellView, "03-curve-menu-merged")
            a.curvesScreen.showTree(); screen(a, a.shellView, "06-tree", full = true)
            done()
        }
        run {   // (b) not applied; (d) the fit screen at 2 spots with the warning; (e) its Apply sheet
            val (s, out) = world(); val a = saved(s, out, applied = false)
            openCurve(a, "curve-2"); screen(a, a.shellView, "02-curve-not-applied")
            screen(a, a.shellView, "04-fit-2-spots-warning", full = true)
            tap(a, "apply"); kitSheet(a, "05-apply-sheet-2-spots")
            done()
        }
        run {   // one spot, and an unfitted curve
            val (s, out) = world(oneSpot = true); val a = saved(s, out, applied = false)
            openCurve(a, "curve-3"); screen(a, a.shellView, "07-fit-1-spot-warning")
            tap(a, "apply"); kitSheet(a, "08-apply-sheet-1-spot")
            done()
        }
    }
}
