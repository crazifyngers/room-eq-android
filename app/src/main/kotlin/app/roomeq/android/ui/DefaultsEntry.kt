package app.roomeq.android.ui

import android.app.Activity
import android.content.Context
import android.text.InputType
import android.view.View
import android.view.ViewGroup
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

    /** Settings › New curves start with › Fit defaults: the fit settings sheet in defaults mode; Save keeps them for every new curve. */
    fun openFitDefaults(a: Activity, ui: Ui): FitSettingsForm {
        val store = DefaultsStore.of(a)
        lateinit var form: FitSettingsForm
        form = FitSettingsForm(a, store.fit().applyTo(FitDefaults.BASE), FitDefaults.BASE, MeasureKind.RAW, stereo = true, sideLevel = null, mode = FitSheetMode.DEFAULTS,
            present = { sh -> host(a)?.let { sh.showIn(it) } }) { s ->
            store.saveFit(FitDefaults.of(s))
            form.sheet.dismiss()
            relabel(a, "row-fit-defaults", fitDefaultsLine(a))
            snack(a, "Fit defaults saved. New curves start with them.")
        }
        host(a)?.let { form.sheet.showIn(it) }
        return form
    }

    /** Settings › New curves start with › Distortion limits: H2, H3 and H4-H5 (%, 0.1 to 30) for new sessions. */
    fun openDistortionLimits(a: Activity, ui: Ui): BottomSheetView {
        val s = Tokens.of(a)
        val store = DefaultsStore.of(a)
        val sheet = BottomSheetView(a, "Distortion limits", "A new session starts with these. Sessions you already measured keep theirs.").apply { tag = "sheet-distortion-defaults" }
        fun field(label: String, v: Double, i: Int): EditText {
            sheet.add(Kit.text(a, label, Tokens.Type.CAPTION, s.muted), topDp = if (i == 0) 4 else 12)
            return sheet.add(EditText(a).apply {
                setText(Fmt.plain(v)); isSingleLine = true; textSize = Tokens.Type.LEAD; setTextColor(s.ink); setHintTextColor(s.muted)
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                minHeight = a.dp(Tokens.Size.TOUCH); tag = "dist-$i"
                background = Kit.shape(s.surface, a.dpF(12), s.border, a.dp(1)); setPadding(a.dp(12), 0, a.dp(12), 0)
            }, topDp = 4)
        }
        val now = store.distortion()
        val h2 = field("Distortion limit H2 (%)", now.h2Pct, 0)
        val h3 = field("Distortion limit H3 (%)", now.h3Pct, 1)
        val h45 = field("Distortion limit H4 and H5 (%)", now.h45Pct, 2)
        sheet.add(Kit.text(a, "Each limit is 0.1 to 30${Fmt.NB}%. The distortion warning on Results appears when a harmonic is over its limit for more than 1/3 octave, or for more than 10${Fmt.NB}% of the fit range. The built-in values are from Fielder & Benjamin (JAES 1988).",
            Tokens.Type.VALUE, s.muted), topDp = 10)
        val err = sheet.add(Kit.text(a, "", Tokens.Type.BODY, s.danger).apply { visibility = View.GONE; tag = "dist-error" }, topDp = 8)
        sheet.bar.button("Reset", KitButton.Kind.TEXT) {
            val b = DistortionDefaults.BUILT_IN
            h2.setText(Fmt.plain(b.h2Pct)); h3.setText(Fmt.plain(b.h3Pct)); h45.setText(Fmt.plain(b.h45Pct)); err.visibility = View.GONE
        }.tag = "dist-reset"
        sheet.bar.spacer()
        sheet.bar.button("Save", KitButton.Kind.FILLED) {
            try {
                fun d(e: EditText, what: String) = e.text.toString().trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw IllegalArgumentException("$what: enter a number")
                store.saveDistortion(DistortionDefaults(d(h2, "H2 limit"), d(h3, "H3 limit"), d(h45, "H4/H5 limit")))
                sheet.dismiss()
                relabel(a, "row-distortion-limits", distortionLimitsLine(a))
                snack(a, "Distortion limits saved. New sessions start with them.")
            } catch (e: IllegalArgumentException) { err.text = e.message ?: "Not a valid limit"; err.visibility = View.VISIBLE }
        }.tag = "dist-save"
        host(a)?.let { sheet.showIn(it) }
        return sheet
    }

    private fun host(a: Activity): FrameLayout? = a.findViewById(android.R.id.content)

    private fun snack(a: Activity, text: String) { host(a)?.let { Snackbar.show(it, Snackbar(a, text).apply { tag = "snackbar" }, a.dp(16)) } }

    /** Puts the saved values on the Settings row tagged [tag] (its second line), so the row is right without rebuilding the screen. */
    private fun relabel(a: Activity, tag: String, line: String) {
        val row = host(a)?.findViewWithTag<View>(tag) as? ViewGroup ?: return
        val texts = ArrayList<TextView>()
        fun walk(v: View) { if (v is TextView) texts += v else if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
        walk(row)
        texts.getOrNull(1)?.text = line
    }
}
