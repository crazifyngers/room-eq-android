package app.roomeq.android.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepKind
import app.roomeq.android.engine.StepLine
import app.roomeq.android.engine.StepState

/**
 * The spot that is being measured, as one card in the Measure screen (it replaced the full-screen step sheet). It shows the one instruction
 * the hands need (large), the current step with the time left, and Stop. The step log of the spot is under a closed "Details" row.
 * The card has no Close while the spot runs: the activity drops it when the spot ends and the spot appears as a row of the list.
 * Only a spot that failed keeps its card ([endedFailed]) so the step that failed can be read; that card gets a quiet Close.
 * The lines come from [StepChecklist] only (the engine's own progress messages); this class draws them.
 */
class SpotCard(private val a: Activity, private val pal: Pal, private val onClose: () -> Unit = {}, private val onStop: () -> Unit) {
    private val title = TextView(a).apply { textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text2) }
    private val subtitle = TextView(a).apply { textSize = 12f; setTextColor(pal.text2); visibility = View.GONE }
    private val instruction = TextView(a).apply { textSize = 26f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.accent); tag = "spot-card-instruction" }
    private val detail = TextView(a).apply { textSize = 14f; setTextColor(pal.text); tag = "spot-card-detail" }
    private val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private val detailsTitle = TextView(a).apply { textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) }
    private val detailsChevron = TextView(a).apply { textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.accent); gravity = Gravity.CENTER; minWidth = a.dp(56); text = "Show" }
    private val detailsHead = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(48); tag = "spot-card-details"
        addView(detailsTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); addView(detailsChevron)
        isClickable = true; setOnClickListener { setDetailsOpen(!detailsOpen) }
    }
    private val stop = Button(a).apply { text = "Stop measuring"; tag = "stop"; Buttons.style(this, pal, false); setOnClickListener { onStop() } }

    /** The whole card; the Measure screen adds it to its column and the screenshot test draws it. */
    val root = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; tag = "spot-card"
        background = rounded(pal.card, a.dpF(12), pal.accent, a.dp(2))
        setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12))
        addView(title); addView(subtitle)
        addView(instruction, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(8) })
        addView(detail, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(2) })
        addView(View(a).apply { setBackgroundColor(pal.stroke) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(1)).apply { topMargin = a.dp(10) })
        addView(detailsHead)
        addView(list)
        addView(stop, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(6) })
    }

    private var detailsOpen = false
    private var lines: List<StepLine> = emptyList()
    private var ended = false
    private val countdowns = ArrayList<Pair<TextView, StepLine>>()
    private val main = Handler(Looper.getMainLooper())
    private var ticking = false
    /** One chain, re-posted only by itself every 250 ms while the card shows; [start] and [close] remove it first. */
    private val tick = object : Runnable { override fun run() { if (ticking) { tickRuns++; refreshCountdowns(System.currentTimeMillis()); main.postDelayed(this, 250) } } }

    /** Test hooks: how often the countdown tick ran, how many countdowns it updates, how many step rows are built. */
    internal var tickRuns = 0; private set
    internal val countdownRows: Int get() = countdowns.size
    internal val rowCount: Int get() = list.childCount
    internal val detailsShown: Boolean get() = detailsOpen
    internal val instructionText: String get() = instruction.text.toString()
    internal val detailText: String get() = detail.text.toString()
    internal val running: Boolean get() = ticking

    fun start() { main.removeCallbacks(tick); ticking = true; main.post(tick) }

    /** The spot is over: the tick stops and the card is dropped by its owner. Safe to call twice. */
    fun close() { ticking = false; main.removeCallbacks(tick); (root.parent as? ViewGroup)?.removeView(root) }

    /** The spot failed: the tick stops, Stop becomes a quiet Close, and the step log opens so the step that failed is on the screen. */
    fun endedFailed() {
        ticking = false; main.removeCallbacks(tick)
        failedShown = true
        stop.text = "Close"; stop.tag = "close"; stop.setOnClickListener { onClose() }
        setDetailsOpen(true)
    }

    /** True while the spot is a moving-mic capture (no sweeps, no nudges): the analysis line then says what is true of that capture. */
    private var movingMic = false

    /** True once [endedFailed] ran: the card stays on the Measure screen after its job is over. */
    var failedShown = false; private set

    fun setDetailsOpen(open: Boolean) {
        detailsOpen = open
        detailsChevron.text = if (open) "Hide" else "Show"
        list.visibility = if (open) View.VISIBLE else View.GONE
        if (open) rebuild(System.currentTimeMillis())
    }

    /** Redraws from [m]; [instr] is the one instruction (the engine's messages decide it; null: the step says what is going on). */
    fun update(m: StepChecklist, instr: String?, nowMs: Long = System.currentTimeMillis()) {
        ended = m.ended
        movingMic = m.plan.mode == MeasureMode.MOVING_MIC
        title.text = m.plan.title
        subtitle.text = if (m.plan.kind == MeasureKind.REFINE) "Measured with the curve's fit on" else ""
        subtitle.visibility = if (subtitle.text.isEmpty()) View.GONE else View.VISIBLE
        lines = m.lines()
        instruction.text = instructionFor(topLine(), instr)
        detailsTitle.text = "Details (${lines.count { it.depth == 0 }} steps)"
        refreshDetail(nowMs)
        if (detailsOpen) rebuild(nowMs)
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

    /** "Sweep 2 of 3 · about 8 s left": the running step's short name, then the longest countdown among the running lines. Never a copy of the large line. */
    private fun refreshDetail(nowMs: Long) {
        val top = topLine()
        val left = lines.filter { it.state == StepState.RUNNING }.mapNotNull { it.countdownSec(nowMs) }.maxOrNull()
        val name = if (top?.kind == StepKind.ANALYSE) { if (movingMic) "Recording done" else "Sweeps done, you can move the mic" } else top?.let { it.shortTitle ?: it.title }
        val t = listOfNotNull(
            name,
            left?.takeIf { it > 0 }?.let { "about ${Fmt.withUnit(it.toString(), "s")} left" },
        ).joinToString(" \u00B7 ")
        if (!android.text.TextUtils.equals(detail.text, t)) detail.text = t
    }

    private fun rebuild(nowMs: Long) {
        list.removeAllViews(); countdowns.clear()
        for (l in lines) list.addView(row(l, nowMs), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** no iterator or pair per tick, and a text is set only when it changes (no relayout four times a second). */
    private fun refreshCountdowns(nowMs: Long) {
        refreshDetail(nowMs)
        for (i in 0 until countdowns.size) {
            val (tv, l) = countdowns[i]
            val t = countdownText(l, nowMs)
            if (!android.text.TextUtils.equals(tv.text, t)) tv.text = t
        }
    }

    private fun countdownText(l: StepLine, nowMs: Long): String = l.countdownSec(nowMs)?.let { Fmt.withUnit(it.toString(), "s") } ?: ""

    private fun row(l: StepLine, nowMs: Long): View {
        val sub = l.depth > 0
        val icon = StateIcon(a, pal, l.state, if (sub) 20 else 26)
        val color = when (l.state) {
            StepState.FAILED -> pal.errFg
            StepState.WARN -> pal.warnFg
            StepState.PENDING, StepState.SKIPPED -> pal.text2
            else -> pal.text
        }
        val texts = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(a).apply {
                text = l.title; textSize = if (sub) 14f else 16f; setTextColor(color)
                if (l.state == StepState.RUNNING || l.depth == 0 && l.state == StepState.FAILED) setTypeface(typeface, Typeface.BOLD)
                if (l.note) setTextIsSelectable(true)
            })
            if (!l.detail.isNullOrEmpty()) addView(TextView(a).apply {
                text = l.detail; textSize = 14f
                setTextColor(if (l.state == StepState.FAILED) pal.errFg else pal.text2)
                setTextIsSelectable(true)
            })
        }
        val cd = TextView(a).apply {
            text = countdownText(l, nowMs); textSize = 16f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.accent)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL; minWidth = a.dp(48)
        }
        if (l.endsAtMs != null && l.state == StepState.RUNNING) countdowns += cd to l
        return LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP
            minimumHeight = a.dp(if (sub) 36 else 44)
            setPadding(a.dp(if (sub) 36 else 0), a.dp(if (sub) 3 else 7), 0, a.dp(if (sub) 3 else 7))
            addView(icon, LinearLayout.LayoutParams(a.dp(if (sub) 20 else 26), a.dp(if (sub) 20 else 26)).apply { topMargin = a.dp(if (sub) 1 else 0); rightMargin = a.dp(12) })
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(cd, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            contentDescription = "${stateWord(l.state)}: ${l.title}${l.detail?.let { ", $it" } ?: ""}"
        }
    }

    companion object {
        fun stateWord(s: StepState) = when (s) {
            StepState.PENDING -> "To do"; StepState.RUNNING -> "Running"; StepState.DONE -> "Done"
            StepState.FAILED -> "Failed"; StepState.WARN -> "Warning"; StepState.SKIPPED -> "Not run"
        }
    }
}

/** A step's state icon, drawn (no font glyphs): pending ring, running half-filled ring, done tick, failed cross, warning mark, skipped dash. */
class StateIcon(ctx: Context, private val pal: Pal, private val state: StepState, private val sizeDp: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val s = minOf(w, h)
        val sw = s * 0.11f
        val r = RectF(sw, sw, s - sw, s - sw)
        p.strokeWidth = sw; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
        fun ring(color: Int) { p.style = Paint.Style.STROKE; p.color = color; c.drawOval(r, p) }
        fun disc(color: Int) { p.style = Paint.Style.FILL; p.color = color; c.drawOval(r, p) }
        fun mark(color: Int, path: Path) { p.style = Paint.Style.STROKE; p.color = color; c.drawPath(path, p) }
        when (state) {
            StepState.PENDING -> ring(pal.text2)
            StepState.RUNNING -> { ring(pal.accent); p.style = Paint.Style.FILL; p.color = pal.accent; c.drawArc(r, 90f, 180f, true, p) }   // left half filled
            StepState.DONE -> {
                disc(pal.okFg)
                mark(pal.card, Path().apply { moveTo(s * 0.28f, s * 0.52f); lineTo(s * 0.44f, s * 0.67f); lineTo(s * 0.73f, s * 0.35f) })
            }
            StepState.FAILED -> {
                disc(pal.errFg)
                mark(pal.card, Path().apply { moveTo(s * 0.34f, s * 0.34f); lineTo(s * 0.66f, s * 0.66f); moveTo(s * 0.66f, s * 0.34f); lineTo(s * 0.34f, s * 0.66f) })
            }
            StepState.WARN -> {
                disc(pal.warnFg)
                mark(pal.card, Path().apply { moveTo(s * 0.5f, s * 0.28f); lineTo(s * 0.5f, s * 0.58f) })
                p.style = Paint.Style.FILL; p.color = pal.card; c.drawCircle(s * 0.5f, s * 0.72f, sw * 0.8f, p)
            }
            StepState.SKIPPED -> {
                ring(pal.text2)
                mark(pal.text2, Path().apply { moveTo(s * 0.3f, s * 0.5f); lineTo(s * 0.7f, s * 0.5f) })
            }
        }
    }
}
