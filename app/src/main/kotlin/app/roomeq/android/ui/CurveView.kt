package app.roomeq.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import app.roomeq.android.ui.kit.ChartReadout
import app.roomeq.android.ui.kit.Tokens
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/**
 * Frequency-response graph: a title, a log frequency axis 20 Hz-20 kHz with gridlines at 20, 50, 100, 200, 500, 1k, 2k, 5k,
 * 10k and 20k, a level axis with gridlines every 5 or 10 dB, axis labels, and a legend with a colour key for every trace and
 * shading under the plot. The height follows the width: about 230 dp of plot plus the title, axes and legend.
 *
 * Without touch (TalkBack, switch access) the crosshair is placed with accessibility actions of the chart ("Read at 100 Hz", "Move
 * readout right", ...); the chart's content description is then the readout, kept up to date when the lines or the unit change.
 */
class CurveView(ctx: Context) : View(ctx) {
    class Series(val name: String, val f: DoubleArray, val db: DoubleArray, val color: Int, val width: Float = 2f, val dashed: Boolean = false)

    /** The goal band: [centerDb] (the target line) +- [halfWidthDb] over [f], shaded; [label] goes in the legend ("±1.5 dB goal"). */
    class Goal(val f: DoubleArray, val centerDb: DoubleArray, val halfWidthDb: Double, val label: String)

    /** A legend entry with no trace of its own (e.g. "Noise floor: dashed, colour of its spot"). */
    class Key(val label: String, val color: Int, val dashed: Boolean = false, val fill: Boolean = false, val colors: List<Int> = emptyList())

    private val pal = Pal.of(ctx)

    var series: List<Series> = emptyList()
        set(v) { field = v; describe(); requestLayout(); invalidate() }
    var goal: Goal? = null
        set(v) { field = v; requestLayout(); invalidate() }
    /** The range the fit corrected (Hz): lightly shaded; everything outside it is greyed out. Null = no shading. */
    var fitRange: Pair<Double, Double>? = null
        set(v) { field = v; requestLayout(); invalidate() }
    /** Legend names of the shaded range and the greyed rest, e.g. the distortion graph's "Judged range" (null = the fit range wording). */
    var rangeLabels: Pair<String, String>? = null
        set(v) { field = v; requestLayout(); invalidate() }
    var title: String = ""
        set(v) { field = v; describe(); requestLayout(); invalidate() }
    var yLabel: String = "Level (dB)"
        set(v) { field = v; describe(); invalidate() }
    /** Spans (Hz) the fit skipped for low SNR: hatched grey ("Excluded: low SNR" in the legend). */
    var excluded: List<Pair<Double, Double>> = emptyList()
        set(v) { field = v; requestLayout(); invalidate() }
    var extraKeys: List<Key> = emptyList()
        set(v) { field = v; requestLayout(); invalidate() }
    /** Shown in the middle of an empty graph. */
    var emptyText: String = "No data yet."
    /** Top of the level axis (dB): set it to 0 for an EQ-gain chart so 0 dB is the top line and the curve hangs below it. Null = fit the data. */
    var yMax: Double? = null
        set(v) { field = v; invalidate() }
    /** A level axis given by the caller (e.g. one range shared by the Left and Right charts, see [ChartRange.shared]); null = fit this chart's own data. Wins over [yMax]. */
    var yRange: ChartRange.Range? = null
        set(v) { field = v; invalidate() }
    /** False draws no legend (when several graphs share one legend, shown under the first). */
    var showLegend: Boolean = true
        set(v) { field = v; requestLayout(); invalidate() }
    /** Whose fit range / goal band these are (\"Fit 2\"); added to the legend text so a graph with several fits says which one it shows. */
    var rangeOwner: String? = null
        set(v) { field = v; requestLayout(); invalidate() }
    /** The redesign's look (kit charts, see ui/kit/ChartKit): no frame or plot fill, faint labels, units at the top, the outside of the fit range hatched. */
    var compact: Boolean = false
        set(v) { field = v; requestLayout(); invalidate() }
    /** A tap on the plot puts a crosshair there and reads out each named line at that frequency; a tap on it again, or outside the plot, clears it. */
    var crosshairEnabled: Boolean = true
        set(v) { field = v; describe() }
    /** Where the crosshair is (Hz); null = none. Set by a tap, by an accessibility action, or in code. */
    var crosshairHz: Double? = null
        set(v) { field = v; describe(); invalidate() }
    /** The level unit for the readout (\"dB\", \"%\"); null = the unit in brackets at the end of [yLabel]. */
    var yUnit: String? = null
        set(v) { field = v; describe() }

    companion object {
        /** A series is drawn [Series.width] * LINE_SCALE dp wide. */
        const val LINE_SCALE = 0.75f
        /** Where the "Read at" accessibility actions put the crosshair (Hz). */
        val READ_AT_HZ = listOf(50.0, 100.0, 1000.0, 10000.0)
        /** Ids of the chart's accessibility actions (above the framework's 0x01xxxxxx and below the app's 0x7fxxxxxx resource ids). */
        private const val ACTION_BASE = 1 shl 28
        private const val ACTION_LEFT = ACTION_BASE + 0x10
        private const val ACTION_RIGHT = ACTION_BASE + 0x11
        private const val ACTION_CLEAR = ACTION_BASE + 0x12
    }

    private val d = ctx.resources.displayMetrics.density
    private fun px(dp: Float) = dp * d
    private val plotH = px(230f)
    /** Room for the rotated axis title and the widest level label ("-100"); at least 52 dp. */
    private val leftW get() = max(px(52f), px(26f) + tickP.measureText("-100"))
    private val rightW = px(16f)

    private val titleP = Paint().apply { isAntiAlias = true; textSize = ctx.spF(16); typeface = Typeface.DEFAULT_BOLD; color = pal.text }
    private val tickP = Paint().apply { isAntiAlias = true; textSize = ctx.spF(12); color = pal.text2 }
    private val axisP = Paint().apply { isAntiAlias = true; textSize = ctx.spF(12); color = pal.text2; typeface = Typeface.DEFAULT_BOLD }
    private val legP = Paint().apply { isAntiAlias = true; textSize = ctx.spF(12); color = pal.text }
    private val gridP = Paint().apply { color = pal.grid; strokeWidth = px(1f) }
    private val frameP = Paint().apply { color = pal.text2; strokeWidth = px(1f); style = Paint.Style.STROKE }
    private val bgP = Paint().apply { color = pal.plotBg; style = Paint.Style.FILL }
    private val fillP = Paint().apply { style = Paint.Style.FILL }
    private val hatchP = Paint().apply { color = pal.hatch; strokeWidth = px(1.5f); isAntiAlias = true; style = Paint.Style.STROKE }
    private val hatchOutP = Paint().apply { color = pal.hatchOutside; strokeWidth = px(1f); isAntiAlias = true; style = Paint.Style.STROKE }
    private val line = Paint().apply { style = Paint.Style.STROKE; isAntiAlias = true; strokeJoin = Paint.Join.ROUND }
    private val fMin = 20.0; private val fMax = 20_000.0
    private val ticks = listOf(20.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0, 20000.0)

    private class Item(val label: String, val color: Int, val dashed: Boolean, val kind: Int, val width: Float, val colors: List<Int> = emptyList())   // kind 0 line, 1 fill, 2 hatch (excluded), 3 tint (inside), 4 tint + light hatch (outside)

    private fun items(): List<Item> = if (!showLegend) emptyList() else buildList {
        for (s in series) if (s.name.isNotEmpty()) add(Item(s.name, s.color, s.dashed, 0, s.width))
        goal?.let { add(Item(it.label, pal.goalFill, false, 1, 0f)) }
        if (fitRange != null) {
            val who = rangeOwner?.let { " ($it)" } ?: ""
            if (!compact) add(Item(rangeLabels?.first ?: "Inside the fit range$who", pal.rangeFill, false, 3, 0f))   // the kit look does not tint the inside
            add(Item(rangeLabels?.second ?: "Outside the fit range$who", pal.outsideFill, false, 4, 0f))
        }
        if (excluded.isNotEmpty()) add(Item("Excluded: low SNR", pal.excludedFill, false, 2, 0f))
        for (k in extraKeys) add(Item(k.label, k.color, k.dashed, if (k.fill) 1 else 0, 2f, k.colors))
    }

    private val swatchW get() = px(22f)
    private val legRowH get() = px(20f)

    /** Rows of legend items that fit [w]. */
    private fun legendRows(w: Float): List<List<Item>> {
        val rows = ArrayList<MutableList<Item>>(); var x = 0f
        for (it in items()) {
            val iw = swatchW + px(6f) + legP.measureText(it.label) + px(14f)
            if (rows.isEmpty() || (x + iw > w && rows.last().isNotEmpty())) { rows += mutableListOf<Item>(); x = 0f }
            rows.last() += it; x += iw
        }
        return rows
    }

    private val titleH get() = if (title.isEmpty()) 0f else px(26f)
    private val belowH get() = px(40f)   // tick labels + x axis label

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec).takeIf { it > 0 } ?: px(360f).toInt()
        val legend = legendRows(w.toFloat()).size * legRowH + (if (items().isEmpty()) 0f else px(6f))
        if (compact) { setMeasuredDimension(w, ceil(titleH + kitHeadH + kitPlotH + kitBelowH + legend).toInt()); return }
        setMeasuredDimension(w, ceil(titleH + px(4f) + plotH + belowH + legend).toInt())
    }

    override fun onDraw(c: Canvas) {
        if (compact) { drawKit(c); return }
        val left = leftW; val top = titleH + px(4f); val w = width - left - rightW; val h = plotH
        if (w <= 0) return
        if (title.isNotEmpty()) c.drawText(title, 0f, px(18f), titleP)
        c.drawRect(left, top, left + w, top + h, bgP)

        val own = ChartRange.of(series, goal, yMax)
        val empty = own.empty
        val range = yRange ?: own
        val lo = range.lo; val hi = range.hi; val step = range.step
        fun x(f: Double) = left + (w * ln(f / fMin) / ln(fMax / fMin)).toFloat()
        fun y(v: Double) = top + (h * (hi - v) / (hi - lo)).toFloat()

        // shading under everything
        fitRange?.let { (a, b) ->
            if (a.isFinite() && b.isFinite() && b > a) {
                val xa = x(a.coerceIn(fMin, fMax)); val xb = x(b.coerceIn(fMin, fMax))
                fillP.color = pal.rangeFill; c.drawRect(xa, top, xb, top + h, fillP)
                fillP.color = pal.outsideFill
                if (xa > left) { c.drawRect(left, top, xa, top + h, fillP); hatch(c, left, top, xa, top + h, hatchOutP, px(9f)) }
                if (xb < left + w) { c.drawRect(xb, top, left + w, top + h, fillP); hatch(c, xb, top, left + w, top + h, hatchOutP, px(9f)) }
            }
        }
        for ((a, b) in excluded) {
            if (!(b >= a) || b < fMin || a > fMax) continue
            val xa = x(a.coerceIn(fMin, fMax)); val xb = max(x(b.coerceIn(fMin, fMax)), xa + px(4f))
            fillP.color = pal.excludedFill; c.drawRect(xa, top, xb, top + h, fillP)
            hatch(c, xa, top, xb, top + h)
        }
        // grid and tick labels
        var v = lo
        while (v <= hi + 1e-9) {
            c.drawLine(left, y(v), left + w, y(v), gridP)
            val t = Fmt.plain(if (v == 0.0) 0.0 else v); c.drawText(t, left - px(6f) - tickP.measureText(t), y(v) + tickP.textSize * 0.35f, tickP)   // ASCII minus, like all app text
            v += step
        }
        var lastEnd = -1f
        for (f in ticks) {
            c.drawLine(x(f), top, x(f), top + h, gridP)
            val t = Fmt.hzTick(f)
            val tw = tickP.measureText(t)
            val tx = (x(f) - tw / 2).coerceAtMost(width - tw)
            if (tx < lastEnd + px(3f)) continue   // never let two labels touch
            c.drawText(t, tx, top + h + px(15f), tickP); lastEnd = tx + tw
        }
        c.drawRect(left, top, left + w, top + h, frameP)
        // axis labels
        val xl = "Frequency (Hz)"
        c.drawText(xl, left + (w - axisP.measureText(xl)) / 2, top + h + px(33f), axisP)
        c.save(); c.rotate(-90f, px(12f), top + h / 2)
        c.drawText(yLabel, px(12f) - axisP.measureText(yLabel) / 2, top + h / 2, axisP)
        c.restore()

        // goal band
        goal?.let { g ->
            val p = Path(); var n = 0
            for (i in g.f.indices) {
                if (g.f[i] !in fMin..fMax || !g.centerDb[i].isFinite()) continue
                val xx = x(g.f[i]); val yy = y((g.centerDb[i] + g.halfWidthDb).coerceIn(lo, hi))
                if (n == 0) p.moveTo(xx, yy) else p.lineTo(xx, yy); n++
            }
            for (i in g.f.indices.reversed()) {
                if (g.f[i] !in fMin..fMax || !g.centerDb[i].isFinite()) continue
                p.lineTo(x(g.f[i]), y((g.centerDb[i] - g.halfWidthDb).coerceIn(lo, hi)))
            }
            if (n > 1) { p.close(); fillP.color = pal.goalFill; c.drawPath(p, fillP) }
        }
        // traces
        c.save(); c.clipRect(left, top, left + w, top + h)
        for (s in series) {
            line.color = s.color; line.strokeWidth = px(s.width * LINE_SCALE)
            line.pathEffect = if (s.dashed) DashPathEffect(floatArrayOf(px(6f), px(4f)), 0f) else null
            val p = Path(); var started = false
            for (i in s.f.indices) {
                if (s.f[i] !in fMin..fMax || s.db[i] < -150 || !s.db[i].isFinite()) { started = false; continue }
                val xx = x(s.f[i]); val yy = y(s.db[i].coerceIn(lo - 5, hi + 5))
                if (!started) { p.moveTo(xx, yy); started = true } else p.lineTo(xx, yy)
            }
            c.drawPath(p, line)
        }
        c.restore()
        if (empty) { val tw = legP.measureText(emptyText); legP.color = pal.text2; c.drawText(emptyText, left + (w - tw) / 2, top + h / 2, legP); legP.color = pal.text }

        // legend
        drawLegend(c, top + h + belowH + px(6f), pal.text)
        plotAt(left, top, w, h, lo, hi)
        drawCrosshair(c)
    }

    /** The legend rows from [y] down, the labels in [textColor]. */
    private fun drawLegend(c: Canvas, y: Float, textColor: Int) {
        var ly = y
        for (row in legendRows(width.toFloat())) {
            var lx = 0f
            for (it in row) {
                val cy = ly + legRowH / 2
                when (it.kind) {
                    0 -> {
                        line.strokeWidth = px(max(3f, it.width * 1.3f))
                        if (it.colors.isNotEmpty()) {   // a key for lines in several colors: dashes in each color
                            val seg = swatchW / (it.colors.size * 2 - 1); line.pathEffect = null
                            it.colors.forEachIndexed { k, col -> line.color = col; c.drawLine(lx + seg * 2 * k, cy, lx + seg * (2 * k + 1), cy, line) }
                        } else {
                            line.color = it.color
                            line.pathEffect = if (it.dashed) DashPathEffect(floatArrayOf(px(5f), px(3f)), 0f) else null
                            c.drawLine(lx, cy, lx + swatchW, cy, line)
                        }
                    }
                    1 -> { fillP.color = it.color; c.drawRect(lx, cy - px(6f), lx + swatchW, cy + px(6f), fillP); c.drawRect(lx, cy - px(6f), lx + swatchW, cy + px(6f), frameP.apply { color = pal.grid }); frameP.color = pal.text2 }
                    // a tint is only visible over the plot background, so the swatch has one, and a frame that shows in both themes
                    3 -> swatch(c, lx, cy, it.color, hatched = false)
                    4 -> if (compact) kitSwatch(c, lx, cy) else swatch(c, lx, cy, it.color, hatched = false, light = true)
                    2 -> swatch(c, lx, cy, it.color, hatched = true)
                }
                legP.color = textColor; c.drawText(it.label, lx + swatchW + px(6f), cy + legP.textSize * 0.35f, legP); legP.color = pal.text
                lx += swatchW + px(6f) + legP.measureText(it.label) + px(14f)
            }
            ly += legRowH
        }
    }

    private fun swatch(c: Canvas, lx: Float, cy: Float, tint: Int, hatched: Boolean, light: Boolean = false) {
        val y0 = cy - px(6f); val y1 = cy + px(6f)
        fillP.color = pal.plotBg; c.drawRect(lx, y0, lx + swatchW, y1, fillP)
        fillP.color = tint; c.drawRect(lx, y0, lx + swatchW, y1, fillP)
        if (hatched) hatch(c, lx, y0, lx + swatchW, y1)
        if (light) hatch(c, lx, y0, lx + swatchW, y1, hatchOutP, px(5f))
        val old = frameP.color; frameP.color = pal.text2; c.drawRect(lx, y0, lx + swatchW, y1, frameP); frameP.color = old
    }

    private fun hatch(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, p: Paint = hatchP, step: Float = px(5f)) {
        c.save(); c.clipRect(x0, y0, x1, y1)
        val hh = y1 - y0; var hx = x0 - hh
        while (hx < x1) { c.drawLine(hx, y1, hx + hh, y0, p); hx += step }
        c.restore()
    }

    // ---------------------------------------------------------------- the kit look (compact) and the tap readout

    private val kit get() = Tokens.of(pal.dark)
    private val kitHeadH get() = px(26f)    // the axis titles above the plot
    private val kitPlotH get() = px(180f)
    private val kitBelowH get() = px(22f)   // the frequency labels
    private val kitTickP = Paint().apply { isAntiAlias = true; textSize = ctx.spF(12); fontFeatureSettings = "tnum" }
    private val kitGridP = Paint().apply { style = Paint.Style.STROKE }
    private val kitHatchP = Paint().apply { isAntiAlias = true; style = Paint.Style.STROKE; strokeWidth = px(3f) }
    private val kitDash = DashPathEffect(floatArrayOf(px(5f), px(4f)), 0f)
    private val kitPath = Path()

    /** The chart as the mockup draws it: hatch outside the fit range, light gridlines (0 a little heavier), faint labels, units on top. */
    private fun drawKit(c: Canvas) {
        val k = kit
        kitTickP.color = k.faint; kitGridP.color = k.border; kitHatchP.color = k.hatchLine
        val own = ChartRange.of(series, goal, yMax)
        val range = yRange ?: own
        val lo = range.lo; val hi = range.hi; val step = range.step
        var widest = 0f
        run { var v = lo; while (v <= hi + 1e-9) { widest = max(widest, kitTickP.measureText(Fmt.plain(if (v == 0.0) 0.0 else v))); v += step } }
        val left = max(px(34f), widest + px(8f)); val top = titleH + kitHeadH; val w = width - left - px(8f); val h = kitPlotH
        if (w <= 0) return
        if (title.isNotEmpty()) c.drawText(title, 0f, px(18f), titleP)
        fun x(f: Double) = left + (w * ln(f / fMin) / ln(fMax / fMin)).toFloat()
        fun y(v: Double) = top + (h * (hi - v) / (hi - lo)).toFloat()

        // units at the top corners
        c.drawText(yLabel, 0f, top - px(12f), kitTickP)
        val xl = "Frequency (Hz)"; c.drawText(xl, left + w - kitTickP.measureText(xl), top - px(12f), kitTickP)
        // outside the fit range: hatched
        fitRange?.let { (a, b) ->
            if (a.isFinite() && b.isFinite() && b > a) {
                val xa = x(a.coerceIn(fMin, fMax)); val xb = x(b.coerceIn(fMin, fMax))
                if (xa > left) kitHatch(c, left, top, xa, top + h)
                if (xb < left + w) kitHatch(c, xb, top, left + w, top + h)
            }
        }
        for ((a, b) in excluded) {
            if (!(b >= a) || b < fMin || a > fMax) continue
            val xa = x(a.coerceIn(fMin, fMax)); val xb = max(x(b.coerceIn(fMin, fMax)), xa + px(4f))
            fillP.color = pal.excludedFill; c.drawRect(xa, top, xb, top + h, fillP)
            hatch(c, xa, top, xb, top + h)
        }
        // grid and labels
        var lastEnd = -1f
        for ((i, f) in ticks.withIndex()) {
            kitGridP.strokeWidth = max(1f, px(0.7f)); c.drawLine(x(f), top, x(f), top + h, kitGridP)
            val t = Fmt.hzTick(f); val tw = kitTickP.measureText(t)
            val tx = when (i) { 0 -> x(f); ticks.size - 1 -> x(f) - tw; else -> x(f) - tw / 2 }
            if (tx < lastEnd + px(3f)) continue
            c.drawText(t, tx, top + h + px(16f), kitTickP); lastEnd = tx + tw
        }
        var v = lo
        while (v <= hi + 1e-9) {
            kitGridP.strokeWidth = if (v == 0.0) max(1f, px(1.1f)) else max(1f, px(0.7f))
            c.drawLine(left, y(v), left + w, y(v), kitGridP)
            val t = Fmt.plain(if (v == 0.0) 0.0 else v); c.drawText(t, left - px(5f) - kitTickP.measureText(t), y(v) + kitTickP.textSize * 0.35f, kitTickP)
            v += step
        }
        // goal band
        goal?.let { g ->
            val p = Path(); var n = 0
            for (i in g.f.indices) {
                if (g.f[i] !in fMin..fMax || !g.centerDb[i].isFinite()) continue
                val xx = x(g.f[i]); val yy = y((g.centerDb[i] + g.halfWidthDb).coerceIn(lo, hi))
                if (n == 0) p.moveTo(xx, yy) else p.lineTo(xx, yy); n++
            }
            for (i in g.f.indices.reversed()) {
                if (g.f[i] !in fMin..fMax || !g.centerDb[i].isFinite()) continue
                p.lineTo(x(g.f[i]), y((g.centerDb[i] - g.halfWidthDb).coerceIn(lo, hi)))
            }
            if (n > 1) { p.close(); fillP.color = k.goalBand; c.drawPath(p, fillP) }
        }
        // lines
        c.save(); c.clipRect(left, top - px(2f), left + w, top + h + px(2f))
        for (s in series) {
            line.color = s.color; line.strokeWidth = px(s.width * LINE_SCALE)
            line.pathEffect = if (s.dashed) kitDash else null
            val p = kitPath.apply { rewind() }; var started = false
            for (i in s.f.indices) {
                if (s.f[i] !in fMin..fMax || s.db[i] < -150 || !s.db[i].isFinite()) { started = false; continue }
                val xx = x(s.f[i]); val yy = y(s.db[i].coerceIn(lo, hi))
                if (!started) { p.moveTo(xx, yy); started = true } else p.lineTo(xx, yy)
            }
            c.drawPath(p, line)
        }
        c.restore()
        if (own.empty && yRange == null) { val tw = legP.measureText(emptyText); legP.color = k.muted; c.drawText(emptyText, left + (w - tw) / 2, top + h / 2, legP); legP.color = pal.text }
        drawLegend(c, top + h + kitBelowH, k.muted)
        plotAt(left, top, w, h, lo, hi)
        drawCrosshair(c)
    }

    /** The mockup's hatch: the hatch fill with 3 dp stripes at 45 degrees, 6 dp apart. */
    private fun kitHatch(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float) {
        fillP.color = kit.hatchFill; c.drawRect(x0, y0, x1, y1, fillP)
        kitHatchP.color = kit.hatchLine
        hatch(c, x0, y0, x1, y1, kitHatchP, px(6f) * 1.4142f)
    }

    private fun kitSwatch(c: Canvas, lx: Float, cy: Float) {
        val y0 = cy - px(6f); val y1 = cy + px(6f)
        kitHatch(c, lx, y0, lx + swatchW, y1)
        val old = frameP.color; frameP.color = kit.faint; c.drawRect(lx, y0, lx + swatchW, y1, frameP); frameP.color = old
    }

    // the plot as last drawn (for taps and the crosshair)
    private val plot = RectF(); private var plotLo = 0.0; private var plotHi = 1.0

    private fun plotAt(left: Float, top: Float, w: Float, h: Float, lo: Double, hi: Double) { plot.set(left, top, left + w, top + h); plotLo = lo; plotHi = hi }

    private fun xAt(f: Double) = plot.left + (plot.width() * ln(f / fMin) / ln(fMax / fMin)).toFloat()
    private fun yAt(v: Double) = plot.top + (plot.height() * (plotHi - v) / (plotHi - plotLo)).toFloat()

    private class Reading(val name: String, val color: Int, val value: Double, val text: String)

    /** The readings at the crosshair, worked out when the crosshair or the lines change, not per frame. */
    private var cacheHz = Double.NaN; private var cacheSeries: List<Series>? = null; private var cacheLabel: String? = null; private var cacheUnit: String? = null
    private var cacheRows: List<Reading> = emptyList()
    private fun readingsAt(hz: Double): List<Reading> {
        if (hz != cacheHz || series !== cacheSeries || yLabel !== cacheLabel || yUnit !== cacheUnit) {
            cacheRows = readings(hz); cacheHz = hz; cacheSeries = series; cacheLabel = yLabel; cacheUnit = yUnit
        }
        return cacheRows
    }

    /** Each named line's value at [hz] (at most 5 lines), skipping lines that have no value there and flat limit lines (their value is in their name). */
    private fun readings(hz: Double): List<Reading> = series.filter { it.name.isNotEmpty() && !(it.f.size == 2 && it.db.size == 2 && it.db[0] == it.db[1]) }.mapNotNull { s ->
        ChartReadout.valueAt(s.f, s.db, hz)?.let { Reading(s.name, s.color, it, ChartReadout.format(it, unit())) }
    }.take(5)

    private fun unit() = yUnit ?: ChartReadout.unitOf(yLabel)

    /** The readout in words (the crosshair's content description): "1.02 kHz: Average 3.4 dB, Target 1.0 dB". */
    fun readoutText(hz: Double): String =
        Fmt.hzU(hz) + ": " + readings(hz).joinToString(", ") { "${it.name} ${it.text}" }.ifEmpty { "no line here" }

    /** True when the crosshair can be placed (by a tap or an accessibility action). */
    private val readable get() = crosshairEnabled && series.isNotEmpty()

    /**
     * The content description: the readout while the crosshair is shown (worked out again whenever the lines, the label or the unit
     * change, so TalkBack never reads old values); without it, what the chart shows, so TalkBack stops on it and offers its actions.
     */
    private fun describe() {
        contentDescription = crosshairHz?.let { readoutText(it) } ?: if (readable) "${title.ifEmpty { "Graph" }}: $yLabel by frequency" else null
    }

    /** The gridline next to the crosshair, to the right ([dir] > 0) or the left; null at the end of the axis or with no crosshair. */
    private fun gridStep(dir: Int): Double? {
        val cur = crosshairHz ?: return null
        return if (dir > 0) ticks.firstOrNull { it > cur * (1 + 1e-9) } else ticks.lastOrNull { it < cur * (1 - 1e-9) }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (!readable) return
        READ_AT_HZ.forEachIndexed { i, hz -> info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_BASE + i, "Read at ${Fmt.hzU(hz)}")) }
        if (gridStep(-1) != null) info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_LEFT, "Move readout left"))
        if (gridStep(1) != null) info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_RIGHT, "Move readout right"))
        if (crosshairHz != null) info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_CLEAR, "Clear readout"))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (readable) {
            val hz = when (action) {
                in ACTION_BASE until ACTION_BASE + READ_AT_HZ.size -> READ_AT_HZ[action - ACTION_BASE]
                ACTION_LEFT -> gridStep(-1)
                ACTION_RIGHT -> gridStep(1)
                ACTION_CLEAR -> if (crosshairHz != null) { crosshairHz = null; announceForAccessibility("Readout cleared"); return true } else null
                else -> null
            }
            // the description changes with the crosshair, but TalkBack does not re-read a focused node on its own: say the readout
            if (hz != null) { crosshairHz = hz; announceForAccessibility(readoutText(hz)); return true }
        }
        return super.performAccessibilityAction(action, arguments)
    }

    private val crossP = Paint().apply { isAntiAlias = true; strokeWidth = px(1f); style = Paint.Style.STROKE }
    private val boxTextP = Paint().apply { isAntiAlias = true; textSize = ctx.spF(12); fontFeatureSettings = "tnum" }
    private val boxHeadP = Paint().apply { isAntiAlias = true; textSize = ctx.spF(12); fontFeatureSettings = "tnum"; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val box = RectF()

    /**
     * The crosshair: a vertical line, a dot on each named line, and a box with the frequency and each value. The box sits beside the
     * line, in the top or the bottom of the plot, whichever is further from the values it reads (so it does not cover them).
     */
    private fun drawCrosshair(c: Canvas) {
        val hz = crosshairHz ?: return
        if (hz !in fMin..fMax || plot.width() <= 0f) return
        val k = kit
        val xx = xAt(hz)
        crossP.color = k.ink; crossP.style = Paint.Style.STROKE; c.drawLine(xx, plot.top, xx, plot.bottom, crossP)
        val rows = readingsAt(hz)
        for (r in rows) {
            val yy = yAt(r.value.coerceIn(plotLo, plotHi))
            crossP.style = Paint.Style.FILL; crossP.color = k.surface; c.drawCircle(xx, yy, px(4.5f), crossP)
            crossP.color = r.color; c.drawCircle(xx, yy, px(3f), crossP)
        }
        val head = Fmt.hzU(hz)
        val pad = px(8f); val lineH = px(17f); val key = px(10f); val gap = px(12f)
        boxTextP.color = k.ink; boxHeadP.color = k.ink
        val nameW = rows.maxOfOrNull { boxTextP.measureText(it.name) } ?: 0f
        val valueW = rows.maxOfOrNull { boxHeadP.measureText(it.text) } ?: 0f
        val bw = pad * 2 + max(boxHeadP.measureText(head), key + px(6f) + nameW + gap + valueW)
        val bh = pad * 2 + lineH * (1 + rows.size) - px(4f)
        var bx = if (xx + px(8f) + bw <= plot.right) xx + px(8f) else xx - px(8f) - bw
        bx = bx.coerceIn(plot.left, max(plot.left, plot.right - bw))
        val dataHigh = rows.isEmpty() || rows.sumOf { yAt(it.value.coerceIn(plotLo, plotHi)).toDouble() } / rows.size < plot.centerY()
        val by = if (dataHigh) plot.bottom - px(4f) - bh else plot.top + px(4f)
        box.set(bx, by, bx + bw, by + bh)
        crossP.style = Paint.Style.FILL; crossP.color = k.surface; c.drawRoundRect(box, px(8f), px(8f), crossP)
        crossP.style = Paint.Style.STROKE; crossP.color = k.border; c.drawRoundRect(box, px(8f), px(8f), crossP)
        var ty = by + pad + boxHeadP.textSize * 0.8f
        c.drawText(head, bx + pad, ty, boxHeadP)
        for ((i, r) in rows.withIndex()) {   // swatch, name, and the value right-aligned in its own column
            ty += lineH
            crossP.style = Paint.Style.FILL; crossP.color = r.color
            c.drawRect(bx + pad, ty - boxTextP.textSize * 0.35f - px(1.5f), bx + pad + key, ty - boxTextP.textSize * 0.35f + px(1.5f), crossP)
            c.drawText(r.name, bx + pad + key + px(6f), ty, boxTextP)
            c.drawText(r.text, bx + bw - pad - boxHeadP.measureText(r.text), ty, boxHeadP)
        }
    }

    private var downX = 0f; private var downY = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!crosshairEnabled || series.isEmpty()) return super.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y }
            MotionEvent.ACTION_UP -> if (hypot(e.x - downX, e.y - downY) <= px(12f)) { tap(e.x, e.y); performClick() }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    /** A tap at ([x], [y]): on the plot it moves the crosshair there, or clears it when it is already there; outside the plot it clears it. */
    fun tap(x: Float, y: Float) {
        if (plot.width() <= 0f || x < plot.left || x > plot.right || y < plot.top - px(8f) || y > plot.bottom + px(8f)) { crosshairHz = null; return }
        val cur = crosshairHz
        if (cur != null && abs(xAt(cur) - x) < px(24f)) { crosshairHz = null; return }
        crosshairHz = fMin * (fMax / fMin).pow(((x - plot.left) / plot.width()).toDouble())
    }
}
