package app.roomeq.android.core.analysis

import app.roomeq.android.core.DisplayFmt
import kotlin.math.abs
import kotlin.math.log2

/** A frequency span [fromHz]-[toHz] with its lowest value [minDb] at [atHz]. */
class FreqRun(val fromHz: Double, val toHz: Double, val minDb: Double, val atHz: Double)

/**
 * Per-frequency SNR checks. The SNR is the 1/6-octave smoothed signal over the noise floor of the 3 s pre-roll, analysed with the
 * same windows as the sweep ([Deconvolve.measure]), so it is per frequency, unlike a broadband RMS ratio.
 */
object SnrCheck {
    /** Below this a spot's SNR is reported as "SNR under 20 dB at ...". */
    const val WARN_DB = 20.0
    /** Where the combine fully trusts a position (and the volume hint aims). */
    const val GOOD_DB = CombinePositions.SNR_FULL_DB
    /** Runs shorter than this are not reported (room nulls make single-point dips). */
    const val MIN_RUN_OCTAVES = 1.0 / 6

    /** Contiguous spans inside [lowHz]-[highHz] where [snr] < [belowDb], at least [minOctaves] wide. */
    fun lowRuns(
        f: DoubleArray, snr: DoubleArray, lowHz: Double, highHz: Double,
        belowDb: Double = WARN_DB, minOctaves: Double = MIN_RUN_OCTAVES,
    ): List<FreqRun> {
        val out = ArrayList<FreqRun>()
        var a = -1
        fun close(b: Int) {
            if (a < 0) return
            if (log2(f[b] / f[a]) >= minOctaves - 1e-9) {
                val m = (a..b).minBy { snr[it] }
                out += FreqRun(f[a], f[b], snr[m], f[m])
            }
            a = -1
        }
        var last = -1
        for (i in f.indices) {
            if (f[i] < lowHz || f[i] > highHz) continue
            val low = snr[i].isFinite() && snr[i] < belowDb
            if (low && a < 0) a = i
            if (!low && a >= 0) close(last)
            last = i
        }
        if (a >= 0) close(last)
        return out
    }

    /** Lowest SNR inside [lowHz]-[highHz] and where it is; null when the range has no point. */
    fun lowest(f: DoubleArray, snr: DoubleArray, lowHz: Double, highHz: Double): Pair<Double, Double>? =
        f.indices.filter { f[it] in lowHz..highHz && snr[it].isFinite() }.minByOrNull { snr[it] }?.let { snr[it] to f[it] }

    /** "25 to 45 Hz" / "1.2 to 3 kHz" (non-breaking space before the unit). */
    fun span(a: Double, b: Double): String = DisplayFmt.hzSpan(a, b)
}

/** What the compression check decided (v0.2.7). */
enum class CompressionStatus(val key: String) {
    /** Repeatable and no compression found. */
    OK("ok"),
    /** The full-level sweep came out lower than the -6 dB one (lifted by 6 dB) by more than the repeat allows, over at least 1/3 octave. */
    COMPRESSES("compresses"),
    /** Two sweeps at the same level, mic not moved, differ by more than 1 dB: the comparison says nothing. */
    NOT_RELIABLE("not_reliable"),
    /** No repeat sweep (a file from v0.2.5 or v0.2.6), or one of the three sweeps could not be analysed. */
    NOT_JUDGED("not_judged"),
    /** Refine measurements run with this app's EQ on; a raw measurement does the check. */
    SKIPPED("skipped");

    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } }
}

/**
 * Result of the compression check. v0.2.7 compares sweep 1 (full level), sweep 1b (full level again, mic not moved) and sweep 1c
 * (6 dB quieter, mic not moved) over the fit range where the SNR is good. [diffDb] = 1 - (1c + 6 dB) and [repeatDb] = |1 - 1b|, both
 * 1/3-octave power-smoothed; NaN where not compared. v0.2.5/v0.2.6 files have a [diffDb] only and read as [CompressionStatus.NOT_JUDGED].
 */
class CompressionResult(
    val freqHz: DoubleArray,
    /** Full-level minus (quiet + [stepDb]), both 1/3-octave power-smoothed; NaN where not compared. Negative = the full-level sweep is lower. */
    val diffDb: DoubleArray,
    /** The largest shape change: the worst flagged point when [status] is COMPRESSES, else the largest |diff| anywhere compared. */
    val maxAbsDb: Double,
    val atHz: Double,
    val compared: Int,
    val stepDb: Double,
    val limitDb: Double,
    /** |sweep 1 - sweep 1b| at the same smoothing; null in files without a repeat sweep. */
    val repeatDb: DoubleArray? = null,
    val status: CompressionStatus = CompressionStatus.NOT_JUDGED,
    /** Why a check was not judged or skipped (the sentence the screens and the export show), null otherwise. */
    val note: String? = null,
    /** Largest repeat difference anywhere compared; NaN without a repeat sweep. */
    val maxRepeatDb: Double = Double.NaN,
    /**
     * v0.2.8: the range the check judged (the speaker's [UsableRange] intersected with the fit range and the SNR rule), Hz; NaN in a
     * file from before the range rule (then the whole fit range with good SNR was compared).
     */
    val judgedLoHz: Double = Double.NaN,
    val judgedHiHz: Double = Double.NaN,
    /** The spot's own -6 dB points (Hz) the range came from; NaN when none was found or before v0.2.8 ([hfMinus6Hz] always NaN since v0.3.1: no top rule). */
    val lfMinus6Hz: Double = Double.NaN,
    val hfMinus6Hz: Double = Double.NaN,
    /** Margin (dB) to the limit at the worst drop: negative = under the limit. NaN before v0.2.8 or when nothing was compared. */
    val marginAtWorstDb: Double = Double.NaN,
    /** The best-case-for-flagging margin anywhere compared (the closest any point came to the limit); NaN before v0.2.8. */
    val worstMarginDb: Double = Double.NaN,
    /** The fit range's own low end (Hz): the range text says "rolling off" only when the judged start is above it. */
    val fitLowHz: Double = Double.NaN,
    val fitHighHz: Double = Double.NaN,
) {
    /** True when the file predates the range rule (v0.2.8): the check compared the whole fit range. */
    val beforeRangeRule: Boolean get() = !judgedLoHz.isFinite() && status != CompressionStatus.NOT_JUDGED && status != CompressionStatus.SKIPPED

    /** "checked 30 Hz-16 kHz; below 30 Hz the speaker is rolling off" (the rolling-off clauses only where the range cut something off). */
    fun rangeText(): String? {
        if (!judgedLoHz.isFinite() || !judgedHiHz.isFinite() || compared == 0) return null
        val lowCut = !fitLowHz.isFinite() || judgedLoHz > fitLowHz * 1.0001
        val highCut = !fitHighHz.isFinite() || judgedHiHz < fitHighHz / 1.0001
        val cuts = listOfNotNull(
            if (lowCut) "below ${DisplayFmt.hz(judgedLoHz)} the speaker is rolling off" else null,
            // v0.3.1: no top roll-off rule; the judged range ends below the fit range's top only where the measurement itself ends
            if (highCut) "above ${DisplayFmt.hz(judgedHiHz)} there is no measurement" else null,
        )
        return "checked ${DisplayFmt.hzSpan(judgedLoHz, judgedHiHz)}" + (if (cuts.isEmpty()) "" else "; " + cuts.joinToString("; "))
    }

    /** "worst drop 0.3 dB at 31 Hz (limit 0.5 dB + repeat, margin -0.2 dB)" or "no drop"; null when nothing was compared. */
    fun worstDropText(): String? {
        if (compared == 0 || status == CompressionStatus.NOT_JUDGED || status == CompressionStatus.SKIPPED) return null
        if (!(maxAbsDb > 0.0) || !atHz.isFinite()) return "no drop in the compared range"
        val margin = if (marginAtWorstDb.isFinite()) ", margin ${DisplayFmt.db(marginAtWorstDb)}" else ""
        return "worst drop ${DisplayFmt.db(maxAbsDb)} at ${DisplayFmt.hz(atHz)} (limit ${DisplayFmt.db(limitDb)} + repeat$margin)"
    }

    /**
     * One line for the log: the decision, the worst drop, the judged range, the points compared and the repeat. A file from before
     * v0.2.8 says so (it compared the whole fit range, the range rule did not exist).
     */
    fun logText(): String {
        if (compared == 0 || status == CompressionStatus.NOT_JUDGED || status == CompressionStatus.SKIPPED) return decisionText()
        return listOfNotNull(
            decisionText(), worstDropText(), rangeText() ?: if (beforeRangeRule) BEFORE_RANGE_RULE_TEXT else null,
            "$compared points compared",
            if (maxRepeatDb.isFinite()) "repeat sweep differs by up to ${DisplayFmt.db(maxRepeatDb)}" else null,
        ).joinToString("; ")
    }

    /** True when the shape changed by more than the limit somewhere. */
    val fired: Boolean get() = status == CompressionStatus.COMPRESSES

    /** The decision in words, for the result table, the export and the log. */
    fun decisionText(): String = when (status) {
        CompressionStatus.OK -> "No compression found"
        CompressionStatus.COMPRESSES -> "Compresses"
        CompressionStatus.NOT_RELIABLE -> NOT_RELIABLE_TEXT
        CompressionStatus.NOT_JUDGED -> note ?: NO_REPEAT_TEXT
        CompressionStatus.SKIPPED -> note ?: SKIPPED_TEXT
    }

    companion object {
        const val NOT_RELIABLE_TEXT = "The mic moved or the room changed between sweeps; the compression result is not reliable"
        const val BEFORE_RANGE_RULE_TEXT = "measured before the range rule (v0.2.8): the whole fit range was compared, including where the speaker rolls off"
        const val NO_REPEAT_TEXT = "No repeat sweep, so compression was not judged"
        const val SKIPPED_TEXT = "Compression check skipped in Refine because this app's fit is on; a raw measurement checks it"

        /** Placeholder for a check that did not run ([status] NOT_JUDGED or SKIPPED). */
        fun notRun(status: CompressionStatus, note: String? = null) =
            CompressionResult(DoubleArray(0), DoubleArray(0), 0.0, Double.NaN, 0, CompressionCheck.STEP_DB, CompressionCheck.LIMIT_DB, null, status, note)
    }
}

/**
 * Compression check: the same spot, same mic position, measured with the sweep file played [stepDb] quieter (a digitally scaled
 * copy: the player volume is never touched). A linear speaker gives the same shape at both levels; a compressing one (a driver or
 * a protection limiter that holds the bass back at the higher level) changes the shape. The quiet response is lifted by [stepDb]
 * and compared, 1/3-octave smoothed, where both have SNR >= [minSnrDb] inside the fit range.
 *
 * v0.2.7 ([judge]): the mic is held still for sweep 1, 1b (the same again) and 1c (the quiet one), so the repeat 1 vs 1b says how far
 * two sweeps of one position differ by themselves, and the compression has to beat that.
 */
object CompressionCheck {
    const val STEP_DB = 6.0
    const val LIMIT_DB = 0.5
    const val MIN_SNR_DB = 20.0
    /** Flag only a negative diff beyond max([LIMIT_DB], repeat + [REPEAT_MARGIN_DB]) at that frequency. */
    const val REPEAT_MARGIN_DB = 0.5
    /** Above this the repeat itself is too big: the check says "not reliable". */
    const val REPEAT_MAX_DB = 1.0
    /** A run has to be at least this wide (octaves) to count, flagged or unreliable. */
    const val MIN_RUN_OCTAVES = 1.0 / 3

    /** v0.2.7 decision from sweep 1 ([full]), 1b ([repeat]) and 1c ([quiet]); see the class doc and the decision rule. */
    fun judge(
        full: FrequencyResponse, repeat: FrequencyResponse, quiet: FrequencyResponse, lowHz: Double, highHz: Double,
        stepDb: Double = STEP_DB, minSnrDb: Double = MIN_SNR_DB,
        /** v0.2.8: the speaker's usable range (from the spot's response); compared only inside it. Null = the whole fit range. */
        range: UsableRange? = null,
    ): CompressionResult {
        val f = full.freqHz
        require(quiet.freqHz.size == f.size && repeat.freqHz.size == f.size) { "responses must share one grid" }
        val a = VariableSmoothing.fixedOctave(f, full.levelDb, 3.0)
        val r = VariableSmoothing.fixedOctave(f, repeat.levelDb, 3.0)
        val b = VariableSmoothing.fixedOctave(f, DoubleArray(f.size) { quiet.levelDb[it] + stepDb }, 3.0)
        val diff = DoubleArray(f.size) { Double.NaN }
        val rep = DoubleArray(f.size) { Double.NaN }
        var n = 0; var maxRep = 0.0
        val ok = BooleanArray(f.size)
        val from = if (range != null) maxOf(lowHz, range.lfHz) else lowHz
        val to = if (range != null) minOf(highHz, range.hfHz) else highHz
        for (i in f.indices) {
            if (f[i] < from - 1e-9 || f[i] > to + 1e-9) continue
            fun snrOk(x: FrequencyResponse) = (x.snrDb?.get(i) ?: Double.POSITIVE_INFINITY) >= minSnrDb
            if (!snrOk(full) || !snrOk(quiet) || !snrOk(repeat)) continue
            ok[i] = true; n++
            diff[i] = a[i] - b[i]; rep[i] = abs(a[i] - r[i])
            if (rep[i] > maxRep) maxRep = rep[i]
        }
        // runs of consecutive compared points: where the full-level sweep is lower by more than the repeat allows, and where the repeat is too big
        fun runs(pred: (Int) -> Boolean): List<IntRange> {
            val out = ArrayList<IntRange>(); var s = -1
            for (i in f.indices) {
                val on = ok[i] && pred(i)
                if (on && s < 0) s = i
                if (!on && s >= 0) { if (wide(f, s, i - 1)) out += s..i - 1; s = -1 }
            }
            if (s >= 0 && wide(f, s, f.size - 1)) out += s..f.size - 1
            return out
        }
        val flagged = runs { -diff[it] > maxOf(LIMIT_DB, rep[it] + REPEAT_MARGIN_DB) }
        val reliableFlagged = flagged.filter { run -> run.all { !(rep[it] > REPEAT_MAX_DB + 1e-6) } }
        val jittery = runs { rep[it] > REPEAT_MAX_DB + 1e-6 }
        // a repeat above 1 dB over 1/3 octave anywhere in the range means the mic moved or the room changed between two sweeps
        // that should be the same: nothing is claimed, neither compression nor "fine"
        val status = when {
            jittery.isNotEmpty() || flagged.size != reliableFlagged.size -> CompressionStatus.NOT_RELIABLE
            reliableFlagged.isNotEmpty() -> CompressionStatus.COMPRESSES
            else -> CompressionStatus.OK
        }
        // v0.2.8: the worst DROP (most negative diff), where it is and how far it is from the limit there; a rise is not a drop
        val compared = f.indices.filter { ok[it] }
        val worstIdx = compared.minByOrNull { diff[it] }
        val mx = worstIdx?.let { maxOf(0.0, -diff[it]) } ?: 0.0
        val at = worstIdx?.let { f[it] } ?: Double.NaN
        fun margin(i: Int) = -diff[i] - maxOf(LIMIT_DB, rep[i] + REPEAT_MARGIN_DB)
        val worstMargin = compared.maxOfOrNull { margin(it) } ?: Double.NaN
        return CompressionResult(
            f, diff, mx, at, n, stepDb, LIMIT_DB, rep, status, null, if (n > 0) maxRep else Double.NaN,
            judgedLoHz = from, judgedHiHz = to, lfMinus6Hz = range?.lfMinus6Hz ?: Double.NaN, hfMinus6Hz = range?.hfMinus6Hz ?: Double.NaN,
            marginAtWorstDb = worstIdx?.let { margin(it) } ?: Double.NaN, worstMarginDb = worstMargin, fitLowHz = lowHz, fitHighHz = highHz,
        )
    }

    private fun wide(f: DoubleArray, from: Int, to: Int) = log2(f[to] / f[from]) >= MIN_RUN_OCTAVES - 1e-9

    /** The v0.2.5/v0.2.6 comparison (last normal sweep vs the quiet one, no repeat); kept for its tests and for reading old data. */
    fun compare(
        full: FrequencyResponse, quiet: FrequencyResponse, lowHz: Double, highHz: Double,
        stepDb: Double = STEP_DB, limitDb: Double = LIMIT_DB, minSnrDb: Double = MIN_SNR_DB,
    ): CompressionResult {
        val f = full.freqHz
        require(quiet.freqHz.size == f.size) { "responses must share one grid" }
        val a = VariableSmoothing.fixedOctave(f, full.levelDb, 3.0)
        val b = VariableSmoothing.fixedOctave(f, DoubleArray(f.size) { quiet.levelDb[it] + stepDb }, 3.0)
        val diff = DoubleArray(f.size) { Double.NaN }
        var mx = 0.0; var at = Double.NaN; var n = 0
        for (i in f.indices) {
            if (f[i] < lowHz || f[i] > highHz) continue
            val sa = full.snrDb?.get(i) ?: Double.POSITIVE_INFINITY
            val sb = quiet.snrDb?.get(i) ?: Double.POSITIVE_INFINITY
            if (sa < minSnrDb || sb < minSnrDb) continue
            val d = a[i] - b[i]
            diff[i] = d; n++
            if (abs(d) > mx) { mx = abs(d); at = f[i] }
        }
        return CompressionResult(f, diff, mx, at, n, stepDb, limitDb, null, if (n > 0 && mx > limitDb) CompressionStatus.COMPRESSES else CompressionStatus.OK)
    }
}
