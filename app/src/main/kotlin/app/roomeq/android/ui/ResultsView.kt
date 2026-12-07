package app.roomeq.android.ui

import android.view.View
import android.widget.LinearLayout
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.core.analysis.UsableRange
import app.roomeq.android.core.analysis.CombineResult
import app.roomeq.android.core.analysis.Distortion
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.SnrCheck
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SpotQuality

/**
 * The Results card shared by the session and saved-session screens: a table per spot, ONE warning box per spot (everything the
 * spot's checks found, with the volume advice; the tables keep the details), the combined figures, the response graph with each spot's noise floor, and the v0.2.5 SNR, distortion and
 * compression summaries as tables, then a distortion graph per spot. Built into the current card of [ui] on construction.
 */
class ResultsView(private val ui: Ui, private val onVolume: (() -> Unit)? = null) {
    private val pal = ui.pal
    private val empty = ui.caption("No spots yet. Measure the first spot above.")
    private val levelsCaption = ui.caption("0 dBFS is full scale. Clips counts clipped samples.")
    private val posTable = ui.table()
    private val warnings = ui.callouts()
    private val combinedHead = ui.subhead("Combined")
    private val combined = ui.kv()
    private val response = ui.graph().apply { title = "Measured response per spot"; emptyText = "Measure a spot to see its response." }
    private val snrHead = ui.subhead("Signal-to-noise ratio (SNR)")
    private val snrCaption = ui.caption("Lowest SNR in the fit range per spot. Under ${Fmt.withUnit(SnrCheck.WARN_DB.toInt().toString(), "dB")} the result is noisy; the fit skips points under ${Fmt.withUnit("10", "dB")}.")
    private val snrTable = ui.table()
    private val distHead = ui.subhead("Harmonic distortion")
    private val distCaption = ui.caption()
    private val distTable = ui.table()
    private val qualHead = ui.subhead("Measurement quality")
    private val qualCaption = ui.caption()
    private val qualBox: LinearLayout = ui.box()
    /** v0.2.8: where a hint says "a few volume steps up/down": a way to the volume control (its card explains when it is locked). */
    private val volumeBtn: View? = onVolume?.let { f -> ui.btn("Go to the volume control") { f() } }
    private val compHead = ui.subhead("Compression check")
    private val compCaption = ui.caption("The first spot of a raw measurement starts with three sweeps with the mic held still: sweep 1, the same again (1b) and one 6 dB quieter (1c). A linear speaker keeps the same shape at both levels, and 1 and 1b should agree. Refine measurements skip the check.")
    private val compTable = ui.table()
    private val compNotes = ui.callouts()
    // v0.2.7: one row per sweep: where its timing reference was and the clock offset between the speaker and the mic
    private val timingHead = ui.subhead("Timing reference")
    private val timingCaption = ui.caption(
        "Each test sound starts and ends with a short ${Fmt.withUnit("5", "kHz")} to ${Fmt.withUnit("20", "kHz")} chirp. The first places the sweep exactly " +
            "(\"found at\" is the time after the play command); the time between the two gives how far the speaker's and the mic's clocks differ, " +
            "in ppm (millionths). Offsets over ${Fmt.withUnit("0.5", "ppm")} are corrected before the analysis.",
    )
    private val timingTable = ui.table()
    private val distGraphs: LinearLayout = ui.box()

    fun bind(
        positions: List<PositionResult>, s: SessionSettings?, rangeHz: Pair<Double, Double>, speaker: String,
        combine: CombineResult?, combineError: String?, extra: List<Pair<Tone, String>> = emptyList(), excludedSpots: Set<Int> = emptySet(),
        /** A Refine measured with this app's EQ on: its compression check is not comparable with a new measurement's (older sessions have one). */
        measuredWithEqOn: Boolean = false,
    ) {
        val has = positions.isNotEmpty()
        empty.visibility = if (has) View.GONE else View.VISIBLE
        posTable.visibility = if (has) View.VISIBLE else View.GONE
        levelsCaption.visibility = posTable.visibility
        posTable.set(
            listOf("Spot", "Sweeps", "Signal (dBFS)", "Noise (dBFS)", "Peak (dBFS)", "Clips"),
            positions.mapIndexed { i, p ->
                listOf(short(p.name) + (if (i in excludedSpots) "${Fmt.NB}(excluded)" else ""), sweepsUsed(p), Fmt.db(p.signalRmsDbfs), Fmt.db(p.noiseRmsDbfs), Fmt.db(p.peakDbfs), if (p.clippedSamples == 0) "None" else "${p.clippedSamples}")
            },
            numeric = setOf(2, 3, 4),
        )
        val reports = if (s != null) positions.map { SpotQuality.report(it, s, rangeHz, speaker) } else emptyList()

        // warnings: ONE box per spot with everything its checks found plus the volume advice; spots without a finding share one OK line
        val w = ArrayList<Pair<Tone, String>>()
        w += extra
        val clean = ArrayList<String>()
        val noDistortion = ArrayList<String>()
        // one bullet per cause or piece of advice. A bullet that several spots share word for word is written once, for those spots
        // ("Spots 1 to 3: ..."); what is specific to one spot stays in that spot's box.
        // one box per spot: one line per cause (no figures: the tables carry them). Volume advice identical for several spots is
        // written once ("Spots 1 to 3: ..."); what is specific to one spot stays in that spot's box.
        val causes = positions.mapIndexed { i, p -> p.warnings + (reports.getOrNull(i)?.summary ?: emptyList()) }
        val advice = positions.mapIndexed { i, _ -> reports.getOrNull(i)?.screenAdvice ?: emptyList() }
        positions.forEachIndexed { i, p ->
            if (causes[i].isEmpty() && advice[i].isEmpty()) clean += p.name
            if (p.distortion == null && p.mode == MeasureMode.SWEEP_SPOTS && s != null) noDistortion += p.name
        }
        fun box(name: String, list: List<String>) = Tone.WARN to (if (list.size == 1) "$name: ${list[0]}" else "$name:\n" + list.joinToString("\n") { "•  $it" })
        val adviceBoxes = LinkedHashMap<List<Int>, MutableList<String>>()
        advice.forEach { list -> for (t in list) adviceBoxes.getOrPut(advice.indices.filter { t in advice[it] }) { ArrayList() }.let { if (t !in it) it += t } }
        val shared = adviceBoxes.filterKeys { it.size > 1 }
        val own = positions.indices.associateWith { i -> causes[i] + adviceBoxes.filter { it.key == listOf(i) }.values.flatten() }
        // one box per spot first, then boxes for advice shared by several spots
        positions.indices.forEach { i -> if (own[i]!!.isNotEmpty()) w += box(positions[i].name, own[i]!!) }
        for ((who, list) in shared.entries.sortedByDescending { it.key.size }) w += box(groupName(who.map { positions[it].name }), list)
        if (clean.isNotEmpty() && s != null) w += Tone.OK to "No warnings for ${clean.joinToString()}."
        if (noDistortion.isNotEmpty()) w += Tone.INFO to "Distortion was not measured for ${noDistortion.joinToString()} (saved by an older version of the app)."
        combine?.let { c ->
            if (c.remeasureMlp) w += Tone.WARN to "Measure the main spot (MLP) again: ${c.remeasureReasons.joinToString("; ")}."
            c.warnings.forEach { w += Tone.WARN to it }
        }
        combineError?.let { w += Tone.ERROR to "Combining the spots failed: $it" }
        warnings.set(w)

        // combined
        val showCombined = combine != null
        combinedHead.visibility = if (showCombined) View.VISIBLE else View.GONE
        combined.set(combine?.let { c ->
            val med = c.spreadDb.filterIndexed { k, _ -> c.freqHz[k] in 100.0..10000.0 }.sorted().let { it.getOrNull(it.size / 2) ?: 0.0 }
            listOf(
                "Spots combined" to "${c.usedPositions.size} of ${positions.size}",
                "Left out (differ from the rest)" to (if (c.outlierPositions.isEmpty()) "None" else c.outlierPositions.joinToString()),
                "Median spread, ${Fmt.hzRange(100.0, 10000.0)}" to Fmt.dbU(med),
            ) + listOfNotNull(UsableRange.find(c.freqHz, c.levelDb)?.let { u ->
                "Low-end roll-off (-6 dB), from the combined response" to Fmt.hzU(u.lfMinus6Hz) +
                    (app.roomeq.android.engine.HighPassRules.limitNote(s?.highPass, u.lfMinus6Hz)?.let { " ($it)" } ?: "")
            })
        } ?: emptyList())

        // response graph
        val series = ArrayList<CurveView.Series>()
        positions.forEachIndexed { i, p ->
            val col = pal.series[i % pal.series.size]
            series += CurveView.Series(p.name, p.response.freqHz, SessionMath.smoother.smooth(p.response.freqHz, p.response.levelDb), col, 2f)
            p.response.noiseFloorDb()?.let { series += CurveView.Series("", p.response.freqHz, it, col, 1.5f, dashed = true) }
        }
        combine?.let { c -> series += CurveView.Series("Combined", c.freqHz, SessionMath.smoother.smooth(c.freqHz, c.levelDb), pal.ink, 3.5f) }
        response.series = series
        response.extraKeys = if (positions.any { it.response.noiseFloorDb() != null }) listOf(CurveView.Key("Noise floor (dashed, color of its spot)", pal.text2, dashed = true, colors = positions.indices.map { pal.series[it % pal.series.size] })) else emptyList()

        // SNR
        val (lo, hi) = rangeHz
        val snrRows = positions.mapIndexedNotNull { i, p ->
            val snr = p.response.snrDb ?: return@mapIndexedNotNull null
            val low = SnrCheck.lowest(p.response.freqHz, snr, lo, hi)
            val runs = reports.getOrNull(i)?.lowSnr ?: emptyList()
            listOf(short(p.name), low?.let { "${Fmt.dbU(it.first)} at ${Fmt.hzU(it.second)}" } ?: "—",
                if (runs.isEmpty()) "None" else runs.joinToString { SnrCheck.span(it.fromHz, it.toHz) })
        }
        vis(snrRows.isNotEmpty(), snrHead, snrCaption, snrTable)
        snrTable.set(listOf("Spot", "Lowest SNR", "Under ${Fmt.withUnit(SnrCheck.WARN_DB.toInt().toString(), "dB")} at"), snrRows)

        // distortion
        val withDist = positions.filter { it.distortion != null }
        vis(withDist.isNotEmpty() && s != null, distHead, distCaption, distTable)
        if (s != null) {
            distCaption.text = "Highest level of each harmonic inside the speaker's usable range (see below), % of the fundamental smoothed over one octave (where it is above the noise), so a room null does not inflate it. " +
                "Limits: H2 (second harmonic) ${Fmt.pctU(s.distH2Pct)}, H3 (third) ${Fmt.pctU(s.distH3Pct)}, H4 and H5 ${Fmt.pctU(s.distH45Pct)}. A value marked ! is a warning. Below ${Fmt.hzU(Distortion.H2_NOTE_BELOW_HZ)}, H2 over its limit is only a note (marked note) unless it is over ${Fmt.pctU(Distortion.H2_BASS_WARN_PCT)} or rises sharply with level."
            distTable.set(
                listOf("Spot", "H2${Fmt.NB}(%)", "H3${Fmt.NB}(%)", "H4-H5${Fmt.NB}(%)", "Over limit"),
                positions.mapIndexedNotNull { i, p ->
                    val d = p.distortion ?: return@mapIndexedNotNull null
                    val dw = reports.getOrNull(i)?.distortionWarnings ?: emptyList()
                    val dn = reports.getOrNull(i)?.distortionNotes ?: emptyList()
                    val (jl, jh) = reports.getOrNull(i)?.let { it.judgedLoHz to it.judgedHiHz }?.takeIf { it.first.isFinite() } ?: (lo to hi)
                    val h45 = listOf(maxPct(d, 4, jl, jh), maxPct(d, 5, jl, jh)).filterNotNull().maxOrNull()
                    listOf(short(p.name), ResultsViewMarks.markedH2(maxPct(d, 2, jl, jh), s.distH2Pct, dw.any { it.k == 2 }, dn.isNotEmpty()), ResultsViewMarks.marked(maxPct(d, 3, jl, jh), s.distH3Pct), ResultsViewMarks.marked(h45, s.distH45Pct),
                        if (dw.isEmpty()) (if (dn.isEmpty()) "No" else "No (H2 note)") else dw.joinToString { "H${it.k}" } + (if (dn.isEmpty()) "" else " (H2 note)"))
                },
                numeric = setOf(1, 2, 3),
            )
        }

        // measurement quality: per spot, the ranges where the SNR is low or a harmonic is over its limit
        qualBox.removeAllViews()
        vis(s != null && positions.isNotEmpty(), qualHead, qualCaption)
        volumeBtn?.visibility = if (s != null && positions.isNotEmpty()) View.VISIBLE else View.GONE
        if (s != null) {
            qualCaption.text = "Frequency ranges where the data is noisy or distorted, per spot. Amber: SNR under ${Fmt.withUnit(SnrCheck.WARN_DB.toInt().toString(), "dB")}, or a harmonic over its limit " +
                "(H2 ${Fmt.pctU(s.distH2Pct)}, H3 ${Fmt.pctU(s.distH3Pct)}, H4 and H5 ${Fmt.pctU(s.distH45Pct)}). Red: SNR under ${Fmt.withUnit("10", "dB")}. No color: a note (bass H2 over its limit; normal at this level). " +
                "Worst value: lowest SNR, or highest harmonic as % of the fundamental (counted where it is above the noise)."
            ui.within(qualBox) {
                positions.forEachIndexed { i, p ->
                    ui.caption(p.name + (if (i in excludedSpots) "${Fmt.NB}(excluded)" else "")).apply { textSize = 14f; setTextColor(pal.text) }
                    val rs = SpotQuality.ranges(p, s.distortionLimits, s.highPass, includeNotes = true)
                    ui.table().set(
                        listOf("Frequency range${Fmt.NB}(Hz)", "Problem", "Worst value", "Limit"),
                        rs.map { r -> listOf(rangeCell(r), r.problem, if (r.isSnr) Fmt.dbU(r.worst) else Fmt.pctU(r.worst), if (r.isSnr) Fmt.dbU(r.limit) else Fmt.pctU(r.limit)) },
                        numeric = setOf(2, 3), empty = "No range is noisy or over a distortion limit.",
                        rowBg = rs.mapIndexedNotNull { n, r -> if (r.note) null else n to (if (r.red) pal.errBg else pal.warnBg) }.toMap(),
                    )
                }
            }
        }

        // compression
        val comp = positions.filter { it.compression != null }
        vis(comp.isNotEmpty(), compHead, compCaption, compTable, compNotes)
        compTable.set(
            listOf("Spot", "Worst drop${Fmt.NB}(dB)", "At${Fmt.NB}(Hz)", "Repeat differs${Fmt.NB}(dB)", "Result"),
            comp.map { p ->
                val c = p.compression!!
                val judged = c.status == CompressionStatus.OK || c.status == CompressionStatus.COMPRESSES || c.status == CompressionStatus.NOT_RELIABLE
                listOf(
                    short(p.name), if (judged && c.compared > 0) Fmt.db(c.maxAbsDb) else "—", if (judged && c.atHz.isFinite()) Fmt.hzCell(c.atHz) else "—",
                    if (c.maxRepeatDb.isFinite()) Fmt.db(c.maxRepeatDb) else "—",
                    when (c.status) {
                        CompressionStatus.OK -> "OK"; CompressionStatus.COMPRESSES -> "Compresses"; CompressionStatus.NOT_RELIABLE -> "Not reliable"
                        CompressionStatus.NOT_JUDGED -> "Not judged"; CompressionStatus.SKIPPED -> "Skipped in Refine"
                    },
                )
            },
            numeric = setOf(1, 2, 3),
        )
        // why a check did not run, in the spot's own words (a result that is not reliable is already a warning above)
        compNotes.set(comp.mapNotNull { p ->
            val c = p.compression!!
            when (c.status) {
                CompressionStatus.NOT_JUDGED, CompressionStatus.SKIPPED -> Tone.INFO to "${p.name}: ${c.decisionText()}."
                CompressionStatus.OK, CompressionStatus.COMPRESSES, CompressionStatus.NOT_RELIABLE -> if (c.compared == 0) null else {
                    val head = listOfNotNull(c.worstDropText(), c.rangeText() ?: if (c.beforeRangeRule) CompressionResult.BEFORE_RANGE_RULE_TEXT else null).joinToString("; ")
                    Tone.INFO to "${p.name}: $head." + (if (measuredWithEqOn && c.compared > 0) " Measured with EQ on: this app's EQ was on while this check ran, so its result cannot be compared with a new measurement's." else "")
                }
            }
        })

        // timing reference, per sweep (v0.2.7; older sessions have none)
        val timed = positions.filter { it.timing.isNotEmpty() }
        vis(timed.isNotEmpty(), timingHead, timingCaption, timingTable)
        timingTable.set(
            listOf("Spot", "Sweep", "Timing reference"),
            timed.flatMap { p -> p.timing.map { t -> listOf(short(p.name), t.sweep, t.text()) } },
        )

        // distortion graphs
        distGraphs.removeAllViews()
        if (s != null) ui.within(distGraphs) {
            withDist.forEachIndexed { n, p ->
                ui.graph().apply {
                    title = "Distortion — ${p.name}"
                    yLabel = "Level re fundamental (dB)"
                    showLegend = n == 0   // the legend is the same for every spot: shown once, under the first graph
                    this.series = distortionSeries(p.distortion!!, s)
                    // the speaker's usable range: shaded; below and above it the data is greyed out and not judged
                    reports.getOrNull(positions.indexOf(p))?.let { r ->
                        if (r.judgedLoHz.isFinite() && r.judgedHiHz > r.judgedLoHz) { fitRange = r.judgedLoHz to r.judgedHiHz; rangeLabels = "Judged range (speaker's usable range)" to "Not judged (below the low-end roll-off)" }
                    }
                }
            }
            val notes = withDist.mapNotNull { p -> reports.getOrNull(positions.indexOf(p))?.let { r -> rangeNote(p.name, r, rangeHz, s) } }
            if (notes.isNotEmpty()) ui.caption(notes.joinToString("\n"))
            if (withDist.isNotEmpty()) ui.caption("H2 at 2f, H3 at 3f, shown at the fundamental f, as % of the fundamental smoothed over one octave. Gaps: below the noise or above the calibration range. Total harmonic distortion is for information only. The legend under the first graph applies to every spot.")
        }
    }

    /** "Spot 1: judged 30 Hz to 16 kHz; below 30 Hz the speaker is rolling off (data shown greyed, not judged)." */
    private fun rangeNote(name: String, r: SpotQuality.Report, rangeHz: Pair<Double, Double>, s: SessionSettings? = null): String? {
        val u = r.usable ?: return null
        if (!r.judgedLoHz.isFinite()) return null
        val cuts = listOfNotNull(
            if (r.judgedLoHz > rangeHz.first * 1.0001) "below ${Fmt.hzU(r.judgedLoHz)} the speaker is rolling off" else null,
        )
        // v0.3.1: only the low end has a roll-off rule; the top is limited by the SNR and the calibration range alone
        val minus6 = "low-end roll-off -6 dB at ${Fmt.hzU(u.lfMinus6Hz)}" +
            (app.roomeq.android.engine.HighPassRules.limitNote(s?.highPass, u.lfMinus6Hz)?.let { "; low end: $it" } ?: "")
        return "$name: judged ${DisplayFmt.hzSpan(r.judgedLoHz, r.judgedHiHz)} ($minus6)" +
            (if (cuts.isEmpty()) "." else "; " + cuts.joinToString("; ") + ": that data is grayed, below the speaker's range (rolling off), not judged.")
    }

    /** "1 (MLP)" for "Spot 1 (MLP)": the table's column is titled Spot. */
    /** "20.0 to 30.0" (the unit is in the column title; digits only, so a range never splits at the line end). */
    private fun rangeCell(r: SpotQuality.QualityRange) = "%.1f${Fmt.NB}to${Fmt.NB}%.1f".format(java.util.Locale.US, r.loHz, r.hiHz)

    private fun short(name: String) = name.removePrefix("Spot ").replace(" (", "${Fmt.NB}(")

    private fun vis(on: Boolean, vararg v: View) = v.forEach { it.visibility = if (on) View.VISIBLE else View.GONE }

    private fun sweepsUsed(p: PositionResult): String {
        val sp = p.spot ?: return if (p.mode == MeasureMode.MOVING_MIC) "Moving mic" else "-"
        return "${sp.usedIndices.size} of ${p.sweeps.size}"
    }

    /** The highest level of harmonic [k] in the fit range as percent of the fundamental; null when it is not reported there. */
    private fun maxPct(d: DistortionResult, k: Int, lo: Double, hi: Double): Double? {
        if (k > d.maxHarmonic) return null
        val r = d.judgedRelativeDb(k)
        val m = d.freqHz.indices.filter { d.freqHz[it] in lo..hi && r[it].isFinite() }.maxOfOrNull { r[it] } ?: return null
        return DistortionResult.percent(m)
    }

    private fun distortionSeries(d: DistortionResult, s: SessionSettings): List<CurveView.Series> {
        val f = d.freqHz
        val c2 = pal.series[0]; val c3 = pal.series[1]
        val h2 = DistortionResult.db(s.distH2Pct); val h3 = DistortionResult.db(s.distH3Pct); val h45 = DistortionResult.db(s.distH45Pct)
        return buildList {
            add(CurveView.Series("H2 (2nd harmonic)", f, d.judgedRelativeDb(2), c2, 2.5f))
            add(CurveView.Series("H3 (3rd harmonic)", f, d.judgedRelativeDb(3), c3, 2.5f))
            if (d.maxHarmonic >= 4) add(CurveView.Series("H4 (4th harmonic)", f, d.judgedRelativeDb(4), pal.series[2], 1.5f))
            if (d.maxHarmonic >= 5) add(CurveView.Series("H5 (5th harmonic)", f, d.judgedRelativeDb(5), pal.series[3], 1.5f))
            add(CurveView.Series("Total harmonic distortion (for information)", f, d.thdDb(), pal.text, 1.5f))
            add(CurveView.Series(limitLabel("H2 limit", s.distH2Pct), f, DoubleArray(f.size) { h2 }, c2, 1.5f, dashed = true))
            add(CurveView.Series(limitLabel("H3 limit", s.distH3Pct), f, DoubleArray(f.size) { h3 }, c3, 1.5f, dashed = true))
            if (d.maxHarmonic >= 4) add(CurveView.Series(limitLabel("H4 and H5 limit", s.distH45Pct), f, DoubleArray(f.size) { h45 }, pal.series[2], 1.5f, dashed = true))
        }
    }

    companion object {
    /** "Spot 2", "Spots 1 (MLP) and 2", "Spots 1 to 3" (consecutive numbers), "Spots 1, 3 and 4". */
    fun groupName(names: List<String>): String {
        if (names.size == 1) return names[0]
        if (!names.all { it.startsWith("Spot ") }) return names.joinToString()
        val nums = names.map { it.removePrefix("Spot ") }
        val ints = nums.map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() }
        if (nums.size >= 3 && ints.all { it != null } && ints.zipWithNext().all { (a, b) -> b!! == a!! + 1 }) return "Spots ${ints.first()} to ${ints.last()}"
        return "Spots " + nums.dropLast(1).joinToString(", ") + " and " + nums.last()
    }

        /** "H2 limit 3.0 % (-30.5 dB)": the axis is in dB, so the limit shows both. */
        fun limitLabel(name: String, pct: Double) = "$name ${Fmt.pctU(pct)} (${Fmt.dbU(DistortionResult.db(pct))})"

        fun typeName(t: BandType) = when (t) {
            BandType.PEAK -> "Peak"; BandType.LOW_SHELF -> "Low shelf"; BandType.HIGH_SHELF -> "High shelf"
            BandType.HIGH_PASS -> "High-pass"; BandType.LOW_PASS -> "Low-pass"; BandType.NOTCH -> "Notch"
        }
    }
}

/** The table cell for a harmonic's highest level: its percent, with " !" when it is over [limitPct] (the caption says what "!" means). */
object ResultsViewMarks {
    fun marked(v: Double?, limitPct: Double): String = if (v == null) "—" else Fmt.pct(v) + if (v > limitPct) " !" else ""

    /** H2 (rule 2): "!" only when it is a warning; "note" when it is over its limit but only a note; bass H2 under 10 % is not a fault. */
    fun markedH2(v: Double?, limitPct: Double, warns: Boolean, note: Boolean): String =
        if (v == null) "—" else Fmt.pct(v) + if (warns) " !" else if (note) " note" else ""
}
