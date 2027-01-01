package app.roomeq.android.ui.kit

import android.content.Context
import android.view.View
import android.view.ViewGroup
import app.roomeq.android.ui.dp

/**
 * The bottom row of a [PopupCard]: [start] at the left, the other buttons at the right. When they do not fit side by side (a narrow
 * screen, large text) the last one, the card's expected action, takes a line of its own above the others, so none is ever cut off.
 */
class CardButtons(ctx: Context) : ViewGroup(ctx) {
    /** The button at the left edge; the rest sit at the right, in the order they were added. */
    var start: View? = null
    private val gap = ctx.dp(8)
    private var stacked = false

    private fun shown() = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val kids = shown()
        kids.forEach { it.measure(free, free) }
        stacked = kids.size > 1 && kids.sumOf { it.measuredWidth } + gap * (kids.size - 1) > width
        var height = kids.maxOfOrNull { it.measuredHeight } ?: 0
        if (stacked) {
            val top = kids.last()
            top.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), free)
            height = top.measuredHeight + (kids.dropLast(1).maxOfOrNull { it.measuredHeight } ?: 0)
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var kids = shown()
        val width = r - l
        var lineTop = 0
        if (stacked) {
            val top = kids.last()
            top.layout(0, 0, width, top.measuredHeight)
            lineTop = top.measuredHeight
            kids = kids.dropLast(1)
        }
        val line = kids.maxOfOrNull { it.measuredHeight } ?: 0
        fun put(v: View, x: Int) { val y = lineTop + (line - v.measuredHeight) / 2; v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight) }
        var right = width
        for (v in kids.asReversed()) {
            if (v === start) continue
            put(v, right - v.measuredWidth)
            right -= v.measuredWidth + gap
        }
        kids.firstOrNull { it === start }?.let { put(it, 0) }
    }
}
