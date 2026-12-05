package app.roomeq.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Frequency-response graph (v0.2.6): a title, a log frequency axis 20 Hz-20 kHz with gridlines at 20, 50, 100, 200, 500, 1k, 2k, 5k,
 * 10k and 20k, a level axis with gridlines every 5 or 10 dB, axis labels, and a legend with a colour key for every trace and
 * shading under the plot. The height follows the width: about 230 dp of plot plus the title, axes and legend.
 */
class CurveView(ctx: Context) : View(ctx) {
    class Series(val name: String, val f: DoubleArray, val db: DoubleArray, val color: Int, val width: Float = 2f, val dashed: Boolean = false)

    /** The goal band: [centerDb] (the target line) +- [halfWidthDb] over [f], shaded; [label] goes in the legend ("±1.5 dB goal"). */
    class Goal(val f: DoubleArray, val centerDb: DoubleArray, val halfWidthDb: Double, val label: String)

    /** A legend entry with no trace of its own (e.g. "Noise floor: dashed, colour of its spot"). */
    class Key(val label: String, val color: Int, val dashed: Boolean = false, val fill: Boolean = false, val colors: List<Int> = emptyList())

    private val pal = Pal.of(ctx)

    var series: List<Series> = emptyList()
        set(v) { field = v; requestLayout(); invalidate() }
    var goal: Goal? = null
        set(v) { field = v; requestLayout(); invalidate() }
    /** The range the fit corrected (Hz): lightly shaded; everything outside it is greyed out. Null = no shading. */
    var fitRange: Pair<Double, Double>? = null
        set(v) { field = v; requestLayout(); invalidate() }
    /** Legend names of the shaded range and the greyed rest, e.g. the distortion graph's "Judged range" (null = the fit range wording). */
    var rangeLabels: Pair<String, String>? = null
        set(v) { field = v; requestLayout(); invalidate() }
    var title: String = ""
        set(v) { field = v; requestLayout(); invalidate() }
    var yLabel: String = "Level (dB)"
        set(v) { field = v; invalidate() }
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
    /** False draws no legend (when several graphs share one legend, shown under the first). */
    var showLegend: Boolean = true
        set(v) { field = v; requestLayout(); invalidate() }
    /** Whose fit range / goal band these are (\"Fit 2\"); added to the legend text so a graph with several fits says which one it shows. */
    var rangeOwner: String? = null
        set(v) { field = v; requestLayout(); invalidate() }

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
            add(Item(rangeLabels?.first ?: "Inside the fit range$who", pal.rangeFill, false, 3, 0f))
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
        setMeasuredDimension(w, ceil(titleH + px(4f) + plotH + belowH + legend).toInt())
    }

    override fun onDraw(c: Canvas) {
        val left = leftW; val top = titleH + px(4f); val w = width - left - rightW; val h = plotH
        if (w <= 0) return
        if (title.isNotEmpty()) c.drawText(title, 0f, px(18f), titleP)
        c.drawRect(left, top, left + w, top + h, bgP)

        var lo = Double.MAX_VALUE; var hi = -Double.MAX_VALUE
        for (s in series) for (i in s.f.indices) if (s.f[i] in fMin..fMax && s.db[i] > -150 && s.db[i].isFinite()) { lo = min(lo, s.db[i]); hi = max(hi, s.db[i]) }
        goal?.let { g -> for (i in g.f.indices) if (g.f[i] in fMin..fMax && g.centerDb[i].isFinite()) { lo = min(lo, g.centerDb[i] - g.halfWidthDb); hi = max(hi, g.centerDb[i] + g.halfWidthDb) } }
        val empty = lo > hi
        if (empty) { lo = -30.0; hi = 10.0 }
        lo = floor(lo / 5) * 5 - 5; hi = ceil(hi / 5) * 5 + 5
        if (hi - lo < 20) hi = lo + 20
        val step = if (hi - lo > 40) 10.0 else 5.0
        if (step == 10.0) { lo = floor(lo / 10) * 10; hi = ceil(hi / 10) * 10 }
        yMax?.let { m ->
            if (empty) lo = -20.0
            hi = m
            if (hi - lo < 10) lo = hi - 10
            lo = floor(lo / 5) * 5
        }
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
            line.color = s.color; line.strokeWidth = px(s.width * 0.75f)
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
        var ly = top + h + belowH + px(6f)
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
                    4 -> swatch(c, lx, cy, it.color, hatched = false, light = true)
                    2 -> swatch(c, lx, cy, it.color, hatched = true)
                }
                c.drawText(it.label, lx + swatchW + px(6f), cy + legP.textSize * 0.35f, legP)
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
}
