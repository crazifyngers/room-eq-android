package app.roomeq.android.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.SpotNames
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepKind
import app.roomeq.android.engine.StepLine
import app.roomeq.android.engine.StepState
import app.roomeq.android.ui.kit.Badge
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.LevelMeter
import app.roomeq.android.ui.kit.StepProgress
import app.roomeq.android.ui.kit.Tokens
import kotlin.math.log10

/**
 * The spot that is being measured, as one card on the Measure tab (redesign 2026-12, mockup screen 5): the spot badge and its progress
 * ("Sweep 2 of 3"; the time left for a moving mic; which side plays for an Individual pair), the segmented step bar with its labels, ONE
 * large instruction for the hands, the status line, and the live mic level between the room noise and clipping. The step log of the spot
 * opens under Details. Stop and Details sit in the screen's bottom bar ([stopButton], [detailsButton]); the card has no Close while the
 * spot runs: the activity drops it when the spot ends and the spot appears as a row of the list. Only a spot that failed keeps its card
 * ([endedFailed]) so the step that failed can be read; that card gets a quiet Close.
 * The lines come from [StepChecklist] only (the engine's own progress messages); this class draws them.
 */
class SpotCard(private val a: Activity, private val pal: Pal, private val onClose: () -> Unit = {}, private val onStop: () -> Unit) {
    private val s = Tokens.of(a)

    /** A live mic reading for the meter: the last block's peak and the room noise of the mic check (both dBFS; null: not known). */
    class LevelReading(val peakDbfs: Double, val roomNoiseDbfs: Double?)

    /** Where the live mic level comes from (null: no meter reading, the meter shows a dash). Read every 250 ms while the spot runs. */
    var levelSource: (() -> LevelReading?)? = null

    private val badge = Badge(a, "Spot", Badge.Kind.ACCENT).apply { tag = "spot-card-badge" }
    private val progressText = Kit.text(a, "", Tokens.Type.VALUE, s.muted).apply { fontFeatureSettings = Tokens.Type.TABULAR; gravity = Gravity.END; tag = "spot-card-progress" }
    private val subtitle = Kit.text(a, "", Tokens.Type.VALUE, s.muted).apply { visibility = View.GONE }
    private val barHolder = FrameLayout(a)
    private var bar: StepProgress? = null
    private var barKey: List<String> = emptyList()
    private val instruction = Kit.text(a, "", Tokens.Type.INSTRUCTION, s.ink, medium = true).apply { tag = "spot-card-instruction"; setLineSpacing(0f, 1.1f) }
    private val detail = Kit.text(a, "", Tokens.Type.BODY, s.muted).apply { tag = "spot-card-detail" }
    private val meter = LevelMeter(a).apply { tag = "spot-card-meter" }
    private val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; tag = "spot-card-log" }
    /** The quiet Close of a failed spot's card: on the card only once the spot failed (a running spot has no Close). */
    private val close = KitButton(a, "Close", KitButton.Kind.TEXT, small = true).apply { tag = "close"; setOnClickListener { onClose() } }

    /** Stop for the bottom bar: a red outline that asks first (the activity's stop question). */
    val stopButton: KitButton = KitButton(a, "Stop", KitButton.Kind.DESTRUCTIVE, small = true).apply { tag = "stop"; setOnClickListener { onStop() } }
    /** Details for the bottom bar: opens and closes the step log under the card. */
    val detailsButton: KitButton = KitButton(a, "Details", KitButton.Kind.TEXT, small = true).apply { tag = "spot-card-details"; setOnClickListener { setDetailsOpen(!detailsOpen) } }

    /** The whole card; the Measure tab adds it to its column and the screenshot tests draw it. */
    val root = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; tag = "spot-card"
        background = Kit.shape(s.surface, a.dpF(Tokens.Radius.CARD), s.border, a.dp(1))
        setPadding(a.dp(18), a.dp(18), a.dp(18), a.dp(16))
        addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(progressText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = a.dp(12) })
        })
        addView(subtitle, lp(4))
        addView(barHolder, lp(10))
        addView(instruction, lp(18))
        addView(detail, lp(2))
        addView(meter, lp(20))
        addView(list, lp(10))
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(top) }

    private var detailsOpen = false
    private var lines: List<StepLine> = emptyList()
    private var plan: app.roomeq.android.engine.StepPlan? = null
    private var ended = false
    private val countdowns = ArrayList<Pair<TextView, StepLine>>()
    private val main = Handler(Looper.getMainLooper())
    private var ticking = false
    /** One chain, re-posted only by itself every 250 ms while the card shows; [start] and [close] remove it first. */
    private val tick = object : Runnable { override fun run() { if (ticking) { tickRuns++; refreshCountdowns(System.currentTimeMillis()); refreshLevel(); main.postDelayed(this, 250) } } }

    /** Test hooks: how often the countdown tick ran, how many countdowns it updates, how many step rows are built. */
    internal var tickRuns = 0; private set
    internal val countdownRows: Int get() = countdowns.size
    internal val rowCount: Int get() = list.childCount
    internal val detailsShown: Boolean get() = detailsOpen
    internal val instructionText: String get() = instruction.text.toString()
    internal val detailText: String get() = detail.text.toString()
    internal val progressLine: String get() = progressText.text.toString()
    internal val badgeText: String get() = badge.text.toString()
    internal val running: Boolean get() = ticking

    fun start() { main.removeCallbacks(tick); ticking = true; main.post(tick) }

    /** The spot is over: the tick stops and the card is dropped by its owner (with its bar buttons). Safe to call twice. */
    fun close() {
        ticking = false; main.removeCallbacks(tick)
        (root.parent as? ViewGroup)?.removeView(root)
        (stopButton.parent as? ViewGroup)?.removeView(stopButton)
        (detailsButton.parent as? ViewGroup)?.removeView(detailsButton)
    }

    /** The spot failed: the tick stops, a quiet Close appears, and the step log opens so the step that failed is on the screen. */
    fun endedFailed() {
        ticking = false; main.removeCallbacks(tick)
        failedShown = true
        if (close.parent == null) root.addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(6); gravity = Gravity.END })
        meter.visibility = View.GONE
        setDetailsOpen(true)
    }

    /** True while the spot is a moving-mic capture (no sweeps, no nudges): the analysis line then says what is true of that capture. */
    private var movingMic = false

    /** True once [endedFailed] ran: the card stays on the Measure screen after its job is over. */
    var failedShown = false; private set

    fun setDetailsOpen(open: Boolean) {
        detailsOpen = open
        detailsButton.text = if (open) "Hide details" else "Details"
        list.visibility = if (open) View.VISIBLE else View.GONE
        if (open) rebuild(System.currentTimeMillis())
    }

    /** Redraws from [m]; [instr] is the one instruction (the engine's messages decide it; null: the step says what is going on). */
    fun update(m: StepChecklist, instr: String?, nowMs: Long = System.currentTimeMillis()) {
        ended = m.ended
        plan = m.plan
        movingMic = m.plan.mode == MeasureMode.MOVING_MIC
        val (name, side) = badgeName(m.plan.name)
        badge.text = name
        subtitle.text = if (m.plan.kind == MeasureKind.REFINE) "Measured with the curve's fit on" else ""
        subtitle.visibility = if (subtitle.text.isEmpty()) View.GONE else View.VISIBLE
        lines = m.lines()
        sideWord = side
        instruction.text = instructionFor(topLine(), instr)
        refreshBar()
        val left = secondsLeft(nowMs)
        refreshDetail(left)
        refreshProgress(left)
        refreshLevel()
        if (detailsOpen) rebuild(nowMs)
    }

    private var sideWord: String? = null

    /** "Main spot" / "Spot 3" for the badge, and the side of an Individual capture (\"Left\" / \"Right\") from the capture's name. */
    private fun badgeName(raw: String): Pair<String, String?> {
        val side = Side.entries.firstOrNull { raw.endsWith(" \u00B7 ${it.word}") }
        val base = SpotNames.plain(side?.let { raw.removeSuffix(" \u00B7 ${it.word}") } ?: raw)
        return (if (SpotNames.isMain(raw)) "Main spot" else base) to side?.word
    }

    /** The step that is running now (or the one that failed). */
    private fun topLine(): StepLine? = lines.firstOrNull { it.depth == 0 && it.state == StepState.RUNNING } ?: lines.lastOrNull { it.depth == 0 && it.state == StepState.FAILED }

    /**
     * The large line. Only a sweep or a pause asks something of the hands, and then it is the engine's instruction ("Hold the mic still").
     * Every other step (the speaker set-up, the checks, the analysis, the result) is a short status that says the user can wait: its own
     * title can be a whole sentence, and that sentence belongs once, in its row under Details.
     */
    private fun instructionFor(top: StepLine?, instr: String?): String = when {
        top?.state == StepState.FAILED -> "This spot did not finish"
        top?.kind == StepKind.SPEAKER -> "Checking the speaker"
        top?.kind == StepKind.EQ -> "Setting up the speaker"
        top?.kind == StepKind.ANALYSE -> "Analyzing this spot"
        top?.kind == StepKind.COMPRESSION -> "Checking for compression"
        top?.kind == StepKind.RESULT || ended -> "Spot finished"
        !instr.isNullOrEmpty() -> instr
        top != null -> "Measuring"
        else -> "Getting ready"
    }

    /** The sweep number of a capture line (\"Sweep 2 of 3\", \"Sweep 1b: ...\", \"Redo sweep 2 of 3\" give 2, 1, 2), or null. */
    private fun sweepNo(l: StepLine): Int? = SWEEP_NO.find(l.title)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * The segmented bar: Setup, one segment per sweep of the spot (sweeps per spot is a setting, so the count is known; the compression
     * repeats of the first spot belong to sweep 1), then Check. A moving mic: Setup, Move, Check.
     */
    private fun refreshBar() {
        val p = plan ?: return
        val n = p.sweeps.coerceAtLeast(1)
        val labels = if (movingMic) listOf("Setup", "Move", "Check") else listOf("Setup") + (1..n).map { if (n <= 3) "Sweep $it" else "$it" } + listOf("Check")
        if (labels != barKey) {
            barKey = labels
            barHolder.removeAllViews()
            bar = StepProgress(a, labels.size, 0, 0f, labels).also { barHolder.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        }
        val checkAt = labels.size - 1
        val top = lines.firstOrNull { it.depth == 0 && it.state == StepState.RUNNING }
        val (done, fraction) = when {
            ended -> labels.size to 0f
            top == null -> 0 to 0f
            top.kind == StepKind.SPEAKER || top.kind == StepKind.EQ -> 0 to 0.5f
            top.kind == StepKind.ANALYSE || top.kind == StepKind.COMPRESSION || top.kind == StepKind.RESULT -> checkAt to 0.5f
            movingMic -> 1 to subFraction(top)
            top.kind == StepKind.CAPTURE -> (sweepNo(top) ?: 1).coerceIn(1, n) to subFraction(top)
            top.kind == StepKind.NUDGE -> {
                val last = lines.lastOrNull { it.depth == 0 && it.kind == StepKind.CAPTURE && it.state != StepState.PENDING }?.let { sweepNo(it) } ?: 1
                (last + 1).coerceAtMost(checkAt) to 0f
            }
            else -> 0 to 0.5f
        }
        bar?.set(done, fraction)
    }

    /** How far the running capture is: its finished sub-steps over all of them. */
    private fun subFraction(top: StepLine): Float {
        val i = lines.indexOf(top)
        val subs = lines.drop(i + 1).takeWhile { it.depth > 0 }.filter { !it.note }
        if (subs.isEmpty()) return 0.5f
        return (subs.count { it.state == StepState.DONE || it.state == StepState.WARN || it.state == StepState.SKIPPED } + 0.5f) / subs.size
    }

    /** The longest countdown of the running steps (s), once per tick for the status line and the first line; null when none counts down. */
    private fun secondsLeft(nowMs: Long): Int? {
        var best: Int? = null
        for (i in lines.indices) {
            val l = lines[i]
            if (l.state != StepState.RUNNING) continue
            val c = l.countdownSec(nowMs) ?: continue
            if (best == null || c > best) best = c
        }
        return best
    }

    /** \"Left playing · Sweep 2 of 3\" / \"38 s left\": the right end of the card's first line. Never a planned number of spots. */
    private fun refreshProgress(left: Int?) {
        val p = plan ?: return
        val top = lines.firstOrNull { it.depth == 0 && it.state == StepState.RUNNING }
        val what = if (movingMic) {
            when {
                ended -> null
                top?.kind == StepKind.CAPTURE && left != null && left > 0 -> "${Fmt.withUnit(left.toString(), "s")} left"
                else -> "Moving mic \u00B7 ${Fmt.withUnit(p.movingSeconds.toInt().toString(), "s")}"
            }
        } else {
            val cur = (top?.takeIf { it.kind == StepKind.CAPTURE } ?: lines.lastOrNull { it.depth == 0 && it.kind == StepKind.CAPTURE && it.state != StepState.PENDING })?.let { sweepNo(it) }
            "Sweep ${(cur ?: 1).coerceIn(1, p.sweeps.coerceAtLeast(1))} of ${p.sweeps}"
        }
        val t = listOfNotNull(sideWord?.let { "$it speaker playing" }, what).joinToString(" \u00B7 ")
        if (!android.text.TextUtils.equals(progressText.text, t)) progressText.text = t
    }

    /**
     * The status line under the instruction: what the running step does now and the time left (\"Record the sweep · about 8 s left\").
     * Never a copy of the large line, and the sweep's number is not repeated (it is in the card's first line).
     */
    private fun refreshDetail(left: Int?) {
        val top = topLine()
        val name = when {
            top?.kind == StepKind.ANALYSE -> if (movingMic) "Recording done" else "Sweeps done, you can move the mic"
            top != null && top.kind == StepKind.CAPTURE && top.state == StepState.RUNNING -> runningSub(top)?.takeIf { !movingMic || !it.contains("weep", true) } ?: top.shortTitle ?: top.title
            else -> top?.let { it.shortTitle ?: it.title }
        }
        val t = listOfNotNull(
            name?.takeIf { it != instruction.text.toString() },
            left?.takeIf { it > 0 }?.let { "about ${Fmt.withUnit(it.toString(), "s")} left" },
        ).joinToString(" \u00B7 ")
        if (!android.text.TextUtils.equals(detail.text, t)) detail.text = t
    }

    /** The running sub-step's own title (\"Record the sweep\"), when it is short. */
    private fun runningSub(top: StepLine): String? {
        val i = lines.indexOf(top)
        return lines.drop(i + 1).takeWhile { it.depth > 0 }.firstOrNull { it.state == StepState.RUNNING && !it.note }?.title?.takeIf { it.split(' ').size <= 6 }
    }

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
        for (l in lines) list.addView(row(l, nowMs), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** no iterator or pair per tick, and a text is set only when it changes (no relayout four times a second). */
    private fun refreshCountdowns(nowMs: Long) {
        val left = secondsLeft(nowMs)
        refreshDetail(left)
        refreshProgress(left)
        for (i in 0 until countdowns.size) {
            val (tv, l) = countdowns[i]
            val t = countdownText(l, nowMs)
            if (!android.text.TextUtils.equals(tv.text, t)) tv.text = t
        }
    }

    private fun countdownText(l: StepLine, nowMs: Long): String = l.countdownSec(nowMs)?.let { Fmt.withUnit(it.toString(), "s") } ?: ""

    private fun row(l: StepLine, nowMs: Long): View {
        val sub = l.depth > 0
        val icon = StateIcon(a, pal, l.state, if (sub) 20 else 24)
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
        /** The sweep number in a capture line's title (made once, not on every tick). */
        private val SWEEP_NO = Regex("""(?i)sweep (\d+)""")

        /** Where clipping sits on the meter's track (the rest of the track is the headroom above it). */
        const val CLIP_MARK = 0.88f

        fun stateWord(s: StepState) = when (s) {
            StepState.PENDING -> "To do"; StepState.RUNNING -> "Running"; StepState.DONE -> "Done"
            StepState.FAILED -> "Failed"; StepState.WARN -> "Warning"; StepState.SKIPPED -> "Not run"
        }

        /** A linear sample peak (0 to 1) as dBFS; -inf for silence. */
        fun peakDbfs(linear: Double): Double = if (linear > 0.0) 20.0 * log10(linear) else Double.NEGATIVE_INFINITY
    }
}

/** A step's state icon, drawn (no font glyphs): pending ring, running half-filled ring, done tick, failed cross, warning mark, skipped dash. */
class StateIcon(ctx: Context, private val pal: Pal, private val state: StepState, private val sizeDp: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val k = Tokens.of(ctx)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val s = minOf(w, h)
        val sw = s * 0.11f
        val r = RectF(sw, sw, s - sw, s - sw)
        p.strokeWidth = sw; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
        fun ring(color: Int) { p.style = Paint.Style.STROKE; p.color = color; c.drawOval(r, p) }
        fun disc(color: Int) { p.style = Paint.Style.FILL; p.color = color; c.drawOval(r, p) }
        fun mark(color: Int, path: Path) { p.style = Paint.Style.STROKE; p.color = color; c.drawPath(path, p) }
        when (state) {
            StepState.PENDING -> ring(k.faint)
            StepState.RUNNING -> { ring(k.accent); p.style = Paint.Style.FILL; p.color = k.accent; c.drawArc(r, 90f, 180f, true, p) }   // left half filled
            StepState.DONE -> {
                disc(k.accent)
                mark(k.onAccent, Path().apply { moveTo(s * 0.28f, s * 0.52f); lineTo(s * 0.44f, s * 0.67f); lineTo(s * 0.73f, s * 0.35f) })
            }
            StepState.FAILED -> {
                disc(k.danger)
                mark(k.onDanger, Path().apply { moveTo(s * 0.34f, s * 0.34f); lineTo(s * 0.66f, s * 0.66f); moveTo(s * 0.66f, s * 0.34f); lineTo(s * 0.34f, s * 0.66f) })
            }
            StepState.WARN -> {
                disc(k.warn)
                mark(k.surface, Path().apply { moveTo(s * 0.5f, s * 0.28f); lineTo(s * 0.5f, s * 0.58f) })
                p.style = Paint.Style.FILL; p.color = k.surface; c.drawCircle(s * 0.5f, s * 0.72f, sw * 0.8f, p)
            }
            StepState.SKIPPED -> {
                ring(k.faint)
                mark(k.faint, Path().apply { moveTo(s * 0.3f, s * 0.5f); lineTo(s * 0.7f, s * 0.5f) })
            }
        }
    }
}
