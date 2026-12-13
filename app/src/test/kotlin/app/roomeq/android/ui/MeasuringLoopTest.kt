package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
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
 * UI review stage 2A: the measuring loop on the Measure screen. The running spot is one card (the instruction, the step and time left,
 * Stop; the step log under a closed Details row) that goes away by itself; after a spot, "Done measuring" is the filled button and
 * Measure another spot the quiet one; the last spot is removed from its own menu after a question. Screenshots (light and dark) go to
 * build/screenshots-stage2a/<light|dark>/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class MeasuringLoopTest {
    private val controllers = ArrayList<ActivityController<SessionActivity>>()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private val NB = "\u00A0"
    private val T0 = System.currentTimeMillis()

    private fun live(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "up_living").putExtra("name", "Living Room")
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { settle(); it.previewMic(true, Fake.cal, "calibration.txt", Fake.level) }
    }

    private fun layoutShell(a: SessionActivity) = ShotKit.layout(a.shellView.root, a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels)
    private fun tag(a: SessionActivity, t: String): View? { layoutShell(a); return ShotKit.find(a.shellView.root) { it.tag == t } }
    private fun text(v: View): String = (if (v is TextView) v.text.toString() + "\n" else "") + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { text(g.getChildAt(it)) } } ?: "")
    private fun screenText(a: SessionActivity): String { layoutShell(a); return text(a.shellView.root) }
    private fun dialogRoot(): View = ShadowDialog.getLatestDialog().window!!.decorView
    private fun buttons(v: View): List<Button> = ShotKit.findAll(v, { it is Button }).map { it as Button }

    /** The checklist of a spot a few steps in: [msgs] are the engine's own lines. */
    private fun spotRun(name: String, first: Boolean, vararg msgs: String): Pair<StepChecklist, String?> {
        val m = StepChecklist(StepPlan(name, MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, firstSpot = first, prepares = false, title = name.replace(" (MLP)", " · main spot")))
        m.speakerChecked("85$NB%")
        val ins = MeasureInstruction(); var instr: String? = null; var now = T0
        for (msg in msgs) { now += 500; m.onProgress(msg, now); ins.from(msg.replace(NB, " "))?.let { instr = it } }
        return m to instr
    }
    private val sweepTwo get() = arrayOf("Spot 3: sweep 1 of 3", "Spot 3: nudge the mic a few inches now (next sweep in 4${NB}s)", "Spot 3: sweep 2 of 3", "Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound")
    private val gap get() = arrayOf("Spot 3: sweep 1 of 3", "Spot 3: analyzing sweep 1", "Spot 3: nudge the mic a few inches now (next sweep in 4${NB}s)")

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun shotsLight() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun shotsDark() = shots("dark")

    private fun shots(tag: String) {
        fun dir(t: String) = java.io.File("build/screenshots-stage2a/$t").apply { mkdirs() }
        val a = live()
        a.previewSession(Fake.liveSession(Fake.positions.take(2))); a.showScreen("measure")
        val (m1, i1) = spotRun("Spot 3", false, *sweepTwo.take(3).toTypedArray())
        a.previewSpotCard(m1, i1); settle(); a.showScreen("measure")
        ShotKit.screen(a, a.shellView, "01-spot-card-hold-still", tag)
        val (m2, i2) = spotRun("Spot 3", false, *gap)
        a.previewSpotCard(m2, i2); settle(); a.spotCardView!!.setDetailsOpen(true); a.showScreen("measure")
        ShotKit.screen(a, a.shellView, "02-spot-card-nudge-details-open", tag)
        ShotKit.full(a, a.shellView, "02-spot-card-nudge-details-open", tag)
        a.previewSpotEnds(); settle()
        a.previewSession(Fake.liveSession(Fake.positions)); a.showScreen("measure")
        ShotKit.screen(a, a.shellView, "03-between-spots-done-measuring", tag)
        // the last spot's menu, then the question
        tag(a, "spot-2-more")!!.performClick(); settle()
        val sh = ShotKit.find(dialogRoot()) { (it.tag as? String)?.startsWith("sheet") == true }!!
        ShotKit.sheetView(a, a.shellView, sh, "04-spot-menu", tag)
        ShadowDialog.getLatestDialog().dismiss(); settle()
        val d = a.askRemoveLastSpot()!!; settle()
        val dm = a.resources.displayMetrics
        ShotKit.layout(d.window!!.decorView, (dm.widthPixels * 0.9).toInt(), dm.heightPixels)
        d.dismiss(); settle()
        // the first spot, nothing measured yet
        val b = live(); b.previewSession(Fake.liveSession(emptyList())); b.showScreen("measure")
        ShotKit.screen(b, b.shellView, "05-first-spot-nothing-measured", tag)
        assertTrue(java.io.File("build/screenshots-0.2.9/$tag/03-between-spots-done-measuring.png").exists())
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `a running spot is one card with the instruction, the step and Stop, and no footer Stop`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions.take(2))); a.showScreen("measure")
        val (m, instr) = spotRun("Spot 3", false, *gap)
        val card = a.previewSpotCard(m, instr); settle()
        val t = screenText(a)
        assertEquals("Nudge the mic a few inches", card.instructionText)
        assertEquals("the nudge instruction is said once on the screen: $t", 1, Regex("nudge", RegexOption.IGNORE_CASE).findAll(t).count())
        assertTrue(t, "Spot 3" in t && "Details (" in t)
        assertFalse("the step log is closed", card.detailsShown); assertEquals(0, card.rowCount)
        assertEquals("one Stop: the card's", 1, ShotKit.findAll(a.shellView.root, { it.tag == "stop" }).size)
        assertNull("no footer Stop button", ShotKit.find(a.shellView.footer) { it.tag == "stop" })
        assertNull("no Close button anywhere", ShotKit.find(a.shellView.root) { it is Button && it.text.toString() == "Close" })
        // Details opens the step log
        tag(a, "spot-card-details")!!.performClick(); settle()
        assertTrue(card.detailsShown); assertTrue(card.rowCount > 5)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `Hold the mic still is said once while sweeps run, in the first spot too`() {
        val a = live(); a.previewSession(Fake.liveSession(emptyList())); a.showScreen("measure")
        val (m, instr) = spotRun("Spot 1 (MLP)", true, "Spot 1 (MLP): hold the mic still for the next 3 sweeps (about 40${NB}s)", "Spot 1 (MLP): sweep 1 of 3", "Spot 1 (MLP): analyzing sweep 1", "Spot 1 (MLP): sweep 1b - the same again at full level, mic not moved (repeat reference)")
        val card = a.previewSpotCard(m, instr); settle()
        val t = screenText(a)
        assertEquals("Hold the mic still", card.instructionText)
        assertEquals(t, 1, Regex("mic (held )?still", RegexOption.IGNORE_CASE).findAll(t).count())
        assertTrue(t, "main spot" in t.lowercase() && "MLP" !in t && "main seat" !in t)
        tag(a, "spot-card-details")!!.performClick(); settle()
        assertEquals("the step log does not say it again", 1, Regex("still", RegexOption.IGNORE_CASE).findAll(screenText(a)).count())
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the card goes by itself when the spot ends and the spot is a row`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions.take(2))); a.showScreen("measure")
        val (m, instr) = spotRun("Spot 3", false, *gap)
        a.previewSpotCard(m, instr); settle()
        assertNotNull(a.spotCardView); assertNotNull(tag(a, "spot-card"))
        a.previewSession(Fake.liveSession(Fake.positions)); a.previewSpotEnds(); settle()
        assertNull(a.spotCardView); assertNull("the card is gone", tag(a, "spot-card"))
        assertNotNull("the spot is a row of the list", tag(a, "spot-2"))
        assertNotNull(tag(a, "done"))
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `after a kept spot Done measuring is the filled button and opens Results, Measure another spot is quiet`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions)); a.showScreen("measure"); settle()
        val done = tag(a, "done") as Button; val more = tag(a, "measure") as Button
        assertEquals("Done measuring \u2192 Results", done.text.toString()); assertEquals("Measure another spot", more.text.toString())
        val footer = ShotKit.findAll(a.shellView.footer, { it is Button }).map { it as Button }
        assertEquals("the filled one first", listOf("Done measuring \u2192 Results", "Measure another spot"), footer.map { it.text.toString() })
        assertNull("no Remove button in the footer", footer.firstOrNull { it.text.toString().startsWith("Remove") })
        assertTrue(done.isEnabled)
        done.performClick(); settle()
        assertEquals("results", a.screenKey)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the first spot has no Done button and says where to put the mic`() {
        val a = live(); a.previewSession(Fake.liveSession(emptyList())); a.showScreen("measure"); settle()
        val t = screenText(a)
        assertNull(tag(a, "done")); assertEquals("Measure the first spot", (tag(a, "measure") as Button).text.toString())
        assertTrue(t, "ear height" in t); assertFalse(t, "Hold the mic" in t)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `between spots one line gives advice on where the mic goes next, with units`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions)); a.showScreen("measure"); settle()
        val t = screenText(a)
        val line = t.lines().first { it.startsWith("Next spot:") }
        assertTrue(line, line.contains("1 to 2${NB}ft") && line.contains("30 to 60${NB}cm") && line.contains("ear height") && line.contains("walls"))
        assertFalse("advice, not a rule: no 'must'", line.contains("must", true))
        assertFalse(t, t.contains("Move the mic between spots and stop whenever you like"))
        assertFalse("no planned count: $t", t.contains("spot 4") || t.contains("of 3") || t.contains("of 4"))
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `only the last spot has a menu, Remove asks first and Keep removes nothing`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions)); a.showScreen("measure"); settle()
        assertNull(tag(a, "spot-0-more")); assertNull(tag(a, "spot-1-more")); assertNotNull(tag(a, "spot-2-more"))
        tag(a, "spot-2-more")!!.performClick(); settle()
        val sheet = text(dialogRoot()); assertTrue(sheet, "Remove this spot" in sheet)
        buttons(dialogRoot()).first { it.text.toString() == "Remove this spot" }.performClick(); settle()
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(d.isShowing); assertEquals("nothing is deleted before the answer", 3, a.sessionRecord!!.positions.size)
        val body = text(d.window!!.decorView); assertTrue(body, "Remove Spot 3?" in body)
        assertEquals(DialogRole.DESTRUCTIVE, d.getButton(AlertDialog.BUTTON_POSITIVE).tag); assertEquals(DialogRole.CANCEL, d.getButton(AlertDialog.BUTTON_NEGATIVE).tag)
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertEquals(3, a.sessionRecord!!.positions.size)
        val d2 = a.askRemoveLastSpot()!!; settle()
        d2.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertEquals("the last spot is gone, the others stay", listOf("Spot 1 (MLP)", "Spot 2"), a.sessionRecord!!.positions.map { it.name })
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `removing the first spot makes the next one the main spot again`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions.take(1))); a.showScreen("measure"); settle()
        a.askRemoveLastSpot()!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertTrue(a.sessionRecord?.positions.isNullOrEmpty())
        assertTrue(a.nextSpotIsMainSpot)
    }

    private fun reflectCompression(a: SessionActivity): AlertDialog {
        val m = SessionActivity::class.java.declaredMethods.first { it.name == "askCompression" }.apply { isAccessible = true }
        m.invoke(a, Fake.settings, "Spot 1 (MLP)", true, Fake.compressionVariants[1], { })
        settle()
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the compression dialog turns the volume down 6 dB and measures again only on that tap`() {
        val a = live(); a.previewVolume(40.0); settle()
        var wrote: Int? = null; var restarted = 0; var after: (() -> Unit)? = null
        a.volumeWriter = { to, then -> wrote = to; after = then }
        a.measureAgain = { restarted++ }
        val d = reflectCompression(a)
        val labels = buttons(d.window!!.decorView).map { it.text.toString() }
        assertEquals(listOf("Keep anyway", "Turn down 6${NB}dB and measure again", "Drop this spot"), labels.sortedBy { listOf("Keep anyway", "Turn down 6${NB}dB and measure again", "Drop this spot").indexOf(it) })
        assertEquals("the safe default is the filled one", DialogRole.EXPECTED, d.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        assertEquals("Drop this spot", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertNull("nothing is written or restarted by opening the dialog", wrote); assertEquals(0, restarted)
        val turn = buttons(d.window!!.decorView).first { it.text.toString().startsWith("Turn down") }
        assertEquals(DialogRole.ALTERNATIVE, turn.tag)
        turn.performClick(); settle()
        assertEquals("40 % goes to about half, as the amplitude rule says", 20, wrote)
        assertEquals("the spot is measured again after the volume is written, not before", 0, restarted)
        assertNotNull("the level of the dropped spot is kept to report the real change", a.droppedLevelDbfs)
        after!!.invoke(); assertEquals(1, restarted)
        assertEquals("the spot was dropped: nothing kept", 0, a.sessionRecord?.positions?.size ?: 0)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `Drop this spot writes nothing and starts nothing`() {
        val a = live(); a.previewVolume(40.0); settle()
        var wrote = 0; var restarted = 0
        a.volumeWriter = { _, _ -> wrote++ }; a.measureAgain = { restarted++ }
        val d = reflectCompression(a)
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertEquals(0, wrote); assertEquals(0, restarted); assertNull(a.droppedLevelDbfs)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `without a known volume the dialog offers no turn-down and says to do it in Setup`() {
        val a = live()
        val d = reflectCompression(a)
        assertTrue(buttons(d.window!!.decorView).none { it.text.toString().startsWith("Turn down") })
        assertTrue(text(d.window!!.decorView), "Setup, Volume" in text(d.window!!.decorView))
    }
}
