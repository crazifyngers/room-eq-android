package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombinePositions
import app.roomeq.android.core.analysis.CombineResult
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.analysis.PositionInput
import app.roomeq.android.core.analysis.SmoothingLaw
import app.roomeq.android.core.analysis.VariableSmoothing
import app.roomeq.android.core.fit.ApoExport
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.core.fit.FitControl
import app.roomeq.android.core.fit.FitProgress
import app.roomeq.android.core.analysis.SnrCheck
import app.roomeq.android.core.fit.FitConfig
import app.roomeq.android.core.fit.FitRange
import app.roomeq.android.core.fit.FitResult
import app.roomeq.android.core.fit.HighPassModel
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.ma.HighPass
import app.roomeq.android.core.fit.PeqFitter
import app.roomeq.android.core.fit.ResponseSmoother
import app.roomeq.android.core.target.TargetLevel
import app.roomeq.android.core.fit.LogGrid as FitGrid

/** Combine positions, smooth, align the target, fit or refine. Pure functions over core. */
object SessionMath {
    /** The variable smoothing (1/48 oct <= 100 Hz, 1/6 @ 1 kHz, 1/3 >= 10 kHz, energy, Gaussian) plugged into the fitter. */
    val smoother = ResponseSmoother { f, db -> VariableSmoothing.smooth(f, db) }

    /** Full range, limited only by the mic calibration (user request: full-range correction). Without a cal file: 20 Hz-20 kHz, relative. */
    fun fitRange(cal: MicCal?): FitRange =
        if (cal != null) FitRange.of(cal.minHz, cal.maxHz).intersect(FitRange(10.0, 20_000.0)) else FitRange(20.0, 20_000.0)

    /** v0.2.8: [fitRange] for a speaker with a protective high-pass: nothing below its frequency is fitted (the roll-off is the filter's, not an error). */
    fun fitRange(cal: MicCal?, highPass: HighPass?): FitRange {
        val r = fitRange(cal)
        return if (highPass == null) r else r.intersect(FitRange(highPass.frequencyHz, Double.MAX_VALUE))
    }

    /**
     * v0.3.3: the range the fit and every low-SNR check cover: [fitRange] (mic calibration, high-pass) with its low edge raised to the
     * measured low-end roll-off (the -6 dB point of [levelDb], see [app.roomeq.android.core.analysis.UsableRange]). Below that edge the
     * speaker is not playing, so a weak signal there is by design and not a measurement fault.
     */
    fun effectiveRange(cal: MicCal?, highPass: HighPass?, freqHz: DoubleArray, levelDb: DoubleArray): FitRange {
        val r = fitRange(cal, highPass)
        val lf = app.roomeq.android.core.analysis.UsableRange.find(freqHz, levelDb)?.lfMinus6Hz?.takeIf { it.isFinite() } ?: return r
        return r.intersect(FitRange(lf, Double.MAX_VALUE))
    }

    /** v0.2.8: the high-pass's response (dB) on [f], zeros without one: Music Assistant's Butterworth sections at the stream's rate. */
    fun highPassDb(f: DoubleArray, s: SessionSettings): DoubleArray =
        s.highPass?.let { HighPassModel.responseDb(f, it.slopeDb, it.frequencyHz, s.eqRateHz) } ?: DoubleArray(f.size)

    /** v0.2.5: the MLP's low-SNR re-measure check covers the fit range of [cal] (20 Hz-20 kHz without one). */
    fun combine(positions: List<PositionResult>, s: SessionSettings, cal: MicCal? = null): CombineResult =
        // v0.3.3: the MLP's low-SNR check covers the effective range of the main spot (the first one without a main spot)
        CombinePositions.combine(positions.map { PositionInput(it.name, it.response, it.isMlp) }, s.combineMode, s.mlpWeight,
            (positions.firstOrNull { it.isMlp } ?: positions.first()).let { m -> effectiveRange(cal, s.highPass, m.response.freqHz, m.response.levelDb) }.let { it.lowHz..it.highHz })

    /**
     * v0.2.8: the speaker's usable range for the session and where it came from: "combined" (the averaged response of two or more
     * spots; [combined] when the fit already has it, else a plain combine) or "spot" (one spot). Nulls move between spots, the
     * roll-off does not, so the combined one is the session's figure; each spot keeps its own verdict. Null without a spot or a reference level.
     */
    fun judgedRange(positions: List<PositionResult>, combined: CombineResult?, s: SessionSettings): Pair<app.roomeq.android.core.analysis.UsableRange, String>? {
        if (positions.isEmpty()) return null
        val c = combined ?: if (positions.size >= 2) runCatching { combine(positions, s) }.getOrNull() else null
        if (c != null) app.roomeq.android.core.analysis.UsableRange.find(c.freqHz, c.levelDb)?.let { return it to "combined" }
        val p = positions[0]
        return app.roomeq.android.core.analysis.UsableRange.find(p.response.freqHz, p.response.levelDb)?.let { it to "spot" }
    }

    /** Points the fit skips: combined SNR below 10 dB (null when the positions carry no SNR or none is that low). */
    fun excludedMask(c: CombineResult): BooleanArray? {
        val snr = c.snrDb ?: return null
        val m = BooleanArray(snr.size) { snr[it] < CombinePositions.SNR_FLOOR_DB }
        return if (m.any { it }) m else null
    }

    /** Fit-range bounds of [cal] as a pair (the range every quality check uses). */
    fun rangeHz(cal: MicCal?): Pair<Double, Double> = fitRange(cal).let { it.lowHz to it.highHz }

    /** The smoother for a settings' smoothing scale; 1.0 is exactly [smoother]. */
    fun smootherFor(scale: Double): ResponseSmoother =
        if (scale == 1.0) smoother else ResponseSmoother { f, db -> VariableSmoothing.smooth(f, db, SmoothingLaw.DEFAULT.scaled(scale)) }

    /** What the fit needs from the measurement: smoothed curve, the raw estimate, and the aligned target. */
    private class Prepared(val sm: DoubleArray, val rawEst: DoubleArray, val target: DoubleArray, val alignShiftDb: Double, val targetLevelDb: Double)

    private fun prepare(f: DoubleArray, levelDb: DoubleArray, s: SessionSettings, current: List<Band>?): Prepared {
        val sm = smootherFor(s.smoothingScale).smooth(f, levelDb)
        val rawEst = if (current == null) sm else { val eq = EqCurve.sumDb(current, f, s.eqRateHz); DoubleArray(f.size) { sm[it] - eq[it] } }
        // v0.2.8: the measurement already contains the high-pass (it was on for every sweep), so the fit compares it with target x high-pass:
        // the roll-off is never a dip to fill, and the 0 dB level alignment sees the same curve the measurement follows
        val hp = highPassDb(f, s)
        val curve = s.target.evaluate(f).let { t -> DoubleArray(t.size) { t[it] + hp[it] } }
        val shift = TargetLevel.offsetDb(f, rawEst, curve, s.alignLowHz, s.alignHighHz)
        // (x + shift) + 0.0 == x + shift: with the default offset this is exactly the aligned target of v0.2.2
        val target = DoubleArray(curve.size) { curve[it] + shift + s.levelOffsetDb }
        return Prepared(sm, rawEst, target, shift, TargetLevel.meanDb(f, target, s.alignLowHz, s.alignHighHz))
    }

    /** The fitter settings of [s] (v0.2.4: shelf rule, shelf gain range, narrow bass, RMS tolerance). */
    fun fitConfig(s: SessionSettings, maxFilters: Int = s.maxFilters) = FitConfig(
        sampleRate = s.eqRateHz, maxFilters = maxFilters, maxBoostDb = s.maxBoostDb, flatnessDb = s.flatnessDb,
        allowLowShelf = s.allowLowShelf, allowHighShelf = s.allowHighShelf,
        shelfMaxCutDb = s.shelfMaxCutDb, shelfMaxBoostDb = minOf(s.shelfMaxBoostDb, s.maxBoostDb),
        narrowBass = s.narrowBass, rmsToleranceDb = s.rmsToleranceDb,
        maxWorseDb = s.peakAllowDb, maxWorseGoalDb = s.peakAllowGoal,
    )

    /**
     * Fresh fit (v0.2.4): structure and count search, fewest filters within the RMS tolerance of the best, broadest Q.
     * The outcome is the chosen fit; [FitOutcome.alternative] is "Best" (lowest weighted RMS) when it differs.
     */
    fun fit(combined: CombineResult, s: SessionSettings, cal: MicCal?, control: FitControl? = null, progress: ((FitProgress) -> Unit)? = null): FitOutcome {
        val f = combined.freqHz
        val p = prepare(f, combined.levelDb, s, null)
        val fitter = PeqFitter(fitConfig(s), smootherFor(s.smoothingScale))
        val ctl = control ?: FitControl(s.fitTimeLimitSec?.let { it * 1000L })
        val sr = fitter.search(f, combined.levelDb, p.target, effectiveRange(cal, s.highPass, f, combined.levelDb), excludedMask(combined), ctl, progress)
        // One row per filter count, the best structure of that count (peaks only, or with a shelf). A choice is the search's fit for
        // its count made broader within its limits, so its numbers differ slightly from the search's row: the row of its count then
        // shows the choice itself (v0.2.7: the table and the choice agree, and tapping the row gives the same filters). When two
        // choices have the same count, the first of (tight, goal, accurate) owns the row.
        val choices = listOf(sr.chosen, sr.chosenGoal, sr.best)
        val table = sr.tableAllStructures().map { row ->
            val c = if (row.n == 0) null else choices.firstOrNull { it.bands.size == row.n }
            if (c != null) SearchRow(c.structure.label, c.n, c.weightedRmsDb, c.result.residualRmsDb, c.result.residualMaxDb, c.result.residualMinDb, EqCurve.maxSummedDb(c.bands, s.eqRateHz), c.bands)
            else SearchRow(row.structure.label, row.n, row.weightedRmsDb, row.result.residualRmsDb, row.result.residualMaxDb, row.result.residualMinDb, row.result.summedEqMaxDb, row.bands)
        }
        val timing = sr.durationMs to sr.stop?.text()
        val goal = stats(sr.chosenGoal.result, s.eqRateHz, OPTION_GOAL, sr.chosenGoal.structure.label, table, emptyList(), timing = timing)
        val best = stats(sr.best.result, s.eqRateHz, OPTION_ACCURATE, sr.best.structure.label, table, emptyList(), timing = timing)
        val tight = stats(sr.chosen.result, s.eqRateHz, OPTION_TIGHT, sr.chosen.structure.label, table, listOf(goal, best), sr.notes, timing)
        return assemble(MeasureKind.RAW, combined, s, p, tight, emptyList(), cal)
    }

    // v0.2.7 option keys. Stored in session files; the words on screen come from [optionText].
    const val OPTION_TIGHT = "peaks_tight"      // fewest filters, leftover peak within the first limit (1.0 dB); the "chosen" fit of v0.2.4-v0.2.6
    const val OPTION_GOAL = "peaks_goal"        // fewest filters, leftover peak within the second limit (the flatness goal)
    const val OPTION_ACCURATE = "accurate"      // lowest error of every fit tried; "best" in v0.2.4-v0.2.6
    /** v0.2.7: the option recorded for an Apply of a Refine fit (a Refine has one result, no choices). */
    const val OPTION_REFINE = "refine"
    private const val PICKED = "picked_"

    /** The option key an Apply event records: "refine" for a Refine, else the fit's choice (null for a fit without one). */
    fun appliedOption(kind: MeasureKind, option: String): String? = if (kind == MeasureKind.REFINE) OPTION_REFINE else option.ifEmpty { null }

    /** The words after "applied" for a Refine or a choice; one wording for the live session and the saved one. */
    fun appliedLabel(kind: MeasureKind, choiceLabel: String): String = if (kind == MeasureKind.REFINE) "Refine fit" else choiceLabel

    /** The Apply entry of the session log and the event list (same text in both): says whether this exact fit was applied before. */
    fun appliedDetail(label: String, bands: Int, filterNo: Int, maxSummedDb: Double, reapply: Boolean): String =
        "applied $label: $bands bands at filter $filterNo, read-back max summed %.4f dB, ".format(java.util.Locale.US, maxSummedDb) +
            if (reapply) "re-apply of a fit already applied in this session" else "first apply of this fit"

    /** Older files wrote "chosen" and "best". */
    fun normaliseOption(k: String): String = when (k) { "chosen" -> OPTION_TIGHT; "best" -> OPTION_ACCURATE; else -> k }
    fun pickedKey(n: Int) = "$PICKED$n"
    fun pickedN(k: String): Int? = if (k.startsWith(PICKED)) k.removePrefix(PICKED).toIntOrNull() else null
    /** The three choices the toggle offers; a picked row is a fourth, temporary one. */
    val TOGGLE_OPTIONS = listOf(OPTION_ACCURATE, OPTION_TIGHT, OPTION_GOAL)

    private fun dbText(x: Double) = "%.1f".format(java.util.Locale.US, x)

    /** Name of a choice: "Most accurate", "Fewest filters, peaks within 1.0 dB", "5 filters (picked)". [n] is its filter count. */
    fun optionName(key: String, n: Int, tightDb: Double, goalDb: Double): String = when (val k = normaliseOption(key)) {
        OPTION_ACCURATE -> "Most accurate"
        OPTION_REFINE -> "Refine fit"
        OPTION_TIGHT -> "Fewest filters, peaks within ${dbText(tightDb)} dB"
        OPTION_GOAL -> "Fewest filters, peaks within ${dbText(goalDb)} dB"
        else -> if (pickedN(k) != null) "$n ${if (n == 1) "filter" else "filters"} (picked)" else "Fit"
    }

    /** [optionName] with the filter count: "Fewest filters, peaks within 1.5 dB (5 filters)"; a picked fit already says its count. */
    fun optionText(key: String, n: Int, tightDb: Double, goalDb: Double): String {
        val name = optionName(key, n, tightDb, goalDb)
        return if (pickedN(normaliseOption(key)) != null || key.isEmpty()) name else "$name ($n ${if (n == 1) "filter" else "filters"})"
    }

    /** \"Fewest filters, peaks within 1.5 dB (5 filters)\" -> \"Fewest filters, peaks within 1.5 dB\" (for text that already says the count, so no parenthesis sits inside another). */
    fun withoutCount(label: String): String = label.replace(Regex(" \\(\\d+ filters?\\)$"), "")

    /** One line under the choices: what the selected one is. */
    fun optionExplanation(key: String, rmsToleranceDb: Double, tightDb: Double, goalDb: Double): String = when (val k = normaliseOption(key)) {
        OPTION_ACCURATE -> "Lowest error of all fits tried; uses the most filters."
        OPTION_TIGHT -> "Fewest filters whose bass-weighted error is within ${dbText(rmsToleranceDb)} dB of the most accurate fit, and whose highest leftover peak is no more than ${dbText(tightDb)} dB above the most accurate fit's."
        OPTION_GOAL -> "Fewest filters whose bass-weighted error is within ${dbText(rmsToleranceDb)} dB of the most accurate fit, and whose highest leftover peak is no more than ${dbText(goalDb)} dB above the most accurate fit's."
        else -> "Exactly the number of filters you picked from the table."
    }

    private fun stats(r: FitResult, rateHz: Double, option: String, structure: String, table: List<SearchRow>, alternatives: List<Stats>, extraNotes: List<String> = emptyList(), timing: Pair<Long, String?> = 0L to null) = Stats(
        r.bands, EqCurve.maxSummedDb(r.bands, rateHz), r.fitLowHz, r.fitHighHz, r.residualRmsDb, r.residualMaxDb, r.residualMinDb, r.notes + extraNotes,
        option, structure, r.weightedRmsDb, table, alternatives, timing.first, timing.second,
    )

    /** [current] = our bands that were live (and on) during the refine measurement. */
    fun refine(combined: CombineResult, s: SessionSettings, cal: MicCal?, current: List<Band>): FitOutcome {
        val f = combined.freqHz
        val p = prepare(f, combined.levelDb, s, current)
        // Refine is unchanged by the v0.2.4 search: it adjusts the existing filters (the narrow-bass Q limit still applies).
        val fitter = PeqFitter(FitConfig(sampleRate = s.eqRateHz, maxFilters = maxOf(s.maxFilters, current.size + s.refineMaxNewFilters), maxBoostDb = s.maxBoostDb, flatnessDb = s.flatnessDb, narrowBass = s.narrowBass), smootherFor(s.smoothingScale))
        val r = fitter.refine(f, combined.levelDb, p.target, current, s.refineMaxNewFilters, effectiveRange(cal, s.highPass, f, combined.levelDb), excludedMask(combined))
        return outcome(MeasureKind.REFINE, combined, s, p, r, current, cal)
    }

    /** The scalar results of a fit as they were stored (see [rebuild]). */
    class Stats(
        val bands: List<Band>, val summedEqMaxDb: Double, val fitLowHz: Double, val fitHighHz: Double,
        val residualRmsDb: Double, val residualMaxDb: Double, val residualMinDb: Double, val notes: List<String>,
        val option: String = "", val structureLabel: String = "", val weightedRmsDb: Double = Double.NaN,
        val table: List<SearchRow> = emptyList(), val alternatives: List<Stats> = emptyList(),
        val durationMs: Long = 0, val stoppedEarly: String? = null,
    )

    /**
     * The curves of an already-computed fit (stored [stats], same inputs): no fitting, just the combine/smooth/target/EQ maths,
     * so a saved fit can be shown again at once and equals what was shown when it was made.
     */
    fun rebuild(kind: MeasureKind, combined: CombineResult, s: SessionSettings, cal: MicCal?, previous: List<Band>, stats: Stats): FitOutcome {
        val p = prepare(combined.freqHz, combined.levelDb, s, if (kind == MeasureKind.REFINE) previous else null)
        return assemble(kind, combined, s, p, stats, previous, cal)
    }

    private fun outcome(kind: MeasureKind, c: CombineResult, s: SessionSettings, p: Prepared, r: FitResult, previous: List<Band>, cal: MicCal?): FitOutcome =
        assemble(kind, c, s, p, Stats(r.bands, EqCurve.maxSummedDb(r.bands, s.eqRateHz), r.fitLowHz, r.fitHighHz, r.residualRmsDb, r.residualMaxDb, r.residualMinDb, r.notes, weightedRmsDb = r.weightedRmsDb), previous, cal)

    private fun assemble(kind: MeasureKind, c: CombineResult, s: SessionSettings, p: Prepared, r: Stats, previous: List<Band>, cal: MicCal?, withPicks: Boolean = true): FitOutcome {
        val calibrated = cal != null
        val mask = excludedMask(c)
        val er = effectiveRange(cal, s.highPass, c.freqHz, c.levelDb)
        val (lo, hi) = er.lowHz to er.highHz
        val excludedNote = mask?.let { m ->
            val runs = SnrCheck.lowRuns(c.freqHz, c.snrDb!!, lo, hi, CombinePositions.SNR_FLOOR_DB, minOctaves = 0.0)
            if (runs.isEmpty()) null else "Left out of the fit (combined SNR under 10${app.roomeq.android.core.DisplayFmt.NB}dB): " + runs.joinToString { SnrCheck.span(it.fromHz, it.toHz) }
        }
        val f = c.freqHz
        val eq = EqCurve.sumDb(r.bands, f, s.eqRateHz)
        val predicted = DoubleArray(f.size) { p.rawEst[it] + eq[it] }
        // v0.3.1: the notes of a stored fit already hold the two notes below (a fit is stored with them), and [rebuild] passes those stored notes
        // back in: each note is added only when it is not there yet, so showing a saved fit again never repeats one. distinct() also cleans
        // files saved by 0.2.8-0.3.0.1 that already hold a repeated note.
        val notes = r.notes.distinct().toMutableList()
        fun note(t: String) { if (t !in notes) notes += t }
        if (!calibrated) note("No mic calibration file loaded: this EQ is relative to the mic's own response.")
        s.highPass?.let { note("The speaker's high-pass (${it.text()}) was on for every sweep: the target includes its roll-off and no filter is placed below ${it.frequencyText()}.") }
        // v0.3.3: what lies below the fit range is outside it by design (not a measurement fault); say so once
        val micLow = fitRange(cal).lowHz
        if (lo > micLow * 1.0001) {
            val why = if (s.highPass != null && s.highPass.frequencyHz >= lo * 0.999) "the ${s.highPass.frequencyText()} high-pass" else "the speaker's low-end roll-off"
            note("Below ${app.roomeq.android.core.DisplayFmt.hz(lo)} is outside the fit range (below $why), so it is not fitted and not counted as low signal.")
        }
        val max = r.summedEqMaxDb
        check(max <= 0.0) { "Fitter returned a summed EQ of %.4f dB > 0 dB; refusing.".format(max) }
        val warnings = if (c.usedPositions.size == 1) listOf(FitOutcome.ONE_POSITION_WARNING) else emptyList()
        return FitOutcome(
            kind, c, f, p.sm, p.target, eq, predicted, r.bands, previous, max, r.fitLowHz, r.fitHighHz,
            r.residualRmsDb, r.residualMaxDb, r.residualMinDb, ApoExport.format(r.bands), notes, calibrated,
            s.flatnessDb, s.alignLowHz, s.alignHighHz, p.alignShiftDb, s.levelOffsetDb, p.targetLevelDb, c.usedPositions.size, warnings,
            normaliseOption(r.option), r.structureLabel, r.weightedRmsDb, r.table, alternatives = r.alternatives.map { assemble(kind, c, s, p, it, previous, cal, withPicks = false) },
            excluded = mask, exclusionNote = excludedNote, durationMs = r.durationMs, stoppedEarly = r.stoppedEarly,
            picks = if (!withPicks) emptyMap() else r.table.filter { it.n >= 1 && it.bands.size == it.n }.associate { row ->
                row.n to assemble(kind, c, s, p, Stats(row.bands, EqCurve.maxSummedDb(row.bands, s.eqRateHz), r.fitLowHz, r.fitHighHz, row.rmsDb, row.maxDb, row.minDb, emptyList(),
                    pickedKey(row.n), row.structure, row.weightedRmsDb), previous, cal, withPicks = false)
            },
            peakAllowDb = s.peakAllowDb, peakAllowGoalDb = s.peakAllowGoal, rmsToleranceDb = s.rmsToleranceDb,
            highPass = s.highPass, maxBoostDb = s.maxBoostDb,
        )
    }

    /** 1/[ppo]-octave decimation for exports and plots (interpolated in log f). */
    fun decimate(f: DoubleArray, db: DoubleArray, ppo: Int = 12, lo: Double = 10.0, hi: Double = 24_000.0): Pair<DoubleArray, DoubleArray> {
        val g = FitGrid.create(maxOf(lo, f.first()), minOf(hi, f.last()), ppo)
        return g to FitGrid.interpolate(f, db, g)
    }
}
