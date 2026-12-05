package app.roomeq.android.ui

import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.EditText
import android.widget.Spinner
import app.roomeq.android.engine.HighPassRules
import app.roomeq.android.ma.HighPass

/**
 * v0.2.8: the speaker's protective high-pass on the session screen: Off, 12 dB/oct Butterworth or 24 dB/oct Butterworth, and the cutoff in Hz
 * (typed; the app proposes no value). It is a setting only: nothing is written to the speaker here. The measurement writes it before the
 * first test sound (the speaker's DSP gets one filter of its own, apart from the 10-band correction filter), and it is locked once a spot has
 * been kept (every spot of a session is measured with the same one). [hint] is the measured low -6 dB point, shown when a spot exists.
 */
class HighPassView(private val ui: Ui, private val onChange: () -> Unit) {
    private val ctx = ui.col.context
    private val items = listOf(HighPassRules.OFF) + HighPassRules.SLOPES.map { HighPassRules.slopeLabel(it) }
    val slope: Spinner = ui.spinner("High-pass filter", items)
    val freq: EditText = ui.edit("Cutoff frequency (Hz)", "", "20 to 20000", number = true)
    private val note = ui.caption()
    private val help = ui.caption(HighPassRules.HELP)
    private var lock: String? = null
    private var hint: String? = null
    private var notice: String? = null

    init {
        slope.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { redraw(); onChange() }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        freq.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { redraw(); onChange() }
        })
        redraw()
    }

    /** The selected slope in dB/oct, or null for Off. */
    val slopeDb: Int? get() = HighPassRules.SLOPES.getOrNull(slope.selectedItemPosition - 1)

    /** The setting, or null for Off; throws a sentence when a filter is chosen and the cutoff is missing or out of range. */
    fun value(): HighPass? = HighPassRules.build(slopeDb, freq.text.toString())

    /** Puts [hp] on the controls (a refine starts from what the speaker has). */
    fun set(hp: HighPass?) {
        slope.setSelection(if (hp == null) 0 else 1 + HighPassRules.SLOPES.indexOf(hp.slopeDb))
        freq.setText(hp?.let { if (it.frequencyHz == Math.rint(it.frequencyHz)) it.frequencyHz.toInt().toString() else it.frequencyHz.toString() } ?: "")
        redraw()
    }

    /** [fixedNote] is why nothing can be changed now (null: usable); [measuredHint] the speaker's measured low -6 dB point as a sentence, if known. */
    fun bind(fixedNote: String?, measuredHint: String?) {
        lock = fixedNote; hint = measuredHint; redraw()
    }

    private fun redraw() {
        val usable = lock == null
        slope.isEnabled = usable
        freq.isEnabled = usable && slopeDb != null
        freq.visibility = View.VISIBLE
        val on = slopeDb != null
        val problem = if (!on) null else if (freq.text.isNullOrBlank()) "Enter the cutoff frequency in Hz (20 to 20000)." else if (HighPassRules.parseFrequency(freq.text.toString()) == null) "The cutoff must be a number from 20 to 20000 Hz." else null
        note.text = lock ?: problem ?: hint ?: if (!on) "No high-pass: the speaker is measured as it is." else "On from the first test sound, for every spot of this session."
    }
}
