package app.roomeq.android.ui

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.SpeakerActivity
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.appliedNodeId
import app.roomeq.android.ma.HighPass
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

/**
 * The session in its three tabs (Measure, Results, EQ), opened as the activity opens them: screenshots of every tab and sheet (light and dark) and the
 * navigation: the bottom bar, a spot to its results, the tree to a node and back, the sheets, and that a saved session opens the same tabs.
 * Nothing here reaches Music Assistant (preview mode).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SessionScreensTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun shotsLight() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun shotsDark() = shots("dark")

    private val controllers = ArrayList<ActivityController<SessionActivity>>()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun live(id: String = "up_living", name: String = "Living Room"): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", id).putExtra("name", name)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { settle() }
    }

    private fun saved(configure: (SavedSession) -> Unit = {}): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("id", "s3")
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        val a = c.setup().get()
        val (s, out) = Fake.savedSession(); configure(s)
        a.previewSaved(s, out); settle()
        return a
    }

    /** The header's More menu carries Export, Export to... and a red Delete session that asks first, then removes the saved file and leaves. */
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun menuHasExportAndDeleteSession() {
        val a = saved()
        val sid = a.sessionRecord!!.id
        app.roomeq.android.AppState.sessionStore.save(a.sessionRecord!!)
        assertEquals(1, app.roomeq.android.AppState.sessionStore.list().count { it.id == sid })
        // the session's own ⋯ (header) on every screen, also on a curve's page; the curve's ⋯ does not export
        for (k in listOf("measure", "results", "eq")) {
            tapBar(a, k); tap(a, "header-menu")
            val t = text(dialogRoot()); assertTrue("$k: $t", t.contains("Export session") && t.contains("Session details") && t.contains("Delete session"))
            assertFalse("$k: Listen and compare lives on the speaker page: $t", t.contains("Compare presets"))
            ShadowDialog.getLatestDialog().dismiss(); settle()
        }
        val firstNode = run { ShotKit.layout(a.shellView.root, a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels); ShotKit.find(a.shellView.root) { (it.tag as? String)?.startsWith("node-") == true }!!.tag as String }
        tap(a, firstNode); tap(a, "header-menu")
        run {   // one merged ⋯ on a curve's page: the curve's items and the session's (Compare curves is on the EQ tab now)
            val m = text(dialogRoot())
            assertTrue(m, m.contains("Refine this curve") && m.contains("Copy filters as text") && m.contains("Export session") && m.contains("Delete session"))
            assertFalse(m, m.contains("Compare curves"))
        }
        ShadowDialog.getLatestDialog().dismiss(); settle()
        tap(a, "header-menu")
        val labels = text(dialogRoot())
        assertTrue(labels, labels.contains("Export session") && labels.contains("Export to\u2026") && labels.contains("Delete session"))
        val del = ShotKit.tagged(dialogRoot(), "menu-delete-session")
        assertEquals("the delete item is red", Pal.of(a).danger, ((del as ViewGroup).getChildAt(0) as TextView).currentTextColor)
        del.performClick(); settle()
        val d = text(dialogRoot())
        assertTrue(d, d.contains("Delete this session?") && d.contains("This can't be undone") && d.contains("The speaker's EQ is not changed"))
        assertEquals("asking deletes nothing", 1, app.roomeq.android.AppState.sessionStore.list().count { it.id == sid })
        ShotKit.find(dialogRoot()) { it is TextView && it.text.toString() == "Delete" }!!.performClick(); settle()
        assertEquals("the saved file is gone", 0, app.roomeq.android.AppState.sessionStore.list().count { it.id == sid })
        assertTrue("the session screen closed", a.isFinishing)
        done()
    }

    /** The export of a reopened saved session is the measurement's log, then a marker, then this opening; the calibration is the one stored. */
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun exportOfAReopenedSessionKeepsItsMeasurement() {
        val stored = listOf("6:58:47 PM session opened: Living Room (up_living), RAW, app v0.3.1, screen kept on",
            "6:58:50 PM Test sounds: started the https server at 192.0.2.10 (private network)",
            "7:01:10 PM Spot 1 (MLP) done: signal -24.5 dBFS, noise -71.2 dBFS, peak -9.8 dBFS, clipped 0",
            "7:20:00 PM Test sounds: server stopped (22 requests served, 0 connections refused)")
        val a = saved { it.log = stored; it.streamLine = "Stream check: OK: sound effect, DSP enabled with 2 filters, 48 kHz" }
        val txt = a.exportText()!!
        val o = kotlinx.serialization.json.Json.parseToJsonElement(txt) as kotlinx.serialization.json.JsonObject
        fun str(k: String) = (o[k] as kotlinx.serialization.json.JsonPrimitive).content
        assertTrue(str("calibration"), str("calibration").startsWith("calibration.txt"))
        assertTrue(str("stream_text").startsWith("Stream check: OK"))
        val ev = (o["events"] as kotlinx.serialization.json.JsonArray).map { (it as kotlinx.serialization.json.JsonPrimitive).content }
        // the export redacts addresses: the phone's own address becomes <phone>
        assertEquals(stored.map { it.replace("192.0.2.10", "<phone>") }, ev.take(stored.size))
        assertTrue(ev.none { it.contains("192.0.2.10") })
        assertEquals(app.roomeq.android.engine.REOPENED_MARKER, ev[stored.size])
        assertTrue(ev.last().contains("session export requested"))
        assertEquals(2, (o["serving_log"] as kotlinx.serialization.json.JsonArray).size)
        val rec = o["measurement_record"] as kotlinx.serialization.json.JsonObject
        assertEquals("saved session, reopened", (rec["source"] as kotlinx.serialization.json.JsonPrimitive).content)
        done()
    }

    private fun done() { controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear() }

    private fun all(v: View, f: (View) -> Boolean): List<View> = (if (f(v)) listOf(v) else emptyList()) +
        ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it), f) } } ?: emptyList())
    private fun text(v: View): String = (if (v is TextView) v.text.toString() + "\n" else "") + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { text(g.getChildAt(it)) } } ?: "")
    /** A tree node of the EQ tab is tagged on the TreeNode, but its tap listener is on the card inside it. */
    private fun tap(a: SessionActivity, tag: String) {
        ShotKit.layout(a.shellView.root, a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels)
        ShotKit.tagged(a.shellView.root, tag).let { (if (it is app.roomeq.android.ui.kit.TreeNode) it.card else it).performClick() }; settle()
    }
    private fun tapBar(a: SessionActivity, key: String) { a.shellView.barButton(key)!!.performClick(); settle() }
    private fun dialogRoot(): View = ShadowDialog.getLatestDialog().window!!.decorView
    private fun content(a: SessionActivity): FrameLayout = a.findViewById(android.R.id.content)
    /** A kit sheet (add a curve, apply, refine, fit settings...): a view over the content frame, the one [CurvesScreen.sheet] holds. */
    private fun kitShot(a: SessionActivity, name: String, tag: String) {
        settle()
        val sh = a.curvesScreen.sheet ?: error("$name: the screen showed no kit sheet")
        check(sh.isShowing) { "$name: the kit sheet is not showing" }
        ShotKit.sheetView(a, a.shellView, sh, name, tag)
        sh.dismiss(); settle()
    }
    private fun tapIn(tag: String) { ShotKit.tagged(dialogRoot(), tag).performClick(); settle() }
    private fun sheetShot(a: SessionActivity, name: String, tag: String) {
        settle()
        val d = ShadowDialog.getLatestDialog()
        val sh = ShotKit.find(d.window!!.decorView) { (it.tag as? String)?.startsWith("sheet") == true } ?: error("$name: no sheet in the latest dialog (showing=${d.isShowing}): ${text(d.window!!.decorView).take(200)}")
        ShotKit.sheetView(a, a.shellView, sh, name, tag)
    }
    private fun screenText(a: SessionActivity) = text(a.shellView.root)

    // ---------------------------------------------------------------- screenshots

    private fun shots(tag: String) {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        ShotKit.dir(tag).listFiles()?.filter { it.name.startsWith("s-") }?.forEach { it.delete() }

        // the Measure tab before the first spot: the "Before you measure" checklist at the top
        run {
            val a = live(); a.previewVolume(85.0)
            a.previewMic(true, Fake.cal, "calibration.txt", Fake.level)
            a.previewOtherEq(Fake.otherEqLive, listOf("input gain +3 dB"), 1 to HighPass(24, 30.0))
            ShotKit.screen(a, a.shellView, "s-01-measure-checklist", tag)
            for ((row, name) in listOf("vol" to "s-02-checklist-volume", "hp" to "s-03-checklist-highpass", "oeq" to "s-04-checklist-other-eq", "mic" to "s-05-checklist-mic", "mode" to "s-06-checklist-method")) {
                a.measureTab.openRow(row); settle(); val sh = a.measureTab.openSheet!!; ShotKit.sheet(a, a.shellView, sh, name, tag); sh.dismiss(); settle()
            }
            // not checked yet
            val b = live(); b.previewVolume(85.0); ShotKit.screen(b, b.shellView, "s-07-checklist-mic-not-checked", tag)
            done()
        }
        // after the first spot: the checklist is one "Measured with" row
        run {
            val a = live(); a.previewMic(true, Fake.cal, "calibration.txt", Fake.level)
            a.previewSession(Fake.liveSession(Fake.positions))
            a.showScreen("measure"); ShotKit.screen(a, a.shellView, "s-11-measure", tag)
            a.previewMeasuring(true); settle(); ShotKit.screen(a, a.shellView, "s-12-measure-running", tag); a.previewMeasuring(false)
            tap(a, "spot-2"); ShotKit.screen(a, a.shellView, "s-13-results-spot3", tag)
            a.resultsScreen.tab = 0; a.resultsScreen.spot = 0; a.showScreen("results"); ShotKit.screen(a, a.shellView, "s-14-results-response", tag)
            a.showScreen("eq"); ShotKit.screen(a, a.shellView, "s-15-eq-before-fit", tag)
            a.curvesScreen.showAddCurve(); settle(); kitShot(a, "s-16-add-curve", tag)
            done()
        }
        // Results and EQ are greyed until the first spot, so the empty Results text is drawn by its tab directly
        run { val a = live(); a.showScreen("measure"); ShotKit.screen(a, a.shellView, "s-17-measure-empty", tag); a.resultsTab.bind(null); ShotKit.screen(a, a.shellView, "s-18-results-empty", tag); done() }
        // a saved session in the same screens
        run {
            val a = saved { it.otherEqState = Fake.otherEqState; it.otherEqRecorded = true; it.settings = it.settings.copy(highPass = HighPass(24, 30.0)) }
            a.previewLiveOtherEq(Fake.otherEqLive.map { it.copy(enabled = false) })
            ShotKit.screen(a, a.shellView, "s-20-saved-eq-tree", tag)
            a.showScreen("measure"); ShotKit.screen(a, a.shellView, "s-21-saved-measure", tag)
            a.showScreen("results"); ShotKit.screen(a, a.shellView, "s-23-saved-results", tag)
            a.showScreen("eq")
            val firstNode = a.curvesScreen.let { c -> ShotKit.layout(a.shellView.root, a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels); ShotKit.find(a.shellView.root) { (it.tag as? String)?.startsWith("node-") == true }!!.tag as String }
            tap(a, firstNode); ShotKit.screen(a, a.shellView, "s-24-saved-curve-detail", tag); ShotKit.full(a, a.shellView, "s-24-saved-curve-detail", tag)
            tap(a, "apply"); kitShot(a, "s-25-saved-apply", tag)
            tap(a, "header-menu"); sheetShot(a, "s-26-saved-menu", tag); ShadowDialog.getLatestDialog().dismiss(); settle()
            tap(a, "header-menu"); sheetShot(a, "s-29-session-menu", tag); ShadowDialog.getLatestDialog().dismiss(); settle()
            tap(a, "header-menu"); tapIn("menu-refine"); kitShot(a, "s-27-saved-refine", tag)   // Refine is in the curve's ⋯ menu
            tap(a, "fit-settings"); kitShot(a, "s-28-saved-fit-settings", tag)
            done()
        }
    }

    // ---------------------------------------------------------------- navigation

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the bottom bar switches the three tabs once there is a spot, and holds Results and EQ back until then`() {
        val a = live()
        assertEquals("measure", a.screenKey)
        for (k in listOf("measure", "results", "eq")) assertNotNull("bar-$k", ShotKit.find(a.shellView.root) { it.tag == "bar-$k" })
        // no spot yet: Results and EQ are greyed and do nothing
        for (k in listOf("results", "eq")) { assertFalse("$k is disabled", a.shellView.barButton(k)!!.isEnabled); tapBar(a, k); assertEquals("measure", a.screenKey) }
        assertTrue(a.shellView.barButton("measure")!!.isEnabled)
        a.previewSession(Fake.liveSession(Fake.positions)); settle()
        for (k in listOf("results", "eq")) assertTrue("$k is enabled after a spot", a.shellView.barButton(k)!!.isEnabled)
        for (k in listOf("measure", "results", "eq", "measure")) { tapBar(a, k); assertEquals(k, a.screenKey) }
        done()
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `a spot on the Measure screen opens its results`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions)); a.showScreen("measure"); settle()
        tap(a, "spot-2")
        assertEquals("results", a.screenKey)
        assertEquals(3, a.resultsScreen.spot)   // spot 3 (chip 0 is All spots)
        assertEquals(1, a.resultsScreen.tab)    // Quality
        done()
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the tree opens a node and the back chip returns to all curves`() {
        val a = saved()
        assertEquals("eq", a.screenKey)
        assertNull(a.curvesScreen.openNodeId)
        ShotKit.layout(a.shellView.root, a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels)
        val node = ShotKit.find(a.shellView.root) { (it.tag as? String)?.startsWith("node-") == true }!!.tag as String
        tap(a, node)
        assertEquals(node.removePrefix("node-"), a.curvesScreen.openNodeId)
        tap(a, "header-back")
        assertNull(a.curvesScreen.openNodeId)
        tapBar(a, "results"); tapBar(a, "eq")
        assertNull(a.curvesScreen.openNodeId)
        done()
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `each Before you measure row opens its sheet and Done closes it`() {
        val a = live(); a.previewMic(true, Fake.cal, "x.txt", Fake.level); a.previewVolume(40.0)
        assertTrue(screenText(a), screenText(a).contains("Before you measure", ignoreCase = true))
        for (row in listOf("vol", "hp", "oeq", "mic", "mode")) {
            tap(a, "row-$row")
            val sh = a.measureTab.openSheet
            assertNotNull(row, sh)
            assertTrue(row, sh!!.isShowing && (sh.tag as? String)?.startsWith("sheet") == true)
            ShotKit.tagged(sh, "done").performClick(); settle()
            assertNull("$row: Done closes it", a.measureTab.openSheet)
        }
        assertNull("the target is not asked in the checklist", ShotKit.find(a.shellView.root) { it.tag == "row-target" })
        assertFalse(screenText(a), "Target" in screenText(a))
        done()
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `a saved session opens the same tabs with the conditions read-only and EQ usable`() {
        val a = saved()
        tapBar(a, "measure")
        val t = screenText(a)
        assertTrue(t, "Measured with" in t && "New session with other conditions" in t)
        assertNotNull("the Measured with row", ShotKit.find(a.shellView.root) { it.tag == "measured-with" })
        assertFalse("a saved session has no checklist: $t", t.contains("Before you measure", ignoreCase = true))
        assertTrue("saved conditions are not editable", ShotKit.find(a.shellView.root) { it.tag == "row-vol" || it.tag == "row-hp" || it.tag == "row-oeq" } == null)
        tapBar(a, "results")
        assertNotNull(ShotKit.find(a.shellView.root) { it.tag == "tab-0" })
        tapBar(a, "eq")
        assertNotNull("Add a curve", ShotKit.find(a.shellView.root) { it.tag == "add-curve" })
        assertNotNull(ShotKit.find(a.shellView.root) { it.tag == "compare" })
        tap(a, "add-curve")
        assertNotNull("Add a curve opens its kit sheet", ShotKit.find(content(a)) { it.tag == "sheet-add-curve" }); assertTrue(a.curvesScreen.sheet!!.isShowing)
        a.curvesScreen.sheet!!.dismiss(); settle()
        assertNull(ShotKit.find(content(a)) { it.tag == "sheet-add-curve" })
        done()
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `no screen shows a spot count`() {
        val a = live(); a.previewMic(true, Fake.cal, "x.txt", Fake.level); a.previewSession(Fake.liveSession(Fake.positions))
        // a planned count ("spot 2 of 4", "3 of 5 spots") is never shown; the measured count and the advice ("3 spots is enough to fit") are
        val spots = Regex("\\bspot[s]? \\d+ of \\d+|\\bspot[s]? of \\d+|\\b\\d+ of \\d+ spots", RegexOption.IGNORE_CASE)
        for (k in listOf("measure", "results", "eq")) {
            tapBar(a, k); assertNull("$k: ${spots.find(screenText(a))?.value}", spots.find(screenText(a)))
            // the EQ tab's tree names its root once ("Measurement: N spots · M sweeps · no EQ"): the measured count of the spots kept
            if (k == "eq") {
                val rootRow = text(ShotKit.tagged(a.shellView.root, "root"))
                assertTrue("the root row names the ${Fake.positions.size} spots measured: $rootRow", rootRow.contains(Fmt.count(Fake.positions.size, "spot")))
            }
        }
        done()
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the Re-enable action is offered only while something is still off`() {
        val a = saved { it.otherEqState = Fake.otherEqState; it.otherEqRecorded = true }
        // still off: two filters this app switched off, both disabled on the speaker
        a.previewLiveOtherEq(listOf(
            app.roomeq.android.ma.OtherEqFilter(2, "parametric_eq", "h2", false, "parametric EQ with 5 bands"),
            app.roomeq.android.ma.OtherEqFilter(4, "convolution", "h4", false, "convolution (room correction, DRC-living.wav)")))
        ShotKit.layout(a.shellView.root, a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels)
        val node = ShotKit.find(a.shellView.root) { (it.tag as? String)?.startsWith("node-") == true }!!.tag as String
        tap(a, node); tap(a, "header-menu")
        assertTrue(text(dialogRoot()), "Re-enable other EQ" in text(dialogRoot()))
        ShadowDialog.getLatestDialog().dismiss(); settle()
        // everything is back on
        a.previewLiveOtherEq(listOf(
            app.roomeq.android.ma.OtherEqFilter(2, "parametric_eq", "h2", true, "parametric EQ with 5 bands"),
            app.roomeq.android.ma.OtherEqFilter(4, "convolution", "h4", true, "convolution (room correction, DRC-living.wav)")))
        tap(a, "header-menu")
        assertFalse(text(dialogRoot()), "Re-enable other EQ" in text(dialogRoot()))
        ShadowDialog.getLatestDialog().dismiss(); settle()
        done()
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the curve screen shows the other EQ line`() {
        val a = saved { it.otherEqState = Fake.otherEqState; it.otherEqRecorded = true }
        a.previewLiveOtherEq(listOf(app.roomeq.android.ma.OtherEqFilter(2, "parametric_eq", "h2", false, "parametric EQ with 5 bands"), app.roomeq.android.ma.OtherEqFilter(4, "convolution", "h4", false, "convolution")))
        ShotKit.layout(a.shellView.root, a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels)
        val node = ShotKit.find(a.shellView.root) { (it.tag as? String)?.startsWith("node-") == true }!!.tag as String
        tap(a, node)
        assertTrue(screenText(a), "Other EQ: switched off (2 filters)" in screenText(a))
        done()
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the speaker page has no separate Refine entry`() {
        val i = SpeakerActivity.intent(RuntimeEnvironment.getApplication(), FakeSession.NEUTRAL_ID, FakeSession.NEUTRAL_NAME).putExtra(HomeActivity.EXTRA_PREVIEW, true)
        val h = Robolectric.buildActivity(SpeakerActivity::class.java, i).setup().get(); settle()
        val t = text(h.findViewById<ViewGroup>(android.R.id.content))
        assertFalse(t, "Refine the current EQ" in t)
        assertTrue(t, "New measurement" in t)
    }
}
