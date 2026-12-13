package app.roomeq.android.ui

import android.view.View
import android.widget.AdapterView
import android.widget.CheckBox
import android.widget.Spinner
import app.roomeq.android.engine.OtherEqRules
import app.roomeq.android.engine.OtherEqState
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqFilter
import app.roomeq.android.ma.OtherEqMode

/**
 * v0.2.8: "Other EQ on this speaker" next to the high-pass: Switch off (default) or Keep, locked like the high-pass once a spot is kept, with what the
 * speaker has (read-only, set by [setLive]) and the tick box that takes over the speaker's single high-pass as the app's. A setting only: nothing is
 * written to the speaker here.
 */
class OtherEqView(private val ui: Ui, private val onChange: () -> Unit) {
    // the adoption tick box sits right under the high-pass it is about, the setting and what the speaker has follow
    val adoptCheck: CheckBox = ui.check("", true)
    private val adoptNote = ui.caption()
    val spinner: Spinner = ui.spinner(SETTING_LABEL, OtherEqText.ITEMS)
    private val live = ui.caption()
    private val help = ui.caption(OtherEqRules.HELP)
    private var lock: String? = null
    private var recorded: OtherEqState? = null
    private var liveList: List<OtherEqFilter>? = null
    private var gains: List<String> = emptyList()
    private var adoptable: Pair<Int, HighPass>? = null
    private var current: HighPass? = null
    private var wantsAdopt = true
    private var adoptState = OtherEqText.adoptState(null, null, true, false)
    private var quiet = false

    init {
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { redraw(); if (!quiet) onChange() }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        adoptCheck.setOnCheckedChangeListener { _, on -> if (!quiet && adoptCheck.isEnabled) { wantsAdopt = on; redraw(); onChange() } }
        redraw()
    }

    val mode: OtherEqMode get() = OtherEqText.modeAt(spinner.selectedItemPosition)

    /** Whether the speaker's one high-pass is taken over (ticked, usable and the app's high-pass is the same). */
    val adopt: Boolean get() = OtherEqText.adopts(adoptState)

    /** The speaker's single high-pass the app could take over (null: none); the filter's position is [adoptableIndex]. */
    val adoptableHighPass: HighPass? get() = adoptable?.second
    val adoptableIndex: Int? get() = adoptable?.first

    fun set(mode: OtherEqMode) { quiet = true; spinner.setSelection(OtherEqText.positionOf(mode)); quiet = false; redraw() }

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
        spinner.isEnabled = usable
        adoptState = OtherEqText.adoptState(adoptable?.second, current, wantsAdopt, !usable)
        quiet = true
        adoptCheck.visibility = if (adoptState.visible) View.VISIBLE else View.GONE
        adoptCheck.text = adoptable?.second?.let { OtherEqText.adoptLabel(it) } ?: ""
        adoptCheck.isEnabled = adoptState.enabled
        adoptCheck.isChecked = adoptState.checked
        adoptCheck.jumpDrawablesToCurrentState()
        quiet = false
        adoptNote.visibility = if (adoptState.visible && adoptState.note != null) View.VISIBLE else View.GONE
        adoptNote.text = adoptState.note ?: ""
        val text = if (lock != null) listOfNotNull(lock, recorded?.let { OtherEqText.recordedLine(it, it.mode) })
            else OtherEqText.liveLines(mode, liveList, gains, if (adopt) adoptableIndex else null)
        live.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        live.text = text.joinToString("\n")
    }

    companion object {
        /** The spinner's label: the sheet title already says "Other EQ on this speaker". */
        const val SETTING_LABEL = "What to do with it"
    }
}
