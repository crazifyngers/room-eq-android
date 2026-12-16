package app.roomeq.android.ui

import android.view.View
import app.roomeq.android.engine.OtherEqRules
import app.roomeq.android.engine.OtherEqState
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqFilter
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitSwitch
import app.roomeq.android.ui.kit.OptionCard
import app.roomeq.android.ui.kit.SectionLabel
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.ValueRow
import app.roomeq.android.ui.kit.switchRow

/**
 * \"Other EQ on this speaker\" in the Measure tab's sheet (kit look): Switch off (default) or Keep as two choices, fixed like the high-pass
 * once a spot is kept, with what the speaker has (read-only, set by [setLive]) and the switch that takes over the speaker's single high-pass
 * as the app's (its first two views; the session moves them into the High-pass sheet). A setting only: nothing is written to the speaker here.
 */
class OtherEqView(private val ui: Ui, private val onChange: () -> Unit) {
    private val ctx = ui.col.context
    private val k = Tokens.of(ctx)
    // the adoption switch sits right under the high-pass it is about (the session moves these two views there); the setting and what the speaker has follow
    val adoptRow: ValueRow = ui.add(switchRow(ctx, "", null, true, inSheet = true) { on -> if (!quiet && adoptState.enabled) { wantsAdopt = on; redraw(); onChange() } }.apply { tag = "hp-adopt" }, top = 6)
    private val adoptSwitch: KitSwitch get() = adoptRow.trailingView as KitSwitch
    private val adoptNote = ui.add(Kit.text(ctx, "", Tokens.Type.VALUE, k.muted), top = 2)
    private val heading = ui.add(SectionLabel(ctx, SETTING_LABEL), top = 0)
    private var picked = 0
    private val cards: List<OptionCard> = OtherEqText.ITEMS.mapIndexed { i, t ->
        ui.add(OptionCard(ctx, t, null, i == 0) { pick(i) }.apply { tag = "oeq-mode-$i" }, top = if (i == 0) 0 else 8)
    }
    private val live = ui.add(Kit.text(ctx, "", Tokens.Type.BODY, k.ink).apply { tag = "oeq-live" }, top = 12)
    private val help = ui.add(Kit.text(ctx, OtherEqRules.HELP, Tokens.Type.CAPTION, k.muted), top = 6)
    private var lock: String? = null
    private var recorded: OtherEqState? = null
    private var liveList: List<OtherEqFilter>? = null
    private var gains: List<String> = emptyList()
    private var adoptable: Pair<Int, HighPass>? = null
    private var current: HighPass? = null
    private var wantsAdopt = true
    private var adoptState = OtherEqText.adoptState(null, null, true, false)
    private var quiet = false

    init { redraw() }

    private fun pick(i: Int) {
        if (lock != null || i == picked) { redraw(); return }
        picked = i; redraw(); if (!quiet) onChange()
    }

    val mode: OtherEqMode get() = OtherEqText.modeAt(picked)

    /** Whether the speaker's one high-pass is taken over (switched on, usable and the app's high-pass is the same). */
    val adopt: Boolean get() = OtherEqText.adopts(adoptState)

    /** The speaker's single high-pass the app could take over (null: none); the filter's position is [adoptableIndex]. */
    val adoptableHighPass: HighPass? get() = adoptable?.second
    val adoptableIndex: Int? get() = adoptable?.first

    fun set(mode: OtherEqMode) { quiet = true; picked = OtherEqText.positionOf(mode); quiet = false; redraw() }

    /** What the speaker has (null list: it could not be read: nothing is shown) and the single high-pass it could give. */
    fun setLive(filters: List<OtherEqFilter>?, gains: List<String>, adoptable: Pair<Int, HighPass>?) {
        liveList = filters; this.gains = gains; this.adoptable = adoptable; redraw()
    }

    /** The app's high-pass setting now (the adoption only applies while it equals the speaker's own). */
    fun highPassNow(hp: HighPass?) { current = hp; redraw() }

    /** The lock text (null: usable) and the other EQ the session recorded (shown instead of the live list once a spot is kept). */
    fun bind(fixedNote: String?, recorded: OtherEqState?) { lock = fixedNote; this.recorded = recorded; redraw() }

    private fun redraw() {
        val usable = lock == null
        cards.forEachIndexed { i, c -> c.setPicked(i == picked); c.isEnabled = usable; c.alpha = if (usable || i == picked) 1f else 0.6f }
        adoptState = OtherEqText.adoptState(adoptable?.second, current, wantsAdopt, !usable)
        quiet = true
        adoptRow.visibility = if (adoptState.visible) View.VISIBLE else View.GONE
        adoptRow.labelView.text = adoptable?.second?.let { OtherEqText.adoptLabel(it) } ?: ""
        adoptRow.isEnabled = adoptState.enabled; adoptSwitch.isEnabled = adoptState.enabled
        adoptRow.alpha = if (adoptState.enabled) 1f else 0.6f
        adoptSwitch.checked = adoptState.checked
        quiet = false
        adoptNote.visibility = if (adoptState.visible && adoptState.note != null) View.VISIBLE else View.GONE
        adoptNote.text = adoptState.note ?: ""
        val text = if (lock != null) listOfNotNull(lock, recorded?.let { OtherEqText.recordedLine(it, it.mode) })
            else OtherEqText.liveLines(mode, liveList, gains, if (adopt) adoptableIndex else null)
        live.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        live.text = text.joinToString("\n")
        heading.visibility = View.VISIBLE; help.visibility = View.VISIBLE
    }

    companion object {
        /** The label above the two choices: the sheet title already says \"Other EQ on this speaker\". */
        const val SETTING_LABEL = "What to do with it"
    }
}
