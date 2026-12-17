package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CombinePositions
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.core.analysis.Distortion
import app.roomeq.android.core.analysis.DistortionLimits
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.DistortionNote
import app.roomeq.android.core.analysis.DistortionWarning
import app.roomeq.android.core.analysis.FreqRun
import app.roomeq.android.core.analysis.SnrCheck
import app.roomeq.android.core.analysis.UsableRange
import app.roomeq.android.core.DisplayFmt
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

/**
 * What one position's capture says about the level it was measured at: per-frequency SNR under 20 dB, harmonic distortion
 * over its limits, the -6 dB compression check, and a volume hint. Computed from the stored data and the CURRENT settings (the
 * distortion limits are settings), so a saved session shows it again with the same rules. Nothing here changes the volume.
 */
object SpotQuality {
    /** The speaker's usable range from this spot's own response; null when the response has no reference level. */
    fun usableRange(p: PositionResult): UsableRange? = UsableRange.find(p.response.freqHz, p.response.levelDb)

    /**
     * The lowest frequency a low-SNR check counts for [p]: the higher of the high-pass frequency and the spot's own low-end
     * roll-off (-6 dB point). Below it the speaker is not playing by design, so a weak signal there is not a fault.
     */
    fun snrLowEdgeHz(p: PositionResult, highPass: app.roomeq.android.ma.HighPass?): Double =
        maxOf(highPass?.frequencyHz ?: 0.0, usableRange(p)?.lfMinus6Hz?.takeIf { it.isFinite() } ?: 0.0)

    /** The range distortion (and compression) is judged in: the usable range intersected with the fit range [rangeHz]. */
    fun judgedRange(p: PositionResult, rangeHz: Pair<Double, Double>): Pair<Double, Double> {
        val u = usableRange(p) ?: return rangeHz
        return maxOf(rangeHz.first, u.lfHz) to minOf(rangeHz.second, u.hfHz)
    }

    class Report(
        /** Per-frequency SNR spans under 20 dB inside the fit range. */
        val lowSnr: List<FreqRun>,
        val distortionWarnings: List<DistortionWarning>,
        /** Rule 2: bass H2 over its limit that is not a warning. Information only: never part of [lines] hint or [headroom]. */
        val distortionNotes: List<DistortionNote> = emptyList(),
        /** The compression warning (first spot), or null. */
        val compressionWarning: String?,
        /** Which way to move the volume and roughly by how much, from the measured margins; null without an SNR. */
        val hint: String?,
        /** The warning lines, in display order (SNR, distortion, compression). */
        val lines: List<String>,
        /** Volume headroom (dB) before a harmonic reaches its limit, and which harmonic; null when none is reported. */
        val headroom: Pair<Double, Int>?,
        /** The volume advice as separate plain sentences (empty when the volume is fine or there is no SNR): one bullet each on screen. */
        val advice: List<String> = emptyList(),
        /** One short line per cause for the screen: no numbers (the tables carry them). */
        val summary: List<String> = emptyList(),
        /** The volume advice for the screen: [advice] without the SNR figures the SNR table already shows. */
        val screenAdvice: List<String> = emptyList(),
        /** The range the distortion warnings and the compression check judge (Hz), and the spot's own -6 dB points; null without a reference level. */
        val usable: UsableRange? = null,
        val judgedLoHz: Double = Double.NaN,
        val judgedHiHz: Double = Double.NaN,
    )

    /**
     * One continuous frequency range of one spot where the measurement is not trustworthy: combined SNR under 20 dB
     * (kind "snr"; [red] when it also drops under 10 dB) or a harmonic over its limit ("h2", "h3", "h45" = the worse of H4 and H5).
     * [worst] is the lowest SNR (dB) or the highest harmonic level (% of the fundamental); [limit] the matching limit (the red SNR
     * limit 10 dB when [red], else 20 dB; the harmonic limit in %). Nothing here changes the fit.
     */
    class QualityRange(val loHz: Double, val hiHz: Double, val kind: String, val worst: Double, val limit: Double, val red: Boolean, val note: Boolean = false) {
        val isSnr: Boolean get() = kind == "snr"
        /** "Low SNR", "Very low SNR", "H2 distortion" ... */
        val problem: String get() = when (kind) { "snr" -> if (red) "Very low SNR" else "Low SNR"; "h2" -> if (note) "H2 note (normal at this level)" else "H2 distortion"; "h3" -> "H3 distortion"; else -> "H4/H5 distortion" }
        fun overlaps(lo: Double, hi: Double) = hiHz >= lo && loHz <= hi
    }

    /** Neighbouring points closer than this (octaves) belong to one range: the points are 1/6-octave smoothed, so a gap this small is the same problem. */
    const val MERGE_OCTAVES = 1.0 / 6.0

    /**
     * The ranges of [p] where the data is noisy or distorted, lowest frequency first (kinds in the order snr, h2, h3, h45 within
     * equal starts). SNR is the spot's own per-frequency SNR; distortion counts only where the harmonic is reported (at least
     * [Distortion.BELOW_NOISE_MARGIN_DB] above its noise), the same rule as the warnings.
     */
    fun ranges(p: PositionResult, limits: DistortionLimits, highPass: app.roomeq.android.ma.HighPass? = null, includeNotes: Boolean = false): List<QualityRange> {
        val out = ArrayList<QualityRange>()
        p.response.snrDb?.let { snr ->
            val f = p.response.freqHz
            val edge = snrLowEdgeHz(p, highPass)
            merge(f, BooleanArray(f.size) { f[it] >= edge && snr[it].isFinite() && snr[it] < SnrCheck.WARN_DB }).forEach { (a, b) ->
                val worst = (a..b).filter { snr[it].isFinite() }.minOf { snr[it] }
                val red = worst < CombinePositions.SNR_FLOOR_DB
                out += QualityRange(f[a], f[b], "snr", worst, if (red) CombinePositions.SNR_FLOOR_DB else SnrCheck.WARN_DB, red)
            }
        }
        p.distortion?.let { d ->
            // Only inside the speaker's usable range, against the 1-octave smoothed fundamental, and only runs of >= 1/3 octave
            val u = usableRange(p)
            val h2v = if (d.maxHarmonic >= 2) Distortion.verdicts(d, 2, limits, p.quietDistortion) else null
            fun add(kind: String, ks: List<Int>, limitPct: Double, want: ((Int) -> Boolean)? = null, note: Boolean = false) {
                val judged = ks.filter { it <= d.maxHarmonic }.map { d.judgedRelativeDb(it) }
                val pct = DoubleArray(d.freqHz.size) { i ->
                    if (u != null && !u.contains(d.freqHz[i])) Double.NaN
                    else judged.map { it[i] }.filter { it.isFinite() }.maxOrNull()?.let { DistortionResult.percent(it) } ?: Double.NaN
                }
                merge(d.freqHz, BooleanArray(pct.size) { pct[it].isFinite() && pct[it] > limitPct && (want == null || want(it)) }, Distortion.RUN_GAP_OCTAVES)
                    .filter { (a, b) -> kotlin.math.log2(d.freqHz[b] / d.freqHz[a]) >= Distortion.RUN_OCTAVES - 1e-9 }.forEach { (a, b) ->
                    out += QualityRange(d.freqHz[a], d.freqHz[b], kind, (a..b).filter { pct[it].isFinite() && (want == null || want(it)) }.maxOf { pct[it] }, limitPct, false, note)
                }
            }
            // rule 2: bass H2 over its limit is a warning only over 10 % or when it rises sharply with level; otherwise a note
            add("h2", listOf(2), limits.h2Pct, want = { h2v != null && h2v[it] == Distortion.Verdict.WARN })
            if (includeNotes) add("h2", listOf(2), limits.h2Pct, want = { h2v != null && h2v[it] == Distortion.Verdict.NOTE }, note = true)
            add("h3", listOf(3), limits.h3Pct); add("h45", listOf(4, 5), limits.h45Pct)
        }
        val order = listOf("snr", "h2", "h3", "h45")
        return out.sortedWith(compareBy({ it.loHz }, { order.indexOf(it.kind) }))
    }

    /** Index runs (first, last) of [on], joining runs less than [MERGE_OCTAVES] apart. */
    private fun merge(f: DoubleArray, on: BooleanArray, gapOctaves: Double = MERGE_OCTAVES): List<Pair<Int, Int>> {
        val runs = ArrayList<Pair<Int, Int>>()
        var i = 0
        while (i < on.size) {
            if (!on[i]) { i++; continue }
            var j = i
            while (j + 1 < on.size && on[j + 1]) j++
            val last = runs.lastOrNull()
            if (last != null && kotlin.math.log2(f[i] / f[last.second]) <= gapOctaves) runs[runs.size - 1] = last.first to j else runs += i to j
            i = j + 1
        }
        return runs
    }

    /** One log line per spot: "Spot 1: measurement quality: Low SNR 10 to 20 Hz (worst 7.9 dB, limit 20 dB); ..." or null when there is nothing to say. */
    fun rangesLine(name: String, ranges: List<QualityRange>): String? = if (ranges.isEmpty()) null else
        "$name: measurement quality: " + ranges.joinToString("; ") { r -> "${r.problem} ${rangeText(r)} (worst ${valueText(r)}, limit ${limitText(r)})" }

    fun rangeText(r: QualityRange) = "%.1f\u00A0to\u00A0%.1f\u00A0Hz".format(java.util.Locale.US, r.loHz, r.hiHz)
    fun valueText(r: QualityRange) = if (r.isSnr) "%.1f\u00A0dB".format(java.util.Locale.US, snrUnder(r.worst, r.limit)) else "%.1f\u00A0%%".format(java.util.Locale.US, r.worst)
    fun limitText(r: QualityRange) = if (r.isSnr) "%.0f\u00A0dB".format(java.util.Locale.US, r.limit) else "%.1f\u00A0%%".format(java.util.Locale.US, r.limit)

    /**
     * An SNR under its [limit] that one decimal would round up to the limit (19.97 dB under 20 dB) is cut to the tenth below it (19.9), so the
     * log never reads "worst 20.0 dB, limit 20 dB". Every other value is unchanged (the app's screens do the same with Fmt.dbUnderU).
     */
    internal fun snrUnder(v: Double, limit: Double): Double =
        if (v.isFinite() && v < limit && "%.1f".format(java.util.Locale.US, v) == "%.1f".format(java.util.Locale.US, limit)) kotlin.math.floor(v * 10.0) / 10.0 else v

    /**
     * The callout for the fit result: when a range of any spot used by [fit] overlaps the fit range, "Bass data below 31 Hz is
     * noisy or distorted; the fit does not use it." (does / does not / uses only part of it). Null when nothing overlaps.
     * "Bass" = ranges that start below [BASS_HZ]. [used] are the positions of the fit, in order.
     */
    fun fitCallout(used: List<PositionResult>, limits: DistortionLimits, fit: FitOutcome): String? {
        val lo = fit.fitLowHz; val hi = fit.fitHighHz
        val hits = used.flatMap { ranges(it, limits) }.filter { it.overlaps(lo, hi) && maxOf(it.loHz, lo) < BASS_HZ }
        if (hits.isEmpty()) return null
        val top = hits.maxOf { minOf(it.hiHz, BASS_HZ) }
        // the fit's points inside the ranges (clipped to the fit range): excluded ones are not used
        val ex = fit.excluded
        var inside = 0; var skipped = 0
        for (i in fit.freqHz.indices) {
            val f = fit.freqHz[i]
            if (f < lo || f > hi || hits.none { f >= it.loHz && f <= it.hiHz }) continue
            inside++; if (ex != null && ex[i]) skipped++
        }
        val uses = when {
            inside == 0 || skipped == 0 -> "does use it"
            skipped == inside -> "does not use it"
            else -> "uses only part of it"
        }
        return "Bass data below ${DisplayFmt.hz(top)} is noisy or distorted; the fit $uses."
    }

    const val BASS_HZ = 500.0

    private class Advice(val sentences: List<String>, val fine: Boolean, val screen: List<String> = sentences)

    /** After "goes over its limit" when the harmonic has no warning: why the tables next to the advice show none. */
    const val NARROW_TEXT = "in a band narrower than 1/3 octave (too narrow for a warning)"

    /** Aim of the hint: the SNR at which the combine fully trusts a position. */
    private const val AIM_DB = SnrCheck.GOOD_DB
    /** Distortion margin kept when raising the volume. */
    private const val SAFETY_DB = 3.0
    private const val MAX_STEP_DB = 12.0

    fun report(p: PositionResult, s: SessionSettings, rangeHz: Pair<Double, Double>, speaker: String): Report {
        val (lo0, hi) = rangeHz
        val lo = maxOf(lo0, snrLowEdgeHz(p, s.highPass))
        val f = p.response.freqHz
        val snr = p.response.snrDb
        val runs = snr?.let { SnrCheck.lowRuns(f, it, lo, hi) } ?: emptyList()
        val limits = s.distortionLimits
        val dist = p.distortion
        val usable = usableRange(p)
        val (jlo, jhi) = judgedRange(p, rangeHz)
        val dw = dist?.let { Distortion.warnings(it, limits, jlo, jhi, p.quietDistortion) } ?: emptyList()
        val dn = dist?.let { Distortion.notes(it, limits, jlo, jhi, p.quietDistortion) } ?: emptyList()
        val head = dist?.let { Distortion.headroomDb(it, limits, jlo, jhi, p.quietDistortion) }
        val comp = p.compression?.takeIf { it.fired }?.let { c ->
            "$speaker compresses at this volume: ${c.worstDropText() ?: "its response dropped by ${DisplayFmt.db(c.maxAbsDb)} at ${hz(c.atHz)}"}, between the normal sweep and the one ${DisplayFmt.dbWhole(c.stepDb)} quieter. Turn the volume down and measure again."
        }
        val lines = ArrayList<String>()
        if (runs.isNotEmpty()) {
            val where = runs.joinToString { SnrCheck.span(it.fromHz, it.toHz) }
            // one sentence per cause; what the volume can do about it is the advice, not a second cause
            lines += "Room noise: the test sound is less than ${DisplayFmt.dbWhole(SnrCheck.WARN_DB)} above the noise at $where."
        }
        for (w in dw) {
            lines += if (w.risesWithLevel) "${harmonicName(w.k)} rises sharply with level at ${SnrCheck.span(w.fromHz, w.toHz)}: up to ${DisplayFmt.pct(w.maxPct)} at ${hz(w.atHz)}, more than double its level on the sweep ${DisplayFmt.dbWhole(p.compression?.stepDb ?: 6.0)} quieter."
            else "${harmonicName(w.k)} distortion is over its ${DisplayFmt.pct(w.limitPct, trim = true)} limit at ${SnrCheck.span(w.fromHz, w.toHz)} (up to ${DisplayFmt.pct(w.maxPct)} at ${hz(w.atHz)})."
        }
        comp?.let { lines += it }
        // Two sweeps at one level with the mic held still differed by more than 1 dB, so the check says nothing either way
        val shaky = p.compression?.takeIf { it.status == CompressionStatus.NOT_RELIABLE }
        if (shaky != null) lines += "${CompressionResult.NOT_RELIABLE_TEXT}."
        val adv = advice(p, f, snr, lo, hi, head, comp != null, head?.let { h -> dw.any { it.k == h.second } } ?: false)
        val summary = ArrayList<String>()
        if (runs.isNotEmpty()) summary += "Room noise is close to the signal at ${area(runs.map { it.fromHz to it.toHz })} (see the SNR table)."
        for ((where, ws) in dw.groupBy { area(listOf(it.fromHz to it.toHz)) }) {
            val ks = ws.map { it.k }.distinct().sorted().map { "H$it" }
            val names = if (ks.size == 1) "${ks[0]} is over its limit" else ks.dropLast(1).joinToString(", ") + " and " + ks.last() + " are over their limits"
            summary += "$names at $where (see the harmonic table)."
        }
        if (comp != null) summary += "$speaker compresses at this volume (see the compression table). Turn the volume down and measure again."
        if (shaky != null) summary += "${CompressionResult.NOT_RELIABLE_TEXT} (see the compression table)."
        return Report(runs, dw, dn, comp, adv?.sentences?.joinToString(" "), lines, head, if (adv == null || adv.fine) emptyList() else adv.sentences, summary,
            if (adv == null || adv.fine) emptyList() else adv.screen, usable, jlo, jhi)
    }

    /** The note for bass H2 over its limit (not a warning): plain wording, never a volume command. */
    fun noteText(n: DistortionNote): String =
        "H2 up to ${DisplayFmt.pct(n.maxPct)} at ${hz(n.atHz)}: normal at this level and mostly inaudible. Lower the volume if you want a cleaner measurement."

    /** "Second harmonic (H2)" ... for the distortion lines; H4 and H5 are spelled out too. */
    fun harmonicName(k: Int): String = when (k) {
        2 -> "Second harmonic (H2)"; 3 -> "Third harmonic (H3)"; 4 -> "Fourth harmonic (H4)"; 5 -> "Fifth harmonic (H5)"
        else -> "Harmonic H$k"
    }

    /** "6 dB quieter (a few volume steps down)". */
    private fun quieter(db: Double) = "about ${DisplayFmt.dbWhole(db)} quieter (a few volume steps down)"
    private fun louder(db: Double) = "about ${DisplayFmt.dbWhole(db)} louder (a few volume steps up)"

    /** Where in the range, in words (no numbers): each span is named by its place, distinct names joined with "and". */
    private fun area(spans: List<Pair<Double, Double>>): String = spans.map { (from, to) ->
        when {
            to / from >= 8.0 -> "much of the range"
            to <= 100.0 -> "low bass"
            to <= 300.0 -> "bass"
            from >= 2000.0 -> "treble"
            from >= 300.0 -> "midrange"
            else -> "bass and midrange"
        }
    }.distinct().joinToString(" and ")

    private fun lc(name: String) = name.replaceFirstChar { it.lowercase() }

    /**
     * The volume advice as separate sentences (no colon run-ons); every number carries its unit, dB with one decimal like the tables.
     * [headWarned]: the harmonic of [head] also has a distortion warning (a run of at least 1/3 octave). The headroom looks at every
     * point, so a harmonic can be over its limit over a narrower span with no warning; the advice then says so, because the harmonic
     * table and the warnings next to it say none is over its limit.
     */
    private fun advice(
        p: PositionResult, f: DoubleArray, snr: DoubleArray?, lo: Double, hi: Double, head: Pair<Double, Int>?, compressed: Boolean,
        headWarned: Boolean,
    ): Advice? {
        snr ?: return null
        val all = SnrCheck.lowest(f, snr, lo, hi) ?: return null
        val bass = SnrCheck.lowest(f, snr, lo, min(hi, 200.0))
        val snrSentences = listOfNotNull(
            "The lowest SNR is ${DisplayFmt.db(all.first)} at ${hz(all.second)}.",
            bass?.takeIf { it.second != all.second }?.let { b -> "In the bass (up to ${DisplayFmt.hz(200.0)}) it is ${DisplayFmt.db(b.first)} at ${hz(b.second)}." },
        )
        val measuredDist = p.distortion != null
        if (compressed || (head != null && head.first < 0)) {
            val down = if (head != null && head.first < 0) maxOf(3.0, ceil(-head.first)) else 6.0
            val why = when {
                compressed -> "the speaker compresses at this volume"
                headWarned -> "the ${lc(harmonicName(head!!.second))} is over its limit"
                else -> "the ${lc(harmonicName(head!!.second))} goes over its limit $NARROW_TEXT"
            }
            return Advice(listOf("Make the volume ${quieter(down)}, because $why.") + snrSentences +
                (if (all.first < SnrCheck.WARN_DB) listOf("Quiet the room as well to raise the SNR.") else emptyList()), false,
                listOf("Make the volume ${quieter(down)}, because $why.") + (if (all.first < SnrCheck.WARN_DB) listOf("Quiet the room as well to raise the SNR.") else emptyList()))
        }
        val need = AIM_DB - all.first
        val distText = when {
            head != null -> "The ${lc(harmonicName(head.second))} is ${DisplayFmt.dbWhole(head.first)} of volume below its distortion limit."
            measuredDist -> "No harmonic rises above the noise."
            else -> "Distortion is not measured with pink noise."
        }
        if (need <= 0) return Advice(listOf("The volume is fine.") + snrSentences + distText, true)
        val step = min(MAX_STEP_DB, ceil(need / 3.0) * 3.0)
        val allowed = head?.let { it.first - SAFETY_DB }
        val volume = when {
            allowed == null && measuredDist -> "Make the volume ${louder(step)}."
            allowed == null -> "Make the volume ${louder(step)} if the speaker stays clean."
            allowed >= step -> "Make the volume ${louder(step)}."
            allowed >= 2.0 -> "Raise the volume by at most ${DisplayFmt.dbWhole(floor(allowed))} (a few volume steps up), or quiet the room."
            else -> "Do not raise the volume. Quiet the room instead."
        }
        return Advice(listOf(volume) + snrSentences + distText, false, listOf(volume, distText))
    }

    /** "63 Hz" / "2.35 kHz", with a non-breaking space. */
    fun hz(f: Double): String = DisplayFmt.hz(f)
}
