package app.roomeq.android.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.PlainKind
import app.roomeq.android.engine.PlainState
import app.roomeq.android.engine.PlainStep
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.SpotNames
import app.roomeq.android.engine.SpotSteps
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepLine
import app.roomeq.android.engine.StepState
import app.roomeq.android.engine.SweepPhase
import app.roomeq.android.ui.kit.Badge
import app.roomeq.android.ui.kit.CardButtons
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.LevelMeter
import app.roomeq.android.ui.kit.PopupCard
import app.roomeq.android.ui.kit.Tokens
import kotlin.math.log10

/**
 * The spot that is being measured, as a popup card over the dimmed screen: the spot badge and "Step 3 of 5", ONE large instruction for the
 * hands, what happens now with the time left, every step of the spot in plain words ([SpotSteps]), the live mic level, and Stop and
 * Details. Only the list scrolls, when the screen is too low for all of it, and then it follows the step that runs. Details swaps the plain
 * steps for the technical step log ([StepChecklist.lines]). While a sweep that is repeated after the others waits for the user to bring
 * the mic back, the card has Ready as well ([onReady]) and no level meter: nothing is recorded until the tap.
 * The activity opens it when a spot starts and drops it when the spot ends: nobody has to close it. A tap beside it does nothing and Back
 * is the same question as Stop. Only a spot that failed keeps its card ([endedFailed]), with the step that failed and a Close.
 * Everything comes from [StepChecklist] (the engine's own progress messages); this class draws it.
 */
class SpotCard(private val a: Activity, private val onClose: () -> Unit = {}, private val onReady: () -> Unit = {}, private val onStop: () -> Unit) {
    private val s = Tokens.of(a)

    /** A live mic reading for the meter: the last block's peak and the room noise of the mic check (both dBFS; null: not known). */
    class LevelReading(val peakDbfs: Double, val roomNoiseDbfs: Double?)

    /** Where the live mic level comes from (null: no meter reading, the meter shows a dash). Read every 250 ms while the spot runs. */
    var levelSource: (() -> LevelReading?)? = null

    private val badge = Badge(a, "Spot", Badge.Kind.ACCENT).apply { tag = "spot-card-badge" }
    private val progressText = Kit.text(a, "", Tokens.Type.VALUE, s.muted).apply { gravity = Gravity.END; tag = "spot-card-progress" }
    private val subtitle = Kit.text(a, "", Tokens.Type.VALUE, s.muted).apply { visibility = View.GONE }
    private val instruction = Kit.text(a, "", Tokens.Type.INSTRUCTION, s.ink, medium = true).apply { tag = "spot-card-instruction"; if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true }
    private val detail = Kit.text(a, "", Tokens.Type.BODY, s.muted).apply { tag = "spot-card-detail" }
    private val meter = LevelMeter(a, ends = false).apply { tag = "spot-card-meter" }
    private val stepList = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; tag = "spot-card-steps" }
    private val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; tag = "spot-card-log" }

    /** Stop: a red outline that asks first (the activity's stop question). Gone once the spot failed. */
    private val stopButton = KitButton(a, "Stop", KitButton.Kind.DESTRUCTIVE, small = true).apply { tag = "stop"; setOnClickListener { onStop() } }
    /** Swaps the plain steps for the technical step log and back. */
    private val detailsButton = KitButton(a, DETAILS, KitButton.Kind.TEXT, small = true, onColor = s.muted).apply { tag = "spot-card-details"; setOnClickListener { setDetailsOpen(!detailsOpen) } }
    /** On the card only once the spot failed (a running spot has no Close). */
    private val close = KitButton(a, "Close", KitButton.Kind.FILLED, small = true).apply { tag = "close"; setOnClickListener { onClose() } }
    /** On the card only while a repeat waits for the user: the mic is back, record. One tap: it goes at once. */
    private val readyButton = KitButton(a, "Ready", KitButton.Kind.FILLED, small = true).apply {
        tag = "spot-card-ready"; visibility = View.GONE
        // a second tap that was already on its way finds it gone
        setOnClickListener { if (visibility == View.VISIBLE) { visibility = View.GONE; onReady() } }
    }
    /** Stop and Details at the left; Ready has the right edge to itself, so no tap meant for another button ever meets it. */
    private val buttons = CardButtons(a).apply {
        addView(stopButton); addView(detailsButton); addView(readyButton)
        end = readyButton
    }

    /** The card itself; [showIn] puts it over the screen, the screenshot tests can draw it alone. */
    val root = PopupCard(a).apply {
        tag = "spot-card"
        head.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(progressText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = a.dp(12) })
        })
        head.addView(subtitle, lp(4))
        head.addView(instruction, lp(8))
        head.addView(detail, lp(0))
        body.addView(stepList, lp(0))
        body.addView(list, lp(0))
        foot.addView(meter, lp(10))
        foot.addView(buttons, lp(4))
        onConfig = { sizeUp(); bindSteps() }
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(top) }

    private var detailsOpen = false
    private var checklist: StepChecklist? = null
    private var view: SpotSteps? = null
    private val countdowns = ArrayList<Pair<TextView, StepLine>>()
    private val main = Handler(Looper.getMainLooper())
    private var ticking = false
    /** The step the list was last scrolled to, and what TalkBack was last told. */
    private var followed: String? = null
    private var said = ""
    /** A low screen (or large text): smaller gaps and texts, so that every step of a first spot fits a 360 x 640 dp phone. */
    private var compact = false
    /** One chain, re-posted only by itself every 250 ms while the card shows; [start] and [close] remove it first. */
    private val tick = object : Runnable { override fun run() { if (ticking) { tickRuns++; refreshCountdowns(System.currentTimeMillis()); refreshLevel(); main.postDelayed(this, 250) } } }

    init { sizeUp() }

    /** Test hooks: how often the countdown tick ran, how many countdowns it updates, how many rows the step log has. */
    internal var tickRuns = 0; private set
    internal val countdownRows: Int get() = countdowns.size
    internal val rowCount: Int get() = list.childCount
    internal val detailsShown: Boolean get() = detailsOpen
    internal val instructionText: String get() = instruction.text.toString()
    internal val detailText: String get() = detail.text.toString()
    internal val progressLine: String get() = progressText.text.toString()
    internal val badgeText: String get() = badge.text.toString()
    internal val running: Boolean get() = ticking
    internal val shownSteps: List<PlainStep> get() = (0 until stepList.childCount).mapNotNull { (stepList.getChildAt(it) as? SpotStepRow)?.step }
    /** Tells TalkBack a change (tests listen here). */
    internal var say: (String) -> Unit = { root.announceForAccessibility(it) }
    /** True while the card asks for Ready: a repeat waits for the user. */
    internal val waiting: Boolean get() = !failedShown && view?.waitingForReady == true

    fun start() { main.removeCallbacks(tick); ticking = true; main.post(tick) }

    /** Puts the card over [host] (the activity's content view). */
    fun showIn(host: FrameLayout) {
        if (root.isShowing) return
        root.showIn(host, "Measuring ${badge.text}") { back() }
        // TalkBack starts on the instruction, which it then reads (so nothing is announced here); without TalkBack this does nothing
        instruction.post { instruction.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
    }

    /** Back: the stop question while the spot runs; a failed spot's card is closed. */
    fun back() { if (failedShown) onClose() else onStop() }

    /** The spot is over: the tick stops and the card leaves the screen. Safe to call twice. */
    fun close() {
        ticking = false; main.removeCallbacks(tick)
        root.hide()
    }

    /** The spot failed: the tick stops, and Close takes the place of Stop and the meter. The failed step and its reason stay on the card. */
    fun endedFailed() {
        ticking = false; main.removeCallbacks(tick)
        failedShown = true
        buttons.removeView(stopButton); buttons.removeView(readyButton)
        if (close.parent == null) buttons.addView(close, 0)
        meter.visibility = View.GONE
    }

    /** True once [endedFailed] ran: the card stays after its job is over. */
    var failedShown = false; private set

    fun setDetailsOpen(open: Boolean) {
        detailsOpen = open
        detailsButton.text = if (open) HIDE_DETAILS else DETAILS
        list.visibility = if (open) View.VISIBLE else View.GONE
        stepList.visibility = if (open) View.GONE else View.VISIBLE
        if (open) rebuild(System.currentTimeMillis()) else { list.removeAllViews(); countdowns.clear(); followed = null; bindSteps() }
    }

    /** Redraws from [m]; [instr] is the last instruction made from the engine's messages (it says when a moving mic starts to move). */
    fun update(m: StepChecklist, instr: String?, nowMs: Long = System.currentTimeMillis()) {
        checklist = m
        val v = SpotSteps.of(m); view = v
        val (name, side) = badgeName(m.plan.name)
        put(badge, name)
        subtitle.text = if (m.plan.kind == MeasureKind.REFINE) "Measured with the curve's fit on" else ""
        subtitle.visibility = if (subtitle.text.isEmpty()) View.GONE else View.VISIBLE
        put(progressText, listOfNotNull(side?.let { "$it speaker" }, "Step ${v.number} of ${v.total}").joinToString(" \u00B7 "))
        put(instruction, instructionFor(v, instr, rightNext = side == Side.L.word))
        // while a repeat waits: Ready beside Stop, and no meter (the mic is closed)
        if (!failedShown) {
            readyButton.visibility = if (v.waitingForReady) View.VISIBLE else View.GONE
            meter.visibility = if (v.waitingForReady) View.GONE else View.VISIBLE
        }
        refreshDetail(nowMs)
        refreshLevel()
        bindSteps()
        if (detailsOpen) rebuild(nowMs)
        announce(v)
    }

    /** "Main spot" / "Spot 3" for the badge, and the side of an Individual capture ("Left" / "Right") from the capture's name. */
    private fun badgeName(raw: String): Pair<String, String?> {
        val side = Side.entries.firstOrNull { raw.endsWith(" \u00B7 ${it.word}") }
        val base = SpotNames.plain(side?.let { raw.removeSuffix(" \u00B7 ${it.word}") } ?: raw)
        return (if (SpotNames.isMain(raw)) "Main spot" else base) to side?.word
    }

    /**
     * The large line: always what the hands do now. [rightNext]: this is the left side of an Individual spot, whose right side follows at
     * the same place, so its end does not free the mic.
     */
    private fun instructionFor(v: SpotSteps, instr: String?, rightNext: Boolean): String = when {
        v.failure != null -> "This spot did not finish"
        v.ended || v.current?.kind == PlainKind.RESULT -> if (rightNext) MeasureInstruction.HOLD_STILL else DONE_TEXT
        v.current?.pause == true -> if (v.current?.repeating != null) MeasureInstruction.BACK_TEXT else MeasureInstruction.NUDGE_TEXT
        // moving mic: from the moment the noise is heard until it ends
        v.current?.phase == SweepPhase.PLAYING && instr == MeasureInstruction.MOVE_TEXT -> MeasureInstruction.MOVE_TEXT
        else -> MeasureInstruction.HOLD_STILL
    }

    /** Tells TalkBack once when the instruction or the step changes (not the countdown, nor the phases of a sweep). */
    private fun announce(v: SpotSteps) {
        // the repeat is known a moment before the wait begins: said once, with Ready, when it does
        if (v.failure == null && v.current?.pause == true && v.current?.repeating != null && !v.waitingForReady) return
        val t = listOfNotNull(instruction.text.toString(), if (v.failure != null) v.failure else v.current?.title, "Tap Ready when the mic is back".takeIf { v.waitingForReady }).joinToString(". ")
        if (t == said) return
        said = t
        if (root.isShowing) say(t)
    }

    /** The rows are kept and changed in place, so a screen reader does not lose its line with every message. */
    private fun bindSteps() {
        val v = view ?: return
        while (stepList.childCount > v.steps.size) stepList.removeViewAt(stepList.childCount - 1)
        while (stepList.childCount < v.steps.size) stepList.addView(SpotStepRow(a), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        v.steps.forEachIndexed { i, p -> (stepList.getChildAt(i) as SpotStepRow).bind(p, compact) }
        val at = v.steps.indexOfFirst { it === v.current }
        val key = "$at ${v.current?.title}"
        if (at >= 0 && key != followed && !detailsOpen) { followed = key; root.scroll.follow(stepList.getChildAt(at)) }
    }

    private fun sizeUp() {
        val c = a.resources.configuration
        compact = c.screenHeightDp / c.fontScale < LOW_SCREEN_DP
        root.setPadding(a.dp(20), a.dp(if (compact) 14 else 20), a.dp(20), a.dp(if (compact) 4 else 8))
        (root.scroll.layoutParams as LinearLayout.LayoutParams).topMargin = a.dp(if (compact) 6 else 12)
        followed = null
        holdDetailsWidth()
    }

    /**
     * Details is as wide as its longer label whichever it shows. If the width followed the label, Ready could move between its own line
     * and the row of the others at very large text, and the second tap of a double tap on Hide details would meet it.
     */
    private fun holdDetailsWidth() {
        val label = maxOf(android.text.Layout.getDesiredWidth(DETAILS, detailsButton.paint), android.text.Layout.getDesiredWidth(HIDE_DETAILS, detailsButton.paint))
        val width = kotlin.math.ceil(label).toInt() + detailsButton.compoundPaddingLeft + detailsButton.compoundPaddingRight
        detailsButton.minWidth = width; detailsButton.minimumWidth = width
    }

    private fun refreshDetail(nowMs: Long) { view?.let { put(detail, it.status(nowMs)) } }

    /** A text is set only when it changes (no relayout four times a second). */
    private fun put(v: TextView, t: String) { if (!android.text.TextUtils.equals(v.text, t)) v.text = t }

    /** The live meter: the left end is the room noise of the mic check (or -90 dBFS), the mark is clipping (0 dBFS). */
    internal fun refreshLevel() {
        if (failedShown) return
        val r = levelSource?.invoke()
        val clipAt = CLIP_MARK
        if (r == null || !r.peakDbfs.isFinite()) { meter.set(0f, clipAt, "peak \u2014"); return }
        val lo = r.roomNoiseDbfs?.takeIf { it.isFinite() && it < -6.0 } ?: -90.0
        val frac = (((r.peakDbfs - lo) / (0.0 - lo)).toFloat() * clipAt).coerceIn(0f, 1f)
        meter.set(frac, clipAt, "peak ${Fmt.dbfsU(r.peakDbfs)}")
    }

    private fun rebuild(nowMs: Long) {
        list.removeAllViews(); countdowns.clear()
        for (l in checklist?.lines().orEmpty()) list.addView(row(l, nowMs), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun refreshCountdowns(nowMs: Long) {
        refreshDetail(nowMs)
        for (i in 0 until countdowns.size) {
            val (tv, l) = countdowns[i]
            put(tv, countdownText(l, nowMs))
        }
    }

    private fun countdownText(l: StepLine, nowMs: Long): String = l.countdownSec(nowMs)?.let { Fmt.withUnit(it.toString(), "s") } ?: ""

    private fun row(l: StepLine, nowMs: Long): View {
        val sub = l.depth > 0
        val icon = StepDot(a).apply { set(dotState(l.state)) }
        val color = when (l.state) {
            StepState.FAILED -> s.danger
            StepState.WARN -> s.warn
            StepState.PENDING, StepState.SKIPPED -> s.muted
            else -> s.ink
        }
        val texts = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(Kit.text(a, l.title, if (sub) Tokens.Type.VALUE else Tokens.Type.BODY, color, medium = l.state == StepState.RUNNING || l.depth == 0 && l.state == StepState.FAILED).apply {
                if (l.note) setTextIsSelectable(true)
            })
            if (!l.detail.isNullOrEmpty()) addView(Kit.text(a, l.detail.orEmpty(), Tokens.Type.CAPTION, if (l.state == StepState.FAILED) s.danger else s.muted).apply { setTextIsSelectable(true) })
        }
        val cd = Kit.text(a, countdownText(l, nowMs), Tokens.Type.BODY, s.accent, medium = true).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL; minWidth = a.dp(48); fontFeatureSettings = Tokens.Type.TABULAR
        }
        if (l.endsAtMs != null && l.state == StepState.RUNNING) countdowns += cd to l
        return LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP
            minimumHeight = a.dp(if (sub) 32 else 40)
            setPadding(a.dp(if (sub) 34 else 0), a.dp(if (sub) 3 else 6), 0, a.dp(if (sub) 3 else 6))
            addView(icon, LinearLayout.LayoutParams(a.dp(if (sub) 20 else 24), a.dp(if (sub) 20 else 24)).apply { topMargin = a.dp(if (sub) 1 else 0); rightMargin = a.dp(10) })
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(cd, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            contentDescription = "${stateWord(l.state)}: ${l.title}${l.detail?.let { ", $it" } ?: ""}"
        }
    }

    companion object {
        /** Below this height (dp, less with large text) the card is drawn smaller. */
        private const val LOW_SCREEN_DP = 700
        private const val DONE_TEXT = "Done, you can move the mic"
        private const val DETAILS = "Details"
        private const val HIDE_DETAILS = "Hide details"

        /** Where clipping sits on the meter's track (the rest of the track is the headroom above it). */
        const val CLIP_MARK = 0.88f

        /** The mark of a line of the step log: the same marks as the plain steps have. */
        private fun dotState(s: StepState) = when (s) {
            StepState.PENDING -> PlainState.WAITING; StepState.RUNNING -> PlainState.RUNNING; StepState.DONE -> PlainState.DONE
            StepState.FAILED -> PlainState.FAILED; StepState.WARN -> PlainState.NOT_USED; StepState.SKIPPED -> PlainState.NOT_RUN
        }

        fun stateWord(s: StepState) = when (s) {
            StepState.PENDING -> "To do"; StepState.RUNNING -> "Running"; StepState.DONE -> "Done"
            StepState.FAILED -> "Failed"; StepState.WARN -> "Warning"; StepState.SKIPPED -> "Not run"
        }

        /** A linear sample peak (0 to 1) as dBFS; -inf for silence. */
        fun peakDbfs(linear: Double): Double = if (linear > 0.0) 20.0 * log10(linear) else Double.NEGATIVE_INFINITY
    }
}
