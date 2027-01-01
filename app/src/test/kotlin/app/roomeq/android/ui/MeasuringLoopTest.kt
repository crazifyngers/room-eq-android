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
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.SideCheck
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
import app.roomeq.android.engine.nextSpotNumber
import app.roomeq.android.ui.kit.KitButton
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
 * UI review stage 2A: the measuring loop on the Measure tab. The running spot is one popup card (the instruction, the time left, the
 * steps, Stop; the step log behind Details; SpotPopupTest has its own checks) that goes away by itself; after a spot, "Done measuring" is the filled button and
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

    /** The window's content: the shell and the popup card over it. */
    private fun content(a: SessionActivity): ViewGroup = a.findViewById(android.R.id.content)
    private fun layoutShell(a: SessionActivity) = ShotKit.layout(content(a), a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels)
    private fun tag(a: SessionActivity, t: String): View? { layoutShell(a); return ShotKit.find(content(a)) { it.tag == t } }
    private fun text(v: View): String = (if (v is TextView) v.text.toString() + "\n" else "") + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { text(g.getChildAt(it)) } } ?: "")
    private fun screenText(a: SessionActivity): String { layoutShell(a); return text(content(a)) }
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
        a.previewSpotEnds(); settle()
        a.previewSession(Fake.liveSession(Fake.positions)); a.showScreen("measure")
        ShotKit.screen(a, a.shellView, "03-between-spots-done-measuring", tag)
        // the last spot's menu, then the question
        tag(a, "spot-2-more")!!.performClick(); settle()
        val sh = a.measureTab.openSheet!!
        ShotKit.sheetView(a, a.shellView, sh, "04-spot-menu", tag)
        sh.dismiss(); settle()
        val d = a.measureTab.askDeleteSpot(a.sessionRecord!!.positions.last().spotId)!!; settle()
        val dm = a.resources.displayMetrics
        ShotKit.layout(d.window!!.decorView, (dm.widthPixels * 0.9).toInt(), dm.heightPixels)
        d.dismiss(); settle()
        // the first spot, nothing measured yet
        val b = live(); b.previewSession(Fake.liveSession(emptyList())); b.showScreen("measure")
        ShotKit.screen(b, b.shellView, "05-first-spot-nothing-measured", tag)
        // a spot that failed keeps its card with the failed step open
        val f = live(); f.previewSession(Fake.liveSession(Fake.positions.take(2))); f.showScreen("measure")
        val (mf, inf) = spotRun("Spot 3", false, *gap)
        val cf = f.previewSpotCard(mf, inf); settle()
        mf.failed("The microphone stopped delivering sound"); cf.update(mf, inf)
        reflectSet(f, "previewBusy", false); endProgress(f, keepCard = true)
        ShotKit.screen(f, f.shellView, "11-spot-failed-card-kept", tag)
        // Individual side check: the side-check button is the filled one, Done measuring is quiet
        val (first, out) = sideCheckSession()
        val g = live(); g.previewSession(first, out); g.showScreen("measure"); settle()
        ShotKit.screen(g, g.shellView, "12-side-check-done-quiet", tag)
        assertTrue(java.io.File("build/screenshots-0.2.9/$tag/03-between-spots-done-measuring.png").exists())
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `a running spot is one card with the instruction, the step and Stop, and no footer Stop`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions.take(2))); a.showScreen("measure")
        val (m, instr) = spotRun("Spot 3", false, *gap)
        val card = a.previewSpotCard(m, instr); settle()
        val t = screenText(a)
        assertEquals("Move the mic a few inches", card.instructionText)
        assertEquals("the large line, and the note on the next sweep: $t", 2, Regex("Move the mic a few inches").findAll(t).count())
        assertTrue(t, "Spot 3" in t && "Details" in t)
        assertFalse("the step log is closed", card.detailsShown); assertEquals(0, card.rowCount)
        assertEquals("one Stop: the card's", 1, ShotKit.findAll(content(a), { it.tag == "stop" }).size)
        assertNotNull("the card's Stop sits on the card", ShotKit.find(card.root) { it.tag == "stop" })
        assertNull("no Close button anywhere", ShotKit.find(content(a)) { it is Button && it.text.toString() == "Close" })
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

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `from 3 spots Done is the filled button and opens Results, Measure spot 4 is the outline one`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions)); a.showScreen("measure"); settle()
        val done = tag(a, "done") as Button; val more = tag(a, "measure") as Button
        assertEquals("Done \u2192 Results", done.text.toString()); assertEquals("Measure spot 4", more.text.toString())
        assertEquals(KitButton.Kind.FILLED, (done as KitButton).kind); assertEquals(KitButton.Kind.OUTLINE, (more as KitButton).kind)
        val footer = ShotKit.findAll(a.shellView.footer, { it is Button }).map { it as Button }
        assertEquals("the filled one at the end of the bar", listOf("Measure spot 4", "Done \u2192 Results"), footer.map { it.text.toString() })
        assertNull("no Remove button in the footer", footer.firstOrNull { it.text.toString().startsWith("Remove") })
        assertTrue(done.isEnabled)
        done.performClick(); settle()
        assertEquals("results", a.screenKey)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the first spot has no Done button and says where to put the mic`() {
        val a = live(); a.previewSession(Fake.liveSession(emptyList())); a.showScreen("measure"); settle()
        val t = screenText(a)
        assertNull(tag(a, "done")); assertEquals("Measure main spot", (tag(a, "measure") as Button).text.toString())
        assertTrue(t, "ear height" in t); assertFalse(t, "Hold the mic" in t)
        assertNotNull("before the first spot the Measure tab starts with the checklist", tag(a, "row-mic"))
        assertNull("no Measured with line yet", tag(a, "measured-with"))
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `between spots the advice card says where the mic goes next, with units`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions)); a.showScreen("measure"); settle()
        val t = screenText(a)
        val card = text(tag(a, "advice")!!)
        assertTrue(card, card.contains("3 spots is enough to fit.") && card.contains("30\u201360${NB}cm") && card.contains("ear height") && card.contains("back wall"))
        assertFalse("advice, not a rule: no 'must'", card.contains("must", true))
        assertFalse(t, t.contains("Move the mic between spots and stop whenever you like"))
        assertFalse("no planned count: $t", Regex("\\bof [0-9]+ spots|spot [0-9]+ of [0-9]+").containsMatchIn(t) || t.contains("of 3") || t.contains("of 4"))
        assertNotNull("once a spot is kept the conditions are one read-only Measured with row", tag(a, "measured-with"))
        assertNull("the checklist is gone", tag(a, "row-vol"))
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `every spot has a menu, Delete asks first and Keep deletes nothing`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions)); a.showScreen("measure"); settle()
        assertNotNull(tag(a, "spot-0-more")); assertNotNull(tag(a, "spot-1-more")); assertNotNull(tag(a, "spot-2-more"))
        tag(a, "spot-1-more")!!.performClick(); settle()
        val menu = a.measureTab.openSheet!!
        val sheet = text(menu); assertTrue(sheet, "Leave out of the curve" in sheet && "Delete spot" in sheet)
        ShotKit.tagged(menu, "spot-delete").performClick(); settle()
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(d.isShowing); assertEquals("nothing is deleted before the answer", 3, a.sessionRecord!!.positions.size)
        val body = text(d.window!!.decorView); assertTrue(body, "Delete Spot 2?" in body && "deleted from this session" in body)
        assertEquals(DialogRole.DESTRUCTIVE, d.getButton(AlertDialog.BUTTON_POSITIVE).tag); assertEquals(DialogRole.CANCEL, d.getButton(AlertDialog.BUTTON_NEGATIVE).tag)
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertEquals(3, a.sessionRecord!!.positions.size)
        val d2 = a.measureTab.askDeleteSpot(a.sessionRecord!!.positions[1].spotId)!!; settle()
        d2.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertEquals("the middle spot is gone, the others keep their names", listOf("Spot 1 (MLP)", "Spot 3"), a.sessionRecord!!.positions.map { it.name })
        assertEquals("a new spot never takes a number still in the session", "Measure next spot", (tag(a, "measure") as Button).text.toString())
        assertEquals(4, a.sessionRecord!!.nextSpotNumber())
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `deleting the first spot makes the next one the main spot again`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions.take(1))); a.showScreen("measure"); settle()
        a.measureTab.askDeleteSpot(a.sessionRecord!!.positions[0].spotId)!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertTrue(a.sessionRecord?.positions.isNullOrEmpty())
        assertTrue(a.nextSpotIsMainSpot)
    }

    private fun reflectCompression(a: SessionActivity): AlertDialog {
        val m = SessionActivity::class.java.declaredMethods.first { it.name == "askCompression" }.apply { isAccessible = true }
        m.invoke(a, Fake.settings, "Spot 1 (MLP)", true, Fake.compressionVariants[1], { })
        settle()
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `without a known volume the dialog offers no turn-down and says to do it in Before you measure, Volume`() {
        val a = live()
        val d = reflectCompression(a)
        assertTrue(buttons(d.window!!.decorView).none { it.text.toString().startsWith("Turn down") })
        assertTrue(text(d.window!!.decorView), "Before you measure, Volume" in text(d.window!!.decorView))
    }

    // ---- code review round 1 (R4, R5)

    private fun reflectSet(a: SessionActivity, field: String, value: Any?) = SessionActivity::class.java.getDeclaredField(field).apply { isAccessible = true }.set(a, value)
    private fun endProgress(a: SessionActivity, keepCard: Boolean) {
        SessionActivity::class.java.declaredMethods.first { it.name == "endProgress" && it.parameterCount == 1 }.apply { isAccessible = true }.invoke(a, keepCard)
        settle()
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `a spot that failed keeps its card with the failed step open until it is closed`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions.take(2))); a.showScreen("measure")
        val (m, instr) = spotRun("Spot 3", false, *gap)
        val card = a.previewSpotCard(m, instr); settle()
        m.failed("The microphone stopped delivering sound"); card.update(m, instr)
        reflectSet(a, "previewBusy", false)
        endProgress(a, keepCard = true)
        assertNotNull("the card stays after a failure", a.spotCardView); assertNotNull(tag(a, "spot-card"))
        val t = screenText(a)
        assertEquals("This spot did not finish", card.instructionText)
        assertTrue(t, "The microphone stopped delivering sound" in t)
        assertEquals("the failed step is on the card", "Sweep 2 of 3", card.shownSteps.single { it.state == app.roomeq.android.engine.PlainState.FAILED }.title)
        assertNull("nothing is running, so no Stop", ShotKit.find(content(a)) { it is Button && it.text.toString().startsWith("Stop") })
        assertFalse("not ticking any more", card.running)
        // the next spot can be started from the footer, and Close drops the card
        assertNotNull(tag(a, "measure"))
        (ShotKit.find(content(a)) { it is Button && it.text.toString() == "Close" } as Button).performClick(); settle()
        assertNull(a.spotCardView); assertNull(tag(a, "spot-card"))
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `starting the next spot after a failed one drops the failed card and its stale checklist`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions.take(2))); a.showScreen("measure")
        val (m, instr) = spotRun("Spot 3", false, *gap)
        val card = a.previewSpotCard(m, instr); settle()
        m.failed("The microphone stopped delivering sound"); card.update(m, instr)
        reflectSet(a, "previewBusy", false); endProgress(a, keepCard = true)
        assertNotNull(a.spotCardView)
        (tag(a, "measure") as Button).performClick(); settle()
        assertNull("the old failed card is gone as the next spot starts", a.spotCardView); assertNull(tag(a, "spot-card"))
        assertNull("the old checklist is not kept (a new run's failure cannot land on it)", SessionActivity::class.java.getDeclaredField("steps").apply { isAccessible = true }.get(a))
        assertFalse("the failed text of the old spot is not on the screen", "The microphone stopped delivering sound" in screenText(a))
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `a spot the user stopped closes its card by itself`() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions.take(2))); a.showScreen("measure")
        val (m, instr) = spotRun("Spot 3", false, *gap)
        a.previewSpotCard(m, instr); settle(); m.stopped()
        reflectSet(a, "previewBusy", false)
        endProgress(a, keepCard = false)
        assertNull(a.spotCardView); assertNull(tag(a, "spot-card"))
    }

    /** The Individual side-check session of the Done-measuring test and the shots: two spots, the right side quiet, the side check asking. */
    private fun sideCheckSession(): Pair<SavedSession, Map<String, FitOutcome>> {
        val (s, out) = FakeSession.stereoSession(withFit = false)
        val first = SavedSession(s.id, s.createdAtMs, s.updatedAtMs, s.appVersion, s.appVersionCode, s.playerId, s.speakerName, s.volumeText, s.kind, s.status, s.settings, cal = s.cal, levelCheck = s.levelCheck)
        first.channelMode = ChannelMode.INDIVIDUAL; first.outputChannels = "stereo"; first.speakerLayout = SpeakerLayout.TWO_SIDES
        first.positions += s.positions.take(2); first.compressionBySide.putAll(s.compressionBySide)
        first.sideCheck = SideCheck(SideCheck.Kind.SILENT_SIDE, Side.R, -31.0, 2.0, 1.0, 200.0, 5_000.0)
        return first to out
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `one filled button, and the bar is quiet while the side check asks something`() {
        fun filled(b: Button) = (b as? KitButton)?.kind == KitButton.Kind.FILLED
        val (first, out) = sideCheckSession()
        val a = live(); a.previewSession(first, out); a.showScreen("measure"); settle()
        val actions = ShotKit.findAll(a.shellView.root, { (it.tag as? String)?.startsWith("side-action-") == true }).map { it as Button }
        assertTrue("the side check offers actions", actions.isNotEmpty())
        assertTrue("the first side-check action is the filled one", filled(actions[0]))
        val done = tag(a, "done") as Button
        assertFalse("Done measuring is quiet while a side-check button is the expected next step", filled(done))
        assertEquals("one filled button on the screen", 1, (actions + done + (tag(a, "measure") as Button)).count { filled(it) })
        // once the side check is answered (nothing to ask), the bar follows the data: under 3 spots "Measure next spot" is the filled one
        first.sideCheck = null; a.render(); settle()
        assertFalse(filled(tag(a, "done") as Button)); assertTrue(filled(tag(a, "measure") as Button))
        assertEquals("Measure next spot", (tag(a, "measure") as Button).text.toString())
    }
}
