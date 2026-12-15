package app.roomeq.android.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import app.roomeq.android.engine.Side
import app.roomeq.android.ui.kit.Tokens

/**
 * Colours of the light and dark theme (the theme follows the system's dark mode), by the names the screens use. Every value comes from
 * the design tokens ([Tokens], ui/kit/Tokens.kt); only the per-kind chart palettes (spots, sides, curve slots) and a few tints are set
 * here, and they are chosen to pass the same contrast and distinctness tests.
 */
class Pal(val dark: Boolean) {
    private val t = Tokens.of(dark)
    val bg = t.bg
    val card = t.surface
    val stroke = t.border
    val text = t.ink
    val text2 = t.muted
    val accent = t.accent
    val onAccent = t.onAccent
    val headerBg = t.surface2
    val stripe = t.surface2
    val selBg = t.accentContainer
    val infoBg = t.surface2
    val infoFg = t.ink
    val infoLine = t.border
    val warnBg = t.warnContainer
    val warnFg = t.warn
    val warnLine = t.warn
    val errBg = t.dangerContainer
    val errFg = t.danger
    val errLine = t.danger
    val okBg = t.surface2
    val okFg = t.ok
    val okLine = t.ok
    /** Plot colours. */
    val plotBg = t.surface
    val grid = t.border
    val ink = t.seriesMeasured
    /** The measured line of a fit chart: ink (one meaning per colour: measured is always ink). */
    val measured = t.seriesMeasured
    val target = t.seriesTarget
    val goalFill = t.goalBand
    /** Inside the fitted range is not tinted; outside it is the hatch fill: over [plotBg] the two differ by at least 1.5:1 in both themes (see WidgetsTest). */
    val rangeFill = Color.TRANSPARENT
    val outsideFill = t.hatchFill
    val excludedFill = if (dark) Color.argb(90, 150, 150, 150) else Color.argb(70, 110, 110, 110)
    /** Hatch lines of the low-SNR zones (opaque, so they show on both fills). */
    val hatch = if (dark) Color.rgb(0xC9, 0xCE, 0xC9) else t.muted
    /**
     * Disabled button: fill, outline and label. The outline ([disabledFg], 1.5 dp) is at least 3:1 against [card] (the edge of a control, WCAG 1.4.11),
     * the label ([text2]) at least 4.5:1 on [disabledBg] (WCAG 1.4.3); grey outline and grey label, no accent, so it still reads as not active
     * (see WidgetsTest).
     */
    val disabledBg = t.surface3
    val disabledFg = t.muted
    /** Ripple highlight of a tappable row or button: a mid grey that reads on both themes (the lighter one for rows and bars, the stronger for buttons). */
    val ripple = Color.argb(50, 128, 128, 128)
    val rippleStrong = Color.argb(60, 128, 128, 128)
    /** The stripes of the zone outside the fit range (over its fill). */
    val hatchOutside = t.hatchLine
    /** Destructive button (delete): its outline and text, and the text on a red fill. */
    val danger = t.danger
    val onDanger = t.onDanger
    /**
     * Chart line colours: one named mapping per series kind, defined here and nowhere else (chart code never writes a colour).
     * Every colour is at least 3:1 against [plotBg] in both themes (WCAG 1.4.11, graphical objects; see ChartColorsTest).
     * Kinds that share a chart never share a colour (ChartColorsTest): Response = spots + [text2] (noise floor) + [ink] (combined),
     * Distortion = harmonics, Left/Right/Both = sides, Compression = [accent] + [limitLine], curve detail = [measured] + [target] + one curve colour.
     */
    private val spotColors = intArrayOf(
        if (dark) Color.rgb(90, 160, 230) else Color.rgb(31, 119, 180),    // blue
        if (dark) Color.rgb(255, 140, 40) else Color.rgb(200, 95, 0),      // orange
        if (dark) Color.rgb(80, 200, 80) else Color.rgb(44, 140, 44),      // green
        if (dark) Color.rgb(208, 178, 248) else Color.rgb(140, 95, 185),   // purple
        if (dark) Color.rgb(200, 140, 120) else Color.rgb(140, 86, 75),    // brown
        if (dark) Color.rgb(240, 130, 200) else Color.rgb(205, 60, 150),   // pink
    )
    /** The colour of the spot at zero-based position [index] (Spot 1 is 0). Past the sixth spot the colours repeat in the same order. */
    fun spot(index: Int): Int = spotColors[Math.floorMod(index, spotColors.size)]
    val spotCount get() = spotColors.size

    /** Harmonic lines of the distortion chart; the dashed limit of a harmonic uses the same colour. */
    val h2 = t.seriesH2                                                                // orange
    val h3 = t.seriesH3                                                                // blue
    val h45 = if (dark) Color.rgb(208, 178, 248) else Color.rgb(140, 95, 185)       // purple
    /** The harmonic colour for H[order]: 2, 3, and 4 or more (H4 and H5 share one line). */
    fun harmonic(order: Int): Int = when { order <= 2 -> h2; order == 3 -> h3; else -> h45 }

    /** The two sides on a chart that shows both at once (Results Left/Right/Both). */
    val left = if (dark) Color.rgb(60, 200, 190) else Color.rgb(0, 122, 122)        // teal
    val right = if (dark) Color.rgb(240, 110, 150) else Color.rgb(190, 40, 100)     // raspberry
    fun side(side: Side): Int = if (side == Side.L) left else right

    private val curveColors = intArrayOf(
        if (dark) Color.rgb(90, 160, 230) else Color.rgb(31, 119, 180),    // blue
        if (dark) Color.rgb(255, 140, 40) else Color.rgb(200, 95, 0),      // orange
        if (dark) Color.rgb(208, 178, 248) else Color.rgb(140, 95, 185),   // purple
        if (dark) Color.rgb(240, 110, 150) else Color.rgb(190, 40, 100),   // raspberry
        if (dark) Color.rgb(80, 200, 80) else Color.rgb(44, 140, 44),      // green (teal is the predicted line and the goal band)
        if (dark) Color.rgb(200, 140, 120) else Color.rgb(140, 86, 75),    // brown
        if (dark) Color.rgb(235, 190, 60) else Color.rgb(150, 105, 0),     // gold
    )
    /** The colour of a curve by its stable slot (see [CurveSlots]); never teal (the goal band) or grey and ink (the target and the measured trace). */
    fun curve(slot: Int): Int = curveColors[Math.floorMod(slot, curveColors.size)]
    val curveSlotCount get() = curveColors.size
    /** The dashed limit line of the compression chart (the warning amber). */
    val limitLine = t.warn

    /** Every colour a chart line can have, by name (the contrast and distinctness tests walk this). */
    fun chartLines(): Map<String, Int> = buildMap {
        for (i in 0 until spotCount) put("Spot ${i + 1}", spot(i))
        put("H2", h2); put("H3", h3); put("H4 and H5", h45)
        put("Left", left); put("Right", right)
        for (i in 0 until curveSlotCount) put("Curve slot ${i + 1}", curve(i))
        put("Combined (ink)", ink); put("Noise floor (text2)", text2); put("Measured", measured); put("Target", target)
        put("Compression difference (accent)", accent); put("Compression limit", limitLine)
    }
    val red = t.danger

    companion object {
        fun isDark(ctx: Context) = Tokens.isDark(ctx)
        fun of(ctx: Context) = Pal(isDark(ctx))
    }
}

enum class Tone { NEUTRAL, INFO, OK, WARN, ERROR }

fun Context.dp(v: Number): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
fun Context.dpF(v: Number): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics)
fun Context.spF(v: Number): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v.toFloat(), resources.displayMetrics)

fun rounded(color: Int, radiusPx: Float, strokeColor: Int? = null, strokePx: Int = 0) = GradientDrawable().apply {
    setColor(color); cornerRadius = radiusPx
    if (strokeColor != null && strokePx > 0) setStroke(strokePx, strokeColor)
}

/** Background, text and line colours of a tone. */
fun Pal.tone(t: Tone): Triple<Int, Int, Int> = when (t) {
    Tone.NEUTRAL -> Triple(card, text, stroke)
    Tone.INFO -> Triple(infoBg, infoFg, infoLine)
    Tone.OK -> Triple(okBg, okFg, okLine)
    Tone.WARN -> Triple(warnBg, warnFg, warnLine)
    Tone.ERROR -> Triple(errBg, errFg, errLine)
}

/** "Warning: text" with the first word bold. */
fun toneText(t: Tone, text: String): CharSequence {
    val lead = when (t) { Tone.WARN -> "Warning"; Tone.ERROR -> "Error"; Tone.OK -> "OK"; Tone.INFO -> "Note"; Tone.NEUTRAL -> null } ?: return text
    if (text.startsWith(lead)) return SpannableStringBuilder(text).apply { setSpan(StyleSpan(Typeface.BOLD), 0, lead.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
    return SpannableStringBuilder("$lead: $text").apply { setSpan(StyleSpan(Typeface.BOLD), 0, lead.length + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
}

/** A titled card (Material-style section). [body] is where its content goes; a collapsible one hides it until tapped. */
class Section(ctx: Context, pal: Pal, title: String, val collapsible: Boolean = false, expanded: Boolean = true, subtitle: String? = null) : LinearLayout(ctx) {
    val body = LinearLayout(ctx).apply { orientation = VERTICAL }
    private val chevron: TextView?
    var expanded: Boolean = expanded
        set(v) { field = v; body.visibility = if (v) View.VISIBLE else View.GONE; chevron?.text = if (v) "Hide" else "Show" }

    init {
        orientation = VERTICAL
        background = rounded(pal.card, ctx.dpF(12), pal.stroke, ctx.dp(1))
        val pad = ctx.dp(14)
        setPadding(pad, ctx.dp(if (collapsible) 4 else 12), pad, ctx.dp(14))
        val head = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = if (collapsible) ctx.dp(48) else 0 }
        val titles = LinearLayout(ctx).apply { orientation = VERTICAL }
        titles.addView(TextView(ctx).apply { text = title; textSize = 18f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) })
        if (subtitle != null) titles.addView(TextView(ctx).apply { text = subtitle; textSize = 12f; setTextColor(pal.text2) })
        head.addView(titles, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        chevron = if (collapsible) TextView(ctx).apply { textSize = 14f; setTextColor(pal.accent); setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER; minWidth = ctx.dp(56) } else null
        chevron?.let { head.addView(it, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ctx.dp(48))) }
        if (collapsible) { head.isClickable = true; head.setOnClickListener { this.expanded = !this.expanded } }
        addView(head)
        addView(body, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(if (collapsible) 4 else 8) })
        this.expanded = expanded
    }
}

/** The pinned status banner: neutral, warning (amber) or error (red), plain text. */
class BannerView(ctx: Context, private val pal: Pal) : TextView(ctx) {
    var tone: Tone = Tone.NEUTRAL; private set

    init { textSize = 14f; setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10)); set("", Tone.NEUTRAL) }

    /** The banner sits in the pinned area above the scrolling column, so showing it moves the column down; it never overlays it. */
    fun set(msg: CharSequence, t: Tone = Tone.NEUTRAL) {
        tone = t
        val (bg, fg, line) = pal.tone(t)
        background = rounded(bg, context.dpF(10), line, context.dp(1))
        setTextColor(fg)
        text = if (t == Tone.WARN || t == Tone.ERROR) toneText(t, msg.toString()) else msg
        visibility = if (msg.isEmpty()) View.GONE else View.VISIBLE
    }
}

/**
 * A table with a header row (column names with units), striped rows and right-aligned number columns.
 * Column widths: every column is at least as wide as its widest single word (so no word is ever split), and the room that is
 * left goes to the columns whose text would otherwise wrap, so headers wrap at spaces ("Frequency / (Hz)").
 */
class TableView(ctx: Context, private val pal: Pal) : LinearLayout(ctx) {
    private var cols = 0
    private val cells = ArrayList<List<TextView>>()
    private var headerText: List<String> = emptyList()   // the headers with their units glued on
    /** > 0: the first column (row labels) gets enough width that no label needs more lines than this, if the screen allows. */
    private var maxFirstColLines = 0

    init { orientation = VERTICAL }

    /** [numeric] marks the columns aligned right (numbers). [highlight] rows are bold on a tinted background (the chosen option). */
    fun set(headers: List<String>, rows: List<List<String>>, numeric: Set<Int> = emptySet(), highlight: Set<Int> = emptySet(), empty: String = "Nothing yet.", onRow: ((Int) -> Unit)? = null, rowColors: Map<Int, Int> = emptyMap(), maxFirstColLines: Int = 0, rowBg: Map<Int, Int> = emptyMap()) {
        removeAllViews(); cells.clear(); cols = headers.size; this.maxFirstColLines = maxFirstColLines
        addRow(headers, header = true, numeric = numeric, bg = pal.headerBg, bold = true)
        headerText = headers.map { Fmt.glue(it) }
        if (rows.isEmpty()) {
            addView(cell(empty, false, false, false).apply { setTextColor(pal.text2) })
            return
        }
        rows.forEachIndexed { i, r ->
            val bg = rowBg[i] ?: when { i in highlight -> pal.selBg; i % 2 == 1 -> pal.stripe; else -> pal.card }
            addRow(r, header = false, numeric = numeric, bg = bg, bold = i in highlight, onClick = onRow?.let { f -> { f(i) } }, firstColor = rowColors[i])
        }
    }

    /** [firstColor]: the row's line color on a chart; a colored bullet before the first cell shows which line the row is. */
    private fun addRow(texts: List<String>, header: Boolean, numeric: Set<Int>, bg: Int, bold: Boolean, onClick: (() -> Unit)? = null, firstColor: Int? = null) {
        val row = LinearLayout(context).apply { orientation = HORIZONTAL; setBackgroundColor(bg) }
        if (onClick != null) {
            row.minimumHeight = context.dp(44); row.gravity = Gravity.CENTER_VERTICAL; row.isClickable = true
            row.foreground = RippleDrawable(ColorStateList.valueOf(pal.rippleStrong), null, ColorDrawable(Color.WHITE))
            row.setOnClickListener { onClick() }
        }
        val list = texts.mapIndexed { c, t ->
            cell(t, header, c in numeric, bold).also {
                if (c == 0 && firstColor != null) it.text = SpannableStringBuilder("●\u00A0${it.text}").apply {
                    setSpan(android.text.style.ForegroundColorSpan(firstColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                row.addView(it, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
        cells += list
        addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun cell(raw: String, header: Boolean, right: Boolean, bold: Boolean) = TextView(context).apply {
        val t = Fmt.glue(raw)
        text = t
        textSize = if (header) 12f else 14f
        setTextColor(if (header) pal.text2 else pal.text)
        if (bold || header) setTypeface(typeface, Typeface.BOLD)
        gravity = (if (right) Gravity.END else Gravity.START) or (if (header) Gravity.BOTTOM else Gravity.CENTER_VERTICAL)
        val h = context.dp(8); setPadding(h, context.dp(if (header) 6 else 6), h, context.dp(6))   // 8 dp each side: 16 dp between columns
    }

    /** Number of lines [text] needs in a column [w] px wide (greedy wrap at spaces and newlines; a non-breaking space never breaks). */
    private fun linesAt(tv: TextView, text: String, w: Float): Int {
        val space = tv.paint.measureText(" "); var n = 0
        for (para in text.split('\n')) {
            var x = 0f; var lines = 1
            for (word in para.split(' ')) {
                val ww = tv.paint.measureText(word)
                if (x > 0f && x + space + ww > w) { lines++; x = ww } else x += (if (x > 0f) space else 0f) + ww
            }
            n += lines
        }
        return n
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(widthMeasureSpec)
        if (cols > 0 && avail > 0 && cells.isNotEmpty()) {
            // minimum = the longest unbreakable chunk (a number with its unit, "EQ (dB)"); preferred = everything on one line.
            // When the glued minimums do not fit the screen, header units may break off ("Signal / (dBFS)") as a last resort.
            val glued = cells.mapIndexed { ri, r -> r.mapIndexed { c, tv -> if (ri == 0) headerText[c] else tv.text.toString() } }
            fun minWidths(texts: List<List<String>>): FloatArray {
                val m = FloatArray(cols)
                for ((ri, r) in cells.withIndex()) r.forEachIndexed { c, tv ->
                    val pad = (tv.paddingLeft + tv.paddingRight).toFloat() + 1f
                    m[c] = maxOf(m[c], (texts[ri][c].split(' ', '\n').maxOfOrNull { tv.paint.measureText(it) } ?: 0f) + pad)
                }
                return m
            }
            val unglued = glued.mapIndexed { ri, r -> if (ri == 0) r.map { it.replace('\u00A0', ' ') } else r }
            // when even the narrowest layout (header units broken off) does not fit, the cells give up half of their side padding
            // before any column is squeezed below its longest unbreakable chunk (\"3 (excluded)\", \"None\"), which would break words mid-way.
            fun setCellPad(dp: Int) { val px = context.dp(dp); cells.forEach { r -> r.forEach { tv -> tv.setPadding(px, tv.paddingTop, px, tv.paddingBottom) } } }
            setCellPad(8)
            if (minWidths(unglued).sum() > avail) setCellPad(4)
            val soft = minWidths(glued)
            val useGlue = soft.sum() <= avail
            val texts = if (useGlue) glued else unglued
            val minW = if (useGlue) soft else minWidths(unglued)
            val prefW = FloatArray(cols)
            for ((ri, r) in cells.withIndex()) r.forEachIndexed { c, tv ->
                prefW[c] = maxOf(prefW[c], (glued[ri][c].split('\n').maxOfOrNull { tv.paint.measureText(it) } ?: 0f) + tv.paddingLeft + tv.paddingRight + 1f)
            }
            val w = minW.copyOf()
            var room = avail - w.sum()
            if (room < 0) for (c in 0 until cols) w[c] = minW[c] * avail / minW.sum()
            else {
                fun lines(c: Int, x: Float): Int = cells.indices.maxOf { ri -> linesAt(cells[ri][c], texts[ri][c], x - cells[ri][c].paddingLeft - cells[ri][c].paddingRight - 1f) }
                // give room to the column that wraps most, in the smallest step that saves it a line (no column is left with a 3-line cell while another has spare room)
                if (maxFirstColLines > 0) {
                    var x = w[0]
                    while (x < prefW[0] && lines(0, x) > maxFirstColLines) x += 2f
                    x = minOf(x, prefW[0])
                    if (x - w[0] <= room) { room -= x - w[0]; w[0] = x }
                }
                val blocked = BooleanArray(cols)
                while (true) {
                    val c = (0 until cols).filter { !blocked[it] && w[it] < prefW[it] }.maxByOrNull { lines(it, w[it]) } ?: break
                    val now = lines(c, w[c])
                    if (now <= 1) break
                    var x = w[c]; while (x < prefW[c] && lines(c, x) >= now) x += 2f
                    x = minOf(x, prefW[c])
                    if (x - w[c] <= room) { room -= x - w[c]; w[c] = x } else blocked[c] = true
                }
                // what is left: to the columns that still wrap, in proportion to what they lack
                val lack = FloatArray(cols) { maxOf(0f, prefW[it] - w[it]) }
                val lackSum = lack.sum()
                if (lackSum > 0f) { val give = minOf(room, lackSum); for (c in 0 until cols) w[c] += give * lack[c] / lackSum; room -= give }
                if (room > 0f) for (c in 0 until cols) w[c] += room * prefW[c] / prefW.sum()
            }
            for (r in cells) r.forEachIndexed { c, tv -> (tv.layoutParams as LayoutParams).width = w[c].toInt() }
            // a header keeps its unit glued unless its column is narrower than the glued "Name (unit)"
            cells[0].forEachIndexed { c, tv ->
                val want = if (w[c] + 0.5f < soft[c]) headerText[c].replace('\u00A0', ' ') else headerText[c]
                if (tv.text.toString() != want) tv.text = want
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Label on the left, value on the right; [set] replaces the rows. */
class KvList(ctx: Context, private val pal: Pal) : LinearLayout(ctx) {
    init { orientation = VERTICAL }

    /** [labelWeight] < 1 gives the value column more room (long values such as a fit name). */
    fun set(rows: List<Pair<String, String>>, labelWeight: Float = 1f) {
        removeAllViews()
        rows.forEach { (k, v) ->
            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL; setPadding(0, context.dp(3), 0, context.dp(3))
                addView(TextView(context).apply { text = Fmt.glue(k); textSize = 14f; setTextColor(pal.text2) }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, labelWeight))
                addView(TextView(context).apply {
                    text = v; textSize = 14f; setTextColor(pal.text); gravity = Gravity.END; setTextIsSelectable(true)
                    setPadding(context.dp(12), 0, 0, 0)
                }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f))
            })
        }
        visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
    }
}

/** Separate callouts (warnings, errors, notes), one box each; [set] replaces them, an empty list hides the group. */
class Callouts(ctx: Context, private val pal: Pal) : LinearLayout(ctx) {
    init { orientation = VERTICAL; visibility = View.GONE }

    fun set(items: List<Pair<Tone, String>>) {
        removeAllViews()
        items.forEachIndexed { i, (t, s) -> addView(callout(context, pal, t, s), LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) topMargin = context.dp(8) }) }
        visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    companion object {
        /** [plain]: [s] is shown as it is (no "OK:" / "Warning:" lead), for a line that carries its own mark such as "\u2713 ...". */
        fun callout(ctx: Context, pal: Pal, t: Tone, s: String, plain: Boolean = false) = TextView(ctx).apply {
            val (bg, fg, line) = pal.tone(t)
            background = rounded(bg, ctx.dpF(8), line, ctx.dp(1))
            setTextColor(fg); textSize = 14f; text = if (plain) s else toneText(t, s); setTextIsSelectable(true)
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        }
    }
}

/** Full-width buttons: primary (filled) or secondary (outlined); at least 48 dp tall. */
object Buttons {
    /** Destructive action (delete): red text on a red outline, never filled (a destructive action is never the default); use with a confirm that says it cannot be undone. */
    fun danger(b: Button, pal: Pal) {
        style(b, pal, false)
        b.setTypeface(b.typeface, Typeface.BOLD)
        stateful(b, pal, rounded(pal.card, b.context.dpF(10), pal.danger, b.context.dp(2)), pal.danger)
    }

    fun style(b: Button, pal: Pal, primary: Boolean) {
        val ctx = b.context
        b.isAllCaps = false; b.textSize = 15f; b.minHeight = ctx.dp(48); b.minimumHeight = ctx.dp(48)
        b.stateListAnimator = null
        b.setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
        val content = if (primary) rounded(pal.accent, ctx.dpF(10)) else rounded(pal.card, ctx.dpF(10), pal.accent, ctx.dp(1))
        b.background = RippleDrawable(ColorStateList.valueOf(pal.rippleStrong), content, null)
        b.setTextColor(if (primary) pal.onAccent else pal.accent)
        b.setTypeface(Typeface.DEFAULT, if (primary) Typeface.BOLD else Typeface.NORMAL)   // a quiet button reused from a filled one drops the bold too
        stateful(b, pal, content, if (primary) pal.onAccent else pal.accent)
    }

    /** A button in [color] (a chart line's color): selected = filled with it, otherwise outlined with it; text readable on either. */
    fun colored(b: Button, pal: Pal, selected: Boolean, color: Int) {
        style(b, pal, selected)
        val ctx = b.context
        val content = if (selected) rounded(color, ctx.dpF(10)) else rounded(pal.card, ctx.dpF(10), color, ctx.dp(2))
        val fg = if (selected) (if (contrast(Color.WHITE, color) >= contrast(Color.BLACK, color)) Color.WHITE else Color.BLACK) else pal.text
        stateful(b, pal, content, fg)
    }

    private fun lin(v: Int): Double = (v / 255.0).let { if (it <= 0.03928) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
    private fun lum(c: Int): Double = 0.2126 * lin(Color.red(c)) + 0.7152 * lin(Color.green(c)) + 0.0722 * lin(Color.blue(c))
    fun contrast(a: Int, b: Int): Double { val x = lum(a); val y = lum(b); return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05) }

    /** Enabled look = [content] and [fg]; disabled look = flat [Pal.disabledBg], a 1.5 dp [Pal.disabledFg] outline and [Pal.text2] text (no transparency tricks). */
    private fun stateful(b: Button, pal: Pal, content: android.graphics.drawable.Drawable, fg: Int) {
        val ctx = b.context
        val states = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), rounded(pal.disabledBg, ctx.dpF(10), pal.disabledFg, ctx.dp(1.5)))
            addState(intArrayOf(), content)
        }
        b.background = RippleDrawable(ColorStateList.valueOf(pal.rippleStrong), states, null)
        b.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(pal.text2, fg)))
    }
}

/** A list of tappable choices, one selected (radio buttons); each row has a name and a second line. */
class ChoiceList(ctx: Context, private val pal: Pal) : LinearLayout(ctx) {
    class Item(val key: String, val title: String, val sub: String)

    init { orientation = VERTICAL }

    fun set(items: List<Item>, selected: String, onSelect: (String) -> Unit) {
        removeAllViews()
        items.forEachIndexed { i, item ->
            val on = item.key == selected
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = context.dp(56)
                setPadding(context.dp(8), context.dp(8), context.dp(12), context.dp(8)); isClickable = true
                background = RippleDrawable(ColorStateList.valueOf(pal.ripple), rounded(if (on) pal.selBg else pal.card, context.dpF(10), if (on) pal.accent else pal.stroke, context.dp(if (on) 2 else 1)), null)
                setOnClickListener { onSelect(item.key) }
            }
            row.addView(RadioButton(context).apply {
                isChecked = on; isClickable = false; isFocusable = false; buttonTintList = ColorStateList.valueOf(if (on) pal.accent else pal.text2)
                jumpDrawablesToCurrentState()
            })
            row.addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(TextView(context).apply { text = item.title; textSize = 15f; setTextColor(pal.text); setTypeface(typeface, Typeface.BOLD) })
                addView(TextView(context).apply { text = item.sub; textSize = 14f; setTextColor(pal.text2) })
            }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) topMargin = context.dp(8) })
        }
    }
}
