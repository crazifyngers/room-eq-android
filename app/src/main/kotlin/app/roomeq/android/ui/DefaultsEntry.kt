package app.roomeq.android.ui

import android.app.Activity
import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.Snackbar
import app.roomeq.android.ui.kit.Tokens

/**
 * Settings, "New curves start with" (redesign 2026-12): the user's fit defaults and distortion limits ([DefaultsStore]). Fit defaults is the
 * fit settings sheet in its defaults mode (title "Fit defaults", button "Save"); a new curve's settings start from them and a curve's
 * "Reset" goes back to them. Distortion limits is a small editor of H2, H3 and H4-H5; a new session starts with them, sessions already
 * measured keep theirs. With nothing saved both are the built-in values.
 */
object DefaultsEntry {
    /** The rows' second lines before anything is saved: the built-in values new curves start from. */
    const val FIT_DEFAULTS_LINE = "The built-in values"
    const val DISTORTION_LIMITS_LINE = "The built-in values"

    /** The Fit defaults row's second line now: the built-in values, or the saved defaults in one line. */
    fun fitDefaultsLine(ctx: Context): String {
        val st = DefaultsStore.of(ctx)
        return if (!st.hasFit) FIT_DEFAULTS_LINE else FitSettingsForm.summary(st.fit().applyTo(FitDefaults.BASE), stereo = false, isPass = false)
    }

    /** The Distortion limits row's second line now: "H2 3 % · H3 1 % · H4-H5 0.5 %" once saved. */
    fun distortionLimitsLine(ctx: Context): String {
        val st = DefaultsStore.of(ctx)
        if (!st.hasDistortion) return DISTORTION_LIMITS_LINE
        val d = st.distortion()
        return "H2 ${Fmt.withUnit(Fmt.plain(d.h2Pct), "%")} · H3 ${Fmt.withUnit(Fmt.plain(d.h3Pct), "%")} · H4–H5 ${Fmt.withUnit(Fmt.plain(d.h45Pct), "%")}"
    }

    /**
     * Settings › New curves start with › Fit defaults: the fit settings sheet in defaults mode; Save keeps them for every new curve. [onSaved]
     * runs after a save (Settings redraws its row with [fitDefaultsLine]). Saving the built-in values forgets the saved set instead.
     */
    fun openFitDefaults(a: Activity, ui: Ui, onSaved: () -> Unit = {}): FitSettingsForm {
        val store = DefaultsStore.of(a)
        lateinit var form: FitSettingsForm
        form = FitSettingsForm(a, store.fit().applyTo(FitDefaults.BASE), FitDefaults.BASE, MeasureKind.RAW, stereo = true, sideLevel = null, mode = FitSheetMode.DEFAULTS,
            present = { sh -> host(a)?.let { sh.showIn(it) } }) { s ->
            FitDefaults.of(s).let { d -> if (d == FitDefaults.BUILT_IN) store.clearFit() else store.saveFit(d) }
            form.sheet.dismiss()
            onSaved()
            snack(a, "Fit defaults saved. New curves start with them.")
        }
        host(a)?.let { form.sheet.showIn(it) }
        return form
    }

    /** Settings › New curves start with › Distortion limits: H2, H3 and H4-H5 (%, 0.1 to 30) for new sessions. [onSaved] runs after a save. */
    fun openDistortionLimits(a: Activity, ui: Ui, onSaved: () -> Unit = {}): BottomSheetView {
        val store = DefaultsStore.of(a)
        val sheet = BottomSheetView(a, "Distortion limits", "A new session starts with these. Sessions you already measured keep theirs.").apply { tag = "sheet-distortion-defaults" }
        val fields = LimitFields(a, sheet, store.distortion(),
            "Each limit is 0.1 to 30${Fmt.NB}%. The distortion warning on Results appears when a harmonic is over its limit for more than 1/3 octave, or for more than 10${Fmt.NB}% of the fit range. The built-in values are from Fielder & Benjamin (JAES 1988).")
        sheet.bar.button("Reset", KitButton.Kind.TEXT) { fields.fill(DistortionDefaults.BUILT_IN) }.tag = "dist-reset"
        sheet.bar.button("Save", KitButton.Kind.FILLED, fill = true) {
            try {
                val lim = fields.read()
                if (lim == DistortionDefaults.BUILT_IN) store.clearDistortion() else store.saveDistortion(lim)
                sheet.dismiss()
                onSaved()
                snack(a, "Distortion limits saved. New sessions start with them.")
            } catch (e: IllegalArgumentException) { fields.refuse(e.message) }
        }.tag = "dist-save"
        host(a)?.let { sheet.showIn(it) }
        return sheet
    }

    private fun host(a: Activity): FrameLayout? = a.findViewById(android.R.id.content)

    private fun snack(a: Activity, text: String) { host(a)?.let { Snackbar.show(it, Snackbar(a, text).apply { tag = "snackbar" }, a.dp(16)) } }
}

/**
 * The three fields of a distortion limits editor, H2, H3 and H4-H5 in % (tags "dist-0" to "dist-2"), then [afterFields] when given, the [note]
 * and the line that says why a value was refused ("dist-error"), added to [sheet]. One layout and one check for both editors: Settings › New
 * curves start with › Distortion limits and a session's own limits (Results › Distortion › Limits).
 */
internal class LimitFields(private val a: Activity, sheet: BottomSheetView, start: DistortionDefaults, note: String, afterFields: View? = null) {
    private val s = Tokens.of(a)
    private val h2 = numberField(sheet, "Distortion limit H2 (%)", start.h2Pct, 0)
    private val h3 = numberField(sheet, "Distortion limit H3 (%)", start.h3Pct, 1)
    private val h45 = numberField(sheet, "Distortion limit H4 and H5 (%)", start.h45Pct, 2)
    /** Why the last value was refused, in words; hidden until then. */
    val error: TextView

    init {
        afterFields?.let { sheet.add(it, topDp = 4) }
        sheet.add(Kit.text(a, note, Tokens.Type.VALUE, s.muted), topDp = 10)
        error = sheet.add(Kit.text(a, "", Tokens.Type.BODY, s.danger).apply { visibility = View.GONE; tag = "dist-error" }, topDp = 8)
    }

    private fun numberField(sheet: BottomSheetView, label: String, v: Double, i: Int): EditText {
        sheet.add(Kit.text(a, label, Tokens.Type.CAPTION, s.muted), topDp = if (i == 0) 4 else 12)
        return sheet.add(EditText(a).apply {
            setText(Fmt.plain(v)); isSingleLine = true; textSize = Tokens.Type.LEAD; setTextColor(s.ink); setHintTextColor(s.muted)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            minHeight = a.dp(Tokens.Size.TOUCH); tag = "dist-$i"
            background = Kit.shape(s.surface, a.dpF(12), s.border, a.dp(1)); setPadding(a.dp(12), 0, a.dp(12), 0)
        }, topDp = 4)
    }

    /** Puts [d] in the three fields (nothing is saved) and hides the refusal line. */
    fun fill(d: DistortionDefaults) {
        h2.setText(Fmt.plain(d.h2Pct)); h3.setText(Fmt.plain(d.h3Pct)); h45.setText(Fmt.plain(d.h45Pct)); error.visibility = View.GONE
    }

    /**
     * The limits typed, checked as SessionSettings checks them (each 0.1 to 30 %). Throws IllegalArgumentException with the reason in words
     * ("H3 limit: enter a number", "Distortion limits must be 0.10 % to 30 %.") when a value is refused.
     */
    fun read(): DistortionDefaults {
        fun d(e: EditText, what: String) = e.text.toString().trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw IllegalArgumentException("$what: enter a number")
        val lim = DistortionDefaults(d(h2, "H2 limit"), d(h3, "H3 limit"), d(h45, "H4/H5 limit"))
        lim.problem()?.let { throw IllegalArgumentException(it) }
        return lim
    }

    /** Read-only fields (a screen with nothing to save them to). */
    fun setEditable(on: Boolean) { listOf(h2, h3, h45).forEach { it.isEnabled = on } }

    /** Shows why a value was refused (nothing was saved). */
    fun refuse(reason: String?) { error.text = reason ?: "Not a valid limit"; error.visibility = View.VISIBLE }
}
