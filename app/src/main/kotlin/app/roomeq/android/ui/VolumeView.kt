package app.roomeq.android.ui

import android.content.res.ColorStateList
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.engine.VolumeRules
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.Stepper
import app.roomeq.android.ui.kit.Tokens

/**
 * The speaker's volume in the Measure tab's Volume sheet (kit look; the checklist row has the same − value + inline). \"−\" and \"+\" move it
 * by one; the slider and the number box only prepare a value that \"Set volume\" writes. All writing, asking (a jump of more than 10 steps)
 * and reading back is the screen's (the callbacks); this view only shows what it is given: the volume Music Assistant reports, why the
 * control is locked, and the last result or error. Nothing here plays anything.
 */
class VolumeView(private val ui: Ui, private val onStep: (Int) -> Unit, private val onSet: (Int) -> Unit, private val onBadInput: (String) -> Unit) {
    private val ctx = ui.col.context
    private val k = Tokens.of(ctx)
    private val stepper = Stepper(ctx, "?", "Volume", onMinus = { onStep(-1) }, onPlus = { onStep(+1) }).apply {
        // the spoken names say what one tap does (the stepper keeps its icons in the buttons' tags)
        minus.contentDescription = "Volume down by one"; plus.contentDescription = "Volume up by one"
        valueView.textSize = Tokens.Type.TITLE
    }
    private val slider = SeekBar(ctx).apply {
        max = 100; minimumHeight = ctx.dp(Tokens.Size.TOUCH); contentDescription = "Volume slider"
        progressTintList = ColorStateList.valueOf(k.accent); thumbTintList = ColorStateList.valueOf(k.accent); progressBackgroundTintList = ColorStateList.valueOf(k.surface3)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) entry.setText(p.toString()) }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }
    private val entry = EditText(ctx).apply {
        inputType = InputType.TYPE_CLASS_NUMBER; isSingleLine = true; textSize = Tokens.Type.LEAD; setTextColor(k.ink); setHintTextColor(k.faint)
        hint = "0 to 100"; minHeight = ctx.dp(Tokens.Size.TOUCH); contentDescription = "Volume, 0 to 100"
        background = Kit.shape(k.surface, ctx.dpF(12f), k.border, ctx.dp(1))
        setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
        setOnEditorActionListener { _, _, _ -> commit(); true }
    }
    private val set = KitButton(ctx, "Set volume", KitButton.Kind.TONAL).apply { contentDescription = "Write this volume to the speaker"; tag = "vol-set"; setOnClickListener { commit() } }
    private val note = Kit.text(ctx, "", Tokens.Type.BODY, k.ink).apply { tag = "vol-result"; visibility = View.GONE }
    private val caption = Kit.text(ctx, "", Tokens.Type.CAPTION, k.muted)

    init {
        ui.add(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            addView(stepper, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }, top = 4)
        ui.add(slider, top = 4)
        ui.add(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(entry, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(set, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(10) })
        }, top = 8)
        ui.add(note, top = 10)
        ui.add(caption, top = 6)
    }

    private fun commit() {
        val v = VolumeRules.parse(entry.text.toString())
        if (v == null) onBadInput("Type a whole number from 0 to 100.") else onSet(v)
    }

    /**
     * [volume] is what Music Assistant reports now (null: unknown). [lock] is why nothing can be changed (null: usable). [working] is a
     * write in progress. [result] is the last outcome (OK: the read-back, ERROR: what went wrong).
     */
    fun bind(volume: Double?, lock: String?, working: Boolean, result: Pair<Tone, String>?) {
        val v = volume?.let { Math.round(it).toInt() }
        stepper.setValue(if (v == null) "?" else DisplayFmt.volume(v.toString()))
        val usable = lock == null && !working
        stepper.setLimits(usable && v != null && v > 0, usable && v != null && v < 100)
        slider.isEnabled = usable; entry.isEnabled = usable; set.isEnabled = usable
        if (v != null && !slider.isPressed) slider.progress = v
        if (v != null && !entry.hasFocus()) entry.setText(v.toString())
        note.text = result?.second ?: ""
        note.setTextColor(when (result?.first) { Tone.OK -> k.ok; Tone.ERROR -> k.danger; Tone.WARN -> k.warn; else -> k.ink })
        note.visibility = if (result == null) View.GONE else View.VISIBLE
        caption.text = lock ?: if (working) "Setting the volume\u2026" else "Changes the volume of the speaker in Music Assistant. Nothing plays. \u2212 and + move it by 1; a jump of more than ${VolumeRules.BIG_JUMP} asks first."
    }
}
