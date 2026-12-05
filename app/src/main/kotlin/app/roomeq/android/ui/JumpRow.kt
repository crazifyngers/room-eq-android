package app.roomeq.android.ui

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The jump row at the top of a long page: "Measure | Results | Fit | Apply", each a tappable link that scrolls the page to that
 * card. Add it right after the title ([Ui.add] puts it in the column); [targets] are the cards (direct children of the scrolling
 * column) in the order of [labels].
 */
class JumpRow(private val ui: Ui, private val labels: List<String>, private val targets: List<View>) {
    val view: LinearLayout = LinearLayout(ui.col.context).apply {
        orientation = LinearLayout.HORIZONTAL
        val ctx = context
        labels.forEachIndexed { i, label ->
            if (i > 0) addView(TextView(ctx).apply { text = "|"; textSize = 14f; setTextColor(ui.pal.text2); setPadding(ctx.dp(2), 0, ctx.dp(2), 0); gravity = android.view.Gravity.CENTER })
            addView(
                TextView(ctx).apply {
                    text = label; textSize = 14f; setTextColor(ui.pal.text); setTypeface(typeface, android.graphics.Typeface.BOLD)
                    paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
                    minHeight = ctx.dp(48); minWidth = ctx.dp(48); maxLines = 1; gravity = android.view.Gravity.CENTER; setPadding(ctx.dp(10), 0, ctx.dp(10), 0)
                    contentDescription = "Go to $label"
                    setOnClickListener { jump(i) }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),   // equal-weight columns: even spacing
            )
        }
    }

    /** Scrolls to the card of label [i] (its top, a little below the pinned banner). */
    fun jump(i: Int) {
        val t = targets.getOrNull(i) ?: return
        ui.scroll.smoothScrollTo(0, (t.top - ui.col.context.dp(4)).coerceAtLeast(0))
    }
}
