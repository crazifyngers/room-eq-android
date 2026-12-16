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
 * Curves screen ("EQ" in the mockup): the tree of curves and refine passes with their shown names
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
    /** The other-EQ filters Apply deletes (the ones this app switched off for the sweeps, still off), one description each. */
    val removes: List<String> = emptyList(),
)

/** The refine's settings from its sheet: filters it may add, and which spots are measured again. */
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
     * of any kind (a switch-off for a raw measurement, another curve's apply), and a button beside "Applied" must not undo something else. Those are undone from the
     * speaker page.
     */
    val undoIsApplyOf: (String) -> Boolean = { true },
    val reenableOffered: Boolean = false,
    val otherEqLine: String? = null,
    val highPassNote: String? = null,
    val applyFacts: (nodeId: String) -> ApplyFacts = { ApplyFacts() },
    val refineBlock: RefineBlock? = null,
    val live: Boolean = true,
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
    /** A fit setting of an unfitted node changed (the activity keeps it with the curve). */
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
    /** The curve's shown name (blank = the automatic one). */
    val renameCurve: (curveId: String, name: String?) -> Unit = { _, _ -> },
    /** Both confirms answered Delete: delete the curve with its passes. */
    val deleteCurve: (curveId: String) -> Unit = {},
    /** Confirmed: delete the newest refine pass. */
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
    /** The side shown in the detail of an Individual fit. */
    var side: Side = Side.L
    /** The fit settings being edited for an unfitted node (kept until it is fitted). */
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

    /** The EQ tab's tree ([drawTree], EqTab.kt) or the open node's Curve screen ([CurveScreen]). */
    internal val curveScreen = CurveScreen(this)

    internal fun render() {
        ui.reset()
        val id = openNodeId
        if (id == null) drawTree() else curveScreen.render(id)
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

    companion object {
        const val MIN_FILTERS = 1
        /** Up to 20 per channel (per side in Individual sessions). */
        const val MAX_FILTERS = 20
    }
}
