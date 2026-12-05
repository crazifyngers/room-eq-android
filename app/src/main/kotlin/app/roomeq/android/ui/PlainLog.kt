package app.roomeq.android.ui

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.engine.EventLog

/** The event log in plain language, one entry per block with a separator line; the raw form stays in the export. Shared by the live session and saved sessions. */
object PlainLog {
    fun render(ui: Ui, box: LinearLayout, lines: List<String>, emptyText: String = "No events yet.") {
        val ctx = box.context
        box.removeAllViews()
        if (lines.isEmpty()) { ui.within(box) { ui.body(emptyText, selectable = false) }; return }
        lines.forEachIndexed { i, raw ->
            if (i > 0) box.addView(View(ctx).apply { setBackgroundColor(ui.pal.stroke) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = ctx.dp(6); bottomMargin = ctx.dp(6) })
            box.addView(TextView(ctx).apply { text = EventLog.plain(raw); textSize = 13f; setTextColor(ui.pal.text2); setTextIsSelectable(true) })
        }
    }
}
