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

/*
 * The Results tab of a session (redesign 2026-12, mockup screens 7-8): it builds the [ResultsState] of the session (the spots combined once per
 * spot count, Left / Right / Both for an Individual pair, the session-level notes) and draws it with [ResultsScreen], with "Fit a curve" as the
 * forward action. Disabled in the bar until the first spot is kept.
 */
class ResultsTab(private val s: SessionActivity) {
    private val combinedBySide = HashMap<Side, Pair<Int, CombineResult?>>()
    private var combined: CombineResult? = null
    private var combineError: String? = null
    private var combinedFor: Int = -1
    private var sideRangeCache: Pair<List<Int>, ChartRange.Range>? = null

    /** A spot was added, removed or replaced (or another session was opened): the combined responses are made again on the next draw. */
    fun invalidate() { combinedFor = -1; combinedBySide.clear() }

    /** Draws the tab: the results of [rs] (from [state]) with the "Fit a curve" footer, or a line when nothing is measured yet. */
    fun bind(rs: ResultsState?) {
        val ui = s.ui; val shell = s.shellView
        if (rs == null) { ui.reset(); ui.caption("Nothing measured yet. Measure the first spot on the Measure tab."); shell.footer(); return }
        val acts = actions()
        s.results.bind(rs, acts)
        shell.footer(shell.footerButton("Fit a curve") { acts.onFitCurve?.invoke() }.apply { tag = "fit-a-curve"; isEnabled = !(ui.busy || s.previewBusy) })
    }

    /** The volume button of Results: the volume control while the conditions can still be set; once a spot is kept the volume is fixed for the session, so it starts a new session instead. */
    fun actions() = ResultsActions(
        onVolume = if (s.conditionsEditable()) { { s.showScreen("measure") } } else { { s.startNewSession() } },
        volumeText = if (s.conditionsEditable()) ResultsActions.VOLUME_GO else ResultsActions.VOLUME_NEW_SESSION,
        onSide = { i -> s.resultsSide = i; s.render() }, onFitCurve = { s.fitACurve() })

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
        if (combinedFor != ses.positions.size) {
            combinedFor = ses.positions.size; combined = null; combineError = null
            if (ses.positions.size >= 2) runCatching { SessionMath.combine(ses.positions, st, cal) }
                .onFailure { log.error("Combining the spots", it); combineError = PlainError.say(it).plain }
                .getOrNull()?.let { combined = it }
        }
        val comp = ses.compressionCheck ?: ses.positions.firstNotNullOfOrNull { p -> p.compression?.let { c -> CompressionCheck(c, p.quietSweep, p.repeatSweep) } }
        val choice = compressionChoice ?: ses.events.lastOrNull { it.type == SavedSession.EVENT_COMPRESSION }?.detail
        val top = if (ses.channelMode == ChannelMode.COMBINED && app.roomeq.android.ma.PlayerChannels.isStereo(ses.outputChannels) && (ses.outputChannels != null || ses.speakerLayout != null))
            listOf(Triple(Tone.INFO, "Both sides played together", app.roomeq.android.engine.COMBINED_RESULTS_NOTE.removePrefix("Combined: both sides played together. "))) else emptyList()
        ResultsState(ses.positions, st, SessionMath.rangeHz(cal), speaker, combined, combineError, comp, choice, streamNotes() + splNotes(), topNotes = top + driftTop(), spl = splScale())
    }

    /** How the dB SPL numbers were made, as a note in the full quality table. */
    private fun splNotes(): List<Pair<Tone, String>> = s.splScale()?.let { listOf(Tone.INFO to it.methodLine()) } ?: emptyList()
    private fun driftTop(): List<Triple<Tone, String, String>> = if (s.splScale() == null) emptyList() else s.shownDriftNote()?.let { listOf(Triple(Tone.WARN, "Mic gain", "$it The room noise differs from earlier sessions of this mic by more than ${Fmt.withUnit("6", "dB")}.")) } ?: emptyList()

    /** Individual: the Results of one side (Left / Right chips), or Both (the two averaged responses overlaid). */
    private fun sideState(ses: SavedSession): ResultsState = with(s) {
        val st = ses.settings
        val side = if (resultsSide == 1) Side.R else Side.L
        fun combinedOf(sd: Side): CombineResult? {
            val ps = ses.positionsOf(sd)
            combinedBySide[sd]?.takeIf { it.first == ps.size }?.let { return it.second }
            val c = if (ps.size >= 2) runCatching { SessionMath.combine(ps, st, cal) }.onFailure { log.error("Combining the ${sd.word.lowercase()} spots", it) }.getOrNull() else null
            combinedBySide[sd] = ps.size to c
            return c
        }
        val ps = ses.positionsOf(side)
        val choice = compressionChoice ?: ses.events.lastOrNull { it.type == SavedSession.EVENT_COMPRESSION }?.detail
        fun compOf(sd: Side) = ses.compressionOf(sd) ?: ses.positionsOf(sd).firstNotNullOfOrNull { p -> p.compression?.let { c -> CompressionCheck(c, p.quietSweep, p.repeatSweep) } }
        val comp = compOf(side)
        // each side's own spots, for the Needs attention block: a problem on the side whose chip is not selected is listed too, named by its side
        val sideStates = Side.entries.map { sd ->
            sd.word to ResultsState(ses.positionsOf(sd), st, SessionMath.rangeHz(cal), speaker, combinedOf(sd), null, compOf(sd), choice, emptyList(), sideChips = true, sideSel = if (sd == Side.R) 1 else 0, sideName = sd.word, spl = splScale())
        }
        val top = listOfNotNull(ses.sideLevelDifference()?.let { d -> Triple(Tone.INFO, "Level difference", d.text()) },
            ses.sideCheck?.text()?.takeIf { fromSaved || sideCheckAck }?.let { Triple(Tone.WARN, "Side check", it) })
        val both = if (resultsSide != 2) emptyList() else Side.entries.mapNotNull { sd ->
            val c = combinedOf(sd); val one = ses.positionsOf(sd).singleOrNull()
            val (f, db) = when { c != null -> c.freqHz to c.levelDb; one != null -> one.response.freqHz to one.response.levelDb; else -> return@mapNotNull null }
            CurveView.Series(sd.word, f, SessionMath.smoother.smooth(f, db), ui.pal.side(sd), 2.5f)
        }
        ResultsState(ps, st, SessionMath.rangeHz(cal), speaker, combinedOf(side), null, comp, choice, streamNotes() + splNotes(), sideChips = true, sideSel = resultsSide, topNotes = top + driftTop(), both = both,
            sideRange = sideRange(ses, ::combinedOf), sideName = side.word, spl = splScale(), sideStates = sideStates)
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
