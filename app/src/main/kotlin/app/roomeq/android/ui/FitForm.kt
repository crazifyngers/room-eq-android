package app.roomeq.android.ui

import android.content.Context
import android.text.InputType
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SideLevelDifference
import app.roomeq.android.ui.kit.AdvancedExpander
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitSwitch
import app.roomeq.android.ui.kit.OptionCard
import app.roomeq.android.ui.kit.SegmentedControl
import app.roomeq.android.ui.kit.Stepper
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.Trailing
import app.roomeq.android.ui.kit.ValueRow
import app.roomeq.android.ui.kit.switchRow
import kotlin.math.abs
import kotlin.math.round

/** What the fit settings sheet edits: one curve or refine pass ("Fit this curve"), or the user's defaults in Settings ("Save"). */
enum class FitSheetMode { CURVE, DEFAULTS }

/**
 * The fit settings sheet (redesign 2026-12, mockup screen 11). On top the five settings that are changed most (max filters, flatness goal,
 * max boost and max cut per filter, how the spots count, shelves); under "Advanced · N more", in the same sheet, every other fit setting with its value
 * (a tap edits it in a small sheet of its own). The ranges are the ones the app always had; [SessionSettings] checks each value again.
 *
 * [base] is what the sheet starts from, [defaults] what "Reset" goes back to. [kind] REFINE (a refine pass) shows "Max new filters" and
 * none of the settings a refine fit does not use (shelves, peak limits, error allowance, time limit). [stereo]: an Individual session
 * ("per side"; Match side levels offered when [sideLevel] supports it). In [FitSheetMode.DEFAULTS] every setting is shown and the button
 * saves. [present] shows a sheet over the screen (the small editors); [onSubmit] gets the settings when the filled button is tapped.
 */
class FitSettingsForm(
    private val ctx: Context,
    base: SessionSettings,
    private val defaults: SessionSettings,
    private val kind: MeasureKind,
    private val stereo: Boolean,
    private val sideLevel: SideLevelDifference?,
    private val mode: FitSheetMode,
    private val present: (BottomSheetView) -> Unit,
    /** Refine pass: how many filters it has already ("Added on top of the 9 filters it has"). */
    private val passFilters: Int = 0,
    private val onSubmit: (SessionSettings) -> Unit,
) {
    private val s = Tokens.of(ctx)
    private val isPass = kind == MeasureKind.REFINE
    private val raw = kind == MeasureKind.RAW || mode == FitSheetMode.DEFAULTS
    /** The settings as edited so far. */
    var settings: SessionSettings = base; private set
    /** Called after every change (the curve keeps the edited settings as its draft). */
    var onChange: ((SessionSettings) -> Unit)? = null
    /** The small editor last opened (tests type into it). */
    var lastEditor: BottomSheetView? = null; private set

    val sheet = BottomSheetView(ctx,
        if (mode == FitSheetMode.DEFAULTS) "Fit defaults" else "Fit settings",
        if (mode == FitSheetMode.DEFAULTS) "New curves start with these. Reset in a curve's fit settings goes back to them."
        else "For this ${if (isPass) "refine pass" else "curve"}. Fitting starts only when you tap the button.",
    ).apply { tag = "sheet-fit-settings" }

    private val refreshers = ArrayList<() -> Unit>()
    val advanced: AdvancedExpander
    private val error: TextView
    val submit: KitButton

    init {
        // ---- the six on top
        if (isPass) stepRow("Max new filters", "Added on top of the ${Fmt.count(passFilters, "filter")} it has · 0${Fmt.NB}to${Fmt.NB}5", "set-new-filters",
            { settings.refineMaxNewFilters.toString() }, { settings.refineMaxNewFilters > 0 }, { settings.refineMaxNewFilters < 5 },
            { change(settings.copy(refineMaxNewFilters = settings.refineMaxNewFilters - 1)) }, { change(settings.copy(refineMaxNewFilters = settings.refineMaxNewFilters + 1)) })
        else stepRow("Max filters", (if (stereo) "Per side on stereo" else "Per channel") + "; the fit may use fewer", "set-max-filters",
            { settings.maxFilters.toString() }, { settings.maxFilters > FitLimits.MIN_FILTERS }, { settings.maxFilters < FitLimits.MAX_FILTERS },
            { change(settings.copy(maxFilters = settings.maxFilters - 1)) }, { change(settings.copy(maxFilters = settings.maxFilters + 1)) })
        // the steppers go 0.5 dB / 1 dB at a time; a tap on the value types any value the app always took (flatness 0.5 to 3 dB, boost above 0 dB)
        stepRow("Flatness goal", "The teal band on the graph", "set-flatness", { "±${dbText(settings.flatnessDb)}${Fmt.NB}dB" },
            { settings.flatnessDb - FitLimits.FLATNESS_STEP_DB >= FitLimits.MIN_FLATNESS_DB - 1e-9 }, { settings.flatnessDb + FitLimits.FLATNESS_STEP_DB <= FitLimits.MAX_FLATNESS_DB + 1e-9 },
            { change(settings.copy(flatnessDb = settings.flatnessDb - FitLimits.FLATNESS_STEP_DB)) }, { change(settings.copy(flatnessDb = settings.flatnessDb + FitLimits.FLATNESS_STEP_DB)) }) {
            numberEditor("Flatness goal", "Filters are added only where the predicted result is further than this from the target (the same idea as REW's flatness target): 0.5 to 3${Fmt.NB}dB.",
                listOf(Field("Flatness goal (± dB, 0.5 to 3)", Fmt.plain(settings.flatnessDb)))) { v -> settings.copy(flatnessDb = num(v[0], "Flatness goal")) }
        }
        stepRow("Max boost per filter", "Total EQ never goes above 0${Fmt.NB}dB", "set-max-boost", { "${Fmt.plain(settings.maxBoostDb)}${Fmt.NB}dB" },
            { settings.maxBoostDb > FitLimits.MAX_BOOST_STEPPER_MIN_DB }, { settings.maxBoostDb < FitLimits.MAX_BOOST_STEPPER_MAX_DB },
            { withMaxBoost(settings.maxBoostDb - FitLimits.MAX_BOOST_STEP_DB).let { change(it) } },
            { change(settings.copy(maxBoostDb = settings.maxBoostDb + FitLimits.MAX_BOOST_STEP_DB)) }) {
            numberEditor("Max boost per filter", "Any value above 0${Fmt.NB}dB. The combined fit never goes above 0${Fmt.NB}dB, and a boost is still kept broad enough not to ring.",
                listOf(Field("Largest boost of one filter (dB, above 0)", Fmt.plain(settings.maxBoostDb)))) { v -> withMaxBoost(num(v[0], "Largest boost of one filter")) }
        }
        stepRow("Max cut per filter", "For an EQ with a small range", "set-max-cut", { "${Fmt.plain(settings.maxCutDb)}${Fmt.NB}dB" },
            { settings.maxCutDb > FitLimits.MIN_MAX_CUT_DB }, { settings.maxCutDb < FitLimits.MAX_MAX_CUT_DB },
            { change(settings.copy(maxCutDb = maxOf(FitLimits.MIN_MAX_CUT_DB, settings.maxCutDb - FitLimits.MAX_CUT_STEP_DB))) },
            { change(settings.copy(maxCutDb = minOf(FitLimits.MAX_MAX_CUT_DB, settings.maxCutDb + FitLimits.MAX_CUT_STEP_DB))) }) {
            numberEditor("Max cut per filter", "1 to 15${Fmt.NB}dB. No single filter or shelf cuts deeper than this; filters that overlap can add up to more.",
                listOf(Field("Deepest cut of one filter (dB, 1 to 15)", Fmt.plain(settings.maxCutDb)))) { v -> settings.copy(maxCutDb = num(v[0], "Deepest cut of one filter")) }
        }
        spotsRow()
        if (raw) shelvesRow()

        // ---- Advanced, in the same sheet
        advanced = sheet.advanced(expanded = false)
        valueRow("Main spot weight", null, "set-mlp", { "×${Fmt.plain(settings.mlpWeight)}" }) {
            numberEditor("Main spot weight", "How much more the main spot counts when the spots favor it: ${Fmt.plain(FitLimits.MIN_MLP_WEIGHT)} to ${Fmt.plain(FitLimits.MAX_MLP_WEIGHT)}.",
                listOf(Field("Main spot weight (1 to 3)", Fmt.plain(settings.mlpWeight)))) { v -> settings.copy(mlpWeight = num(v[0], "Main spot weight")) }
        }
        valueRow("Level alignment from", "Where the target is matched to the room", "set-align-low", { Fmt.hzUWhole(settings.alignLowHz) }) {
            numberEditor("Level alignment from", "The low end of the range where the target is matched to the room's level, at least 20${Fmt.NB}Hz.",
                listOf(Field("Level alignment from (Hz)", Fmt.plain(settings.alignLowHz)))) { v -> settings.copy(alignLowHz = num(v[0], "Level alignment from")) }
        }
        valueRow("Level alignment to", "At least 1.5 × the start, up to 20${Fmt.NB}kHz", "set-align-high", { Fmt.hzUWhole(settings.alignHighHz) }) {
            numberEditor("Level alignment to", "The high end of the range where the target is matched to the room's level, up to 20${Fmt.NB}kHz.",
                listOf(Field("Level alignment to (Hz)", Fmt.plain(settings.alignHighHz)))) { v -> settings.copy(alignHighHz = num(v[0], "Level alignment to")) }
        }
        valueRow("Level offset", "+ raises the target", "set-offset", { Fmt.dbSignedU(settings.levelOffsetDb) }) {
            numberEditor("Level offset", "The 0${Fmt.NB}dB line is the target moved to the room's average level over the alignment range, plus this offset (−12 to +12${Fmt.NB}dB).",
                listOf(Field("Level offset (dB, + raises the target)", Fmt.plain(settings.levelOffsetDb), signed = true))) { v -> settings.copy(levelOffsetDb = num(v[0], "Level offset")) }
        }
        valueRow("Smoothing before the fit", null, "set-smoothing", { FitText.smoothingName(settings.smoothingScale) }) { smoothingPicker() }
        switch("Narrow bass filters", "Q up to 10 below 200${Fmt.NB}Hz", "set-narrow-bass", { settings.narrowBass }) { on -> settings.copy(narrowBass = on) }
        if (raw) {
            valueRow("Shelf: deepest cut", "Up to the max cut per filter", "set-shelf-cut", { Fmt.withUnit(Fmt.plain(shelfCutInUse()), "dB") }) {
                numberEditor("Shelf: deepest cut", "0${Fmt.NB}dB to the max cut per filter.", listOf(Field("Shelf: deepest cut (dB, 0 to the filter limit)", Fmt.plain(shelfCutInUse())))) { v ->
                    val cut = num(v[0], "Shelf deepest cut")
                    require(cut <= settings.maxCutDb) { "Shelf cut limit must be 0 to ${Fmt.plain(settings.maxCutDb)}${Fmt.NB}dB, the max cut per filter." }
                    // Done on the shown value changes nothing: it must not store the max cut over the shelf's own limit.
                    if (cut == shelfCutInUse()) settings else settings.copy(shelfMaxCutDb = cut)
                }
            }
            valueRow("Shelf: largest boost", "Up to the max boost per filter", "set-shelf-boost", { Fmt.withUnit(Fmt.plain(settings.shelfMaxBoostDb), "dB") }) {
                numberEditor("Shelf: largest boost", "0${Fmt.NB}dB to the max boost per filter.", listOf(Field("Shelf: largest boost (dB, 0 to the filter limit)", Fmt.plain(settings.shelfMaxBoostDb)))) { v ->
                    settings.copy(shelfMaxBoostDb = num(v[0], "Shelf largest boost"))
                }
            }
            valueRow("Peak limit, first choice", "For \"Fewest filters\"", "set-peak", { Fmt.withUnit(Fmt.plainDb(settings.peakAllowDb), "dB") }) {
                numberEditor("Peak limit, first choice", PEAK_HELP, listOf(Field("Peak limit, first choice (dB, 0 to 6)", Fmt.plain(settings.peakAllowDb)))) { v ->
                    settings.copy(peakAllowDb = num(v[0], "Peak limit, first choice"))
                }
            }
            valueRow("Peak limit, second choice", "Empty follows the flatness goal", "set-peak-goal",
                { settings.peakAllowGoalDb?.let { Fmt.withUnit(Fmt.plainDb(it), "dB") } ?: "follows the flatness goal (${Fmt.withUnit(dbText(settings.flatnessDb), "dB")})" }) {
                numberEditor("Peak limit, second choice", PEAK_HELP, listOf(Field("Peak limit, second choice (dB, 0 to 6, or empty)", settings.peakAllowGoalDb?.let { Fmt.plain(it) } ?: "", hint = "follows the flatness goal (${Fmt.plain(settings.flatnessDb)})"))) { v ->
                    settings.copy(peakAllowGoalDb = v[0].trim().let { t -> if (t.isEmpty()) null else (t.toDoubleOrNull() ?: throw IllegalArgumentException("Peak limit, second choice: enter a number or leave it empty")) })
                }
            }
            valueRow("Bass-weighted error allowance", null, "set-tolerance", { Fmt.withUnit(Fmt.plainDb(settings.rmsToleranceDb), "dB") }) {
                numberEditor("Bass-weighted error allowance", "How much higher than the most accurate fit's bass-weighted error (average error, with the bass counting most) the two fewest-filters fits may be: 0 to 1${Fmt.NB}dB.",
                    listOf(Field("Bass-weighted-error allowance (dB, 0 to 1)", Fmt.plain(settings.rmsToleranceDb)))) { v -> settings.copy(rmsToleranceDb = num(v[0], "Bass-weighted-error allowance")) }
            }
            valueRow("Time limit for fitting", null, "set-time-limit", { settings.fitTimeLimitSec?.let { "$it${Fmt.NB}s" } ?: "Off" }) { timeLimitEditor() }
        }
        val showSides = if (mode == FitSheetMode.DEFAULTS) true else stereo && !isPass && sideLevel?.supported == true
        if (showSides) switch("Match side levels", if (mode == FitSheetMode.DEFAULTS) "Stereo Individual only" else "${sideLevel!!.text()}. Lowers the louder side, never a boost.",
            "set-match-sides", { settings.matchSideLevels }) { on -> settings.copy(matchSideLevels = on) }

        error = sheet.add(Kit.text(ctx, "", Tokens.Type.BODY, s.danger).apply { visibility = View.GONE; tag = "fit-error" }, topDp = 8)

        // ---- the bar: Reset (to the user's defaults), then the one filled button
        sheet.bar.button("Reset", KitButton.Kind.TEXT) { change(if (mode == FitSheetMode.DEFAULTS) FitDefaults.BUILT_IN.applyTo(settings) else reset(settings)) }.tag = "fit-reset"
        submit = sheet.bar.button(if (mode == FitSheetMode.DEFAULTS) "Save" else if (isPass) "Fit this refine pass" else "Fit this curve", KitButton.Kind.FILLED, fill = true) {
            try { onSubmit(settings) } catch (e: IllegalArgumentException) { showError(e.message) }
        }.apply { tag = if (mode == FitSheetMode.DEFAULTS) "defaults-save" else "fit-again" }
        refresh()
    }

    /** [s] with the defaults' fit settings (a refine pass keeps its own number of new filters). */
    private fun reset(s: SessionSettings): SessionSettings = FitDefaults.of(defaults).applyTo(s)

    private fun showError(m: String?) { error.text = m ?: "Not a valid setting"; error.visibility = View.VISIBLE }

    private fun change(next: SessionSettings) {
        settings = next; error.visibility = View.GONE
        refresh(); onChange?.invoke(next)
    }

    private fun refresh() = refreshers.forEach { it() }

    private fun shelvesValue() = SHELVES.first { it.second == settings.allowLowShelf && it.third == settings.allowHighShelf }.first

    /** [settings] with the max boost per filter [mb]; the shelf's largest boost comes down with it when it would be over the new limit. */
    private fun withMaxBoost(mb: Double) = settings.copy(maxBoostDb = mb, shelfMaxBoostDb = minOf(settings.shelfMaxBoostDb, FitLimits.maxShelfBoostDb(mb)))

    /** The shelf's deepest cut as the fit uses it: never past the max cut. The stored value is kept, so raising the max cut brings it back. */
    private fun shelfCutInUse() = minOf(settings.shelfMaxCutDb, settings.maxCutDb)

    /**
     * "Allow shelves": the switch turns both shelves on or off (the mockup's control); a tap on the row picks low and high, low only, high
     * only or none, the four choices the app always had (two switches before the redesign). The value under the label says which.
     */
    private fun shelvesRow() {
        val sw = KitSwitch(ctx, settings.allowLowShelf || settings.allowHighShelf).apply {
            tag = "set-shelves-switch"; contentDescription = "Allow shelves"
            onChange = { on -> change(settings.copy(allowLowShelf = on, allowHighShelf = on)) }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Switch::class.java.name; info.isCheckable = true; info.isChecked = checked
                }
            }
        }
        val row = ValueRow(ctx, "Allow shelves", shelvesValue(), trailing = Trailing.Control(sw), inSheet = true) { shelvesPicker() }.apply { tag = "set-shelves" }
        sheet.row(row)
        refreshers += { row.setValue(shelvesValue()); sw.checked = settings.allowLowShelf || settings.allowHighShelf }
    }

    /** Which shelves the fit may try: both, low only, high only or none. */
    private fun shelvesPicker() {
        val ed = BottomSheetView(ctx, "Shelves", "A shelf is only tried where the response stays above (or below) the target for at least half an octave at that end of the fit range.").apply { tag = "sheet-shelves" }
        SHELVES.forEachIndexed { i, (name, low, high) ->
            ed.add(OptionCard(ctx, name, null, low == settings.allowLowShelf && high == settings.allowHighShelf) {
                ed.dismiss(); change(settings.copy(allowLowShelf = low, allowHighShelf = high))
            }.apply { tag = "shelves-$i" }, topDp = if (i == 0) 4 else 8)
        }
        ed.bar.button("Cancel", KitButton.Kind.TEXT) { ed.dismiss() }.tag = "field-cancel"
        lastEditor = ed
        present(ed)
    }

    /** A stepper row; [onValueTap] (when given) makes the value itself a 48 dp tap target that opens an editor to type any valid value. */
    private fun stepRow(label: String, hint: String, tag: String, value: () -> String, canMinus: () -> Boolean, canPlus: () -> Boolean, minus: () -> Unit, plus: () -> Unit,
                        onValueTap: (() -> Unit)? = null) {
        val st = Stepper(ctx, value(), label, { if (canMinus()) minus() }, { if (canPlus()) plus() })
        st.valueView.tag = "$tag-value"
        if (onValueTap != null) st.valueView.apply {
            minHeight = ctx.dp(Tokens.Size.TOUCH); isClickable = true; isFocusable = true; background = Kit.ripple(null)
            setOnClickListener { onValueTap() }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "Type the $label"))
                }
            }
        }
        val row = ValueRow(ctx, label, hint, trailing = Trailing.Control(st), inSheet = true).apply { this.tag = tag }
        sheet.row(row)
        refreshers += { st.setValue(value()); st.setLimits(canMinus(), canPlus()) }
    }

    /** "Spots": favor the main spot (×weight) or count the whole room equally. */
    private fun spotsRow() {
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, ctx.dp(10), 0, ctx.dp(6)); tag = "set-spots" }
        box.addView(Kit.text(ctx, "Spots", Tokens.Type.ROW_LABEL, s.ink, medium = true))
        var seg: SegmentedControl? = null
        fun labels() = listOf("Favor main spot ×${Fmt.plain(settings.mlpWeight)}", "Whole room equal")
        fun build() {
            seg?.let { box.removeView(it) }
            seg = SegmentedControl(ctx, labels(), if (settings.combineMode == CombineMode.SEAT) 0 else 1) { i ->
                change(settings.copy(combineMode = if (i == 0) CombineMode.SEAT else CombineMode.ROOM))
            }
            box.addView(seg, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(6) })
        }
        build()
        sheet.row(box)
        var shown = labels() to settings.combineMode
        refreshers += { val now = labels() to settings.combineMode; if (now != shown) { shown = now; build() } }
    }

    private fun valueRow(label: String, hint: String?, tag: String, value: () -> String, onTap: () -> Unit) {
        val row = ValueRow(ctx, label, hint, trailing = Trailing.Value(value()), inSheet = true) { onTap() }.apply { this.tag = tag }
        advanced.row(row)
        refreshers += { (row.trailingView as? TextView)?.text = value() }
    }

    private fun switch(label: String, hint: String, tag: String, on: () -> Boolean, set: (Boolean) -> SessionSettings) {
        val row = switchRow(ctx, label, hint, on(), inSheet = true) { v -> change(set(v)) }.apply { this.tag = tag }
        advanced.row(row)
        refreshers += { (row.trailingView as? KitSwitch)?.checked = on() }
    }

    private class Field(val label: String, val text: String, val signed: Boolean = false, val hint: String = "")

    /** A number, or the reason in the words the app always used ("Main spot weight: enter a number"). */
    private fun num(t: String, what: String): Double = t.trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw IllegalArgumentException("$what: enter a number")

    /**
     * The small editor of one Advanced setting: [fields] as text boxes, Cancel and Done. Done builds the settings with [build] (which
     * throws IllegalArgumentException with the reason when a value is not valid; SessionSettings checks every range) and closes.
     */
    private fun numberEditor(title: String, help: String, fields: List<Field>, extra: View? = null, build: (List<String>) -> SessionSettings) {
        val ed = BottomSheetView(ctx, title, help).apply { tag = "sheet-edit" }
        val boxes = fields.mapIndexed { i, f ->
            ed.add(Kit.text(ctx, f.label, Tokens.Type.CAPTION, s.muted), topDp = if (i == 0) 4 else 12)
            ed.add(EditText(ctx).apply {
                setText(f.text); hint = f.hint; isSingleLine = true; textSize = Tokens.Type.LEAD; setTextColor(s.ink); setHintTextColor(s.muted)
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or (if (f.signed) InputType.TYPE_NUMBER_FLAG_SIGNED else 0)
                minHeight = ctx.dp(Tokens.Size.TOUCH); tag = "field-$i"
                background = Kit.shape(s.surface, ctx.dpF(12), s.border, ctx.dp(1)); setPadding(ctx.dp(12), 0, ctx.dp(12), 0)
            }, topDp = 4)
        }
        extra?.let { ed.add(it, topDp = 8) }
        val err = ed.add(Kit.text(ctx, "", Tokens.Type.BODY, s.danger).apply { visibility = View.GONE; tag = "field-error" }, topDp = 8)
        ed.bar.button("Cancel", KitButton.Kind.TEXT) { ed.dismiss() }.tag = "field-cancel"
        ed.bar.button("Done", KitButton.Kind.FILLED, fill = true) {
            try {
                val next = build(boxes.map { it.text.toString() })
                ed.dismiss(); change(next)
            } catch (e: IllegalArgumentException) { err.text = e.message ?: "Not a valid setting"; err.visibility = View.VISIBLE }
        }.tag = "field-done"
        lastEditor = ed
        present(ed)
    }

    /** "Time limit for fitting": off (the fit takes as long as the search needs) or on with a number of seconds, 5 to 3600. */
    private fun timeLimitEditor() {
        var on = settings.fitTimeLimitSec != null
        val sw = switchRow(ctx, "Time limit", "On: after this long the fit stops searching and uses the fit found so far", on, inSheet = true) { v -> on = v }.apply { tag = "time-limit-on" }
        numberEditor("Time limit for fitting", "Off: the fit takes as long as the search needs.", listOf(Field("Time limit (seconds, 5 to 3600)", (settings.fitTimeLimitSec ?: FitLimits.DEFAULT_TIME_LIMIT_S).toString())), extra = sw) { v ->
            settings.copy(fitTimeLimitSec = if (!on) null else (v[0].trim().toIntOrNull()?.takeIf { it in FitLimits.MIN_TIME_LIMIT_S..FitLimits.MAX_TIME_LIMIT_S }
                ?: throw IllegalArgumentException("Time limit for fitting: enter whole seconds, 5 to 3600")))
        }
    }

    /** "Smoothing before the fit": Standard, Smoother, Finer (an older file's other value is shown as its multiplier). */
    private fun smoothingPicker() {
        val ed = BottomSheetView(ctx, "Smoothing before the fit", "Standard smoothing is 1/48 octave in the bass, widening to 1/3 octave in the treble. Smoother and Finer scale that width.").apply { tag = "sheet-smoothing" }
        val opts = FitText.SMOOTHING.map { it.second }.let { if (settings.smoothingScale in it) it else it + settings.smoothingScale }
        opts.forEachIndexed { i, v ->
            ed.add(OptionCard(ctx, FitText.smoothingName(v), null, v == settings.smoothingScale) { ed.dismiss(); change(settings.copy(smoothingScale = v)) }.apply { tag = "smoothing-$i" }, topDp = if (i == 0) 4 else 8)
        }
        ed.bar.button("Cancel", KitButton.Kind.TEXT) { ed.dismiss() }.tag = "field-cancel"
        lastEditor = ed
        present(ed)
    }

    companion object {
        /** The shelf choices: name, low shelf allowed, high shelf allowed. */
        val SHELVES = listOf(Triple("Low and high shelf", true, true), Triple("Low shelf only", true, false), Triple("High shelf only", false, true), Triple("No shelves", false, false))

        /** A dB value with one decimal ("1.5"), or as typed when it has more ("1.25"), so a typed value is never shown rounded. */
        fun dbText(v: Double): String = if (abs(v * 10 - round(v * 10)) < 1e-9) Fmt.plainDb(v) else Fmt.plain(v)

        private const val PEAK_HELP = "How much higher than the most accurate fit's leftover peak a fewest-filters fit may leave: 0 to 6${Fmt.NB}dB. The second limit follows the flatness goal when it is empty."

        /** The fit settings in one line, for the row that opens this sheet: "≤ 15 filters · ±1.5 dB · boost ≤ 5 dB · cut ≤ 15 dB · shelves · main ×2". */
        fun summary(st: SessionSettings, stereo: Boolean, isPass: Boolean, passFilters: Int = 0): String {
            val parts = ArrayList<String>()
            parts += if (isPass) "≤${Fmt.NB}${passFilters + st.refineMaxNewFilters} filters (${st.refineMaxNewFilters} new)" else "≤${Fmt.NB}${st.maxFilters} filters" + if (stereo) " per side" else ""
            parts += "±${dbText(st.flatnessDb)}${Fmt.NB}dB"
            parts += "boost ≤${Fmt.NB}${Fmt.plain(st.maxBoostDb)}${Fmt.NB}dB"
            parts += "cut ≤${Fmt.NB}${Fmt.plain(st.maxCutDb)}${Fmt.NB}dB"
            if (!isPass) parts += when {
                st.allowLowShelf && st.allowHighShelf -> "shelves"
                st.allowLowShelf -> "low shelf"
                st.allowHighShelf -> "high shelf"
                else -> "no shelves"
            }
            parts += if (st.combineMode == CombineMode.SEAT) "main ×${Fmt.plain(st.mlpWeight)}" else "whole room"
            return parts.joinToString(" · ")
        }

    }
}

/** Wording shared by the fit screens (live fit and saved session): host-testable, no Android classes. */
object FitText {
    /** The one definition of MLP, shown wherever the term appears. */
    const val MLP_DEFINITION = "The main spot is where you usually listen. \"Favor the main spot\" counts it more than the other spots; \"Whole room\" counts every spot equally."

    val SMOOTHING = listOf("Standard" to 1.0, "Smoother (2× as wide)" to 2.0, "Finer (half as wide)" to 0.5)

    fun weightingOptions(mlpWeight: Double): List<String> = listOf("Favor the main spot (counts ×${Fmt.plain(mlpWeight)})", "Whole room (all spots equal)")

    /** The weighting of [s] as the options above name it. */
    fun weighting(s: SessionSettings): String = if (s.combineMode == CombineMode.SEAT) weightingOptions(s.mlpWeight)[0] else weightingOptions(s.mlpWeight)[1]

    /** \"Standard\", \"Smoother (2× as wide)\", \"Finer (half as wide)\" (a value from an older file shows as its multiplier). */
    fun smoothingName(scale: Double): String = SMOOTHING.firstOrNull { it.second == scale }?.first ?: "${Fmt.plain(scale)}× as wide"

    private val RAW_RATE = Regex("(\\d{4,6}) Hz")
    /** A capture line stored with a raw sample rate ("48000 Hz") shown with the formatter ("48 kHz"). */
    fun captureLine(info: String): String = RAW_RATE.replace(info) { Fmt.hzU(it.groupValues[1].toDouble()) }

    /** Non-breaking space between a number and dB / Hz / kHz / ms / % in [s] (names built by the engine use a plain space). */
    fun nbUnits(s: String): String = UNITS.replace(s) { m -> m.groupValues[1] + Fmt.NB + m.groupValues[2] }.replace(WITHIN, "within${Fmt.NB}")
    private val WITHIN = Regex("within (?=\\d)")
    private val UNITS = Regex("(\\d) (dB|Hz|kHz|ms|%)")

    /** A date/time from Fmt with a non-breaking space before AM/PM so it never wraps between the time and AM/PM. */
    fun noWrapTime(s: String): String = AMPM.replace(s) { m -> Fmt.NB + m.groupValues[1] }
    private val AMPM = Regex("[ \u202F](AM|PM)")
    fun dateTime(ms: Long): String = noWrapTime(Fmt.dateTime12(ms))
    fun timeShort(ms: Long): String = noWrapTime(Fmt.timeShort12(ms))

    /** Filter type names; the space in \"High shelf\" does not break, so a table cell never wraps it. */
    fun typeName(t: app.roomeq.android.core.fit.BandType): String = ResultsView.typeName(t).replace(' ', '\u00A0')

    /** One filter in one line: \"Peak 63 Hz, +3.0 dB, Q 4.2\". */
    fun filterLine(b: app.roomeq.android.core.fit.Band): String = "${typeName(b.type)} ${Fmt.hzU(b.frequency)}, ${Fmt.dbSignedU(b.gain)}, Q${Fmt.NB}${Fmt.q(b.q)}"

    /**
     * Compare-table column heading for the choices [keys] (more than one = the same filters): the choice's full name, so the same
     * words as the choice list; [tight] and [goal] are the two peak allowances as plain numbers ("1.0"). [nameOf] names a picked row.
     */
    fun compareTitle(keys: List<String>, tight: String, goal: String, nameOf: (String) -> String): String = when {
        keys == listOf(SessionMath.OPTION_ACCURATE) -> "Most${Fmt.NB}accurate"
        keys == listOf(SessionMath.OPTION_TIGHT) -> "Fewest filters, peaks within $tight${Fmt.NB}dB"
        keys == listOf(SessionMath.OPTION_GOAL) -> "Fewest filters, peaks within $goal${Fmt.NB}dB"
        keys.toSet() == setOf(SessionMath.OPTION_TIGHT, SessionMath.OPTION_GOAL) ->
            if (tight == goal) "Fewest filters, peaks within $tight${Fmt.NB}dB (same${Fmt.NB}result)"
            else "Fewest filters, peaks within $tight${Fmt.NB}dB or $goal${Fmt.NB}dB (same${Fmt.NB}result)"
        else -> keys.joinToString(" = ") { k -> nbUnits(nameOf(k)) }
    }

    /** What the selected choice is, in terms of the other fits, without repeating its own name. */
    fun explanation(key: String, rmsToleranceDb: Double, tightDb: Double, goalDb: Double): String = when (val k = SessionMath.normaliseOption(key)) {
        SessionMath.OPTION_ACCURATE -> "The lowest bass-weighted error of all the fits tried. It uses the most filters."
        SessionMath.OPTION_TIGHT -> fewest(rmsToleranceDb, tightDb)
        SessionMath.OPTION_GOAL -> fewest(rmsToleranceDb, goalDb)
        else -> "Exactly the number of filters you picked in the table."
    }

    private fun fewest(rms: Double, peak: Double) = "As few filters as possible, while the bass-weighted error stays within ${Fmt.withUnit(Fmt.plainDb(rms), "dB")} of Most accurate and no peak left after the fit is more than ${Fmt.withUnit(Fmt.plainDb(peak), "dB")} higher than Most accurate leaves."

    /** The body of the Apply dialog (both call sites): short, no parenthetical. */
    fun applyBody(speaker: String): String =
        "Replaces this app's fit on $speaker and restarts the music playing now; other filters stay as they are. Undo restores the previous setup."

    /** Engine notes that use search jargon, in plain words. */
    fun plainNote(n: String): String = when {
        n.startsWith("Not tried: ") -> {
            val what = n.removePrefix("Not tried: ").substringBefore(" (")
            "Shelf layouts skipped: $what. A shelf is only tried where it is allowed and the response stays on one side of the target for half an octave at that end."
        }
        else -> n
    }
}
