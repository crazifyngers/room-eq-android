package app.roomeq.android.ui.kit

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF
import app.roomeq.android.ui.spF
import kotlin.math.max

/**
 * Progress in steps: one 6 dp segment per step (4 dp apart). Done steps are teal, the current one is teal up to [currentFraction],
 * the rest are grey. [labels] (optional) name the steps under the bar, spread from the first to the last.
 */
class StepProgress(ctx: Context, steps: Int, done: Int, currentFraction: Float = 0.5f, labels: List<String> = emptyList()) : LinearLayout(ctx) {
    private val bar = Bar(ctx, steps, done, currentFraction)

    init {
        orientation = VERTICAL
        addView(bar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(6)))
        if (labels.isNotEmpty()) {
            val s = Tokens.of(ctx)
            val row = LinearLayout(ctx).apply { orientation = HORIZONTAL }
            labels.forEachIndexed { i, t ->
                row.addView(Kit.text(ctx, t, Tokens.Type.CAPTION, s.muted).apply {
                    gravity = when (i) { 0 -> Gravity.START; labels.size - 1 -> Gravity.END; else -> Gravity.CENTER_HORIZONTAL }
                }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(6) })
        }
        contentDescription = "Step ${minOf(done + 1, steps)} of $steps"
    }

    /** Moves the progress on (no re-layout). */
    fun set(done: Int, currentFraction: Float) { bar.done = done; bar.fraction = currentFraction; bar.invalidate(); contentDescription = "Step ${minOf(done + 1, bar.steps)} of ${bar.steps}" }

    private class Bar(ctx: Context, val steps: Int, var done: Int, var fraction: Float) : View(ctx) {
        private val s = Tokens.of(ctx)
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        override fun onDraw(c: Canvas) {
            if (steps <= 0) return
            val gap = context.dpF(4); val rad = height / 2f
            val w = (width - gap * (steps - 1)) / steps
            for (i in 0 until steps) {
                val x = i * (w + gap)
                r.set(x, 0f, x + w, height.toFloat())
                p.color = if (i < done) s.accent else s.surface3; c.drawRoundRect(r, rad, rad, p)
                if (i == done && fraction > 0f) {
                    c.save(); c.clipRect(x, 0f, x + w * fraction.coerceIn(0f, 1f), height.toFloat())
                    p.color = s.accent; c.drawRoundRect(r, rad, rad, p); c.restore()
                }
            }
        }
    }
}

/**
 * The live mic level: a 10 dp track, the level in teal, and a 2 dp ink marker where clipping starts. The level turns red at or past the
 * marker. A caption row above ([label], [value]) and below (\"room noise\" ... \"clip\") names both ends
 * (not with [ends] = false, where the room is short).
 */
class LevelMeter(ctx: Context, private val label: String = "Mic level", low: String = "room noise", high: String = "clip", ends: Boolean = true) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    private val valueView: TextView = Kit.text(ctx, "", Tokens.Type.CAPTION, s.muted)
    private val track = Track(ctx)

    init {
        orientation = VERTICAL
        addView(row(Kit.text(ctx, label, Tokens.Type.CAPTION, s.muted), valueView), LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(track, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(16)).apply { topMargin = ctx.dp(3) })
        if (ends) addView(row(Kit.text(ctx, low, Tokens.Type.CAPTION, s.muted), Kit.text(ctx, high, Tokens.Type.CAPTION, s.muted)), LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(1) })
    }

    /** [level] and [clipAt] are fractions of the track (0 to 1); [value] is the reading in words (\"peak −38.1 dBFS\"). */
    fun set(level: Float, clipAt: Float, value: String) {
        track.level = level.coerceIn(0f, 1f); track.clip = clipAt.coerceIn(0f, 1f); track.invalidate()
        valueView.text = value; contentDescription = "$label, $value"
    }

    private fun row(a: TextView, b: TextView) = LinearLayout(context).apply {
        orientation = HORIZONTAL
        addView(a, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); b.gravity = Gravity.END; addView(b)
    }

    private class Track(ctx: Context) : View(ctx) {
        private val s = Tokens.of(ctx)
        var level = 0f; var clip = 0.9f
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        override fun onDraw(c: Canvas) {
            val d = context.dpF(1); val top = 3 * d; val h = 10 * d; val rad = h / 2
            r.set(0f, top, width.toFloat(), top + h); p.color = s.surface3; c.drawRoundRect(r, rad, rad, p)
            if (level > 0f) { r.set(0f, top, max(h, width * level), top + h); p.color = if (level >= clip) s.danger else s.accent; c.drawRoundRect(r, rad, rad, p) }
            val x = width * clip
            p.color = s.ink; c.drawRect(x - d, 0f, x + d, top + h + 3 * d, p)
        }
    }
}

/**
 * Error by filter count: one bar per count (bar height = the error), the selected count in teal, the alternative named choice in the
 * target grey, the rest light grey; the counts under the bars. Tapping a bar calls [onPick] with its count (to pick that exact fit).
 * Without touch (TalkBack, switch access) each count is an accessibility action of the chart, named "Pick 8 filters, 1.9 dB".
 * [counts] and [errorsDb] are parallel; [legend] adds the key under it.
 */
class MiniBars(
    ctx: Context,
    private val counts: List<Int>,
    private val errorsDb: List<Double>,
    selected: Int?,
    alternative: Int?,
    legend: Boolean = true,
    selectedName: String = "Most accurate",
    alternativeName: String = "Fewest filters",
    private val onPick: (Int) -> Unit = {},
) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    private val bars = Bars(ctx)
    var selected: Int? = selected; private set
    var alternative: Int? = alternative; private set

    init {
        orientation = VERTICAL
        addView(bars, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(70 + 20)))
        if (legend) {
            val key = FlowLayout(ctx, gapPx = ctx.dp(12), lineGapPx = ctx.dp(2))
            fun item(color: Int, text: String) = LinearLayout(ctx).apply {
                orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(View(ctx).apply { background = Kit.shape(color, ctx.dpF(2)) }, LayoutParams(ctx.dp(10), ctx.dp(8)).apply { marginEnd = ctx.dp(5) })
                addView(Kit.text(ctx, text, Tokens.Type.CAPTION, s.muted))
            }
            key.addView(item(s.accent, selectedName)); key.addView(item(s.seriesTarget, alternativeName))
            key.addView(Kit.text(ctx, "bar height = RMS error, ${counts.minOrNull() ?: 0}–${counts.maxOrNull() ?: 0} filters", Tokens.Type.CAPTION, s.muted))
            addView(key, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(6) })
        }
        describe()
    }

    /** Marks [n] as the selected count (no callback). */
    fun select(n: Int?) { selected = n; bars.invalidate(); describe() }

    private fun describe() {
        bars.contentDescription = counts.indices.joinToString("; ", prefix = "RMS error by filter count: ") { i -> "${counts[i]} filters ${Fmt.dbU(errorsDb[i])}" + if (counts[i] == selected) " (selected)" else "" }
    }

    /** Picks [count] as a tap on its bar does: marks it and calls onPick. */
    private fun pick(count: Int) { select(count); onPick(count) }

    private inner class Bars(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = ctx.spF(Tokens.Type.CAPTION); color = s.faint; textAlign = Paint.Align.CENTER; fontFeatureSettings = Tokens.Type.TABULAR }
        private val r = RectF()
        private var downX = 0f
        /** Worked out once, not per frame: the tallest error (the full bar height) and the count labels. */
        private val maxErr = errorsDb.filter { it.isFinite() }.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        private val labels = counts.map { it.toString() }
        /** One accessibility action per count, with ids outside the framework's and the app's resource ranges. */
        private val actions = counts.indices.map { i -> AccessibilityNodeInfo.AccessibilityAction(ACTION_BASE + i, "Pick ${counts[i]} filters, ${Fmt.dbU(errorsDb[i])}") }

        init { isClickable = true; isFocusable = true; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

        private fun slot(): Float = if (counts.isEmpty()) 0f else width.toFloat() / counts.size

        override fun onDraw(c: Canvas) {
            if (counts.isEmpty()) return
            val d = context.dpF(1); val barH = 70 * d; val gap = 3 * d; val w = slot()
            for (i in counts.indices) {
                val e = errorsDb[i]; val x = i * w
                val h = if (e.isFinite()) (barH * (e / maxErr)).toFloat().coerceAtLeast(2 * d) else 0f
                r.set(x + gap / 2, barH - h, x + w - gap / 2, barH)
                p.color = when (counts[i]) { selected -> s.accent; alternative -> s.seriesTarget; else -> s.surface3 }
                c.drawRoundRect(r, 3 * d, 3 * d, p)
                c.drawRect(r.left, barH - minOf(h, 3 * d), r.right, barH, p)   // square bottom corners
                c.drawText(labels[i], x + w / 2, barH + 15 * d, tp)
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; return true }
                MotionEvent.ACTION_UP -> {
                    val w = slot(); if (w <= 0f) return true
                    val i = (e.x / w).toInt().coerceIn(0, counts.size - 1)
                    if (kotlin.math.abs(e.x - downX) < context.dpF(16)) { performClick(); pick(counts[i]) }
                    return true
                }
            }
            return true
        }

        override fun performClick(): Boolean { super.performClick(); return true }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            for (a in actions) info.addAction(a)
        }

        override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean {
            val i = action - ACTION_BASE
            if (i in counts.indices) { pick(counts[i]); return true }
            return super.performAccessibilityAction(action, arguments)
        }
    }

    companion object {
        /** The first id of the pick actions (above the framework's 0x01xxxxxx and below the app's 0x7fxxxxxx resource ids). */
        private const val ACTION_BASE = 1 shl 28
    }
}
