package app.roomeq.android.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.Tokens

/**
 * The fit-progress state of a curve (redesign 2026-12): a card with "Fitting <curve>", a determinate bar when the fit knows how far it
 * is ([fraction] 0 to 1, NaN = not yet), the progress line ("Searching filters: 6 of 10 · 0:21 · about 0:24 left") and "Use the fit so far"
 * (stops searching and picks from the fits already done). Stop fit is the bottom bar's button, so it is not here.
 */
class FitProgressView(ctx: Context, title: String, text: String, fraction: Double, onBest: () -> Unit) : LinearLayout(ctx) {
    private val s = Tokens.of(ctx)

    init {
        orientation = VERTICAL; tag = "fit-progress"
        val card = KitCard(ctx)
        card.addView(Kit.text(ctx, title, Tokens.Type.LEAD, s.ink, medium = true))
        card.addView(ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = "fit-bar"; max = 1000; isIndeterminate = !fraction.isFinite(); if (fraction.isFinite()) progress = (fraction.coerceIn(0.0, 1.0) * 1000).toInt()
            progressTintList = ColorStateList.valueOf(s.accent); progressBackgroundTintList = ColorStateList.valueOf(s.surface3); indeterminateTintList = ColorStateList.valueOf(s.accent)
        }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(12)).apply { topMargin = ctx.dp(10) })
        card.addView(Kit.text(ctx, text, Tokens.Type.BODY, s.muted).apply { tag = "fit-progress-text" }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(8) })
        card.addView(KitButton(ctx, BEST, KitButton.Kind.OUTLINE, small = true).apply {
            tag = "best-so-far"; setOnClickListener { onBest() }
        }, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(8) })
        card.addView(Kit.text(ctx, "Stop fit ends the fit and keeps your measurement. \"Use the fit so far\" stops searching and picks from the fits already done.", Tokens.Type.VALUE, s.muted),
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(6) })
        addView(card, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    companion object { const val BEST = "Use the fit so far" }
}
