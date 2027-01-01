package app.roomeq.android.ui.kit

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF

/** A small tag beside a title ("Applied", "counts ×2"): neutral grey, teal or amber. 22 dp tall, 12 sp. */
class Badge(ctx: Context, text: String, kind: Kind = Kind.NEUTRAL) : TextView(ctx) {
    enum class Kind { NEUTRAL, ACCENT, WARN }

    init {
        val s = Tokens.of(ctx)
        val (bg, fg) = when (kind) { Kind.NEUTRAL -> s.surface2 to s.muted; Kind.ACCENT -> s.accentContainer to s.onAccentContainer; Kind.WARN -> s.warnContainer to s.warn }
        this.text = text; textSize = Tokens.Type.CAPTION; setTextColor(fg); typeface = Tokens.Type.medium; fontFeatureSettings = Tokens.Type.TABULAR
        background = Kit.shape(bg, ctx.dpF(6)); gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(8), 0, ctx.dp(8), 0); minHeight = ctx.dp(22); minimumHeight = ctx.dp(22); includeFontPadding = false
    }
}

/** A plain card (18 dp corners, outline) with 14/16 dp padding, for a short note or a lead line. */
class KitCard(ctx: Context, padded: Boolean = true) : LinearLayout(ctx) {
    init {
        val s = Tokens.of(ctx)
        orientation = VERTICAL
        background = Kit.shape(s.surface, ctx.dpF(Tokens.Radius.CARD), s.border, ctx.dp(1))
        if (padded) setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
    }

    /** A caption, a 16 sp lead line and a muted note, as the mockup's "First spot" card. Any of them may be null. */
    fun lines(caption: String?, lead: CharSequence?, note: CharSequence?): KitCard {
        val s = Tokens.of(context)
        caption?.let { addView(Kit.text(context, it, Tokens.Type.CAPTION, s.muted)) }
        lead?.let { addView(Kit.text(context, it, Tokens.Type.LEAD, s.ink, medium = true), lp(2)) }
        note?.let { addView(Kit.text(context, it, Tokens.Type.VALUE, s.muted), lp(6)) }
        return this
    }

    private fun lp(top: Int) = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (childCount > 0) topMargin = context.dp(top) }
}

/**
 * "On the speaker now": what is on the speaker, once per screen, in the accent container. [line] is the curve and fit, [sub] when and
 * from where. [undoLabel] says what Undo restores ("Undo: restore 8 filters"); null hides Undo. [compact] puts Undo at the end of the
 * [sub] line instead of under it (the EQ tab).
 */
class StateCard(ctx: Context, line: CharSequence, sub: CharSequence?, undoLabel: String?, compact: Boolean = false, heading: String = "On the speaker now", onUndo: () -> Unit = {}) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    val undo: View?

    init {
        orientation = VERTICAL
        background = Kit.shape(s.accentContainer, ctx.dpF(Tokens.Radius.CARD))
        if (compact) setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(8)) else setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
        addView(Kit.text(ctx, heading.uppercase(), Tokens.Type.CAPTION, Kit.alpha(s.onAccentContainer, 0.8f), medium = true).apply { letterSpacing = 0.04f })
        addView(Kit.text(ctx, line, Tokens.Type.LEAD, s.onAccentContainer, medium = true), top(2))
        undo = if (undoLabel == null) null else KitButton(ctx, undoLabel, KitButton.Kind.OUTLINE, small = true, icon = Icon.UNDO, onColor = s.onAccentContainer).apply {
            tag = "state-undo"; setOnClickListener { onUndo() }
        }
        if (compact) {
            val row = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(Kit.text(ctx, sub ?: "", Tokens.Type.VALUE, Kit.alpha(s.onAccentContainer, 0.85f)), LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            undo?.let { (it as KitButton).setTextKind(KitButton.Kind.TEXT, s.onAccentContainer); row.addView(it) }
            addView(row, top(0))
        } else {
            if (sub != null) addView(Kit.text(ctx, sub, Tokens.Type.VALUE, Kit.alpha(s.onAccentContainer, 0.85f)), top(2))
            undo?.let { addView(it, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) }) }
        }
    }

    private fun top(dp: Int) = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(dp) }
}

/** Amber "look at this" card: a warning icon and [title] in amber, then [body] in ink (it may carry a bold lead span). */
class AttentionCard(ctx: Context, title: String, body: CharSequence) : LinearLayout(ctx) {
    init {
        val s = Tokens.of(ctx)
        orientation = VERTICAL
        background = Kit.shape(s.warnContainer, ctx.dpF(Tokens.Radius.CARD))
        setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
        val head = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Kit.icon(ctx, Icon.WARN, s.warn, Tokens.Size.ICON_SMALL))
        head.addView(Kit.text(ctx, title, Tokens.Type.VALUE, s.warn, medium = true).apply { setTypeface(typeface, Typeface.BOLD) }, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(8) })
        addView(head)
        addView(Kit.text(ctx, body, Tokens.Type.BODY, s.ink), LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) })
    }

    /** Puts [button] inside the card, under its text, as wide as its own words. */
    fun action(button: android.view.View) {
        addView(button, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(10) })
    }

    companion object {
        /** "[lead]: [rest]" with the lead in bold, for the body of an attention card. */
        fun boldLead(lead: String, rest: String): CharSequence = SpannableStringBuilder("$lead: $rest").apply {
            setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, lead.length + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}

/** A passed check: a green tick and one line of text (\"No compression · lowest SNR 35.2 dB\"). */
class OkLine(ctx: Context, text: CharSequence) : LinearLayout(ctx) {
    init {
        val s = Tokens.of(ctx)
        orientation = HORIZONTAL; gravity = Gravity.TOP
        setPadding(ctx.dp(2), ctx.dp(8), ctx.dp(2), ctx.dp(8))
        addView(Kit.icon(ctx, Icon.CHECK, s.ok, Tokens.Size.ICON_SMALL, description = "Passed"), LayoutParams(ctx.dp(18), ctx.dp(18)).apply { topMargin = ctx.dp(1) })
        addView(Kit.text(ctx, text, Tokens.Type.BODY, s.ink), LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ctx.dp(10) })
    }
}

/** Facts in two columns, the name (12 sp, muted) over the value (14 sp, medium), with 1 dp lines between the cells. */
class FactGrid(ctx: Context, facts: List<Pair<String, CharSequence>>) : LinearLayout(ctx) {
    init {
        val s = Tokens.of(ctx)
        orientation = VERTICAL
        background = Kit.shape(s.border, ctx.dpF(Tokens.Radius.INNER))
        clipToOutline = true
        setPadding(ctx.dp(1), ctx.dp(1), ctx.dp(1), ctx.dp(1))
        val rows = facts.chunked(2)
        val r = ctx.dpF(Tokens.Radius.INNER - 1)   // the corner cells round off too: a software-drawn view does not clip to its outline
        rows.forEachIndexed { i, pair ->
            val row = LinearLayout(ctx).apply { orientation = HORIZONTAL }
            for (k in 0 until 2) {
                val top = i == 0; val bottom = i == rows.size - 1
                val cell = LinearLayout(ctx).apply {
                    orientation = VERTICAL; setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
                    background = Kit.shape(s.surface, if (top && k == 0) r else 0f, if (top && k == 1) r else 0f, if (bottom && k == 1) r else 0f, if (bottom && k == 0) r else 0f)
                }
                pair.getOrNull(k)?.let { (name, value) ->
                    cell.addView(Kit.text(ctx, name, Tokens.Type.CAPTION, s.muted))
                    cell.addView(Kit.text(ctx, value, Tokens.Type.BODY, s.ink, medium = true))
                }
                row.addView(cell, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (k == 1) marginStart = ctx.dp(1) })
            }
            addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) topMargin = ctx.dp(1) })
        }
    }
}

/**
 * The one-line record of what a session was measured with, once the first spot is kept: "Measured with" in muted text, then each
 * fact in ink, separated by middle dots. Read-only; no lock icons.
 */
class MeasuredWithStrip(ctx: Context, facts: List<String>, lead: String = "Measured with") : TextView(ctx) {
    init {
        val s = Tokens.of(ctx)
        val b = SpannableStringBuilder(lead)
        facts.forEachIndexed { i, f ->
            b.append(if (i == 0) "  " else " · ")
            val at = b.length; b.append(f.replace(' ', '\u00A0'))   // a fact never breaks inside itself; the line wraps between facts
            b.setSpan(ForegroundColorSpan(s.ink), at, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            b.setSpan(TypefaceSpan("sans-serif-medium"), at, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        text = b; textSize = Tokens.Type.VALUE; setTextColor(s.muted); fontFeatureSettings = Tokens.Type.TABULAR
        background = Kit.shape(s.surface2, ctx.dpF(12))
        setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
    }
}

/**
 * One choice of a set (a fit option): a radio, the [title] (15 sp, medium) with an optional [badge], and a [sub] line (13 sp, muted).
 * The selected card has a 2 dp teal outline and a filled radio. Tapping calls [onPick]; the owner of the set moves the selection with
 * [setPicked] (the card does not select itself, so a set never has two).
 */
class OptionCard(ctx: Context, title: CharSequence, sub: CharSequence?, selected: Boolean, badge: Badge? = null, onPick: () -> Unit = {}) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    private val radio = Radio(ctx)

    init {
        orientation = HORIZONTAL; gravity = Gravity.TOP; minimumHeight = ctx.dp(Tokens.Size.TOUCH)
        addView(radio, LayoutParams(ctx.dp(20), ctx.dp(20)).apply { topMargin = ctx.dp(2); marginEnd = ctx.dp(12) })
        val texts = LinearLayout(ctx).apply { orientation = VERTICAL }
        // the badge follows the title on its line, or goes under it when the title is long
        val head = FlowLayout(ctx, gapPx = ctx.dp(6), lineGapPx = ctx.dp(2))
        head.addView(Kit.text(ctx, title, Tokens.Type.ROW_LABEL, s.ink, medium = true))
        badge?.let { head.addView(it) }
        texts.addView(head, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (!sub.isNullOrEmpty()) texts.addView(Kit.text(ctx, sub, Tokens.Type.VALUE, s.muted))
        addView(texts, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        isClickable = true; isFocusable = true
        setOnClickListener { onPick() }
        setPicked(selected)
    }

    /** Draws the card as the chosen one of its set ([on]) or not, and says so to TalkBack. */
    fun setPicked(on: Boolean) {
        val ctx = context; val r = ctx.dpF(16)
        background = Kit.ripple(Kit.shape(s.surface, r, if (on) s.accent else s.border, ctx.dp(if (on) 2 else 1)), Kit.shape(Color.WHITE, r))
        if (on) setPadding(ctx.dp(13), ctx.dp(11), ctx.dp(13), ctx.dp(11)) else setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))   // the 2 dp outline does not move the content
        isSelected = on; radio.on = on; radio.invalidate()
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.RadioButton::class.java.name; info.isCheckable = true; info.isChecked = isSelected
    }

    /** The 20 dp radio: a faint ring, or a teal ring with a teal dot when selected. */
    private class Radio(ctx: Context) : View(ctx) {
        var on = false
        private val s = Tokens.of(ctx)
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            val d = context.dpF(1); val cx = width / 2f; val cy = height / 2f
            p.style = Paint.Style.STROKE; p.strokeWidth = 2 * d; p.color = if (on) s.accent else s.faint
            c.drawCircle(cx, cy, 9 * d, p)
            if (on) { p.style = Paint.Style.FILL; c.drawCircle(cx, cy, 5 * d, p) }
        }
    }
}

/**
 * A node of the curve tree. [level] 0 is the measurement (grey fill, an icon tile), 1 a curve, 2 an earlier fit or a refine pass of
 * that curve. Levels 1 and 2 are indented 22 dp per level and joined to the node above by a rounded connector line. [highlighted]
 * gives the 2 dp teal outline of the node that is on the speaker.
 */
class TreeNode(
    ctx: Context,
    val level: Int,
    title: CharSequence,
    sub: CharSequence?,
    badge: Badge? = null,
    highlighted: Boolean = false,
    chevron: Boolean = false,
    icon: Icon? = null,
    onClick: (() -> Unit)? = null,
) : FrameLayout(ctx) {
    private val s = Tokens.of(ctx)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = s.border; strokeWidth = ctx.dpF(1.5f) }
    private val connector = Path()
    private val indent = ctx.dp(22) * level.coerceIn(0, 2)
    private val gap = if (level == 0) 0 else ctx.dp(8)
    val card: LinearLayout

    init {
        setWillNotDraw(false)
        card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ctx.dp(Tokens.Size.TOUCH)
            val r = ctx.dpF(Tokens.Radius.INNER)
            val fill = if (level == 0) s.surface2 else s.surface
            val shape = Kit.shape(fill, r, if (highlighted) s.accent else s.border, ctx.dp(if (highlighted) 2 else 1))
            background = if (onClick != null) Kit.ripple(shape, Kit.shape(Color.WHITE, r)) else shape
            val pad = if (highlighted) 11 else 12
            setPadding(ctx.dp(pad), ctx.dp(if (highlighted) 9 else 10), ctx.dp(pad), ctx.dp(if (highlighted) 9 else 10))
            if (icon != null) addView(FrameLayout(ctx).apply {
                background = Kit.shape(s.surface3, ctx.dpF(10))
                addView(Kit.icon(ctx, icon, s.muted, Tokens.Size.ICON_SMALL), LayoutParams(ctx.dp(18), ctx.dp(18), Gravity.CENTER))
            }, LinearLayout.LayoutParams(ctx.dp(32), ctx.dp(32)).apply { marginEnd = ctx.dp(10) })
            val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(Kit.text(ctx, title, Tokens.Type.ROW_LABEL, s.ink, medium = level < 2))
            badge?.let { head.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(6) }) }
            texts.addView(head)
            if (!sub.isNullOrEmpty()) texts.addView(Kit.text(ctx, sub, Tokens.Type.VALUE, s.muted))
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (chevron) addView(Kit.icon(ctx, Icon.CHEVRON, s.faint), LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22)).apply { marginStart = ctx.dp(10) })
            if (onClick != null) { isClickable = true; isFocusable = true; setOnClickListener { onClick() } }
        }
        addView(card, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = indent; topMargin = gap })
    }

    /** The connector: down from the node above (through the gap) and right into this node's left edge, with an 8 dp rounded corner. */
    override fun dispatchDraw(c: Canvas) {
        if (level > 0) {
            val d = context.dpF(1)
            val x = indent - 13 * d
            val yEnd = gap + minOf(22 * d, card.height / 2f)
            val r = 8 * d
            connector.rewind()
            connector.moveTo(x, 0f); connector.lineTo(x, yEnd - r)
            connector.quadTo(x, yEnd, x + r, yEnd); connector.lineTo(indent.toFloat(), yEnd)
            c.drawPath(connector, line)
        }
        super.dispatchDraw(c)
    }
}
