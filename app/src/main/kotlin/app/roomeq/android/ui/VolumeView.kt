package app.roomeq.android.ui

import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.engine.VolumeRules

/**
 * v0.2.8: the speaker's volume on the session screen. "-" and "+" move it by one; the slider and the number box only prepare a value
 * that "Set volume" writes. All writing, asking and reading back is the screen's (the callbacks); this view only shows what it is given:
 * the volume Music Assistant reports, why the control is locked, and the last result or error. Nothing here plays anything.
 */
class VolumeView(private val ui: Ui, private val onStep: (Int) -> Unit, private val onSet: (Int) -> Unit, private val onBadInput: (String) -> Unit) {
    private val ctx = ui.col.context
    private val pal = ui.pal
    private val value = TextView(ctx).apply { textSize = 28f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text); gravity = Gravity.CENTER; minWidth = ctx.dp(96) }
    private val minus = button("\u2212", "Volume down by one") { onStep(-1) }
    private val plus = button("+", "Volume up by one") { onStep(+1) }
    private val slider = SeekBar(ctx).apply {
        max = 100; minimumHeight = ctx.dp(48); contentDescription = "Volume slider"
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) entry.setText(p.toString()) }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }
    private val entry = EditText(ctx).apply {
        inputType = InputType.TYPE_CLASS_NUMBER; isSingleLine = true; textSize = 16f; setTextColor(pal.text); setHintTextColor(pal.text2)
        hint = "0 to 100"; minHeight = ctx.dp(48); contentDescription = "Volume, 0 to 100"
        setOnEditorActionListener { _, _, _ -> commit(); true }
    }
    private val set = button("Set volume", "Write this volume to the speaker") { commit() }.also { Buttons.style(it, pal, true) }
    private val note = ui.callouts()
    private val caption = ui.caption()

    init {
        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(minus, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(8); marginEnd = ctx.dp(8) })
        top.addView(plus, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        ui.add(top)
        ui.add(slider)
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(entry, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(set, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(8) })
        ui.add(row)
        // callouts and caption were added (in this order) before the rows above: move them to the end
        (note.parent as ViewGroup).let { p -> p.removeView(note); p.removeView(caption); ui.add(note); ui.add(caption) }
    }

    private fun button(label: String, desc: String, f: () -> Unit) = Button(ctx).apply {
        text = label; contentDescription = desc; Buttons.style(this, pal, false); textSize = 22f; setOnClickListener { f() }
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
        value.text = if (v == null) "?" else DisplayFmt.volume(v.toString())
        val usable = lock == null && !working
        minus.isEnabled = usable && v != null && v > 0
        plus.isEnabled = usable && v != null && v < 100
        slider.isEnabled = usable; entry.isEnabled = usable; set.isEnabled = usable
        if (v != null && !slider.isPressed) slider.progress = v
        if (v != null && !entry.hasFocus()) entry.setText(v.toString())
        note.set(listOfNotNull(result))
        note.visibility = if (result == null) View.GONE else View.VISIBLE
        caption.text = lock ?: if (working) "Setting the volume…" else "Changes the volume of the speaker in Music Assistant. Nothing plays. \u2212 and + move it by 1; a jump of more than ${VolumeRules.BIG_JUMP} asks first."
    }
}
