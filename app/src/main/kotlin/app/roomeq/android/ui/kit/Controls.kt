package app.roomeq.android.ui.kit

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF

/** The line swatch of a chip or a legend: 14 x 3 dp in the series colour, dashed for a dashed series (the target). */
class SeriesSwatch(private val color: Int, private val dashed: Boolean, private val wPx: Int, private val hPx: Int) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = this@SeriesSwatch.color; strokeCap = Paint.Cap.ROUND }

    /** The colour it draws, for tests. */
    val swatchColor: Int get() = color

    override fun draw(c: Canvas) {
        val b = bounds; val cy = b.exactCenterY()
        p.strokeWidth = hPx.toFloat()
        p.pathEffect = if (dashed) DashPathEffect(floatArrayOf(hPx * 1.5f, hPx * 1.2f), 0f) else null
        c.drawLine(b.left + hPx / 2f, cy, b.right - hPx / 2f, cy, p)
    }

    override fun getIntrinsicWidth() = wPx
    override fun getIntrinsicHeight() = hPx
    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * A filter chip that also serves as the chart legend: a series swatch (when the chart is coloured by what the chip picks) and its label.
 * 32 dp tall inside a 48 dp touch area, 10 dp corners. On: teal container, no outline. Off: outline only. Tapping flips it and calls
 * [onToggle]; a chip that picks one of several (a spot) is flipped by its owner instead, with [setOn].
 */
class FilterChip(ctx: Context, label: CharSequence, on: Boolean, swatch: Int? = null, dashed: Boolean = false, private val onToggle: (Boolean) -> Unit = {}) : TextView(ctx) {
    private val s = Tokens.of(ctx)
    /** Whether the chip is on. */
    var checked: Boolean = on; private set
    /** The swatch drawable (null when the chip has none). */
    val swatchDrawable: SeriesSwatch? = swatch?.let { SeriesSwatch(it, dashed, ctx.dp(14), ctx.dp(3)) }

    init {
        text = label; textSize = Tokens.Type.VALUE; typeface = Tokens.Type.medium; fontFeatureSettings = Tokens.Type.TABULAR
        gravity = Gravity.CENTER_VERTICAL; includeFontPadding = false; maxLines = 1
        minHeight = ctx.dp(Tokens.Size.TOUCH); minimumHeight = ctx.dp(Tokens.Size.TOUCH)
        setPadding(ctx.dp(12), 0, ctx.dp(12), 0)
        swatchDrawable?.let { it.setBounds(0, 0, it.intrinsicWidth, it.intrinsicHeight); setCompoundDrawablesRelative(it, null, null, null); compoundDrawablePadding = ctx.dp(6) }
        isClickable = true; isFocusable = true
        setOnClickListener { setOn(!checked); onToggle(checked) }
        setOn(on)
    }

    fun setOn(v: Boolean) {
        checked = v; isSelected = v
        val r = context.dpF(Tokens.Radius.CHIP)
        val v8 = context.dp((Tokens.Size.TOUCH - Tokens.Size.CHIP) / 2)
        val shape = if (v) Kit.shape(s.accentContainer, r) else Kit.shape(android.graphics.Color.TRANSPARENT, r, s.border, context.dp(1))
        background = Kit.ripple(Kit.inset(shape, 0, v8), Kit.inset(Kit.shape(android.graphics.Color.WHITE, r), 0, v8))
        setPadding(context.dp(12), 0, context.dp(12), 0)   // after the background, whose insets would replace it
        setTextColor(if (v) s.onAccentContainer else s.ink)
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true; info.isChecked = checked
    }
}

/** A row of chips that wraps onto a second line when they do not fit. */
class ChipRow(ctx: Context) : LinearLayout(ctx) {
    val flow = FlowLayout(ctx, gapPx = ctx.dp(8))

    init { orientation = VERTICAL; addView(flow, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }

    fun add(chip: FilterChip): FilterChip { flow.addView(chip); return chip }
}

/**
 * Two to four mutually exclusive choices in one outlined pill (40 dp tall inside a 48 dp touch area; [heightDp] 56 for the blind
 * test's A / X / B). The selected segment has the teal container. [onSelect] gets the tapped index.
 */
class SegmentedControl(ctx: Context, labels: List<String>, selected: Int, private val heightDp: Int = Tokens.Size.SEGMENT, private val onSelect: (Int) -> Unit = {}) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)
    private val segs = ArrayList<TextView>()
    var selected: Int = selected; private set
    private val touchH = maxOf(heightDp, Tokens.Size.TOUCH)
    private val inset = ctx.dp((touchH - heightDp) / 2)

    init {
        orientation = HORIZONTAL
        val r = ctx.dpF(heightDp / 2f)
        background = Kit.inset(Kit.shape(android.graphics.Color.TRANSPARENT, r, s.border, ctx.dp(1)), 0, inset)
        // the 1 dp lines between segments, as tall as the pill
        dividerDrawable = Kit.inset(GradientDrawable().apply { setColor(s.border); setSize(ctx.dp(1), ctx.dp(heightDp)) }, 0, inset)
        showDividers = SHOW_DIVIDER_MIDDLE
        labels.forEachIndexed { i, t ->
            val tv = Kit.text(ctx, t, Tokens.Type.VALUE, s.ink, medium = true).apply {
                gravity = Gravity.CENTER; maxLines = 1; tag = "seg-$i"; isClickable = true; isFocusable = true
                setOnClickListener { select(i); onSelect(i) }
            }
            addView(tv, LayoutParams(0, ctx.dp(touchH), 1f))
            segs += tv
        }
        select(selected)
    }

    /** Marks [i] as selected (no callback). */
    fun select(i: Int) {
        selected = i
        val r = context.dpF(heightDp / 2f) - context.dpF(1)
        val d1 = context.dp(1)
        segs.forEachIndexed { k, tv ->
            val on = k == i
            val first = k == 0; val last = k == segs.size - 1
            val fill = Kit.shape(if (on) s.accentContainer else android.graphics.Color.TRANSPARENT, if (first) r else 0f, if (last) r else 0f, if (last) r else 0f, if (first) r else 0f)
            val shaped = android.graphics.drawable.InsetDrawable(fill, if (first) d1 else 0, inset + d1, if (last) d1 else 0, inset + d1)
            tv.background = Kit.ripple(shaped, android.graphics.drawable.InsetDrawable(Kit.shape(android.graphics.Color.WHITE, 0f), 0, inset, 0, inset))
            tv.setTextColor(if (on) s.onAccentContainer else s.ink)
            tv.isSelected = on
        }
    }
}
