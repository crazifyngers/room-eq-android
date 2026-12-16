package app.roomeq.android.ui.kit

import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF

/**
 * "Advanced · N more": the rarely used settings of a sheet, closed at the start. The header is a 48 dp accent line with a chevron
 * that turns when open; the rows ([row]) sit under it. N is the number of rows added.
 */
class AdvancedExpander(ctx: Context, expanded: Boolean = false, private val label: String = "Advanced") : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    val rows = RowList(ctx)
    private val title: TextView = Kit.text(ctx, "", Tokens.Type.BODY, s.accent, medium = true)
    private val chevron: ImageView = Kit.icon(ctx, Icon.DOWN, s.accent, Tokens.Size.ICON_SMALL)
    val header: LinearLayout
    var expanded: Boolean = expanded
        set(v) { field = v; rows.visibility = if (v) VISIBLE else GONE; chevron.rotation = if (v) 180f else 0f; header.contentDescription = "$label, ${count()} more, ${if (v) "expanded" else "collapsed"}" }

    init {
        orientation = VERTICAL
        addView(View(ctx).apply { setBackgroundColor(s.border) }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(1)).apply { topMargin = ctx.dp(4) })
        header = LinearLayout(ctx).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ctx.dp(Tokens.Size.TOUCH); tag = "advanced"
            setPadding(0, ctx.dp(8), 0, ctx.dp(4))
            addView(title, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); addView(chevron)
            isClickable = true; isFocusable = true; background = Kit.ripple(null)
            setOnClickListener { this@AdvancedExpander.expanded = !this@AdvancedExpander.expanded }
        }
        addView(header, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(rows, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        refresh()
        this.expanded = expanded
    }

    private fun count() = rows.rowCount

    /** Adds a row under the header and updates "N more". */
    fun row(v: View): View { rows.row(v); refresh(); return v }

    private fun refresh() { title.text = "$label · ${count()} more"; header.contentDescription = "$label, ${count()} more, ${if (expanded) "expanded" else "collapsed"}" }
}

/**
 * A bottom sheet (Material modal sheet), built as a view: a drag handle, the [title] (19 sp) and [subtitle], a scrolling body ([body],
 * [row], [advanced]) and a sticky action bar ([bar]) that stays at the bottom however long the body is. 26 dp top corners. Its height
 * is capped at [maxHeightFraction] of the screen it is shown on ([showIn]); the body scrolls inside it.
 *
 * It closes on a tap on the scrim, on Back, or with [dismiss]; each calls the onDismiss of [showIn] once. A closed sheet can be shown
 * again.
 */
class BottomSheetView(ctx: Context, title: String, subtitle: String? = null, private val maxHeightFraction: Float = 0.92f) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    val body = RowList(ctx)
    val scroll = ScrollView(ctx).apply { isVerticalScrollBarEnabled = false; addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
    val bar = BottomActionBar(ctx, background = Tokens.of(ctx).surface)
    private var overlay: Overlay? = null
    private var onDismiss: (() -> Unit)? = null
    /** What had the focus before the sheet took it; it gets it back when the sheet closes. */
    private var focusBefore: View? = null
    /** The host's other children, hidden from accessibility while the sheet is open, each with the value it had before. */
    private var hidden: List<Pair<View, Int>> = emptyList()

    /** True while the sheet is shown. */
    val isShowing: Boolean get() = overlay?.parent != null

    init {
        orientation = VERTICAL; tag = "sheet"; isClickable = true
        if (android.os.Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = title
        val r = ctx.dpF(Tokens.Radius.SHEET)
        background = Kit.shape(s.surface, r, r, 0f, 0f)
        addView(View(ctx).apply { background = Kit.shape(Kit.alpha(s.faint, 0.6f), ctx.dpF(2)) }, LayoutParams(ctx.dp(36), ctx.dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = ctx.dp(10); bottomMargin = ctx.dp(4) })
        val head = LinearLayout(ctx).apply { orientation = VERTICAL; setPadding(ctx.dp(20), ctx.dp(6), ctx.dp(20), ctx.dp(8)) }
        head.addView(Kit.text(ctx, title, Tokens.Type.TITLE, s.ink, medium = true).apply { if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true })
        if (!subtitle.isNullOrEmpty()) head.addView(Kit.text(ctx, subtitle, Tokens.Type.VALUE, s.muted))
        addView(head, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        body.setPadding(ctx.dp(20), 0, ctx.dp(20), ctx.dp(8))
        addView(scroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(bar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** Adds a row (usually a [ValueRow] with inSheet = true) to the body. */
    fun row(v: View): View = body.row(v)

    /** Adds any view to the body with no line above it (a label, a table, a note). */
    fun <T : View> add(v: T, topDp: Int = 0): T = body.put(v, topDp)

    /** Adds the "Advanced · N more" group at the end of the body; add its rows with [AdvancedExpander.row]. */
    fun advanced(expanded: Boolean = false): AdvancedExpander = add(AdvancedExpander(context, expanded))

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(heightMeasureSpec)
        val spec = if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) MeasureSpec.makeMeasureSpec((avail * maxHeightFraction).toInt(), MeasureSpec.AT_MOST) else heightMeasureSpec
        super.onMeasure(widthMeasureSpec, spec)
    }

    /**
     * Shows the sheet over [host] (the screen's root FrameLayout, not a dialog window): a scrim behind it, the sheet at the bottom. It
     * takes the focus, so Back closes it before it reaches the activity. It is modal for TalkBack too: the host's other children are
     * hidden from accessibility while it is open (the scrim only blocks touch), and get their earlier setting back when it closes. A
     * sheet already shown is first closed (without its old onDismiss). Returns the overlay.
     */
    fun showIn(host: FrameLayout, onDismiss: () -> Unit = {}): FrameLayout {
        detach()
        focusBefore = host.findFocus()
        val o = Overlay(context).apply { setBackgroundColor(s.scrim) }
        o.addView(this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        host.addView(o, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = o; this.onDismiss = onDismiss
        hidden = (0 until host.childCount).map { host.getChildAt(it) }.filter { it !== o }.map { it to it.importantForAccessibility }
        hidden.forEach { (v, _) -> v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
        o.requestFocus()
        return o
    }

    /** Closes the sheet and calls the onDismiss of [showIn] once. Does nothing when it is not shown. */
    fun dismiss() {
        if (overlay == null) return
        val cb = onDismiss; val back = focusBefore
        detach()
        back?.takeIf { it.isAttachedToWindow }?.requestFocus()
        cb?.invoke()
    }

    /** Removes the sheet and its overlay without calling onDismiss, and shows the host's other children to accessibility again. */
    private fun detach() {
        hidden.forEach { (v, was) -> v.importantForAccessibility = was }; hidden = emptyList()
        overlay?.let { o -> o.removeView(this); (o.parent as? ViewGroup)?.removeView(o) }
        (parent as? ViewGroup)?.removeView(this)
        overlay = null; onDismiss = null; focusBefore = null
    }

    /** The scrim: a tap on it, or Back while the sheet is open, closes the sheet. */
    private inner class Overlay(ctx: Context) : FrameLayout(ctx) {
        init {
            isClickable = true; isFocusable = true; isFocusableInTouchMode = true; tag = "sheet-overlay"
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { dismiss() }
        }

        override fun dispatchKeyEvent(e: KeyEvent): Boolean {
            if (e.keyCode == KeyEvent.KEYCODE_BACK) {
                if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) dismiss()
                return true
            }
            return super.dispatchKeyEvent(e)
        }
    }

    companion object {
        /** Closes the sheet shown over [host], if any, as Back would; true when one was closed (an activity's back handler can ask first). */
        fun handleBack(host: ViewGroup): Boolean {
            for (i in host.childCount - 1 downTo 0) {
                val o = host.getChildAt(i)
                if (o.tag == "sheet-overlay" && o is ViewGroup) (o.getChildAt(0) as? BottomSheetView)?.let { it.dismiss(); return true }
            }
            return false
        }
    }
}
