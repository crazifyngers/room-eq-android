package app.roomeq.android.ui

import android.app.Activity
import android.widget.FrameLayout
import app.roomeq.android.engine.Curve
import app.roomeq.android.engine.FitChoices
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.RefinePass
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.SideLevelDifference
import app.roomeq.android.engine.StoredFit
import app.roomeq.android.engine.appliedEventOf
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curve
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.displayName
import app.roomeq.android.engine.node
import app.roomeq.android.engine.pass
import app.roomeq.android.engine.passesOf
import app.roomeq.android.engine.syncTree
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Snackbar
import java.util.Locale

/*
 * The EQ tab (redesign 2026-12, mockup screens 9-13): the tree of curves and refine passes, one curve's screen, and their sheets. Nothing
 * starts by itself: a curve fits only on "Fit this curve", a refine starts only on "Start refine". Apply is greyed "Applied · 9:14 AM" when
 * the speaker has exactly the selected choice, with Undo beside it; the Apply sheet lists exactly what changes. Plain view builders: no
 * Activity logic, no Music Assistant calls. The activity builds a [CurvesState], hands the taps back through [CurvesActions] and calls
 * [CurvesScreen.bind] again after a change. The sheets are kit bottom sheets shown over the activity's content ([present]).
 */

/** A fit from fewer spots than this gets the warning below (it never blocks Apply). */
internal const val FEW_SPOTS = 3
internal const val FEW_SPOTS_WARNING = "A fit from fewer than $FEW_SPOTS spots fits the bass modes of one spot and may not suit other spots."

/** One "put this setting back" button of the refine condition check (kind = the [app.roomeq.android.engine.ConditionMismatch.Kind] name). */
data class RestoreAction(val kind: String, val label: String)

/** Why a refine cannot start: [message] (the check's text) and what the app can put back ([restores], each a button). */
data class RefineBlock(val message: String, val restores: List<RestoreAction> = emptyList())

/**
 * What an Apply leaves as it is, row by row (the Apply sheet's speaker chain). A null text hides that row.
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
    /** When the write Undo takes back was made (the snapshot's time). Null = unknown. */
    val undoBeforeMs: Long? = null,
    /**
     * Whether the entry Undo would restore is the apply of THIS node ([UndoOffer.isApplyOf]). The footer's Undo shows only then: the entry is the last DSP write
     * of any kind (a switch-off for a raw measurement, another curve's apply), and a button beside "Applied" must not undo something else. Those are undone from the
     * speaker page.
     */
    val undoIsApplyOf: (String) -> Boolean = { true },
    val reenableOffered: Boolean = false,
    val otherEqLine: String? = null,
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
    /**
     * What Undo puts back, in words ("the 8-filter Harman fit applied at 6:58 PM"); null = not known (the sheet then names the time only).
     * Read only when the Undo sheet opens (the state is bound again every 500 ms while a fit runs).
     */
    val undoRestores: () -> String? = { null },
    /** The stale-chain guard: the speaker's other EQ changed since this measurement (a saved session), said before the chart; read when the curve screen draws. */
    val staleWarning: () -> String? = { null },
    /** The user's fit defaults (Settings): a curve's "Reset" goes back to them; read when the fit settings sheet opens. */
    val fitDefaults: () -> FitDefaults = { FitDefaults.BUILT_IN },
)

/** The callbacks. Every one defaults to "nothing" so a test can set only what it taps. */
class CurvesActions(
    /** "Add curve": the target's name (built-in, or the imported curve's name) and, for an imported one, the file's text. Adds; never fits. */
    val addCurve: (targetName: String, importText: String?) -> Unit = { _, _ -> },
    /** "Import a curve file…": the activity opens its file picker, then calls [CurvesScreen.curveImported]. */
    val pickCurveFile: () -> Unit = {},
    /** "Fit this curve" / "Fit again": fit [nodeId] with these settings (the only way a fit starts). */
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
    /** Confirmed in the Undo sheet. */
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
    /** The node whose screen is open (null = the tree). Survives [bind]. */
    var openNodeId: String? = null; private set
    /** Curve files imported in this screen (name to text), offered in "Add a curve". */
    internal val imported = LinkedHashMap<String, String>()
    /** The ⋯ menu last opened (the session's shared menu sheet; tests tap inside it). */
    var lastSheet: Sheet? = null; internal set
    /** The kit sheet last shown by this screen (tests tap inside it). */
    var sheet: BottomSheetView? = null; internal set
    /** The side shown on the screen of an Individual fit. */
    var side: Side = Side.L
    /** The fit settings being edited for a node (kept until it is fitted). After a change the bottom bar reads "Fit again". */
    internal val drafts = HashMap<String, SessionSettings>()
    /** Nodes whose filter table shows every filter ("Show all N filters" tapped). */
    internal val allFilters = HashSet<String>()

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

    /** The EQ bar badge: the number of curves (tone OK); null when there are none. */
    fun badge(): Pair<String, Tone>? = st?.session?.curves?.size?.takeIf { it > 0 }?.let { it.toString() to Tone.OK }

    fun showAddCurve() { present(addCurveSheet()) }
    fun showCompare() { present(compareSheet()) }
    /** Opens the Refine sheet of [curveId] (again, with the condition check's answer in the state). */
    fun showRefine(curveId: String) { present(refineSheet(curveId)) }

    /** The activity's picker returned a curve file: it is offered (and chosen) in the Add a curve sheet. */
    fun curveImported(name: String, text: String) { imported[name] = text; present(addCurveSheet(selected = name)) }

    /** After an Apply was read back: a short confirmation over the bottom bar, so no dialog has to be closed. */
    fun appliedSnack() { val sp = st?.speaker ?: return; snack("Applied to $sp and read back") }

    // ------------------------------------------------------------------------------------------------------------ sheets and snackbars

    /** The activity's content frame: kit sheets and snackbars are shown over it (a view overlay, not a dialog window). */
    internal fun host(): FrameLayout? = a.findViewById(android.R.id.content)

    /** Shows [sh] over the screen and remembers it as [sheet]. */
    internal fun present(sh: BottomSheetView): BottomSheetView {
        host()?.let { sh.showIn(it) }
        sheet = sh
        return sh
    }

    /** A snackbar just above the bottom bar. */
    internal fun snack(text: String, icon: Icon? = Icon.CHECK) {
        val h = host() ?: return
        val bar = shell.footer.takeIf { it.visibility == android.view.View.VISIBLE }?.height ?: 0
        Snackbar.show(h, Snackbar(a, text, icon).apply { tag = "snackbar" }, bar + a.dp(8))
    }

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

    /** "15 filters" of a node's shown choice (a pair: "left 12 · right 11 filters"); null when it has no fit. */
    internal fun countText(id: String): String? {
        val f = session.chosenFit(id) ?: return null
        val key = shownKey(id) ?: f.option
        val l = f.optionBands(key).size
        val r = f.right?.optionBands(key)?.size ?: return Fmt.count(l, "filter")
        return "left $l · right ${Fmt.count(r, "filter")}"
    }

    /** (primary outcome, the choice on screen) of a node for [side], or null. */
    internal fun outcomeOf(id: String, side: Side = Side.L): Pair<FitOutcome, FitOutcome>? {
        val r = (if (side == Side.R && session.chosenFit(id)?.right != null) state.outcomeRight(id) else state.outcome(id)) ?: return null
        val key = shownKey(id)
        return r to (key?.let { r.choice(it) } ?: r)
    }

    /** The plain name of the choice [key] of [r] ("Most accurate", "Fewest filters, peaks within 1.0 dB", "Exactly 8 filters"). */
    internal fun choiceName(key: String, r: FitOutcome, n: Int): String = when (val k = SessionMath.normaliseOption(key)) {
        SessionMath.OPTION_ACCURATE -> "Most accurate"
        SessionMath.OPTION_TIGHT -> "Fewest filters, peaks within ${Fmt.withUnit(Fmt.plainDb(r.peakAllowDb), "dB")}"
        SessionMath.OPTION_GOAL -> "Fewest filters, peaks within ${Fmt.withUnit(Fmt.plainDb(r.peakAllowGoalDb), "dB")}"
        SessionMath.OPTION_REFINE, "" -> "Refine fit"
        else -> if (SessionMath.pickedN(k) != null) "Exactly ${Fmt.count(n, "filter")}" else FitText.nbUnits(SessionMath.optionName(k, n, r.peakAllowDb, r.peakAllowGoalDb))
    }

    /** One title for the choices [keys] that give the same filters: "Most accurate and fewest filters, peaks within 1.0 dB". */
    internal fun choicesTitle(keys: List<String>, r: FitOutcome, n: Int): String {
        val k = keys.map { SessionMath.normaliseOption(it) }.distinct()
        val fewest = listOfNotNull(r.peakAllowDb.takeIf { SessionMath.OPTION_TIGHT in k }, r.peakAllowGoalDb.takeIf { SessionMath.OPTION_GOAL in k })
            .map { Fmt.plainDb(it) }.distinct()
        if (fewest.isEmpty()) return keys.map { choiceName(it, r, n) }.distinct().joinToString(" and ")
        // the two fewest-filters choices merge into one name: "Fewest filters, peaks within 1.0 or 1.5 dB"
        val f = "fewest filters, peaks within ${fewest.joinToString(" or ")}${Fmt.NB}dB"
        return if (SessionMath.OPTION_ACCURATE in k) "Most accurate and $f" else f.replaceFirstChar { it.uppercase() }
    }

    /** "RMS error 1.06 dB · largest peak 1.98 dB" (the leftover peak above the target after the fit). */
    internal fun errorLine(o: FitOutcome) = "RMS error ${db2(o.residualRmsDb)} · largest peak ${Fmt.withUnit(Fmt.plainDb(o.residualMaxDb), "dB")}"

    /**
     * The rule of the choices in one sentence with this fit's numbers: what "Fewest filters" picks and, here, what it saves for how much
     * more error. Null when there is nothing to explain (a refine fit).
     */
    internal fun choiceRule(r: FitOutcome): String? {
        val cols = FitChoices.columns(r)
        if (cols.isEmpty()) return null
        val acc = cols.firstOrNull { SessionMath.OPTION_ACCURATE in it.keys.map(SessionMath::normaliseOption) }?.outcome
        val tight = cols.firstOrNull { SessionMath.OPTION_TIGHT in it.keys.map(SessionMath::normaliseOption) }
        val rule = "\"Fewest filters\" picks the smallest count whose bass-weighted error is within ${Fmt.withUnit(Fmt.plainDb(r.rmsToleranceDb), "dB")} of the most accurate fit " +
            "and whose peaks are no more than ${Fmt.withUnit(Fmt.plainDb(r.peakAllowDb), "dB")} higher."
        if (cols.size == 1) return "$rule Here every choice gives the same ${Fmt.count(cols[0].outcome.bands.size, "filter")} (same result)."
        if (acc == null || tight == null || tight.outcome === acc) return rule
        val saved = acc.bands.size - tight.outcome.bands.size
        val more = tight.outcome.residualRmsDb - acc.residualRmsDb
        return if (saved > 0) "$rule Here it saves ${Fmt.count(saved, "filter")} for ${db2(more)} more RMS error." else rule
    }

    internal fun rangeText(): String? = state.fitRangeHz?.let { (lo, hi) -> "${Fmt.hzUWhole(lo)}–${Fmt.hzU(hi)}" }

    /** The settings shown and edited for a node: its draft, else the ones its fit used, else the curve's. */
    internal fun settingsOf(id: String): SessionSettings = drafts[id] ?: fittedSettings(id) ?: session.curve(id)?.settings ?: session.curveOf(id)?.settings ?: session.settings

    /** The settings the node's fit was made with (null: not fitted). */
    internal fun fittedSettings(id: String): SessionSettings? = session.chosenFit(id)?.params?.settings

    /** True when the settings were changed after the fit: the bottom bar reads "Fit again". */
    internal fun settingsChangedSinceFit(id: String): Boolean = drafts[id]?.let { d -> fittedSettings(id)?.let { it != d } } == true

    /** The user's defaults as settings for a node ([settingsOf] with the default fit settings). */
    internal fun defaultsFor(id: String): SessionSettings = state.fitDefaults().applyTo(settingsOf(id))

    /** The fit settings sheet of a node; its button fits with them, a change is kept as the node's draft. */
    internal fun fitSettingsSheet(nodeId: String): FitSettingsForm {
        val isPass = session.pass(nodeId) != null
        val kind = session.chosenFit(nodeId)?.kind ?: (if (isPass) MeasureKind.REFINE else MeasureKind.RAW)
        val have = session.pass(nodeId)?.appliedBands?.size ?: 0
        lateinit var form: FitSettingsForm
        form = FitSettingsForm(a, settingsOf(nodeId), defaultsFor(nodeId), kind, stereo, state.sideLevel, FitSheetMode.CURVE, present = { present(it) }, passFilters = have) { s ->
            drafts[nodeId] = s
            form.sheet.dismiss()
            act.fitAgain(nodeId, s)
        }
        form.onChange = { s ->
            drafts[nodeId] = s
            if (session.chosenFit(nodeId) == null) act.settingsChanged(nodeId, s)
        }
        form.sheet.let { sh -> sh.showIn(host() ?: return@let) { render() } }
        sheet = form.sheet
        return form
    }

    /** The Apply time of [id] in this session, when it is the node on the speaker by the session's records. */
    internal fun appliedAtMs(id: String): Long? = session.appliedEventOf(id)?.atMs

    /** How many spots the chosen fit of [id] used: one number, or left and right for an Individual fit. Empty when there is no fit. */
    internal fun spotCounts(id: String): List<Int> {
        val f = session.chosenFit(id) ?: return emptyList()
        // the spots the fit was made from, also one that has been deleted since
        fun count(p: app.roomeq.android.engine.FitParams) = if (p.spotIds.isEmpty()) p.includedPositions.size else p.spotIds.size
        return listOfNotNull(count(f.params), f.right?.params?.let(::count))
    }

    internal fun spotsText(n: Int) = "$n${Fmt.NB}${if (n == 1) "spot" else "spots"}"

    /** "From 3 spots" (an Individual fit with different counts: "From 3 spots (left) · 2 spots (right)"). */
    internal fun fromSpotsLine(counts: List<Int>) =
        if (counts.size == 2 && counts[0] != counts[1]) "From ${spotsText(counts[0])} (left) · ${spotsText(counts[1])} (right)" else "From ${spotsText(counts.first())}"

    /** The fit range of [o] (or the mic calibration's), "40 Hz–16.7 kHz"; null when none is known. */
    internal fun fitRangeOf(o: FitOutcome?): String? =
        if (o != null && o.fitLowHz.isFinite() && o.fitHighHz.isFinite()) "${Fmt.hzUWhole(o.fitLowHz)}–${Fmt.hzU(o.fitHighHz)}" else rangeText()

    // ------------------------------------------------------------------------------------------------------------ render

    /** The EQ tab's tree ([drawTree], EqTab.kt) or the open node's Curve screen ([CurveScreen]). */
    internal val curveScreen = CurveScreen(this)

    internal fun render() {
        ui.reset()
        val id = openNodeId
        if (id == null) drawTree() else curveScreen.render(id)
    }

    /** The colour of a curve on the Compare chart: its slot (from its id, stable across deletes) in [Pal.curve]. */
    internal fun curveColor(curveId: String): Int = pal.curve(CurveSlots.slot(curveId, session.curves.indexOfFirst { it.id == curveId }.coerceAtLeast(0)))

    /** The level range of one outcome's chart (measured, predicted, target and the goal band), as the chart draws it. */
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
}
