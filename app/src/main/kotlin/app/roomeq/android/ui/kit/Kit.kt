package app.roomeq.android.ui.kit

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import app.roomeq.android.R
import app.roomeq.android.ui.dp
import kotlin.math.max
import kotlin.math.roundToInt

/** The kit's icons (Material Icons paths, Apache-2.0; see THIRD_PARTY_NOTICES.md). Tinted in code, never by the theme. */
enum class Icon(val res: Int) {
    BACK(R.drawable.ic_kit_back), MORE(R.drawable.ic_kit_more), GEAR(R.drawable.ic_kit_gear), CHEVRON(R.drawable.ic_kit_chev),
    DOWN(R.drawable.ic_kit_down), CHECK(R.drawable.ic_kit_check), WARN(R.drawable.ic_kit_warn), MIC(R.drawable.ic_kit_mic),
    SPEAKER(R.drawable.ic_kit_spk), BARS(R.drawable.ic_kit_bars), TUNE(R.drawable.ic_kit_tune), UNDO(R.drawable.ic_kit_undo),
    PLUS(R.drawable.ic_kit_plus), MINUS(R.drawable.ic_kit_minus), EAR(R.drawable.ic_kit_ear), PLAY(R.drawable.ic_kit_play),
    INFO(R.drawable.ic_kit_info), LINK(R.drawable.ic_kit_link), FILE(R.drawable.ic_kit_file), BUG(R.drawable.ic_kit_bug),
}

/** Small builders every kit component uses: shapes, ripples, text in the type scale, tinted icons. */
object Kit {
    /** A rounded rectangle filled with [fill] (transparent for none), with an optional [stroke] [strokePx] wide. */
    fun shape(fill: Int, radiusPx: Float, stroke: Int? = null, strokePx: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(fill); cornerRadius = radiusPx
        if (stroke != null && strokePx > 0) setStroke(strokePx, stroke)
    }

    /** Like [shape] with the four corners given (top-left, top-right, bottom-right, bottom-left). */
    fun shape(fill: Int, tl: Float, tr: Float, br: Float, bl: Float, stroke: Int? = null, strokePx: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(fill); cornerRadii = floatArrayOf(tl, tl, tr, tr, br, br, bl, bl)
        if (stroke != null && strokePx > 0) setStroke(strokePx, stroke)
    }

    /** An oval (round button, radio, dot). */
    fun oval(fill: Int, stroke: Int? = null, strokePx: Int = 0): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL; setColor(fill)
        if (stroke != null && strokePx > 0) setStroke(strokePx, stroke)
    }

    /** [d] drawn [vPx] in from the top and bottom: a control drawn smaller than its 48 dp touch area. */
    fun inset(d: Drawable, hPx: Int, vPx: Int): Drawable = InsetDrawable(d, hPx, vPx, hPx, vPx)

    /** The press highlight of anything tappable: a mid grey that reads in both themes, clipped to [mask] (null: the view's bounds). */
    fun ripple(content: Drawable?, mask: Drawable? = null): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(Tokens.light.ripple), content, mask ?: (if (content == null) GradientDrawable().apply { setColor(Color.WHITE) } else null))   // the one ripple token; the same grey in both themes

    /** [color] with its alpha set to [a] (0 to 1). */
    fun alpha(color: Int, a: Float): Int = (color shl 8 ushr 8) or ((a * 255).roundToInt().coerceIn(0, 255) shl 24)

    /**
     * A text in the type scale: [sizeSp] from [Tokens.Type] (never below [Tokens.Type.CAPTION]), [medium] for weight 500, tabular figures
     * always on (so numbers line up in every column and never jump while they change).
     */
    fun text(ctx: Context, s: CharSequence, sizeSp: Float, color: Int, medium: Boolean = false, lines: Int = 0): TextView = TextView(ctx).apply {
        text = s
        textSize = max(sizeSp, Tokens.Type.CAPTION)
        setTextColor(color)
        typeface = if (medium) Tokens.Type.medium else Tokens.Type.regular
        fontFeatureSettings = Tokens.Type.TABULAR
        includeFontPadding = true
        if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
    }

    /** [icon] tinted [color]. */
    fun drawable(ctx: Context, icon: Icon, color: Int, sizeDp: Int = Tokens.Size.ICON): Drawable {
        val d = ctx.getDrawable(icon.res)!!.mutate()
        d.setTint(color)
        d.setBounds(0, 0, ctx.dp(sizeDp), ctx.dp(sizeDp))
        return d
    }

    /** An icon view [sizeDp] square. Decorative unless [description] is given. */
    fun icon(ctx: Context, icon: Icon, color: Int, sizeDp: Int = Tokens.Size.ICON, description: String? = null): ImageView = ImageView(ctx).apply {
        setImageDrawable(drawable(ctx, icon, color, sizeDp))
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = ViewGroup.LayoutParams(ctx.dp(sizeDp), ctx.dp(sizeDp))
        if (description != null) contentDescription = description else importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * The one disabled look of every button in the app (kit and older screens): a flat [Tokens.Scheme.surface3] fill and a 1.5 dp
     * [Tokens.Scheme.muted] outline (at least 3:1 against the card, see WidgetsTest), [radiusPx] corners. The label goes muted too.
     */
    fun disabledShape(ctx: Context, radiusPx: Float): GradientDrawable {
        val s = Tokens.of(ctx)
        return shape(s.surface3, radiusPx, s.muted, ctx.dp(1.5))
    }
}

/**
 * Lays its children out left to right and starts a new line when the next child does not fit (the chips above a chart).
 * [gapPx] is the space between children on a line, [lineGapPx] between lines.
 */
class FlowLayout(ctx: Context, private val gapPx: Int = ctx.dp(8), private val lineGapPx: Int = 0) : ViewGroup(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val unbounded = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
        var x = 0; var y = 0; var lineH = 0; var widest = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i); if (c.visibility == GONE) continue
            measureChild(c, MeasureSpec.makeMeasureSpec(if (unbounded) 0 else maxW, if (unbounded) MeasureSpec.UNSPECIFIED else MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (x > 0 && !unbounded && x + gapPx + c.measuredWidth > maxW) { y += lineH + lineGapPx; x = 0; lineH = 0 }
            x += (if (x > 0) gapPx else 0) + c.measuredWidth
            lineH = max(lineH, c.measuredHeight); widest = max(widest, x)
        }
        val w = if (unbounded) widest + paddingLeft + paddingRight else MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize(y + lineH + paddingTop + paddingBottom, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l - paddingLeft - paddingRight
        var x = 0; var y = 0; var lineH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i); if (c.visibility == GONE) continue
            if (x > 0 && x + gapPx + c.measuredWidth > maxW) { y += lineH + lineGapPx; x = 0; lineH = 0 }
            if (x > 0) x += gapPx
            c.layout(paddingLeft + x, paddingTop + y, paddingLeft + x + c.measuredWidth, paddingTop + y + c.measuredHeight)
            x += c.measuredWidth; lineH = max(lineH, c.measuredHeight)
        }
    }
}
