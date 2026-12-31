package app.roomeq.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.engine.PlainState
import app.roomeq.android.engine.PlainStep
import app.roomeq.android.engine.SpotSteps
import app.roomeq.android.engine.SweepPhase
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.Tokens
import kotlin.math.cos
import kotlin.math.sin

/** One line of the sweep popup: the state's mark, the step in plain words, and under it the three phases of a sweep that runs or a short note. */
internal class SpotStepRow(ctx: Context) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    private val dot = StepDot(ctx)
    private val title = Kit.text(ctx, "", Tokens.Type.LEAD, s.ink)
    private val phases = Kit.text(ctx, "", Tokens.Type.VALUE, s.muted)
    private val note = Kit.text(ctx, "", Tokens.Type.VALUE, s.muted)
    private var phaseShown: SweepPhase? = null
    var step: PlainStep? = null; private set

    init {
        orientation = HORIZONTAL; gravity = Gravity.TOP
        addView(dot)
        addView(LinearLayout(ctx).apply {
            orientation = VERTICAL
            for (v in listOf(title, phases, note)) addView(v, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // one stop for TalkBack: the row says all of it
        for (v in listOf(dot, title, phases, note)) v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        if (android.os.Build.VERSION.SDK_INT >= 28) isScreenReaderFocusable = true
    }

    /** Shows [p]; [compact] on a low screen. Views are changed only where something is new. */
    fun bind(p: PlainStep, compact: Boolean) {
        step = p
        val size = context.dp(if (compact) 20 else 24)
        val pad = context.dp(if (compact) 4 else 7)
        setPadding(0, pad, 0, pad)
        val at = dot.layoutParams as LayoutParams
        if (at.width != size) dot.layoutParams = at.apply { width = size; height = size; marginEnd = context.dp(12) }   // only then: it asks for a layout
        dot.set(p.state)
        title.textSize = if (compact) Tokens.Type.ROW_LABEL else Tokens.Type.LEAD
        for (v in listOf(phases, note)) v.textSize = if (compact) Tokens.Type.CAPTION else Tokens.Type.VALUE
        title.typeface = if (p.state == PlainState.RUNNING || p.state == PlainState.FAILED) Tokens.Type.medium else Tokens.Type.regular
        title.setTextColor(if (p.state == PlainState.WAITING || p.state == PlainState.NOT_RUN) s.muted else s.ink)
        note.setTextColor(if (p.state == PlainState.FAILED) s.danger else s.muted)
        put(title, p.title); put(note, p.note.orEmpty())
        if (p.phase != phaseShown || phases.text.isEmpty()) { phaseShown = p.phase; phases.text = p.phase?.let { phaseText(it) } ?: "" }
        phases.visibility = if (p.phase == null) View.GONE else View.VISIBLE
        val said = listOfNotNull(p.title, stateWord(p.state), p.phase?.let { SpotSteps.PHASE[it] }, p.note).joinToString(", ")
        if (contentDescription != said) contentDescription = said
    }

    private fun put(v: TextView, t: String) {
        if (v.text.toString() != t) v.text = t
        v.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
    }

    /** "Room noise \u2713 \u00B7 Playing \u00B7 Saving" with the one that runs in bold. */
    private fun phaseText(now: SweepPhase): CharSequence {
        val b = SpannableStringBuilder()
        for ((ph, name) in SpotSteps.PHASE) {
            if (b.isNotEmpty()) b.append(" \u00B7 ")
            val from = b.length
            b.append(name)
            if (ph == now) b.setSpan(StyleSpan(Typeface.BOLD), from, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (ph < now) b.append("\u00A0\u2713")
        }
        return b
    }

    companion object {
        fun stateWord(st: PlainState) = when (st) {
            PlainState.WAITING -> "waiting"; PlainState.RUNNING -> "running now"; PlainState.DONE -> "done"; PlainState.REPEATED -> "repeated"
            PlainState.NOT_USED -> "not used"; PlainState.FAILED -> "failed"; PlainState.NOT_RUN -> "not run"
        }
    }
}

/** A step's mark: an empty ring (waiting), a thick ring (running), a tick (done), a turning arrow (repeated), "!" (not used), a cross (failed), a dash (not run). */
internal class StepDot(ctx: Context) : View(ctx) {
    private val k = Tokens.of(ctx)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val r = RectF()
    private var state = PlainState.WAITING

    fun set(st: PlainState) { if (st != state) { state = st; invalidate() } }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat(); val m = s / 2
        fun disc(color: Int, radius: Float = m) { p.style = Paint.Style.FILL; p.color = color; c.drawCircle(m, m, radius, p) }
        fun line(color: Int, w: Float, path: Path) { p.style = Paint.Style.STROKE; p.strokeWidth = s * w; p.color = color; c.drawPath(path, p) }
        fun ring() { p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.08f; p.color = k.border; c.drawCircle(m, m, m - s * 0.05f, p) }
        when (state) {
            PlainState.WAITING -> ring()
            PlainState.RUNNING -> { disc(k.accent); disc(k.surface, s * 0.22f) }
            PlainState.DONE -> { disc(k.ok); line(k.surface, 0.1f, Path().apply { moveTo(s * 0.29f, s * 0.52f); lineTo(s * 0.44f, s * 0.67f); lineTo(s * 0.72f, s * 0.36f) }) }
            PlainState.REPEATED -> {
                disc(k.warn)
                // three quarters of a circle, clockwise, with an arrow head at its end
                val q = s * 0.23f; val end = Math.toRadians(320.0)
                val x = m + q * cos(end).toFloat(); val y = m + q * sin(end).toFloat(); val h = s * 0.17f
                r.set(m - q, m - q, m + q, m + q)
                line(k.surface, 0.09f, Path().apply { addArc(r, 30f, 290f); moveTo(x, y - h); lineTo(x, y); lineTo(x - h, y) })
            }
            PlainState.NOT_USED -> {
                disc(k.warn)
                line(k.surface, 0.1f, Path().apply { moveTo(m, s * 0.27f); lineTo(m, s * 0.56f) })
                p.style = Paint.Style.FILL; c.drawCircle(m, s * 0.73f, s * 0.06f, p)
            }
            PlainState.FAILED -> { disc(k.danger); line(k.onDanger, 0.1f, Path().apply { moveTo(s * 0.34f, s * 0.34f); lineTo(s * 0.66f, s * 0.66f); moveTo(s * 0.66f, s * 0.34f); lineTo(s * 0.34f, s * 0.66f) }) }
            PlainState.NOT_RUN -> { ring(); line(k.faint, 0.08f, Path().apply { moveTo(s * 0.32f, m); lineTo(s * 0.68f, m) }) }
        }
    }
}
