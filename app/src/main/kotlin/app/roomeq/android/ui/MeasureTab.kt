package app.roomeq.android.ui

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.roomeq.android.AppState
import app.roomeq.android.MeterCalActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.capture.AudioInputs
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.QuietSpot
import app.roomeq.android.engine.SpotLevels
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.fitSpotsChange
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.SpotNames
import app.roomeq.android.engine.holdsCompressionCheck
import app.roomeq.android.engine.leaveOutRefusal
import app.roomeq.android.engine.nextSpotNumber
import app.roomeq.android.engine.nodesWithChangedSpots
import app.roomeq.android.engine.passesOnlyOf
import app.roomeq.android.engine.positionsOf
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.Badge
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.FactGrid
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.LeadState
import app.roomeq.android.ui.kit.ListGroup
import app.roomeq.android.ui.kit.MeasuredWithStrip
import app.roomeq.android.ui.kit.OptionCard
import app.roomeq.android.ui.kit.SectionLabel
import app.roomeq.android.ui.kit.Stepper
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.Trailing
import app.roomeq.android.ui.kit.ValueRow
import app.roomeq.android.ui.kit.switchRow

/*
 * The Measure tab of a session (redesign 2026-12, mockup screens 4-6), built with the kit (ui/kit). One tab, three states:
 *  - before the first spot: the "Before you measure" checklist (Microphone, Mic level, Volume with its inline stepper, High-pass, Other EQ on
 *    the speaker, Method; Speakers for a stereo pair; the speaker type while it is unknown; the sample rate while it needs confirming), each row
 *    with its value and an ok / warn / neutral state and its sheet, then the first-spot card and a filled "Measure main spot";
 *  - during a spot: the Measured with strip and the spots so far, dimmed under the spot's popup card (SpotCard: steps, Stop, Details);
 *  - between spots: the Measured with strip, one row per spot (verdict, lowest SNR, distortion, compression once), the advice card, the volume
 *    hint and the bar that follows the data (under 3 spots "Measure next spot" is filled, from 3 spots "Done → Results" is; it never blocks).
 * The measuring itself (the engine, the mic check, the volume writes) stays in SessionActivity; this file builds the tab and its sheets.
 * The sheets are kit bottom sheets (BottomSheetView) over the activity's content view; [openSheet] is the one shown.
 */

/** One row of the "Before you measure" checklist. [tag] identifies the row for taps ("mic", "level", "vol", "hp", "oeq", "mode", "layout", "sweeps", "rate"). */
class ChecklistRow(val tag: String, val title: String, val value: String?, val icon: Icon, val lead: LeadState = LeadState.NEUTRAL, val editable: Boolean = true)

/** One spot of the Measure list: its name, the line of numbers (lowest SNR, distortion), the compression line (only on the spot that has the check), its verdict and badge. */
class SpotRow(
    val title: String, val sub: String?, val ok: Boolean, val compression: String? = null, val badge: String? = null,
    /** The spot's number in the session ([app.roomeq.android.engine.PositionResult.spotId]), for its menu. */
    val spotId: Int = 0,
    /** Left out of the curve: the row is greyed and says so. */
    val leftOut: Boolean = false,
)

class MeasureState(
    val spots: List<SpotRow>,
    /** A measurement (or any job) runs: the bar holds Stop and Details. */
    val busy: Boolean,
    val measuring: Boolean,
    /** The filled or outline measure button's label ("Measure main spot", "Measure next spot", "Measure spot 4"); empty: no new spot can be measured. */
    val measureLabel: String,
    val canMeasure: Boolean,
    /** The spots have their ⋯ menu (leave out of the curve, delete): not while something is measured. */
    val canRemove: Boolean,
    /** A note under the list (the mic has to be checked first, a saved session ...). */
    val hint: String? = null,
    /** Individual: the side check after the first spot (ERROR: a silent side, WARN: both sides the same), null = nothing to say. */
    val sideCheck: Pair<Tone, String>? = null,
    /** Its two buttons, the first keeps going ("Redo spot" / "Keep Individual"). */
    val sideActions: List<String> = emptyList(),
    /** The spot that is being measured now (null: none): its popup card lies over the screen (the activity shows and drops it). */
    val card: SpotCard? = null,
    /** The advice card between spots (lead, note); null: none. */
    val advice: Pair<String, String>? = null,
    /** The "Before you measure" rows (empty once a spot is kept, and in a saved session). */
    val checklist: List<ChecklistRow> = emptyList(),
    /** The read-only "Measured with" facts once the conditions are fixed (empty while the checklist shows). */
    val measuredWith: List<String> = emptyList(),
    /** The first-spot card (lead, note) before the first spot; null otherwise. */
    val firstSpot: Pair<String, String>? = null,
    /** The volume hint between spots (the bass distortion or the SNR says the volume should change); null: none. */
    val volumeHint: String? = null,
    /** True from 3 spots on: \"Done → Results\" is the filled button. */
    val enough: Boolean = false,
    /** The curves whose fit was made from other spots than the ones in use now (node ids); empty: none. */
    val changedCurves: List<String> = emptyList(),
    /** The curve or refine pass "Fit again" fits now; null: several changed (or it cannot be fitted), so the button opens the EQ tab. */
    val refitNode: String? = null,
)

class MeasureActions(
    val onSpot: (index: Int) -> Unit = {},
    val onMeasure: () -> Unit = {},
    /** A spot's ⋯ menu (leave out of the curve or use it again, delete). */
    val onSpotMenu: (spotId: Int) -> Unit = {},
    /** \"Fit again\" of the Spots changed card. */
    val onFitAgain: () -> Unit = {},
    val onStop: () -> Unit = {},
    /** A side-check button ([MeasureState.sideActions] index). */
    val onSideAction: (Int) -> Unit = {},
    /** "Done → Results". */
    val onDone: () -> Unit = {},
    /** A checklist row ([ChecklistRow.tag]). */
    val onRow: (tag: String) -> Unit = {},
    /** "New session with other conditions" (under the Measured with strip). */
    val onNewSession: () -> Unit = {},
)

class MeasureTab(private val s: SessionActivity) {
    private val k get() = Tokens.of(s)
    /** The sheet shown now (null: none). */
    private var sheetNow: BottomSheetView? = null
    /** The Microphone sheet, while it is the one shown. */
    private var micSheetNow: BottomSheetView? = null
    /** When the last mic check came in (its level object), for \"Checked 6:14 PM\". */
    private var lastLevel: Any? = null
    private var levelAtMs: Long? = null

    /** The kit sheet shown over this screen now, or null (tests and screenshots read it). */
    val openSheet: BottomSheetView? get() = sheetNow?.takeIf { it.isShowing }

    /** Builds the tab from the session's state into the shell. */
    fun bind() { draw(state(), actions()) }

    // ------------------------------------------------------------------------------------------------ state

    internal fun state(): MeasureState = with(s) {
        val ses = session
        val busy = ui.busy || previewBusy
        val measuring = busy && !settingVolume
        if (level !== lastLevel) { lastLevel = level; levelAtMs = if (level != null) System.currentTimeMillis() else null }
        val canAdd = !fromSaved && (ses == null || ses.passes.isEmpty())
        // every spot, also of a saved session: leaving one out or deleting it changes no fit and nothing on the speaker
        val canRemove = ses != null && positions.isNotEmpty()
        val hint = when {
            fromSaved -> "This is a saved session: the spots stay as measured. New spots or other conditions are a new session. Refine a curve from the EQ tab."
            ses != null && ses.passes.isNotEmpty() -> "A refine pass has been measured: more spots would not match it. Start a new session to measure more."
            !micReady() && positions.isEmpty() -> "Check the mic level first (Mic level, above)."
            positions.isEmpty() && setupBlocker() != null -> setupBlocker()
            else -> null
        }
        val first = positions.isEmpty()
        val gate = first && setupBlocker() != null
        val sc = ses?.sideCheck?.takeIf { !fromSaved && !sideCheckAck && ses.channelMode == ChannelMode.INDIVIDUAL && positions.size == 2 && ses.passes.isEmpty() && ses.fits.isEmpty() }
        val rows = if (ses?.channelMode == ChannelMode.INDIVIDUAL) sideRows() else spotRows()
        val card = spotCard.takeIf { measuring || it?.failedShown == true }
        val editable = conditionsEditable()
        val list = if (editable) checklist() else emptyList()
        val mw = if (editable || ses == null) emptyList() else measuredFactsShort()
        val n = rows.count { !it.leftOut }
        val changed = if (ses == null || measuring) emptyList() else ses.nodesWithChangedSpots()
        val word = if (modeMoving && first || ses?.positions?.lastOrNull()?.mode == MeasureMode.MOVING_MIC) "moving mic" else "spot"
        val label = when {
            !canAdd -> ""
            first -> if (nextIsMlp) (if (modeMoving) "Measure main spot (moving mic)" else "Measure main spot") else (if (modeMoving) "Measure moving mic" else "Measure the first spot")
            n < FEW_SPOTS -> "Measure next $word"
            else -> "Measure $word ${ses?.nextSpotNumber() ?: (n + 1)}"
        }
        val advice = if (!canAdd || first || measuring) null else adviceFor(n)
        val vh = if (!canAdd || first || measuring) null else results.volumeHint()
        MeasureState(rows, busy, measuring, label, canMeasure = canAdd && !busy && !gate, canRemove = canRemove && !busy, hint = hint,
            sideCheck = if (!canAdd) null else sc?.text()?.let { (if (sc.kind == app.roomeq.android.engine.SideCheck.Kind.SILENT_SIDE) Tone.ERROR else Tone.WARN) to it },
            sideActions = if (!canAdd) emptyList() else sc?.actions() ?: emptyList(),
            card = card, advice = advice, checklist = list, measuredWith = mw,
            firstSpot = if (first && canAdd && !measuring) firstSpotText() else null,
            volumeHint = vh?.let { "$it Volume is fixed for this session, so start a new session to change it." },
            enough = n >= FEW_SPOTS,
            changedCurves = changed.mapNotNull { ses?.curveOf(it)?.id }.distinct(), refitNode = refitNode(ses, changed))
    }

    /** The first-spot card: where the mic goes, and whether this spot becomes the main spot. */
    private fun firstSpotText(): Pair<String, String> = with(s) {
        val lead = if (modeMoving) "Start with the mic at ear height where you usually sit, pointing at the ceiling. When the pink noise plays, move it slowly around the listening area."
            else "Put the mic where you usually sit, at ear height, pointing at the ceiling."
        val note = if (nextIsMlp) "This becomes the main spot. The fit can give it extra weight." else "This spot is not marked as the main spot (Method). The fit then counts every spot the same."
        lead to note
    }

    /** The advice card between spots: under 3 spots why more are needed, from 3 on that it is enough; both say where the next one goes. */
    private fun adviceFor(n: Int): Pair<String, String> {
        val where = "For the next one, move ${Fmt.withUnit("30\u201360", "cm")} from the last spot, at ear height and away from the back wall."
        return if (n < FEW_SPOTS) "Measure at least $FEW_SPOTS spots for a fit." to "One spot only measures the bass at one chair. The fit warns under $FEW_SPOTS spots but does not stop you. $where"
        else "$FEW_SPOTS spots is enough to fit." to "More spots spread across the listening area make the bass correction fit the room rather than one chair. $where"
    }

    private fun actions() = MeasureActions(
        onSpot = { i -> s.resultsSide = 0; s.render(); s.results.openSpot(i); s.showScreen("results") },
        onMeasure = { s.measure() },
        onSpotMenu = { id -> openSpotMenu(id) },
        onFitAgain = { fitAgain() },
        onStop = { s.askStop() },
        onDone = { s.showScreen("results") },
        onSideAction = { i -> s.sideCheckAction(i) },
        onRow = { tag -> openRow(tag) },
        onNewSession = { s.startNewSession() },
    )

    /** \"Measured with volume 90 % · high-pass 30 Hz · 24 dB · ...\" as one line (the session details and older callers). */
    internal fun measuredWithLine(): String? {
        val ses = s.session ?: return null
        return measuredFacts(ses).joinToString(" \u00B7 ")
    }

    /** The Measured with facts, each \"key value\" in lower case (\"volume 90 %\", \"high-pass 30 Hz · 24 dB\", \"other EQ switched off: nothing was on\"). */
    private fun measuredFacts(ses: app.roomeq.android.engine.SavedSession): List<String> {
        // \"Switched off: nothing was on\" reads \"switched off: ...\" inside the line; an all-capitals word (a mic's name) stays as it is
        fun lower(v: String) = if (v.length > 1 && v[0].isUpperCase() && v[1].isLowerCase()) v.replaceFirstChar { it.lowercase() } else v
        return s.measuredFacts(ses).map { (key, v) -> "${if (key == "Other EQ") "other EQ" else key.replaceFirstChar { it.lowercase() }} ${lower(v)}" }
    }

    private fun measuredFactsShort(): List<String> = s.session?.let { measuredFacts(it) } ?: emptyList()

    /** The \"Before you measure\" rows: what the first spot is measured with. */
    internal fun checklist(): List<ChecklistRow> = with(s) {
        val dev = devices.getOrNull(deviceIdx)
        val cs = calStatus()
        val rows = ArrayList<ChecklistRow>()
        val rate = level?.sampleRate?.takeIf { it > 0 }?.let { Fmt.hzU(it.toDouble()) }
        val calWord = when (cs.tone) { Tone.OK -> "calibrated"; Tone.ERROR -> "calibration not usable"; else -> "no calibration file" }
        rows += ChecklistRow("mic", "Microphone", listOfNotNull(dev?.let { AudioInputs.label(it) } ?: "No input chosen", calWord, rate).joinToString(" \u00B7 "), Icon.MIC,
            if (dev != null && cs.tone == Tone.OK) LeadState.OK else LeadState.WARN)
        val lc = level
        rows += ChecklistRow("level", "Mic level",
            if (lc != null && micReady()) listOfNotNull(levelAtMs?.let { "Checked ${Fmt.timeShort12(it)}" } ?: "Checked", "room noise ${Fmt.dbfsU(lc.noiseRmsDbfs)}").joinToString(" \u00B7 ")
            else "Not checked \u00B7 listens for ${Fmt.withUnit("3", "s")}, no sound is played", Icon.EAR, if (micReady()) LeadState.OK else LeadState.WARN)
        rows += ChecklistRow("vol", "Volume", "Music Assistant volume", Icon.SPEAKER)
        val hpNow = runCatching { highPassView.value() }
        val hpText = hpNow.getOrNull()?.let { "${Fmt.withUnit(it.slopeDb.toString(), "dB/oct")} Butterworth at ${it.frequencyText()}" + if (otherEqView.adopt) " \u00B7 the speaker's own" else "" } ?: if (hpNow.isFailure) "Cutoff missing" else "Off"
        rows += ChecklistRow("hp", "High-pass", hpText, Icon.TUNE, if (hpNow.isFailure) LeadState.WARN else LeadState.NEUTRAL)
        val oeqOff = otherEqView.mode == OtherEqMode.OFF
        val offCount = liveOtherEq?.count { it.enabled }?.let { n -> (n - if (otherEqView.adopt) 1 else 0).coerceAtLeast(0) }
        rows += ChecklistRow("oeq", "Other EQ on the speaker",
            if (oeqOff) "Switch off while measuring" + (if (offCount != null && offCount > 0) " \u00B7 ${Fmt.count(offCount, "filter")}" else "") else "Keep", Icon.TUNE)
        val rateText = engine?.sessionRate()?.let { app.roomeq.android.ma.NativeRate.khz(it.playHz) } ?: ratePick()?.let { app.roomeq.android.ma.NativeRate.khz(it.rate) }
        rows += ChecklistRow("mode", "Method",
            listOfNotNull(if (modeMoving) "Moving mic \u00B7 ${Fmt.withUnit(mmSeconds.toInt().toString(), "s")}" else "Spots \u00B7 $sweeps sweeps each", rateText).joinToString(" \u00B7 "), Icon.BARS)
        rows += channelRows()
        ratePick()?.let { pk ->
            // read from Music Assistant when the session opens; an ambiguous rate is confirmed in its sheet before the first sweep
            val ask = pk.needsConfirm && !pk.userConfirmed && engine?.rateLocked != true
            if (ask) rows += ChecklistRow("rate", "Sample rate", "Confirm ${app.roomeq.android.ma.NativeRate.khz(pk.rate)}: Music Assistant does not say which rate is the speaker's own", Icon.INFO, LeadState.WARN)
        }
        rows
    }

    /** Speakers (Individual / Combined) for a left and right pair, and the speaker type while it is unknown. Nothing before the channels are read. */
    private fun channelRows(): List<ChecklistRow> = with(s) {
        if (!channelsRead()) return@with emptyList<ChecklistRow>()
        val oc = engine?.outputChannels ?: previewOutputChannels
        if (!app.roomeq.android.ma.PlayerChannels.isStereo(oc)) return@with emptyList<ChecklistRow>()
        val layout = AppState.speakerLayouts.get(playerId)
        val rows = ArrayList<ChecklistRow>()
        if (layout == null) rows += ChecklistRow("layout", "Speaker type", "Choose: one speaker, or a left and right pair", Icon.SPEAKER, LeadState.WARN)
        if (layout == app.roomeq.android.engine.SpeakerLayout.TWO_SIDES) rows += ChecklistRow("sweeps", "Speakers",
            when (chosenSweeps) {
                ChannelMode.INDIVIDUAL -> "Individual (recommended) \u00B7 left, then right"
                ChannelMode.COMBINED -> "Combined \u00B7 both at once"
                else -> "Choose: Individual (recommended) or Combined"
            }, Icon.SPEAKER, if (chosenSweeps == null) LeadState.WARN else LeadState.NEUTRAL)
        rows
    }

    /** The spots of a Combined or one-speaker session: the verdict, the numbers and the compression line from the Results state. */
    private fun spotRows(): List<SpotRow> = with(s) {
        val ses = session ?: return@with emptyList<SpotRow>()
        val w = ses.settings.mlpWeight
        val quiet = SpotLevels.quiet(positions).associateBy { it.name }
        positions.mapIndexed { i, p ->
            val f = results.spotSummary(i)
            val low = quiet[p.name]
            // the level warning leads the row's line: it is the reason to leave the spot out or delete it
            SpotRow(spotTitle(p.name), listOfNotNull(low?.let { quietLine(it) }, f.second.ifEmpty { null }).joinToString("\n"), f.first == Tone.OK && low == null, f.third,
                badge = if (p.isMlp && !p.leftOut && ses.settings.combineMode == app.roomeq.android.core.analysis.CombineMode.SEAT && w > 1.0) "counts \u00D7${Fmt.plain(w)}" else null,
                spotId = p.spotId, leftOut = p.leftOut)
        }
    }

    /** \"Main spot\" for the main spot, else the spot's own name (\"Spot 2\", \"Moving mic 3\"). */
    private fun spotTitle(name: String) = if (SpotNames.isMain(name)) "Main spot" else SpotNames.plain(name)

    /** "14.0 dB quieter than the other spots", with the side in an Individual session: on the spot's row and in its menu. */
    private fun quietLine(q: QuietSpot) = (q.side?.let { "${it.word}: " } ?: "") + "${Fmt.dbU(q.belowDb)} quieter than the other spots"

    /** Measure rows of an Individual session: one per spot, its left and right numbers on two lines. */
    private fun sideRows(): List<SpotRow> = with(s) {
        val ses = session ?: return@with emptyList<SpotRow>()
        val st = ses.settings
        // the quietest first, so the first one kept for a name is its worse side
        val quiet = SpotLevels.quiet(positions).reversed().associateBy { it.name }
        val bySide = Side.entries.associateWith { side ->
            val ps = ses.positionsOf(side)
            verdicts.setState(ResultsState(ps, st, SessionMath.rangeHz(cal), speaker, null, null, ses.compressionOf(side), null, emptyList(), spl = splScale()))
            ps.indices.map { verdicts.spotSummary(it) }
        }
        ses.positionsOf(Side.L).mapIndexed { k, p ->
            val l = bySide[Side.L]!!.getOrNull(k); val r = bySide[Side.R]!!.getOrNull(k)
            val low = quiet[p.name]
            val ok = l?.first == Tone.OK && r?.first == Tone.OK && low == null
            val comp = listOfNotNull(l?.third?.let { "Left: ${it.replaceFirstChar { c -> c.lowercase() }}" }, r?.third?.let { "Right: ${it.replaceFirstChar { c -> c.lowercase() }}" }).joinToString("\n").ifEmpty { null }
            SpotRow(spotTitle(p.name), listOfNotNull(low?.let { quietLine(it) }, "Left: ${l?.second ?: "-"}", "Right: ${r?.second ?: "-"}").joinToString("\n"), ok, comp, spotId = p.spotId, leftOut = p.leftOut)
        }
    }

    // ------------------------------------------------------------------------------------------------ the view

    /** Draws [st] into the shell (checklist or Measured with, the spots, the running spot's card, the cards, the bar). */
    fun draw(st: MeasureState, act: MeasureActions) {
        val ui = s.ui; val a = s
        ui.reset()
        if (st.checklist.isNotEmpty()) {
            ui.add(SectionLabel(a, "Before you measure"), top = 0)
            val g = ListGroup(a)
            st.checklist.forEach { r -> g.add(checklistRow(r, st, act)) }
            ui.add(g, top = 0)
        } else if (st.measuredWith.isNotEmpty()) {
            ui.add(MeasuredWithStrip(a, st.measuredWith).apply { tag = "measured-with" }, top = 4)
            if (!st.busy) ui.add(KitButton(a, "New session with other conditions", KitButton.Kind.TEXT, small = true).apply {
                tag = "new-session"; setOnClickListener { act.onNewSession() }
            }, top = 2).also { (it.layoutParams as LinearLayout.LayoutParams).width = ViewGroup.LayoutParams.WRAP_CONTENT }
        }
        st.firstSpot?.let { (lead, note) -> ui.add(KitCard(a).lines("First spot", lead, note).apply { tag = "first-spot" }, top = 14) }
        val card = st.card
        if (st.spots.isNotEmpty()) {
            val used = st.spots.count { !it.leftOut }
            val count = if (used < st.spots.size) " \u00B7 $used of ${st.spots.size} used" else ""
            ui.add(SectionLabel(a, (if (card != null) "Spots so far" else "Spots") + count), top = 0)
            val g = ListGroup(a)
            st.spots.forEachIndexed { i, r -> g.add(spotRow(i, r, menu = st.canRemove && !st.busy, tappable = !st.busy, act = act)) }
            ui.add(g, top = 0)
        }
        if (st.changedCurves.isNotEmpty() && !st.busy) {
            val one = st.changedCurves.size == 1
            val changedCard = ui.add(AttentionCard(a, "Spots changed", if (one) "Your curve still uses the old set of spots." else "Your curves still use the old set of spots.").apply { tag = "spots-changed" }, top = 12)
            changedCard.action(KitButton(a, if (st.refitNode != null) "Fit again" else "Open EQ", KitButton.Kind.TONAL, small = true).apply { tag = "fit-again"; setOnClickListener { act.onFitAgain() } })
        }
        st.advice?.let { (lead, note) -> ui.add(KitCard(a).lines(null, lead, note).apply { tag = "advice" }, top = 12) }
        st.volumeHint?.let { ui.add(AttentionCard(a, "Volume hint", it).apply { tag = "volume-hint" }, top = 12) }
        st.sideCheck?.let { (_, msg) ->
            ui.add(AttentionCard(a, "Side check", msg).apply { tag = "side-check-card" }, top = 12)
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; tag = "side-check" }
            st.sideActions.forEachIndexed { i, label ->
                row.addView(KitButton(a, label, if (i == 0) KitButton.Kind.FILLED else KitButton.Kind.OUTLINE).apply { tag = "side-action-$i"; setOnClickListener { act.onSideAction(i) } },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = a.dp(8) })
            }
            ui.add(row, top = 8)
        }
        st.hint?.let { ui.add(noteLine(it).apply { tag = "measure-hint" }, top = 12) }
        bar(st, act, card)
    }

    /** The bar under the tab: none while a spot's card is up, Stop while a job runs without one; else the measure button and Done → Results, the filled one following the data. */
    private fun bar(st: MeasureState, act: MeasureActions, card: SpotCard?) {
        val a = s; val shell = s.shellView
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; tag = "measure-bar" }
        fun add(v: View, fill: Boolean) = row.addView(v, LinearLayout.LayoutParams(if (fill) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, if (fill) 1f else 0f).apply { if (row.childCount > 0) marginStart = a.dp(10) })
        if (st.measuring) {
            // a spot's card lies over the screen and has the Stop
            if (card != null && !card.failedShown) { shell.footer(); return }
            // a job whose card is not up yet (a refine pass that sets the speaker up): one Stop
            add(KitButton(a, "Stop measuring", KitButton.Kind.DESTRUCTIVE).apply { tag = "stop"; setOnClickListener { act.onStop() } }, true)
            shell.footer(row); return
        }
        val hasSpots = st.spots.isNotEmpty()
        val canGo = st.measureLabel.isNotBlank()
        // the side-check buttons are the expected next step while they show (one filled button on the screen): the bar is quiet then
        val side = st.sideActions.isNotEmpty()
        val measureFilled = !side && (!hasSpots || !st.enough)
        val doneFilled = !side && hasSpots && (st.enough || !canGo)
        val m = KitButton(a, st.measureLabel, if (measureFilled) KitButton.Kind.FILLED else KitButton.Kind.OUTLINE, icon = if (!hasSpots) Icon.PLAY else null).apply {
            tag = "measure"; isEnabled = st.canMeasure && !st.busy; setOnClickListener { act.onMeasure() }
        }
        val d = KitButton(a, "Done \u2192 Results", if (doneFilled) KitButton.Kind.FILLED else KitButton.Kind.OUTLINE).apply {
            tag = "done"; isEnabled = !st.busy; setOnClickListener { act.onDone() }
        }
        when {
            // a saved session cannot take new spots: its measure button has no label, so only Done shows
            hasSpots && !canGo -> add(d, true)
            hasSpots -> if (measureFilled) { add(d, false); add(m, true) } else { add(m, false); add(d, true) }
            canGo -> add(m, true)
        }
        if (row.childCount == 0) shell.footer() else shell.footer(row)
    }

    /** A checklist row: icon tile in its state, label, value; Volume has the inline stepper, the others a chevron to their sheet. */
    private fun checklistRow(r: ChecklistRow, st: MeasureState, act: MeasureActions): View {
        val a = s
        val icon = when (r.lead) { LeadState.OK -> Icon.CHECK; LeadState.WARN -> Icon.WARN; else -> r.icon }
        val tap: (() -> Unit)? = if (r.editable && !st.busy) ({ act.onRow(r.tag) }) else null
        val trailing = if (r.tag == "vol") Trailing.Control(volumeStepper()) else if (r.editable) Trailing.Chevron else Trailing.None
        return ValueRow(a, r.title, r.value, icon = icon, lead = r.lead, trailing = trailing, onClick = tap).apply { tag = "row-${r.tag}" }
    }

    /** What a − or + tap of the Volume row does: one step through [SessionActivity.requestVolume] (tap = true: a single step never asks). Tests watch it. */
    internal var volumeStep: (Int) -> Unit = { d -> s.requestVolume(d, tap = true) }

    /** − 90 % +: one volume step per tap (a tap never asks); the typed value is in the Volume sheet (the row's tap), where a jump of more than 10 steps asks first. */
    private fun volumeStepper(): Stepper = with(s) {
        val v = volumeNow?.let { Math.round(it).toInt() }
        val lock = app.roomeq.android.engine.VolumeRules.fixedNote(positions.size, ui.busy || previewBusy)
        val usable = lock == null && !settingVolume && v != null
        Stepper(this, if (v == null) "?" else DisplayFmt.volume(v.toString()), "Volume", onMinus = { volumeStep(-1) }, onPlus = { volumeStep(+1) }).apply {
            // (the − and + views keep their own tags: the Stepper stores its icons there)
            tag = "vol-stepper"; valueView.tag = "vol-value"
            setLimits(usable && v!! > 0, usable && v!! < 100)
        }
    }

    /** One spot as a row: the verdict tile, the name (and the main spot's weight), its numbers; a tap opens its results, ⋯ its menu. */
    private fun spotRow(i: Int, r: SpotRow, menu: Boolean, tappable: Boolean, act: MeasureActions): View {
        val a = s
        val value = if (r.leftOut) LEFT_OUT else listOfNotNull(r.sub, r.compression).joinToString("\n").ifEmpty { null }
        val more: View? = if (!menu) null else FrameLayout(a).apply {
            tag = "spot-$i-more"; contentDescription = "Menu of ${r.title}"; isClickable = true; isFocusable = true
            background = Kit.ripple(null)
            addView(Kit.icon(a, Icon.MORE, k.faint), FrameLayout.LayoutParams(a.dp(Tokens.Size.ICON), a.dp(Tokens.Size.ICON), Gravity.CENTER))
            layoutParams = ViewGroup.LayoutParams(a.dp(Tokens.Size.TOUCH), a.dp(Tokens.Size.TOUCH))
            setOnClickListener { act.onSpotMenu(r.spotId) }
        }
        val row = ValueRow(a, r.title, value, icon = if (r.leftOut) Icon.MINUS else if (r.ok) Icon.CHECK else Icon.WARN,
            lead = if (r.leftOut) LeadState.NEUTRAL else if (r.ok) LeadState.OK else LeadState.WARN,
            trailing = more?.let { Trailing.Control(it) } ?: Trailing.None, onClick = if (tappable) ({ act.onSpot(i) }) else null)
        row.tag = "spot-$i"
        row.valueView.fontFeatureSettings = Tokens.Type.TABULAR
        if (r.leftOut) {
            row.labelView.setTextColor(k.muted)
            row.labelView.paintFlags = row.labelView.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
        }
        r.badge?.let { b ->
            // the badge follows the name on its line
            val texts = row.labelView.parent as LinearLayout
            val at = texts.indexOfChild(row.labelView)
            texts.removeView(row.labelView)
            texts.addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                // wrap_content: the label's own match_parent from the column would leave the badge no width (and a tall, one-letter-wide badge)
                addView(row.labelView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(Badge(a, b).apply { maxLines = 1 }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = a.dp(6) })
            }, at)
        }
        return row
    }

    /** A quiet note with an info icon (a saved session, a setting to answer first). */
    private fun noteLine(t: String): View = LinearLayout(s).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP
        setPadding(s.dp(4), s.dp(4), s.dp(4), s.dp(4))
        addView(Kit.icon(s, Icon.INFO, k.muted, Tokens.Size.ICON_SMALL), LinearLayout.LayoutParams(s.dp(18), s.dp(18)).apply { topMargin = s.dp(1) })
        addView(Kit.text(s, t, Tokens.Type.BODY, k.muted), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = s.dp(10) })
    }

    /** The live mic level for the spot card: the last block's peak and the room noise of the mic check; null while the mic is closed. */
    internal fun liveLevel(): SpotCard.LevelReading? = with(s) {
        if (!input.isOpen) return@with null
        SpotCard.LevelReading(SpotCard.peakDbfs(input.livePeak), level?.noiseRmsDbfs)
    }

    // ------------------------------------------------------------------------------------------------ the checklist's sheets

    /** A checklist row was tapped: its sheet (Mic level runs the check straight away). */
    internal fun openRow(tag: String) {
        when (tag) {
            "mic" -> micSheet()
            "level" -> s.levelCheck()
            "mode" -> modeSheet()
            "vol" -> volumeSheet()
            "hp" -> holderSheet("High-pass", "Chosen before the first spot and on from the first sweep. Nothing is written until you measure.", listOf(s.hpHolder), "sheet-hp")
            "oeq" -> holderSheet("Other EQ on this speaker", null, listOf(s.oeqHolder), "sheet-oeq")
            "layout" -> layoutSheet()
            "sweeps" -> sweepsSheet()
            "rate" -> rateSheet()
        }
    }

    /** Shows [sh] over the screen as the one sheet; closing it redraws the tab (and runs [onClose] first). */
    private fun show(sh: BottomSheetView, tag: String, onClose: () -> Unit = {}): BottomSheetView {
        sh.tag = tag
        sheetNow?.takeIf { it !== sh }?.dismiss()
        sheetNow = sh
        sh.showIn(s.findViewById<FrameLayout>(android.R.id.content)) { if (sheetNow === sh) sheetNow = null; onClose(); s.render() }
        return sh
    }

    /** A bottom sheet that hosts [holders] (views built once, moved in and out); closing hands them back and redraws. */
    private fun holderSheet(title: String, text: String?, holders: List<View>, tag: String, onClose: () -> Unit = {}): BottomSheetView {
        s.refreshHighPass()
        val sh = BottomSheetView(s, title, text)
        holders.forEach { h -> (h.parent as? ViewGroup)?.removeView(h); sh.add(h) }
        sh.bar.primary("Done") { sh.dismiss() }.tag = "done"
        // hand the holders back only from this sheet (a newer sheet may already hold them)
        return show(sh, tag) { holders.forEach { h -> if (h.parent === sh.body) sh.body.removeView(h) }; onClose() }
    }

    /** Volume: the typed value and the slider (the checklist row's stepper moves it by one); a jump of more than 10 steps asks first. */
    internal fun volumeSheet(): BottomSheetView {
        s.refreshVolume(force = true)
        return holderSheet("Volume", "Music Assistant's volume for this speaker. Nothing plays.", listOf(s.volumeHolder), "sheet-vol") { s.refreshVolume(force = true) }
    }

    /** Method: Spots or Moving mic, sweeps per spot or the moving-mic time, the main spot, and the test sounds' sample rate under Advanced. */
    internal fun modeSheet(): BottomSheetView = with(s) {
        val sh = BottomSheetView(this, "Method", "How each spot is measured. Fixed once the first spot is kept.")
        var moving = modeMoving
        var n = sweeps
        var sec = mmSeconds.coerceIn(MM_MIN_S, MM_MAX_S).let { Math.round(it / MM_STEP_S) * MM_STEP_S }.coerceIn(MM_MIN_S, MM_MAX_S)
        var mlp = nextIsMlp
        fun draw() {
            sh.body.removeAllViews()
            sh.add(OptionCard(this, "Spots (sweeps)", "A few sweeps per spot, the mic nudged a few inches between them.", !moving) { moving = false; draw() }.apply { tag = "mode-spots" }, topDp = 4)
            sh.add(OptionCard(this, "Moving mic (pink noise)", "Pink noise plays while you move the mic slowly around the listening area.", moving) { moving = true; draw() }.apply { tag = "mode-moving" }, topDp = 8)
            if (!moving) {
                val stp = Stepper(this, n.toString(), "Sweeps per spot", onMinus = { n = (n - 1).coerceAtLeast(1); draw() }, onPlus = { n = (n + 1).coerceAtMost(10); draw() }).apply { setLimits(n > 1, n < 10) }
                sh.row(ValueRow(this, "Sweeps per spot", "1 to 10", trailing = Trailing.Control(stp), inSheet = true).apply { tag = "mode-sweeps" })
            } else {
                // the engine takes 10 to 60 s (the hosted pink-noise file is 70 s long): the control cannot go outside that
                val stp = Stepper(this, Fmt.withUnit(sec.toInt().toString(), "s"), "Moving-mic time",
                    onMinus = { sec = (sec - MM_STEP_S).coerceAtLeast(MM_MIN_S); draw() }, onPlus = { sec = (sec + MM_STEP_S).coerceAtMost(MM_MAX_S); draw() }).apply { setLimits(sec > MM_MIN_S, sec < MM_MAX_S) }
                sh.row(ValueRow(this, "Moving-mic time", "${Fmt.withUnit(MM_MIN_S.toInt().toString(), "s")} to ${Fmt.withUnit(MM_MAX_S.toInt().toString(), "s")}", trailing = Trailing.Control(stp), inSheet = true).apply { tag = "mode-mm" })
            }
            if (positions.none { it.isMlp }) sh.row(switchRow(this, "The next spot is the main spot", FitText.MLP_DEFINITION, mlp, inSheet = true) { mlp = it }.apply { tag = "mode-mlp" })
            // the test sounds' sample rate (read from Music Assistant when the session opens)
            ratePick()?.let { pk ->
                val adv = sh.advanced()
                val r = engine?.sessionRate()
                val value = r?.let { rateValue(it) } ?: app.roomeq.android.ma.NativeRate.khz(pk.rate)
                // changeable only while Music Assistant leaves the speaker's own rate open (as the checklist's Sample rate row); otherwise read only
                val ask = pk.needsConfirm && !pk.userConfirmed && engine?.rateLocked != true
                if (ask) adv.row(ValueRow(this, "Test-sound sample rate", "Confirm ${app.roomeq.android.ma.NativeRate.khz(pk.rate)}", trailing = Trailing.Chevron, inSheet = true) { sh.dismiss(); rateSheet() }.apply { tag = "mode-rate" })
                else adv.row(Kit.text(this, "Test-sound sample rate: $value", Tokens.Type.BODY, k.ink).apply { tag = "mode-rate-value"; minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL })
            }
        }
        draw()
        sh.bar.primary("Done") {
            sweeps = n; mmSeconds = sec; modeMoving = moving; nextIsMlp = mlp
            sh.dismiss()
        }.tag = "done"
        show(sh, "sheet-mode")
    }

    /** Microphone: the input, its calibration file, the last level check; load a calibration file or calibrate dB SPL from here. */
    internal fun micSheet(): BottomSheetView = with(s) {
        val sh = BottomSheetView(this, "Microphone", "The input the sweeps are recorded from. The gain stays the same for the whole session.")
        fun draw() {
            sh.body.removeAllViews()
            if (devices.isEmpty()) sh.add(Kit.text(this, "No audio input found. Plug in the USB mic.", Tokens.Type.BODY, k.muted))
            devices.forEachIndexed { i, d ->
                sh.add(OptionCard(this, AudioInputs.label(d), null, i == deviceIdx) {
                    if (input.isOpen && positions.isNotEmpty()) ui.toast("The mic stays as it is for the whole session (fixed gain).") else {
                        // an open recording is of the mic chosen before: closed, so the mic check opens the one chosen now
                        if (i != deviceIdx) input.close()
                        deviceIdx = i; loadCal(); draw()
                    }
                }.apply { tag = "mic-$i" }, topDp = if (i == 0) 4 else 8)
            }
            val cs = calStatus()
            sh.add(Kit.text(this, cs.line, Tokens.Type.BODY, when (cs.tone) { Tone.OK -> k.ok; Tone.ERROR -> k.danger; else -> k.warn }).apply { tag = "cal-status" }, topDp = 12)
            level?.let { l ->
                val sc = splScale()
                val facts = listOf("Room noise (RMS)" to Fmt.dbfsU(l.noiseRmsDbfs), "Peak" to Fmt.dbfsU(l.peakDbfs)) +
                    (if (sc != null) listOf("Room noise (${sc.unitTag()})" to sc.text(l.noiseRmsDbfs).substringBefore(" (")) else emptyList()) +
                    listOf("Clipped samples" to l.clippedSamples.toString(), "Sample rate" to Fmt.hzU(l.sampleRate.toDouble()))
                sh.add(FactGrid(this, facts).apply { tag = "mic-facts" }, topDp = 12)
                shownDriftNote()?.let { n -> sh.add(AttentionCard(this, "Mic gain", n).apply { tag = "drift-note" }, topDp = 8) }
                sh.add(Kit.text(this, if (l.warnings.isEmpty()) "Keep the mic gain and the speaker volume the same for the whole session." else l.warnings.joinToString(" "), Tokens.Type.VALUE, k.muted), topDp = 8)
            }
            sh.row(ValueRow(this, "Check the mic level", "Listens for ${Fmt.withUnit("3", "s")}; no sound is played", icon = Icon.EAR, trailing = Trailing.Chevron, inSheet = true) { levelCheck() }.apply { tag = "mic-check" })
            sh.row(ValueRow(this, "Load calibration file", calName ?: "The mic's own file (frequency and dB lines)", icon = Icon.FILE, trailing = Trailing.Chevron, inSheet = true) { pickFile(SessionActivity.REQ_CAL) }.apply { tag = "mic-load-cal" })
            if (!fromSaved) sh.row(ValueRow(this, "Calibrate dB SPL", "With an SPL meter", icon = Icon.MIC, trailing = Trailing.Chevron, inSheet = true) {
                startActivity(MeterCalActivity.intent(this, playerId, speaker, device()?.let { AudioInputs.key(it) }))
            }.apply { tag = "mic-spl" })
        }
        draw()
        sh.bar.primary("Done") { sh.dismiss() }.tag = "done"
        micSheetNow = sh
        show(sh, "sheet-mic") { if (micSheetNow === sh) micSheetNow = null }
    }

    /** Called after the level check or a calibration file: closes the mic sheet when it is open. */
    internal fun closeMicSheet() { micSheetNow?.let { micSheetNow = null; it.dismiss() } }
    /** True while the mic picker is open (tests). */
    internal fun micSheetOpen() = micSheetNow?.isShowing == true
    internal fun refreshMicSheet() { micSheetNow?.takeIf { it.isShowing }?.let { micSheet() } }

    internal fun layoutSheet(): Sheet = SpeakerTypeSheet.build(s.ui, s.playerId, s.speaker, s.log) { picked ->
        if (picked == app.roomeq.android.engine.SpeakerLayout.ONE) s.chosenSweeps = null
    }.also { it.onDismiss = { s.render() } }.show()

    /** Speakers of a pair: Individual (left, then right; recommended) or Combined (both at once). */
    internal fun sweepsSheet(): BottomSheetView = with(s) {
        val sh = BottomSheetView(this, "Speakers", "How each spot measures the left and right sides.")
        var pick = chosenSweeps
        lateinit var done: KitButton
        fun draw() {
            sh.body.removeAllViews()
            sh.add(OptionCard(this, "Individual (left, then right)", app.roomeq.android.engine.ChannelPlan.INDIVIDUAL_TEXT, pick == ChannelMode.INDIVIDUAL, badge = Badge(this, "recommended", Badge.Kind.ACCENT)) { pick = ChannelMode.INDIVIDUAL; draw() }.apply { tag = "sweeps-individual" }, topDp = 4)
            sh.add(OptionCard(this, "Combined (both at once)", app.roomeq.android.engine.ChannelPlan.COMBINED_TEXT, pick == ChannelMode.COMBINED) { pick = ChannelMode.COMBINED; draw() }.apply { tag = "sweeps-combined" }, topDp = 8)
            done.isEnabled = pick != null
        }
        done = sh.bar.primary("Done") { chosenSweeps = pick; pick?.let { log.add("Sweeps: ${it.key}") }; sh.dismiss() }.also { it.tag = "done" }
        draw()
        show(sh, "sheet-sweeps")
    }

    /** The rate-confirm sheet: what Music Assistant reports, the candidates, \"Use the selected rate\". Before the first sweep only. */
    internal fun rateSheet(): BottomSheetView? = with(s) {
        val e = engine
        val pk = ratePick() ?: return null
        val sh = BottomSheetView(this, "Sample rate", "The test sounds should be made at the rate $speaker plays natively, so Music Assistant does not resample them. ${pk.reason.replaceFirstChar { it.uppercase() }}.")
        var pick = pk.rate
        fun draw() {
            sh.body.removeAllViews()
            sh.add(SectionLabel(this, "What Music Assistant reports"))
            sh.add(Kit.text(this, reportedText(pk.reported), Tokens.Type.BODY, k.ink).apply { setTextIsSelectable(true) })
            pk.warnings.forEach { w -> sh.add(AttentionCard(this, "Check this", w), topDp = 8) }
            sh.add(SectionLabel(this, "Rate for the test sounds"))
            (listOf(pk.rate) + pk.candidates).distinct().forEachIndexed { i, r ->
                val note = if (r != pk.rate) null else when {
                    pk.reported.source != app.roomeq.android.ma.RatesSource.NOT_REPORTED -> "Suggested from what Music Assistant reports"
                    pk.userConfirmed -> "Your choice"
                    else -> "Suggested: the microphone's rate"
                }
                sh.add(OptionCard(this, app.roomeq.android.ma.NativeRate.khz(r), note, pick == r) { pick = r; draw() }.apply { tag = "rate-$r" }, topDp = if (i == 0) 0 else 8)
            }
        }
        draw()
        sh.bar.button("Cancel", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "cancel"
        sh.bar.primary("Use the selected rate") {
            runCatching { (e ?: throw IllegalStateException("not connected")).choosePlaybackRate(pick) }.onSuccess { log.add("Sample rate confirmed by you: ${app.roomeq.android.ma.NativeRate.khz(pick)}") }.onFailure { err -> val say = PlainError.say(err); ui.showError("Sample rate", say.plain, details = say.details) }
            sh.dismiss()
        }.tag = "rate-use"
        show(sh, "sheet-rate")
    }

    /** What Music Assistant reports about the speaker's rates, in plain words (the raw line stays in the log and the export). */
    private fun reportedText(r: app.roomeq.android.ma.PlayerRates): String {
        val list = r.supported?.joinToString(", ") { "${app.roomeq.android.ma.NativeRate.khz(it.rate)} (${it.bits}-bit)" }
        val none = if (r.playbackQuality != null) "This Music Assistant version does not report the speaker's sample rates." else "It does not list the rates this speaker takes."
        return (if (list == null) none else "Rates this speaker takes: $list.") +
            (r.flowModeSampleRate?.let { " Stream rate setting: $it." } ?: "")
    }

    // ------------------------------------------------------------------------------------------------ the spots' menu

    /**
     * The ⋯ menu of spot [spotId] (from its row here, or from Results): leave it out of the curve or use it again, and delete it.
     * "Make main spot" is not here: the main spot is part of each spot's stored name, so it is chosen before a spot is measured (Method,
     * "The next spot is the main spot").
     */
    internal fun openSpotMenu(spotId: Int): BottomSheetView? = with(s) {
        val ses = session ?: return null
        val i = positions.indexOfFirst { it.spotId == spotId }
        if (ui.busy || previewBusy || i < 0) return null
        val pos = positions[i]
        // the verdict under the name, as in the list (an Individual spot has two, one per side: the list shows them)
        val low = SpotLevels.quiet(positions).firstOrNull { it.name == pos.name }
        val sub = if (pos.leftOut) LEFT_OUT else low?.let { quietLine(it) }
            ?: if (ses.channelMode == ChannelMode.INDIVIDUAL) "Left and right go together." else results.verdict(i).second.ifEmpty { null }
        val sh = BottomSheetView(this, spotName(pos.name), sub)
        fun item(title: String, note: String, itemTag: String, refusal: String?, red: Boolean, onClick: () -> Unit) {
            val row = ValueRow(this, title, refusal ?: note, inSheet = true, onClick = if (refusal != null) null else ({ sh.dismiss(); onClick() }))
            row.tag = itemTag; row.isEnabled = refusal == null
            row.labelView.setTextColor(if (refusal != null) k.faint else if (red) k.danger else k.ink)
            sh.row(row)
        }
        if (pos.leftOut) item("Use in the curve", "Counts in the average and in new fits again.", "spot-use", null, false) { setSpotLeftOut(spotId, false) }
        else item("Leave out of the curve", "Keeps the sweeps. You can put it back any time.", "spot-leave-out", ses.leaveOutRefusal(spotId), false) { setSpotLeftOut(spotId, true) }
        item("Delete spot", "Asks first. The sweeps are gone for good.", "spot-delete", spotDeleteRefusal(spotId), true) { askDeleteSpot(spotId) }
        sh.bar.spacer()
        sh.bar.button("Cancel", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "cancel"
        show(sh, "sheet-spot-menu")
    }

    internal fun askDeleteSpot(spotId: Int): android.app.AlertDialog? = with(s) {
        val ses = session ?: return null
        val pos = positions.firstOrNull { it.spotId == spotId } ?: return null
        if (ui.busy || previewBusy) return null
        val name = spotName(pos.name)
        val msg = "Its sweeps and results are deleted from this session." +
            (if (ses.holdsCompressionCheck(spotId)) " The compression check was made with this spot and goes with it." else "") +
            (if (ses.passesOnlyOf(spotId).isNotEmpty()) " A refine pass measured only this spot and keeps that measurement." else "")
        ui.confirmDestructive("Delete $name?", msg, ok = "Delete", cancel = "Keep") { deleteSpot(spotId) }
    }

    /** The one changed curve or pass that can be fitted again; null when there are several, or none of its spots is in use. */
    private fun refitNode(ses: SavedSession?, changed: List<String>): String? {
        val id = changed.singleOrNull() ?: return null
        val change = ses?.chosenFit(id)?.let { ses.fitSpotsChange(it) } ?: return null
        return id.takeIf { !change.noneUsed }
    }

    /** "Fit again" of the Spots changed card: the one that changed is fitted now; several are chosen on the EQ tab. */
    private fun fitAgain() {
        val ses = s.sessionRecord
        val node = refitNode(ses, ses?.nodesWithChangedSpots().orEmpty())
        if (node != null) s.fitAgainFromSpots(node) else s.showScreen("eq")
    }

    companion object {
        /** The moving-mic time the engine takes (SessionSettings: 10 to 60 s; the hosted pink-noise file is 70 s long), and the stepper's step. */
        const val MM_MIN_S = 10.0
        const val MM_MAX_S = 60.0
        const val MM_STEP_S = 5.0
        const val LEFT_OUT = "Left out of the curve"
    }
}
