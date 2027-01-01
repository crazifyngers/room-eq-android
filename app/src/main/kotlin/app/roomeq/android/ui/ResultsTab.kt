package app.roomeq.android.ui

import app.roomeq.android.SessionActivity
import app.roomeq.android.core.analysis.CombineResult
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.CompressionCheck
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.StreamVerdict
import app.roomeq.android.engine.positionsOf
import app.roomeq.android.engine.usedPositions
import app.roomeq.android.ui.kit.ChartKitMore
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.Tokens

/*
 * The Results tab of a session (redesign 2026-12, mockup screens 7-8): it builds the [ResultsState] of the session (the spots combined once per
 * spot count, Left / Right / Both for an Individual pair, the session-level notes) and draws it with [ResultsScreen], with "Fit a curve" as the
 * forward action. Disabled in the bar until the first spot is kept.
 */
class ResultsTab(private val s: SessionActivity) {
    private val combinedBySide = HashMap<Side, Pair<List<Int>, CombineResult?>>()
    private var combined: CombineResult? = null
    private var combineError: String? = null
    private var combinedFor: List<Int>? = null
    private var sideRangeCache: Pair<List<Int>, ChartRange.Range>? = null

    /** A spot was added, removed or replaced (or another session was opened): the combined responses are made again on the next draw. */
    fun invalidate() { combinedFor = null; combinedBySide.clear() }

    /** Draws the tab: the results of [rs] (from [state]) with the "Fit a curve" footer, or a line when nothing is measured yet. */
    fun bind(rs: ResultsState?) {
        val ui = s.ui; val shell = s.shellView
        if (rs == null) { ui.reset(); ui.add(Kit.text(s, "Nothing measured yet. Measure the first spot on the Measure tab.", Tokens.Type.BODY, Tokens.of(s).muted), top = 8); shell.footer(); return }
        val acts = actions()
        s.results.bind(rs, acts)
        // the forward action of Results: the EQ tab's Add a curve sheet (SessionActivity.fitACurve; EqTab has no entry point of its own); the footer makes it full width
        shell.footer(KitButton(s, "Fit a curve", KitButton.Kind.FILLED).apply {
            tag = "fit-a-curve"; isEnabled = !(ui.busy || s.previewBusy); setOnClickListener { acts.onFitCurve?.invoke() }
        })
    }

    /**
     * The volume button of Results: the volume control while the conditions can still be set; once a spot is kept the volume is fixed for the session, so it starts a
     * new session instead. Save in the Distortion limits sheet makes the limits the session's own ([SessionActivity.saveSessionLimits]).
     */
    fun actions() = ResultsActions(
        onVolume = if (s.conditionsEditable()) { { s.showScreen("measure") } } else { { s.startNewSession() } },
        volumeText = if (s.conditionsEditable()) ResultsActions.VOLUME_GO else ResultsActions.VOLUME_NEW_SESSION,
        onSide = { i -> s.resultsSide = i; s.render() }, onFitCurve = { s.fitACurve() }, onLimits = { lim -> s.saveSessionLimits(lim) },
        // no menu while a step runs: its actions would only answer "wait" (the Measure list hides its own the same way)
        onSpotMenu = if (s.ui.busy || s.previewBusy) null else { id -> s.measureTab.openSpotMenu(id) })

    private fun streamNotes(): List<Pair<Tone, String>> = with(s) {
        buildList {
            val r = engine?.streamCheck
            if (r != null) {
                if (r.verdict == StreamVerdict.UNVERIFIED) add(Tone.WARN to "Stream check UNVERIFIED: what Music Assistant does to the test sound could not be seen, so this result is not confirmed to be free of normalization or a wrong DSP plan. (${r.line()})")
                else add((if (r.verdict == StreamVerdict.OK) Tone.INFO else Tone.WARN) to "Stream check: ${r.line()}")
            }
            if (engine?.measureAnyway != null) add(Tone.WARN to "Measured anyway: you chose to go on although Music Assistant did not report how it processed the test sound, so $speaker's EQ may not have been in the path. Treat this result as unconfirmed.")
            session?.measureAnyway?.takeIf { engine == null }?.let { add(Tone.WARN to "Measured anyway: Music Assistant did not confirm its processing ($it).") }
            session?.olderFormatNote?.let { add(Tone.INFO to it) }
            session?.otherEqNote?.let { add(Tone.INFO to it) }
        }
    }

    /** The Results of the session (null: no spot yet). */
    fun state(): ResultsState? = with(s) {
        val ses = session ?: return null
        if (ses.positions.isEmpty()) return null
        if (ses.channelMode == ChannelMode.INDIVIDUAL) return sideState(ses)
        val st = ses.settings
        val used = ses.usedPositions()
        val key = used.map { it.spotId }
        if (combinedFor != key) {
            combinedFor = key; combined = null; combineError = null
            if (used.size >= 2) runCatching { SessionMath.combine(used, st, cal) }
                .onFailure { log.error("Combining the spots", it); combineError = PlainError.say(it).plain }
                .getOrNull()?.let { combined = it }
        }
        val comp = ses.compressionCheck ?: ses.positions.firstNotNullOfOrNull { p -> p.compression?.let { c -> CompressionCheck(c, p.quietSweep, p.repeatSweep) } }
        val choice = compressionChoice ?: ses.events.lastOrNull { it.type == SavedSession.EVENT_COMPRESSION }?.detail
        val top = if (ses.channelMode == ChannelMode.COMBINED && app.roomeq.android.ma.PlayerChannels.isStereo(ses.outputChannels) && (ses.outputChannels != null || ses.speakerLayout != null))
            listOf(Triple(Tone.INFO, "Both sides played together", app.roomeq.android.engine.COMBINED_RESULTS_NOTE.removePrefix("Combined: both sides played together. "))) else emptyList()
        ResultsState(ses.positions, st, SessionMath.rangeHz(cal), speaker, combined, combineError, comp, choice, streamNotes() + splNotes(), topNotes = top + driftTop(), spl = splScale(),
            fitRangeHz = fitRangeOf(ses.usedPositions()), target = targetOf(ses), excluded = excludedOf(ses.positions), compressionNote = compressionNote(ses))
    }

    private fun excludedOf(ps: List<app.roomeq.android.engine.PositionResult>): Set<Int> = ps.indices.filter { ps[it].leftOut }.toSet()

    /** The compression check belongs to the first spot measured: what to say once that spot is left out or deleted. */
    private fun compressionNote(ses: SavedSession): String? {
        if (ses.compressionCheckDeleted && ses.compressionCheck == null && ses.compressionBySide.isEmpty() && ses.positions.none { it.compression != null })
            return "The check was made with the first spot, which was deleted."
        val holder = ses.positions.firstOrNull { it.compression != null } ?: return null
        if (!holder.leftOut) return null
        val name = if (app.roomeq.android.engine.SpotNames.isMain(holder.name)) "the main spot" else app.roomeq.android.engine.SpotNames.plain(holder.name)
        return "Compression was checked with $name, which is left out of the curve. The check still applies: it is about the speaker at this volume."
    }

    /**
     * The fit range of the session (Hz), as the fit works it out: the mic calibration's range, the high-pass, and the measured roll-off of the main
     * spot (the first spot when there is none). Null without settings or spots.
     */
    private fun fitRangeOf(ps: List<app.roomeq.android.engine.PositionResult>): Pair<Double, Double>? = with(s) {
        val st = session?.settings ?: return@with null
        val m = ps.firstOrNull { it.isMlp } ?: ps.firstOrNull() ?: return@with null
        runCatching { SessionMath.effectiveRange(cal, st.highPass, m.response.freqHz, m.response.levelDb) }.getOrNull()?.let { it.lowHz to it.highHz }
    }

    /** The target of the session's latest fitted curve, as that fit aligned it to the measurement (null: no curve fitted in this run of the screen). */
    private fun targetOf(ses: SavedSession): Pair<DoubleArray, DoubleArray>? = ses.fits.asReversed().firstNotNullOfOrNull { f -> s.outcomes[f.id] }?.let { o -> o.freqHz to o.targetDb }

    /** How the dB SPL numbers were made, as a note in the full quality table. */
    private fun splNotes(): List<Pair<Tone, String>> = s.splScale()?.let { listOf(Tone.INFO to it.methodLine()) } ?: emptyList()
    private fun driftTop(): List<Triple<Tone, String, String>> = if (s.splScale() == null) emptyList() else s.shownDriftNote()?.let { listOf(Triple(Tone.WARN, "Mic gain", "$it The room noise differs from earlier sessions of this mic by more than ${Fmt.withUnit("6", "dB")}.")) } ?: emptyList()

    /** Individual: the Results of one side (Left / Right chips), or Both (the two averaged responses overlaid). */
    private fun sideState(ses: SavedSession): ResultsState = with(s) {
        val st = ses.settings
        val side = if (resultsSide == 1) Side.R else Side.L
        fun combinedOf(sd: Side): CombineResult? {
            val ps = ses.usedPositions(sd)
            val key = ps.map { it.spotId }
            combinedBySide[sd]?.takeIf { it.first == key }?.let { return it.second }
            val c = if (ps.size >= 2) runCatching { SessionMath.combine(ps, st, cal) }.onFailure { log.error("Combining the ${sd.word.lowercase()} spots", it) }.getOrNull() else null
            combinedBySide[sd] = key to c
            return c
        }
        val ps = ses.positionsOf(side)
        val choice = compressionChoice ?: ses.events.lastOrNull { it.type == SavedSession.EVENT_COMPRESSION }?.detail
        fun compOf(sd: Side) = ses.compressionOf(sd) ?: ses.positionsOf(sd).firstNotNullOfOrNull { p -> p.compression?.let { c -> CompressionCheck(c, p.quietSweep, p.repeatSweep) } }
        val comp = compOf(side)
        // each side's own spots, for the Needs attention block: a problem on the side whose chip is not selected is listed too, named by its side
        val sideStates = Side.entries.map { sd ->
            sd.word to ResultsState(ses.positionsOf(sd), st, SessionMath.rangeHz(cal), speaker, combinedOf(sd), null, compOf(sd), choice, emptyList(), sideChips = true, sideSel = if (sd == Side.R) 1 else 0, sideName = sd.word, spl = splScale(), excluded = excludedOf(ses.positionsOf(sd)))
        }
        val top = listOfNotNull(ses.sideLevelDifference()?.let { d -> Triple(Tone.INFO, "Level difference", d.text()) },
            ses.sideCheck?.text()?.takeIf { fromSaved || sideCheckAck }?.let { Triple(Tone.WARN, "Side check", it) })
        val both = if (resultsSide != 2) emptyList() else Side.entries.mapNotNull { sd ->
            val c = combinedOf(sd); val one = ses.usedPositions(sd).singleOrNull()
            val (f, db) = when { c != null -> c.freqHz to c.levelDb; one != null -> one.response.freqHz to one.response.levelDb; else -> return@mapNotNull null }
            ChartKitMore.side(Tokens.of(s), sd == Side.L, sd.word, f, SessionMath.smoother.smooth(f, db))
        }
        ResultsState(ps, st, SessionMath.rangeHz(cal), speaker, combinedOf(side), null, comp, choice, streamNotes() + splNotes(), sideChips = true, sideSel = resultsSide, topNotes = top + driftTop(), both = both,
            sideRange = sideRange(ses, ::combinedOf), sideName = side.word, spl = splScale(), sideStates = sideStates, fitRangeHz = fitRangeOf(ses.usedPositions()), excluded = excludedOf(ps), compressionNote = compressionNote(ses))
    }

    /**
     * The level axis of the Left, Right and Both charts: it holds every spot (smoothed), every spot's noise floor and each side's combined
     * response of BOTH sides, so switching the side chip never changes the scale and the two sides are compared by eye. Kept until a spot is added or replaced.
     */
    private fun sideRange(ses: SavedSession, combinedOf: (Side) -> CombineResult?): ChartRange.Range? {
        val key = Side.entries.flatMap { sd -> ses.positionsOf(sd).map { System.identityHashCode(it) } + listOf(-1) }
        sideRangeCache?.takeIf { it.first == key }?.let { return it.second }
        val r = SideRange.of(Side.entries.flatMap { ses.positionsOf(it) }, Side.entries.map { combinedOf(it) }) ?: return null
        sideRangeCache = key to r
        return r
    }
}
