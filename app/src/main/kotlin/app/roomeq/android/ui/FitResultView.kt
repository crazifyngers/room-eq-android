package app.roomeq.android.ui

import android.view.View
import app.roomeq.android.core.fit.Ringing
import app.roomeq.android.engine.FitChoices
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionMath

/**
 * One fit result (v0.2.7), in the order of the fit-screen mockup: warnings, the response graph, "Choose a fit" (the three
 * choices as a radio list, plus a row picked from the table), the Compare table, the tappable "Filters vs error" table, the
 * filters of the selected fit, a labelled summary and notes. [bind] takes the primary outcome (it holds the alternatives and the
 * pickable rows) and the one on screen.
 */
class FitResultView(private val ui: Ui) {
    private val pal = ui.pal
    private val empty = ui.caption("No fit yet.")
    private val warn = ui.callouts()
    private val graph = ui.graph()
    private val eqGraph = ui.graph()
    private val chooseHead = ui.subhead("Choose a fit")
    private val choose = ui.choices()
    private val chooseExplain = ui.caption()
    private val cmpHead = ui.subhead("Compare")
    private val cmpCaption = ui.caption()
    private val cmpTable = ui.table()
    private val nHead = ui.subhead("Filters vs error")
    private val nCaption = ui.caption()
    private val nTable = ui.table()
    private val filtHead = ui.subhead("Filters in this fit")
    private val filtCaption = ui.caption("Ringing (ms): time until the filter's sound has died away by 60${Fmt.NB}dB.")
    private val filters = ui.table()
    private val prevHead = ui.subhead("Filters before this refine")
    private val prevFilters = ui.table()
    private val sumHead = ui.subhead("This fit in numbers")
    private val summary = ui.kv()
    private val sumCaption = ui.caption("Target level is the 0 dB line on the graph. The combined EQ must never boost above 0 dB, so it cannot clip.")
    private val notes = ui.callouts()

    private var primary: FitOutcome? = null
    private var pick: ((FitOutcome) -> Unit)? = null

    private val all get() = listOf<View>(warn, graph, eqGraph, chooseHead, choose, chooseExplain, cmpHead, cmpCaption, cmpTable, nHead, nCaption, nTable, filtHead, filtCaption, filters, prevHead, prevFilters, sumHead, summary, sumCaption, notes)

    /** Clears the view (\"No fit yet.\"). */
    /** While a fit runs the "press Fit EQ" line is hidden (the progress panel says what is happening); [showMessage] brings it back if there is still no fit. */
    fun hideMessage() { empty.visibility = View.GONE }
    fun showMessage() { if (primary == null) empty.visibility = View.VISIBLE }

    fun clear(msg: String = "No fit yet.") {
        empty.text = msg
        all.forEach { it.visibility = View.GONE }
        empty.visibility = View.VISIBLE
        primary = null
    }

    /**
     * [r] is the primary outcome (the first-limit fit, with its alternatives and pickable rows), [o] the one on screen. [extraTop]
     * are callouts shown first (the stream check); [facts] go at the top of the summary (fit id, positions, weighting).
     */
    fun bind(r: FitOutcome, o: FitOutcome, targetName: String, onPick: (FitOutcome) -> Unit, extraTop: List<Pair<Tone, String>> = emptyList(), facts: List<Pair<String, String>> = emptyList()) {
        primary = r; pick = onPick
        empty.visibility = View.GONE
        all.forEach { it.visibility = View.VISIBLE }
        warn.set(listOfNotNull(o.stoppedEarly?.let { Tone.WARN to it }) + extraTop + o.warnings.map { Tone.WARN to it })
        if (extraTop.isEmpty() && o.warnings.isEmpty() && o.stoppedEarly == null) warn.visibility = View.GONE

        plot(o)

        val hasChoices = r.option.isNotEmpty()
        listOf(chooseHead, choose, chooseExplain, cmpHead, cmpCaption, cmpTable).forEach { it.visibility = if (hasChoices) View.VISIBLE else View.GONE }
        if (hasChoices) { chooser(r, o); compare(r, o) }

        val table = r.searchTable
        listOf(nHead, nCaption, nTable).forEach { it.visibility = if (table.isNotEmpty()) View.VISIBLE else View.GONE }
        if (table.isNotEmpty()) nTableFill(r, o)

        filtHead.text = "Filters in this fit (${o.bands.size})"
        val t60 = o.t60Seconds
        filters.set(
            listOf("#", "Type", "Frequency", "Gain${Fmt.NB}(dB)", "Q", "Ringing${Fmt.NB}(ms)"),
            o.bands.mapIndexed { i, b -> listOf("${i + 1}", FitText.typeName(b.type), Fmt.hzU(b.frequency), Fmt.dbSigned(b.gain), Fmt.q(b.q), Fmt.msFromSec(t60[i])) },
            numeric = setOf(0, 2, 3, 4, 5), empty = "No filters: the measurement is already within the goal.",
        )
        val prev = o.previousBands
        listOf(prevHead, prevFilters).forEach { it.visibility = if (prev.isNotEmpty()) View.VISIBLE else View.GONE }
        prevFilters.set(
            listOf("#", "Type", "Frequency", "Gain${Fmt.NB}(dB)", "Q"),
            prev.mapIndexed { i, b -> listOf("${i + 1}", FitText.typeName(b.type), Fmt.hzU(b.frequency), Fmt.dbSigned(b.gain), Fmt.q(b.q)) },
            numeric = setOf(0, 2, 3, 4),
        )

        summary.set(facts + buildList {
            if (o.option.isNotEmpty()) add("Showing" to FitText.nbUnits(o.optionLabel()))
            if (o.structureLabel.isNotEmpty()) add("Filter layout" to o.structureLabel)
            add("Target" to targetName)
            add("Fit range" to Fmt.hzRange(o.fitLowHz, o.fitHighHz))
            add("Flatness goal (± dB)" to Fmt.plainDb(o.flatnessDb))
            add("Target level (dB)" to Fmt.db(o.targetLevelDb))
            add("Level aligned over" to Fmt.hzRange(o.alignLowHz, o.alignHighHz))
            if (o.manualOffsetDb != 0.0) add("Manual level offset (dB)" to Fmt.dbSigned(o.manualOffsetDb))
            add("Spots used" to o.usedPositionCount.toString())
            add("Average error after EQ (dB)" to Fmt.db(o.residualRmsDb))
            if (o.weightedRmsDb.isFinite()) add("Bass-weighted error (dB)" to Fmt.db(o.weightedRmsDb))
            add("Highest leftover peak (dB)" to Fmt.dbSigned(o.residualMaxDb))
            add("Deepest leftover dip (dB)" to Fmt.dbSigned(o.residualMinDb))
            add("Highest combined EQ (dB)" to "${Fmt.dbSigned(o.summedEqMaxDb)} (${if (o.summedEqMaxDb <= 0.0) "OK" else "FAILED"})")
            add("Total ringing of all filters (ms)" to Fmt.msFromSec(Ringing.score(o.bands)))
        })

        notes.set(buildList {
            o.exclusionNote?.let { add(Tone.INFO to "$it (hatched gray on the graph; no filter is centered there).") }
            o.notes.forEach { add(Tone.INFO to FitText.plainNote(it)) }
        })
    }

    private fun select(o: FitOutcome) = pick?.invoke(o)

    private fun chooser(r: FitOutcome, o: FitOutcome) {
        val items = ArrayList<ChoiceList.Item>()
        // choices that give the same filters are ONE card (the name once, "same result" once)
        FitChoices.columns(r).forEach { col ->
            val c = col.outcome
            val sub = "${Fmt.count(c.bands.size, "filter")}, average error ${Fmt.dbU(c.residualRmsDb)}"
            val key = col.keys.firstOrNull { it == o.option } ?: col.keys.first()
            if (!col.sameResult) items += ChoiceList.Item(key, FitText.nbUnits(FitChoices.nameOf(c)), sub)
            else {
                val tight = Fmt.plainDb(r.peakAllowDb); val goal = Fmt.plainDb(r.peakAllowGoalDb)
                val both = col.keys.toSet() == setOf(SessionMath.OPTION_TIGHT, SessionMath.OPTION_GOAL)
                val name = if (both) "Fewest filters, peaks within ${if (tight == goal) Fmt.withUnit(tight, "dB") else "${tight}${Fmt.NB}dB or ${Fmt.withUnit(goal, "dB")}"}"
                           else col.keys.joinToString(" and ") { k -> FitChoices.nameOf(r.choice(k)!!) }
                items += ChoiceList.Item(key, FitText.nbUnits(name), "$sub\nSame result for ${if (both) "both limits" else "each name"}")
            }
        }
        if (SessionMath.pickedN(o.option) != null) items += ChoiceList.Item(o.option, FitText.nbUnits(FitChoices.nameOf(o)), "Picked from the table below\nAverage error ${Fmt.dbU(o.residualRmsDb)}")
        choose.set(items, o.option) { k -> (if (k == o.option) o else r.choice(k))?.let { select(it) } }
        chooseExplain.text = FitText.explanation(o.option, r.rmsToleranceDb, r.peakAllowDb, r.peakAllowGoalDb)
    }

    private fun compare(r: FitOutcome, o: FitOutcome) {
        val cols = FitChoices.columns(r)
        // v0.2.7: column headers are the full choice names (the same words as the choice list); long headers wrap
        val tight = Fmt.plainDb(r.peakAllowDb); val goal = Fmt.plainDb(r.peakAllowGoalDb)
        fun title(c: FitChoices.Column) = FitText.compareTitle(c.keys, tight, goal) { k -> FitChoices.nameOf(r.choice(k)!!) }
        val dB = "${Fmt.NB}(dB)"
        val rows = listOf(
            "Filters" to { x: FitOutcome -> x.bands.size.toString() },
            "Average error$dB" to { x: FitOutcome -> Fmt.db(x.residualRmsDb) },
            "Bass-weighted error$dB" to { x: FitOutcome -> if (x.weightedRmsDb.isFinite()) Fmt.db(x.weightedRmsDb) else "–" },
            "Highest leftover peak$dB" to { x: FitOutcome -> Fmt.dbSigned(x.residualMaxDb) },
            "Deepest leftover dip$dB" to { x: FitOutcome -> Fmt.dbSigned(x.residualMinDb) },
            "Highest combined EQ$dB" to { x: FitOutcome -> Fmt.dbSigned(x.summedEqMaxDb) },
        )
        cmpCaption.text = "Errors and peaks are predicted after the EQ."
        cmpTable.set(
            listOf("") + cols.map { title(it) },
            rows.map { (label, f) -> listOf(label) + cols.map { f(it.outcome) } },
            numeric = (1..cols.size).toSet(), maxFirstColLines = 2,
        )
    }

    private fun nTableFill(r: FitOutcome, o: FitOutcome) {
        val table = r.searchTable
        nCaption.text = "Tap a row to use exactly that many filters (0 = no EQ). Each row is the lowest error found with that many filters (average error / bass-weighted error); more filters help less and less. A row with a choice name selects that choice."
        val tags = HashMap<Int, MutableList<String>>()
        val choiceAt = HashMap<Int, FitOutcome>()
        FitChoices.toggle(r).forEach { c ->
            tags.getOrPut(c.bands.size) { mutableListOf() } += FitText.nbUnits(FitChoices.nameOf(c))
            choiceAt.putIfAbsent(c.bands.size, c)
        }
        val marks = table.indices.filter { table[it].n == o.bands.size }.toSet()
        nTable.set(
            listOf("Filters", "Average error (dB) / bass-weighted error (dB)", "Highest leftover peak (dB)", "Choice"),
            table.map { row ->
                // a row that is one of the choices shows that choice's own numbers (the table keeps the best structure per count, a choice may use another)
                val c = choiceAt[row.n]
                listOf(row.n.toString(), Fmt.db(c?.residualRmsDb ?: row.rmsDb) + (c?.weightedRmsDb ?: row.weightedRmsDb).let { if (it.isFinite()) "${Fmt.NB}/${Fmt.NB}${Fmt.db(it)}" else "" }, Fmt.dbSigned(c?.residualMaxDb ?: row.maxDb), (tags[row.n]?.distinct()?.joinToString("\n") ?: "") + if (row.n >= 1 && r.picks[row.n] == null) " (not selectable)" else "") },
            numeric = setOf(1, 2), highlight = marks,
            onRow = { i -> table[i].n.let { n -> (FitChoices.toggle(r).firstOrNull { it.bands.size == n } ?: r.picks[n])?.let { select(it) } } },
        )
    }

    private fun plot(r: FitOutcome) {
        val band = CurveView.Goal(r.freqHz, r.targetDb, r.flatnessDb, "Goal band (± ${Fmt.dbU(r.flatnessDb)})")
        val range = if (r.fitLowHz.isFinite() && r.fitHighHz.isFinite()) r.fitLowHz to r.fitHighHz else null
        val raw = if (r.kind == MeasureKind.RAW) r.smoothedDb else DoubleArray(r.freqHz.size) { r.predictedDb[it] - r.eqDb[it] }
        val ex = r.excludedSpans().filter { (a, b) -> b >= r.fitLowHz && a <= r.fitHighHz }
        graph.title = "Response before and after the EQ"
        graph.series = buildList {
            add(CurveView.Series(if (r.kind == MeasureKind.RAW) "Measured (smoothed)" else "Without EQ (estimate)", r.freqHz, raw, pal.measured, 2f))
            if (r.kind == MeasureKind.REFINE) add(CurveView.Series("Measured with EQ on", r.freqHz, r.smoothedDb, pal.series[3], 2f))
            add(CurveView.Series("Target", r.freqHz, r.targetDb, pal.target, 2f, dashed = true))
            add(CurveView.Series("After EQ (predicted)", r.freqHz, r.predictedDb, pal.series[0], 3f))
        }
        graph.goal = band; graph.fitRange = range; graph.excluded = ex
        // the EQ's own gain on its own chart: dB of gain, 0 dB at the top (the combined EQ never boosts)
        eqGraph.title = "EQ curve (gain of the filters)"; eqGraph.yLabel = "EQ gain (dB)"; eqGraph.yMax = 0.0
        eqGraph.series = listOf(CurveView.Series("EQ gain", r.freqHz, r.eqDb, pal.series[1], 3f))
        eqGraph.fitRange = range
    }
}
