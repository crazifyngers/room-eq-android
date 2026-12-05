package app.roomeq.android.ui

import android.app.Activity
import app.roomeq.android.ui.Tone

/*
 * v0.2.9 Setup and Measure screens (mockup functions setup() and measure()). Plain view builders: the activity gives the state and
 * gets the taps. The editors (bottom sheets) are the activity's: they host the 0.2.8 controls (volume, high-pass, other EQ).
 */

/**
 * Setup. Before the first spot: [rows] are one-line settings (speaker, microphone, mode, volume, high-pass, other EQ), each showing its current
 * value, a tap opens its editor. After the first spot [locked]: volume, high-pass and other EQ become the read-only "Measured with" list
 * ([measuredWith], no chevrons, no lock icons) and "New session with other conditions". There is NO target row: the target is chosen per curve.
 */
class SetupState(
    /** Session rows (speaker, microphone, mode): title, second line, value. */
    val session: List<SetupRow>,
    /** Measurement conditions as editable rows (volume, high-pass, other EQ): shown while [locked] is false. */
    val conditions: List<SetupRow>,
    /** The same as facts "Volume" to "85 %": shown while [locked] is true. */
    val measuredWith: List<Pair<String, String>>,
    val locked: Boolean,
    /** Warning shown under the conditions, e.g. the DSP-off hint (null: none). */
    val note: String? = null,
    /** Disabled while a measurement runs. */
    val busy: Boolean = false,
    /** A saved session (opened from the list): there is nothing to continue to but Measure, the label says so. */
    val saved: Boolean = false,
)

/** [tag] identifies the row for taps ("spk", "mic", "mode", "vol", "hp", "oeq"). [editable] false: no chevron. */
class SetupRow(val tag: String, val title: String, val sub: String?, val value: String, val editable: Boolean = true, val tone: Tone = Tone.NEUTRAL)

class SetupActions(
    val onRow: (tag: String) -> Unit = {},
    val onContinue: () -> Unit = {},
    val onNewSession: () -> Unit = {},
)

class SetupScreen(private val a: Activity, private val ui: Ui, private val shell: Shell) {
    fun bind(s: SetupState, act: SetupActions) {
        ui.reset()
        ui.cap("Session")
        val c1 = ui.rowCard()
        s.session.forEach { r -> row(c1, r, act, s.busy) }
        ui.cap(if (s.locked) "Measured with" else "Measurement conditions")
        if (s.locked) {
            val c2 = ui.rowCard()
            s.measuredWith.forEach { (k, v) -> c2.row(k, value = v, chevron = false, tag = "fact-$k") }
            ui.caption("Every spot and pass in this session uses these. Different conditions are a different session.")
            ui.btn("New session with other conditions") { act.onNewSession() }.tag = "new-session"
        } else {
            val c2 = ui.rowCard()
            s.conditions.forEach { r -> row(c2, r, act, s.busy) }
            s.note?.let { ui.callouts().set(listOf(Tone.INFO to it)) }
        }
        shell.footer(shell.footerButton(if (s.locked) "Back to Measure" else "Continue to Measure") { act.onContinue() }.also { it.tag = "continue" })
    }

    private fun row(card: RowCard, r: SetupRow, act: SetupActions, busy: Boolean) {
        card.row(r.title, r.sub, r.value, chevron = r.editable, valueTone = r.tone, tag = "row-${r.tag}", onClick = if (r.editable && !busy) ({ act.onRow(r.tag) }) else null)
    }
}

/** One spot of the Measure list: the title ("Spot 1 · main seat"), its second line, the verdict (a tick / "!" in its tone) and the line under it. */
class SpotRow(val title: String, val sub: String?, val verdictMark: String, val verdictTone: Tone)

class MeasureState(
    val spots: List<SpotRow>,
    /** A measurement (or any job) runs: the footer shows Stop. */
    val busy: Boolean,
    val measuring: Boolean,
    /** "Measure another spot" / "Measure the first spot" / "Measure moving mic". */
    val measureLabel: String,
    val canMeasure: Boolean,
    val canRemove: Boolean,
    /** The mic has to be checked first (a line under the list). */
    val hint: String? = null,
    /** v0.3.1, Individual: the side check after the first spot (red: a silent side, amber: both sides the same), null = nothing to say. */
    val sideCheck: Pair<Tone, String>? = null,
    /** Its two buttons, the first keeps going ("Redo spot" / "Keep Individual"). */
    val sideActions: List<String> = emptyList(),
)

class MeasureActions(
    val onSpot: (index: Int) -> Unit = {},
    val onMeasure: () -> Unit = {},
    val onRemove: () -> Unit = {},
    val onStop: () -> Unit = {},
    /** v0.3.1: a side-check button ([MeasureState.sideActions] index). */
    val onSideAction: (Int) -> Unit = {},
)

class MeasureScreen(private val a: Activity, private val ui: Ui, private val shell: Shell) {
    fun bind(s: MeasureState, act: MeasureActions) {
        ui.reset()
        if (s.spots.isEmpty()) {
            ui.cap("Spots")
            ui.rowCard().row("No spot measured yet", "Hold the mic where you listen and press the button below.", chevron = false)
        } else {
            val c = ui.rowCard()
            s.spots.forEachIndexed { i, r -> c.row(r.title, r.sub, r.verdictMark, valueTone = r.verdictTone, tag = "spot-$i", onClick = { act.onSpot(i) }) }
            ui.caption("Each spot shows its verdict; tap one to open its results. Move the mic between spots and stop whenever you like.")
        }
        s.sideCheck?.let { (tone, msg) ->
            ui.callouts().set(listOf(tone to msg))
            val row = android.widget.LinearLayout(a).apply { orientation = android.widget.LinearLayout.HORIZONTAL; tag = "side-check" }
            s.sideActions.forEachIndexed { i, label ->
                row.addView(android.widget.Button(a).apply { text = label; tag = "side-action-$i"; Buttons.style(this, ui.pal, i == 0); setOnClickListener { act.onSideAction(i) } },
                    android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = a.dp(8) })
            }
            ui.add(row)
        }
        s.hint?.let { ui.callouts().set(listOf(Tone.INFO to it)) }
        if (s.measuring) {
            shell.footer(shell.footerButton("Stop measuring") { act.onStop() }.also { it.tag = "stop" })
        } else {
            val m = shell.footerButton(s.measureLabel) { act.onMeasure() }.also { it.tag = "measure"; it.isEnabled = s.canMeasure && !s.busy }
            val r = shell.footerButton("Remove the last spot", primary = false) { act.onRemove() }.also { it.tag = "remove"; it.isEnabled = s.canRemove && !s.busy }
            // a saved session cannot take new spots: its measure button has no label, so it is left out instead of drawn as an empty bar
            val buttons = listOfNotNull(m.takeIf { s.measureLabel.isNotBlank() }, r.takeIf { s.spots.isNotEmpty() && s.canRemove })
            shell.footer(*buttons.toTypedArray())
        }
    }
}
