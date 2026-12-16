package app.roomeq.android.ui.kit

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF

/** The state of a row's leading icon tile: grey (neutral), teal (done, on the speaker) or amber (look at this). */
enum class LeadState { NEUTRAL, OK, WARN }

/** What sits at the end of a [ValueRow]. */
sealed class Trailing {
    /** Nothing. */
    object None : Trailing()
    /** A chevron: the row opens a sheet or a screen. */
    object Chevron : Trailing()
    /** A down arrow: the row opens a picker in place. */
    object Picker : Trailing()
    /** A ⋯: the row has a menu. */
    object Menu : Trailing()
    /** A value on the right (a setting's current value in a sheet). */
    class Value(val text: CharSequence) : Trailing()
    /** An inline control (a [Stepper], a [KitSwitch], a small button). */
    class Control(val view: View) : Trailing()
}

/**
 * One row of a list: an optional leading icon tile with its state, the label (15 sp), a supporting value under it (13 sp, muted) and
 * a trailing chevron, value or inline control. A row with [onClick] is tappable (ripple, 48 dp or more). [inSheet] drops the left
 * padding and uses the sheet's 56 dp height, as in the mockup's sheet rows.
 */
class ValueRow(
    ctx: Context,
    label: CharSequence,
    value: CharSequence? = null,
    icon: Icon? = null,
    lead: LeadState = LeadState.NEUTRAL,
    trailing: Trailing = Trailing.None,
    inSheet: Boolean = false,
    onClick: (() -> Unit)? = null,
) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    val labelView: TextView = Kit.text(ctx, label, Tokens.Type.ROW_LABEL, s.ink, medium = true)
    val valueView: TextView = Kit.text(ctx, value ?: "", Tokens.Type.VALUE, s.muted).apply { visibility = if (value.isNullOrEmpty()) GONE else VISIBLE }
    /** The trailing value or control (null for none, a chevron or a menu). */
    var trailingView: View? = null; private set

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ctx.dp(if (inSheet) 56 else Tokens.Size.ROW)
        if (inSheet) setPadding(0, ctx.dp(10), 0, ctx.dp(10)) else setPadding(ctx.dp(16), ctx.dp(9), ctx.dp(12), ctx.dp(9))
        if (icon != null) addView(leadTile(ctx, s, icon, lead), LayoutParams(ctx.dp(Tokens.Size.ICON_TILE), ctx.dp(Tokens.Size.ICON_TILE)).apply { marginEnd = ctx.dp(12) })
        val texts = LinearLayout(ctx).apply { orientation = VERTICAL; addView(labelView); addView(valueView) }
        addView(texts, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val end: View? = when (trailing) {
            Trailing.None -> null
            Trailing.Chevron -> Kit.icon(ctx, Icon.CHEVRON, s.faint)
            Trailing.Picker -> Kit.icon(ctx, Icon.DOWN, s.faint)
            Trailing.Menu -> Kit.icon(ctx, Icon.MORE, s.faint)
            is Trailing.Value -> Kit.text(ctx, trailing.text, Tokens.Type.BODY, s.ink).apply { gravity = Gravity.END; maxLines = 2; ellipsize = TextUtils.TruncateAt.END }.also { trailingView = it }
            is Trailing.Control -> trailing.view.also { trailingView = it }
        }
        if (end != null) addView(end, LayoutParams(end.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT, end.layoutParams?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(12) })
        if (onClick != null) {
            isClickable = true; isFocusable = true
            background = Kit.ripple(null)
            setOnClickListener { onClick() }
        }
    }

    /** Replaces the supporting value (empty hides it). */
    fun setValue(v: CharSequence?) { valueView.text = v ?: ""; valueView.visibility = if (v.isNullOrEmpty()) GONE else VISIBLE }

    companion object {
        /** The 36 dp leading tile: neutral grey, teal (OK) or amber (WARN), with the icon in the matching ink. */
        fun leadTile(ctx: Context, s: Tokens.Scheme, icon: Icon, lead: LeadState): View {
            val (bg, fg) = when (lead) {
                LeadState.NEUTRAL -> s.surface2 to s.muted
                LeadState.OK -> s.accentContainer to s.onAccentContainer
                LeadState.WARN -> s.warnContainer to s.warn
            }
            return android.widget.FrameLayout(ctx).apply {
                background = Kit.shape(bg, ctx.dpF(Tokens.Radius.ICON_TILE))
                tag = "lead-${lead.name.lowercase()}"
                addView(Kit.icon(ctx, icon, fg, Tokens.Size.ICON_SMALL), android.widget.FrameLayout.LayoutParams(ctx.dp(Tokens.Size.ICON_SMALL), ctx.dp(Tokens.Size.ICON_SMALL), Gravity.CENTER))
            }
        }
    }
}

/**
 * A row with a switch at the end; tapping anywhere on the row flips it. [onChange] gets the new state. TalkBack reads the row as one
 * switch (its label, value and state); the switch itself is not a second stop.
 */
fun switchRow(ctx: Context, label: CharSequence, value: CharSequence? = null, checked: Boolean, inSheet: Boolean = false, onChange: (Boolean) -> Unit): ValueRow {
    val sw = KitSwitch(ctx, checked).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    val row = ValueRow(ctx, label, value, trailing = Trailing.Control(sw), inSheet = inSheet) { sw.checked = !sw.checked; onChange(sw.checked) }
    sw.onChange = onChange
    row.accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = android.widget.Switch::class.java.name; info.isCheckable = true; info.isChecked = sw.checked
        }

        // the click event carries the new state too, as a Switch's does, so TalkBack says "on" or "off" after a toggle
        override fun onInitializeAccessibilityEvent(host: View, event: android.view.accessibility.AccessibilityEvent) {
            super.onInitializeAccessibilityEvent(host, event)
            event.className = android.widget.Switch::class.java.name; event.isChecked = sw.checked
        }
    }
    return row
}

/**
 * A column of rows with a 1 dp line between two rows (never above the first or after the last), the one divider list of the kit: a
 * [ListGroup] card and a sheet's body are both one. [row] adds a row; [put] adds any other view (a label, a note, the advanced
 * group) with no line, and the next row after it starts without one too. [rowCount] counts the rows only.
 */
open class RowList(ctx: Context) : LinearLayout(ctx) {
    protected val s = Tokens.of(ctx)
    /** How many rows [row] has added. */
    var rowCount = 0; private set
    private var lastIsRow = false

    init { orientation = VERTICAL }

    /** Adds [v] under the last row, with a line between them. */
    fun row(v: View): View {
        if (lastIsRow) addView(View(context).apply { setBackgroundColor(s.border) }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(1)))
        addView(v, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        rowCount++; lastIsRow = true
        return v
    }

    /** Adds [v] (not a row) [topDp] below what is there, with no line. */
    fun <T : View> put(v: T, topDp: Int = 0): T {
        addView(v, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(topDp) })
        lastIsRow = false
        return v
    }
}

/** A grouped list: a card (18 dp corners, 1 dp outline) with a 1 dp divider between its rows. */
class ListGroup(ctx: Context) : RowList(ctx) {
    init {
        background = Kit.shape(s.surface, ctx.dpF(Tokens.Radius.CARD), s.border, ctx.dp(1))
        clipToOutline = true
        setPadding(ctx.dp(1), ctx.dp(1), ctx.dp(1), ctx.dp(1))
    }

    /** Adds [row] under the last one, with a divider between them; returns the group so rows can be chained. */
    fun add(v: View): ListGroup { row(v); return this }
}

/** The small uppercase label above a group ("Sessions", "Before you measure"). */
class SectionLabel(ctx: Context, text: String) : TextView(ctx) {
    init {
        val s = Tokens.of(ctx)
        this.text = text.uppercase(); textSize = Tokens.Type.CAPTION; setTextColor(s.muted); typeface = Tokens.Type.medium
        letterSpacing = 0.04f; fontFeatureSettings = Tokens.Type.TABULAR
        setPadding(ctx.dp(4), ctx.dp(18), ctx.dp(4), ctx.dp(8))
        isFocusable = false
        accessibilityHeading()
    }

    private fun accessibilityHeading() { if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true }
}

/**
 * An on/off switch drawn in the kit's colours: 44 x 26 dp track inside a 52 x 48 dp touch area. On: teal track, white thumb on the
 * right. Off: grey track with a faint outline, grey thumb on the left. Tapping it flips it and calls [onChange].
 */
class KitSwitch(ctx: Context, checked: Boolean = false) : View(ctx) {
    private val s = Tokens.of(ctx)
    var onChange: ((Boolean) -> Unit)? = null
    /** The state; setting it only redraws (a user tap is announced by the click itself, the state comes from the node info). */
    var checked: Boolean = checked
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    init {
        isClickable = true; isFocusable = true
        setOnClickListener { this.checked = !this.checked; onChange?.invoke(this.checked) }
        layoutParams = ViewGroup.LayoutParams(ctx.dp(52), ctx.dp(Tokens.Size.TOUCH))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(resolveSize(context.dp(52), widthMeasureSpec), resolveSize(context.dp(Tokens.Size.TOUCH), heightMeasureSpec))

    override fun onDraw(c: Canvas) {
        val d = context.dpF(1)
        val tw = 44 * d; val th = 26 * d
        val x0 = (width - tw) / 2; val y0 = (height - th) / 2
        r.set(x0, y0, x0 + tw, y0 + th)
        p.style = Paint.Style.FILL
        if (checked) {
            p.color = s.accent; c.drawRoundRect(r, th / 2, th / 2, p)
            p.color = s.onAccent; c.drawCircle(x0 + tw - 3 * d - 10 * d, y0 + th / 2, 10 * d, p)
        } else {
            p.color = s.surface3; c.drawRoundRect(r, th / 2, th / 2, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f * d; p.color = s.faint
            r.inset(0.75f * d, 0.75f * d); c.drawRoundRect(r, th / 2, th / 2, p)
            p.style = Paint.Style.FILL; c.drawCircle(x0 + 3 * d + 9 * d, y0 + th / 2, 9 * d, p)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Switch::class.java.name
        info.isCheckable = true; info.isChecked = checked
    }
}

/**
 * − value +: two round 36 dp buttons (each in a 48 dp touch area) around the value (15 sp, tabular). [what] names the setting for
 * the buttons' spoken labels ("Decrease Volume"). Enable or disable each end with [setLimits].
 */
class Stepper(ctx: Context, value: CharSequence, what: String, onMinus: () -> Unit, onPlus: () -> Unit) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    val minus: View = round(Icon.MINUS, "Decrease $what", onMinus)
    val plus: View = round(Icon.PLUS, "Increase $what", onPlus)
    val valueView: TextView = Kit.text(ctx, value, Tokens.Type.ROW_LABEL, s.ink, medium = true).apply { gravity = Gravity.CENTER; minWidth = ctx.dp(56) }

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        addView(minus, LayoutParams(ctx.dp(Tokens.Size.TOUCH), ctx.dp(Tokens.Size.TOUCH)))
        addView(valueView, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(plus, LayoutParams(ctx.dp(Tokens.Size.TOUCH), ctx.dp(Tokens.Size.TOUCH)))
    }

    fun setValue(v: CharSequence) { valueView.text = v }

    /** Greys out − at the lowest value and + at the highest. */
    fun setLimits(canDecrease: Boolean, canIncrease: Boolean) { minus.isEnabled = canDecrease; plus.isEnabled = canIncrease; refresh(minus); refresh(plus) }

    /** A round 36 dp button (outline ring) with the icon in the middle, in a 48 dp touch area; spoken as a button named [description]. */
    private fun round(icon: Icon, description: String, onClick: () -> Unit): View = android.widget.FrameLayout(context).apply {
        contentDescription = description; isClickable = true; isFocusable = true
        tag = icon
        addView(android.widget.ImageView(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO },
            android.widget.FrameLayout.LayoutParams(context.dp(Tokens.Size.ICON_SMALL), context.dp(Tokens.Size.ICON_SMALL), Gravity.CENTER))
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) { super.onInitializeAccessibilityNodeInfo(host, info); info.className = Button::class.java.name }
        }
        setOnClickListener { onClick() }
        refresh(this)
    }

    private fun refresh(b: View) {
        val icon = b.tag as Icon
        val col = if (b.isEnabled) s.ink else Kit.alpha(s.muted, 0.6f)
        ((b as android.widget.FrameLayout).getChildAt(0) as android.widget.ImageView).setImageDrawable(Kit.drawable(context, icon, col, Tokens.Size.ICON_SMALL))
        val ring = Kit.inset(Kit.oval(Color.TRANSPARENT, if (b.isEnabled) s.border else Kit.alpha(s.border, 0.6f), context.dp(1)), context.dp(6), context.dp(6))
        b.background = Kit.ripple(ring, Kit.inset(Kit.oval(Color.WHITE), context.dp(6), context.dp(6)))
    }
}
