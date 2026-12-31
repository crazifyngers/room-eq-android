package app.roomeq.android.ui.kit

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import app.roomeq.android.ui.Insets
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF

/**
 * The scrim behind something modal that is a view, not a dialog window ([BottomSheetView], [PopupCard]). It covers the host, takes the
 * focus so Back reaches [onBack] before the activity, and hides the host's other children from TalkBack while it is up (the scrim only
 * blocks touch); [remove] gives them their earlier setting back. What a tap beside the content does is [onOutside].
 */
internal class ModalOverlay(ctx: Context, name: String, private val onBack: () -> Unit, private val onOutside: () -> Unit) : FrameLayout(ctx) {
    /** What had the focus before; it can get it back when this goes. */
    private var focusBefore: View? = null
    /** The host's other children, each with the accessibility value it had before. */
    private var hidden: List<Pair<View, Int>> = emptyList()

    init {
        setBackgroundColor(Tokens.of(ctx).scrim)
        isClickable = true; isFocusable = true; isFocusableInTouchMode = true; tag = name
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { onOutside() }
    }

    fun attach(host: FrameLayout, content: View, params: LayoutParams) {
        focusBefore = host.findFocus()
        addView(content, params)
        host.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        hidden = (0 until host.childCount).map { host.getChildAt(it) }.filter { it !== this }.map { it to it.importantForAccessibility }
        hidden.forEach { (v, _) -> v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
        requestFocus()
    }

    fun remove(giveFocusBack: Boolean) {
        hidden.forEach { (v, was) -> v.importantForAccessibility = was }; hidden = emptyList()
        removeAllViews()
        (parent as? ViewGroup)?.removeView(this)
        if (giveFocusBack) focusBefore?.takeIf { it.isAttachedToWindow }?.requestFocus()
        focusBefore = null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) onBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

/**
 * A card that floats over the dimmed screen while something runs (redesign 2026-12, the sweep popup): [head] and [foot] always stay in
 * view, only [body] between them scrolls, and only when the screen is too low for all of it. It is not dismissed by a tap beside it, and
 * Back is a question for its owner ([showIn]); the owner closes it with [hide].
 */
class PopupCard(ctx: Context) : LinearLayout(ctx) {
    val head = column(ctx)
    val body = column(ctx)
    val foot = column(ctx)
    val scroll = FollowScroll(ctx).apply { addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
    private var overlay: ModalOverlay? = null
    /** Runs when the window's size, the text size or the orientation changes. */
    var onConfig: (() -> Unit)? = null

    val isShowing: Boolean get() = overlay?.parent != null

    init {
        orientation = VERTICAL
        background = Kit.shape(Tokens.of(ctx).surface, ctx.dpF(Tokens.Radius.SHEET))
        addView(head, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(foot, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun column(ctx: Context) = LinearLayout(ctx).apply { orientation = VERTICAL }

    /** Shows the card at the bottom of [host] (the activity's content view), clear of the system bars; [title] is what TalkBack calls it. */
    fun showIn(host: FrameLayout, title: String, onBack: () -> Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 28) accessibilityPaneTitle = title
        if (isShowing) return
        val o = ModalOverlay(context, "popup-overlay", onBack = onBack, onOutside = {})
        val m = context.dp(MARGIN_DP)
        o.attach(host, this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(m, m, m, m) })
        Insets.pad(o)   // once it is in the window: a view without a parent cannot ask for its insets
        overlay = o
    }

    fun hide() { overlay?.remove(giveFocusBack = true); overlay = null }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val max = context.dp(MAX_WIDTH_DP)
        val w = if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && MeasureSpec.getSize(widthMeasureSpec) > max) MeasureSpec.makeMeasureSpec(max, MeasureSpec.EXACTLY) else widthMeasureSpec
        super.onMeasure(w, heightMeasureSpec)
    }

    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); onConfig?.invoke() }

    companion object {
        const val MARGIN_DP = 8
        const val MAX_WIDTH_DP = 480
    }
}

/**
 * A scroll view that keeps to one view of its content ([follow]): it is brought to the middle at the next layout, and again whenever the
 * room for the list or the view's own height changes (a turned phone, a note under the step). In between the user can scroll freely.
 */
class FollowScroll(ctx: Context) : ScrollView(ctx) {
    private var target: View? = null
    private var roomThen = -1
    private var heightThen = -1
    private val at = Rect()

    init { isVerticalScrollBarEnabled = true; isScrollbarFadingEnabled = true }

    fun follow(v: View) { target = v; roomThen = -1; requestLayout() }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val v = target ?: return
        if (height == roomThen && v.height == heightThen) return
        val content = getChildAt(0) ?: return
        at.set(0, 0, v.width, v.height)
        runCatching { offsetDescendantRectToMyCoords(v, at) }.onFailure { target = null; return }   // no longer in the list
        roomThen = height; heightThen = v.height
        scrollTo(0, (at.top - (height - at.height()) / 2).coerceIn(0, maxOf(0, content.height - height)))
    }
}
