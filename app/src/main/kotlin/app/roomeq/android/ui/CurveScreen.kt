package app.roomeq.android.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.RefinePass
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SessionTree
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.StoredFit
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.node
import app.roomeq.android.engine.pass
import app.roomeq.android.engine.rootIsLegacyRefine

/**
 * The Curve screen (redesign 2026-12, mockup screens 10-13): one curve or refine pass of the EQ tab, pushed over the tab. Its header (the curve's
 * name, "<speaker> · session <time>", ‹ back to the EQ tab and one ⋯) is the session shell's; this class draws the body and the footer: not fitted
 * yet (its fit settings, "Fit this curve"), fitting (progress, Stop fit), or fitted (fit settings line, the choices, the chart, the filters, the
 * summary, Refine, and the Apply bar with "Applied · <time>" and Undo beside it). Plain views: the data and the taps are [CurvesScreen]'s.
 */
class CurveScreen(private val c: CurvesScreen) {
    /** Draws node [id] (it exists in the session) into the curves view and the footer. */
    fun render(id: String): Unit = with(c) { detail(id) }

    private fun CurvesScreen.detail(id: String) {
        val node = session.node(id)!!
        val curve = session.curveOf(id)!!
        val stored = session.chosenFit(id)
        val fitting = state.fitProgressText != null && state.fittingNodeId == id
        // the curve's name and "<speaker> · session <time>" are in the header, its ⋯ is the header's; only "Not fitted yet" stays here
        if (stored == null && !fitting) {
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(a).apply {
                text = "Not fitted yet"; tag = "node-pill"; textSize = 12f; setTypeface(typeface, Typeface.BOLD)
                setTextColor(pal.warnFg); background = rounded(pal.warnBg, a.dpF(10)); setPadding(a.dp(8), a.dp(2), a.dp(8), a.dp(2))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            ui.add(row, top = 0)
        }
        if (stored != null && !fitting) fromSpots(id, stored)
        state.otherEqLine?.let { line -> ui.add(TextView(a).apply { text = line; tag = "other-eq"; textSize = 12f; setTextColor(pal.text2) }, top = 2) }
        if (curve.legacy || session.rootIsLegacyRefine) ui.add(TextView(a).apply { text = SessionTree.LEGACY_REFINE_MESSAGE; tag = "legacy-note"; textSize = 12f; setTextColor(pal.text2) }, top = 4)

        if (fitting) { fittingView(id); return }
        if (stored == null) { unfitted(id, node is RefinePass); return }

        // fitted: settings line (opens the sheet), the side chips of a pair, the choices, the chart, the table, the summary
        val pair = stored.right != null
        ui.cap("Fit settings")
        val (head, sub) = settingsLines(settingsOf(id))
        ui.rowCard().row(head, sub, tag = "fit-settings") { lastSheet = fitSettingsSheet(id).show() }
        if (pair) ui.chips().set(listOf("Left", "Right"), if (side == Side.L) 0 else 1) { i -> side = if (i == 0) Side.L else Side.R; render() }
        val oc = outcomeOf(id, if (pair) side else Side.L)
        if (oc == null) ui.caption("Loading the fit…") else {
            val (r, o) = oc
            if (r.option.isNotEmpty()) {
                val (items, sel) = choiceItems(r, o)
                ui.cap(if (pair) "Pick a fit (both sides use the same choice)" else "Pick a fit")
                ui.seg().set(items.map { it.second to it.third }, sel) { i -> act.chooseOption(id, items[i].first) }
            }
            // a fit from fewer than 3 spots: said before the chart; nothing is blocked
            spotCounts(id).getOrNull(if (pair && side == Side.R) 1 else 0)?.takeIf { it < FEW_SPOTS }?.let {
                ui.add(Callouts.callout(a, pal, Tone.WARN, FEW_SPOTS_WARNING, plain = true).apply { tag = "few-spots-warning"; setTextIsSelectable(false) }, top = 10)
            }
            chart(o, if (pair) side else null, curve.id, if (pair) sharedRange(id) else null)
            filterTable(o)
            summary(id, pair)
        }
        if (!curve.legacy && !session.rootIsLegacyRefine) {
            ui.rowCard().row("Refine this curve", "Opens its settings first.", titleColor = pal.accent, tag = "refine") { lastSheet = refineSheet(curve.id).show() }
        }
        applyFooter(id)
    }

    /** First line of a fitted curve: "From 3 spots · fit range 40 Hz - 16.7 kHz" (the spots of the side shown for an Individual fit). */
    private fun CurvesScreen.fromSpots(id: String, stored: StoredFit) {
        val counts = spotCounts(id)
        if (counts.isEmpty()) return
        val pair = stored.right != null
        val n = counts[if (pair && side == Side.R) 1 else 0]
        val range = fitRangeOf(outcomeOf(id, if (pair) side else Side.L)?.second)
        ui.add(TextView(a).apply { text = "From ${spotsText(n)}" + (range?.let { " · fit range $it" } ?: ""); tag = "from-spots"; textSize = 14f; setTextColor(pal.text2) }, top = 4)
    }

    /** The fit summary: one line per side for a pair, else the mockup's line. */
    private fun CurvesScreen.summary(id: String, pair: Boolean) {
        val s = settingsOf(id)
        if (!pair) {
            val n = outcomeOf(id)?.second?.bands?.size ?: shownStored(id)?.bands?.size ?: 0
            ui.caption(summaryLine(n, s) + " · listed low to high").tag = "fit-summary"
            return
        }
        val lines = Side.entries.mapNotNull { sd ->
            val o = outcomeOf(id, sd)?.second ?: return@mapNotNull null
            "${sd.word}: ${Fmt.count(o.bands.size, "filter")} · flat within ±${Fmt.plainDb(o.flatnessDb)}${Fmt.NB}dB · summed max ${Fmt.dbSignedU(o.summedEqMaxDb)}"
        }
        val gain = session.chosenFit(id)?.sideGainDb?.filterValues { it != 0.0 }.orEmpty()
        ui.caption((lines + listOfNotNull(gain.entries.firstOrNull()?.let { (sd, g) -> "${sd.word} side lowered by ${Fmt.dbU(-g)} to match the other side" }) +
            "Boost up to ${Fmt.plain(s.maxBoostDb)}${Fmt.NB}dB per filter · each side's combined fit never above 0${Fmt.NB}dB · listed low to high").joinToString("\n")).tag = "fit-summary"
    }

    /**
     * The footer of a fitted curve. On the speaker: a greyed "Applied · 9:14 AM" and, beside it when the speaker has something to go back to,
     * "Undo · back to before <time>" (an enabled outlined button; with nothing to undo, Applied takes the whole row). Otherwise "Apply to <speaker>".
     * "Applied" is said only here.
     */
    private fun CurvesScreen.applyFooter(id: String) {   // Undo here is only ever the undo of this node's apply (state.undoIsApplyOf)
        val key = shownKey(id) ?: ""
        val av = state.applied(id, key)
        if (av?.applied == true) {
            val done = shell.footerButton(av.state!!.buttonText()) {}.also { it.tag = "apply"; it.isEnabled = false }
            if (!state.canUndo || !state.undoIsApplyOf(id)) { shell.footer(done); return }
            val undo = shell.footerButton(state.undoBeforeMs?.let { "Undo · back to before ${FitText.timeShort(it)}" } ?: "Undo", primary = false) { act.undo() }.also { it.tag = "undo" }
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL; tag = "footer-row"
                addView(done, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                addView(undo, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = a.dp(8) })
            }
            shell.footer(row)
        } else {
            shell.footer(shell.footerButton("Apply to ${state.speaker}") { lastSheet = applySheet(id).show() }.also { it.tag = "apply"; it.isEnabled = !state.busy })
        }
    }

    /** An unfitted curve or pass: its settings, editable; the fit starts only on the footer's button. */
    private fun CurvesScreen.unfitted(id: String, isPass: Boolean) {
        val base = settingsOf(id)
        fun change(s: SessionSettings) { drafts[id] = s; act.settingsChanged(id, s); render() }
        ui.cap("Fit settings. Nothing is fitted until you tap the button.")
        val c = ui.rowCard()
        if (isPass) {
            val have = session.pass(id)?.appliedBands?.size ?: 0
            val n = base.refineMaxNewFilters
            c.stepper("Max new filters", "Added on top of the ${Fmt.count(have, "filter").replace(' ', Fmt.NB[0])} it has · 0${Fmt.NB}to${Fmt.NB}5", n.toString(), "set-new-filters",
                minus = if (n > 0) ({ change(base.copy(refineMaxNewFilters = n - 1)) }) else null, plus = if (n < 5) ({ change(base.copy(refineMaxNewFilters = n + 1)) }) else null)
        } else {
            val n = base.maxFilters
            c.stepper("Max filters", "1${Fmt.NB}to${Fmt.NB}20 · ${if (stereo) "per side" else "per channel"} · default${Fmt.NB}10", n.toString(), "set-max-filters",
                minus = if (n > CurvesScreen.MIN_FILTERS) ({ change(base.copy(maxFilters = n - 1)) }) else null, plus = if (n < CurvesScreen.MAX_FILTERS) ({ change(base.copy(maxFilters = n + 1)) }) else null)
        }
        val fl = base.flatnessDb
        c.stepper("Flatness goal", "Filters are added only where the result is further than this from the target", "±${Fmt.plainDb(fl)}${Fmt.NB}dB", "set-flatness",
            minus = if (fl - 0.5 >= SessionSettings.MIN_FLATNESS_DB - 1e-9) ({ change(base.copy(flatnessDb = fl - 0.5)) }) else null,
            plus = if (fl + 0.5 <= SessionSettings.MAX_FLATNESS_DB + 1e-9) ({ change(base.copy(flatnessDb = fl + 0.5)) }) else null)
        val mb = base.maxBoostDb
        c.stepper("Max boost per filter", "Combined fit still never above 0${Fmt.NB}dB · default 3${Fmt.NB}dB", "${Fmt.plain(mb)}${Fmt.NB}dB", "set-max-boost",
            minus = if (mb > 1.0) ({ change(base.copy(maxBoostDb = mb - 1.0, shelfMaxBoostDb = minOf(base.shelfMaxBoostDb, maxOf(SessionSettings.DEFAULT_MAX_BOOST_DB, mb - 1.0)))) }) else null,
            plus = if (mb < 12.0) ({ change(base.copy(maxBoostDb = mb + 1.0)) }) else null)
        val c2 = ui.rowCard()
        if (!isPass) {
            c2.toggle("Allow low shelf", null, base.allowLowShelf, "set-low-shelf") { change(base.copy(allowLowShelf = it)) }
            c2.toggle("Allow high shelf", null, base.allowHighShelf, "set-high-shelf") { change(base.copy(allowHighShelf = it)) }
        }
        c2.toggle("Narrow bass filters", "Q up to 10 below 200${Fmt.NB}Hz", base.narrowBass, "set-narrow-bass") { change(base.copy(narrowBass = it)) }
        if (stereo && !isPass) {
            val d = state.sideLevel
            if (d != null && d.supported) c2.toggle("Match side levels", "${d.text()}. Lowers the louder side, never a boost.", base.matchSideLevels, "set-match-sides") { change(base.copy(matchSideLevels = it)) }
        }
        rangeText()?.let { c2.row("Fit range", "Set by the mic calibration's range", it, chevron = false, tag = "set-fit-range") }
        c2.row("More fit settings", "Weighting of spots, level, smoothing, shelf limits, peak limits, time limit", tag = "set-more") { lastSheet = fitSettingsSheet(id, fitNow = false).show() }
        ui.caption(summaryLine(if (isPass) (session.pass(id)?.appliedBands?.size ?: 0) + base.refineMaxNewFilters else base.maxFilters, base, upTo = true) + if (stereo) " · each side" else "").tag = "fit-summary-planned"
        val go = shell.footerButton(if (isPass) "Fit this refine pass" else "Fit this curve") { act.fitAgain(id, settingsOf(id)) }.also { it.tag = "fit-now"; it.isEnabled = !state.busy }
        val note = TextView(a).apply { text = "The time left shows while it runs${if (stereo) " (left, then right)" else ""}."; textSize = 12f; setTextColor(pal.text2); gravity = Gravity.CENTER }
        shell.footer(go, note)
    }

    private fun CurvesScreen.fittingView(id: String) {
        ui.add(progressPanel(id), top = 12)
        val s = settingsOf(id)
        ui.cap("The fit uses these settings. Stop fit keeps the curve unfitted.")
        ui.rowCard().row(summaryLine(s.maxFilters, s, upTo = true), (if (stereo) "Each side on its own" else "One fit") + " · flat within ±${Fmt.plainDb(s.flatnessDb)}${Fmt.NB}dB" + (rangeText()?.let { " · fit $it" } ?: ""), chevron = false, tag = "fit-running-settings")
        shell.footer(shell.footerButton("Stop fit", primary = false) { act.cancelFit() }.also { it.tag = "cancel-fit" })
    }

    private fun CurvesScreen.progressPanel(id: String): View = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; tag = "fit-progress"
        background = rounded(pal.card, a.dpF(12), pal.stroke, a.dp(1)); setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12))
        addView(TextView(a).apply { text = "Fitting ${nodeName(id)}"; textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) })
        val f = state.fitFraction
        addView(ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = "fit-bar"; max = 1000; isIndeterminate = !f.isFinite(); if (f.isFinite()) progress = (f * 1000).toInt()
            progressTintList = ColorStateList.valueOf(pal.accent); progressBackgroundTintList = ColorStateList.valueOf(pal.stroke); indeterminateTintList = ColorStateList.valueOf(pal.accent)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(12)).apply { topMargin = a.dp(10) })
        addView(TextView(a).apply { text = state.fitProgressText ?: "Fitting…"; tag = "fit-progress-text"; textSize = 14f; setTextColor(pal.text2) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(8) })
        addView(android.widget.Button(a).apply { text = "Use the fit so far"; tag = "best-so-far"; Buttons.style(this, pal, false); setOnClickListener { act.useBestSoFar() } },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(10) })
        addView(TextView(a).apply { text = "Stop fit ends the fit and keeps your measurement. \"Use the fit so far\" stops searching and picks from the fits already done."; textSize = 12f; setTextColor(pal.text2); setPadding(0, a.dp(8), 0, 0) })
    }

    private fun CurvesScreen.chart(o: FitOutcome, side: Side?, curveId: String, yRange: ChartRange.Range? = null) {
        val g = ui.graph()
        g.tag = "chart"
        g.yRange = yRange
        val fitSpan = if (o.fitLowHz.isFinite() && o.fitHighHz.isFinite()) o.fitLowHz to o.fitHighHz else null
        val who = side?.let { "${it.word}: " } ?: ""
        g.series = listOf(
            CurveView.Series("${who}measured", o.freqHz, o.smoothedDb, pal.measured, 2f, dashed = true),
            CurveView.Series("${who}predicted with this fit", o.freqHz, o.predictedDb, curveColor(curveId), 3f),
            CurveView.Series("${who}target", o.freqHz, o.targetDb, pal.target, 2f, dashed = true),
        )
        g.fitRange = fitSpan
        g.goal = CurveView.Goal(o.freqHz, o.targetDb, o.flatnessDb, "Goal band (± ${Fmt.dbU(o.flatnessDb)})")
        g.excluded = o.excludedSpans().filter { (x, y) -> y >= o.fitLowHz && x <= o.fitHighHz }
        val hp = state.highPassNote?.let { FitText.nbUnits(it).replace("/", "\u2060/\u2060") }
        ui.caption("Measured (dashed) · predicted with this fit${if (hp != null) " and the $hp" else ""} (solid) · target (dashed) · goal band (± ${Fmt.dbU(o.flatnessDb)}).")
    }

    private fun CurvesScreen.filterTable(o: FitOutcome) {
        val bands = o.bands.sortedBy { it.frequency }
        val card = ui.rowCard()
        val t = TableView(a, pal)
        t.tag = "filters"
        // the Type column is always there, also when every filter is a peak
        val head = listOf("Type", "Hz", "Gain${Fmt.NB}dB", "Q")
        t.set(head, bands.map { b -> listOf(FitText.typeName(b.type), Fmt.hzCell(b.frequency), Fmt.dbSigned(b.gain), Fmt.q(b.q)) },
            numeric = setOf(1, 2, 3), empty = "No filters: the measurement is already within the goal.")
        card.custom(t)
    }
}
