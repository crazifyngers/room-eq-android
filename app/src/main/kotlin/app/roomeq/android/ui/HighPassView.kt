package app.roomeq.android.ui

import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import app.roomeq.android.engine.HighPassRules
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.OptionCard
import app.roomeq.android.ui.kit.SectionLabel
import app.roomeq.android.ui.kit.Tokens

/**
 * The speaker's protective high-pass in the Measure tab's High-pass sheet (kit look): Off, 12 dB/oct Butterworth or 24 dB/oct Butterworth
 * as three choices, and the cutoff in Hz (typed; the app proposes no value). It is a setting only: nothing is written to the speaker here.
 * The measurement writes it before the first test sound (the speaker's DSP gets one filter of its own, apart from the correction filter), and it
 * is fixed once a spot has been kept (every spot of a session is measured with the same one). [hint] is the measured low -6 dB point, shown
 * when a spot exists. \"Use the speaker's own\" (taking over the speaker's single high-pass) sits under it, from [OtherEqView].
 */
class HighPassView(private val ui: Ui, private val onChange: () -> Unit) {
    private val ctx = ui.col.context
    private val k = Tokens.of(ctx)
    private val labels = listOf(HighPassRules.OFF) + HighPassRules.SLOPES.map { HighPassRules.slopeLabel(it) }
    /** 0 = Off, 1.. = the slope of [HighPassRules.SLOPES] at that place minus one. */
    private var picked = 0
    private val cards: List<OptionCard> = labels.mapIndexed { i, t ->
        OptionCard(ctx, t, if (i == 0) "The speaker is measured as it is." else null, i == 0) { pick(i) }.apply { tag = "hp-type-$i" }
    }
    private val cutoffLabel = SectionLabel(ctx, "Cutoff frequency (Hz)")
    val freq: EditText = EditText(ctx).apply {
        hint = "20 to 20000"; isSingleLine = true; textSize = Tokens.Type.LEAD; setTextColor(k.ink); setHintTextColor(k.faint)
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        minHeight = ctx.dp(Tokens.Size.TOUCH); tag = "hp-cutoff"; contentDescription = "Cutoff frequency in Hz, 20 to 20000"
        background = Kit.shape(k.surface, ctx.dpF(12f), k.border, ctx.dp(1))
        setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
    }
    private val note = Kit.text(ctx, "", Tokens.Type.BODY, k.ink).apply { tag = "hp-note" }
    private val help = Kit.text(ctx, HighPassRules.HELP, Tokens.Type.CAPTION, k.muted)
    private var lock: String? = null
    private var hint: String? = null

    init {
        cards.forEachIndexed { i, c -> ui.add(c, top = if (i == 0) 4 else 8) }
        ui.add(cutoffLabel, top = 0)
        ui.add(freq, top = 0)
        ui.add(note, top = 10)
        ui.add(help, top = 6)
        freq.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { redraw(); onChange() }
        })
        redraw()
    }

    private fun pick(i: Int) {
        if (lock != null || i == picked) { redraw(); return }
        picked = i; redraw(); onChange()
    }

    /** The selected slope in dB/oct, or null for Off. */
    val slopeDb: Int? get() = HighPassRules.SLOPES.getOrNull(picked - 1)

    /** The setting, or null for Off; throws a sentence when a filter is chosen and the cutoff is missing or out of range. */
    fun value(): HighPass? = HighPassRules.build(slopeDb, freq.text.toString())

    /** Puts [hp] on the controls (a refine starts from what the speaker has). */
    fun set(hp: HighPass?) {
        picked = if (hp == null) 0 else 1 + HighPassRules.SLOPES.indexOf(hp.slopeDb).coerceAtLeast(0)
        freq.setText(hp?.let { if (it.frequencyHz == Math.rint(it.frequencyHz)) it.frequencyHz.toInt().toString() else it.frequencyHz.toString() } ?: "")
        redraw()
    }

    /** [fixedNote] is why nothing can be changed now (null: usable); [measuredHint] the speaker's measured low -6 dB point as a sentence, if known. */
    fun bind(fixedNote: String?, measuredHint: String?) {
        lock = fixedNote; hint = measuredHint; redraw()
    }

    private fun redraw() {
        val usable = lock == null
        cards.forEachIndexed { i, c -> c.setPicked(i == picked); c.isEnabled = usable; c.alpha = if (usable || i == picked) 1f else 0.6f }
        val on = slopeDb != null
        freq.isEnabled = usable && on
        cutoffLabel.visibility = if (on) View.VISIBLE else View.GONE
        freq.visibility = if (on) View.VISIBLE else View.GONE
        val problem = if (!on) null else if (freq.text.isNullOrBlank()) "Enter the cutoff frequency in Hz (20 to 20000)." else if (HighPassRules.parseFrequency(freq.text.toString()) == null) "The cutoff must be a number from 20 to 20000 Hz." else null
        note.text = lock ?: problem ?: hint ?: if (!on) "No high-pass: the speaker is measured as it is." else "On from the first test sound, for every spot of this session."
        note.setTextColor(if (problem != null && lock == null) k.warn else k.ink)
    }
}
