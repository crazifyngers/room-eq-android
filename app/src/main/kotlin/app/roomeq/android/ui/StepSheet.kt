package app.roomeq.android.ui

import android.app.Activity
import android.app.Dialog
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
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepLine
import app.roomeq.android.engine.StepState

/**
 * v0.2.7: the full-height sheet that opens when a spot starts. The big current instruction stays at the top; below it every step of
 * the spot in order, each with a state icon (pending, running with a live countdown, done, failed with its reason, warning, skipped).
 * Done sweeps fold to one line. The lines come from [StepChecklist] only (the engine's own progress messages); this class draws them.
 * Buttons: Stop while the spot runs, Close when it is over.
 */
class StepSheet(private val a: Activity, private val pal: Pal, private val onStop: () -> Unit) {
    private val title = TextView(a).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) }
    private val instruction = TextView(a).apply { textSize = 20f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.accent); visibility = View.GONE }
    private val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(a.dp(16), a.dp(8), a.dp(16), a.dp(16)) }
    private val scroll = ScrollView(a).apply { addView(list); isFillViewport = true }
    private val stop = Button(a).apply { text = "Stop measuring"; Buttons.style(this, pal, false); setOnClickListener { onStop() } }
    private val close = Button(a).apply { text = "Close"; Buttons.style(this, pal, true); setOnClickListener { dismiss() }; visibility = View.GONE }

    /** The scrolling list of steps (the screenshot test scrolls it). */
    internal val scroller: ScrollView get() = scroll

    /** The whole sheet; the screenshot test draws this directly. */
    val root = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; setBackgroundColor(pal.bg)
        val head = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(10)); setBackgroundColor(pal.card)
            addView(title); addView(instruction, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(6) })
        }
        addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(View(a).apply { setBackgroundColor(pal.stroke) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(1)))
        addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val bar = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding(a.dp(16), a.dp(8), a.dp(16), a.dp(12)); setBackgroundColor(pal.card)
            addView(stop, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        addView(View(a).apply { setBackgroundColor(pal.stroke) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(1)))
        addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        Insets.pad(this)
    }

    private var dialog: Dialog? = null
    private var model: StepChecklist? = null
    private var lines: List<StepLine> = emptyList()
    private val countdowns = ArrayList<Pair<TextView, StepLine>>()
    private val main = Handler(Looper.getMainLooper())
    private var ticking = false
    /** One chain, re-posted only by itself every 250 ms while the sheet shows; [show] and [dismiss] remove it first. */
    private val tick = object : Runnable { override fun run() { if (ticking) { tickRuns++; refreshCountdowns(System.currentTimeMillis()); main.postDelayed(this, 250) } } }
    /** one pending scroll at most, however many updates come in before it runs. */
    private val scrollLater = Runnable { scrollToActive() }

    /** Test hooks: how often the countdown tick ran, and how many countdowns it updates. */
    internal var tickRuns = 0; private set
    internal val countdownRows: Int get() = countdowns.size
    internal val rowCount: Int get() = list.childCount

    val isShowing: Boolean get() = dialog?.isShowing == true

    fun show() {
        if (a.isFinishing || a.isDestroyed) return
        if (dialog?.isShowing == true) return   // shown once; a second call would start a second tick chain
        val d = Dialog(a, android.R.style.Theme_DeviceDefault_NoActionBar)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        d.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        d.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.bg))
        d.setCancelable(false)   // a running spot is stopped with Stop; Close appears when it is over
        d.setOnDismissListener { ticking = false; main.removeCallbacks(tick); scroll.removeCallbacks(scrollLater) }
        dialog = d
        d.show()
        main.removeCallbacks(tick); ticking = true; main.post(tick)
    }

    fun dismiss() { ticking = false; main.removeCallbacks(tick); scroll.removeCallbacks(scrollLater); dialog?.dismiss(); dialog = null }

    /** Redraws from [m]; [instr] is the big current instruction (null hides it). */
    fun update(m: StepChecklist, instr: String?, nowMs: Long = System.currentTimeMillis()) {
        model = m
        title.text = m.plan.title
        instruction.text = instr ?: ""; instruction.visibility = if (instr.isNullOrEmpty() || m.ended) View.GONE else View.VISIBLE
        stop.visibility = if (m.ended) View.GONE else View.VISIBLE
        close.visibility = if (m.ended) View.VISIBLE else View.GONE
        dialog?.setCancelable(m.ended)
        lines = m.lines()
        rebuild(nowMs)
    }

    private var active: View? = null

    /** Scrolls so the step that is running (or the one that failed) is near the top, below the instruction. */
    fun scrollToActive(smooth: Boolean = true) {
        val r = active ?: return
        val y = if (model?.ended == true && r === list.getChildAt(list.childCount - 1)) (list.height - scroll.height + a.dp(0)).coerceAtLeast(0) else (r.top - a.dp(120)).coerceAtLeast(0)
        if (smooth) scroll.smoothScrollTo(0, y) else scroll.scrollTo(0, y)
    }

    private fun rebuild(nowMs: Long) {
        list.removeAllViews(); countdowns.clear()
        var running: View? = null
        for (l in lines) {
            val row = row(l, nowMs)
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            if (l.state == StepState.RUNNING && l.depth == 0 || l.state == StepState.FAILED && l.depth == 0) running = row
        }
        // a finished spot shows its end (the result and its warnings); a failed or running one shows the step that matters
        if (running == null && model?.ended == true && list.childCount > 0) running = list.getChildAt(list.childCount - 1)
        active = running
        if (running != null) { scroll.removeCallbacks(scrollLater); scroll.post(scrollLater) }
    }

    /** no iterator or pair per tick, and a text is set only when it changes (no relayout four times a second). */
    private fun refreshCountdowns(nowMs: Long) {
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
