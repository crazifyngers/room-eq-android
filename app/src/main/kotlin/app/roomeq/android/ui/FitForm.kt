package app.roomeq.android.ui

import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.fit.Ringing
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionSettings

/**
 * The fit settings (everything but the target curve), shared by the live fit and a saved session's re-fit. The common ones are
 * in the card; the rarely changed ones (goal, level, smoothing, shelves, tolerance, narrow filters, distortion limits) are in a
 * closed "Advanced" group. [card] is the card the form sits in (content after the form goes on there).
 */
class FitForm(private val ui: Ui, private val kind: MeasureKind, card: Section, perSide: Boolean = false) {
    private val smoothing = FitText.SMOOTHING
    private var changed: (() -> Unit)? = null

    private val combine: Spinner = ui.spinner("Weighting of spots", FitText.weightingOptions(2.0))
    private val mlp: EditText = ui.edit("Main spot weight (1 to 3)", "2")
    private val maxFilters: EditText = ui.edit("Maximum filters ${if (perSide) "per side" else "per channel"} (1 to 20; the fit may use fewer)", "10", number = true)
    private val newFilters: EditText? = if (kind == MeasureKind.REFINE) ui.edit("New filters the refine may add (0 to 5)", "0", number = true) else null

    private val flatness: EditText
    private val alignLow: EditText
    private val alignHigh: EditText
    private val offset: EditText
    private val smooth: Spinner
    private val lowShelf: CheckBox?
    private val highShelf: CheckBox?
    private val shelfCut: EditText?
    private val shelfBoost: EditText?
    private val maxBoost: EditText
    private val narrowBass: CheckBox
    private val tolerance: EditText?
    private val peakAllow: EditText?
    private val peakAllowGoal: EditText?
    private val distH2: EditText
    private val distH3: EditText
    private val distH45: EditText
    private val timeLimitOn: CheckBox?
    private val timeLimit: EditText?

    init {
        mlp.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        ui.caption(FitText.MLP_DEFINITION)
        mlp.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) = relabelWeighting()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        ui.nestedCollapsible("Advanced", "Smoothing, peak limits, distortion limits")
        flatness = ui.edit("Flatness goal (± dB, 0.5 to 3)", "1.5", number = true)
        ui.caption("Filters are added only where the predicted result is further than this from the target (the same idea as REW's flatness target).")
        alignLow = ui.edit("Level alignment from (Hz)", "300", number = true)
        alignHigh = ui.edit("Level alignment to (Hz)", "3000", number = true)
        offset = ui.edit("Level offset (dB, + raises the target)", "0", number = true, signed = true)
        ui.caption("The 0 dB line is the target curve moved to the measurement's average level over this range, plus the offset.")
        smooth = ui.spinner("Smoothing before the fit", smoothing.map { it.first })
        ui.caption("Standard smoothing is 1/48 octave in the bass, widening to 1/3 octave in the treble. Smoother and Finer scale that width.")
        maxBoost = ui.edit("Largest boost of one filter (dB, above 0)", "3", number = true)
        ui.caption("The combined fit never goes above 0 dB, and a boost is still kept broad enough not to ring. A larger boost needs the room to give the data for it.")
        if (kind == MeasureKind.RAW) {
            lowShelf = ui.check("Allow a low shelf", true)
            highShelf = ui.check("Allow a high shelf", true)
            shelfCut = ui.edit("Shelf: deepest cut (dB, 0 to 15)", "15", number = true)
            shelfBoost = ui.edit("Shelf: largest boost (dB, 0 to the filter limit)", "3", number = true)
            ui.caption("A shelf is only tried where the response stays above (or below) the target for at least half an octave at that end of the fit range.")
            tolerance = ui.edit("Bass-weighted-error allowance (dB, 0 to 1)", "0.3", number = true)
            ui.caption("How much higher than the most accurate fit's bass-weighted error (average error, with the bass counting most) the two fewest-filters fits may be. Each of their filters is then widened as far as the data allows.")
            peakAllow = ui.edit("Peak limit, first choice (dB, 0 to 6)", "1", number = true)
            peakAllowGoal = ui.edit("Peak limit, second choice (dB, 0 to 6, or empty)", "", number = true)
            ui.caption("How much higher than the most accurate fit's peak left after the fit a fewest-filters fit may leave. The second limit follows the flatness goal until you type a value.")
        } else { lowShelf = null; highShelf = null; shelfCut = null; shelfBoost = null; tolerance = null; peakAllow = null; peakAllowGoal = null }
        if (kind == MeasureKind.RAW) {
            val on = ui.check("Time limit for fitting", false)
            val secs = ui.edit("Time limit (seconds, 5 to 3600)", "30", number = true)
            ui.caption("Off: the fit takes as long as the search needs. On: after this long the fit stops searching, uses the fit found so far and says so.")
            secs.isEnabled = false; secs.alpha = 0.4f   // a switched-off field looks off, like the disabled buttons
            on.setOnCheckedChangeListener { _, checked -> secs.isEnabled = checked && on.isEnabled; secs.alpha = if (secs.isEnabled) 1f else 0.4f; changed?.invoke() }
            timeLimitOn = on; timeLimit = secs
        } else { timeLimitOn = null; timeLimit = null }
        narrowBass = ui.check("Narrow filters below 200 Hz (Q up to 10)", true)
        ui.caption("Off: every filter is limited to Q ${Fmt.plain(app.roomeq.android.core.fit.FitConfig.DEFAULT_WIDE_ONLY_MAX_Q)}. Either way, boost filters must ring out within 500${Fmt.NB}ms, so very narrow boosts are not used.")
        distH2 = ui.edit("Distortion limit H2 (%)", "3", number = true)
        distH3 = ui.edit("Distortion limit H3 (%)", "1", number = true)
        distH45 = ui.edit("Distortion limit H4 and H5 (%)", "0.5", number = true)
        ui.caption("The distortion warning on the Results screen appears when a harmonic is over its limit for more than 1/3 octave, or for more than 10${Fmt.NB}% of the fit range. Defaults are from Fielder & Benjamin (JAES 1988).")
        ui.resume(card)
    }

    /** [base] with every field read from the form (throws NumberFormatException / IllegalArgumentException with the reason). */
    fun read(base: SessionSettings): SessionSettings {
        fun d(e: EditText, what: String) = e.text.toString().trim().toDoubleOrNull() ?: throw IllegalArgumentException("$what: enter a number")
        return base.copy(
            combineMode = if (combine.selectedItemPosition == 0) CombineMode.SEAT else CombineMode.ROOM,
            mlpWeight = d(mlp, "Main spot weight"),
            maxFilters = maxFilters.text.toString().trim().toIntOrNull()?.also { require(it in 1..20) { "Maximum filters: 1 to 20" } } ?: throw IllegalArgumentException("Maximum filters: enter a whole number, 1 to 20"),
            maxBoostDb = d(maxBoost, "Largest boost of one filter"),
            refineMaxNewFilters = newFilters?.text?.toString()?.trim()?.toIntOrNull() ?: base.refineMaxNewFilters,
            flatnessDb = d(flatness, "Flatness goal"),
            alignLowHz = d(alignLow, "Level alignment from"), alignHighHz = d(alignHigh, "Level alignment to"),
            levelOffsetDb = d(offset, "Level offset"),
            smoothingScale = smoothing[smooth.selectedItemPosition].second,
            allowLowShelf = lowShelf?.isChecked ?: base.allowLowShelf,
            allowHighShelf = highShelf?.isChecked ?: base.allowHighShelf,
            shelfMaxCutDb = shelfCut?.let { d(it, "Shelf deepest cut") } ?: base.shelfMaxCutDb,
            shelfMaxBoostDb = shelfBoost?.let { d(it, "Shelf largest boost") } ?: base.shelfMaxBoostDb,
            narrowBass = narrowBass.isChecked,
            rmsToleranceDb = tolerance?.let { d(it, "Bass-weighted-error allowance") } ?: base.rmsToleranceDb,
            peakAllowDb = peakAllow?.let { d(it, "Peak limit, first choice") } ?: base.peakAllowDb,
            peakAllowGoalDb = if (peakAllowGoal == null) base.peakAllowGoalDb else peakAllowGoal.text.toString().trim().let { t -> if (t.isEmpty()) null else (t.toDoubleOrNull() ?: throw IllegalArgumentException("Peak limit, second choice: enter a number or leave it empty")) },
            fitTimeLimitSec = if (timeLimitOn?.isChecked == true) (timeLimit!!.text.toString().trim().toIntOrNull()?.takeIf { it in 5..3600 } ?: throw IllegalArgumentException("Time limit for fitting: enter whole seconds, 5 to 3600")) else null,
            distH2Pct = d(distH2, "H2 limit"), distH3Pct = d(distH3, "H3 limit"), distH45Pct = d(distH45, "H4/H5 limit"),
        )
    }

    fun show(s: SessionSettings) {
        mlp.setText(Fmt.plain(s.mlpWeight)); relabelWeighting()
        combine.setSelection(if (s.combineMode == CombineMode.SEAT) 0 else 1)
         maxFilters.setText(s.maxFilters.toString()); maxBoost.setText(Fmt.plain(s.maxBoostDb)); newFilters?.setText(s.refineMaxNewFilters.toString())
        flatness.setText(Fmt.plain(s.flatnessDb)); alignLow.setText(Fmt.plain(s.alignLowHz)); alignHigh.setText(Fmt.plain(s.alignHighHz)); offset.setText(Fmt.plain(s.levelOffsetDb))
        smooth.setSelection(smoothing.indexOfFirst { it.second == s.smoothingScale }.coerceAtLeast(0))
        lowShelf?.isChecked = s.allowLowShelf; highShelf?.isChecked = s.allowHighShelf
        shelfCut?.setText(Fmt.plain(s.shelfMaxCutDb)); shelfBoost?.setText(Fmt.plain(s.shelfMaxBoostDb))
        narrowBass.isChecked = s.narrowBass; tolerance?.setText(Fmt.plain(s.rmsToleranceDb))
        peakAllow?.setText(Fmt.plain(s.peakAllowDb)); peakAllowGoal?.setText(s.peakAllowGoalDb?.let { Fmt.plain(it) } ?: ""); peakAllowGoal?.hint = "follows the flatness goal (${Fmt.plain(s.flatnessDb)})"
        timeLimitOn?.isChecked = s.fitTimeLimitSec != null; timeLimit?.setText((s.fitTimeLimitSec ?: 30).toString()); timeLimit?.isEnabled = s.fitTimeLimitSec != null; timeLimit?.alpha = if (s.fitTimeLimitSec != null) 1f else 0.4f
        distH2.setText(Fmt.plain(s.distH2Pct)); distH3.setText(Fmt.plain(s.distH3Pct)); distH45.setText(Fmt.plain(s.distH45Pct))
    }

    /** The first weighting option names the current MLP multiplier (\"MLP counts ×2\"). */
    private fun relabelWeighting() {
        val w = mlp.text.toString().trim().toDoubleOrNull() ?: return
        val sel = combine.selectedItemPosition.coerceAtLeast(0)
        with(ui) { combine.setItems(FitText.weightingOptions(w), sel) }
    }

    /** Every text field of the form but the time limit (which follows its own checkbox): one list for the change watcher and for enabling, so a field cannot be left out of one. */
    private val edits get() = listOfNotNull(mlp, maxFilters, maxBoost, newFilters, flatness, alignLow, alignHigh, offset, shelfCut, shelfBoost, tolerance, peakAllow, peakAllowGoal, distH2, distH3, distH45)

    /** Runs [cb] whenever a field changes (typing, ticking, picking). A spinner also reports its first pick, so compare values, not events. */
    fun onChange(cb: () -> Unit) {
        changed = cb
        val watcher = object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) = cb()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        }
        (edits + listOfNotNull(timeLimit)).forEach { it.addTextChangedListener(watcher) }
        listOfNotNull(lowShelf, highShelf, narrowBass).forEach { it.setOnCheckedChangeListener { _, _ -> cb() } }
        val pick = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = cb()
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        combine.onItemSelectedListener = pick; smooth.onItemSelectedListener = pick
    }

    fun setEnabled(on: Boolean) {
        edits.forEach { it.isEnabled = on }
        listOfNotNull(lowShelf, highShelf, narrowBass, timeLimitOn).forEach { it.isEnabled = on }
        timeLimit?.isEnabled = on && timeLimitOn?.isChecked == true; timeLimit?.alpha = if (timeLimit?.isEnabled == true) 1f else 0.4f
        combine.isEnabled = on; smooth.isEnabled = on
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
