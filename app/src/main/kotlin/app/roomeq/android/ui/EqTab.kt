package app.roomeq.android.ui

import android.view.ViewGroup
import android.widget.LinearLayout
import app.roomeq.android.AppState
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.AppEq
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionTree
import app.roomeq.android.engine.StaleGuard
import app.roomeq.android.engine.StoredFit
import app.roomeq.android.engine.appliedEventOf
import app.roomeq.android.engine.appliedNodeId
import app.roomeq.android.engine.appliedStack
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curve
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.displayName
import app.roomeq.android.engine.fitsOf
import app.roomeq.android.engine.nodeOfFit
import app.roomeq.android.engine.nodesWithChangedSpots
import app.roomeq.android.engine.pass
import app.roomeq.android.engine.passesOf
import app.roomeq.android.engine.rootIsLegacyRefine
import app.roomeq.android.engine.spotCount
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.ui.kit.Badge
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.SectionLabel
import app.roomeq.android.ui.kit.StateCard
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.TreeNode
import kotlinx.serialization.json.JsonObject

/*
 * The EQ tab of a session (redesign 2026-12, mockup screen 9): what is on the speaker now with Undo, then the tree of curves (the measurement at
 * the root, a branch per curve, its earlier fits and refine passes nested under it), then "Add a curve" and "Compare curves". [EqTab] builds the
 * [CurvesState] from the session and hands the taps to SessionActivity; [drawTree] is the tree's view. A curve opens as its own pushed screen
 * ([CurveScreen]); Back returns here.
 */
class EqTab(private val s: SessionActivity) {
    private var computingOutcomes = false
    private val failedOutcomes = HashSet<String>()

    /**
     * The way in from elsewhere (the Results tab's "Fit a curve"): the EQ tab on its tree with the Add a curve sheet open. Nothing is
     * added or fitted until the sheet's buttons are tapped.
     */
    fun startAddCurve() { s.fitACurve() }

    /** Builds the EQ state into the curves view: the tree, or the open curve's screen. */
    fun bind() { with(s) {
        val ses = session
        if (ses == null) {
            ui.reset(); shellView.footer()
            ui.caption("Curves come after the sweeps: measure the spots first (Measure), then add a curve here. Each curve is fitted to the same sweeps.")
            return
        }
        ensureOutcomes()
        val run = fitRun
        val undoSnap = AppState.snapshots.last(playerId)
        curves.bind(CurvesState(
            session = ses, speaker = speaker,
            outcome = { id -> ses.chosenFit(id)?.let { outcomes[it.id] } },
            shownOption = { id -> shownOpt[id] },
            fitProgressText = run?.text(), fittingNodeId = fittingNode, busy = ui.busy || previewBusy,
            canUndo = undoSnap != null, undoBeforeMs = undoSnap?.takenAtMillis,
            undoIsApplyOf = { id -> UndoOffer.isApplyOf(undoSnap?.label, ses.curveOf(id)?.let { c -> ses.displayName(c) }) }, reenableOffered = remainingOff().isNotEmpty(),
            otherEqLine = otherEqLine(),
            applyFacts = { id -> applyFacts(id) }, refineBlock = refineBlock, live = !fromSaved,
            outcomeRight = { id -> ses.chosenFit(id)?.takeIf { it.right != null }?.let { outcomes[it.id + SessionActivity.RIGHT] } },
            fitFraction = run?.fraction() ?: Double.NaN,
            applied = { id, key -> appliedView(id, key) },
            fitRangeHz = SessionMath.rangeHz(cal),
            measuredWith = measuredFacts(ses).filter { it.first != "Sample rate" },
            sideLevel = ses.sideLevelDifference(),
            // read on demand: bind runs every 500 ms while a fit is running
            undoRestores = { undoSnap?.let { snap -> undoRestores(ses, snap.config) } },
            staleWarning = { staleWarning(ses) },
            fitDefaults = { DefaultsStore.of(this).fit() },
        ), actions())
        if (curves.openNodeId != null && liveDsp == null && liveDspTried == null) readLiveDsp()
    } }

    /**
     * What Undo puts back, in words, from the session's own records and the setup the undo entry holds: the earlier apply of this session
     * when there is one ("the 8-filter Harman fit applied at 6:58 PM"), else what the entry says of this app's fit. Reads only (no resolve).
     */
    private fun undoRestores(ses: SavedSession, before: JsonObject): String { with(s) {
        val had: AppEq? = runCatching { AppState.editor.locate(playerId, before, resolve = false)?.let { AppState.editor.filters(before)[it] as? JsonObject }?.let { AppEq.fromFilter(it) } }.getOrNull()
        val stack = ses.appliedStack()
        val prev = stack.getOrNull(stack.size - 2)?.takeIf { it != SessionTree.DELETED_NODE }
        if (prev != null) {
            val ev = ses.events.lastOrNull { it.type == SavedSession.EVENT_APPLY && ses.nodeOfFit(it.fitId)?.id == prev && it !== ses.appliedEventOf(stack.last()) }
            val n = had?.bandCount ?: ev?.let { e -> ses.chosenFit(prev)?.optionBands(e.option ?: "")?.size }
            return "the ${n?.let { "$it-filter " } ?: ""}${nodeLabel(ses, prev)} fit" + (ev?.let { " applied at ${FitText.timeShort(it.atMs)}" } ?: "")
        }
        return when {
            had == null -> "the speaker without a fit from this app"
            else -> "the ${had.bandCount}-filter fit this app had on the speaker before"
        }
    } }

    /** A node's shown name from the session alone (the curves view may not be bound yet on the first bind). */
    private fun nodeLabel(ses: SavedSession, id: String): String {
        ses.curve(id)?.let { return FitText.nbUnits(ses.displayName(it)) }
        val p = ses.pass(id) ?: return id
        val c = ses.curve(p.curveId)?.let { FitText.nbUnits(ses.displayName(it)) } ?: p.curveId
        return "$c · refine pass ${ses.passesOf(p.curveId).indexOf(p) + 1}"
    }

    /** The stale-chain guard of a saved session, said before the chart: the speaker's other EQ changed since this measurement. Null when not known or the same. */
    private fun staleWarning(ses: SavedSession): String? { with(s) {
        if (!fromSaved || ses.positions.isEmpty()) return null
        val live = liveDsp ?: return null
        val r = runCatching { StaleGuard.check(AppState.editor, ses.playerId, ses.dspDuring, ses.ourIndexDuring, live) }.getOrNull() ?: return null
        return if (r.stale) "$speaker's other EQ changed since this measurement, so the result may be wrong. Measure again, or apply anyway." else null
    } }

    /** Rebuilds (in the background, no fitting) the curves of every stored fit that has no outcome yet, then redraws. */
    private fun ensureOutcomes() { with(s) {
        val ses = session ?: return
        if (computingOutcomes || ses.fits.all { (it.id in outcomes && (it.right == null || it.id + SessionActivity.RIGHT in outcomes)) || it.id in failedOutcomes }) return
        computingOutcomes = true
        ui.run("Showing the fits", {
            ses.fits.toList().forEach { f -> showStored(ses, f) }
            true
        }, always = { computingOutcomes = false }) { if (screenKey == "eq") bind() }
    } }

    /** Draws the curves of [f] (both sides of an Individual fit) from what is stored, without fitting; one that fails is logged. */
    private fun showStored(ses: SavedSession, f: StoredFit) { with(s) {
        fun one(key: String, side: StoredFit) {
            if (key !in outcomes) runCatching { Retune.show(ses, side) }.onSuccess { outcomes[key] = it }.onFailure { failedOutcomes += f.id; log.error("Showing $key", it) }
        }
        one(f.id, f)
        f.right?.let { one(f.id + SessionActivity.RIGHT, it) }
    } }

    /**
     * After a spot was deleted: the curves of the fits [ids] still draw its sweeps, so they are drawn again without them. At once, not as a
     * job: a job would keep the screen busy when "Fit again" is tapped, and an export or the Target line would find no curve meanwhile.
     */
    fun redraw(ses: SavedSession, ids: List<String>) {
        ids.forEach { s.outcomes.remove(it); s.outcomes.remove(it + SessionActivity.RIGHT); failedOutcomes.remove(it) }
        ses.fits.forEach { showStored(ses, it) }
    }

    private fun actions() = CurvesActions(
        addCurve = { name, text -> s.addCurve(name, text) },
        pickCurveFile = { s.pickFile(SessionActivity.REQ_CURVE) },
        fitAgain = { id, st -> s.fitNode(id, st) },
        chooseOption = { id, key -> s.chooseOption(id, key) },
        apply = { id, key -> s.applyNode(id, key) },
        refine = { id, choice -> s.startRefine(id, choice) },
        settingsChanged = { id, st -> s.saveCurveSettings(id, st) },
        renameCurve = { id, name -> s.renameCurve(id, name) },
        deleteCurve = { id -> s.deleteCurve(id) },
        deletePass = { id -> s.deletePass(id) },
        cancelFit = { s.fitRun?.cancel() },
        useBestSoFar = { s.fitRun?.useBestSoFar() },
        undo = { s.undo() },
        reenableOtherEq = { s.reenableOtherEq() },
        savePreset = { id -> s.savePreset(id) },
        restoreCondition = { kind -> s.restoreCondition(kind) },
        onNodeChanged = { id -> s.render(); if (id != null) s.readLiveDsp() },
    )
}

/**
 * The tree of the EQ tab: on the speaker now (with Undo), the measurement at the root, each curve with its earlier fits and refine passes,
 * then tonal "Add a curve" and outlined "Compare curves" (no filled button: nothing here is the one next step). Taps go through [CurvesScreen.act].
 */
internal fun CurvesScreen.drawTree() {
    shell.footer()
    val s = session
    val k = Tokens.of(a)
    onSpeakerCard()
    ui.add(SectionLabel(a, "Curves from this measurement"), top = 0)
    // the measurement at the root: spots, sweeps and what was on during them
    val sweeps = s.positions.filter { !it.leftOut }.sumOf { it.sweeps.size }
    val during = when {
        s.rootIsLegacyRefine -> "measured with an earlier fit on"
        s.settings.otherEq == OtherEqMode.KEEP -> "other EQ kept on"
        else -> "no EQ"
    }
    val (used, total) = s.spotCount()
    val spotsUsed = if (used < total) "$used of $total spots used" else Fmt.count(total, "spot")
    val changed = s.nodesWithChangedSpots()
    ui.add(TreeNode(a, 0, "Measurement", listOf(spotsUsed, Fmt.count(sweeps, "sweep"), during).joinToString(" · "), icon = Icon.BARS).apply { tag = "root" }, top = 0)
    val on = s.appliedNodeId
    s.curves.forEach { c ->
        val applied = on == c.id
        fun marked(id: String) = treeLine(id) + if (id in changed) " \u00B7 spots changed" else ""
        val line = marked(c.id)
        ui.add(TreeNode(a, 1, curveName(c), line, badge = if (applied) Badge(a, "Applied", Badge.Kind.ACCENT) else null, highlighted = applied, chevron = true) { openNode(c.id) }
            .apply { tag = "node-${c.id}" }, top = 0)
        // earlier fits of the curve (the one shown is its node), newest first; information only
        val shown = s.chosenFit(c.id)
        s.fitsOf(c.id).filter { it !== shown }.reversed().forEach { f ->
            val n = f.optionBands(f.option).size
            ui.add(TreeNode(a, 2, "Earlier fit · ${Fmt.count(n, "filter")}", "RMS ${db2(f.optionFit(f.option).residualRmsDb)} · peak ${Fmt.withUnit(Fmt.plainDb(f.optionFit(f.option).residualMaxDb), "dB")}")
                .apply { tag = "earlier-${f.id}" }, top = 0)
        }
        s.passesOf(c.id).forEach { p ->
            val pApplied = on == p.id
            ui.add(TreeNode(a, 2, "Refine pass ${passNo(p)}", "with this fit on · ${marked(p.id)}", badge = if (pApplied) Badge(a, "Applied", Badge.Kind.ACCENT) else null,
                highlighted = pApplied, chevron = true) { openNode(p.id) }.apply { tag = "node-${p.id}" }, top = 0)
        }
    }
    if (s.rootIsLegacyRefine) ui.add(Kit2.caption(a, SessionTree.LEGACY_BRANCH_MESSAGE).apply { tag = "legacy-note" }, top = 12)
    // the two actions under the tree
    val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; tag = "tree-actions" }
    if (!s.rootIsLegacyRefine) row.addView(KitButton(a, "Add a curve", KitButton.Kind.TONAL, small = true, icon = Icon.PLUS).apply {
        tag = "add-curve"; isEnabled = !state.busy; setOnClickListener { showAddCurve() }
    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = a.dp(8) })
    row.addView(KitButton(a, "Compare curves", KitButton.Kind.OUTLINE, small = true).apply {
        tag = "compare"; isEnabled = s.curves.any { shownStored(it.id) != null }; setOnClickListener { showCompare() }
    })
    ui.add(row, top = 10)
    if (!s.rootIsLegacyRefine) ui.add(Kit2.caption(a, "One curve is applied at a time. A new curve always starts from the measurement.").apply { tag = "tree-note"; setTextColor(k.muted) }, top = 12)
}

/** Small kit-styled texts of the EQ screens. */
internal object Kit2 {
    fun caption(a: android.content.Context, t: CharSequence) = app.roomeq.android.ui.kit.Kit.text(a, t, Tokens.Type.VALUE, Tokens.of(a).muted)
    fun body(a: android.content.Context, t: CharSequence, color: Int = Tokens.of(a).ink) = app.roomeq.android.ui.kit.Kit.text(a, t, Tokens.Type.BODY, color)
}

/**
 * "On the speaker now": the node of this session that is on the speaker (by the session's records); none, no card. Undo sits in it only when
 * the speaker's last undo entry is that node's own apply ([CurvesState.undoIsApplyOf], as the curve's Applied bar): an entry of another
 * session or of a raw measurement's switch-off is undone from the speaker page, never recorded in this session. Undo opens a sheet that
 * says what it restores.
 */
private fun CurvesScreen.onSpeakerCard() {
    val on = session.appliedNodeId ?: return
    val at = appliedAtMs(on)
    val f = session.chosenFit(on)
    val opt = session.appliedEventOf(on)?.option
    val choice = if (f != null && opt != null && session.curve(on) != null) storedChoiceName(f, opt).replaceFirstChar { it.lowercase() } else null
    val n = f?.let { ff -> val k = opt ?: ff.option; ff.optionBands(k).size + (ff.right?.optionBands(k)?.size ?: 0) }
    val line = listOfNotNull(nodeName(on), choice, n?.let { Fmt.count(it, "filter") }).joinToString(" · ")
    val undo = if (state.canUndo && state.undoIsApplyOf(on)) "Undo" else null
    val card = StateCard(a, line, at?.let { "Applied ${FitText.timeShort(it)}" }, undo, compact = true) { showUndo() }
    card.tag = "eq-on-speaker"
    card.undo?.let { it.tag = "eq-undo"; it.isEnabled = !state.busy }
    ui.add(card, top = 4)
}

/** The plain name of a stored choice ("Most accurate", "Fewest filters, peaks within 1.0 dB"), from the settings the fit used. */
internal fun CurvesScreen.storedChoiceName(f: StoredFit, key: String): String {
    val st = f.params.settings
    val n = f.optionBands(key).size
    return when (val k = SessionMath.normaliseOption(key)) {
        SessionMath.OPTION_ACCURATE -> "Most accurate"
        SessionMath.OPTION_TIGHT -> "Fewest filters, peaks within ${Fmt.withUnit(Fmt.plainDb(st.peakAllowDb), "dB")}"
        SessionMath.OPTION_GOAL -> "Fewest filters, peaks within ${Fmt.withUnit(Fmt.plainDb(st.peakAllowGoal), "dB")}"
        SessionMath.OPTION_REFINE, "" -> "Refine fit"
        else -> if (SessionMath.pickedN(k) != null) "Exactly ${Fmt.count(n, "filter")}" else FitText.nbUnits(SessionMath.optionName(k, n, st.peakAllowDb, st.peakAllowGoal))
    }
}

/** The grey line of a node in the tree: "Most accurate · 15 filters · RMS 1.06 dB", "Not fitted yet" or "Fitting…". */
private fun CurvesScreen.treeLine(id: String): String {
    val f = session.chosenFit(id) ?: return if (state.fittingNodeId == id) "Fitting…" else "Not fitted yet"
    val key = shownKey(id) ?: f.option
    val counts = countText(id) ?: ""
    val rms = f.optionFit(key).residualRmsDb
    val name = if (f.option.isEmpty()) null else storedChoiceName(f, key)
    return listOfNotNull(name, counts, if (f.right == null) "RMS ${db2(rms)}" else null).joinToString(" · ")
}
