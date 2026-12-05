package app.roomeq.android.ui

import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * v0.2.7: shown under the Fit button while a fit runs. One progress line ("Fitting: peaks only, 6 of 10 filters · 0:42") and two
 * buttons: Cancel (stop; the measurement is kept) and Use the best fit so far (finish now from the fits already done). Hidden otherwise.
 */
class FitProgressView(private val ui: Ui, onCancel: () -> Unit, onBest: () -> Unit) {
    private val box: LinearLayout = ui.box()
    private lateinit var line: TextView
    private lateinit var cancel: Button
    private lateinit var best: Button

    init {
        val pal = ui.pal
        ui.within(box) {
            line = ui.add(Callouts.callout(box.context, pal, Tone.NEUTRAL, "Fitting…").apply { setTextIsSelectable(false) })
            best = ui.btn("Use the best fit so far", primary = true) { onBest() }
            cancel = ui.btn("Cancel") { onCancel() }
            ui.caption("Cancel stops the fit and keeps your measurement. \"Use the best fit so far\" stops searching and picks from the fits already done.")
        }
        box.visibility = View.GONE
    }

    val visible: Boolean get() = box.visibility == View.VISIBLE

    /** Shows the panel with [text] (the buttons usable again). */
    fun show(text: String) { line.text = text; box.visibility = View.VISIBLE; best.isEnabled = true; cancel.isEnabled = true; best.text = BEST }

    fun update(text: String) { line.text = text }

    /** After "Use the best fit so far" was pressed: finishing the step in progress. */
    fun finishing() { best.isEnabled = false; best.text = "Finishing with the best fit so far…" }

    fun hide() { box.visibility = View.GONE }

    companion object { const val BEST = "Use the best fit so far" }
}
