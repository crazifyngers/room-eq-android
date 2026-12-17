package app.roomeq.android.ui.kit

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF

/**
 * The kit's button: a 48 dp pill (24 dp corners), or a 36 dp pill inside a 48 dp touch area when [small].
 *  - [Kind.FILLED]: the one expected next step of a screen (teal). At most one per screen, always at the bottom.
 *  - [Kind.TONAL]: a secondary action that starts something ("Add a curve", "Start").
 *  - [Kind.OUTLINE]: another way forward ("Measure spot 4", "Undo").
 *  - [Kind.TEXT]: quiet ("Cancel", "Reset", "Keep").
 *  - [Kind.DESTRUCTIVE]: red text and a red outline, never filled ("Stop", "Delete").
 * Disabled, every kind looks the same, as every disabled button of the app ([Kit.disabledShape]): a flat grey fill, a 1.5 dp grey outline
 * and grey text ("Applied · 7:02 PM", see [applied]).
 * [onColor] recolours an outline or text button for a coloured card (the Undo on a state card).
 */
class KitButton(ctx: Context, text: CharSequence, kind: Kind = Kind.FILLED, val small: Boolean = false, private val icon: Icon? = null, private val onColor: Int? = null) : Button(ctx) {
    enum class Kind { FILLED, TONAL, OUTLINE, TEXT, DESTRUCTIVE }

    private val s = Tokens.of(ctx)
    var kind: Kind = kind; private set

    init {
        this.text = text; isAllCaps = false; stateListAnimator = null
        minWidth = 0; minimumWidth = 0; minHeight = ctx.dp(Tokens.Size.TOUCH); minimumHeight = ctx.dp(Tokens.Size.TOUCH)
        typeface = Tokens.Type.medium; fontFeatureSettings = Tokens.Type.TABULAR
        textSize = if (small) Tokens.Type.BODY else Tokens.Type.ROW_LABEL
        // with an icon the label starts at the start edge (after the icon) and onDraw moves the pair to the middle
        gravity = if (icon == null) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START; includeFontPadding = false; maxLines = 1
        restyle(kind, onColor)
    }

    /** Re-styles the button as [kind] (an Undo that sits inline in a compact state card is a text button). */
    fun setTextKind(kind: Kind, onColor: Int? = this.onColor) = restyle(kind, onColor)

    private fun restyle(kind: Kind, onColor: Int?) {
        this.kind = kind
        val ctx = context
        val v = if (small) ctx.dp((Tokens.Size.TOUCH - Tokens.Size.BUTTON_SMALL) / 2) else 0
        val r = ctx.dpF(if (small) Tokens.Size.BUTTON_SMALL / 2f else Tokens.Radius.BUTTON)
        val (fill, stroke, fg) = when (kind) {
            Kind.FILLED -> Triple(s.accent, null, s.onAccent)
            Kind.TONAL -> Triple(s.accentContainer, null, s.onAccentContainer)
            Kind.OUTLINE -> Triple(Color.TRANSPARENT, onColor?.let { Kit.alpha(it, 0.3f) } ?: s.border, onColor ?: s.ink)
            Kind.TEXT -> Triple(Color.TRANSPARENT, null, onColor ?: s.accent)
            Kind.DESTRUCTIVE -> Triple(Color.TRANSPARENT, s.danger, s.danger)
        }
        val h = ctx.dp(if (kind == Kind.TEXT) 12 else if (small) 14 else 22)
        val states = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), Kit.inset(Kit.disabledShape(ctx, r), 0, v))
            addState(intArrayOf(), Kit.inset(Kit.shape(fill, r, stroke, if (stroke != null) ctx.dp(1) else 0), 0, v))
        }
        background = Kit.ripple(states, Kit.inset(Kit.shape(Color.WHITE, r), 0, v))
        setPadding(h, 0, h, 0)   // after the background: an inset background would otherwise replace the padding with its insets
        val colors = ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(s.muted, fg))
        setTextColor(colors)
        if (icon != null) {
            val d: Drawable = Kit.drawable(ctx, icon, fg, Tokens.Size.ICON_SMALL).apply { setTintList(colors) }
            setCompoundDrawablesRelative(d, null, null, null); compoundDrawablePadding = ctx.dp(8)
        }
        tag = tag ?: "button-${kind.name.lowercase()}"
    }

    /**
     * With an icon, the icon and the label are drawn as one group: the icon, 8 dp, the label, centred in the button. A bare compound
     * drawable would stay at the start edge while the label is centred in the rest, so in a full-width button the icon sat far from the
     * label. A button as wide as its content has no free width, so nothing moves.
     */
    override fun onDraw(canvas: Canvas) {
        val d = if (icon == null) null else compoundDrawablesRelative[0]
        val l = layout
        if (d == null || l == null || l.lineCount == 0) { super.onDraw(canvas); return }
        val group = d.bounds.width() + compoundDrawablePadding + l.getLineWidth(0)
        val free = (width - paddingLeft - paddingRight - group) / 2f
        val save = canvas.save()
        if (free > 0f) canvas.translate(if (layoutDirection == LAYOUT_DIRECTION_RTL) -free else free, 0f)
        super.onDraw(canvas)
        canvas.restoreToCount(save)
    }

    companion object {
        /** The disabled state of a step already done: \"Applied · 7:02 PM\". It reads as not active, and the label says when it was done. */
        fun applied(ctx: Context, time: String, label: String = "Applied"): KitButton =
            KitButton(ctx, "$label · $time", Kind.FILLED).apply { isEnabled = false; tag = "button-applied" }
    }
}

/**
 * The bar at the bottom of a screen or a sheet, above the navigation: a 1 dp line, then the actions in a row (16 dp sides, 10 dp
 * between). The filled button takes the free width; at most one per bar.
 */
class BottomActionBar(ctx: Context, background: Int = Tokens.of(ctx).bg) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    val row = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(12)) }

    init {
        orientation = VERTICAL; setBackgroundColor(background)
        addView(View(ctx).apply { setBackgroundColor(s.border) }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(1)))
        addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** Adds [v]; [fill] gives it the free width. */
    fun <T : View> add(v: T, fill: Boolean = false): T {
        row.addView(v, LayoutParams(if (fill) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, if (fill) 1f else 0f).apply { if (row.childCount > 0) marginStart = context.dp(10) })
        return v
    }

    /** The expected next step: filled, full width. */
    fun primary(text: CharSequence, icon: Icon? = null, onClick: () -> Unit): KitButton = add(KitButton(context, text, KitButton.Kind.FILLED, icon = icon).apply { setOnClickListener { onClick() } }, fill = true)

    fun button(text: CharSequence, kind: KitButton.Kind, icon: Icon? = null, small: Boolean = false, fill: Boolean = false, onClick: () -> Unit): KitButton =
        add(KitButton(context, text, kind, small = small, icon = icon).apply { setOnClickListener { onClick() } }, fill)

    /**
     * Pushes what follows to the right. It is 0 dp tall: a bare View measured as WRAP_CONTENT takes all the height its parent offers,
     * so in a screen's footer or a sheet the bar would grow over the content above it.
     */
    fun spacer(): View {
        val v = View(context)
        row.addView(v, LayoutParams(0, 0, 1f).apply { if (row.childCount > 0) marginStart = context.dp(10) })
        return v
    }

    /** A muted note in the bar (\"Score at the end\"). */
    fun caption(text: CharSequence): TextView = add(Kit.text(context, text, Tokens.Type.VALUE, s.muted))
}

/**
 * The session's bottom navigation: three destinations (icon in a 60 x 30 dp pill over a 12 sp label). The selected one has a teal
 * pill; a destination that is not open yet (Results before the first spot) is dimmed and does nothing when tapped.
 */
class NavigationBar(ctx: Context, items: List<Pair<String, Icon>>, selected: Int, private val onSelect: (Int) -> Unit) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    private val cells = ArrayList<LinearLayout>()
    private val pills = ArrayList<FrameLayout>()
    private val icons = ArrayList<android.widget.ImageView>()
    private val labels = ArrayList<TextView>()
    private val iconsOf = items.map { it.second }
    private val enabled = BooleanArray(items.size) { true }
    var selected: Int = selected; private set

    init {
        orientation = HORIZONTAL; setBackgroundColor(s.surface2)
        setPadding(ctx.dp(8), ctx.dp(10), ctx.dp(8), ctx.dp(14))
        items.forEachIndexed { i, (label, icon) ->
            val pill = FrameLayout(ctx)
            val iv = Kit.icon(ctx, icon, s.muted)
            pill.addView(iv, FrameLayout.LayoutParams(ctx.dp(Tokens.Size.ICON), ctx.dp(Tokens.Size.ICON), Gravity.CENTER))
            val lab = Kit.text(ctx, label, Tokens.Type.CAPTION, s.muted, medium = true).apply { gravity = Gravity.CENTER }
            val cell = LinearLayout(ctx).apply {
                orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; minimumHeight = ctx.dp(Tokens.Size.TOUCH)
                addView(pill, LayoutParams(ctx.dp(60), ctx.dp(30)))
                addView(lab, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) })
                isClickable = true; isFocusable = true; contentDescription = label; tag = "nav-$i"
                background = Kit.ripple(null, Kit.shape(Color.WHITE, ctx.dpF(15)))
                setOnClickListener { if (enabled[i]) { select(i); onSelect(i) } }
            }
            addView(cell, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            cells += cell; pills += pill; icons += iv; labels += lab
        }
        refresh()
    }

    /** Marks [i] as the current destination (no callback). */
    fun select(i: Int) { selected = i; refresh() }

    /** Dims [i] and ignores taps on it while [on] is false. */
    fun setItemEnabled(i: Int, on: Boolean) { enabled[i] = on; refresh() }

    private fun refresh() {
        for (i in cells.indices) {
            val on = i == selected
            pills[i].background = if (on) Kit.shape(s.accentContainer, context.dpF(15)) else null
            icons[i].setImageDrawable(Kit.drawable(context, iconsOf[i], if (on) s.onAccentContainer else s.muted))
            labels[i].setTextColor(if (on) s.ink else s.muted)
            cells[i].alpha = if (enabled[i]) 1f else 0.38f
            cells[i].isEnabled = enabled[i]; cells[i].isSelected = on
        }
    }
}

/**
 * A short confirmation at the bottom of the screen ("Applied to the speaker and read back"): inverse colours (ink fill, page-coloured
 * text), 12 dp corners, a leading icon and an optional action. The action closes the bar, then runs [onAction] (once: the bar is gone).
 * [show] puts it on a screen for a while; [dismiss] takes it away early.
 */
class Snackbar(ctx: Context, text: CharSequence, icon: Icon? = Icon.CHECK, action: String? = null, onAction: () -> Unit = {}) : LinearLayout(ctx) {
    private val hide = Runnable { dismiss() }
    /** How long [show] keeps the bar up; the timer starts when the bar is on a window (again after a re-attach). */
    private var hideMs = 0L

    init {
        val s = Tokens.of(ctx)
        val inverse = Tokens.of(!s.dark)
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = Kit.shape(s.ink, ctx.dpF(Tokens.Radius.SNACKBAR)); elevation = ctx.dpF(6)
        setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(if (action == null) 14 else 4), ctx.dp(12))
        minimumHeight = ctx.dp(Tokens.Size.TOUCH)
        if (icon != null) addView(Kit.icon(ctx, icon, s.bg, Tokens.Size.ICON_SMALL), LayoutParams(ctx.dp(18), ctx.dp(18)).apply { marginEnd = ctx.dp(10) })
        addView(Kit.text(ctx, text, Tokens.Type.BODY, s.bg), LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (action != null) addView(KitButton(ctx, action, KitButton.Kind.TEXT, onColor = inverse.accent).apply { tag = "snackbar-action"; setOnClickListener { dismiss(); onAction() } })
        isFocusable = true
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    /** Takes the bar off the screen now (and drops its timer). */
    fun dismiss() {
        removeCallbacks(hide)
        (parent as? ViewGroup)?.removeView(this)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (hideMs > 0) { removeCallbacks(hide); postDelayed(hide, hideMs) } }

    override fun onDetachedFromWindow() { removeCallbacks(hide); super.onDetachedFromWindow() }

    companion object {
        /**
         * Shows [bar] over the bottom of [host] ([bottomPx] above its bottom edge, 12 dp from the sides) for [ms], then removes it. A bar
         * already on [host] is taken away first: bars never stack.
         */
        fun show(host: FrameLayout, bar: Snackbar, bottomPx: Int, ms: Long = 4000L) {
            for (i in host.childCount - 1 downTo 0) (host.getChildAt(i) as? Snackbar)?.dismiss()
            bar.dismiss()
            bar.hideMs = ms
            val c = host.context
            host.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                leftMargin = c.dp(12); rightMargin = c.dp(12); bottomMargin = bottomPx
            })
        }
    }
}

/**
 * The two big A/B buttons of a listening test: 120 dp tiles with the letter (44 sp) and a caption. The selected one (what plays now)
 * is filled teal. [onPick] gets 0 for A and 1 for B.
 */
class BigAbButtons(ctx: Context, captionA: String, captionB: String, selected: Int = -1, private val onPick: (Int) -> Unit = {}) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    private val tiles = ArrayList<LinearLayout>()
    private val letters = ArrayList<TextView>()
    private val captions = ArrayList<TextView>()

    init {
        orientation = HORIZONTAL
        listOf("A" to captionA, "B" to captionB).forEachIndexed { i, (letter, caption) ->
            val l = Kit.text(ctx, letter, Tokens.Type.DISPLAY, s.ink, medium = true).apply { gravity = Gravity.CENTER; includeFontPadding = false }
            val c = Kit.text(ctx, caption, Tokens.Type.VALUE, s.muted).apply { gravity = Gravity.CENTER; setPadding(ctx.dp(8), 0, ctx.dp(8), 0) }
            val tile = LinearLayout(ctx).apply {
                orientation = VERTICAL; gravity = Gravity.CENTER
                addView(l); addView(c, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(6) })
                isClickable = true; isFocusable = true; tag = "ab-$i"; contentDescription = "$letter, $caption"
                setOnClickListener { select(i); onPick(i) }
            }
            addView(tile, LayoutParams(0, ctx.dp(120), 1f).apply { if (i == 1) marginStart = ctx.dp(12) })
            tiles += tile; letters += l; captions += c
        }
        select(selected)
    }

    /** Marks [i] (0 = A, 1 = B, -1 = neither) as the one playing. */
    fun select(i: Int) {
        val r = context.dpF(22)
        tiles.forEachIndexed { k, t ->
            val on = k == i
            t.background = Kit.ripple(Kit.shape(if (on) s.accent else s.surface, r, if (on) null else s.border, if (on) 0 else context.dp(1)), Kit.shape(Color.WHITE, r))
            letters[k].setTextColor(if (on) s.onAccent else s.ink)
            captions[k].setTextColor(if (on) Kit.alpha(s.onAccent, 0.85f) else s.muted)
            t.isSelected = on
        }
    }
}
