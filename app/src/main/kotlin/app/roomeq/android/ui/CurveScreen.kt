package app.roomeq.android.ui

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.fit.Band
import app.roomeq.android.engine.FitChoices
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.RefinePass
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionTree
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.StoredFit
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.fitSpotsChange
import app.roomeq.android.engine.node
import app.roomeq.android.engine.pass
import app.roomeq.android.engine.rootIsLegacyRefine
import app.roomeq.android.engine.usedIndices
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.Badge
import app.roomeq.android.ui.kit.ChartKit
import app.roomeq.android.ui.kit.ChipRow
import app.roomeq.android.ui.kit.FilterChip
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.ListGroup
import app.roomeq.android.ui.kit.MiniBars
import app.roomeq.android.ui.kit.OptionCard
import app.roomeq.android.ui.kit.RowList
import app.roomeq.android.ui.kit.SectionLabel
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.Trailing
import app.roomeq.android.ui.kit.ValueRow

/**
 * The Curve screen (redesign 2026-12, mockup screens 10 and 13): one curve or refine pass of the EQ tab, pushed over the tab (the header with
 * the curve's name, ‹ back to the tree and the one ⋯ is the session shell's). In the approved fit-screen order: the fit settings line (opens
 * the sheet), the target line and "From N spots", the warnings that affect trust, the chart with its legend, "Choose a fit", the error by
 * filter count, the filters low to high, the total boost, and the bottom bar: "Apply N filters to <speaker>", "Applied · <time>" with Undo
 * beside it, or "Fit again" after a settings change. Not fitted yet: the same lines and "Fit this curve". Fitting: the progress card and
 * Stop fit. Plain views: the data and the taps are [CurvesScreen]'s.
 */
class CurveScreen(private val c: CurvesScreen) {
    /** Draws node [id] (it exists in the session) into the curves view and the footer. */
    fun render(id: String): Unit = with(c) { detail(id) }

    private fun CurvesScreen.detail(id: String) {
        val node = session.node(id)!!
        val curve = session.curveOf(id)!!
        val stored = session.chosenFit(id)
        val fitting = state.fitProgressText != null && state.fittingNodeId == id
        val isPass = node is RefinePass
        val pair = stored?.right != null

        // 1. the fit settings, one line (opens the sheet)
        fitSettingsRow(id, isPass, enabled = !fitting)
        // 2. the target and the spots the fit rests on
        targetLine(id, stored)
        val spots = fromSpots(id, stored, pair, isPass)
        state.otherEqLine?.let { line -> ui.add(Kit2.caption(a, line).apply { tag = "other-eq" }, top = 2) }
        // 3. what affects trust, before the graph
        if (spots != null && spots < FEW_SPOTS) ui.add(AttentionCard(a, "From ${spotsText(spots)}", FEW_SPOTS_WARNING).apply { tag = "few-spots-warning" }, top = 10)
        state.staleWarning()?.let { ui.add(AttentionCard(a, "The speaker changed", it).apply { tag = "stale-warning" }, top = 10) }
        spotsNotes(id, stored, fitting)
        if (curve.legacy || session.rootIsLegacyRefine) ui.add(Kit2.caption(a, SessionTree.LEGACY_REFINE_MESSAGE).apply { tag = "legacy-note" }, top = 8)

        if (fitting) { fittingView(id); return }
        if (stored == null) { unfitted(id, isPass); return }

        if (pair) sideChips(id)
        val oc = outcomeOf(id, if (pair) side else Side.L)
        if (oc == null) { ui.add(Kit2.caption(a, "Loading the fit…").apply { tag = "loading" }, top = 12); applyFooter(id); return }
        val (r, o) = oc
        // 4. the chart (it draws its own legend)
        chart(o, if (pair) side else null, if (pair) sharedRange(id) else null)
        // 5. the choices, with their rule in one sentence
        choices(id, r, o, pair)
        // 6. error by filter count (tap a bar to pick that count)
        bars(id, r, o)
        // 7. the filters, low to high, and the total boost
        filterTable(id, o.bands, if (pair) side else null)
        totalBoost(o, if (pair) side else null)
        stored.stoppedEarly?.let { ui.add(Kit2.caption(a, it).apply { tag = "stopped-early" }, top = 8) }
        applyFooter(id)
    }

    // ------------------------------------------------------------------------------------------------------------ the lines above the chart

    /** The fit was made from other spots than the ones in use now: say so and offer to fit again. And say when no main spot counts. */
    private fun CurvesScreen.spotsNotes(id: String, stored: StoredFit?, fitting: Boolean) {
        val change = stored?.let { session.fitSpotsChange(it) }
        if (change != null) {
            val text = "This curve was fitted from another set of spots than the ones in use now. The EQ on the speaker stays as it is until you apply a new fit." +
                (if (change.deleted) " A spot it was made from is deleted, so the measured line is drawn without it." else "") +
                (if (change.noneUsed) " No spot of this refine pass is in use, so it cannot be fitted again." else "")
            ui.add(AttentionCard(a, "Spots changed", text).apply { tag = "spots-changed" }, top = 10)
            if (!change.noneUsed && !fitting) {
                val go = ui.add(KitButton(a, "Fit again", KitButton.Kind.TONAL, small = true).apply {
                    tag = "spots-fit-again"; isEnabled = !state.busy; setOnClickListener { act.fitAgain(id, settingsOf(id)) }
                }, top = 8)
                (go.layoutParams as LinearLayout.LayoutParams).width = ViewGroup.LayoutParams.WRAP_CONTENT
            }
        }
        if (settingsOf(id).combineMode != CombineMode.SEAT) return
        // what the shown fit was made from while nothing changed, else what a new fit would use
        val passId = session.pass(id)?.id
        val from = session.pass(id)?.positions ?: session.positions
        val indices = if (stored != null && change == null) stored.params.includedPositions else session.usedIndices(passId)
        val spots = indices.mapNotNull { from.getOrNull(it) }
        if (spots.map { it.spotId }.distinct().size < 2 || spots.any { it.isMlp }) return
        // under a curve fitted from other spots, this is about the next fit, not the one shown
        val text = if (change != null) "No main spot is in use, so a new fit gives all spots the same weight." else "No main spot is in use, so all spots count equally."
        ui.add(Kit2.caption(a, text).apply { tag = "no-main-spot" }, top = 8)
    }

    private fun CurvesScreen.fitSettingsRow(id: String, isPass: Boolean, enabled: Boolean) {
        val have = session.pass(id)?.appliedBands?.size ?: 0
        val g = ListGroup(a)
        g.add(ValueRow(a, "Fit settings", FitSettingsForm.summary(settingsOf(id), stereo, isPass, have), icon = Icon.TUNE,
            trailing = if (enabled) Trailing.Chevron else Trailing.None, onClick = if (enabled) ({ fitSettingsSheet(id); Unit }) else null).apply { tag = "fit-settings" })
        ui.add(g, top = 4)
    }

    /** "Target: Harman, aligned at 300 Hz–3 kHz, −3.0 dB offset · fitted 7:00 PM". */
    private fun CurvesScreen.targetLine(id: String, stored: StoredFit?) {
        val st = stored?.params?.settings ?: settingsOf(id)
        val text = "Target: ${FitText.nbUnits(st.target.name)}, aligned at ${Fmt.hzUWhole(st.alignLowHz)}–${Fmt.hzU(st.alignHighHz)}, ${Fmt.dbSignedU(st.levelOffsetDb)} offset · " +
            (stored?.let { "fitted ${FitText.timeShort(it.atMs)}" } ?: "not fitted yet")
        ui.add(Kit2.caption(a, text).apply { tag = "target-line" }, top = 10)
    }

    /** "From 3 spots · fit range 40 Hz–16.7 kHz" (the side shown for an Individual fit); returns that spot count. Not fitted: the spots it will use. */
    private fun CurvesScreen.fromSpots(id: String, stored: StoredFit?, pair: Boolean, isPass: Boolean): Int? {
        val n = if (stored != null) { spotCounts(id).getOrNull(if (pair && side == Side.R) 1 else 0) ?: return null }
            else {
                val from = session.pass(id)?.positions ?: session.positions
                session.usedIndices(session.pass(id)?.id).map { from[it].spotId }.distinct().size
            }
        val range = if (stored != null) fitRangeOf(outcomeOf(id, if (pair) side else Side.L)?.second) else rangeText()
        ui.add(Kit2.caption(a, "From ${spotsText(n)}" + (range?.let { " · fit range $it" } ?: "")).apply { tag = "from-spots" }, top = 2)
        return n
    }

    // ------------------------------------------------------------------------------------------------------------ not fitted, fitting

    /** Not fitted yet: what to do, and "Fit this curve" in the bottom bar (the fit starts only there). */
    private fun CurvesScreen.unfitted(id: String, isPass: Boolean) {
        val card = KitCard(a).lines("Not fitted yet", "Check the fit settings, then tap ${if (isPass) "Fit this refine pass" else "Fit this curve"}.",
            "Nothing is fitted until you tap the button. The time left shows while it runs${if (stereo) " (left, then right)" else ""}.")
        (card.getChildAt(0) as? TextView)?.tag = "node-pill"
        card.tag = "not-fitted"
        ui.add(card, top = 12)
        val go = KitButton(a, if (isPass) "Fit this refine pass" else "Fit this curve", KitButton.Kind.FILLED).apply {
            tag = "fit-now"; isEnabled = !state.busy; setOnClickListener { act.fitAgain(id, settingsOf(id)) }
        }
        shell.footer(go)
    }

    private fun CurvesScreen.fittingView(id: String) {
        ui.add(FitProgressView(a, "Fitting ${nodeName(id)}", state.fitProgressText ?: "Fitting…", state.fitFraction) { act.useBestSoFar() }, top = 12)
        shell.footer(KitButton(a, "Stop fit", KitButton.Kind.OUTLINE).apply { tag = "cancel-fit"; setOnClickListener { act.cancelFit() } })
    }

    // ------------------------------------------------------------------------------------------------------------ the chart

    /**
     * Left and Right of an Individual fit: one chip each, with its filter count; both charts share one level range. No colour swatch: the chart
     * shows one side at a time in the usual measured / target / predicted colours, and its legend names the side.
     */
    private fun CurvesScreen.sideChips(id: String) {
        val f = session.chosenFit(id) ?: return
        val key = shownKey(id) ?: f.option
        val counts = listOf(f.optionBands(key).size, f.right?.optionBands(key)?.size ?: 0)
        val row = ChipRow(a).apply { tag = "side-chips" }
        Side.entries.forEachIndexed { i, sd ->
            row.add(FilterChip(a, "${sd.word} · ${Fmt.count(counts[i], "filter")}", side == sd) { side = sd; render() }.apply { tag = "chip-$i" })
        }
        ui.add(row, top = 8)
    }

    private fun CurvesScreen.chart(o: FitOutcome, side: Side?, yRange: ChartRange.Range?) {
        val k = Tokens.of(a)
        val g = ui.graph()
        g.tag = "chart"
        ChartKit.style(g, "Level (dB)")
        g.yRange = yRange
        val fitSpan = if (o.fitLowHz.isFinite() && o.fitHighHz.isFinite()) o.fitLowHz to o.fitHighHz else null
        val who = side?.let { "${it.word}: " } ?: ""
        val goalLabel = goalLegend(o.flatnessDb)
        g.series = listOf(
            ChartKit.measured(k, "${who}Measured", o.freqHz, o.smoothedDb),
            ChartKit.target(k, "${who}Target", o.freqHz, o.targetDb),
            ChartKit.predicted(k, "${who}Predicted with EQ", o.freqHz, o.predictedDb),
        )
        g.fitRange = fitSpan
        g.goal = fitSpan?.let { (lo, hi) -> ChartKit.goal(o.freqHz, o.targetDb, o.flatnessDb, lo, hi, goalLabel) } ?: CurveView.Goal(o.freqHz, o.targetDb, o.flatnessDb, goalLabel)
        g.excluded = o.excludedSpans().filter { (x, y) -> y >= o.fitLowHz && x <= o.fitHighHz }
        // the chart draws its own legend (one line per series, the goal band and the hatched part outside the fit range)
    }

    // ------------------------------------------------------------------------------------------------------------ the choices

    /**
     * "Choose a fit": one card per distinct result, named in plain words with its count ("Most accurate · 15 filters"), its RMS error and
     * largest peak under it. Identical choices are one card that says "same result". A count picked from the bars is a third card. The
     * card on the speaker has the Applied badge. Then the rule in one sentence with its numbers.
     */
    private fun CurvesScreen.choices(id: String, r: FitOutcome, o: FitOutcome, pair: Boolean) {
        ui.add(SectionLabel(a, if (pair) "Choose a fit · both sides" else "Choose a fit"), top = 0)
        val shown = SessionMath.normaliseOption(o.option)
        if (r.option.isEmpty()) {
            ui.add(OptionCard(a, "${choiceName("", r, o.bands.size)} · ${Fmt.count(o.bands.size, "filter")}", errorLine(o), true, appliedBadge(id, "")).apply { tag = "choice-refine" }, top = 0)
            return
        }
        val cols = FitChoices.columns(r)
        var any = false
        cols.forEachIndexed { i, col ->
            val n = col.outcome.bands.size
            val keys = col.keys.map { SessionMath.normaliseOption(it) }
            val on = shown in keys
            any = any || on
            val title = "${choicesTitle(col.keys, r, n)} · ${Fmt.count(n, "filter")}" + if (col.sameResult) " (same result)" else ""
            ui.add(OptionCard(a, title, errorLine(col.outcome), on, appliedBadge(id, col.keys.first())) { if (!on) act.chooseOption(id, col.keys.first()) }
                .apply { tag = "seg-$i" }, top = if (i == 0) 0 else 8)
        }
        if (!any && SessionMath.pickedN(o.option) != null) {
            ui.add(OptionCard(a, "${choiceName(o.option, r, o.bands.size)} · picked from the chart", errorLine(o), true, appliedBadge(id, o.option)).apply { tag = "seg-${cols.size}" }, top = 8)
        }
        choiceRule(r)?.let { ui.add(Kit2.caption(a, it).apply { tag = "choice-rule" }, top = 8) }
    }

    /** "Applied" on the choice that is on the speaker now. */
    private fun CurvesScreen.appliedBadge(id: String, key: String): Badge? =
        if (state.applied(id, key)?.applied == true) Badge(a, "Applied", Badge.Kind.ACCENT).apply { tag = "badge-applied" } else null

    /** "RMS error by filter count": a bar per count (the shown one teal), tap one to use exactly that many; "Table" lists them all. */
    private fun CurvesScreen.bars(id: String, r: FitOutcome, o: FitOutcome) {
        val rows = r.searchTable.filter { it.n >= 1 }
        if (rows.isEmpty()) return
        val k = Tokens.of(a)
        val card = KitCard(a).apply { tag = "error-bars" }
        val head = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Kit.text(a, "RMS error by filter count", Tokens.Type.VALUE, k.muted), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(KitButton(a, "Table ›", KitButton.Kind.TEXT, small = true).apply { tag = "counts-table-open"; setOnClickListener { present(countsSheet(id)) } })
        card.addView(head)
        val toggle = FitChoices.toggle(r)
        val accN = toggle.firstOrNull { SessionMath.normaliseOption(it.option) == SessionMath.OPTION_ACCURATE }?.bands?.size
        val tightN = toggle.firstOrNull { SessionMath.normaliseOption(it.option) == SessionMath.OPTION_TIGHT }?.bands?.size
        val shownN = o.bands.size
        val alt = (if (shownN == accN) tightN else accN)?.takeIf { it != shownN }
        val shortName = when (SessionMath.normaliseOption(o.option)) {
            SessionMath.OPTION_ACCURATE -> "Most accurate"
            SessionMath.OPTION_TIGHT, SessionMath.OPTION_GOAL -> "Fewest filters"
            else -> "Picked"
        }
        val altName = if (alt == accN) "Most accurate" else "Fewest filters"
        card.addView(MiniBars(a, rows.map { it.n }, rows.map { it.rmsDb }, shownN, alt, selectedName = shortName, alternativeName = altName) { n ->
            val pick = toggle.firstOrNull { it.bands.size == n } ?: r.picks[n]
            if (pick != null) act.chooseOption(id, pick.option)
        }.apply { tag = "bars" }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(8) })
        ui.add(card, top = 10)
    }

    // ------------------------------------------------------------------------------------------------------------ filters, boost

    /** The filters low to high: # / Type / Freq Hz / Gain dB / Q, the first six, then "Show all N filters". */
    private fun CurvesScreen.filterTable(id: String, bandsIn: List<Band>, side: Side?) {
        val k = Tokens.of(a)
        val bands = bandsIn.sortedBy { it.frequency }
        ui.add(SectionLabel(a, "Filters · low to high" + (side?.let { " · ${it.word.lowercase()}" } ?: "")), top = 0)
        val card = KitCard(a, padded = false).apply { tag = "filters"; setPadding(a.dp(8), a.dp(4), a.dp(8), a.dp(4)) }
        val list = RowList(a)
        card.addView(list)
        if (bands.isEmpty()) {
            list.put(Kit.text(a, "No filters: the measurement is already within the goal.", Tokens.Type.BODY, k.muted).apply { setPadding(a.dp(8), a.dp(12), a.dp(8), a.dp(12)) })
            ui.add(card, top = 0); return
        }
        list.row(tableRow(listOf("#", "Type", "Freq${Fmt.NB}Hz", "Gain${Fmt.NB}dB", "Q"), header = true))
        val all = id in allFilters || bands.size <= SHOWN_FILTERS
        bands.take(if (all) bands.size else SHOWN_FILTERS).forEachIndexed { i, b ->
            list.row(tableRow(listOf((i + 1).toString(), FitText.typeName(b.type), Fmt.hzCell(b.frequency), Fmt.dbSigned(b.gain), Fmt.q(b.q)), gainColor = if (b.gain > 0.05) k.accent else null))
        }
        if (!all) list.row(Kit.text(a, "Show all ${Fmt.count(bands.size, "filter")}", Tokens.Type.BODY, k.accent, medium = true).apply {
            tag = "filters-all"; minHeight = a.dp(Tokens.Size.TOUCH); gravity = Gravity.CENTER_VERTICAL; setPadding(a.dp(8), 0, a.dp(8), 0)
            isClickable = true; isFocusable = true; background = Kit.ripple(null)
            setOnClickListener { allFilters += id; render() }
        })
        ui.add(card, top = 0)
    }

    /** One row of the filter table: # and Type left, the numbers right-aligned in tabular figures. */
    private fun CurvesScreen.tableRow(cells: List<String>, header: Boolean = false, gainColor: Int? = null): View {
        val k = Tokens.of(a)
        val weights = floatArrayOf(0.5f, 1.3f, 1.2f, 1.1f, 0.9f)
        return LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(if (header) 36 else 40)
            setPadding(a.dp(8), 0, a.dp(8), 0)
            cells.forEachIndexed { i, t ->
                val color = when { header -> k.muted; i == 3 && gainColor != null -> gainColor; else -> k.ink }
                addView(Kit.text(a, t, if (header) Tokens.Type.CAPTION else Tokens.Type.BODY, color, medium = header).apply {
                    gravity = if (i <= 1) Gravity.START else Gravity.END; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weights[i]))
            }
        }
    }

    /** "Total boost (all filters)  max −0.0 dB ✓ (≤ 0 dB)": the combined EQ must stay at or below 0 dB. */
    private fun CurvesScreen.totalBoost(o: FitOutcome, side: Side?) {
        val k = Tokens.of(a)
        val ok = o.summedEqMaxDb <= 0.0
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; tag = "total-boost"; setPadding(a.dp(2), a.dp(10), a.dp(2), a.dp(10)) }
        row.addView(Kit.text(a, "Total boost (all filters${side?.let { ", ${it.word.lowercase()}" } ?: ""})", Tokens.Type.BODY, k.ink), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Kit.text(a, "max ${Fmt.dbSignedU(o.summedEqMaxDb)} " + if (ok) "✓ (≤${Fmt.NB}0${Fmt.NB}dB)" else "· above 0${Fmt.NB}dB, Apply refuses it", Tokens.Type.BODY, if (ok) k.ink else k.danger, medium = true))
        ui.add(row, top = 4)
    }

    // ------------------------------------------------------------------------------------------------------------ the bottom bar

    /**
     * The bottom bar of a fitted curve. Settings changed since the fit: "Fit again" (nothing fits by itself). On the speaker: a greyed
     * "Applied · 9:14 AM" and, beside it when the last undo entry is this curve's own apply, an outlined Undo that opens a sheet saying what it
     * restores. Otherwise the filled "Apply N filters to <speaker>". Picking another fit re-enables Apply.
     */
    private fun CurvesScreen.applyFooter(id: String) {   // Undo here is only ever the undo of this node's apply (state.undoIsApplyOf)
        if (settingsChangedSinceFit(id)) {
            shell.footer(KitButton(a, "Fit again", KitButton.Kind.FILLED).apply { tag = "fit-now"; isEnabled = !state.busy; setOnClickListener { act.fitAgain(id, settingsOf(id)) } })
            return
        }
        val key = shownKey(id) ?: ""
        val av = state.applied(id, key)
        if (av?.applied == true) {
            val done = KitButton(a, av.state!!.buttonText(), KitButton.Kind.FILLED).apply { tag = "apply"; isEnabled = false }
            if (!state.canUndo || !state.undoIsApplyOf(id)) { shell.footer(done); return }
            val undo = KitButton(a, "Undo", KitButton.Kind.OUTLINE, icon = Icon.UNDO).apply { tag = "undo"; isEnabled = !state.busy; setOnClickListener { showUndo() } }
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL; tag = "footer-row"; gravity = Gravity.CENTER_VERTICAL
                addView(done, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(undo, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = a.dp(10) })
            }
            shell.footer(row)
        } else {
            shell.footer(KitButton(a, "Apply ${applyCount(id, key)} to ${state.speaker}", KitButton.Kind.FILLED).apply {
                tag = "apply"; isEnabled = !state.busy; setOnClickListener { present(applySheet(id)) }
            })
        }
    }

    companion object {
        /** The filter table shows this many rows until "Show all" is tapped. */
        const val SHOWN_FILTERS = 6
    }
}

/** "15 filters" (a pair: "12 + 11 filters") of the choice [key] of [id], as Apply writes it. */
internal fun CurvesScreen.applyCount(id: String, key: String): String {
    val f = session.chosenFit(id) ?: return "the fit"
    val l = f.optionBands(key.ifEmpty { f.option }).size
    val r = f.right?.optionBands(key.ifEmpty { f.option })?.size ?: return Fmt.count(l, "filter")
    return "$l + ${Fmt.count(r, "filter")}"
}

/** The chart legend of the flatness goal band, ± the goal as the fit settings sheet writes it ([FitSettingsForm.dbText]: a typed 1.25 stays "1.25", never "1.3"). */
internal fun goalLegend(flatnessDb: Double): String = "±${Fmt.withUnit(FitSettingsForm.dbText(flatnessDb), "dB")} goal"
