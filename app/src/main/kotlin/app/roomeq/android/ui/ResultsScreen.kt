package app.roomeq.android.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.SplScale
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
import kotlin.math.max
import kotlin.math.min

/*
 * v0.2.9 Results screen: four tabs (Response / Quality / Distortion / Compression), spot chips (not on Compression: the check is one
 * result for the whole session), ONE chart at a time and a short findings list. Plain view builder: no Activity logic, no Music
 * Assistant. Build a [ResultsState] and [ResultsActions], call [ResultsScreen.bind]; taps on tabs and chips redraw by themselves.
 */

/**
 * What the Results screen shows. [positions] are the kept spots in order (an index into this list is the "position index" everywhere
 * on this screen); [settings] drive the quality checks (null = only the spots' own warnings); [rangeHz] is the fit range; [speaker] is
 * the speaker's name (used in the volume advice); [combined]/[combineError] the combine of the spots (null when there are fewer than two
 * or it failed); [compression] the session-level check (null = never made); [compressionChoice] what the user chose after a flagged
 * check (any text containing "keep" or "kept", e.g. "kept anyway", adds a "kept anyway" note); [notes] extra callouts (stream-check notes, "measured
 * with EQ on" ...) shown only in the full quality table; [excluded] the 0-based indexes of spots the user left out of the combine.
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
    /** v0.3.1, Individual: the side chips Left | Right | Both and the one selected (0, 1, 2). */
    val sideChips: Boolean = false,
    val sideSel: Int = 0,
    /** v0.3.1: facts shown at the top of Response and Quality (tone, title, line): the level difference, the Combined note. */
    val topNotes: List<Triple<Tone, String, String>> = emptyList(),
    /** v0.3.1, Both: the left and right averaged responses, overlaid on the Response chart. */
    val both: List<CurveView.Series> = emptyList(),
    /** v0.3.1, Individual: the level axis that holds both sides' responses (every spot, noise floor and combined line of each), so Left, Right and Both are drawn on one scale. Null: each chart fits its own data. */
    val sideRange: ChartRange.Range? = null,
    /** v0.3.1, Individual: "Left" / "Right", named in the chart captions. */
    val sideName: String? = null,
    /** v0.3.7: how to turn dBFS into dB SPL (an estimate from the mic file's Sens Factor, or a meter calibration); null: dBFS only. */
    val spl: SplScale? = null,
    /**
     * Individual stereo: each side's own state (name, Left then Right), so "Needs attention" covers both sides whichever chip is selected and names the side of each item.
     * Empty (Combined, or one speaker): the block reads this state's own spots.
     */
    val sideStates: List<Pair<String, ResultsState>> = emptyList(),
)

/**
 * Taps the screen reports. [onVolume] != null puts a button under volume advice (null = no button); [volumeText] is its label: "Go to the volume control" while the
 * session's conditions can still be changed, and what the host does instead once a spot is kept (the volume is then a fixed fact of the session: a new session at
 * another volume). [onFitCurve]: the pinned "Fit a curve" button (the host draws it in the shell footer).
 */
class ResultsActions(val onVolume: (() -> Unit)? = null, val onSide: ((Int) -> Unit)? = null, val onFitCurve: (() -> Unit)? = null, val volumeText: String = VOLUME_GO) {
    companion object { const val VOLUME_GO = "Go to the volume control"; const val VOLUME_NEW_SESSION = "New session at a lower volume" }
}

/**
 * The Results screen, built into [ui] by [bind]. [tab] (0 Response, 1 Quality, 2 Distortion, 3 Compression) and [spot] (0 = all spots,
 * 1..n = that spot) are public and may be set before [bind] (e.g. restored); [openSpot] jumps to a spot and tab. Tags: "tab-0..3",
 * "chip-0..n", "find-N" (findings), "quality-table" (the sheet button), "go-volume", and the "Needs attention" block above the tabs:
 * "attention-box-N" (one box per tone), "attention-title", "attention-item-N" (tap: its tab or spot), "attention-volume-N" (the volume button).
 */
class ResultsScreen(private val a: Activity, private val ui: Ui) {
    var tab = 0
    var spot = 0
    /** The open (or last opened) full quality table. */
    var sheet: Sheet? = null
        private set

    private val pal = ui.pal
    private var st: ResultsState? = null
    private var act: ResultsActions = ResultsActions()
    private var reports: List<SpotQuality.Report?> = emptyList()
    private var ranges: List<List<SpotQuality.QualityRange>> = emptyList()

    private data class F(
        val tone: Tone, val title: String, val detail: String?, val short: String = "",
        val spots: List<Int> = emptyList(), val goTab: Int? = null, val volume: Boolean = false,
        /** The fix is to turn the volume down, so the "Needs attention" block offers the volume button (the Quality tab does not: its volume finding is [volume]). */
        val volumeFix: Boolean = false,
        /** "Needs attention" only: the side chip (0 Left, 1 Right) the finding belongs to in an Individual session, and where a tap goes (tab, spot to select or -1). */
        val side: Int? = null, val go: Pair<Int, Int>? = null,
    )

    /** Shows [state] (clears the column first). Keeps [state] and [actions] for the redraws a tap causes. */
    fun bind(state: ResultsState, actions: ResultsActions = ResultsActions()) { setState(state, actions); draw() }

    /** Takes [state] without drawing (the Measure screen and the bar badges ask [verdict] / [badge] while another screen is shown). */
    fun setState(state: ResultsState, actions: ResultsActions = ResultsActions()) {
        act = actions; attentionCache = null
        load(state)
    }

    private fun load(state: ResultsState) {
        st = state
        val s = state.settings
        reports = if (s != null) state.positions.map { SpotQuality.report(it, s, state.rangeHz, state.speaker) } else emptyList()
        ranges = if (s != null) state.positions.map { SpotQuality.ranges(it, s.distortionLimits, s.highPass) } else emptyList()
    }

    private var attentionCache: List<F>? = null

    /** Selects spot [index0] (0-based) and [tab] (default Quality): a tap on a spot of the Measure screen. */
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
        val bad = s.positions.indices.any { verdict(it).first != Tone.OK } ||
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

    // ------------------------------------------------------------------------------------------------------------------ drawing

    private val tabNames = listOf("Response", "Quality", "Distortion", "Compression")
    private val H2_NAME = "2nd harmonic"

    private fun label(i: Int) = app.roomeq.android.engine.SpotNames.plain(st!!.positions[i].name)
    private fun sel(): List<Int> { val n = st!!.positions.size; return if (spot in 1..n) listOf(spot - 1) else (0 until n).toList() }
    private fun who(ix: List<Int>): String {
        val n = st!!.positions.size
        return if (n > 1 && ix.size == n) "All spots" else ResultsView.groupName(ix.map { label(it) })
    }

    private fun draw() {
        val s = st ?: return
        val n = s.positions.size
        if (spot > n) spot = 0
        ui.reset()
        val attn = attention()
        if (attn.isNotEmpty()) attentionBlock(attn)
        ui.tabs().also { if (attn.isNotEmpty()) (it.layoutParams as ViewGroup.MarginLayoutParams).topMargin = a.dp(12) }.set(tabNames, tab) { tab = it; draw() }
        // the side swatches only where the chart is coloured by side (Both on the Response tab); Left and Right colour the chart by spot
        if (s.sideChips) ui.chips().set(listOf("Left", "Right", "Both"), s.sideSel, prefix = "side",
            swatches = if (s.sideSel == 2 && tab == 0) listOf(pal.left, pal.right, null) else null) { act.onSide?.invoke(it) }
        if (s.topNotes.isNotEmpty() && (tab == 0 || tab == 1)) { val c = ui.rowCard(); s.topNotes.forEachIndexed { k, (t, title, line) -> c.finding(t, title, line, tag = "top-note-$k") } }
        if (s.sideChips && s.sideSel == 2) {
            if (tab == 0) {
                val g = ui.graph(); g.series = s.both; g.yRange = s.sideRange?.let { ChartRange.shared(it, ChartRange.of(s.both)) }; g.emptyText = "Measure a spot to see its response."
                ui.caption("Left and right, each the average of its spots. Choose Left or Right for the spots, the noise and the usable range.")
            } else ui.caption("Choose Left or Right to see that side's ${tabNames[tab].lowercase()}.")
            return
        }
        // the spot swatches only where the chart is coloured by spot (Response); Distortion is coloured by harmonic, so a spot colour there would mislead
        if (tab != 3 && n > 0) ui.chips().set(listOf("All spots") + (0 until n).map { label(it) }, spot,
            swatches = if (tab == 0) listOf<Int?>(null) + (0 until n).map { pal.spot(it) } else null) { spot = it; draw() }
        if (n == 0 && tab != 3) { ui.caption("No spots yet. Measure the first spot on the Measure screen."); return }
        when (tab) { 0 -> response(); 1 -> quality(); 2 -> distortion(); else -> compression() }
    }

    // ---- Needs attention (above the tabs, on every tab)

    /** The red and amber findings of ALL spots (not of the chip that is selected), red first. Empty: the block is not drawn. */
    private fun attention(): List<F> {
        attentionCache?.let { return it }
        val s = st ?: return emptyList()
        fun of(state: ResultsState, side: Int?, prefix: String): List<F> {
            val keep = Triple(st, reports, ranges)
            load(state)
            try {
                if (state.positions.isEmpty()) return emptyList()
                return findings(state.positions.indices.toList()).filter { it.tone == Tone.ERROR || it.tone == Tone.WARN }
                    .map { f -> f.copy(title = prefix + f.title, side = side, go = attentionTarget(f)) }
            } finally { st = keep.first; reports = keep.second; ranges = keep.third }
        }
        // Individual stereo: both sides' spots, each item named by its side (the chip selected does not hide the other side's problems)
        val all = if (s.sideStates.isNotEmpty()) s.sideStates.flatMapIndexed { i, (name, state) -> of(state, i, "$name: ") } else of(s, null, "")
        return all.also { attentionCache = it }
    }

    /** Where a tap on [f] goes as (tab, spot to select or -1 to keep the chip); null when there is nowhere to go (the combine failed: only the row is shown). */
    private fun attentionTarget(f: F): Pair<Int, Int>? {
        val tab = f.goTab ?: if (f.spots.isNotEmpty() || f.tone == Tone.WARN) 1 else return null
        val n = st!!.positions.size
        val one = f.spots.singleOrNull()
        return tab to when { tab == 3 || n < 2 -> -1; one != null -> one + 1; else -> 0 }
    }

    /** One box per tone (red first), the heading only in the first; each item taps to its tab or spot, some carry a button. */
    private fun attentionBlock(items: List<F>) {
        val rippleColor = ColorStateList.valueOf(Color.argb(50, 128, 128, 128))
        var k = 0
        var volumeButton = false   // the same fix for the volume advice and for compression: one button, on the first of them
        listOf(Tone.ERROR, Tone.WARN).map { t -> t to items.filter { it.tone == t } }.filter { it.second.isNotEmpty() }.forEachIndexed { g, (tone, list) ->
            val (bg, fg, line) = pal.tone(tone)
            val box = ui.add(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL; tag = "attention-box-$g"
                background = rounded(bg, a.dpF(12), line, a.dp(1)); setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12))
            })
            if (g == 0) box.addView(TextView(a).apply { text = "Needs attention"; textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(fg); tag = "attention-title" },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = a.dp(4) })
            list.forEachIndexed { i, f ->
                val go = f.go
                if (i > 0) box.addView(View(a).apply { setBackgroundColor(line) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(1)).apply { topMargin = a.dp(6); bottomMargin = a.dp(6) })
                val row = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(48); tag = "attention-item-$k"
                    if (go != null) {
                        isClickable = true; foreground = RippleDrawable(rippleColor, null, ColorDrawable(Color.WHITE))
                        setOnClickListener {
                            val (t, sp) = go
                            if (sp >= 0) spot = sp
                            tab = t
                            // an item of the other side: that side's chip is chosen (the host redraws with its state); else just this screen
                            if (f.side != null && f.side != st?.sideSel) { if (sp < 0) spot = 0; act.onSide?.invoke(f.side) } else draw()
                        }
                    }
                }
                row.addView(LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(a).apply { text = f.title; textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(fg) })
                    if (!f.detail.isNullOrEmpty()) addView(TextView(a).apply { text = f.detail; textSize = 14f; setTextColor(fg) })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (go != null) row.addView(TextView(a).apply { text = "\u203A"; textSize = 20f; setTextColor(fg); setPadding(a.dp(8), 0, 0, 0) })
                box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                val fix = act.onVolume
                if ((f.volume || f.volumeFix) && fix != null && !volumeButton) box.addView(Button(a).apply {
                    text = act.volumeText; tag = "attention-volume-$k"
                    Buttons.style(this, pal, false)
                    background = RippleDrawable(ColorStateList.valueOf(Color.argb(60, 128, 128, 128)), rounded(Color.TRANSPARENT, a.dpF(10), fg, a.dpF(1.5f).toInt()), null)
                    setTextColor(fg); setTypeface(typeface, Typeface.BOLD)
                    setOnClickListener { fix() }
                }.also { volumeButton = true }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(6) })
                k++
            }
        }
    }

    private fun card(items: List<F>) {
        val c = ui.rowCard()
        items.forEachIndexed { k, f ->
            val one = f.spots.singleOrNull()
            val tap: (() -> Unit)? = when {
                one != null && spot == 0 && st!!.positions.size > 1 -> { { spot = one + 1; draw() } }
                f.goTab != null -> { { tab = f.goTab; draw() } }
                else -> null
            }
            c.finding(f.tone, f.title, f.detail, tag = "find-$k", onClick = tap)
        }
    }

    // ---- Response

    private fun response() {
        val s = st!!; val ix = sel()
        val g = ui.graph()
        g.emptyText = "Measure a spot to see its response."
        val series = ArrayList<CurveView.Series>()
        val whole = ix.size == s.positions.size
        var anyNoiseFloor = false   // v0.3.5.5: the noise floor (a second smoothing of the response) is computed once per spot, not again for the key
        for (i in ix) {
            val p = s.positions[i]; val col = pal.spot(i)
            val out = i in s.excluded
            series += CurveView.Series(label(i) + if (out) " (excluded)" else "", p.response.freqHz, SessionMath.smoother.smooth(p.response.freqHz, p.response.levelDb), col, if (out) 1.2f else 2f)
            p.response.noiseFloorDb()?.let { series += CurveView.Series("", p.response.freqHz, it, pal.text2, 1.2f, dashed = true); anyNoiseFloor = true }
        }
        if (whole && s.positions.size > 1) s.combined?.let { c -> series += CurveView.Series("Combined", c.freqHz, SessionMath.smoother.smooth(c.freqHz, c.levelDb), pal.ink, 3.5f) }
        g.series = series
        g.yRange = s.sideRange?.let { ChartRange.shared(it, ChartRange.of(series)) }   // Individual: the same level axis as the other side and as Both
        g.extraKeys = if (anyNoiseFloor) listOf(CurveView.Key("Noise floor", pal.text2, dashed = true)) else emptyList()
        judged(ix)?.let { (lo, hi) -> g.fitRange = lo to hi; g.rangeLabels = "Speaker's usable range" to "Below the low-end roll-off (not judged)" }
        // low SNR: the combined response's skipped points, or the spot's own
        // v0.3.3: low signal below the high-pass or the low-end roll-off is out of range by design: it keeps the normal out-of-range hatch, not the noise one
        val hp = s.settings?.highPass
        val edge = if (whole && s.positions.size > 1 && s.combined != null)
            maxOf(hp?.frequencyHz ?: 0.0, s.settings?.let { st0 -> SessionMath.judgedRange(s.positions, s.combined, st0)?.first?.lfMinus6Hz?.takeIf { it.isFinite() } } ?: 0.0)
        else SpotQuality.snrLowEdgeHz(s.positions[ix[0]], hp)
        g.excluded = (if (whole && s.positions.size > 1 && s.combined != null) s.combined.let { c -> SessionMath.excludedMask(c)?.let { spans(c.freqHz, it) } } ?: emptyList()
        else lowSnrSpans(s.positions[ix[0]])).filter { it.second > edge }.map { maxOf(it.first, edge) to it.second }
        ui.caption((s.sideName?.let { "$it side. " } ?: "") +
            if (ix.size == 1) label(ix[0]) + (if (s.positions[ix[0]].isMlp) " · main spot" else "") + (if (ix[0] in s.excluded) " · left out of the combined response" else "") + ". Gray dashed: room noise."
            else "One line per spot" + (if (s.combined != null) ", thick line: combined" else "") + ". Gray dashed: room noise. Hatched: too noisy, the fit skips it.",
        )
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

    /** The judged range (Hz) of the selection: one spot's own, or the session's (combined) one inside the fit range. Null when unknown. */
    private fun judged(ix: List<Int>): Pair<Double, Double>? {
        val s = st!!
        if (ix.size == 1) {
            val r = reports.getOrNull(ix[0]) ?: return null
            return if (r.judgedLoHz.isFinite() && r.judgedHiHz > r.judgedLoHz) r.judgedLoHz to r.judgedHiHz else null
        }
        val set = s.settings ?: return null
        val u = SessionMath.judgedRange(s.positions, s.combined, set)?.first ?: return null
        val lo = max(s.rangeHz.first, u.lfHz); val hi = min(s.rangeHz.second, u.hfHz)
        return if (hi > lo) lo to hi else null
    }

    // ---- Quality

    private fun quality() {
        val s = st!!; val ix = sel()
        val items = findings(ix)
        card(items)
        if (items.any { it.volume }) act.onVolume?.let { f -> ui.btn(act.volumeText) { f() }.tag = "go-volume" }
        ui.btn("Show the full quality table") { qualitySheet().show() }.tag = "quality-table"
        if (s.settings == null) ui.caption("The quality checks need the session's settings.")
    }

    private fun rank(t: Tone) = when (t) { Tone.ERROR -> 0; Tone.WARN -> 1; Tone.OK -> 2; else -> 3 }

    private fun findings(ix: List<Int>): List<F> {
        val s = st!!; val ps = s.positions
        val out = ArrayList<F>()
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
                "${who(sp)} · lowest ${Fmt.dbU(worst.worst)} (limit ${stepText(worst.limit)})" + if (red) " · left out of the fit" else "",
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
                if (down) "Volume too high" else if (up) "Volume low" else "Volume",
                advSpots, volume = true,
            )
        }
        // distortion pointer
        val dist = ix.filter { reports.getOrNull(it)?.distortionWarnings?.isNotEmpty() == true }
        if (dist.isNotEmpty()) {
            val ks = dist.flatMap { reports[it]!!.distortionWarnings.map { w -> w.k } }.distinct().sorted()
            val kk = ks.joinToString(", ") { "H$it" }
            out += F(Tone.WARN, "Distortion over its limit", "${who(dist)} · $kk · see Distortion", "$kk over limit", dist, goTab = 2)
        }
        // rule 2: bass H2 over its limit that is only a note (information, no warning, no volume advice)
        val h2n = ix.filter { reports.getOrNull(it)?.distortionNotes?.isNotEmpty() == true }
        if (h2n.isNotEmpty()) out += F(Tone.INFO, "Bass H2 note", "${who(h2n)} · ${SpotQuality.noteText(h2n.flatMap { reports[it]!!.distortionNotes }.maxByOrNull { it.maxPct }!!)}", "H2 note", h2n, goTab = 2)
        // the spots against each other
        val c = s.combined
        if (s.combineError != null) out += F(Tone.ERROR, "Combining the spots failed", s.combineError, "Combine failed", goTab = null)
        if (c != null && ps.size > 1) {
            val outliers = ix.filter { ps[it].name in c.outlierPositions }
            if (outliers.isNotEmpty()) out += F(Tone.WARN, "Spots disagree", "${who(outliers)} differ${if (outliers.size == 1) "s" else ""} from the rest and ${if (outliers.size == 1) "was" else "were"} left out of the combined response", "Differs from the others", outliers)
            val mlp = ix.filter { ps[it].isMlp }
            if (c.remeasureMlp && mlp.isNotEmpty()) out += F(Tone.WARN, "Measure the main spot again", c.remeasureReasons.joinToString("; ") { app.roomeq.android.engine.SpotNames.plain(it) }.replaceFirstChar { it.uppercase() }, "Measure again", mlp)
            if (ix.size == ps.size) c.warnings.forEach { out += F(Tone.WARN, "Combining the spots", it, "Combine warning") }
            if (outliers.isEmpty() && !(c.remeasureMlp && mlp.isNotEmpty()) && (ix.size != ps.size || c.warnings.isEmpty())) {
                val med = c.spreadDb.filterIndexed { k, _ -> c.freqHz[k] in 100.0..10000.0 }.sorted().let { it.getOrNull(it.size / 2) }
                out += F(Tone.OK, "Spots agree", if (ix.size == ps.size) "No spot stands out" + (med?.let { " · median spread ${Fmt.dbU(it)}" } ?: "") else "${label(ix[0])} is in line with the others")
            }
        }
        val comp = s.compression?.result
        if (ix.size == ps.size && comp != null && (comp.status == CompressionStatus.COMPRESSES || comp.status == CompressionStatus.NOT_RELIABLE))
            out += F(Tone.WARN, if (comp.status == CompressionStatus.COMPRESSES) "Compression found" else "Compression not reliable", "See the Compression tab", if (comp.status == CompressionStatus.COMPRESSES) "Compresses" else "Compression unreliable", goTab = 3, volumeFix = comp.status == CompressionStatus.COMPRESSES)
        // anything else a spot reported
        val other = LinkedHashMap<String, MutableList<Int>>()
        for (i in ix) for (w in ps[i].warnings) {
            if (Regex("^sweep \\d+:").containsMatchIn(w) || w.startsWith("every sweep") || w.contains("clipped", true) || w.contains("timing reference", true)) continue
            other.getOrPut(w) { ArrayList() } += i
        }
        for ((w, sp) in other) out += F(Tone.WARN, "Other warning", (if (ix.size > 1) "${who(sp)} · " else "") + w, "Warning", sp)
        // left out by the user
        val ex = ix.filter { it in s.excluded }
        if (ex.isNotEmpty()) out += F(Tone.INFO, "Left out of the combined response", "${who(ex)} · excluded by you", "Left out", ex)
        // fine
        val withSweeps = ix.filter { ps[it].spot != null }
        if (withSweeps.isNotEmpty() && sweepLines.isEmpty()) out += F(Tone.OK, "Sweeps agree", "Every sweep of ${if (ix.size == ps.size && ps.size > 1) "every spot" else label(ix[0]).replaceFirstChar { it.lowercase() }} was used")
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
            val u = SessionMath.judgedRange(s.positions, s.combined, set)?.first ?: return null
            lo = max(s.rangeHz.first, u.lfHz); hi = min(s.rangeHz.second, u.hfHz); lf = u.lfMinus6Hz
        }
        if (!lo.isFinite() || !hi.isFinite()) return null
        return "Judged ${DisplayFmt.hzSpan(lo, hi)} (roll-off −6${Fmt.NB}dB at ${Fmt.hzU(lf)})" + (HighPassRules.limitNote(set.highPass, lf)?.let { " · low end: $it" } ?: "")
    }

    // ---- Distortion

    private fun distortion() {
        val s = st!!; val ix = sel(); val set = s.settings
        val g = ui.graph(); g.yLabel = "Level re fundamental (dB)"; g.emptyText = "No distortion data for this selection."
        val withD = ix.filter { s.positions[it].distortion != null }
        if (set != null && withD.isNotEmpty()) {
            g.series = distortionSeries(withD, set)
            judged(ix)?.let { (lo, hi) -> g.fitRange = lo to hi; g.rangeLabels = "Judged range (speaker's usable range)" to "Not judged (below the low-end roll-off)" }
        }
        val items = ArrayList<F>()
        val noData = ix.filter { s.positions[it].distortion == null }
        if (set == null) items += F(Tone.INFO, "No settings", "The distortion limits come with the session's settings", "")
        else if (withD.isNotEmpty()) {
            // warnings, grouped by harmonic
            val byK = LinkedHashMap<Int, MutableList<Pair<Int, app.roomeq.android.core.analysis.DistortionWarning>>>()
            for (i in withD) reports.getOrNull(i)?.distortionWarnings?.forEach { byK.getOrPut(it.k) { ArrayList() } += i to it }
            for ((k, list) in byK.toSortedMap()) {
                val worst = list.maxByOrNull { it.second.maxPct }!!.second
                val sp = list.map { it.first }.distinct()
                items += F(
                    Tone.WARN, "${SpotQuality.harmonicName(k)} over its limit",
                    (if (ix.size > 1) "${who(sp)} · " else "") + "up to ${Fmt.pctU(worst.maxPct)} at ${Fmt.hzU(worst.atHz)} (limit ${Fmt.pctU(worst.limitPct)}) · ${DisplayFmt.hzSpan(worst.fromHz, worst.toHz)}" + sweepPeakLine(sp),
                    "H$k over limit", sp,
                )
            }
            // rule 2: bass H2 over its limit but not a warning: an information line, never a warning and never a volume command
            val noteSpots = withD.filter { reports.getOrNull(it)?.distortionNotes?.isNotEmpty() == true }
            if (noteSpots.isNotEmpty()) {
                val worstN = noteSpots.flatMap { reports[it]!!.distortionNotes }.maxByOrNull { it.maxPct }!!
                items += F(Tone.INFO, "Second harmonic (H2) note", (if (ix.size > 1) "${who(noteSpots)} · " else "") + SpotQuality.noteText(worstN) + sweepPeakLine(noteSpots), "H2 note", noteSpots)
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
                val j = judged(ix)
                val cut = listOfNotNull(
                    if (j != null && j.first > s.rangeHz.first * 1.0001) "Below ${Fmt.hzU(j.first)} not judged." else null,
                    if (j != null && j.second < s.rangeHz.second / 1.0001) "Above ${Fmt.hzU(j.second)} not judged." else null,
                ).joinToString(" ")
                // the figure is the raw worst against the plain limit; bass H2 over it is exempt (rule 2), so the row says so itself
                val exempt = best?.let { it.first == H2_NAME && it.second.first > it.third } == true && noteSpots.isNotEmpty()
                val why = if (exempt) "Below ${Fmt.hzUWhole(Distortion.H2_NOTE_BELOW_HZ)} the 2nd harmonic may pass its limit: it warns only above ${Fmt.withUnit(Distortion.H2_BASS_WARN_PCT.toInt().toString(), "%")} or when it rises sharply with level." else null
                items += F(
                    Tone.OK, "No distortion warning",
                    listOfNotNull(best?.let { (n, m, lim) -> "${n.replaceFirstChar { it.uppercase() }} max ${Fmt.pctU(m.first)} at ${Fmt.hzU(m.second)} (limit ${Fmt.pctU(lim)})." }, why, cut.ifEmpty { null }).joinToString(" ").ifEmpty { null },
                    "OK",
                )
            }
        }
        if (noData.isNotEmpty()) {
            val moving = noData.any { s.positions[it].mode == MeasureMode.MOVING_MIC }
            items += F(Tone.INFO, "Distortion was not measured", (if (ix.size > 1) "${who(noData)} · " else "") + if (moving) "Not measured with pink noise." else "Saved by an older version of the app.", "")
        }
        card(items)
        ui.caption(
            if (ix.size > 1) "Worst of the spots at each frequency. H2 at 2f, H3 at 3f, shown at the fundamental f, as level under it. Shaded: judged range."
            else "H2 at 2f, H3 at 3f, shown at the fundamental f, as level under it. Shaded: judged range.",
        )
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

    /** H2, H3 and H4/H5 (the worse of the two) as level re the fundamental, the worst of [ix] at each frequency, and the limits. */
    private fun distortionSeries(ix: List<Int>, s: SessionSettings): List<CurveView.Series> {
        val first = st!!.positions[ix[0]].distortion!!
        val f = first.freqHz
        val ds = ix.map { st!!.positions[it].distortion!! }.filter { it.freqHz.size == f.size }
        fun env(ks: List<Int>): DoubleArray {
            // v0.3.5.5: the per-harmonic arrays are taken once, not once per frequency point
            val rel = ArrayList<DoubleArray>()
            for (d in ds) for (k in ks) if (k <= d.maxHarmonic) rel += d.judgedRelativeDb(k)
            return DoubleArray(f.size) { i ->
                var m = Double.NaN
                for (r in rel) { val v = r[i]; if (v.isFinite() && (m.isNaN() || v > m)) m = v }
                m
            }
        }
        val h2 = DistortionResult.db(s.distH2Pct); val h3 = DistortionResult.db(s.distH3Pct); val h45 = DistortionResult.db(s.distH45Pct)
        return buildList {
            add(CurveView.Series("H2 (2nd harmonic)", f, env(listOf(2)), pal.h2, 2.5f))
            add(CurveView.Series("H3 (3rd harmonic)", f, env(listOf(3)), pal.h3, 2.5f))
            if (ds.any { it.maxHarmonic >= 4 }) add(CurveView.Series("H4 and H5", f, env(listOf(4, 5)), pal.h45, 1.5f))
            add(CurveView.Series(ResultsView.limitLabel("H2 limit", s.distH2Pct), f, DoubleArray(f.size) { h2 }, pal.h2, 1.5f, dashed = true))
            add(CurveView.Series(ResultsView.limitLabel("H3 limit", s.distH3Pct), f, DoubleArray(f.size) { h3 }, pal.h3, 1.5f, dashed = true))
            if (ds.any { it.maxHarmonic >= 4 }) add(CurveView.Series(ResultsView.limitLabel("H4/H5 limit", s.distH45Pct), f, DoubleArray(f.size) { h45 }, pal.h45, 1.5f, dashed = true))
        }
    }

    // ---- Compression

    private fun compression() {
        val s = st!!
        val chk = s.compression
        var chart: ((CurveView) -> Unit)? = null   // drawn above the card, only when there is something to plot
        val items = ArrayList<F>()
        if (chk == null) {
            items += F(Tone.INFO, "Compression was not checked", "A new measurement checks it once, with the first spot.", "")
        } else {
            val r = chk.result
            val judgedStatus = r.status == CompressionStatus.OK || r.status == CompressionStatus.COMPRESSES || r.status == CompressionStatus.NOT_RELIABLE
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
            if (judgedStatus && r.compared > 0) {
                chart = { g ->
                  g.series = listOf(
                    CurveView.Series("Full sweep minus quiet sweep (+${stepText(r.stepDb)})", r.freqHz, r.diffDb, pal.accent, 2.5f),
                    CurveView.Series("Limit -${Fmt.dbU(r.limitDb)}", r.freqHz, DoubleArray(r.freqHz.size) { -r.limitDb }, pal.limitLine, 1.5f, dashed = true),
                )
                if (r.judgedLoHz.isFinite() && r.judgedHiHz > r.judgedLoHz) { g.fitRange = r.judgedLoHz to r.judgedHiHz; g.rangeLabels = "Judged range (speaker's usable range)" to "Not judged (below the low-end roll-off)" }
                }
            }
        }
        chart?.let { draw -> draw(ui.graph().apply { yLabel = "Difference (dB)" }) }
        card(items)
        if (items.any { it.volume }) act.onVolume?.let { f -> ui.btn(act.volumeText) { f() }.tag = "go-volume" }
        if (chart != null) ui.caption("Below 0 dB the speaker gave less at the full level than at the quiet one.")
    }

    // ------------------------------------------------------------------------------------------------------------------ sheet

    /** The full quality table for the current spot selection (a sheet: [show] it). Tables per spot, the levels, the timing reference and the notes. */
    fun qualitySheet(): Sheet {
        val s = st ?: error("bind() first")
        val ix = sel(); val set = s.settings
        val sh = ui.sheet().title("Measurement quality")
        if (set != null) sh.text("Amber: SNR under ${Fmt.withUnit(SnrCheck.WARN_DB.toInt().toString(), "dB")} or a harmonic over its limit. Red: SNR under ${Fmt.withUnit("10", "dB")}.")
        ui.within(sh.body) {
            if (set != null) for (i in ix) {
                val p = s.positions[i]
                ui.caption(label(i) + (if (p.isMlp) " · main spot" else "") + (if (i in s.excluded) " · excluded" else "")).apply { textSize = 14f; setTextColor(pal.text) }
                val rs = ranges.getOrNull(i) ?: emptyList()
                ui.table().set(
                    listOf("Range", "Problem", "Worst", "Limit"),
                    rs.map { r -> listOf(rangeCell(r), r.problem, if (r.isSnr) Fmt.dbU(r.worst) else Fmt.pctU(r.worst), if (r.isSnr) Fmt.dbU(r.limit) else Fmt.pctU(r.limit)) },
                    numeric = setOf(2, 3), empty = "No range is noisy or over a distortion limit.",
                    rowBg = rs.mapIndexed { n, r -> n to (if (r.red) pal.errBg else pal.warnBg) }.toMap(),
                )
            }
            val cr = s.compression?.result
            if (cr != null && cr.compared > 0 && cr.status != CompressionStatus.NOT_JUDGED && cr.status != CompressionStatus.SKIPPED) {
                ui.caption("Compression (whole session)").apply { textSize = 14f; setTextColor(pal.text) }
                ui.table().set(
                    listOf("Range", "Problem", "Worst", "Limit"),
                    listOf(listOf(if (cr.judgedLoHz.isFinite()) DisplayFmt.hzSpan(cr.judgedLoHz, cr.judgedHiHz) else "all", "Compression", Fmt.dbU(cr.maxAbsDb), Fmt.dbU(cr.limitDb))),
                    numeric = setOf(2, 3),
                    rowBg = if (cr.status == CompressionStatus.OK) emptyMap() else mapOf(0 to pal.warnBg),
                )
            }
            ui.caption("Levels").apply { textSize = 14f; setTextColor(pal.text) }
            ui.table().set(
                listOf("Spot", "Sweeps", "Signal (dBFS)", "Noise (dBFS)", "Peak (dBFS)", "Clips"),
                ix.map { i -> val p = s.positions[i]; listOf(short(p.name) + (if (i in s.excluded) "${Fmt.NB}(excluded)" else ""), sweepsUsed(p), Fmt.db(p.signalRmsDbfs), Fmt.db(p.noiseRmsDbfs), Fmt.db(p.peakDbfs), if (p.clippedSamples == 0) "None" else "${p.clippedSamples}") },
                numeric = setOf(2, 3, 4),
            )
            ui.caption("dBFS is the RMS of the samples (0 dBFS = full-scale square wave; a full-scale sine reads -3 dBFS). Clips counts clipped samples.")
            s.spl?.let { sc ->
                ui.caption("Levels (${sc.unitTag()})").apply { textSize = 14f; setTextColor(pal.text) }
                ui.table().set(
                    listOf("Spot", "Signal (dB SPL)", "Noise (dB SPL)", "Peak (dB SPL)"),
                    ix.map { i -> val p = s.positions[i]; listOf(short(p.name) + (if (i in s.excluded) "${Fmt.NB}(excluded)" else ""), sc.number(p.signalRmsDbfs), sc.number(p.noiseRmsDbfs), sc.number(p.peakDbfs)) },
                    numeric = setOf(1, 2, 3),
                )
                ui.caption(sc.methodLine())
            }
            val timed = ix.filter { s.positions[it].timing.isNotEmpty() }
            if (timed.isNotEmpty()) {
                ui.caption("Timing reference").apply { textSize = 14f; setTextColor(pal.text) }
                ui.table().set(listOf("Spot", "Sweep", "Timing reference"), timed.flatMap { i -> s.positions[i].timing.map { t -> listOf(short(s.positions[i].name), t.sweep, t.text()) } })
            }
            if (s.notes.isNotEmpty()) {
                ui.caption("Notes").apply { textSize = 14f; setTextColor(pal.text) }
                ui.callouts().set(s.notes)
            }
        }
        sh.secondary("Close") { sh.dismiss() }
        sheet = sh
        return sh
    }

    /** "22-26 Hz" for the verdict line: whole numbers, one unit. */
    private fun compactSpan(lo: Double, hi: Double): String =
        if (hi < 999.5) "${Math.round(lo)}-${Math.round(hi)}${Fmt.NB}Hz" else DisplayFmt.hzSpan(lo, hi)
    /** Sentences joined with one full stop each, empty ones left out. */
    private fun sentences(vararg parts: String) = parts.filter { it.isNotEmpty() }.joinToString(" ") { it.trimEnd('.') + "." }
    private fun stepText(db: Double) = Fmt.withUnit(Fmt.plainDb(db).removeSuffix(".0"), "dB")
    private fun rangeCell(r: SpotQuality.QualityRange) = DisplayFmt.hzSpan(r.loHz, r.hiHz)
    private fun short(name: String) = Fmt.spot(name).removePrefix("Spot ").replace(" (", "${Fmt.NB}(")
    private fun sweepsUsed(p: PositionResult): String {
        val sp = p.spot ?: return if (p.mode == MeasureMode.MOVING_MIC) "Moving mic" else "-"
        return "${sp.usedIndices.size} of ${p.sweeps.size}"
    }
}
