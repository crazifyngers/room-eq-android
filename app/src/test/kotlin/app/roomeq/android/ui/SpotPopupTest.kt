package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Rect
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.PlainState
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
import app.roomeq.android.ui.kit.KitButton
import org.junit.After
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
 * The popup card of a running spot over the dimmed Measure screen: everything in view on a 360 x 640 dp phone, only the list scrolls when
 * there is more, it opens and closes by itself, Back asks, a tap beside it does nothing, a turned phone keeps it, TalkBack hears each step
 * once. Pictures (light and dark, small phone and normal phone): build/screenshots-0.2.9/popup-<light|dark>/. The steps' words are tested in
 * the engine's SpotStepsTest.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = SpotPopupTest.SMALL)
class SpotPopupTest {
    private val controllers = ArrayList<ActivityController<SessionActivity>>()
    @After fun done() { controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear() }
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private val NB = "\u00A0"
    private val dot = "\u00B7"

    private fun live(spots: Int = 2): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "player_1").putExtra("name", "Speaker A")
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        val a = c.setup().get(); settle()
        a.previewMic(true, Fake.cal, "calibration.txt", Fake.level); a.previewSession(Fake.liveSession(Fake.positions.take(spots))); a.showScreen("measure"); settle()
        return a
    }

    private fun content(a: SessionActivity): ViewGroup = a.findViewById(android.R.id.content)

    // ------------------------------------------------------------------ the engine's lines

    private val listen = "Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound"
    private val play = listOf("Starting the test sound: https://ha.example.invalid/local/room-eq/sweep.flac", "Music Assistant reports Speaker A playing after 0.9${NB}s",
        "Sound detected 1.4${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)")
    private val ref = "Timing reference found 1203${NB}ms after the play command (52${NB}dB above the room noise)"
    private val stop = listOf("Capture done: 13.0${NB}s recorded", "Stopping playback and clearing the queue", "Queue stopped and cleared")
    private val capture = listOf(listen) + play + ref + stop
    private val redo = "Redo: the queue was stopped and cleared; letting the room go quiet for 3${NB}s, then doing the sweep once more"
    private fun nudge(s: String) = "$s: nudge the mic a few inches now (next sweep in 4${NB}s)"

    private fun plan(name: String, first: Boolean = false, n: Int = 3, mode: MeasureMode = MeasureMode.SWEEP_SPOTS, kind: MeasureKind = MeasureKind.RAW) =
        StepPlan(name, mode, kind, n, firstSpot = first, prepares = first, title = name)

    private val main = "Spot 1 (MLP)"
    /** The whole first spot, as the engine tells it. */
    private val firstSpot = listOf("Reading the DSP config of Speaker A", "$main: hold the mic still for the next 3 sweeps (about 40${NB}s)", "$main: sweep 1 of 3") + capture +
        "$main: sweep 1b - the same again at full level, mic not moved (repeat reference)" + capture + "$main: sweep 1c - 6${NB}dB quieter, mic not moved" + capture + nudge(main) +
        "$main: sweep 2 of 3" + capture + nudge(main) + "$main: sweep 3 of 3" + capture + "$main: analyzing spot\u2026"
    private fun later(s: String) = listOf("$s: sweep 1 of 3") + capture + nudge(s) + "$s: sweep 2 of 3" + listen + play + ref
    private fun repeated(s: String) = later(s) + "Discarding this capture: the microphone lost some samples" + redo + listen

    private fun waiting(s: String) = "$s: waiting for Ready before sweep 1 is measured again"
    private fun tapped(s: String) = "$s: Ready tapped after 41${NB}s; hold the mic still, sweep 1 is measured again in 2${NB}s"

    /** Sweep 1 could not be analyzed: the engine says so after the last sweep, waits for Ready and repeats it. */
    private fun repeatedAtTheEnd(s: String) = listOf("$s: sweep 1 of 3") + capture + "$s: analyzing sweep 1" + nudge(s) + "$s: sweep 2 of 3" + capture + "$s: analyzing sweep 2" + nudge(s) +
        "$s: sweep 3 of 3" + capture + "$s: analyzing sweep 3" + "$s: analyzing spot\u2026" + "$s: analyzing sweep 1 failed (IllegalStateException: no usable impulse response)" + waiting(s) + tapped(s) +
        "$s: redo sweep 1 of 3" + "$s: sweep 1 of 3" + capture + "$s: analyzing sweep 1 (redo)"

    private inner class Run(val a: SessionActivity, plan: StepPlan) {
        val m = StepChecklist(plan).also { it.speakerChecked("85$NB%") }
        val ins = MeasureInstruction(); var instr: String? = null; val now = System.currentTimeMillis()
        val card: SpotCard = a.previewSpotCard(m, null).also { it.levelSource = { SpotCard.LevelReading(-38.1, -82.0) } }
        fun ev(msgs: List<String>, each: () -> Unit = {}): Run {
            for (msg in msgs) { m.onProgress(msg, now); ins.from(msg.replace(NB, " "))?.let { instr = it }; card.update(m, instr, now); each() }
            return this
        }
        fun fail(why: String) { m.failed(why); card.update(m, instr, now); end(true) }
        fun end(keep: Boolean) {
            SessionActivity::class.java.getDeclaredField("previewBusy").apply { isAccessible = true }.set(a, false)
            SessionActivity::class.java.declaredMethods.first { it.name == "endProgress" && it.parameterCount == 1 }.apply { isAccessible = true }.invoke(a, keep); settle()
        }
    }

    /** Lays the window out as a phone of this size does, without the [bars] dp that the status bar and three navigation buttons take. */
    private fun layout(a: SessionActivity, bars: Int = BARS) { settle(); val dm = a.resources.displayMetrics; ShotKit.layout(content(a), dm.widthPixels, dm.heightPixels - a.dp(bars)) }

    /** Where [v] starts in [root]. The offset takes the view's own scroll position off as well, which does not move the view itself. */
    private fun top(v: View, root: View): Int { val r = android.graphics.Rect(0, 0, v.width, v.height); (root as ViewGroup).offsetDescendantRectToMyCoords(v, r); return r.top + v.scrollY }

    /** The parts that never scroll are whole and inside the card. */
    private fun fixedPartsShow(a: SessionActivity, c: SpotCard, what: String) {
        val root = content(a)
        for (t in listOf("spot-card-instruction", "spot-card-detail", "spot-card-meter", "stop")) {
            val v = ShotKit.tagged(c.root, t); val y = top(v, root)
            if (t == "spot-card-meter" && v.visibility == View.GONE) continue   // while a repeat waits for Ready the mic is closed
            assertTrue("$what: $t is on the screen ($y + ${v.height} of ${root.height})", v.height > 0 && y >= 0 && y + v.height <= root.height)
        }
        assertTrue("$what: the instruction is above the list", top(ShotKit.tagged(c.root, "spot-card-instruction"), root) < top(c.root.scroll, root))
        assertTrue("$what: Stop is below the list", top(ShotKit.tagged(c.root, "stop"), root) >= top(c.root.scroll, root) + c.root.scroll.height)
    }

    private fun scrolls(c: SpotCard) = c.root.body.height > c.root.scroll.height

    private fun runningRowShows(c: SpotCard, what: String) {
        val steps = ShotKit.tagged(c.root, "spot-card-steps") as ViewGroup
        val row = steps.getChildAt(c.shownSteps.indexOfFirst { it.state == PlainState.RUNNING })
        val y = row.top - c.root.scroll.scrollY
        assertTrue("$what: the running step is in view ($y + ${row.height} of ${c.root.scroll.height})", y >= 0 && y + row.height <= c.root.scroll.height)
    }

    // ------------------------------------------------------------------ it fits

    @Test fun `on a 360 x 640 dp phone every step of a first and a later spot shows without scrolling, at every message`() {
        val a = live(0)
        val r = Run(a, plan(main, first = true))
        r.ev(firstSpot) { layout(a); fixedPartsShow(a, r.card, r.card.detailText); assertFalse("first spot, ${r.card.detailText}: ${r.card.root.body.height} in ${r.card.root.scroll.height}", scrolls(r.card)) }
        assertEquals(7, r.card.shownSteps.size)
        val b = live(2); val l = Run(b, plan("Spot 3"))
        l.ev(repeated("Spot 3")) { layout(b); fixedPartsShow(b, l.card, l.card.detailText); assertFalse("later spot, ${l.card.detailText}", scrolls(l.card)) }
        assertEquals(6, l.card.shownSteps.size)
    }

    @Test fun `with many sweeps only the list scrolls and it follows the running step`() {
        val a = live(); val r = Run(a, plan("Spot 3", n = 16))
        for (k in 1..16) {
            r.ev(listOf("Spot 3: sweep $k of 16", listen)); layout(a)
            assertTrue(scrolls(r.card)); fixedPartsShow(a, r.card, "sweep $k"); runningRowShows(r.card, "sweep $k")
            r.ev(play + ref + stop)
        }
    }

    @Test fun `with large text only the list scrolls`() {
        RuntimeEnvironment.setFontScale(1.5f)
        val a = live(0); val r = Run(a, plan(main, first = true))
        r.ev(firstSpot) { layout(a); fixedPartsShow(a, r.card, r.card.detailText); if (r.card.shownSteps.any { it.state == PlainState.RUNNING }) runningRowShows(r.card, r.card.detailText) }
    }

    // ------------------------------------------------------------------ opens, closes, Back, a tap beside it

    @Test fun `it opens over the dimmed screen by itself and closes by itself when the spot is done`() {
        val a = live(); assertNull(ShotKit.find(content(a)) { it.tag == "popup-overlay" })
        val r = Run(a, plan("Spot 3")).ev(later("Spot 3")); layout(a)
        assertNotNull(ShotKit.find(content(a)) { it.tag == "popup-overlay" }); assertTrue(r.card.root.isShowing)
        assertNull("no Close on a running spot", ShotKit.find(content(a)) { it.tag == "close" })
        r.m.finish(emptyList()); r.end(false)
        assertNull(a.spotCardView); assertFalse(r.card.root.isShowing); assertNull(ShotKit.find(content(a)) { it.tag == "popup-overlay" })
    }

    private fun back(a: SessionActivity) { for (k in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) a.dispatchKeyEvent(KeyEvent(k, KeyEvent.KEYCODE_BACK)); settle() }

    @Test fun `Back asks the stop question and a tap beside the card does nothing`() {
        val a = live(); val r = Run(a, plan("Spot 3")).ev(later("Spot 3")); layout(a)
        ShotKit.tagged(content(a), "popup-overlay").performClick(); settle()
        assertTrue("a tap beside the card leaves it", r.card.root.isShowing); assertNull("and asks nothing", ShadowDialog.getLatestDialog())
        back(a)
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(d.isShowing); assertTrue(ShotKit.text(d.window!!.decorView).contains("Stop measuring?"))
        assertTrue(r.card.root.isShowing); assertEquals(0, a.stopConfirmed); assertFalse(a.isFinishing)
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertTrue("Keep measuring keeps the card", r.card.root.isShowing); assertEquals(0, a.stopConfirmed)
        // a Back that reaches the activity itself (the focus was elsewhere) asks too
        @Suppress("DEPRECATION") a.onBackPressed(); settle()
        val e = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(e.isShowing); assertFalse(a.isFinishing)
        e.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertEquals(1, a.stopConfirmed)
    }

    @Test fun `a failed spot stays with the failed step, its reason and Close, and Back closes it`() {
        val a = live()
        for (how in listOf("Close", "Back")) {
            val r = Run(a, plan("Spot 3")).ev(later("Spot 3")); r.fail("The microphone stopped delivering sound"); layout(a)
            assertTrue(how, r.card.root.isShowing)
            assertEquals("Sweep 2 of 3", r.card.shownSteps.single { it.state == PlainState.FAILED }.title)
            assertEquals("The microphone stopped delivering sound", r.card.detailText); assertEquals("This spot did not finish", r.card.instructionText)
            assertNull("no Stop: nothing runs", ShotKit.find(r.card.root) { it.tag == "stop" })
            ShotKit.tagged(content(a), "popup-overlay").performClick(); settle(); assertTrue("a tap beside it does not close it", r.card.root.isShowing)
            if (how == "Close") { ShotKit.tagged(r.card.root, "close").performClick(); settle() } else back(a)
            assertNull(how, a.spotCardView); assertFalse(how, r.card.root.isShowing); assertFalse(a.isFinishing)
        }
    }

    @Test fun `Retry or a new Refine takes the failed card of the last Refine away at once`() {
        val a = live(); val (s, out) = Fake.savedSession(); a.previewSession(s, out); settle()
        val retry = SessionActivity::class.java.declaredMethods.first { it.name == "refineCurve" && it.parameterCount == 2 }.apply { isAccessible = true }   // what Retry calls
        val starts = listOf<Pair<String, () -> Unit>>("a new Refine" to { a.startRefine("curve-1", RefineChoice(3, false)) }, "Retry" to { retry.invoke(a, "curve-1", null) })
        for ((what, start) in starts) {
            val r = Run(a, plan("Spot 2", kind = MeasureKind.REFINE)).ev(later("Spot 2")); r.fail("The microphone stopped delivering sound")
            assertTrue(what, r.card.root.isShowing && r.card.failedShown)
            start()   // it reads the speaker first; there is none here, so nothing plays
            assertNull("$what: gone before the speaker is read", a.spotCardView); assertFalse(what, r.card.root.isShowing)
            val end = System.currentTimeMillis() + 10_000
            while (a.uiView.busy && System.currentTimeMillis() < end) { settle(); Thread.sleep(25) }
            settle(); assertFalse("$what: still reading", a.uiView.busy); assertNull(what, a.spotCardView)
        }
    }

    @Test fun `turning the phone keeps the card, its step and Stop`() {
        val a = live(); val r = Run(a, plan("Spot 3")).ev(later("Spot 3")); layout(a)
        val before = r.card.shownSteps.map { it.toString() }
        RuntimeEnvironment.setQualifiers("+w640dp-h360dp-land")
        controllers.last().configurationChange(); settle()
        assertSame("the activity is not made anew", a, controllers.last().get()); assertSame(r.card, a.spotCardView)
        content(a).dispatchConfigurationChanged(a.resources.configuration)   // what the window does on a phone
        layout(a, bars = 24)
        assertTrue(r.card.root.isShowing); assertEquals(before, r.card.shownSteps.map { it.toString() })
        fixedPartsShow(a, r.card, "landscape"); runningRowShows(r.card, "landscape")
        assertTrue("not wider than 480 dp", r.card.root.width <= a.dp(480))
    }

    // ------------------------------------------------------------------ TalkBack

    @Test fun `the page behind is hidden from TalkBack while the card is up, and each change is said once`() {
        val a = live(); val page = a.shellView.root; val was = page.importantForAccessibility
        val r = Run(a, plan("Spot 3")); val said = ArrayList<String>(); r.card.say = { said += it }
        layout(a)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, page.importantForAccessibility)
        assertTrue("the card has the focus", ShotKit.tagged(content(a), "popup-overlay").hasFocus())
        assertEquals("Measuring Spot 3", r.card.root.accessibilityPaneTitle.toString())
        r.ev(later("Spot 3")); repeat(5) { r.card.update(r.m, r.instr) }
        assertEquals(listOf("Hold the mic still. Sweep 1 of 3", "Move the mic a few inches. Sweep 2 of 3", "Hold the mic still. Sweep 2 of 3"), said)
        val row = (ShotKit.tagged(r.card.root, "spot-card-steps") as ViewGroup).getChildAt(2)
        assertEquals("Sweep 2 of 3, running now, Playing", row.contentDescription.toString())
        r.end(false); assertEquals("given back", was, page.importantForAccessibility)
    }

    // ------------------------------------------------------------------ what the hands do

    @Test fun `for a sweep repeated at the end the mic goes back, and the card does not say done before it is recorded`() {
        val a = live(); val r = Run(a, plan("Spot 3")); val said = ArrayList<String>(); r.card.say = { said += it }
        layout(a)
        val msgs = repeatedAtTheEnd("Spot 3"); val large = ArrayList<String>()
        r.ev(msgs) { layout(a); fixedPartsShow(a, r.card, r.card.detailText); assertFalse(r.card.detailText, scrolls(r.card)); large += r.card.instructionText }
        val checking = msgs.indexOf("Spot 3: analyzing spot\u2026"); val redo = msgs.indexOf("Spot 3: redo sweep 1 of 3")
        assertEquals("Done, you can move the mic", large[checking])
        assertEquals("the failure, the wait, then the tap", listOf("Move the mic back", "Move the mic back", "Hold the mic still"), large.subList(checking + 1, redo))
        assertEquals("from the redo on", setOf("Hold the mic still"), large.drop(redo).toSet())
        assertEquals(listOf("Hold the mic still. Sweep 1 of 3", "Move the mic a few inches. Sweep 2 of 3", "Hold the mic still. Sweep 2 of 3", "Move the mic a few inches. Sweep 3 of 3", "Hold the mic still. Sweep 3 of 3",
            "Done, you can move the mic. Check the result", "Move the mic back. Sweep 1 again. Tap Ready when the mic is back", "Hold the mic still. Sweep 1 again"), said)
    }

    private fun ready(card: SpotCard) = ShotKit.find(card.root) { it.tag == "spot-card-ready" && it.isShown }

    @Test fun `Ready is there only while the repeat waits, and one wait takes one tap`() {
        val a = live(); val r = Run(a, plan("Spot 3")); layout(a)
        val msgs = repeatedAtTheEnd("Spot 3"); val at = msgs.indexOf(waiting("Spot 3"))
        r.ev(msgs.take(at)) { assertNull(r.card.detailText, ready(r.card)) }
        r.ev(listOf(msgs[at])); layout(a)
        val button = ready(r.card)!!
        assertEquals("Move the mic back", r.card.instructionText); assertEquals("Tap Ready when the mic is back", r.card.detailText)
        assertEquals("Ready", (button as TextView).text.toString()); assertTrue(button.isClickable)
        assertEquals("the expected action is filled", KitButton.Kind.FILLED, (button as KitButton).kind)
        assertEquals(KitButton.Kind.DESTRUCTIVE, (ShotKit.tagged(r.card.root, "stop") as KitButton).kind)
        fixedPartsShow(a, r.card, "waiting"); runningRowShows(r.card, "waiting"); inView(a, r.card, "waiting")
        assertTrue(r.card.shownSteps.any { it.toString().contains("The recording could not be used.") })
        // time passing changes nothing, Back asks, a tap beside the card does nothing
        r.card.update(r.m, r.instr, r.now + 3_600_000); assertEquals("Tap Ready when the mic is back", r.card.detailText)
        ShotKit.tagged(content(a), "popup-overlay").performClick(); settle(); assertTrue(r.card.root.isShowing); assertEquals(0, a.readyTapped)
        back(a); val ask = ShadowDialog.getLatestDialog() as AlertDialog; assertTrue(ask.isShowing); ask.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertEquals(0, a.readyTapped)
        button.performClick(); button.performClick(); settle()
        assertEquals("a double tap is one tap", 1, a.readyTapped); assertNull(ready(r.card))
        r.ev(msgs.drop(at + 1)) { assertNull(r.card.detailText, ready(r.card)) }
    }

    /** Stop and Ready are whole and inside the card. */
    private fun inView(a: SessionActivity, card: SpotCard, what: String) {
        for (tag in listOf("stop", "spot-card-ready")) {
            val v = ShotKit.find(card.root) { it.tag == tag && it.isShown }!!
            val shown = Rect(); assertTrue("$what: $tag", v.getGlobalVisibleRect(shown))
            assertEquals("$what: $tag cut in width", v.width, shown.width()); assertEquals("$what: $tag cut in height", v.height, shown.height())
            assertTrue("$what: $tag is a full touch target", v.height >= a.dp(40))
        }
    }

    @Test fun `on the first spot with its seven steps Ready and Stop are in view without scrolling`() {
        val a = live(0); val r = Run(a, plan(main, first = true))
        r.ev(firstSpot + "$main: analyzing sweep 1 failed (IllegalStateException: no usable impulse response)" + waiting(main)); layout(a)
        assertEquals(8, r.card.shownSteps.size)
        fixedPartsShow(a, r.card, "first spot, waiting"); inView(a, r.card, "first spot, waiting"); runningRowShows(r.card, "first spot, waiting")
    }

    /** Where [v] is on the screen (the buttons are in nothing that scrolls). */
    private fun bounds(a: SessionActivity, v: View) = Rect(0, 0, v.width, v.height).also { content(a).offsetDescendantRectToMyCoords(v, it) }
    private fun button(card: SpotCard, tag: String): View = ShotKit.find(card.root) { it.tag == tag && it.isShown }!!

    /** A finger down and up at a point of the window. */
    private fun touch(a: SessionActivity, x: Int, y: Int) {
        val t = android.os.SystemClock.uptimeMillis()
        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val e = android.view.MotionEvent.obtain(t, t, action, x.toFloat(), y.toFloat(), 0)
            content(a).dispatchTouchEvent(e); e.recycle()
        }
        settle()
    }

    @Test fun `Ready has its place to itself, Stop and Details do not move when it comes or goes`() {
        for (open in listOf(false, true)) {
            val what = if (open) "with Hide details" else "with Details"
            val a = live(); val r = Run(a, plan("Spot 3")); r.card.setDetailsOpen(open)
            val msgs = repeatedAtTheEnd("Spot 3"); val at = msgs.indexOf(waiting("Spot 3"))
            r.ev(msgs.take(at)); layout(a)
            val stopAt = bounds(a, button(r.card, "stop")); val detailsAt = bounds(a, button(r.card, "spot-card-details"))
            fun unmoved(whenSo: String) {
                layout(a)
                assertEquals("$what, $whenSo: Stop", stopAt, bounds(a, button(r.card, "stop")))
                assertEquals("$what, $whenSo: Details", detailsAt, bounds(a, button(r.card, "spot-card-details")))
            }
            r.ev(listOf(msgs[at])); unmoved("waiting")
            val readyAt = bounds(a, button(r.card, "spot-card-ready"))
            assertFalse("$what: Details under Ready", Rect.intersects(readyAt, detailsAt))
            assertFalse("$what: Stop under Ready", Rect.intersects(readyAt, stopAt))
            r.ev(listOf(msgs[at + 1])); unmoved("tapped")
            assertNull(ready(r.card))
            // and when the spot fails right after the tap, Close does not turn up under the finger
            r.fail("The microphone is not there any more after the wait"); layout(a)
            assertFalse("$what: Close where Ready was", Rect.intersects(readyAt, bounds(a, button(r.card, "close"))))
            assertFalse("$what: Details where Ready was", Rect.intersects(readyAt, bounds(a, button(r.card, "spot-card-details"))))
        }
    }

    @Test fun `a double tap on the spot where Ready is taps Ready once and opens nothing`() {
        val a = live(); val r = Run(a, plan("Spot 3"))
        r.ev(repeatedAtTheEnd("Spot 3").takeWhile { !it.contains("Ready tapped") }); layout(a)
        val at = bounds(a, button(r.card, "spot-card-ready"))
        touch(a, at.centerX(), at.centerY())
        assertEquals("the first tap is Ready", 1, a.readyTapped); assertNull(ready(r.card))
        layout(a); touch(a, at.centerX(), at.centerY())
        assertEquals(1, a.readyTapped); assertFalse("the second tap did not open the step log", r.card.detailsShown)
        assertNull("nor ask to stop", ShadowDialog.getLatestDialog()); assertTrue(r.card.root.isShowing)
    }

    /**
     * The step log opened and closed while a repeat waits: Ready stays where it is and never lies over Details, and a double tap on the
     * right end of Hide details only closes and opens the log. [stacked]: at this text size Ready has a line of its own.
     */
    private fun detailsNeverMovesReady(stacked: Boolean) {
        val a = live(); val r = Run(a, plan("Spot 3"))
        r.ev(repeatedAtTheEnd("Spot 3").takeWhile { !it.contains("Ready tapped") }); layout(a)
        fun readyNow() = bounds(a, button(r.card, "spot-card-ready"))
        fun detailsNow() = bounds(a, button(r.card, "spot-card-details"))
        val readyAt = readyNow(); val detailsAt = detailsNow()
        for (open in listOf(true, false, true)) {
            r.card.setDetailsOpen(open); layout(a)
            val what = if (open) "with Hide details" else "with Details"
            assertEquals("$what: Ready", readyAt, readyNow())
            assertEquals("$what: Details", detailsAt, detailsNow())
            assertFalse("$what: Details ${detailsNow()} under Ready ${readyNow()}", Rect.intersects(readyNow(), detailsNow()))
            if (stacked) assertTrue("$what: Ready ${readyNow()} is above Details ${detailsNow()}", readyNow().bottom <= detailsNow().top)
        }
        val x = detailsNow().right - a.dp(4); val y = detailsNow().centerY()
        touch(a, x, y)
        assertFalse("the first tap is Hide details", r.card.detailsShown); assertEquals(0, a.readyTapped)
        layout(a); touch(a, x, y)
        assertEquals("the second tap did not meet Ready", 0, a.readyTapped); assertTrue("it is Details again", r.card.detailsShown)
        assertNotNull("the repeat still waits", ready(r.card))
    }

    @Test @Config(qualifiers = SMALL, fontScale = 1.5f) fun `with large text the step log does not move Ready, and a double tap on Hide details is not Ready`() = detailsNeverMovesReady(stacked = false)
    @Test @Config(qualifiers = SMALL, fontScale = 2f) fun `with very large text the step log does not move Ready, and a double tap on Hide details is not Ready`() = detailsNeverMovesReady(stacked = true)

    @Test fun `Ready on the card reaches the engine that waits`() {
        val a = live(); val r = Run(a, plan("Spot 3"))
        r.ev(repeatedAtTheEnd("Spot 3").takeWhile { !it.contains("Ready tapped") }); layout(a)
        val wait = EngineWait(object : app.roomeq.android.engine.AudioInput { override val sampleRate = 48_000; override fun start(sink: (FloatArray, Int) -> Unit) {}; override fun stop() {} })
        try {
            a.engine = wait.engine
            wait.begin()
            assertTrue(wait.waits)
            button(r.card, "spot-card-ready").performClick(); settle()
            assertTrue("the tap did not reach the engine", wait.ends())
            assertNull(wait.outcome!!.exceptionOrNull())
        } finally { wait.close() }
    }

    @Test fun `the Stop question does not say that measuring goes on while a repeat waits`() {
        val a = live(); Run(a, plan("Spot 3"))
        val msgs = repeatedAtTheEnd("Spot 3"); val at = msgs.indexOf(waiting("Spot 3"))
        msgs.take(at).forEach { a.progress(it) }; settle()
        fun ask() = a.askStop()!!.also { settle() }
        fun words(d: AlertDialog) = ShotKit.text(d.window!!.decorView)
        val open = ask()
        assertTrue(words(open), words(open).contains("Measuring keeps going while you decide."))
        a.progress(msgs[at]); settle()   // the wait begins behind the question
        assertFalse(words(open), words(open).contains("keeps going")); assertTrue(words(open), words(open).contains("Nothing is recorded until you tap Ready."))
        open.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        val inWait = ask()
        assertFalse(words(inWait), words(inWait).contains("keeps going")); assertTrue(words(inWait), words(inWait).contains("This cannot be undone."))
        a.progress(msgs[at + 1]); settle()   // tapped
        assertTrue(words(inWait), words(inWait).contains("Measuring keeps going while you decide."))
        inWait.dismiss(); a.previewSpotEnds(); settle()
    }

    /** The card as it waits, with the three buttons whole, and the picture of it. */
    private fun waitingInLargeText(theme: String, name: String, onTheCard: (SessionActivity, SpotCard) -> Unit = { _, _ -> }) {
        val a = live(); val r = Run(a, plan("Spot 3")); r.ev(repeatedAtTheEnd("Spot 3").takeWhile { !it.contains("Ready tapped") }); layout(a)
        inView(a, r.card, name)
        for (tag in listOf("stop", "spot-card-details", "spot-card-ready")) assertEquals("$tag on one line", 1, (button(r.card, tag) as TextView).lineCount)
        onTheCard(a, r.card)
        ShotKit.screen(a, a.shellView, "small-$name", "popup-$theme"); a.previewSpotEnds(); settle()
    }

    @Test @Config(qualifiers = SMALL, fontScale = 1.5f) fun `with large text the three buttons still fit`() = waitingInLargeText("light", "15-waiting-large-text")
    @Test @Config(qualifiers = "w360dp-h640dp-night-xhdpi", fontScale = 1.5f) fun `with large text the three buttons still fit, dark`() = waitingInLargeText("dark", "15-waiting-large-text")

    /**
     * No button is cut off or lies over another, with Details and with Hide details. Details is as wide as the longer label, so the three do
     * not fit on one line and Ready is above the others with either; Hide details is the state left for the picture.
     */
    private fun stacked(a: SessionActivity, card: SpotCard) {
        for (open in listOf(false, true)) {
            card.setDetailsOpen(open); layout(a)
            val what = if (open) "with Hide details" else "with Details"
            val all = listOf("stop", "spot-card-details", "spot-card-ready").map { it to button(card, it) }
            val ready = bounds(a, all.last().second)
            for ((tag, v) in all.dropLast(1)) assertTrue("$what: Ready is above $tag ($ready, ${bounds(a, v)})", ready.bottom <= bounds(a, v).top)
            for ((i, one) in all.withIndex()) {
                val (tag, v) = one
                val shown = Rect(); assertTrue("$what: $tag", v.getGlobalVisibleRect(shown))
                assertEquals("$what: $tag cut in width", v.width, shown.width()); assertEquals("$what: $tag cut in height", v.height, shown.height())
                val b = v as TextView
                assertTrue("$what: $tag's words are cut", b.layout.getLineWidth(0) <= b.width - b.paddingLeft - b.paddingRight)
                for ((other, w) in all.drop(i + 1)) assertFalse("$what: $tag over $other", Rect.intersects(bounds(a, v), bounds(a, w)))
            }
        }
    }

    @Test @Config(qualifiers = SMALL, fontScale = 2f) fun `with very large text Ready takes a line of its own`() = waitingInLargeText("light", "17-waiting-very-large-text", ::stacked)
    @Test @Config(qualifiers = "w360dp-h640dp-night-xhdpi", fontScale = 2f) fun `with very large text Ready takes a line of its own, dark`() = waitingInLargeText("dark", "17-waiting-very-large-text", ::stacked)

    @Test fun `the left side of a pair does not free the mic, the right side does`() {
        val a = live()
        for ((side, end) in listOf("Left" to "Hold the mic still", "Right" to "Done, you can move the mic")) {
            val s = "Spot 3 $dot $side"
            val r = Run(a, plan(s)).ev(listOf("$s: sweep 1 of 3") + capture + "$s: sweep 2 of 3" + capture + "$s: sweep 3 of 3" + capture + "$s: analyzing spot\u2026")
            assertEquals(end, r.card.instructionText); assertEquals("$side speaker $dot Step 5 of 5", r.card.progressLine)
        }
    }

    // ------------------------------------------------------------------ pictures

    @Test fun smallLight() = shots("light", "small")
    @Test @Config(qualifiers = "w360dp-h640dp-night-xhdpi") fun smallDark() = shots("dark", "small")
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun phoneLight() = shots("light", "phone")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun phoneDark() = shots("dark", "phone")

    private fun shots(theme: String, size: String) {
        val tag = "popup-$theme"
        fun shot(a: SessionActivity, name: String) { settle(); ShotKit.screen(a, a.shellView, "$size-$name", tag); a.previewSpotEnds(); settle() }
        val a = live(0)
        Run(a, plan(main, first = true)).ev(firstSpot.take(1)); shot(a, "01-first-spot-check")
        Run(a, plan(main, first = true)).ev(firstSpot.take(3 + capture.size + 1 + 5)); shot(a, "02-first-spot-same-sweep-again")
        Run(a, plan(main, first = true)).ev(firstSpot.takeWhile { !it.contains("nudge") } + nudge(main)); shot(a, "03-first-spot-move")
        val b = live(2)
        Run(b, plan("Spot 3")).ev(later("Spot 3")); shot(b, "04-later-spot-playing")
        Run(b, plan("Spot 3")).ev(repeated("Spot 3")); shot(b, "05-repeat")
        Run(b, plan("Spot 3")).ev(listOf("Spot 3: sweep 1 of 3") + capture + "Spot 3: sweep 2 of 3" + capture + "Spot 3: sweep 3 of 3" + capture + "Spot 3: analyzing spot\u2026"); shot(b, "06-check-the-result")
        Run(b, plan("Spot 3")).ev(later("Spot 3")).fail("The microphone stopped delivering sound"); shot(b, "07-failed")
        Run(b, plan("Moving mic 3", mode = MeasureMode.MOVING_MIC)).ev(listOf(listen) + play + "Moving mic 3: test sound heard - move the mic slowly around the listening area" + "Moving mic 3: 12 of 45 s integrated"); shot(b, "08-moving-mic")
        Run(b, plan("Spot 3 $dot Left")).ev(later("Spot 3 $dot Left")); shot(b, "09-pair-left")
        Run(b, plan("Spot 2", kind = MeasureKind.REFINE)).ev(later("Spot 2")); shot(b, "10-refine")
        Run(b, plan("Spot 3")).ev(later("Spot 3")).card.setDetailsOpen(true); shot(b, "11-details")
        Run(b, plan("Spot 3")).ev(repeatedAtTheEnd("Spot 3").takeWhile { !it.contains("Ready tapped") }); shot(b, "13-repeat-waits-for-ready")
        Run(b, plan("Spot 3")).ev(repeatedAtTheEnd("Spot 3").takeWhile { !it.contains("redo sweep") }); shot(b, "14-ready-tapped")
        val c = live(0)
        Run(c, plan(main, first = true)).ev(firstSpot + "$main: analyzing sweep 1 failed (IllegalStateException: no usable impulse response)" + waiting(main)); shot(c, "16-first-spot-waits-for-ready")
        Run(b, plan("Spot 3", n = 8)).ev((1..5).flatMap { listOf("Spot 3: sweep $it of 8") + capture } + "Spot 3: sweep 6 of 8" + listen); shot(b, "12-eight-sweeps")
    }

    companion object {
        const val SMALL = "w360dp-h640dp-notnight-xhdpi"
        /** The status bar and three navigation buttons, dp. */
        const val BARS = 72
    }
}
