package app.roomeq.android.ui.kit

import android.content.Context
import android.view.View
import android.view.ViewGroup
import app.roomeq.android.ui.dp

/**
 * The bottom row of a [PopupCard]: the buttons from the left, in the order they were added, and [end] alone at the right edge. That
 * place is its own: no other button ever takes it, and [end] coming or going moves none of them. When [end] does not fit beside them
 * (a narrow screen, large text) it takes a line of its own above, and the others go on to further lines when one is too narrow for
 * them, so none is ever cut off.
 */
class CardButtons(ctx: Context) : ViewGroup(ctx) {
    /** The button with the place at the right edge. */
    var end: View? = null
    private val gap = ctx.dp(8)
    private var lines = emptyList<List<View>>()
    private var lineHeight = 0
    private var endAbove = false

    private fun all() = (0 until childCount).map { getChildAt(it) }
    private fun shownEnd() = end?.takeIf { it.parent === this && it.visibility != GONE }
    private fun widthOf(line: List<View>) = line.sumOf { it.measuredWidth } + gap * (line.size - 1)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val full = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        all().forEach { it.measure(free, free); if (it.measuredWidth > width) it.measure(full, free) }
        // a hidden [end] counts too, so a line is as high with it as without
        lineHeight = all().maxOfOrNull { it.measuredHeight } ?: 0
        val flowed = ArrayList<MutableList<View>>()
        for (v in all()) {
            if (v === end || v.visibility == GONE) continue
            val line = flowed.lastOrNull()
            if (line != null && widthOf(line) + gap + v.measuredWidth <= width) line.add(v) else flowed.add(mutableListOf(v))
        }
        lines = flowed
        val e = shownEnd()
        endAbove = e != null && lines.isNotEmpty() && (lines.size > 1 || widthOf(lines[0]) + gap + e.measuredWidth > width)
        if (endAbove) e?.measure(full, free)
        val count = if (endAbove) lines.size + 1 else maxOf(lines.size, if (e != null) 1 else 0)
        setMeasuredDimension(width, count * lineHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        val e = shownEnd()
        fun put(v: View, x: Int, top: Int) { val y = top + (lineHeight - v.measuredHeight) / 2; v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight) }
        var top = 0
        if (e != null && endAbove) { put(e, 0, 0); top = lineHeight }
        for (line in lines) {
            var x = 0
            for (v in line) { put(v, x, top); x += v.measuredWidth + gap }
            top += lineHeight
        }
        if (e != null && !endAbove) put(e, width - e.measuredWidth, 0)
    }
}
