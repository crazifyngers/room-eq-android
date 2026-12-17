package app.roomeq.android.ui.kit

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.KeyEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionFile
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.ui.ChartRange
import app.roomeq.android.ui.CurveView
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.spF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The redesign's component gallery: every kit component and each chart type, light and dark, at the phone's size (412 x 915 dp,
 * 420 dpi). Pages go to app/build/screenshots-redesign/kit/<light|dark>/NN-name.png (the CI screenshots artifact). Charts and numbers
 * come from the anonymised example session engine/src/test/resources/sessions/example-room-1.json (read by path: the app module's
 * tests do not see the engine's test resources). The test also checks the rules the kit promises: 48 dp touch targets, no text under
 * 12 sp, and that the controls do what they say (chips, switch, stepper, navigation, segments, expander, bars, the chart's tap readout).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class KitGalleryTest {
    private val NB = "\u00A0"

    private class Fixture(val s: SavedSession, val o: FitOutcome) {
        val avg: Pair<DoubleArray, DoubleArray>
        val spots: List<Pair<DoubleArray, DoubleArray>>

        init {
            val c = SessionMath.combine(s.positions, s.settings, s.micCal)
            avg = c.freqHz to SessionMath.smoother.smooth(c.freqHz, c.levelDb)
            spots = s.positions.map { p -> p.response.freqHz to SessionMath.smoother.smooth(p.response.freqHz, p.response.levelDb) }
        }
    }

    private fun fixture(): Fixture {
        val f = File("../engine/src/test/resources/sessions/example-room-1.json")
        assertTrue("fixture not found at ${f.absoluteFile.normalize()} (run from the app module dir)", f.isFile)
        val s = SessionFile.decode(f.readText())
        return Fixture(s, Retune.show(s, s.fits[0]))
    }

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun out(tag: String) = File("build/screenshots-redesign/kit/$tag").apply { mkdirs() }

    /** Adds [v] full width under what is there, [top] dp below it. */
    private fun LinearLayout.put(v: View, top: Int = 12): View {
        addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (childCount > 0) topMargin = context.dp(top) })
        return v
    }

    private fun LinearLayout.wrap(v: View, top: Int = 12): View {
        addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (childCount > 0) topMargin = context.dp(top) })
        return v
    }

    /** A phone screen: the content column (16 dp sides) and, under it, the bottom bars. */
    private class Page(val root: LinearLayout, val col: LinearLayout, val host: FrameLayout)

    private fun page(a: Activity, title: String, bottom: List<View> = emptyList()): Page {
        val s = Tokens.of(a)
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(a.dp(16), a.dp(8), a.dp(16), a.dp(12)) }
        col.addView(SectionLabel(a, title).apply { setPadding(a.dp(4), a.dp(4), a.dp(4), a.dp(4)) })
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(s.bg)
            addView(android.widget.ScrollView(a).apply { isVerticalScrollBarEnabled = false; addView(col) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))   // never squeezed: a page that is too long is cut at the bottom, not shrunk
            bottom.forEach { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        }
        val host = FrameLayout(a).apply { addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
        return Page(root, col, host)
    }

    private fun layout(a: Activity, v: View) {
        val dm = a.resources.displayMetrics
        v.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dm.heightPixels, MeasureSpec.EXACTLY))
        v.layout(0, 0, v.measuredWidth, v.measuredHeight)
    }

    private fun shoot(a: Activity, v: View, tag: String, name: String) {
        val dm = a.resources.displayMetrics
        layout(a, v)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Tokens.of(a).bg); v.draw(c)
        val f = File(out(tag), "$name.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        assertTrue(f.length() > 1000)
    }

    private fun all(v: View, into: MutableList<View> = ArrayList()): List<View> {
        into += v
        if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), into)
        return into
    }

    /** The rules every page keeps: text at least 12 sp, every tappable control at least 48 dp tall. */
    private fun checkRules(a: Activity, root: View, name: String) {
        val min = a.spF(12) - 0.01f
        for (v in all(root)) {
            if (v is TextView && v.visibility == View.VISIBLE && v.text.isNotEmpty()) assertTrue("$name: '${v.text}' is ${v.textSize} px, under 12 sp", v.textSize >= min)
            val tappable = v.isClickable && v.visibility == View.VISIBLE && v !is CurveView && v.tag != "sheet" && v.tag != "sheet-overlay" && v.height > 0
            if (tappable) assertTrue("$name: ${v.javaClass.simpleName} '${(v as? TextView)?.text ?: v.tag ?: v.contentDescription}' is ${v.height} px tall, under 48 dp", v.height >= a.dp(48))
        }
    }

    // ------------------------------------------------------------------------------------------------------------------- pages

    private fun rows(a: Activity, tag: String) {
        val s = Tokens.of(a)
        val p = page(a, "Kit · rows and state")
        p.col.put(StateCard(a, "Harman · most accurate · 10 filters", "Applied 7:02 PM from the session of Dec 6 · read back", "Undo: restore 7 filters"), 4)
        p.col.addView(SectionLabel(a, "Before you measure"))
        val stepper = Stepper(a, "90${NB}%", "Volume", {}, {})
        p.col.put(ListGroup(a)
            .add(ValueRow(a, "Microphone", "Measurement mic (USB) · calibrated · 48${NB}kHz", Icon.CHECK, LeadState.OK, Trailing.Chevron) {})
            .add(ValueRow(a, "Mic level", "Checked 6:14 PM · room noise ${Fmt.dbfsU(-82.0)}", Icon.CHECK, LeadState.OK, Trailing.Chevron) {})
            .add(ValueRow(a, "Volume", "Music Assistant volume", Icon.SPEAKER, LeadState.NEUTRAL, Trailing.Control(stepper)))
            .add(ValueRow(a, "Main spot", "H2 over limit at 80–102${NB}Hz", Icon.WARN, LeadState.WARN, Trailing.Menu) {})
            .add(switchRow(a, "Allow shelves", "Low and high shelf", checked = true) {}), 0)
        p.col.put(MeasuredWithStrip(a, listOf("90${NB}%", "HP 30${NB}Hz 24${NB}dB/oct", "USB mic", "other EQ off")))
        p.col.addView(SectionLabel(a, "Settings row values"))
        p.col.put(ListGroup(a)
            .add(ValueRow(a, "Level offset", "+ raises the target", trailing = Trailing.Value(Fmt.dbSignedU(-3.0))) {})
            .add(switchRow(a, "Match side levels", "Stereo Individual only", checked = false) {}), 0)
        checkLayout(a, p, tag, "01-rows-and-state")
        assertNotNull(ShotKit2.tagged(p.root, "state-undo"))
        // a switch row is one TalkBack stop: the row says switch, on or off; the switch itself is not a second stop
        val shelves = ShotKit2.find(p.root) { it is ValueRow && it.labelView.text == "Allow shelves" } as ValueRow
        assertTrue(shelves.createAccessibilityNodeInfo().isCheckable); assertTrue(shelves.createAccessibilityNodeInfo().isChecked)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, shelves.trailingView!!.importantForAccessibility)
        shelves.performClick(); assertFalse((shelves.trailingView as KitSwitch).checked); assertFalse(shelves.createAccessibilityNodeInfo().isChecked)
        assertEquals(s.accentContainer, (ShotKit2.tagged(p.root, "lead-ok").background as android.graphics.drawable.GradientDrawable).color?.defaultColor)
    }

    private fun cards(a: Activity, tag: String, fx: Fixture) {
        val p = page(a, "Kit · cards")
        p.col.put(AttentionCard(a, "1 thing to look at", AttentionCard.boldLead("Bass distortion", "H2 over 3${NB}% at 80–104${NB}Hz on 2 of 3 spots (up to 5.4${NB}%). The fit can still use these spots.")), 4)
        p.col.put(OkLine(a, "No compression · lowest SNR 35.2${NB}dB at 30${NB}Hz · no clipping"), 4)
        val o = fx.o
        p.col.put(FactGrid(a, listOf(
            "Fit range" to Fmt.hzRange(o.fitLowHz, o.fitHighHz),
            "Spots" to "${fx.s.positions.size}",
            "Flatness goal" to "±${Fmt.dbU(o.flatnessDb)}",
            "RMS error" to Fmt.dbU(o.residualRmsDb),
        )), 8)
        p.col.put(KitCard(a).lines("First spot", "Put the mic where you usually sit, at ear height, pointing at the ceiling.", "This becomes the main spot. The fit can give it extra weight."))
        p.col.put(StateCard(a, "Harman · most accurate · 10 filters", "Applied 7:02 PM", "Undo", compact = true), 12)
        val badges = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        badges.addView(Badge(a, "counts ×2")); badges.addView(Badge(a, "Applied", Badge.Kind.ACCENT), LinearLayout.LayoutParams(-2, -2).apply { marginStart = a.dp(8) })
        badges.addView(Badge(a, "Check", Badge.Kind.WARN), LinearLayout.LayoutParams(-2, -2).apply { marginStart = a.dp(8) })
        p.col.wrap(badges, 12)
        checkLayout(a, p, tag, "02-cards")
    }

    private fun choices(a: Activity, tag: String, fx: Fixture) {
        val p = page(a, "Kit · choices and the curve tree")
        val o = fx.o
        p.col.addView(SectionLabel(a, "Choose a fit"))
        val accurate = o.alternatives.firstOrNull { it.bands.size != o.bands.size }
        fun rowOf(n: Int) = o.searchTable.firstOrNull { it.n == n }
        val fewest = o.bands.size
        val sel = accurate?.bands?.size ?: fewest
        val first = OptionCard(a, "Most accurate · $sel filters", rowOf(sel)?.let { "RMS error ${Fmt.dbU(it.rmsDb)} · largest peak ${Fmt.dbU(it.maxDb)}" }, selected = true, badge = Badge(a, "Applied", Badge.Kind.ACCENT))
        val second = OptionCard(a, "Fewest filters, peaks within 1.0${NB}dB · $fewest filters", rowOf(fewest)?.let { "RMS error ${Fmt.dbU(it.rmsDb)} · largest peak ${Fmt.dbU(it.maxDb)}" }, selected = false)
        p.col.put(first, 0); p.col.put(second, 8)
        p.col.addView(SectionLabel(a, "Curves from this measurement"))
        val tree = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        tree.put(TreeNode(a, 0, "Measurement", "${fx.s.positions.size} spots · no EQ", icon = Icon.BARS), 0)
        tree.put(TreeNode(a, 1, "Harman", "Most accurate · $sel filters", badge = Badge(a, "Applied", Badge.Kind.ACCENT), highlighted = true, chevron = true) {}, 0)
        tree.put(TreeNode(a, 2, "Earlier fit · $fewest filters", rowOf(fewest)?.let { "RMS ${Fmt.dbU(it.rmsDb)}" }), 0)
        tree.put(TreeNode(a, 1, "Flat", "Not fitted yet", chevron = true) {}, 0)
        p.col.put(tree, 0)
        checkLayout(a, p, tag, "03-choices-and-tree")
        // the owner moves the selection; the drawing and the announcement follow
        assertTrue(first.createAccessibilityNodeInfo().isChecked); assertFalse(second.createAccessibilityNodeInfo().isChecked)
        second.setPicked(true); first.setPicked(false)
        assertTrue(second.isSelected); assertTrue(second.createAccessibilityNodeInfo().isChecked); assertFalse(first.createAccessibilityNodeInfo().isChecked)
    }

    private fun controls(a: Activity, tag: String) {
        val s = Tokens.of(a)
        val p = page(a, "Kit · chips, segments, buttons")
        val chips = ChipRow(a)
        val avg = chips.add(FilterChip(a, "Average", true, s.seriesMeasured))
        chips.add(FilterChip(a, "Spots", true, s.seriesSpot)); chips.add(FilterChip(a, "Target", false, s.seriesTarget, dashed = true))
        chips.add(FilterChip(a, "Main spot", false))
        p.col.put(chips, 0)
        val seg = SegmentedControl(a, listOf("Response", "Noise", "Distortion", "Compr."), 0)
        p.col.put(seg, 4)
        p.col.put(SegmentedControl(a, listOf("A", "X (playing)", "B"), 1, heightDp = 56), 8)
        val buttons = FlowLayout(a, gapPx = a.dp(8), lineGapPx = a.dp(4))
        buttons.addView(KitButton(a, "Filled", KitButton.Kind.FILLED)); buttons.addView(KitButton(a, "Tonal", KitButton.Kind.TONAL, icon = Icon.PLUS))
        buttons.addView(KitButton(a, "Outline", KitButton.Kind.OUTLINE)); buttons.addView(KitButton(a, "Text", KitButton.Kind.TEXT))
        buttons.addView(KitButton(a, "Delete", KitButton.Kind.DESTRUCTIVE)); buttons.addView(KitButton(a, "Stop", KitButton.Kind.DESTRUCTIVE, small = true))
        buttons.addView(KitButton(a, "Add a curve", KitButton.Kind.TONAL, small = true, icon = Icon.PLUS)); buttons.addView(KitButton(a, "Compare curves", KitButton.Kind.OUTLINE, small = true))
        p.col.put(buttons, 12)
        val sw = KitSwitch(a, false)
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        var steps = 0
        val stepper = Stepper(a, "15", "Max filters", { steps-- }, { steps++ })
        row.addView(stepper); row.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f)); row.addView(sw); row.addView(KitSwitch(a, true))
        p.col.put(row, 8)
        // bars at the bottom of a screen: Applied with Undo, a measuring bar, then the session navigation
        val applied = BottomActionBar(a).apply { add(KitButton.applied(a, "7:02 PM"), fill = true); button("Undo", KitButton.Kind.OUTLINE, Icon.UNDO) {} }
        val measuring = BottomActionBar(a).apply { button("Measure spot 4", KitButton.Kind.OUTLINE) {}; primary("Done → Results") {} }
        val stop = BottomActionBar(a).apply { button("Stop", KitButton.Kind.DESTRUCTIVE, small = true) {}; spacer(); caption("Details") }
        val fresh = BottomActionBar(a).apply { primary("New measurement", Icon.PLUS) {} }   // a full-width button with an icon: the icon sits next to the label, both centred
        var picked = -1
        val nav = NavigationBar(a, listOf("Measure" to Icon.MIC, "Results" to Icon.BARS, "EQ" to Icon.TUNE), 0) { picked = it }
        nav.setItemEnabled(2, false)
        p.col.put(applied, 16); p.col.put(measuring, 0); p.col.put(stop, 0)
        p.col.put(fresh, 0)
        p.root.addView(nav, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        checkLayout(a, p, tag, "04-chips-segments-buttons")

        // the controls do what they say
        avg.performClick(); assertFalse("a chip flips off", avg.checked); avg.performClick(); assertTrue(avg.checked)
        seg.getChildAt(2).performClick(); assertEquals(2, seg.selected)
        sw.performClick(); assertTrue(sw.checked)
        stepper.plus.performClick(); stepper.plus.performClick(); stepper.minus.performClick(); assertEquals(1, steps)
        stepper.setLimits(canDecrease = false, canIncrease = true); assertFalse(stepper.minus.isEnabled)
        ShotKit2.tagged(nav, "nav-2").performClick(); assertEquals("a disabled destination does nothing", -1, picked); assertEquals(0, nav.selected)
        ShotKit2.tagged(nav, "nav-1").performClick(); assertEquals(1, picked); assertEquals(1, nav.selected)
        val ap = ShotKit2.tagged(applied, "button-applied") as Button
        assertFalse(ap.isEnabled); assertEquals("Applied · 7:02 PM", ap.text.toString()); assertEquals(s.muted, ap.currentTextColor)
    }

    private fun feedback(a: Activity, tag: String, fx: Fixture) {
        val p = page(a, "Kit · progress, meters, A/B, bars")
        p.col.put(StepProgress(a, 5, 2, 0.55f, listOf("Noise", "Sweep 1", "Sweep 2", "Sweep 3", "Check")), 4)
        p.col.put(Kit.text(a, "Hold the mic still", Tokens.Type.INSTRUCTION, Tokens.of(a).ink, medium = true), 16)
        val meter = LevelMeter(a).apply { set(0.58f, 0.88f, "peak ${Fmt.dbfsU(-38.1)}") }
        p.col.put(meter, 12)
        val clipping = LevelMeter(a, label = "Mic level (clipping)").apply { set(0.93f, 0.88f, "peak ${Fmt.dbfsU(-0.4)}") }
        p.col.put(clipping, 12)
        p.col.put(StepProgress(a, 16, 4, 0.5f), 16)
        var ab = -1
        val big = BigAbButtons(a, "Harman · 10", "Harman · 7", 0) { ab = it }
        p.col.put(big, 12)
        val rows = fx.o.searchTable.filter { it.n > 0 }.sortedBy { it.n }
        val sel = fx.o.alternatives.firstOrNull { it.bands.size != fx.o.bands.size }?.bands?.size ?: fx.o.bands.size
        var pickedN = -1
        val bars = MiniBars(a, rows.map { it.n }, rows.map { it.rmsDb }, selected = sel, alternative = fx.o.bands.size) { pickedN = it }
        p.col.put(KitCard(a).apply {
            addView(Kit.text(a, "RMS error by filter count", Tokens.Type.CAPTION, Tokens.of(a).muted))
            addView(bars, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(6) })
        }, 12)
        val host = p.host
        checkLayout(a, p, tag, "05-progress-meters-ab-bars") {
            Snackbar.show(host, Snackbar(a, "Applied to the speaker and read back"), a.dp(16), ms = 60_000)
        }
        ShotKit2.tagged(big, "ab-1").performClick(); assertEquals(1, ab)
        assertEquals("TalkBack reads the meter by its own label", "Mic level (clipping), peak ${Fmt.dbfsU(-0.4)}", clipping.contentDescription.toString())
        // a snackbar's action closes it and runs once; a second bar replaces the first instead of stacking
        var undone = 0
        val undo = Snackbar(a, "Curve deleted", Icon.UNDO, action = "Undo") { undone++ }
        Snackbar.show(host, undo, a.dp(16))
        assertEquals("bars never stack", 1, (0 until host.childCount).count { host.getChildAt(it) is Snackbar })
        ShotKit2.tagged(undo, "snackbar-action").performClick()
        assertEquals(1, undone); assertNull("the action closed the bar", undo.parent)
        assertEquals(0, (0 until host.childCount).count { host.getChildAt(it) is Snackbar })
        assertEquals(sel, bars.selected)
        val barView = bars.getChildAt(0)
        assertTrue(barView.contentDescription.toString().contains("filters"))
        val slot = barView.width / rows.size
        val ev = { act: Int -> android.view.MotionEvent.obtain(0, 0, act, slot * 0.5f, barView.height / 2f, 0) }
        barView.dispatchTouchEvent(ev(android.view.MotionEvent.ACTION_DOWN)); barView.dispatchTouchEvent(ev(android.view.MotionEvent.ACTION_UP))
        assertEquals("tapping the first bar picks its count", rows.first().n, pickedN)
        // without touch: each count is an accessibility action of the chart
        val k = rows.size / 2
        val action = barView.createAccessibilityNodeInfo().actionList.first { it.label == "Pick ${rows[k].n} filters, ${Fmt.dbU(rows[k].rmsDb)}" }
        assertTrue(barView.performAccessibilityAction(action.id, null))
        assertEquals("the action picks its count", rows[k].n, pickedN); assertEquals(rows[k].n, bars.selected)
    }

    private fun sheet(a: Activity, tag: String) {
        val p = page(a, "Kit · bottom sheet")
        p.col.put(ListGroup(a).add(ValueRow(a, "Fit settings", "≤ 15 filters · ±1.5${NB}dB · boost ≤ 5${NB}dB · shelves", Icon.TUNE, trailing = Trailing.Chevron) {}), 4)
        val sh = BottomSheetView(a, "Fit settings", "For this curve. Fitting starts only when you tap the button.")
        sh.row(ValueRow(a, "Max filters", "Per side on stereo; the fit may use fewer", trailing = Trailing.Control(Stepper(a, "15", "Max filters", {}, {})), inSheet = true))
        sh.row(ValueRow(a, "Flatness goal", "The teal band on the graph", trailing = Trailing.Control(Stepper(a, "±1.5${NB}dB", "Flatness goal", {}, {})), inSheet = true))
        sh.row(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding(0, a.dp(10), 0, a.dp(10))
            addView(Kit.text(a, "Spots", Tokens.Type.ROW_LABEL, Tokens.of(a).ink, medium = true))
            addView(SegmentedControl(a, listOf("Favor main spot ×2", "Whole room equal"), 0), LinearLayout.LayoutParams(-1, -2).apply { topMargin = a.dp(4) })
        })
        sh.row(switchRow(a, "Allow shelves", "Low and high shelf", checked = true, inSheet = true) {})
        val adv = sh.advanced(expanded = true)
        adv.row(ValueRow(a, "Main spot weight", trailing = Trailing.Value("×2.0"), inSheet = true) {})
        adv.row(ValueRow(a, "Level alignment", "Where the target is matched to the room", trailing = Trailing.Value("300${NB}Hz – 3${NB}kHz"), inSheet = true) {})
        adv.row(ValueRow(a, "Level offset", "+ raises the target", trailing = Trailing.Value(Fmt.dbSignedU(-3.0)), inSheet = true) {})
        adv.row(switchRow(a, "Narrow bass filters", "Q up to 10 below 200${NB}Hz", checked = true, inSheet = true) {})
        sh.bar.button("Reset", KitButton.Kind.TEXT) {}
        sh.bar.primary("Fit this curve") {}
        sh.showIn(p.host)
        checkLayout(a, p, tag, "06-bottom-sheet")
        assertEquals("Advanced · 4 more", (ShotKit2.find(adv.header) { it is TextView && it.text.startsWith("Advanced") } as TextView).text.toString())
        adv.header.performClick(); assertFalse(adv.expanded); assertEquals(View.GONE, adv.rows.visibility)
        // the sheet stays inside 92 % of the screen and its action bar stays on screen
        assertTrue(sh.height <= (a.resources.displayMetrics.heightPixels * 0.92f + 1))
        assertTrue("the sheet's bar is on screen", sh.bar.bottom <= sh.height)
        // modal for TalkBack too: while the sheet is open the screen behind it is hidden from accessibility, so a swipe cannot reach
        // (and a double-tap cannot press) a control there; the sheet's own controls stay reachable
        val behindRow = ShotKit2.find(p.root) { it is ValueRow }!!
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, p.root.importantForAccessibility)
        assertFalse("a control behind the open sheet is not a TalkBack stop", behindRow.isImportantForAccessibility)
        assertTrue("the sheet's own buttons are", ShotKit2.find(sh.bar) { it is Button }!!.isImportantForAccessibility)

        // one divider list: a view that is not a row gets no line and is not counted
        val rl = RowList(a); rl.row(View(a)); rl.put(View(a)); rl.row(View(a)); rl.row(View(a))
        assertEquals(3, rl.rowCount); assertEquals("a line only between the last two rows", 5, rl.childCount)

        // closing: Back (through the activity, so it does not leave the screen), the scrim, dismiss(); onDismiss runs once each time, and
        // the same sheet can be shown again
        a.setContentView(p.host)
        // each way of closing gives every child of the host back the accessibility setting it had (here AUTO and YES), also after
        // the sheet was shown again while open
        val behind = View(a).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }
        p.host.addView(behind, 0, FrameLayout.LayoutParams(0, 0))
        fun hiddenBehind(how: String) {
            assertEquals(how, View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, p.root.importantForAccessibility)
            assertEquals(how, View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, behind.importantForAccessibility)
            assertFalse(how, behindRow.isImportantForAccessibility)
        }
        fun shownAgain(how: String) {
            assertEquals(how, View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, p.root.importantForAccessibility)
            assertEquals(how, View.IMPORTANT_FOR_ACCESSIBILITY_YES, behind.importantForAccessibility)
            assertTrue(how, behindRow.isImportantForAccessibility)
        }
        var closed = 0
        sh.showIn(p.host) { closed++ }   // shown again while it is open: replaced, not "already has a parent"
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
        layout(a, a.window.decorView)   // key events only go to laid-out views
        assertTrue("the open sheet holds the focus, so Back goes to it", ShotKit2.tagged(p.host, "sheet-overlay").hasFocus())
        assertTrue(sh.isShowing)
        hiddenBehind("shown again while open")
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)); a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        assertFalse("Back closes the sheet", sh.isShowing); assertEquals(1, closed); assertFalse("Back stayed on the screen", a.isFinishing)
        assertNull(ShotKit2.find(p.host) { it.tag == "sheet-overlay" })
        shownAgain("after Back")
        sh.showIn(p.host) { closed++ }
        hiddenBehind("open")
        assertTrue(BottomSheetView.handleBack(p.host)); assertEquals(2, closed); assertFalse(BottomSheetView.handleBack(p.host))
        shownAgain("after handleBack")
        sh.showIn(p.host) { closed++ }
        ShotKit2.tagged(p.host, "sheet-overlay").performClick(); assertEquals(3, closed); assertFalse(sh.isShowing)
        shownAgain("after a scrim tap")
        sh.showIn(p.host) { closed++ }
        hiddenBehind("open")
        sh.dismiss(); assertEquals(4, closed); assertFalse(sh.isShowing)
        shownAgain("after dismiss()")
        sh.dismiss(); assertEquals("dismiss on a closed sheet does nothing", 4, closed)
        shownAgain("after dismiss() on a closed sheet")
    }

    private fun charts(a: Activity, tag: String, fx: Fixture) {
        val s = Tokens.of(a); val o = fx.o
        // Results: response (chips are the legend) and the noise view of the main spot
        val p = page(a, "Kit · charts: response and noise")
        val chips = ChipRow(a)
        chips.add(FilterChip(a, "Average", true, s.seriesMeasured)); chips.add(FilterChip(a, "Spots", true, s.seriesSpot)); chips.add(FilterChip(a, "Target", false, s.seriesTarget, dashed = true))
        p.col.put(chips, 0)
        val resp = CurveView(a).apply {
            ChartKit.style(this, "Level (dB)")
            series = fx.spots.mapIndexed { i, (f, db) -> ChartKit.spot(s, if (i == 0) "Spots" else "", f, db) } + ChartKit.measured(s, "Average", fx.avg.first, fx.avg.second)
            fitRange = o.fitLowHz to o.fitHighHz
            showLegend = false   // the chips above are its legend
        }
        p.col.put(resp, 0)
        p.col.put(FactGrid(a, listOf("Fit range" to Fmt.hzRange(o.fitLowHz, o.fitHighHz), "Spots" to "${fx.s.positions.size}")), 8)
        val main = fx.s.positions[0]
        val noise = main.response.noiseFloorDb()
        val nv = CurveView(a).apply {
            ChartKit.style(this, "Level (dB)")
            series = listOfNotNull(ChartKit.measured(s, "Main spot", fx.spots[0].first, fx.spots[0].second), noise?.let { ChartKit.noise(s, "Noise floor", main.response.freqHz, it) })
            fitRange = o.fitLowHz to o.fitHighHz
        }
        p.col.put(nv, 12)
        checkLayout(a, p, tag, "07-chart-response-and-noise")

        // the fit: measured, target (dashed), predicted (teal), goal band, outside the fit range hatched; a tap readout at 100 Hz
        val q = page(a, "Kit · chart: fit")
        q.col.put(Kit.text(a, "Target: Harman, aligned at 300${NB}Hz–3${NB}kHz · fitted 7:00 PM", Tokens.Type.CAPTION, s.muted), 0)
        val fit = CurveView(a).apply {
            ChartKit.style(this, "Level (dB)")
            series = listOf(
                ChartKit.measured(s, "Measured", o.freqHz, o.smoothedDb),
                ChartKit.target(s, "Target", o.freqHz, o.targetDb),
                ChartKit.predicted(s, "Predicted with EQ", o.freqHz, o.predictedDb),
            )
            goal = ChartKit.goal(o.freqHz, o.targetDb, o.flatnessDb, o.fitLowHz, o.fitHighHz, "Goal ±${Fmt.dbU(o.flatnessDb)}")
            fitRange = o.fitLowHz to o.fitHighHz
            crosshairHz = 100.0
        }
        q.col.put(fit, 4)
        checkLayout(a, q, tag, "08-chart-fit-with-readout")
        val text = fit.readoutText(100.0)
        assertTrue(text, text.startsWith("100${NB}Hz: Measured ") && text.contains("${NB}dB") && text.contains("Predicted with EQ"))
        // a tap moves the crosshair; a tap on it again clears it; a tap outside the plot clears it
        val cx = fit.width / 2f; val cy = fit.height / 3f
        fit.tap(cx, cy); val hz = fit.crosshairHz; assertNotNull(hz); assertTrue("near the middle of the log axis", hz!! in 400.0..1000.0)
        fit.tap(cx + 2f, cy); assertNull(fit.crosshairHz)
        fit.tap(cx, cy); fit.tap(2f, fit.height - 2f); assertNull(fit.crosshairHz)

        // distortion in percent: H2 and H3 with their dashed limits in the same colours, not judged below the speaker's roll-off
        val r = page(a, "Kit · chart: distortion")
        val dist = main.distortion!!
        val h2 = dist.judgedRelativeDb(2).map { DistortionResult.percent(it) }.toDoubleArray()
        val h3 = dist.judgedRelativeDb(3).map { DistortionResult.percent(it) }.toDoubleArray()
        // the judged range as the Results screen takes it: the speaker's usable range inside the calibrated range
        val u = SessionMath.judgedRange(fx.s.positions, null, fx.s.settings)?.first
        val cal = SessionMath.rangeHz(fx.s.micCal)
        val lo = maxOf(cal.first, u?.lfHz ?: cal.first); val hi = minOf(cal.second, u?.hfHz ?: cal.second)
        val inRange = dist.freqHz.indices.filter { dist.freqHz[it] in lo..hi }
        val worst = inRange.flatMap { listOf(h2[it], h3[it]) }.filter { it.isFinite() }.maxOrNull() ?: 0.0
        val yr = if (worst <= 8.0) ChartRange.Range(0.0, 8.0, 2.0) else ChartRange.Range(0.0, Math.ceil(minOf(worst, 20.0) / 5) * 5, 5.0)   // the mockup's 0-8 % when it fits
        val st = fx.s.settings
        val dv = CurveView(a).apply {
            ChartKit.style(this, "Level re fundamental (%)")
            yRange = yr
            series = listOf(
                ChartKit.harmonic(s, 2, "H2", dist.freqHz, h2), ChartKit.limit(s, 2, "H2 limit ${Fmt.pctU(st.distH2Pct)}", st.distH2Pct),
                ChartKit.harmonic(s, 3, "H3", dist.freqHz, h3), ChartKit.limit(s, 3, "H3 limit ${Fmt.pctU(st.distH3Pct)}", st.distH3Pct),
            )
            if (hi > lo) { fitRange = lo to hi; rangeLabels = "Judged" to "Not judged" }
            crosshairHz = 90.0
        }
        r.col.put(SegmentedControl(a, listOf("Response", "Noise", "Distortion", "Compr."), 2), 0)
        r.col.put(dv, 4)
        if (hi > lo) r.col.put(Kit.text(a, "Below ${Fmt.hzU(lo)} the speaker is rolling off, so distortion there is not judged.", Tokens.Type.VALUE, s.muted), 8)
        checkLayout(a, r, tag, "09-chart-distortion")
        assertTrue(dv.readoutText(90.0).contains("${NB}%"))
    }

    private fun dialogs(a: Activity, tag: String) {
        val ui = Ui(a)
        val made = listOf(
            ui.confirmDestructive("Stop measuring?", "The sweeps of this spot are discarded. The spots before it are kept.", ok = "Stop", cancel = "Keep measuring") {},
            ui.resultDialog(Ui.Outcome.PASSED, "Peak ${Fmt.dbfsU(-38.0)}, room noise ${Fmt.dbfsU(-82.0)}. Good for measuring.", emptyList(), "", again = {}),
            ui.confirmDestructive("Delete this session?", "3 spots and 2 curves are lost. The speaker's EQ is not changed.", ok = "Delete", cancel = "Keep") {},
        ).map { it!! }
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()   // let each dialog's show listener style its buttons
        val pal = app.roomeq.android.ui.Pal.of(a)
        for (d in made) {
            assertEquals("the quiet button is teal text", pal.accent, d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).currentTextColor)
            val right = d.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            assertTrue("the right button is a filled teal or a red outline pill", right.currentTextColor == pal.onAccent || right.currentTextColor == pal.danger)
        }
        val dm = a.resources.displayMetrics
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Tokens.of(a).surface2)
        var y = a.dp(24).toFloat()
        for (d in made) {
            val dv = d.window!!.decorView
            dv.measure(MeasureSpec.makeMeasureSpec((dm.widthPixels * 0.9).toInt(), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            dv.layout(0, 0, dv.measuredWidth, dv.measuredHeight)
            c.save(); c.translate(((dm.widthPixels - dv.measuredWidth) / 2).toFloat(), y); dv.draw(c); c.restore()
            y += dv.measuredHeight + a.dp(16)
            d.dismiss()
        }
        ui.shutdown()
        val f = File(out(tag), "10-dialog-roles.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        assertTrue(f.length() > 1000)
    }

    /** Bars with a spacer at the bottom of a screen: each stays its own height, its last action at the right end, the content above shown. */
    private fun spacerBars(a: Activity, tag: String) {
        val stop = BottomActionBar(a).apply { button("Stop", KitButton.Kind.DESTRUCTIVE, small = true) {}; spacer(); button("Details", KitButton.Kind.TEXT) {} }
        val remove = BottomActionBar(a).apply { button("Remove spot", KitButton.Kind.DESTRUCTIVE) {}; spacer(); button("Close", KitButton.Kind.TEXT) {} }
        val p = page(a, "Kit · bars with a spacer", bottom = listOf(stop, remove))
        p.col.put(KitCard(a).lines("Spot 2", "Measuring. Keep the room quiet.", "The bar below pushes Details to the right end."), 4)
        p.col.put(ListGroup(a)
            .add(ValueRow(a, "Spot 1", "Main spot · 3 sweeps", Icon.CHECK, LeadState.OK, Trailing.Chevron) {})
            .add(ValueRow(a, "Spot 2", "Sweep 2 of 3", Icon.MIC, LeadState.NEUTRAL, Trailing.Menu) {}), 12)
        checkLayout(a, p, tag, "11-bars-with-a-spacer")
        for (b in listOf(stop, remove)) {
            assertTrue("a bar with a spacer is ${b.height} px tall, at least 120 dp", b.height < a.dp(120))
            val last = b.row.getChildAt(b.row.childCount - 1)
            assertEquals("the last action sits at the right end", b.row.width - b.row.paddingRight, last.right)
        }
        assertTrue("the content above the bars is shown", p.root.getChildAt(0).height > p.root.height / 2)
    }

    /** Lays the page out (after [overlay] adds anything on top), checks the rules and saves it. */
    private fun checkLayout(a: Activity, p: Page, tag: String, name: String, overlay: () -> Unit = {}) {
        overlay()
        layout(a, p.host)
        checkRules(a, p.host, name)
        shoot(a, p.host, tag, name)
    }

    private fun gallery(tag: String) {
        out(tag).deleteRecursively()
        val fx = fixture()
        rows(activity(), tag); cards(activity(), tag, fx); choices(activity(), tag, fx); controls(activity(), tag); feedback(activity(), tag, fx)
        sheet(activity(), tag); charts(activity(), tag, fx); dialogs(activity(), tag); spacerBars(activity(), tag)
        val names = out(tag).list()!!.sorted()
        assertEquals(names.toString(), 11, names.size)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = gallery("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = gallery("dark")

    /** A kit chart with two named lines from the fixture's fit, attached to [a] (no screenshot). */
    private fun readoutChart(a: Activity, o: FitOutcome): CurveView {
        val s = Tokens.of(a)
        val cv = CurveView(a).apply {
            ChartKit.style(this, "Level (dB)")
            series = listOf(ChartKit.measured(s, "Measured", o.freqHz, o.smoothedDb), ChartKit.predicted(s, "Predicted with EQ", o.freqHz, o.predictedDb))
        }
        a.setContentView(FrameLayout(a).apply { addView(cv) })
        return cv
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the chart readout works without touch`() {
        val a = activity(); val cv = readoutChart(a, fixture().o)
        fun actions() = cv.createAccessibilityNodeInfo().actionList
        fun has(label: String) = actions().any { it.label == label }
        fun act(label: String) {
            val x = actions().firstOrNull { it.label == label } ?: error("no action '$label' in ${actions().map { it.label }}")
            assertTrue(label, cv.performAccessibilityAction(x.id, null))
        }
        fun at(hz: Double) {
            assertEquals(hz, cv.crosshairHz!!, 1e-9)
            assertEquals("the description is the readout", cv.readoutText(hz), cv.contentDescription.toString())
        }
        // before any readout TalkBack can still stop on the chart (it says what the chart shows) and offers the Read at actions
        assertNull(cv.crosshairHz)
        assertTrue(cv.isImportantForAccessibility); assertEquals("Graph: Level (dB) by frequency", cv.contentDescription.toString())
        for (hz in CurveView.READ_AT_HZ) assertTrue("Read at ${Fmt.hzU(hz)}", has("Read at ${Fmt.hzU(hz)}"))
        assertFalse("nothing to move or clear yet", has("Move readout left") || has("Move readout right") || has("Clear readout"))
        act("Read at ${Fmt.hzU(100.0)}"); at(100.0)
        assertTrue(cv.contentDescription.toString(), cv.contentDescription.toString().startsWith("100${NB}Hz: Measured ") && cv.contentDescription.toString().contains("Predicted with EQ"))
        // one gridline at a time; from a tap between gridlines, to the next one
        act("Move readout right"); at(200.0)
        act("Move readout left"); act("Move readout left"); at(50.0)
        act("Move readout left"); at(20.0); assertFalse("no gridline left of 20 Hz", has("Move readout left"))
        act("Read at ${Fmt.hzU(10000.0)}"); at(10000.0)
        act("Move readout right"); at(20000.0); assertFalse("no gridline right of 20 kHz", has("Move readout right"))
        cv.crosshairHz = 700.0
        act("Move readout left"); at(500.0)
        cv.crosshairHz = 700.0
        act("Move readout right"); at(1000.0)
        act("Clear readout"); assertNull(cv.crosshairHz); assertEquals("Graph: Level (dB) by frequency", cv.contentDescription.toString())
        // a chart that takes no taps offers no readout actions either
        val readAt = actions().first { it.label == "Read at ${Fmt.hzU(1000.0)}" }.id
        cv.crosshairEnabled = false
        assertTrue(actions().none { it.label?.startsWith("Read at") == true })
        assertFalse(cv.performAccessibilityAction(readAt, null)); assertNull(cv.crosshairHz)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the chart readout follows the lines it reads`() {
        val a = activity(); val o = fixture().o; val s = Tokens.of(a)
        val cv = readoutChart(a, o)
        cv.crosshairHz = 100.0
        assertTrue(cv.contentDescription.toString().contains("Measured"))
        // new lines while the crosshair is shown: TalkBack reads the new names and values, not the old ones
        val before = cv.contentDescription.toString()
        val raised = DoubleArray(o.smoothedDb.size) { o.smoothedDb[it] + 6.0 }
        cv.series = listOf(ChartKit.measured(s, "Shifted", o.freqHz, raised))
        val d = cv.contentDescription.toString()
        assertEquals(cv.readoutText(100.0), d)
        val now = "Shifted ${ChartReadout.format(ChartReadout.valueAt(o.freqHz, raised, 100.0)!!, "dB")}"
        assertTrue(d, d.contains(now)); assertFalse(before, before.contains(now))
        assertFalse(d, d.contains("Measured") || d.contains("Predicted"))
        // a new unit, or a new axis title that names one
        cv.yUnit = "%"; assertTrue(cv.contentDescription.toString(), cv.contentDescription.toString().contains("${NB}%"))
        cv.yUnit = null; assertTrue(cv.contentDescription.toString(), cv.contentDescription.toString().contains("${NB}dB"))
        cv.yLabel = "Level re fundamental (%)"; assertTrue(cv.contentDescription.toString(), cv.contentDescription.toString().contains("${NB}%"))
        assertEquals(cv.readoutText(100.0), cv.contentDescription.toString())
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `a switch row's click event says on or off`() {
        val a = activity()
        var state: Boolean? = null
        val row = switchRow(a, "Allow shelves", "Low and high shelf", checked = true) { state = it }
        a.setContentView(FrameLayout(a).apply { addView(row) })
        row.performClick(); assertEquals(false, state)
        val ev = android.view.accessibility.AccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED)
        row.onInitializeAccessibilityEvent(ev)
        assertEquals(android.widget.Switch::class.java.name, ev.className.toString()); assertFalse("the event has the new state", ev.isChecked)
        row.performClick()
        val ev2 = android.view.accessibility.AccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED)
        row.onInitializeAccessibilityEvent(ev2); assertTrue(ev2.isChecked)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun `the kit follows the phone's dark mode`() {
        val a = activity()
        assertTrue(Tokens.isDark(a)); assertEquals(Tokens.dark.bg, Tokens.of(a).bg)
        assertEquals(Tokens.dark.surface, app.roomeq.android.ui.Pal.of(a).card)
        assertEquals(Color.alpha(Tokens.dark.goalBand) < 255, true)
    }
}

/** View lookups for the kit tests. */
internal object ShotKit2 {
    fun find(v: View, pred: (View) -> Boolean): View? {
        if (pred(v)) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i), pred)?.let { return it }
        return null
    }

    fun tagged(root: View, tag: String): View = find(root) { it.tag == tag } ?: error("no view tagged '$tag'")
}
