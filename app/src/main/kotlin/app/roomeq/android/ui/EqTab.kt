package app.roomeq.android.ui

import app.roomeq.android.AppState
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionTree
import app.roomeq.android.engine.appliedEventOf
import app.roomeq.android.engine.appliedNodeId
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.displayName
import app.roomeq.android.engine.passesOf
import app.roomeq.android.engine.rootIsLegacyRefine

/*
 * The EQ tab of a session (redesign 2026-12, mockup screen 9): what is on the speaker now with Undo, then the tree of curves (the measurement at
 * the root, a branch per curve, refine passes nested under their curve). [EqTab] builds the [CurvesState] from the session and hands the taps
 * to SessionActivity; [drawTree] is the tree's view. A curve opens as its own pushed screen ([CurveScreen]); Back returns here.
 */
class EqTab(private val s: SessionActivity) {
    private var computingOutcomes = false
    private val failedOutcomes = HashSet<String>()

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
            otherEqLine = otherEqLine(), highPassNote = ses.settings.highPass?.let { "${OtherEqText.hp(it)} high-pass" },
            applyFacts = { id -> applyFacts(id) }, refineBlock = refineBlock, live = !fromSaved,
            outcomeRight = { id -> ses.chosenFit(id)?.takeIf { it.right != null }?.let { outcomes[it.id + SessionActivity.RIGHT] } },
            fitFraction = run?.fraction() ?: Double.NaN,
            applied = { id, key -> appliedView(id, key) },
            fitRangeHz = SessionMath.rangeHz(cal),
            measuredWith = measuredFacts(ses).filter { it.first != "Sample rate" },
            sideLevel = ses.sideLevelDifference(),
        ), actions())
        if (curves.openNodeId != null && liveDsp == null && liveDspTried == null) readLiveDsp()
    } }

    /** Rebuilds (in the background, no fitting) the curves of every stored fit that has no outcome yet, then redraws. */
    private fun ensureOutcomes() { with(s) {
        val ses = session ?: return
        if (computingOutcomes || ses.fits.all { (it.id in outcomes && (it.right == null || it.id + SessionActivity.RIGHT in outcomes)) || it.id in failedOutcomes }) return
        computingOutcomes = true
        ui.run("Showing the fits", {
            ses.fits.toList().forEach { f ->
                if (f.id !in outcomes) runCatching { Retune.show(ses, f) }.onSuccess { outcomes[f.id] = it }.onFailure { failedOutcomes += f.id; log.error("Showing ${f.id}", it) }
                // the right side of an Individual fit
                f.right?.let { r -> if (f.id + SessionActivity.RIGHT !in outcomes) runCatching { Retune.show(ses, r) }.onSuccess { outcomes[f.id + SessionActivity.RIGHT] = it }.onFailure { failedOutcomes += f.id; log.error("Showing ${f.id} (right)", it) } }
            }
            true
        }, always = { computingOutcomes = false }) { if (screenKey == "eq") bind() }
    } }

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
        restoreCondition = { kind -> s.restoreConditionFromSheet(kind) },
        onNodeChanged = { id -> s.render(); if (id != null) s.readLiveDsp() },
    )
}

/**
 * The tree of the EQ tab: on the speaker now (with Undo), the measurement at the root, each curve with its refine passes, "+ Add a curve" and
 * Compare curves. Plain views into [CurvesScreen.ui]; taps go through [CurvesScreen.act].
 */
internal fun CurvesScreen.drawTree() {
    shell.footer()
    val s = session
    onSpeakerCard()
    ui.cap("Measurement")
    // no spot count on any screen (spots are open-ended)
    ui.rowCard().row("Raw sweeps", "${FitText.timeShort(s.createdAtMs)} · shared by every curve below", chevron = false, tag = "root")
    ui.cap("Curves")
    val card = ui.rowCard()
    s.curves.forEach { c ->
        card.row(curveName(c), treeLine(c.id, "Fit: ").let { if (c.legacy && shownStored(c.id) != null) "$it · from the old Refine" else it }, tag = "node-${c.id}") { openNode(c.id) }
        s.passesOf(c.id).forEach { p ->
            val sub = "with this fit on · ${treeLine(p.id, "")}"
            card.row("Refine pass ${passNo(p)}", sub, indent = 1, tag = "node-${p.id}") { openNode(p.id) }
        }
    }
    if (!s.rootIsLegacyRefine) card.row("+ Add a curve", "Fits the same sweeps to another target", titleColor = pal.accent, tag = "add-curve") { showAddCurve() }
    if (s.rootIsLegacyRefine) ui.caption(SessionTree.LEGACY_BRANCH_MESSAGE).tag = "legacy-note"
    else ui.cap("One curve is applied at a time. Two curves with the same name show the setting that differs.")
    if (s.curves.any { shownStored(it.id) != null }) ui.btn("Compare curves") { showCompare() }.tag = "compare"
}

/** "On the speaker now": the node of this session that is on the speaker (by the session's records), with Undo beside it naming what it restores. */
private fun CurvesScreen.onSpeakerCard() {
    val on = session.appliedNodeId
    if (on == null && !state.canUndo) return
    ui.cap("On the speaker now")
    val card = ui.rowCard()
    val at = on?.let { appliedAtMs(it) }
    card.row(on?.let { nodeName(it) } ?: "Nothing from this session", at?.let { "Applied ${FitText.timeShort(it)}" + (countLine(on)?.let { c -> " · $c" } ?: "") }, chevron = false, tag = "eq-on-speaker")
    if (state.canUndo) {
        val row = android.widget.LinearLayout(a).apply { orientation = android.widget.LinearLayout.HORIZONTAL; setPadding(a.dp(14), 0, a.dp(14), a.dp(12)) }
        row.addView(android.widget.Button(a).apply {
            text = state.undoBeforeMs?.let { "Undo: back to before ${FitText.timeShort(it)}" } ?: "Undo the last change"
            tag = "eq-undo"; isEnabled = !state.busy; Buttons.style(this, pal, false); setOnClickListener { act.undo() }
        }, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.custom(row)
    }
}

/** The grey line of a node in the tree. */
private fun CurvesScreen.treeLine(id: String, prefix: String): String {
    val counts = countLine(id)
    if (counts == null) return if (state.fittingNodeId == id) "Fitting…" else "Not fitted yet · set up the fit"
    val at = appliedAtMs(id)
    val av = state.applied(id, shownKey(id) ?: "")
    // on the speaker with another choice than the one picked now (mockup: "On speaker: 7 filters · picked fit has 8")
    val onOpt = session.appliedEventOf(id)?.option
    val picked = shownStored(id)
    val onN = onOpt?.let { o -> session.chosenFit(id)?.optionFit(o)?.bands?.size }
    return when {
        at != null && onN != null && picked != null && SessionMath.normaliseOption(onOpt) != SessionMath.normaliseOption(picked.option) && session.chosenFit(id)?.right == null ->
            "Applied: ${Fmt.count(onN, "filter")} · picked fit has ${picked.bands.size}"
        at != null && av?.applied != false -> "Applied ${FitText.timeShort(at)} · $counts"
        else -> prefix + counts
    }
}
