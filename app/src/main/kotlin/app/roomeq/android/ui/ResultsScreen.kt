package app.roomeq.android.ui

import android.app.Activity
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.SplScale
import app.roomeq.android.core.analysis.CombinePositions
import app.roomeq.android.core.analysis.CombineResult
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.core.analysis.Distortion
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.SnrCheck
import app.roomeq.android.core.analysis.SweepFlag
import app.roomeq.android.engine.CompressionCheck
import app.roomeq.android.engine.HighPassRules
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SpotQuality
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.ChartKit
import app.roomeq.android.ui.kit.ChartKitMore
import app.roomeq.android.ui.kit.ChipRow
import app.roomeq.android.ui.kit.FactGrid
import app.roomeq.android.ui.kit.FilterChip
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.LeadState
import app.roomeq.android.ui.kit.ListGroup
import app.roomeq.android.ui.kit.OkLine
import app.roomeq.android.ui.kit.SectionLabel
import app.roomeq.android.ui.kit.SegmentedControl
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.Trailing
import app.roomeq.android.ui.kit.ValueRow
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/*
 * Results screen (redesign 2026-12, mockup screens 7 and 8), built with the kit: problems first ("N things to look at", one sentence each with
 * what it means for the fit; the green line of passed checks), a segmented control (Response / Noise / Distortion / Compression), chips above
 * the chart that are also its legend (Average, Spots, Target on Response; the spots on Noise and Distortion; Left / Right / Both for an
 * Individual pair, one shared level axis; none on Compression: the check is one result for the whole session), ONE chart with the outside of
 * the fit range (or of the judged range) hatched, then the numbers under it and the full quality table. Plain view builder: no Activity logic,
 * no Music Assistant. Build a [ResultsState] and [ResultsActions], call [ResultsScreen.bind]; taps on tabs and chips redraw by themselves.
 */

/**
 * What the Results screen shows. [positions] are the kept spots in order (an index into this list is the "spot index" everywhere on this
 * screen); [settings] drive the quality checks (null = only the spots' own warnings); [rangeHz] is the mic calibration's range; [speaker] is
 * the speaker's name (used in the volume advice); [combined]/[combineError] the combine of the spots (null when there are fewer than two
 * or it failed); [compression] the session-level check (null = never made); [compressionChoice] what the user chose after a flagged
 * check (any text containing "keep" or "kept", e.g. "kept anyway", adds a "kept anyway" note); [notes] extra notes (stream-check notes,
 * "measured with EQ on" ...) shown only in the full quality table; [excluded] the 0-based indexes of spots the user left out of the combine.
 */
class ResultsState(
    val positions: List<PositionResult>,
    val settings: SessionSettings?,
    val rangeHz: Pair<Double, Double>,
    val speaker: String,
    val combined: CombineResult?,
    val combineError: String?,
    val compression: CompressionCheck?,
    val compressionChoice: String?,
    val notes: List<Pair<Tone, String>>,
    val excluded: Set<Int> = emptySet(),
    /** Individual: the side chips Left | Right | Both and the one selected (0, 1, 2). */
    val sideChips: Boolean = false,
    val sideSel: Int = 0,
    /** Facts shown at the top of Response and Noise (tone, title, line): the level difference, the Combined note. */
    val topNotes: List<Triple<Tone, String, String>> = emptyList(),
    /** Both: the left and right averaged responses, overlaid on the Response chart. */
    val both: List<CurveView.Series> = emptyList(),
    /** Individual: the level axis that holds both sides' responses (every spot, noise floor and combined line of each), so Left, Right and Both are drawn on one scale. Null: each chart fits its own data. */
    val sideRange: ChartRange.Range? = null,
    /** Individual: "Left" / "Right", named in the chart captions. */
    val sideName: String? = null,
    /** How to turn dBFS into dB SPL (an estimate from the mic file's Sens Factor, or a meter calibration); null: dBFS only. */
    val spl: SplScale? = null,
    /**
     * Individual stereo: each side's own state (name, Left then Right), so the things to look at cover both sides whichever chip is selected and name the side of each item.
     * Empty (Combined, or one speaker): the block reads this state's own spots.
     */
    val sideStates: List<Pair<String, ResultsState>> = emptyList(),
    /** The fit range (Hz): the mic calibration's range, the high-pass and the measured roll-off (null: [rangeHz] with the high-pass). */
    val fitRangeHz: Pair<Double, Double>? = null,
    /** A target to show on the Response chart (frequencies, level aligned to the measurement) from a curve of this session; null: no Target chip. */
    val target: Pair<DoubleArray, DoubleArray>? = null,
    /** What to say about the compression check when its spot was left out or deleted; null: nothing. */
    val compressionNote: String? = null,
)

/**
 * Taps the screen reports. [onVolume] != null puts a button under volume advice (null = no button); [volumeText] is its label: "Go to the volume control" while the
 * session's conditions can still be changed, and what the host does instead once a spot is kept (the volume is then a fixed fact of the session: a new session at
 * another volume). [onFitCurve]: the "Fit a curve" button (the host draws it in the shell's bar). [onLimits]: Save in the Distortion limits sheet; the host makes
 * them the session's own limits, stores them and redraws. It throws IllegalArgumentException or IllegalStateException, with the reason in words, when it refuses
 * them (nothing is saved then). Null: the sheet only shows the limits.
 */
class ResultsActions(
    val onVolume: (() -> Unit)? = null, val onSide: ((Int) -> Unit)? = null, val onFitCurve: (() -> Unit)? = null, val volumeText: String = VOLUME_GO,
    val onLimits: ((DistortionDefaults) -> Unit)? = null,
    /** The ⋯ menu of a spot (leave out of the curve, delete), by its number in the session; null: the spot has none. */
    val onSpotMenu: ((spotId: Int) -> Unit)? = null,
) {
    companion object {
        const val VOLUME_GO = "Go to the volume control"
        /** The host's label once a spot is kept; the screen says it in the finding's direction ([VOLUME_NEW_SESSION_UP], [VOLUME_NEW_SESSION_OTHER]). */
        const val VOLUME_NEW_SESSION = "New session at a lower volume"
        const val VOLUME_NEW_SESSION_UP = "New session at a higher volume"
        const val VOLUME_NEW_SESSION_OTHER = "New session at another volume"
    }
}

/**
 * The Results screen, built into [ui] by [bind]. [tab] (0 Response, 1 Noise, 2 Distortion, 3 Compression) and [spot] (0 = all spots,
 * 1..n = that spot) are public and may be set before [bind] (e.g. restored); [openSpot] jumps to a spot and tab. Tags: "tab-0..3" (the
 * segments), "chip-0..n" (spot chips on Noise and Distortion; chip-0 is "All spots"), "series-average" / "series-spots" / "series-target" (the
 * Response chips), "side-0..2", "find-N" (findings), "quality-table" (the sheet row), "dist-limits" (the Limits row), "go-volume", and
 * the things to look at above the segments: "attention-box-0", "attention-title", "attention-item-N" (tap: its tab or spot),
 * "attention-volume-N" (the volume button), "ok-line".
 */
class ResultsScreen(private val a: Activity, private val ui: Ui) {
    var tab = 0
    var spot = 0
    /** The Response chips (series shown): the average, the single spots, the target. */
    var showAverage = true
    var showSpots = true
    var showTarget = false
    /** The open (or last opened) full quality table or distortion limits sheet. */
    var sheet: BottomSheetView? = null
        private set

    private val pal = ui.pal
    private val k: Tokens.Scheme get() = Tokens.of(a)
    private var st: ResultsState? = null
    private var act: ResultsActions = ResultsActions()
    private var reports: List<SpotQuality.Report?> = emptyList()
    private var ranges: List<List<SpotQuality.QualityRange>> = emptyList()

    private data class F(
        val tone: Tone, val title: String, val detail: String?, val short: String = "",
        val spots: List<Int> = emptyList(), val goTab: Int? = null, val volume: Boolean = false,
        /** The fix is to turn the volume down, so the attention card offers the volume button (the Noise tab does not: its volume finding is [volume]). */
        val volumeFix: Boolean = false,
        /** Which way the volume fix goes: -1 down (also compression), +1 up, 0 not said. Names the new-session button. */
        val dir: Int = -1,
        /** Things to look at only: the side chip (0 Left, 1 Right) the finding belongs to in an Individual session, and where a tap goes (tab, spot to select or -1). */
        val side: Int? = null, val go: Pair<Int, Int>? = null,
    )

    /** Shows [state] (clears the column first). Keeps [state] and [actions] for the redraws a tap causes. */
    fun bind(state: ResultsState, actions: ResultsActions = ResultsActions()) { setState(state, actions); draw() }

    /** Takes [state] without drawing (the Measure screen and the bar badges ask [verdict] / [badge] while another screen is shown). */
    fun setState(state: ResultsState, actions: ResultsActions = ResultsActions()) {
        act = actions; attentionCache = null; sideAxes.clear()
        load(state)
    }

    private fun load(state: ResultsState) {
        st = state
        val s = state.settings
        reports = if (s != null) state.positions.map { SpotQuality.report(it, s, state.rangeHz, state.speaker) } else emptyList()
        ranges = if (s != null) state.positions.map { SpotQuality.ranges(it, s.distortionLimits, s.highPass) } else emptyList()
    }

    private var attentionCache: List<F>? = null

    /** Selects spot [index0] (0-based) and [tab] (default Noise): a tap on a spot of the Measure screen. */
    fun openSpot(index0: Int, tab: Int = 1) {
        val n = st?.positions?.size ?: Int.MAX_VALUE
        spot = (index0 + 1).coerceIn(1, max(1, n)); this.tab = tab.coerceIn(0, 3)
        draw()
    }

    /** The badge of the Results bar button: "!" in WARN when any spot (or the combine or the compression check) has a warning, "✓" in OK when all is clean; null without spots. */
    fun badge(): Pair<String, Tone>? {
        val s = st ?: return null
        if (s.positions.isEmpty()) return null
        if (s.combineError != null) return "!" to Tone.ERROR
        val bad = used().any { verdict(it).first != Tone.OK } ||
            s.combined?.let { it.remeasureMlp || it.warnings.isNotEmpty() } == true ||
            s.compression?.result?.status.let { it == CompressionStatus.COMPRESSES || it == CompressionStatus.NOT_RELIABLE }
        return if (bad) "!" to Tone.WARN else "✓" to Tone.OK
    }

    /** The one-line verdict of spot [positionIndex] for the Measure screen: "OK" in OK, or its worst problems ("SNR low 22 to 26 Hz") in WARN. */
    fun verdict(positionIndex: Int): Pair<Tone, String> {
        val s = st ?: return Tone.NEUTRAL to ""
        if (positionIndex !in s.positions.indices) return Tone.NEUTRAL to ""
        val bad = findings(listOf(positionIndex)).filter { it.tone == Tone.WARN || it.tone == Tone.ERROR }
        if (bad.isEmpty()) return Tone.OK to "OK"
        val shown = bad.take(2).joinToString(" · ") { it.short }
        return Tone.WARN to (shown + if (bad.size > 2) " · +${bad.size - 2}" else "")
    }

    /**
     * Spot [i] for the Measure list: its verdict, the line of numbers ("Lowest SNR 37.4 dB · H2 up to 3.7 % at 90 Hz (limit 3 %)") and, on the
     * spot the compression check was measured with, the compression line ("Compression: none (worst 0.3 dB at 76 Hz)"; once per session).
     */
    fun spotSummary(i: Int): Triple<Tone, String, String?> {
        val s = st ?: return Triple(Tone.NEUTRAL, "", null)
        val p = s.positions.getOrNull(i) ?: return Triple(Tone.NEUTRAL, "", null)
        val v = verdict(i)
        val r = reports.getOrNull(i)
        val parts = ArrayList<String>()
        // with a low-SNR finding the row gives that finding's own lowest: the finding looks below the judged range (down to the roll-off
        // or the high-pass), so the judged range's lowest next to "SNR low 20 Hz" would read as a contradiction
        val low = snrFindingLowest(i) ?: lowestSnr(i)
        low?.let { (db, hz) -> parts += "Lowest SNR ${snrU(db)}" + if (hz.isFinite()) " at ${Fmt.hzU(hz)}" else "" }
        val worst = r?.distortionWarnings?.maxByOrNull { it.maxPct / it.limitPct }
        parts += when {
            p.distortion == null -> if (p.mode == MeasureMode.MOVING_MIC) "distortion not measured (pink noise)" else "distortion not measured"
            worst != null -> "H${worst.k} up to ${Fmt.pctU(worst.maxPct)} at ${Fmt.hzU(worst.atHz)} (limit ${Fmt.pctU(worst.limitPct)})"
            else -> "distortion within limits"
        }
        // a problem the numbers do not show (the volume, clipping, sweeps that disagree, the timing reference) is named after them;
        // the SNR and distortion findings are left out when the numbers already show them
        if (v.first != Tone.OK) {
            val snrShown = (low?.first ?: 99.0) < SnrCheck.WARN_DB
            val rest = findings(listOf(i)).filter { f ->
                (f.tone == Tone.WARN || f.tone == Tone.ERROR) && !(snrShown && isSnrFinding(f)) && !(worst != null && f.title == DIST_TITLE)
            }
            if (rest.isNotEmpty()) parts += rest.take(2).joinToString(" \u00B7 ") { it.short } + if (rest.size > 2) " \u00B7 +${rest.size - 2}" else ""
        }
        val comp = if (p.compression == null) null else s.compression?.result?.let { c -> compressionLine(c) }
        return Triple(v.first, parts.joinToString(" · "), comp)
    }

    /** "Compression: none (worst 0.3 dB at 76 Hz)" and its other outcomes, for the spot the check was measured with. */
    private fun compressionLine(c: CompressionResult): String = when (c.status) {
        CompressionStatus.OK -> "Compression: none" + (if (c.maxAbsDb > 0.0 && c.atHz.isFinite()) " (worst ${Fmt.dbU(c.maxAbsDb)} at ${Fmt.hzU(c.atHz)})" else "")
        CompressionStatus.COMPRESSES -> "Compression: found, ${Fmt.dbU(c.maxAbsDb)} at ${Fmt.hzU(c.atHz)}"
        CompressionStatus.NOT_RELIABLE -> "Compression: not reliable"
        CompressionStatus.NOT_JUDGED -> "Compression: not judged"
        CompressionStatus.SKIPPED -> "Compression: skipped"
    }

    /** The lowest SNR of spot [i] inside its judged range (else the fit range) and where it is; null without an SNR. */
    private fun lowestSnr(i: Int): Pair<Double, Double>? {
        val s = st ?: return null
        val p = s.positions.getOrNull(i) ?: return null
        val snr = p.response.snrDb ?: return null
        val r = reports.getOrNull(i)
        val lo = r?.judgedLoHz?.takeIf { it.isFinite() } ?: fitRange().first
        val hi = r?.judgedHiHz?.takeIf { it.isFinite() } ?: fitRange().second
        return SnrCheck.lowest(p.response.freqHz, snr, lo, hi)
    }

    /**
     * The lowest SNR of spot [i] inside its low-SNR ranges (the ranges the "Low SNR" finding is built from) and where it is; null when the
     * spot has none. The same figure the finding gives as its lowest.
     */
    private fun snrFindingLowest(i: Int): Pair<Double, Double>? {
        val p = st?.positions?.getOrNull(i) ?: return null
        val snr = p.response.snrDb ?: return null
        return ranges.getOrNull(i)?.filter { it.isSnr }?.mapNotNull { SnrCheck.lowest(p.response.freqHz, snr, it.loHz, it.hiHz) }?.minByOrNull { it.first }
    }

    /** The finding [f] is the low-SNR one ("Low SNR at …" or "Very low SNR at …"). */
    private fun isSnrFinding(f: F): Boolean = f.title.substringAfter(": ").let { it.startsWith("Low SNR") || it.startsWith("Very low SNR") }

    /** The title of the distortion finding (a warning of at least 1/3 octave). */
    private val DIST_TITLE = "Distortion over its limit"

    /** The volume hint of the session for the Measure tab (the volume advice of the spot that needs the biggest change); null when the volume is fine. */
    fun volumeHint(): String? {
        val s = st ?: return null
        if (s.positions.isEmpty()) return null
        return findings(used()).firstOrNull { it.volume }?.detail?.substringBefore("\n")
    }

    /** The fit range (Hz): given by the host, else the calibration's range raised to the high-pass. */
    private fun fitRange(): Pair<Double, Double> {
        val s = st!!
        s.fitRangeHz?.let { return it }
        val hp = s.settings?.highPass?.frequencyHz ?: 0.0
        return max(s.rangeHz.first, hp) to s.rangeHz.second
    }

    // ------------------------------------------------------------------------------------------------------------------ drawing

    private val tabNames = listOf("Response", "Noise", "Distortion", "Compression")
    private val H2_NAME = "2nd harmonic"

    /** "Main spot" for the main spot, else the spot's own name ("Spot 2"). */
    private fun label(i: Int) = st!!.positions[i].name.let { n -> if (app.roomeq.android.engine.SpotNames.isMain(n)) "Main spot" else app.roomeq.android.engine.SpotNames.plain(n) }
    /** The spots that count: all but the ones left out. */
    private fun used(): List<Int> {
        val s = st!!
        return s.positions.indices.filter { it !in s.excluded }.ifEmpty { s.positions.indices.toList() }
    }
    private fun usedPositions(): List<PositionResult> = used().map { st!!.positions[it] }
    private fun sel(): List<Int> { val n = st!!.positions.size; return if (spot in 1..n) listOf(spot - 1) else used() }
    private fun who(ix: List<Int>): String {
        val n = st!!.positions.size
        return if (n > 1 && ix.size > 1 && ix.toSet() == used().toSet()) "All spots" else ResultsView.groupName(ix.map { app.roomeq.android.engine.SpotNames.plain(st!!.positions[it].name) })
    }

    private fun draw() {
        val s = st ?: return
        val n = s.positions.size
        if (spot > n) spot = 0
        ui.reset()
        val attn = attention()
        if (attn.isNotEmpty()) attentionBlock(attn)
        okLine()?.let { ui.add(OkLine(a, it).apply { tag = "ok-line" }, top = if (attn.isEmpty()) 0 else 6) }
        if (s.excluded.isNotEmpty()) caption("${used().size} of $n spots used").tag = "used-count"
        val seg = SegmentedControl(a, tabNames, tab) { tab = it; draw() }
        for (i in 0 until seg.childCount) seg.getChildAt(i).tag = "tab-$i"
        ui.add(seg, top = 6)
        if (s.sideChips) sideChips(s)
        if (s.sideChips && s.sideSel == 2) {
            if (tab == 0) {
                val g = chart("Level (dB)")
                g.series = s.both; g.yRange = s.sideRange?.let { ChartRange.shared(it, ChartRange.of(s.both)) }; g.emptyText = "Measure a spot to see its response."
                g.fitRange = fitRange(); g.showLegend = false
                caption("Left and right, each the average of its spots. Choose Left or Right for the spots, the noise and the usable range. Hatched: outside the fit range.")
            } else caption("Choose Left or Right to see that side's ${tabNames[tab].lowercase()}.")
            return
        }
        if (n == 0 && tab != 3) { caption("No spots yet. Measure the first spot on the Measure tab."); return }
        if (s.topNotes.isNotEmpty() && (tab == 0 || tab == 1)) topNotes(s)
        when (tab) { 0 -> response(); 1 -> noise(); 2 -> distortion(); else -> compression() }
    }

    private fun caption(t: String): TextView = ui.add(Kit.text(a, t, Tokens.Type.VALUE, k.muted), top = 8)

    /** A kit chart in the column ([ChartKit.style]: no frame, units at the top, the outside of the range hatched). */
    private fun chart(yLabel: String): CurveView = ui.graph().also { ChartKit.style(it, yLabel) }

    private fun sideChips(s: ResultsState) {
        val row = ChipRow(a)
        listOf("Left", "Right", "Both").forEachIndexed { i, t ->
            // on Both the chips are the legend of the two lines: each carries its side colour
            val sw = if (s.sideSel == 2 && tab == 0 && i < 2) (if (i == 0) k.sideLeft else k.sideRight) else null
            row.add(FilterChip(a, t, i == s.sideSel, swatch = sw) { _ -> act.onSide?.invoke(i) }.apply { tag = "side-$i" })
        }
        ui.add(row, top = 4)
    }

    private fun topNotes(s: ResultsState) {
        val g = ListGroup(a)
        s.topNotes.forEachIndexed { i, (t, title, line) ->
            val warn = t == Tone.WARN || t == Tone.ERROR
            g.add(ValueRow(a, title, line, icon = if (warn) Icon.WARN else Icon.INFO, lead = if (warn) LeadState.WARN else LeadState.NEUTRAL).apply { tag = "top-note-$i" })
        }
        ui.add(g, top = 8)
    }

    /** Single-select spot chips ("All spots" first unless [withAll] is false); the selected one is [selected] (0 = all). */
    private fun spotChips(withAll: Boolean, selected: Int) {
        val s = st!!
        val row = ChipRow(a)
        if (withAll) row.add(FilterChip(a, "All spots", selected == 0) { _ -> spot = 0; draw() }.apply { tag = "chip-0" })
        for (i in s.positions.indices) row.add(FilterChip(a, label(i) + if (i in s.excluded) " (left out)" else "", selected == i + 1) { _ -> spot = i + 1; draw() }.apply { tag = "chip-${i + 1}" })
        ui.add(row, top = 4)
        val i = selected - 1
        val menu = act.onSpotMenu
        if (menu != null && i in s.positions.indices && s.positions[i].spotId != 0) {
            val g = ListGroup(a)
            val id = s.positions[i].spotId
            g.add(ValueRow(a, label(i), if (i in s.excluded) "Left out of the curve" else "Used in the curve", trailing = Trailing.Menu, onClick = { menu(id) }).apply { tag = "spot-actions" })
            ui.add(g, top = 8)
        }
    }

    // ---- things to look at (above the segments, on every tab)

    /** The red and amber findings of ALL spots (not of the chip that is selected), red first. Empty: the card is not drawn. */
    private fun attention(): List<F> {
        attentionCache?.let { return it }
        val s = st ?: return emptyList()
        fun of(state: ResultsState, side: Int?, prefix: String): List<F> {
            val keep = Triple(st, reports, ranges)
            load(state)
            try {
                if (state.positions.isEmpty()) return emptyList()
                return findings(used()).filter { it.tone == Tone.ERROR || it.tone == Tone.WARN }
                    .map { f -> f.copy(title = prefix + f.title, side = side, go = attentionTarget(f)) }
            } finally { st = keep.first; reports = keep.second; ranges = keep.third }
        }
        // Individual stereo: both sides' spots, each item named by its side (the chip selected does not hide the other side's problems)
        val all = if (s.sideStates.isNotEmpty()) s.sideStates.flatMapIndexed { i, (name, state) -> of(state, i, "$name: ") } else of(s, null, "")
        return all.sortedBy { rank(it.tone) }.also { attentionCache = it }
    }

    /** Where a tap on [f] goes as (tab, spot to select or -1); null when there is nowhere to go (the combine failed: only the row is shown). */
    private fun attentionTarget(f: F): Pair<Int, Int>? {
        val tab = f.goTab ?: if (f.spots.isNotEmpty() || f.tone == Tone.WARN) 1 else return null
        val n = st!!.positions.size
        val one = f.spots.singleOrNull()
        return tab to when { tab == 3 || n < 2 -> -1; one != null -> one + 1; else -> 0 }
    }

    /** What a finding means for the fit, in one short sentence (empty when there is nothing to add). */
    private fun meaning(f: F): String = meaningOf(if (f.side != null) f.title.substringAfter(": ") else f.title)

    /** What a finding titled [t] (without its side) means for the fit, in one short sentence; empty when there is nothing to add. */
    internal fun meaningOf(t: String): String {
        return when {
            t.startsWith("Very low SNR") -> "The fit leaves these frequencies out."
            t.startsWith("Low SNR") -> "The fit still uses these frequencies."
            t == "Sweeps disagree" -> "Only the sweeps that agree are used."
            t == "Clipping" -> "Clipped sweeps bend the response."
            t == "Timing reference not heard" -> "Those sweeps were placed by their level instead, which is less exact."
            t == DIST_TITLE || t.startsWith("Turn the volume") || t == "Volume" -> "The fit can still use these spots."
            t == "Combining the spots failed" -> "No curve can be fitted until the spots combine."
            t == "Measure the main spot again" -> "The fit gives the main spot extra weight, so measure it again first."
            t == "Compression found" -> "The response was measured where the speaker compresses; a quieter session gives a truer one."
            t == "Compression not reliable" -> "The check could not tell; the fit does not use it."
            else -> ""
        }
    }

    /** A finding's text on the card: its detail's lines as sentences (each closed with its own stop), then what it means for the fit. */
    private fun sentenceOf(f: F): String {
        val detail = f.detail?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.joinToString(" ") { l -> if (l.last() in ".!?") l else "$l." }
        return listOfNotNull(detail?.ifEmpty { null }, meaning(f).ifEmpty { null }).joinToString(" ")
    }

    /** The things to look at as (title, text after it), in the card's order: what the card shows, for tests. */
    internal fun attentionLines(): List<Pair<String, String>> = attention().map { it.title to sentenceOf(it) }

    /** One amber card: "N things to look at", then one row per finding (its name in bold, what it is, what it means for the fit); each taps to its tab or spot. */
    private fun attentionBlock(items: List<F>) {
        val card = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; tag = "attention-box-0"
            background = Kit.shape(k.warnContainer, a.dpF(Tokens.Radius.CARD))
            setPadding(a.dp(16), a.dp(12), a.dp(12), a.dp(10))
        }
        card.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(Kit.icon(a, Icon.WARN, k.warn, Tokens.Size.ICON_SMALL))
            addView(Kit.text(a, if (items.size == 1) "1 thing to look at" else "${items.size} things to look at", Tokens.Type.VALUE, k.warn, medium = true).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD); tag = "attention-title"; if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = a.dp(8) })
        })
        var volumeButton = false   // the same fix for the volume advice and for compression: one button, on the first of them
        items.forEachIndexed { i, f ->
            val go = f.go
            val body = AttentionCard.boldLead(f.title, sentenceOf(f))
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(Tokens.Size.TOUCH); tag = "attention-item-$i"
                setPadding(0, a.dp(4), 0, a.dp(4))
                if (go != null) {
                    isClickable = true; isFocusable = true; background = Kit.ripple(null)
                    setOnClickListener {
                        val (t, sp) = go
                        if (sp >= 0) spot = sp
                        tab = t
                        // an item of the other side: that side's chip is chosen (the host redraws with its state); else just this screen
                        if (f.side != null && f.side != st?.sideSel) { if (sp < 0) spot = 0; act.onSide?.invoke(f.side) } else draw()
                    }
                }
            }
            row.addView(Kit.text(a, body, Tokens.Type.BODY, k.ink).apply { tag = "attention-text-$i" }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (go != null) row.addView(Kit.icon(a, Icon.CHEVRON, k.warn, Tokens.Size.ICON_SMALL), LinearLayout.LayoutParams(a.dp(18), a.dp(18)).apply { marginStart = a.dp(8) })
            card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(if (i == 0) 4 else 2) })
            val fix = act.onVolume
            if ((f.volume || f.volumeFix) && fix != null && !volumeButton) {
                card.addView(KitButton(a, volumeLabel(f), KitButton.Kind.OUTLINE, small = true, onColor = k.ink).apply { tag = "attention-volume-$i"; setOnClickListener { fix() } },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(2) })
                volumeButton = true
            }
        }
        ui.add(card, top = 0)
    }

    /** The passed checks in one green line ("No compression · lowest SNR 35.2 dB at 30 Hz · no clipping"); null when none passed. */
    private fun okLine(): String? {
        val s = st ?: return null
        if (s.positions.isEmpty()) return null
        val parts = ArrayList<String>()
        if (s.compression?.result?.status == CompressionStatus.OK) parts += "No compression"
        // the SNR passes only when no low-SNR finding is listed above (the finding looks at another window than the judged range, so its number would contradict this one)
        val snrFinding = attention().any { isSnrFinding(it) }
        val lows = used().mapNotNull { lowestSnr(it) }
        if (!snrFinding) lows.minByOrNull { it.first }?.takeIf { it.first >= SnrCheck.WARN_DB }?.let { (db, hz) -> parts += "lowest SNR ${snrU(db)} at ${Fmt.hzU(hz)}" }
        if (usedPositions().all { it.clippedSamples == 0 }) parts += "no clipping"
        // nor "distortion within limits" next to a finding that names a harmonic over its limit (the volume advice can, from the headroom)
        val distFinding = attention().any { f -> f.title.substringAfter(": ") == DIST_TITLE || f.detail?.contains("over its limit") == true }
        if (!distFinding && s.settings != null && usedPositions().any { it.distortion != null } && used().all { reports.getOrNull(it)?.distortionWarnings.isNullOrEmpty() }) parts += "distortion within limits"
        if (parts.isEmpty()) return null
        return parts.joinToString(" \u00B7 ").replaceFirstChar { it.uppercase() }
    }

    /** The numbers under a chart (two columns). */
    private fun facts(list: List<Pair<String, String>>, tag: String) {
        if (list.isEmpty()) return
        ui.add(FactGrid(a, list).apply { this.tag = tag }, top = 10)
    }

    /** "Full quality table" as a row that opens the sheet. */
    private fun qualityRow() {
        val g = ListGroup(a)
        g.add(ValueRow(a, "Full quality table", "Per band and per spot: SNR, H2\u2013H5, levels", trailing = Trailing.Chevron) { showSheet(qualitySheet()) }.apply { tag = "quality-table" })
        ui.add(g, top = 12)
    }

    private fun showSheet(sh: BottomSheetView) { sh.showIn(a.findViewById<FrameLayout>(android.R.id.content)) }

    /** The findings of a tab as a list (each with its state tile; a row that leads somewhere taps there). */
    private fun findingList(items: List<F>) {
        if (items.isEmpty()) return
        val g = ListGroup(a)
        items.forEachIndexed { i, f ->
            val one = f.spots.singleOrNull()
            val goTab = f.goTab
            val tap: (() -> Unit)? = when {
                one != null && spot == 0 && st!!.positions.size > 1 -> { { spot = one + 1; draw() } }
                goTab != null && goTab != tab -> { { tab = goTab; draw() } }
                else -> null
            }
            val warn = f.tone == Tone.WARN || f.tone == Tone.ERROR
            val icon = if (f.tone == Tone.OK) Icon.CHECK else if (warn) Icon.WARN else Icon.INFO
            val lead = if (f.tone == Tone.OK) LeadState.OK else if (warn) LeadState.WARN else LeadState.NEUTRAL
            g.add(ValueRow(a, f.title, f.detail, icon = icon, lead = lead, trailing = if (tap != null) Trailing.Chevron else Trailing.None, onClick = tap).apply {
                tag = "find-$i"; valueView.fontFeatureSettings = Tokens.Type.TABULAR
            })
        }
        ui.add(g, top = 12)
    }

    /** The volume button's label: the host's [ResultsActions.volumeText], or, once the fix is a new session, that session in [f]'s direction. */
    private fun volumeLabel(f: F): String = if (act.volumeText != ResultsActions.VOLUME_NEW_SESSION) act.volumeText else when (f.dir) {
        1 -> ResultsActions.VOLUME_NEW_SESSION_UP; 0 -> ResultsActions.VOLUME_NEW_SESSION_OTHER; else -> ResultsActions.VOLUME_NEW_SESSION
    }

    private fun volumeButton(items: List<F>) {
        val first = items.firstOrNull { it.volume } ?: return
        val f = act.onVolume ?: return
        val b = ui.add(KitButton(a, volumeLabel(first), KitButton.Kind.OUTLINE, small = true).apply { tag = "go-volume"; setOnClickListener { f() } }, top = 8)
        (b.layoutParams as LinearLayout.LayoutParams).width = ViewGroup.LayoutParams.WRAP_CONTENT
    }

    // ---- Response

    private fun response() {
        val s = st!!
        val n = s.positions.size
        val many = n > 1
        val u1 = used()
        val c = s.combined?.takeIf { u1.size > 1 }
        // the chips are the legend: Average (the combined spots; one spot: that spot), Spots (each spot, thin grey), Target (when a curve gives one).
        // Several spots that did not combine: no Average, but every spot is still drawn (never only the first one under its name).
        val row = ChipRow(a)
        if (c != null || u1.size == 1) row.add(FilterChip(a, if (c != null) "Average" else label(u1[0]), showAverage, swatch = k.seriesMeasured) { on -> showAverage = on; draw() }.apply { tag = "series-average" })
        if (many) row.add(FilterChip(a, "Spots", showSpots, swatch = k.seriesSpot) { on -> showSpots = on; draw() }.apply { tag = "series-spots" })
        if (s.target != null) row.add(FilterChip(a, "Target", showTarget, swatch = k.seriesTarget, dashed = true) { on -> showTarget = on; draw() }.apply { tag = "series-target" })
        ui.add(row, top = 4)
        val series = ArrayList<CurveView.Series>()
        if (many && showSpots) for (i in 0 until n) {
            val p = s.positions[i]
            series += ChartKit.spot(k, label(i) + if (i in s.excluded) " (left out)" else "", p.response.freqHz, SessionMath.smoother.smooth(p.response.freqHz, p.response.levelDb))
        }
        if (showAverage) {
            if (c != null) series += ChartKit.measured(k, "Average", c.freqHz, SessionMath.smoother.smooth(c.freqHz, c.levelDb))
            else if (u1.size == 1) { val p = s.positions[u1[0]]; series += ChartKit.measured(k, label(u1[0]), p.response.freqHz, SessionMath.smoother.smooth(p.response.freqHz, p.response.levelDb)) }
        }
        val tg = s.target
        if (tg != null && showTarget) series += ChartKit.target(k, "Target", tg.first, tg.second)
        val g = chart("Level (dB)")
        g.emptyText = "Turn on a chip to see a line."
        g.series = series; g.showLegend = false
        g.yRange = s.sideRange?.let { ChartRange.shared(it, ChartRange.of(series)) }   // Individual: the same level axis as the other side and as Both
        g.fitRange = fitRange()
        // low SNR the fit skips: the combined response's skipped points (or the one spot's own), above the high-pass and the roll-off
        val hp = s.settings?.highPass
        val edge = if (c != null) maxOf(hp?.frequencyHz ?: 0.0, s.settings?.let { st0 -> SessionMath.judgedRange(usedPositions(), s.combined, st0)?.first?.lfMinus6Hz?.takeIf { it.isFinite() } } ?: 0.0)
            else SpotQuality.snrLowEdgeHz(s.positions[u1[0]], hp)
        // (spots that did not combine have no skipped points to show: one spot's own would read as all of them)
        val skipped = if (c != null) SessionMath.excludedMask(c)?.let { spans(c.freqHz, it) } ?: emptyList() else if (u1.size == 1) lowSnrSpans(s.positions[u1[0]]) else emptyList()
        g.excluded = skipped.filter { it.second > edge }.map { maxOf(it.first, edge) to it.second }
        caption((s.sideName?.let { "$it side. " } ?: "") + "Hatched: outside the fit range" + (if (g.excluded.isNotEmpty()) "; gray stripes: too noisy, the fit skips it" else "") + ". Tap the chart to read a value.")
        val jr = judged(u1)
        val u = s.settings?.let { SessionMath.judgedRange(usedPositions(), s.combined, it)?.first }
        val fr = fitRange()
        facts(listOf(
            "Judged range" to (jr?.let { DisplayFmt.hzSpan(it.first, it.second) } ?: "\u2014"),
            "Fit range" to DisplayFmt.hzSpan(fr.first, fr.second),
            "Speaker \u22126\u00A0dB" to (u?.lfMinus6Hz?.takeIf { it.isFinite() }?.let { Fmt.hzU(it) } ?: "\u2014"),
            "Sweeps analyzed" to sweepsAnalyzed(),
        ), "response-facts")
        qualityRow()
    }

    /** "11 (5 + 3 + 3)": the sweeps used of every spot, and their sum; a moving mic counts as its capture. */
    private fun sweepsAnalyzed(): String {
        val s = st!!
        val ps = usedPositions()
        if (ps.all { it.mode == MeasureMode.MOVING_MIC }) return Fmt.count(ps.size, "moving-mic capture")
        val per = ps.map { p -> p.spot?.usedIndices?.size ?: if (p.mode == MeasureMode.MOVING_MIC) 1 else 0 }
        return if (per.size == 1) per[0].toString() else "${per.sum()} (${per.joinToString(" + ")})"
    }

    private fun spans(f: DoubleArray, mask: BooleanArray): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>(); var i = 0
        while (i < mask.size) { if (!mask[i]) { i++; continue }; var j = i; while (j + 1 < mask.size && mask[j + 1]) j++; out += f[i] to f[j]; i = j + 1 }
        return out
    }

    private fun lowSnrSpans(p: PositionResult): List<Pair<Double, Double>> {
        val snr = p.response.snrDb ?: return emptyList()
        return spans(p.response.freqHz, BooleanArray(snr.size) { snr[it] < app.roomeq.android.core.analysis.CombinePositions.SNR_FLOOR_DB })
    }

    /** The judged range (Hz) of the selection: one spot's own, or the session's (combined) one inside the calibration's range. Null when unknown. */
    private fun judged(ix: List<Int>): Pair<Double, Double>? {
        val s = st!!
        if (ix.size == 1) {
            val r = reports.getOrNull(ix[0]) ?: return null
            return if (r.judgedLoHz.isFinite() && r.judgedHiHz > r.judgedLoHz) r.judgedLoHz to r.judgedHiHz else null
        }
        val set = s.settings ?: return null
        val u = SessionMath.judgedRange(usedPositions(), s.combined, set)?.first ?: return null
        val lo = max(s.rangeHz.first, u.lfHz); val hi = min(s.rangeHz.second, u.hfHz)
        return if (hi > lo) lo to hi else null
    }

    // ---- Noise (the quality checks: SNR against its limit, the levels, the findings)

    private fun noise() {
        val s = st!!; val ix = sel()
        val many = s.positions.size > 1
        spotChips(withAll = many, selected = if (many) spot else 1)
        val series = noiseSeries(ix)
        if (series.isNotEmpty()) {
            val g = chart("SNR (dB)")
            g.series = series; g.showLegend = false; g.emptyText = "No SNR for this selection."
            g.yRange = sideAxis(1)?.let { ChartRange.shared(it, ChartRange.of(series)) }   // Individual: the same SNR axis on Left and Right
            g.fitRange = fitRange()
            caption("Signal over the room noise at each frequency. Under the dashed line (${Fmt.dbU(SnrCheck.WARN_DB)}) the measurement is noisy; under ${Fmt.withUnit(CombinePositions.SNR_FLOOR_DB.toInt().toString(), "dB")} the fit leaves it out. Hatched: outside the fit range.")
        }
        // the spot row's rule: a spot with a low-SNR finding gives that finding's own lowest (the finding looks below the judged range), so the
        // fact and the finding's "lowest" below it never give two numbers for one thing
        val worst = ix.mapNotNull { i -> snrFindingLowest(i) ?: lowestSnr(i) }.minByOrNull { it.first }
        facts(listOf(
            "Lowest SNR" to (worst?.let { (db, hz) -> "${snrU(db)} at ${Fmt.hzU(hz)}" } ?: "\u2014"),
            "Room noise" to (ix.maxOfOrNull { s.positions[it].noiseRmsDbfs }?.let { Fmt.dbfsU(it) } ?: "\u2014"),
            "Sweeps used" to sweepsUsedOf(ix),
            "Clipped samples" to ix.sumOf { s.positions[it].clippedSamples }.let { if (it == 0) "none" else it.toString() },
        ), "noise-facts")
        val items = findings(ix)
        findingList(items)
        volumeButton(items)
        if (s.settings == null) caption("The quality checks need the session's settings.")
        qualityRow()
    }

    /** The SNR lines of spots [ix] (several: each spot and the lowest of them; one: its SNR) and the limit; empty when none has an SNR. */
    private fun noiseSeries(ix: List<Int>): List<CurveView.Series> {
        val s = st!!
        val withSnr = ix.filter { s.positions[it].response.snrDb != null }
        val series = ArrayList<CurveView.Series>()
        if (withSnr.size > 1) {
            for (i in withSnr) { val p = s.positions[i]; series += ChartKit.spot(k, label(i), p.response.freqHz, p.response.snrDb!!) }
            val f0 = s.positions[withSnr[0]].response.freqHz
            val same = withSnr.filter { s.positions[it].response.freqHz.size == f0.size }
            series += ChartKit.measured(k, "Lowest of the spots", f0, DoubleArray(f0.size) { j -> lowestAt(same.map { s.positions[it].response.snrDb!! }, j) })
        } else if (withSnr.size == 1) {
            val p = s.positions[withSnr[0]]; series += ChartKit.measured(k, "SNR", p.response.freqHz, p.response.snrDb!!)
        }
        if (series.isNotEmpty()) series += ChartKitMore.limit(k, "Limit ${Fmt.dbU(SnrCheck.WARN_DB)}", SnrCheck.WARN_DB)
        return series
    }

    /**
     * Individual stereo: the axis of chart [tab] (1 Noise, 2 Distortion, 3 Compression) that holds BOTH sides (every spot of each), so switching
     * Left / Right never changes the scale (the Response axis comes from the host as [ResultsState.sideRange]). Null without side states.
     */
    private fun sideAxis(tab: Int): ChartRange.Range? {
        val s = st ?: return null
        if (s.sideStates.isEmpty()) return null
        if (sideAxes.containsKey(tab)) return sideAxes[tab]
        val keep = Triple(st, reports, ranges)
        val each = try {
            s.sideStates.mapNotNull { (_, state) ->
                load(state)
                val all = state.positions.indices.toList()
                if (all.isEmpty()) null else when (tab) {
                    1 -> noiseSeries(all).takeIf { it.isNotEmpty() }?.let { ChartRange.of(it) }
                    // every selection the chips give (all spots, each spot: a spot's own judged range can be wider than the session's), the tallest
                    2 -> state.settings?.let { set ->
                        val d = all.filter { state.positions[it].distortion != null }
                        (listOf(d) + d.map { listOf(it) }).filter { it.isNotEmpty() }
                            .flatMap { sel -> val ser = distortionSeries(sel, set); listOf(judged(all), judged(sel)).map { jr -> percentRange(ser, jr, set) } }.maxByOrNull { it.hi }
                    }
                    3 -> compressionChart(state.compression?.result)?.second
                    else -> null
                }
            }
        } finally { st = keep.first; reports = keep.second; ranges = keep.third }
        // percent axes start at 0, so the taller one holds both; dB axes are joined
        val r = if (each.isEmpty()) null else if (tab == 2) each.maxByOrNull { it.hi } else ChartRange.shared(each)
        sideAxes[tab] = r
        return r
    }
    private val sideAxes = HashMap<Int, ChartRange.Range?>()

    /** The lowest finite value of [arrays] at index [j] (NaN when none is finite). */
    private fun lowestAt(arrays: List<DoubleArray>, j: Int): Double {
        var m = Double.NaN
        for (x in arrays) { val v = x.getOrNull(j) ?: continue; if (v.isFinite() && (m.isNaN() || v < m)) m = v }
        return m
    }

    private fun rank(t: Tone) = when (t) { Tone.ERROR -> 0; Tone.WARN -> 1; Tone.OK -> 2; else -> 3 }

    private fun findings(ix: List<Int>): List<F> {
        val s = st!!; val ps = s.positions
        val out = ArrayList<F>()
        // the view of the session as a whole (not of one spot)
        val allView = ix.toSet() == used().toSet()
        // low SNR: one finding; the ranges of all selected spots merged (a spot's own numbers are in the full table)
        val snrAll = ix.flatMap { i -> ranges.getOrNull(i)?.filter { it.isSnr }?.map { i to it } ?: emptyList() }
        if (snrAll.isNotEmpty()) {
            val merged = ArrayList<Pair<Double, Double>>()
            for ((lo, hi) in snrAll.map { it.second.loHz to it.second.hiHz }.sortedBy { it.first }) {
                val last = merged.lastOrNull()
                if (last != null && lo <= last.second * 1.12) merged[merged.size - 1] = last.first to max(last.second, hi) else merged += lo to hi
            }
            val where = compactSpan(merged[0].first, merged[0].second) + if (merged.size > 1) " and ${compactSpan(merged[1].first, merged[1].second)}" + if (merged.size > 2) " …" else "" else ""
            val worst = snrAll.minByOrNull { it.second.worst }!!.second
            val red = snrAll.any { it.second.red }
            val sp = snrAll.map { it.first }.distinct()
            out += F(
                if (red) Tone.ERROR else Tone.WARN, (if (red) "Very low SNR at " else "Low SNR at ") + where,
                "${who(sp)} · lowest ${snrU(worst.worst)} (limit ${stepText(worst.limit)})" + if (red) " · left out of the fit" else "",
                "SNR low " + compactSpan(merged[0].first, merged[0].second) + if (merged.size > 1) " …" else "", sp,
            )
        }
        // sweeps that disagree
        val sweepLines = ArrayList<String>(); val sweepSpots = ArrayList<Int>()
        for (i in ix) {
            val sp = ps[i].spot ?: continue
            val bad = sp.flags.mapIndexedNotNull { k, f -> if (f.isEmpty()) null else "sweep ${k + 1} ${f.joinToString(" and ") { flagText(it) }}" }
            if (bad.isNotEmpty() || !sp.usable) { sweepLines += "${label(i)}: " + (if (bad.isEmpty()) "every sweep is flagged" else bad.joinToString(", ")); sweepSpots += i }
        }
        if (sweepLines.isNotEmpty()) out += F(Tone.WARN, "Sweeps disagree", sweepLines.joinToString("\n"), "Sweeps disagree", sweepSpots)
        // clipping
        val clip = ix.filter { ps[it].clippedSamples > 0 }
        if (clip.isNotEmpty()) out += F(
            Tone.WARN, "Clipping",
            clip.joinToString("\n") { "${label(it)} · ${Fmt.count(ps[it].clippedSamples, "clipped sample")}, peak ${Fmt.dbfsU(ps[it].peakDbfs)}${splAfter(ps[it].peakDbfs)}" } + "\nLower the volume or the mic gain.",
            "Clipping", clip,
        )
        // timing reference
        val timed = ix.filter { i -> ps[i].timing.any { !it.found } || ps[i].warnings.any { it.contains("timing reference", true) } }
        if (timed.isNotEmpty()) out += F(
            Tone.WARN, "Timing reference not heard",
            timed.joinToString("\n") { i ->
                val sw = ps[i].timing.filter { !it.found }.map { it.sweep }
                "${label(i)} · " + (if (sw.isEmpty()) "placed by the sound level (less exact)" else "sweep${if (sw.size > 1) "s" else ""} ${sw.joinToString(", ")} placed by the sound level (less exact)")
            },
            "Timing reference", timed,
        )
        // volume advice: the spot that needs the biggest change speaks; the others are named
        val advSpots = ix.filter { reports.getOrNull(it)?.screenAdvice?.isNotEmpty() == true }
        if (advSpots.isNotEmpty()) {
            fun amount(i: Int) = reports[i]!!.screenAdvice.firstNotNullOfOrNull { Regex("about (\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 0
            val lead = advSpots.maxByOrNull { amount(it) }!!
            val lines = reports[lead]!!.screenAdvice
            val all = advSpots.flatMap { reports[it]!!.screenAdvice }.joinToString(" ")
            val down = all.contains("quieter"); val up = all.contains("louder") || all.contains("Raise")
            val rest = advSpots - lead
            val aim = splAim(ps[lead].peakDbfs, amount(lead), down, up)
            out += F(
                Tone.WARN, if (down) "Turn the volume down" else if (up) "Turn the volume up" else "Volume",
                (if (ix.size > 1) "${label(lead)}: " else "") + lines.joinToString(" ") + (aim?.let { " $it" } ?: "") + (if (rest.isNotEmpty()) "\n${who(rest)} need${if (rest.size == 1) "s" else ""} a change too." else ""),
                if (down) "Volume too high" else if (up) "Volume low" else "Volume advice",
                advSpots, volume = true, dir = if (down) -1 else if (up) 1 else 0,
            )
        }
        // distortion pointer
        val dist = ix.filter { reports.getOrNull(it)?.distortionWarnings?.isNotEmpty() == true }
        if (dist.isNotEmpty()) {
            val ks = dist.flatMap { reports[it]!!.distortionWarnings.map { w -> w.k } }.distinct().sorted()
            val kk = ks.joinToString(", ") { "H$it" }
            val ww = dist.flatMap { reports[it]!!.distortionWarnings }.maxByOrNull { it.maxPct / it.limitPct }!!
            out += F(Tone.WARN, DIST_TITLE, "${who(dist)} · $kk up to ${Fmt.pctU(ww.maxPct)} at ${Fmt.hzU(ww.atHz)} (limit ${Fmt.pctU(ww.limitPct)})", "$kk over limit", dist, goTab = 2)
        }
        // rule 2: bass H2 over its limit that is only a note (information, no warning, no volume advice)
        val h2n = ix.filter { reports.getOrNull(it)?.distortionNotes?.isNotEmpty() == true }
        if (h2n.isNotEmpty()) out += F(Tone.INFO, "Bass H2 note", "${who(h2n)} · ${SpotQuality.noteText(h2n.flatMap { reports[it]!!.distortionNotes }.maxByOrNull { it.maxPct }!!)}", "H2 note", h2n, goTab = 2)
        // the spots against each other
        val c = s.combined
        if (s.combineError != null) out += F(Tone.ERROR, "Combining the spots failed", s.combineError, "Combine failed", goTab = null)
        if (c != null && used().size > 1) {
            val outliers = ix.filter { ps[it].name in c.outlierPositions }
            if (outliers.isNotEmpty()) out += F(Tone.WARN, "Spots disagree", "${who(outliers)} differ${if (outliers.size == 1) "s" else ""} from the rest and ${if (outliers.size == 1) "was" else "were"} left out of the combined response", "Differs from the others", outliers)
            val mlp = ix.filter { ps[it].isMlp }
            if (c.remeasureMlp && mlp.isNotEmpty()) out += F(Tone.WARN, "Measure the main spot again", c.remeasureReasons.joinToString("; ") { app.roomeq.android.engine.SpotNames.plain(it) }.replaceFirstChar { it.uppercase() }, "Measure again", mlp)
            if (allView) c.warnings.forEach { out += F(Tone.WARN, "Combining the spots", it, "Combine warning") }
            if (outliers.isEmpty() && !(c.remeasureMlp && mlp.isNotEmpty()) && (!allView || c.warnings.isEmpty())) {
                val med = c.spreadDb.filterIndexed { k, _ -> c.freqHz[k] in 100.0..10000.0 }.sorted().let { it.getOrNull(it.size / 2) }
                out += F(Tone.OK, "Spots agree", if (allView) "No spot stands out" + (med?.let { " · median spread ${Fmt.dbU(it)}" } ?: "") else "${label(ix[0])} is in line with the others")
            }
        }
        val comp = s.compression?.result
        if (allView && comp != null && (comp.status == CompressionStatus.COMPRESSES || comp.status == CompressionStatus.NOT_RELIABLE))
            out += F(Tone.WARN, if (comp.status == CompressionStatus.COMPRESSES) "Compression found" else "Compression not reliable", "See the Compression tab", if (comp.status == CompressionStatus.COMPRESSES) "Compresses" else "Compression unreliable", goTab = 3, volumeFix = comp.status == CompressionStatus.COMPRESSES)
        // anything else a spot reported
        val other = LinkedHashMap<String, MutableList<Int>>()
        for (i in ix) for (w in ps[i].warnings) {
            if (Regex("^sweep \\d+:").containsMatchIn(w) || w.startsWith("every sweep") || w.contains("clipped", true) || w.contains("timing reference", true)) continue
            other.getOrPut(w) { ArrayList() } += i
        }
        for ((w, sp) in other) out += F(Tone.WARN, "Other warning", (if (ix.size > 1) "${who(sp)} · " else "") + w, "Warning", sp)
        // left out by the user
        val ex = if (allView) s.excluded.sorted() else ix.filter { it in s.excluded }
        if (ex.isNotEmpty()) out += F(Tone.INFO, "Left out of the curve", "${ResultsView.groupName(ex.map { app.roomeq.android.engine.SpotNames.plain(ps[it].name) })} · left out by you", "Left out", ex)
        // fine
        val withSweeps = ix.filter { ps[it].spot != null }
        if (withSweeps.isNotEmpty() && sweepLines.isEmpty()) out += F(Tone.OK, "Sweeps agree", "Every sweep of ${if (allView && ix.size > 1) "every spot" else label(ix[0]).replaceFirstChar { it.lowercase() }} was used")
        // the judged range
        judgedLine(ix)?.let { out += F(Tone.INFO, "Speaker range", it, "Range") }
        if (s.notes.isNotEmpty()) out += F(Tone.INFO, "Measurement notes", "${Fmt.count(s.notes.size, "note")} in the full quality table", "Notes")
        return out.sortedBy { rank(it.tone) }
    }

    /** " (≈ 98 dB SPL, estimate)" after a dBFS figure; "" without a dB SPL scale. */
    private fun splAfter(dbfs: Double): String = st?.spl?.takeIf { dbfs.isFinite() && dbfs > -150.0 }?.let { " (${it.text(dbfs)})" } ?: ""

    /** The loudest peak of the spots in [spots] as dB SPL: " The sweep peaked at ≈ 80 dB SPL (estimate)." (empty without a scale). */
    private fun sweepPeakLine(spots: List<Int>): String {
        val sc = st?.spl ?: return ""
        val peak = spots.maxOfOrNull { st!!.positions[it].peakDbfs }?.takeIf { it.isFinite() && it > -150.0 } ?: return ""
        return " The sweep peaked at ${sc.text(peak)}."
    }

    /** The volume advice in dB SPL: where the loudest sweep peak is now and where the advice would put it ("about 6 dB quieter"). */
    private fun splAim(peakDbfs: Double, amountDb: Int, down: Boolean, up: Boolean): String? {
        val sc = st?.spl ?: return null
        if (!peakDbfs.isFinite() || peakDbfs < -150.0 || amountDb <= 0 || down == up) return null
        val now = sc.spl(peakDbfs); val aim = now + if (down) -amountDb else amountDb
        val e = if (sc.calibrated) "" else "\u2248${Fmt.NB}"
        return "Sweep peak now ${e}${Math.round(now)}${Fmt.NB}dB${Fmt.NB}SPL, aim for ${e}${Math.round(aim)}${Fmt.NB}dB${Fmt.NB}SPL${sc.tag}."
    }

    private fun flagText(f: SweepFlag) = when (f) { SweepFlag.CLIPPED -> "clipped"; SweepFlag.NOISY -> "noisy"; SweepFlag.LEVEL_OUTLIER -> "level differs" }

    private fun judgedLine(ix: List<Int>): String? {
        val s = st!!; val set = s.settings ?: return null
        val single = ix.size == 1
        val lo: Double; val hi: Double; val lf: Double
        if (single) {
            val r = reports.getOrNull(ix[0]) ?: return null
            val u = r.usable ?: return null
            lo = r.judgedLoHz; hi = r.judgedHiHz; lf = u.lfMinus6Hz
        } else {
            val u = SessionMath.judgedRange(usedPositions(), s.combined, set)?.first ?: return null
            lo = max(s.rangeHz.first, u.lfHz); hi = min(s.rangeHz.second, u.hfHz); lf = u.lfMinus6Hz
        }
        if (!lo.isFinite() || !hi.isFinite()) return null
        return "Judged ${DisplayFmt.hzSpan(lo, hi)} (roll-off −6${Fmt.NB}dB at ${Fmt.hzU(lf)})" + (HighPassRules.limitNote(set.highPass, lf)?.let { " · low end: $it" } ?: "")
    }

    // ---- Distortion (chips, chart, the numbers card with the Limits row)

    private fun distortion() {
        val s = st!!; val set = s.settings
        val n = s.positions.size
        spotChips(withAll = n > 1, selected = if (n > 1) spot else 1)
        val ix = sel()
        val withD = ix.filter { s.positions[it].distortion != null }
        val jr = judged(ix)
        if (set != null && withD.isNotEmpty()) {
            val g = chart("Distortion (%)")
            val series = distortionSeries(withD, set)
            g.series = series; g.emptyText = "No distortion data for this selection."
            // Individual: the taller of this side's own axis and the one that holds both sides, so Left and Right read on one scale
            g.yRange = percentRange(series, jr, set).let { own -> sideAxis(2)?.takeIf { it.hi > own.hi } ?: own }
            jr?.let { (lo, hi) -> g.fitRange = lo to hi; g.rangeLabels = "Judged range" to "Not judged (below the speaker's roll-off)" }
        }
        val items = ArrayList<F>()
        val noData = ix.filter { s.positions[it].distortion == null }
        if (set == null) items += F(Tone.INFO, "No settings", "The distortion limits come with the session's settings", "")
        else if (withD.isNotEmpty()) {
            // the numbers card: each harmonic's worst run over its limit (the worst of the spots selected), where judging starts, and the limits
            val ws = withD.flatMap { i -> reports.getOrNull(i)?.distortionWarnings?.map { i to it } ?: emptyList() }
            val card = KitCard(a).apply { tag = "dist-numbers" }
            fun over(ks: List<Int>): String {
                val (i, w) = ws.filter { it.second.k in ks }.maxByOrNull { it.second.maxPct } ?: return "none"
                return "${DisplayFmt.hzSpan(w.fromHz, w.toHz)} \u00B7 up to ${Fmt.pctU(w.maxPct)} at ${Fmt.hzU(w.atHz)}" + if (ix.size > 1) " (${label(i)})" else ""
            }
            numLine(card, "H2 over its limit", over(listOf(2)))
            numLine(card, "H3 over its limit", over(listOf(3)))
            if (withD.any { s.positions[it].distortion!!.maxHarmonic >= 4 }) numLine(card, "H4\u2013H5 over their limit", over(listOf(4, 5)))
            jr?.let { (lo, _) -> numLine(card, "Judged from", Fmt.hzU(lo) + if (lo > s.rangeHz.first * 1.0001) " (speaker roll-off)" else "") }
            numLine(card, "Limits", "H2 ${Fmt.pctU(set.distH2Pct)} \u00B7 H3 ${Fmt.pctU(set.distH3Pct)} \u00B7 H4\u2013H5 ${Fmt.pctU(set.distH45Pct)}", tag = "dist-limits") { showSheet(limitsSheet()) }
            ui.add(card, top = 12)
            jr?.let { (lo, hi) ->
                val parts = listOfNotNull(
                    if (lo > s.rangeHz.first * 1.0001) "Below ${Fmt.hzU(lo)} the speaker is rolling off, so distortion there says nothing about the measurement and is not judged." else null,
                    if (hi < s.rangeHz.second / 1.0001) "Above ${Fmt.hzU(hi)} it is not judged either." else null,
                )
                if (parts.isNotEmpty()) caption(parts.joinToString(" "))
            }
            // warnings, grouped by harmonic
            val byK = LinkedHashMap<Int, MutableList<Pair<Int, app.roomeq.android.core.analysis.DistortionWarning>>>()
            for ((i, w) in ws) byK.getOrPut(w.k) { ArrayList() } += i to w
            for ((kk, list) in byK.toSortedMap()) {
                val worst = list.maxByOrNull { it.second.maxPct }!!.second
                val sp = list.map { it.first }.distinct()
                items += F(
                    Tone.WARN, "${SpotQuality.harmonicName(kk)} over its limit",
                    (if (ix.size > 1) "${who(sp)} \u00B7 " else "") + "up to ${Fmt.pctU(worst.maxPct)} at ${Fmt.hzU(worst.atHz)} (limit ${Fmt.pctU(worst.limitPct)}) \u00B7 ${DisplayFmt.hzSpan(worst.fromHz, worst.toHz)}" + sweepPeakLine(sp),
                    "H$kk over limit", sp,
                )
            }
            // rule 2: bass H2 over its limit but not a warning: an information line, never a warning and never a volume command
            val noteSpots = withD.filter { reports.getOrNull(it)?.distortionNotes?.isNotEmpty() == true }
            if (noteSpots.isNotEmpty()) {
                val worstN = noteSpots.flatMap { reports[it]!!.distortionNotes }.maxByOrNull { it.maxPct }!!
                items += F(Tone.INFO, "Second harmonic (H2) note", (if (ix.size > 1) "${who(noteSpots)} \u00B7 " else "") + SpotQuality.noteText(worstN) + sweepPeakLine(noteSpots), "H2 note", noteSpots)
            }
            if (byK.isEmpty()) {
                var best: Triple<String, Pair<Double, Double>, Double>? = null   // label, (pct, hz), limit
                var bestRatio = -1.0
                for (i in withD) {
                    val d = s.positions[i].distortion!!; val r = reports.getOrNull(i)
                    val lo = r?.judgedLoHz?.takeIf { it.isFinite() } ?: s.rangeHz.first; val hi = r?.judgedHiHz?.takeIf { it.isFinite() } ?: s.rangeHz.second
                    for ((name, ks, lim) in listOf(Triple(H2_NAME, listOf(2), set.distH2Pct), Triple("3rd harmonic", listOf(3), set.distH3Pct), Triple("4th/5th harmonic", listOf(4, 5), set.distH45Pct))) {
                        val m = worst(d, ks, lo, hi) ?: continue
                        if (m.first / lim > bestRatio) { bestRatio = m.first / lim; best = Triple(name, m, lim) }
                    }
                }
                // the figure is the raw worst against the plain limit; bass H2 over it is exempt (rule 2), so the row says so itself
                val exempt = best?.let { it.first == H2_NAME && it.second.first > it.third } == true && noteSpots.isNotEmpty()
                val why = if (exempt) "Below ${Fmt.hzUWhole(Distortion.H2_NOTE_BELOW_HZ)} the 2nd harmonic may pass its limit: it warns only above ${Fmt.withUnit(Distortion.H2_BASS_WARN_PCT.toInt().toString(), "%")} or when it rises sharply with level." else null
                items += F(Tone.OK, "No distortion warning",
                    listOfNotNull(best?.let { (nm, m, lim) -> "${nm.replaceFirstChar { it.uppercase() }} max ${Fmt.pctU(m.first)} at ${Fmt.hzU(m.second)} (limit ${Fmt.pctU(lim)})." }, why).joinToString(" ").ifEmpty { null }, "OK")
            }
        }
        if (noData.isNotEmpty()) {
            val moving = noData.any { s.positions[it].mode == MeasureMode.MOVING_MIC }
            items += F(Tone.INFO, "Distortion was not measured", (if (ix.size > 1) "${who(noData)} \u00B7 " else "") + if (moving) "Not measured with pink noise." else "Saved by an older version of the app.", "")
        }
        findingList(items)
        if (set != null && withD.isNotEmpty()) caption((if (withD.size > 1) "The worst of the spots at each frequency. " else "") + "H2 at 2f, H3 at 3f, shown at the fundamental f, as a percent of it. Each limit is dashed in its harmonic's color.")
    }

    /** One \"name ... value\" line of a numbers card; with [onClick] it is a 48 dp row with the value in the accent and a chevron. */
    private fun numLine(card: LinearLayout, name: String, value: String, tag: String? = null, onClick: (() -> Unit)? = null) {
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = a.dp(if (onClick != null) Tokens.Size.TOUCH else 32)
            if (tag != null) this.tag = tag
            if (onClick != null) { isClickable = true; isFocusable = true; background = Kit.ripple(null); setOnClickListener { onClick() } }
        }
        row.addView(Kit.text(a, name, Tokens.Type.BODY, k.ink), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(Kit.text(a, value, Tokens.Type.BODY, if (onClick != null) k.accent else k.ink).apply { gravity = Gravity.END; fontFeatureSettings = Tokens.Type.TABULAR },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = a.dp(12) })
        if (onClick != null) row.addView(Kit.icon(a, Icon.CHEVRON, k.accent, Tokens.Size.ICON_SMALL), LinearLayout.LayoutParams(a.dp(18), a.dp(18)).apply { marginStart = a.dp(4) })
        card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** The percent axis of the distortion chart: from 0 to what the harmonics reach inside the judged range (at least twice the H2 limit). */
    private fun percentRange(series: List<CurveView.Series>, jr: Pair<Double, Double>?, set: SessionSettings): ChartRange.Range {
        val lo = jr?.first ?: 20.0; val hi = jr?.second ?: 20_000.0
        var top = set.distH2Pct * 2
        for (sr in series) for (i in sr.f.indices) if (sr.f[i] in lo..hi && sr.db[i].isFinite()) top = max(top, sr.db[i])
        top = min(top * 1.1, 30.0)
        val step = when { top <= 4 -> 1.0; top <= 10 -> 2.0; top <= 20 -> 5.0; else -> 10.0 }
        return ChartRange.Range(0.0, ceil(top / step) * step, step)
    }

    /** The highest level of harmonics [ks] between [lo] and [hi] as (percent of the 1-octave smoothed fundamental, Hz); null when none is reported. */
    private fun worst(d: DistortionResult, ks: List<Int>, lo: Double, hi: Double): Pair<Double, Double>? {
        var best: Pair<Double, Double>? = null
        for (k in ks) {
            if (k > d.maxHarmonic) continue
            val r = d.judgedRelativeDb(k)
            for (i in d.freqHz.indices) if (d.freqHz[i] in lo..hi && r[i].isFinite()) { val p = DistortionResult.percent(r[i]); if (best == null || p > best.first) best = p to d.freqHz[i] }
        }
        return best
    }

    /** H2, H3 and H4/H5 (the worse of the two) in percent of the fundamental, the worst of [ix] at each frequency, and the limits dashed in the same colours. */
    private fun distortionSeries(ix: List<Int>, s: SessionSettings): List<CurveView.Series> {
        val first = st!!.positions[ix[0]].distortion!!
        val f = first.freqHz
        val ds = ix.map { st!!.positions[it].distortion!! }.filter { it.freqHz.size == f.size }
        fun env(ks: List<Int>): DoubleArray {
            // the per-harmonic arrays are taken once, not once per frequency point
            val rel = ArrayList<DoubleArray>()
            for (d in ds) for (k in ks) if (k <= d.maxHarmonic) rel += d.judgedRelativeDb(k)
            return DoubleArray(f.size) { i ->
                var m = Double.NaN
                for (r in rel) { val v = r[i]; if (v.isFinite() && (m.isNaN() || v > m)) m = v }
                if (m.isNaN()) m else DistortionResult.percent(m)
            }
        }
        val more = ds.any { it.maxHarmonic >= 4 }
        return buildList {
            add(ChartKit.harmonic(k, 3, "H3", f, env(listOf(3))))
            add(ChartKit.harmonic(k, 2, "H2", f, env(listOf(2))))
            if (more) add(ChartKitMore.h45(k, "H4\u2013H5", f, env(listOf(4, 5))))
            add(ChartKit.limit(k, 2, "H2 limit ${Fmt.pctU(s.distH2Pct)}", s.distH2Pct))
            add(ChartKit.limit(k, 3, "H3 limit ${Fmt.pctU(s.distH3Pct)}", s.distH3Pct))
            if (more) add(ChartKitMore.h45Limit(k, "H4\u2013H5 limit ${Fmt.pctU(s.distH45Pct)}", s.distH45Pct))
        }
    }

    // ---- Compression (one result for the session: no chips)

    private fun compression() {
        val s = st!!
        val chk = s.compression
        val items = ArrayList<F>()
        var cross: Crossing? = null
        if (chk == null) {
            items += F(Tone.INFO, "Compression was not checked", s.compressionNote ?: "A new measurement checks it once, with the first spot.", "")
        } else {
            val r = chk.result
            val judgedStatus = r.status == CompressionStatus.OK || r.status == CompressionStatus.COMPRESSES || r.status == CompressionStatus.NOT_RELIABLE
            val drawn = compressionChart(r)
            if (drawn != null) {
                val series = ArrayList(drawn.first)
                // Individual: one axis for both sides' checks
                val range = sideAxis(3)?.let { ChartRange.shared(it, drawn.second) } ?: drawn.second
                cross = crossingOf(r)
                cross?.let { c -> series += ChartKitMore.crossing(k, c.label, c.hz, range.lo, range.hi) }
                val g = chart("Difference (dB)")
                g.series = series; g.yRange = range
                if (r.judgedLoHz.isFinite() && r.judgedHiHz > r.judgedLoHz) { g.fitRange = r.judgedLoHz to r.judgedHiHz; g.rangeLabels = "Judged range" to "Not judged (below the speaker's roll-off)" }
            }
            val card = KitCard(a).apply { tag = "comp-numbers" }
            numLine(card, "Result", when (r.status) {
                CompressionStatus.OK -> "No compression"; CompressionStatus.COMPRESSES -> "Compresses"; CompressionStatus.NOT_RELIABLE -> "Not reliable"
                CompressionStatus.NOT_JUDGED -> "Not judged"; CompressionStatus.SKIPPED -> "Skipped"
            })
            if (judgedStatus && r.compared > 0) {
                numLine(card, "Worst drop", if (r.maxAbsDb > 0.0 && r.atHz.isFinite()) "${Fmt.dbU(r.maxAbsDb)} at ${Fmt.hzU(r.atHz)}" else "none")
                // a line already under the limit where judging starts does not cross it there: it is under it from the start, and the row
                // names where that first run ends (the line can be back over the limit above it)
                cross?.let { c -> numLine(card, c.label, c.where) } ?: numLine(card, "Crosses the limit", "nowhere")
                numLine(card, "Limit", "\u2212${Fmt.dbU(r.limitDb)}" + if (r.maxRepeatDb.isFinite()) " (repeat ${Fmt.dbU(r.maxRepeatDb)})" else "")
                if (r.judgedLoHz.isFinite() && r.judgedHiHz.isFinite()) numLine(card, "Judged", DisplayFmt.hzSpan(r.judgedLoHz, r.judgedHiHz))
            }
            ui.add(card, top = 12)
            val where = listOfNotNull(r.worstDropText()?.replaceFirstChar { it.uppercase() }, r.rangeText()?.substringBefore(";")?.replaceFirstChar { it.uppercase() } ?: if (r.beforeRangeRule && judgedStatus) CompressionResult.BEFORE_RANGE_RULE_TEXT.replaceFirstChar { it.uppercase() } else null)
                .joinToString(". ")
            val once = "One check per session, made once at the start."
            when (r.status) {
                CompressionStatus.OK -> items += F(Tone.OK, "No compression", sentences(where, once), "OK")
                CompressionStatus.COMPRESSES -> items += F(Tone.WARN, "Compresses", sentences(where, "The speaker compresses at this volume. Turn the volume down and measure again.", once), "Compresses", volume = true)
                CompressionStatus.NOT_RELIABLE -> items += F(Tone.WARN, "Not reliable", sentences(CompressionResult.NOT_RELIABLE_TEXT, where, "Hold the mic still for the first three sweeps and measure the first spot again if you want compression checked."), "Not reliable")
                CompressionStatus.NOT_JUDGED -> items += F(Tone.INFO, "Not judged", r.decisionText() + ".", "")
                CompressionStatus.SKIPPED -> items += F(Tone.INFO, "Skipped", r.decisionText() + ".", "")
            }
            if (s.compressionChoice?.let { it.contains("keep", true) || it.contains("kept", true) } == true && (r.status == CompressionStatus.COMPRESSES || r.status == CompressionStatus.NOT_RELIABLE))
                items += F(Tone.INFO, "Kept anyway", "You chose to keep this measurement although the check was flagged.", "")
        }
        if (chk != null) s.compressionNote?.let { items += F(Tone.INFO, "Checked with a spot that is left out", it, "") }
        findingList(items)
        volumeButton(items)
        // the caption explains the chart, so only under a chart (a check that was not judged has none)
        val r = chk?.result
        val c = cross
        if (r != null && r.compared > 0 && (r.status == CompressionStatus.OK || r.status == CompressionStatus.COMPRESSES || r.status == CompressionStatus.NOT_RELIABLE))
            caption("Below ${Fmt.withUnit("0", "dB")} the speaker gave less at the full level than at the quiet one." + when {
                c == null -> ""
                c.fromStart -> " The red mark is where judging starts: the line is already under the limit there."
                else -> " The red mark is where the line first crosses the limit."
            })
    }

    /** The compression chart of [r] (the difference line and the limit) and its own axis; null when the check has nothing to draw. */
    private fun compressionChart(r: CompressionResult?): Pair<List<CurveView.Series>, ChartRange.Range>? {
        if (r == null || r.compared <= 0) return null
        if (r.status != CompressionStatus.OK && r.status != CompressionStatus.COMPRESSES && r.status != CompressionStatus.NOT_RELIABLE) return null
        val lim = -r.limitDb
        val series = listOf(
            ChartKit.measured(k, "Full sweep minus quiet sweep (+${stepText(r.stepDb)})", r.freqHz, r.diffDb),
            ChartKitMore.limit(k, "Limit \u2212${Fmt.dbU(r.limitDb)}", lim),
        )
        val own = ChartRange.of(series)
        return series to ChartRange.Range(min(own.lo, lim - 1.0), max(own.hi, 1.0), own.step)
    }

    /**
     * Where the compression line is first under its limit inside the judged range: [fromStart] when it already is at the range's first point.
     * [toHz] is the last point of that first run under the limit (the line is over the limit again after it, or the range ends there).
     */
    internal class Crossing(val hz: Double, val fromStart: Boolean, val toHz: Double = hz) {
        /** The mark's name and the numbers row's: "Crosses the limit", or "Under the limit" when there is no crossing inside the range. */
        val label: String get() = if (fromStart) "Under the limit" else "Crosses the limit"
        /** The numbers row's value: the first run under the limit for [fromStart] ("30.4 to 89.1 Hz"; one point "at 30.4 Hz"), else "at 61.6 Hz". */
        val where: String get() = if (fromStart && Fmt.hzU(hz) != Fmt.hzU(toHz)) DisplayFmt.hzSpan(hz, toHz) else "at ${Fmt.hzU(hz)}"
    }

    /** Where the compression line first drops under its limit inside the judged range; null when it never does. */
    internal fun crossingOf(r: CompressionResult): Crossing? {
        val lim = -r.limitDb
        val jlo = r.judgedLoHz.takeIf { it.isFinite() } ?: 0.0; val jhi = r.judgedHiHz.takeIf { it.isFinite() } ?: Double.MAX_VALUE
        val inRange = r.freqHz.indices.filter { i -> r.freqHz[i] in jlo..jhi && r.diffDb[i].isFinite() }
        val first = inRange.indexOfFirst { r.diffDb[it] < lim }
        if (first < 0) return null
        var last = first
        while (last + 1 < inRange.size && r.diffDb[inRange[last + 1]] < lim) last++
        return Crossing(r.freqHz[inRange[first]], fromStart = first == 0, toHz = r.freqHz[inRange[last]])
    }

    // ------------------------------------------------------------------------------------------------------------------ sheets

    /**
     * The distortion limits the spots of this session are judged with, as an editor: H2, H3 and H4-H5 in %, with the same fields and checks as
     * Settings › New curves start with › Distortion limits ([LimitFields]). Save hands them to the host ([ResultsActions.onLimits]), which makes
     * them the session's own limits; the findings, the green line, the numbers, the spot rows and the chart's limit lines then follow them, and the
     * measurements and fits stay as they are. "Use the defaults from Settings" fills in the saved defaults without saving them; a refused value
     * says why and saves nothing. With no host to save to (null [ResultsActions.onLimits]) the fields are read-only and Save is not offered.
     */
    fun limitsSheet(): BottomSheetView {
        val s = st ?: error("bind() first")
        val set = s.settings ?: error("the Limits row is only shown with settings")
        val save = act.onLimits
        val sh = BottomSheetView(a, "Distortion limits", "Changes this session's warnings only. The measurements and fits stay the same.").apply { tag = "sheet-dist-limits" }
        // quiet, under the fields: fills in Settings' saved defaults (the built-in values until some are saved); only Save writes anything
        val useDefaults = if (save == null) null else KitButton(a, "Use the defaults from Settings", KitButton.Kind.TEXT).apply { tag = "limits-defaults" }
        val fields = LimitFields(a, sh, DistortionDefaults.of(set),
            "A harmonic warns when it is over its limit for more than 1/3 octave, or for more than ${Fmt.withUnit("10", "%")} of the fit range. Below ${Fmt.hzUWhole(Distortion.H2_NOTE_BELOW_HZ)} the 2nd harmonic warns only above ${Fmt.withUnit(Distortion.H2_BASS_WARN_PCT.toInt().toString(), "%")} or when it rises sharply with level. Each limit is 0.1 to ${Fmt.withUnit("30", "%")}. New sessions start with the limits in Settings \u203A New curves start with.", useDefaults)
        useDefaults?.let { b ->
            (b.layoutParams as LinearLayout.LayoutParams).width = ViewGroup.LayoutParams.WRAP_CONTENT
            b.setOnClickListener { fields.fill(DefaultsStore.of(a).distortion()) }
        }
        if (save == null) {
            fields.setEditable(false)
            sh.bar.primary("Done") { sh.dismiss() }.tag = "limits-done"
        } else {
            sh.bar.button("Cancel", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "limits-cancel"
            sh.bar.button("Save", KitButton.Kind.FILLED, fill = true) {
                try { save(fields.read()); sh.dismiss() }
                catch (e: IllegalArgumentException) { fields.refuse(e.message) }
                catch (e: IllegalStateException) { fields.refuse(e.message) }
            }.tag = "limits-save"
        }
        sheet = sh
        return sh
    }

    /** The full quality table for the current spot selection (a sheet: show it). Tables per spot, the levels, the timing reference and the notes. */
    fun qualitySheet(): BottomSheetView {
        val s = st ?: error("bind() first")
        val ix = if (spot in 1..s.positions.size) sel() else s.positions.indices.toList(); val set = s.settings
        val sh = BottomSheetView(a, "Measurement quality", if (set != null) "Amber: SNR under ${Fmt.withUnit(SnrCheck.WARN_DB.toInt().toString(), "dB")} or a harmonic over its limit. Red: SNR under ${Fmt.withUnit(CombinePositions.SNR_FLOOR_DB.toInt().toString(), "dB")}." else null).apply { tag = "sheet-quality" }
        ui.within(sh.body) {
            if (set != null) for (i in ix) {
                val p = s.positions[i]
                ui.add(head(label(i) + (if (i in s.excluded) " \u00B7 left out" else "")), top = 0)
                val rs = ranges.getOrNull(i) ?: emptyList()
                ui.table().set(
                    listOf("Range", "Problem", "Worst", "Limit"),
                    rs.map { r -> listOf(rangeCell(r), r.problem, if (r.isSnr) snrU(r.worst) else Fmt.pctU(r.worst), if (r.isSnr) Fmt.dbU(r.limit) else Fmt.pctU(r.limit)) },
                    numeric = setOf(2, 3), empty = "No range is noisy or over a distortion limit.",
                    rowBg = rs.mapIndexed { n, r -> n to (if (r.red) pal.errBg else pal.warnBg) }.toMap(),
                )
                if (p.isMlp && s.positions.size > 1) ui.add(Kit.text(a, "The main spot.", Tokens.Type.CAPTION, k.muted), top = 2)
            }
            val cr = s.compression?.result
            if (cr != null && cr.compared > 0 && cr.status != CompressionStatus.NOT_JUDGED && cr.status != CompressionStatus.SKIPPED) {
                ui.add(head("Compression (whole session)"), top = 0)
                ui.table().set(
                    listOf("Range", "Problem", "Worst", "Limit"),
                    listOf(listOf(if (cr.judgedLoHz.isFinite()) DisplayFmt.hzSpan(cr.judgedLoHz, cr.judgedHiHz) else "all", "Compression", Fmt.dbU(cr.maxAbsDb), Fmt.dbU(cr.limitDb))),
                    numeric = setOf(2, 3),
                    rowBg = if (cr.status == CompressionStatus.OK) emptyMap() else mapOf(0 to pal.warnBg),
                )
            }
            ui.add(head("Levels"), top = 0)
            ui.table().set(
                listOf("Spot", "Sweeps", "Signal (dBFS)", "Noise (dBFS)", "Peak (dBFS)", "Clips"),
                ix.map { i -> val p = s.positions[i]; listOf(short(p.name) + (if (i in s.excluded) "${Fmt.NB}(left out)" else ""), sweepsUsed(p), Fmt.db(p.signalRmsDbfs), Fmt.db(p.noiseRmsDbfs), Fmt.db(p.peakDbfs), if (p.clippedSamples == 0) "None" else "${p.clippedSamples}") },
                numeric = setOf(2, 3, 4),
            )
            ui.add(Kit.text(a, "dBFS is the RMS of the samples (0 dBFS = full-scale square wave; a full-scale sine reads -3 dBFS). Clips counts clipped samples.", Tokens.Type.CAPTION, k.muted), top = 6)
            s.spl?.let { sc ->
                ui.add(head("Levels (${sc.unitTag()})"), top = 0)
                ui.table().set(
                    listOf("Spot", "Signal (dB SPL)", "Noise (dB SPL)", "Peak (dB SPL)"),
                    ix.map { i -> val p = s.positions[i]; listOf(short(p.name) + (if (i in s.excluded) "${Fmt.NB}(left out)" else ""), sc.number(p.signalRmsDbfs), sc.number(p.noiseRmsDbfs), sc.number(p.peakDbfs)) },
                    numeric = setOf(1, 2, 3),
                )
                ui.add(Kit.text(a, sc.methodLine(), Tokens.Type.CAPTION, k.muted), top = 6)
            }
            val timed = ix.filter { s.positions[it].timing.isNotEmpty() }
            if (timed.isNotEmpty()) {
                ui.add(head("Timing reference"), top = 0)
                ui.table().set(listOf("Spot", "Sweep", "Timing reference"), timed.flatMap { i -> s.positions[i].timing.map { t -> listOf(short(s.positions[i].name), t.sweep, t.text()) } })
            }
            if (s.notes.isNotEmpty()) {
                ui.add(head("Notes"), top = 0)
                s.notes.forEach { (t, text) ->
                    ui.add(Kit.text(a, text, Tokens.Type.BODY, if (t == Tone.WARN || t == Tone.ERROR) k.warn else k.ink).apply { setTextIsSelectable(true) }, top = 6)
                }
            }
        }
        sh.bar.primary("Close") { sh.dismiss() }.tag = "close"
        sheet = sh
        return sh
    }

    /** A heading inside the quality table sheet (sentence case: it names a table, as the export does). */
    private fun head(t: String): TextView = Kit.text(a, t, Tokens.Type.BODY, k.ink, medium = true).apply { setPadding(0, a.dp(14), 0, a.dp(6)) }

    /** "22-26 Hz" for the verdict line: whole numbers, one unit. */
    private fun compactSpan(lo: Double, hi: Double): String =
        if (hi < 999.5) (if (Math.round(lo) == Math.round(hi)) "${Math.round(lo)}${Fmt.NB}Hz" else "${Math.round(lo)}-${Math.round(hi)}${Fmt.NB}Hz") else DisplayFmt.hzSpan(lo, hi)
    /** Sentences joined with one full stop each, empty ones left out. */
    private fun sentences(vararg parts: String) = parts.filter { it.isNotEmpty() }.joinToString(" ") { it.trimEnd('.') + "." }
    /** An SNR as the screen prints it next to (or against) its limits: one under 20 dB or 10 dB never reads as that limit ([Fmt.dbUnderU]). */
    private fun snrU(db: Double) = Fmt.dbUnderU(db, listOf(CombinePositions.SNR_FLOOR_DB, SnrCheck.WARN_DB))
    private fun stepText(db: Double) = Fmt.withUnit(Fmt.plainDb(db).removeSuffix(".0"), "dB")
    /** A range of the quality table; one point reads as that frequency ("20.3 Hz", never "20.3 to 20.3 Hz"). */
    private fun rangeCell(r: SpotQuality.QualityRange) = if (Fmt.hzU(r.loHz) == Fmt.hzU(r.hiHz)) Fmt.hzU(r.loHz) else DisplayFmt.hzSpan(r.loHz, r.hiHz)
    private fun short(name: String) = Fmt.spot(name).removePrefix("Spot ").replace(" (", "${Fmt.NB}(")
    /** "14 of 15": the sweeps used of the spots in [ix] out of the sweeps measured; a moving mic has none. */
    private fun sweepsUsedOf(ix: List<Int>): String {
        val s = st!!
        val sw = ix.mapNotNull { i -> s.positions[i].spot?.let { sp -> sp.usedIndices.size to s.positions[i].sweeps.size } }
        return if (sw.isEmpty()) "moving mic" else "${sw.sumOf { it.first }} of ${sw.sumOf { it.second }}"
    }
    private fun sweepsUsed(p: PositionResult): String {
        val sp = p.spot ?: return if (p.mode == MeasureMode.MOVING_MIC) "Moving mic" else "-"
        return "${sp.usedIndices.size} of ${p.sweeps.size}"
    }
}
