package app.roomeq.android.ui.kit

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF

/**
 * Named values in a card, one per line, the name on the left (muted) and the value on the right (ink), with a dashed line between two
 * lines: the speaker's chain as numbered steps (\"1 · High-pass 24 dB/oct at 30 Hz\" … \"unchanged\") and short fact lists (a level-match
 * result, a blind-test score). [line] adds one; a value may be null for a step that only has a name. [accent] draws the value in teal
 * medium (the one thing that changes).
 */
class ChainList(ctx: Context) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = s.border; strokeWidth = ctx.dpF(1)
        pathEffect = DashPathEffect(floatArrayOf(ctx.dpF(3), ctx.dpF(3)), 0f)
    }
    /** How many lines [line] has added. */
    var count = 0; private set

    init {
        orientation = VERTICAL; setWillNotDraw(false)
        background = Kit.shape(s.surface, ctx.dpF(Tokens.Radius.CARD), s.border, ctx.dp(1))
        setPadding(ctx.dp(12), ctx.dp(4), ctx.dp(12), ctx.dp(4))   // after the background (a shape has no insets, but keep the kit's order)
    }

    /** Adds \"[name] … [value]\"; [tag] marks the line for tests. Returns the line. */
    fun line(name: CharSequence, value: CharSequence?, accent: Boolean = false, tag: String? = null): LinearLayout {
        val c = context
        val row = LinearLayout(c).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = c.dp(36)
            setPadding(0, c.dp(6), 0, c.dp(6)); this.tag = tag
            // the name keeps its own width, so a word is never broken inside it; the value takes the rest and wraps at its spaces. The name
            // is capped at 60 % of the screen width, so a long name cannot squeeze the value to nothing.
            val nameView = Kit.text(c, name, Tokens.Type.BODY, s.muted).apply { maxWidth = (c.resources.displayMetrics.widthPixels * 0.6f).toInt() }
            addView(nameView, LayoutParams(if (value.isNullOrEmpty()) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, if (value.isNullOrEmpty()) 1f else 0f))
            if (!value.isNullOrEmpty()) addView(Kit.text(c, value, Tokens.Type.BODY, if (accent) s.accent else s.ink, medium = accent).apply { gravity = Gravity.END },
                LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = c.dp(12) })
            // TalkBack reads a line as one stop: \"name, value\"
            isFocusable = true; contentDescription = if (value.isNullOrEmpty()) name else "$name, $value"
        }
        addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        count++
        return row
    }

    /** The dashed line under every line but the last. */
    override fun dispatchDraw(c: Canvas) {
        super.dispatchDraw(c)
        for (i in 0 until childCount - 1) {
            val v = getChildAt(i)
            val y = v.bottom - dash.strokeWidth / 2
            c.drawLine(v.left.toFloat(), y, v.right.toFloat(), y, dash)
        }
    }
}
