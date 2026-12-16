package app.roomeq.android.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import app.roomeq.android.engine.ComparisonMusicText
import app.roomeq.android.engine.MusicKind
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.LeadState
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.ValueRow

/** Small view builders the Compare screens share (the kit's own components stay as they are). */
internal object CompareParts {
    /** The alpha of a step that is not open yet (the mockup's greyed steps). */
    const val DIM = 0.38f

    /**
     * Free space in a bottom bar that pushes what follows to the right. The kit's BottomActionBar.spacer() adds a bare View with a WRAP_CONTENT
     * height, which takes the whole height it is offered (the bar then fills the screen); this one is 0 dp tall.
     */
    fun spacer(bar: app.roomeq.android.ui.kit.BottomActionBar) { bar.row.addView(View(bar.context), LinearLayout.LayoutParams(0, 0, 1f)) }

    fun lp(ctx: Context, top: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(top) }

    /** Greys [v] and everything in it out: 0.38 alpha, disabled, and no tap does anything (a listener is removed, not only the flag set). */
    fun greyOut(v: View) {
        v.alpha = DIM
        fun walk(x: View) {
            x.isEnabled = false
            x.setOnClickListener(null)   // this makes the view clickable again, so the flags come after it
            x.isClickable = false
            x.isFocusable = false
            if (x is ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i))
        }
        walk(v)
    }

    /**
     * A card with a 36 dp lead tile ([icon] in the state [lead]), a [line] (16 sp) with a muted [sub] under it, and an optional [button] at the
     * end: the level-match result, a step of the hub.
     */
    fun leadCard(ctx: Context, icon: Icon, lead: LeadState, line: CharSequence, sub: CharSequence?, button: KitButton?, tag: String?): KitCard {
        val s = Tokens.of(ctx)
        val card = KitCard(ctx)
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(ValueRow.leadTile(ctx, s, icon, lead), LinearLayout.LayoutParams(ctx.dp(Tokens.Size.ICON_TILE), ctx.dp(Tokens.Size.ICON_TILE)).apply { marginEnd = ctx.dp(12) })
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(Kit.text(ctx, line, Tokens.Type.LEAD, s.ink, medium = true).apply { this.tag = "lead-line" })
        if (!sub.isNullOrEmpty()) texts.addView(Kit.text(ctx, sub, Tokens.Type.VALUE, s.muted).apply { this.tag = "lead-sub" }, lp(ctx, 2))
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (button != null) row.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(8) })
        card.addView(row, lp(ctx))
        card.tag = tag
        return card
    }

    /** The speaker's own queue on the A/B and blind screens: what plays, or what is queued with a Play button (nothing plays before the tap). Null when the screen has no queue state. */
    fun musicCard(ctx: Context, m: MusicPanel?, onPlay: () -> Unit): KitCard? {
        m ?: return null
        val card = when (m.kind) {
            MusicKind.PLAYING -> KitCard(ctx).lines("Your own queue on ${m.speaker}", "Playing: ${m.nowText ?: "your music"}", null)
            MusicKind.QUEUED -> KitCard(ctx).lines("Paused: nothing plays until you press Play", "Queued on ${m.speaker}: ${m.nowText ?: "your music"}", null)
            MusicKind.EMPTY -> KitCard(ctx).lines("Nothing is queued", ComparisonMusicText.startSomeMusic(m.speaker), null)
        }
        if (m.kind == MusicKind.QUEUED) card.addView(KitButton(ctx, "Play", KitButton.Kind.TONAL).apply { tag = "music-play"; setOnClickListener { onPlay() } }, lp(ctx, 10))
        card.tag = "music-card"
        return card
    }
}
