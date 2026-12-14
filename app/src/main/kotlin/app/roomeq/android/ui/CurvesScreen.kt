package app.roomeq.android.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.engine.Curve
import app.roomeq.android.engine.FitChoices
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.RefinePass
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SessionTree
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.SideLevelDifference
import app.roomeq.android.engine.StoredFit
import app.roomeq.android.engine.appliedEventOf
import app.roomeq.android.engine.appliedNodeId
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curve
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.displayName
import app.roomeq.android.engine.node
import app.roomeq.android.engine.pass
import app.roomeq.android.engine.passesOf
import app.roomeq.android.engine.rootIsLegacyRefine
import app.roomeq.android.engine.syncTree
import java.util.Locale

/*
 * v0.2.9 Curves screen ("EQ" in the mockup), v0.3.1 (approved 0.3.1 mockup): the tree of curves and refine passes with their shown names
 * (auto-suffix, editable), the detail of one node, and their sheets. Nothing starts by itself: an unfitted curve / pass shows its fit settings,
 * editable, and fits only on "Fit this curve"; Refine opens its settings and starts only on "Start refine". Apply is greyed "Applied · 9:14 AM" when
 * the speaker has exactly the selected choice, and its sheet lists exactly what changes. Plain view builders: no Activity logic, no Music Assistant
 * calls. The activity builds a [CurvesState], hands the taps back through [CurvesActions] and calls [CurvesScreen.bind] again after a change.
 */

/** A fit from fewer spots than this gets the warning below (it never blocks Apply). */
internal const val FEW_SPOTS = 3
internal const val FEW_SPOTS_WARNING = "A fit from fewer than $FEW_SPOTS spots fits the bass modes of one spot and may not suit other spots."

/** One "put this setting back" button of the refine condition check (kind = the [app.roomeq.android.engine.ConditionMismatch.Kind] name). */
data class RestoreAction(val kind: String, val label: String)

/** Why a refine cannot start: [message] (the check's text) and what the app can put back ([restores], each a button). */
data class RefineBlock(val message: String, val restores: List<RestoreAction> = emptyList())

/**
 * What an Apply leaves as it is, row by row (greyed in the Apply sheet). A null text hides that row.
 */
data class ApplyFacts(
    /** "30 Hz 24 dB" (the high-pass the speaker has/keeps), null = none. */
    val highPass: String? = null,
    val highPassState: String = "kept",
    /** Name of the speaker's other EQ ("Parametric EQ (user)"), null = no row. */
    val otherEq: String? = null,
    val otherEqState: String = "off",
    /** Safety limiter state ("kept"), null = no row. */
    val limiterState: String? = "kept",
    /** v0.3.6: the other-EQ filters Apply deletes (the ones this app switched off for the sweeps, still off), one description each. */
    val removes: List<String> = emptyList(),
)

/** v0.3.1: the refine's settings from its sheet: filters it may add, and which spots are measured again. */
data class RefineChoice(val maxNewFilters: Int, val mainSeatOnly: Boolean)

/**
 * Which undo entry the curve footer may offer. The entry is the speaker's last DSP write of any kind; the footer's button sits beside "Applied", so it is
 * offered only when that write is the apply of the curve on screen (its label is `apply <curve name> (<how>)`, see SessionActivity.writeApplyNow).
 */
object UndoOffer {
    fun isApplyOf(snapshotLabel: String?, curveName: String?): Boolean =
        snapshotLabel != null && curveName != null && snapshotLabel.startsWith("apply $curveName (")
}

/**
 * Everything the screen shows. [outcome] gives the fit (with its alternatives and pickable rows) of a node, or null when it is not computed (yet);
 * [outcomeRight] the right side's of an Individual fit; [shownOption] the fit choice key shown for a node (null = the one chosen/applied for it).
 * [fitProgressText] != null: a fit is running for [fittingNodeId] (the chart is replaced by the progress panel, [fitFraction] its bar).
 * [applied] the Applied state of a node with a choice (null = not known yet).
 */
class CurvesState(
    val session: SavedSession,
    val speaker: String,
    val outcome: (nodeId: String) -> FitOutcome? = { null },
    val shownOption: (nodeId: String) -> String? = { null },
    val fitProgressText: String? = null,
    val fittingNodeId: String? = null,
    val busy: Boolean = false,
    val canUndo: Boolean = false,
    /** When the setup Undo restores was saved (the snapshot's time): the Undo button says "back to before <time>". Null = unknown (the button just says Undo). */
    val undoBeforeMs: Long? = null,
    /**
     * Whether the entry Undo would restore is the apply of THIS node ([UndoOffer.isApplyOf]). The footer's Undo shows only then: the entry is the last DSP write
     * of any kind (a switch-off for a raw measurement, another curve's apply), and a button beside "Applied" must not undo something else. Those are undone from Home.
     */
    val undoIsApplyOf: (String) -> Boolean = { true },
    val reenableOffered: Boolean = false,
    val otherEqLine: String? = null,
    val highPassNote: String? = null,
    val applyFacts: (nodeId: String) -> ApplyFacts = { ApplyFacts() },
    val refineBlock: RefineBlock? = null,
    val live: Boolean = true,
    /** v0.3.1 */
    val outcomeRight: (nodeId: String) -> FitOutcome? = { null },
    val fitFraction: Double = Double.NaN,
    val applied: (nodeId: String, optionKey: String) -> AppliedView? = { _, _ -> null },
    /** The fit range (Hz) the fitter uses: set by the mic calibration's range, shown as a fact. */
    val fitRangeHz: Pair<Double, Double>? = null,
    /** The session's conditions as "Measured with" facts, for the Refine sheet. */
    val measuredWith: List<Pair<String, String>> = emptyList(),
    /** Individual sessions: the level difference (offers Match side levels only when it is supported). */
    val sideLevel: SideLevelDifference? = null,
)

/** The callbacks. Every one defaults to "nothing" so a test can set only what it taps. */
class CurvesActions(
    /** "Add curve": the target's name (built-in, or the imported curve's name) and, for an imported one, the file's text. Adds; never fits. */
    val addCurve: (targetName: String, importText: String?) -> Unit = { _, _ -> },
    /** "Import a curve file…": the activity opens its file picker, then calls [CurvesScreen.curveImported]. */
    val pickCurveFile: () -> Unit = {},
    /** "Fit this curve" / "Fit with these settings": fit [nodeId] with these settings (the only way a fit starts). */
    val fitAgain: (nodeId: String, settings: SessionSettings) -> Unit = { _, _ -> },
    /** v0.3.1: a fit setting of an unfitted node changed (the activity keeps it with the curve). */
    val settingsChanged: (nodeId: String, settings: SessionSettings) -> Unit = { _, _ -> },
    /** A fit choice picked (key of [SessionMath.TOGGLE_OPTIONS] or a "picked-N" key). */
    val chooseOption: (nodeId: String, optionKey: String) -> Unit = { _, _ -> },
    /** Confirmed in the Apply sheet. */
    val apply: (nodeId: String, optionKey: String) -> Unit = { _, _ -> },
    /** "Start refine": put the curve's EQ on (when it is not) and measure with it on. */
    val refine: (curveId: String, choice: RefineChoice) -> Unit = { _, _ -> },
    val cancelFit: () -> Unit = {},
    val useBestSoFar: () -> Unit = {},
    val undo: () -> Unit = {},
    val reenableOtherEq: () -> Unit = {},
    val savePreset: (nodeId: String) -> Unit = {},
    /** v0.3.1: the curve's shown name (blank = the automatic one). */
    val renameCurve: (curveId: String, name: String?) -> Unit = { _, _ -> },
    /** v0.3.1: both confirms answered Delete: delete the curve with its passes. */
    val deleteCurve: (curveId: String) -> Unit = {},
    /** v0.3.1: confirmed: delete the newest refine pass. */
    val deletePass: (passId: String) -> Unit = {},
    /** A "Restore" button of the refine condition check ([RestoreAction.kind]). */
    val restoreCondition: (kind: String) -> Unit = {},
    /** The open node changed (null = the tree): for the bar badge and the Applied read. */
    val onNodeChanged: (nodeId: String?) -> Unit = {},
)

class CurvesScreen(internal val a: Activity, internal val ui: Ui, internal val shell: Shell) {
    internal val pal = ui.pal
    internal var st: CurvesState? = null
    internal var act = CurvesActions()
    /** The node whose detail is open (null = the tree). Survives [bind]. */
    var openNodeId: String? = null; private set
    /** Curve files imported in this screen (name to text), offered in "Add a curve". */
    internal val imported = LinkedHashMap<String, String>()
    /** The sheet last opened by this screen (tests tap inside it). */
    var lastSheet: Sheet? = null; internal set
    /** v0.3.1: the side shown in the detail of an Individual fit. */
    var side: Side = Side.L
    /** v0.3.1: the fit settings being edited for an unfitted node (kept until it is fitted). */
    internal val drafts = HashMap<String, SessionSettings>()

    internal val state get() = st ?: error("CurvesScreen.bind(state, actions) first")
    internal val session get() = state.session
    internal val stereo: Boolean get() = session.channelMode == app.roomeq.android.engine.ChannelMode.INDIVIDUAL

    // ------------------------------------------------------------------------------------------------------------ API

    /** Builds the tree, or the open node when it still exists, into [ui] and the footer. Call again after the data changed. */
    fun bind(state: CurvesState, actions: CurvesActions) {
        st = state; act = actions
        state.session.syncTree()
        if (openNodeId != null && state.session.node(openNodeId!!) == null) openNodeId = null
        render()
    }

    fun showTree() { openNodeId = null; render(); act.onNodeChanged(null) }
    fun openNode(id: String) { if (session.node(id) == null) return; openNodeId = id; render(); act.onNodeChanged(id) }

    /** The Curves bar badge: the number of curves (tone OK); null when there are none. */
    fun badge(): Pair<String, Tone>? = st?.session?.curves?.size?.takeIf { it > 0 }?.let { it.toString() to Tone.OK }

    fun showAddCurve() { lastSheet = addCurveSheet().show() }
    fun showCompare() { lastSheet = compareSheet().show() }
    /** Opens the Refine sheet of [curveId] (again, with the condition check's answer in the state). */
    fun showRefine(curveId: String) { lastSheet = refineSheet(curveId).show() }

    /** The activity's picker returned a curve file: it is offered (and chosen) in the Add a curve sheet. */
    fun curveImported(name: String, text: String) { imported[name] = text; lastSheet = addCurveSheet(selected = name).show() }

    // ------------------------------------------------------------------------------------------------------------ pieces

    internal fun db2(v: Double) = if (!v.isFinite()) "—" else String.format(Locale.US, "%.2f", v) + Fmt.NB + "dB"

    internal fun curveName(c: Curve) = FitText.nbUnits(session.displayName(c))

    internal fun nodeName(id: String): String {
        session.curve(id)?.let { return curveName(it) }
        val p = session.pass(id) ?: return id
        return "${session.curve(p.curveId)?.let { curveName(it) } ?: p.curveId} · refine pass ${passNo(p)}"
    }
    internal fun passNo(p: RefinePass) = session.passesOf(p.curveId).indexOf(p) + 1

    /** The fit shown for a node as stored (counts and error without computing anything): the chosen choice, or the shown key's. */
    internal fun shownStored(id: String): StoredFit? {
        val f = session.chosenFit(id) ?: return null
        return f.optionFit(shownKey(id) ?: f.option)
    }
    internal fun shownKey(id: String): String? = state.shownOption(id) ?: session.node(id)?.chosenOption ?: session.chosenFit(id)?.option

    /** "7 filters · 1.42 dB" (a pair: "left 7 · right 8 filters · 1.42 dB"). */
    internal fun countLine(id: String): String? {
        val f = shownStored(id) ?: return null
        val r = session.chosenFit(id)?.right?.optionFit(shownKey(id) ?: f.option)
        return if (r == null) "${Fmt.count(f.bands.size, "filter")} · ${db2(f.residualRmsDb)}"
        else "left: ${Fmt.count(f.bands.size, "filter")} · right: ${Fmt.count(r.bands.size, "filter")}"
    }

    /** (primary outcome, the choice on screen) of a node for [side], or null. */
    internal fun outcomeOf(id: String, side: Side = Side.L): Pair<FitOutcome, FitOutcome>? {
        val r = (if (side == Side.R && session.chosenFit(id)?.right != null) state.outcomeRight(id) else state.outcome(id)) ?: return null
        val key = shownKey(id)
        return r to (key?.let { r.choice(it) } ?: r)
    }

    internal fun peakText(db: Double) = "${Fmt.NB}${Fmt.plainDb(db)}${Fmt.NB}dB"   // "≤ 1.0 dB" never wraps between its parts

    /** The fit choices as seg buttons: one per distinct result (identical ones merge, as in the fit list). Each has its option key. */
    internal fun choiceItems(r: FitOutcome, shown: FitOutcome): Pair<List<Triple<String, String, String>>, Int> {
        val items = ArrayList<Triple<String, String, String>>()   // key, title, sub
        FitChoices.columns(r).forEach { col ->
            val k = col.keys.first()
            val title = when (SessionMath.normaliseOption(k)) {
                SessionMath.OPTION_ACCURATE -> "Most accurate"
                SessionMath.OPTION_TIGHT -> "Fewest, peaks ≤${peakText(r.peakAllowDb)}"
                SessionMath.OPTION_GOAL -> "Fewest, peaks ≤${peakText(r.peakAllowGoalDb)}"
                else -> FitText.nbUnits(FitChoices.nameOf(col.outcome))
            }
            items += Triple(k, title, "${Fmt.count(col.outcome.bands.size, "filter")} · ${db2(col.outcome.residualRmsDb)}")
        }
        var sel = items.indexOfFirst { (k, _, _) -> FitChoices.columns(r).first { it.keys.first() == k }.keys.map { SessionMath.normaliseOption(it) }.contains(SessionMath.normaliseOption(shown.option)) }
        if (sel < 0 && SessionMath.pickedN(shown.option) != null) {
            items += Triple(shown.option, "${Fmt.count(shown.bands.size, "filter")}", "picked from the table · ${db2(shown.residualRmsDb)}")
            sel = items.size - 1
        }
        return items to sel
    }

    internal fun shelvesText(s: SessionSettings) = when {
        s.allowLowShelf && s.allowHighShelf -> "shelves allowed"
        s.allowLowShelf -> "low shelf only"
        s.allowHighShelf -> "high shelf only"
        else -> "no shelves"
    }

    internal fun rangeText(): String? = state.fitRangeHz?.let { (lo, hi) -> "${Fmt.hzUWhole(lo)} - ${Fmt.hzU(hi)}" }

    /** "Up to 10 filters · flat within ±1.5 dB" and the gray line under it. */
    internal fun settingsLines(s: SessionSettings): Pair<String, String> {
        val head = "Up to ${Fmt.count(s.maxFilters, "filter")}${if (stereo) " per side" else ""} · flat within ±${Fmt.plainDb(s.flatnessDb)}${Fmt.NB}dB"
        val parts = ArrayList<String>()
        parts += "Boost up to ${Fmt.plain(s.maxBoostDb)}${Fmt.NB}dB per filter"
        parts += shelvesText(s)
        if (s.narrowBass) parts += "Q up to 10 below 200${Fmt.NB}Hz"
        if (stereo && s.matchSideLevels) parts += "side levels matched"
        return head to parts.joinToString(" · ")
    }

    /** "12 filters · boost up to 3 dB per filter · combined never above 0 dB" (the fit summary of the mockup). */
    internal fun summaryLine(n: Int, s: SessionSettings, upTo: Boolean = false) =
        "${if (upTo) "Up to " else ""}${Fmt.count(n, "filter")} · boost up to ${Fmt.plain(s.maxBoostDb)}${Fmt.NB}dB per filter · combined never above 0${Fmt.NB}dB"

    internal fun settingsOf(id: String): SessionSettings = drafts[id] ?: session.chosenFit(id)?.params?.settings ?: session.curve(id)?.settings ?: session.curveOf(id)?.settings ?: session.settings

    /** The Apply of [id] in this session (time), when it is the node on the speaker by the session's records. */
    internal fun appliedAtMs(id: String): Long? = session.appliedEventOf(id)?.atMs

    /** How many spots the chosen fit of [id] used: one number, or left and right for an Individual fit. Empty when there is no fit. */
    internal fun spotCounts(id: String): List<Int> {
        val f = session.chosenFit(id) ?: return emptyList()
        return listOfNotNull(f.params.includedPositions.size, f.right?.params?.includedPositions?.size)
    }

    internal fun spotsText(n: Int) = "$n${Fmt.NB}${if (n == 1) "spot" else "spots"}"

    /** "From 3 spots" (an Individual fit with different counts: "From 3 spots (left) · 2 spots (right)"). */
    internal fun fromSpotsLine(counts: List<Int>) =
        if (counts.size == 2 && counts[0] != counts[1]) "From ${spotsText(counts[0])} (left) · ${spotsText(counts[1])} (right)" else "From ${spotsText(counts.first())}"

    /** The fit range of [o] (or the mic calibration's), "40 Hz - 16.7 kHz"; null when none is known. */
    internal fun fitRangeOf(o: FitOutcome?): String? =
        if (o != null && o.fitLowHz.isFinite() && o.fitHighHz.isFinite()) "${Fmt.hzUWhole(o.fitLowHz)} - ${Fmt.hzU(o.fitHighHz)}" else rangeText()

    // ------------------------------------------------------------------------------------------------------------ render

    private fun render() {
        ui.reset()
        val id = openNodeId
        if (id == null) tree() else detail(id)
    }

    private fun tree() {
        shell.footer()
        val s = session
        ui.cap("Measurement")
        // no spot count on any screen (0.2.9 rule: spots are open-ended)
        ui.rowCard().row("Raw sweeps", "${FitText.timeShort(s.createdAtMs)} · shared by every curve below", chevron = false, tag = "root")
        ui.cap("Curves")
        val card = ui.rowCard()
        s.curves.forEach { c ->
            card.row(curveName(c), treeLine(c.id, "Fit: ").let { if (c.legacy && shownStored(c.id) != null) "$it · from the old Refine" else it }, tag = "node-${c.id}") { openNode(c.id) }
            s.passesOf(c.id).forEach { p ->
                val f = shownStored(p.id)
                val sub = "with this fit on · ${if (f == null) treeLine(p.id, "") else treeLine(p.id, "")}"
                card.row("Refine pass ${passNo(p)}", sub, indent = 1, tag = "node-${p.id}") { openNode(p.id) }
            }
        }
        if (!s.rootIsLegacyRefine) card.row("+ Add a curve", "Fits the same sweeps to another target", titleColor = pal.accent, tag = "add-curve") { showAddCurve() }
        if (s.rootIsLegacyRefine) ui.caption(SessionTree.LEGACY_BRANCH_MESSAGE).tag = "legacy-note"
        else ui.cap("One curve is applied at a time. Two curves with the same name show the setting that differs.")
        if (s.curves.any { shownStored(it.id) != null }) ui.btn("Compare curves") { showCompare() }.tag = "compare"
    }

    /** The grey line of a node in the tree. */
    private fun treeLine(id: String, prefix: String): String {
        val counts = countLine(id)
        if (counts == null) return if (state.fittingNodeId == id) "Fitting…" else "Not fitted yet · set up the fit"
        val at = appliedAtMs(id)
        val av = state.applied(id, shownKey(id) ?: "")
        // on the speaker with another choice than the one picked now (mockup: "On speaker: 7 filters · picked fit has 8")
        val onOpt = session.appliedEventOf(id)?.option
        val picked = shownStored(id)
        val onN = onOpt?.let { o -> session.chosenFit(id)?.optionFit(o)?.bands?.size }
        return when {
            at != null && onN != null && picked != null && app.roomeq.android.engine.SessionMath.normaliseOption(onOpt) != app.roomeq.android.engine.SessionMath.normaliseOption(picked.option) && session.chosenFit(id)?.right == null ->
                "Applied: ${Fmt.count(onN, "filter")} · picked fit has ${picked.bands.size}"
            at != null && av?.applied != false -> "Applied ${FitText.timeShort(at)} · $counts"
            else -> prefix + counts
        }
    }

    private fun detail(id: String) {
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
    private fun fromSpots(id: String, stored: StoredFit) {
        val counts = spotCounts(id)
        if (counts.isEmpty()) return
        val pair = stored.right != null
        val n = counts[if (pair && side == Side.R) 1 else 0]
        val range = fitRangeOf(outcomeOf(id, if (pair) side else Side.L)?.second)
        ui.add(TextView(a).apply { text = "From ${spotsText(n)}" + (range?.let { " · fit range $it" } ?: ""); tag = "from-spots"; textSize = 14f; setTextColor(pal.text2) }, top = 4)
    }

    /** The fit summary: one line per side for a pair, else the mockup's line. */
    private fun summary(id: String, pair: Boolean) {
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
    private fun applyFooter(id: String) {   // Undo here is only ever the undo of this node's apply (state.undoIsApplyOf)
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
    private fun unfitted(id: String, isPass: Boolean) {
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
                minus = if (n > MIN_FILTERS) ({ change(base.copy(maxFilters = n - 1)) }) else null, plus = if (n < MAX_FILTERS) ({ change(base.copy(maxFilters = n + 1)) }) else null)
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

    private fun fittingView(id: String) {
        ui.add(progressPanel(id), top = 12)
        val s = settingsOf(id)
        ui.cap("The fit uses these settings. Stop fit keeps the curve unfitted.")
        ui.rowCard().row(summaryLine(s.maxFilters, s, upTo = true), (if (stereo) "Each side on its own" else "One fit") + " · flat within ±${Fmt.plainDb(s.flatnessDb)}${Fmt.NB}dB" + (rangeText()?.let { " · fit $it" } ?: ""), chevron = false, tag = "fit-running-settings")
        shell.footer(shell.footerButton("Stop fit", primary = false) { act.cancelFit() }.also { it.tag = "cancel-fit" })
    }

    private fun progressPanel(id: String): View = LinearLayout(a).apply {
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

    /** The colour of a curve on every chart: its slot (from its id, stable across deletes) in [Pal.curve]. */
    internal fun curveColor(curveId: String): Int = pal.curve(CurveSlots.slot(curveId, session.curves.indexOfFirst { it.id == curveId }.coerceAtLeast(0)))

    /** The level range of one outcome's chart (measured, predicted, target and the goal band), as [chart] draws it. */
    internal fun rangeOf(o: FitOutcome): ChartRange.Range = ChartRange.auto(
        listOf(ChartRange.Line(o.freqHz, o.smoothedDb), ChartRange.Line(o.freqHz, o.predictedDb), ChartRange.Line(o.freqHz, o.targetDb)),
        listOf(ChartRange.Band(o.freqHz, o.targetDb, o.flatnessDb)),
    )

    /** One level range for the Left and the Right chart of a pair, so the two sides are compared on the same scale; null when a side is not loaded yet. */
    internal fun sharedRange(id: String): ChartRange.Range? {
        val l = outcomeOf(id, Side.L)?.second ?: return null
        val r = outcomeOf(id, Side.R)?.second ?: return null
        return ChartRange.shared(rangeOf(l), rangeOf(r))
    }

    private fun chart(o: FitOutcome, side: Side?, curveId: String, yRange: ChartRange.Range? = null) {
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

    private fun filterTable(o: FitOutcome) {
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

    companion object {
        const val MIN_FILTERS = 1
        /** Up to 20 per channel (per side in Individual sessions). */
        const val MAX_FILTERS = 20
    }
}
