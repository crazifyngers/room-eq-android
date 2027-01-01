package app.roomeq.android.engine

import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.FitControl
import app.roomeq.android.core.fit.FitProgress
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.core.target.CurveImporter
import app.roomeq.android.core.target.LegacyNames
import app.roomeq.android.core.target.TargetCurve
import kotlinx.serialization.json.JsonObject

/** A session as kept on the phone: everything needed to redo each step after the capture without measuring again. */
enum class SessionStatus {
    /** Still open (or the app was closed or killed before "End session"): what was measured up to then is kept. */
    IN_PROGRESS,
    ENDED,
}

/** The mic calibration as loaded: the file's name as the picker showed it, its header, and every point. */
class SavedCal(val name: String?, val headerLines: List<String>, val freqHz: DoubleArray, val db: DoubleArray, val sensFactorDb: Double?) {
    fun toMicCal() = MicCal(freqHz, db, headerLines, sensFactorDb)

    companion object {
        fun of(cal: MicCal, name: String?) = SavedCal(name, cal.headerLines, cal.freqHz, cal.db, cal.sensFactorDb)
    }
}

/** The inputs of one fit besides the measurement: [settings] (target, weighting, goal, level, smoothing, max filters) and which positions were used. */
class FitParams(
    val settings: SessionSettings,
    includedPositions: List<Int>,
    /** Set for a refit of a refine pass ([RefinePass.id]): [includedPositions] then index that pass's spots, not the root's. */
    val passId: String? = null,
) {
    /**
     * Where the spots of this fit are now. A stored fit is made of [spotIds]; this is worked out from them again after a spot is deleted
     * ([syncFitSpots]), and a deleted spot is then missing from it.
     */
    var includedPositions: List<Int> = includedPositions
        internal set
    /** The [PositionResult.spotId]s the fit was made from; empty until the fit is recorded in a session. */
    var spotIds: List<Int> = emptyList()
        internal set
}

/** One fit that was computed (live or from a saved session): its parameters and the numbers and bands it produced. */
class StoredFit(
    val id: String,
    val atMs: Long,
    val kind: MeasureKind,
    val params: FitParams,
    val bands: List<Band>,
    val previousBands: List<Band>,
    val summedEqMaxDb: Double,
    val fitLowHz: Double,
    val fitHighHz: Double,
    val residualRmsDb: Double,
    val residualMaxDb: Double,
    val residualMinDb: Double,
    val notes: List<String>,
    val warnings: List<String>,
    val apo: String,
    val calibrated: Boolean,
    /** Search: "chosen" (fewest filters within tolerance, broadest Q) or "best"; "" for refine and older fits. */
    val option: String = "",
    val structureLabel: String = "",
    val weightedRmsDb: Double = Double.NaN,
    val table: List<SearchRow> = emptyList(),
    /** The other choices (peaks within the second limit, most accurate); same id and params. Files before v0.2.7 hold at most the "best" one. */
    val alternatives: List<StoredFit> = emptyList(),
    /** How long the fit took (ms; 0 = not recorded) and, when it was ended early, the sentence the fit screen shows. */
    val durationMs: Long = 0,
    val stoppedEarly: String? = null,
    /** Individual sessions: this fit is the LEFT side's ([side] L) and [right] is the right side's fit of the same curve and settings. */
    val side: Side? = null,
    val right: StoredFit? = null,
    /** The per-side gain written with this fit (the level-match trim; empty = none). */
    val sideGainDb: Map<Side, Double> = emptyMap(),
) {
    /** The node of the session tree this fit belongs to ([Curve.id] or [RefinePass.id]); "" until [syncTree] places it. */
    var nodeId: String = ""

    fun stats(): SessionMath.Stats = SessionMath.Stats(
        bands, summedEqMaxDb, fitLowHz, fitHighHz, residualRmsDb, residualMaxDb, residualMinDb, notes,
        option, structureLabel, weightedRmsDb, table, alternatives.map { it.stats() }, durationMs, stoppedEarly,
    )

    /**
     * The bands of the choice [option] exactly as Apply writes them: a picked row ("picked_N") is that row of the table, any other key
     * [optionFit]. Every view (tree, export, Apply) takes the bands from here, so they cannot disagree.
     */
    fun optionBands(option: String): List<Band> {
        val k = SessionMath.normaliseOption(option)
        SessionMath.pickedN(k)?.let { n -> table.firstOrNull { it.n == n && it.bands.size == n }?.let { return it.bands } }
        return optionFit(k).bands
    }

    /** The EQ the choice [option] writes: mono bands, or the left and right bands with the per-side gain. */
    fun eqFor(option: String): AppEq {
        val r = right ?: return AppEq(optionBands(option))
        return AppEq(optionBands(option), r.optionBands(option), sideGainDb)
    }

    /** This fit or one of its alternatives by option key (falls back to this one when there is no such choice, e.g. a picked row). */
    fun optionFit(option: String): StoredFit {
        val k = SessionMath.normaliseOption(option)
        return if (k == SessionMath.normaliseOption(this.option)) this else alternatives.firstOrNull { SessionMath.normaliseOption(it.option) == k } ?: this
    }
}

/** Something that happened to the speaker or the session after the capture: apply, undo, preset, the stale-guard choice. Times are epoch ms. */
class SessionEvent(val atMs: Long, val type: String, val fitId: String?, val detail: String, val option: String? = null)

class SavedSession(
    val id: String,
    val createdAtMs: Long,
    var updatedAtMs: Long,
    val appVersion: String,
    val appVersionCode: Int?,
    val playerId: String,
    val speakerName: String,
    /** Speaker volume Music Assistant reported when the session was confirmed ("?" if unknown). */
    var volumeText: String,
    val kind: MeasureKind,
    var status: SessionStatus,
    /** The settings of the measurement (mode, sweeps, ...) and the last fit settings used. */
    var settings: SessionSettings,
    var cal: SavedCal? = null,
    /** The player's whole DSP config while the measurement ran (this app's filter off for RAW, on for REFINE). */
    var dspDuring: JsonObject? = null,
    /** Where this app's filter sat in [dspDuring] (null: none). */
    var ourIndexDuring: Int? = null,
    /** RAW only: whether this app's filter was switched off for the measurement. */
    var ourFilterSwitchedOff: Boolean = false,
    /** REFINE only: this app's bands that were on during the measurement. */
    var currentBands: List<Band>? = null,
    val positions: MutableList<PositionResult> = mutableListOf(),
    val fits: MutableList<StoredFit> = mutableListOf(),
    val events: MutableList<SessionEvent> = mutableListOf(),
    var levelCheck: LevelCheck? = null,
    /** How the dB SPL numbers of this session were made (estimate from the Sens Factor, or calibrated with a meter) and the mic-drift note, if any; null: none (no Sens Factor, or an older file). */
    var spl: SplRecord? = null,
    /** "Measure anyway" was chosen: what Music Assistant did not confirm. */
    var measureAnyway: String? = null,
    var streamLine: String? = null,
    /** The session log lines (HH:mm:ss text) up to the last save. */
    var log: List<String> = emptyList(),
    var phone: String = "",
    var captureInfo: String = "",
    var maServer: String = "",
    /** Sha256 of the test sound files that were played (name -> hash); empty in sessions saved before 0.3.0. */
    var stimuliSha256: Map<String, String> = emptyMap(),
    /** The sample rates the session was measured with; null for sessions saved before 0.3.1 (those were 48 kHz). */
    var sampleRate: SessionRate? = null,
    /** True for a session read from a file made on another install (or before a reinstall). */
    var imported: Boolean = false,
    /** The format this session was read from ("room-eq-session-2" sessions have no distortion or compression data). */
    var readFormat: String = SessionFile.FORMAT,
    /** The distortion judging rule the file was saved with (1 when the file has none). It is always judged again with the current rule from the stored curves. */
    var savedDistortionRule: Int = app.roomeq.android.core.analysis.Distortion.RULE_VERSION,
    /** What was done with the speaker's other EQ in this session (filters switched off, chain that ran); null before the first prepare and in older files. */
    var otherEqState: OtherEqState? = null,
    /** False for a file saved before 0.2.8 (no record): it is read as "Keep". */
    var otherEqRecorded: Boolean = true,
    /** The curves fitted to this session's raw sweeps (a branch each), in the order they were added. See SessionTree.kt. */
    val curves: MutableList<Curve> = mutableListOf(),
    /** Refine passes of all curves, in the order measured; each belongs to one curve and chains after that curve's previous pass. */
    val passes: MutableList<RefinePass> = mutableListOf(),
    /** The compression check, a result of the session (spot 1 sweeps 1, 1b, 1c), not of a spot. Null: not run or not stored. */
    var compressionCheck: CompressionCheck? = null,
    /** False for a session read from a v3 file (it was migrated), true for one written by this version. */
    var migratedFromV3: Boolean = false,
    /** Mono / combined / individual (see Stereo.kt). Sessions saved before 0.3.1 read as mono (or combined when MA said stereo). */
    var channelMode: ChannelMode = ChannelMode.MONO,
    /** Music Assistant's output_channels at the start of the session (null: not read, older file). */
    var outputChannels: String? = null,
    /** The user's answer for this player ("one" / "two_sides"), when asked. */
    var speakerLayout: String? = null,
    /** Individual: the check after the first spot (silent side / same sides), null before it ran. */
    var sideCheck: SideCheck? = null,
    /** Individual: the compression check of each side (run once per side at the start, mic untouched). */
    val compressionBySide: MutableMap<Side, CompressionCheck> = linkedMapOf(),
) {
    /** The number the next new spot gets ([PositionResult.spotId]); saved, so a deleted spot's number is never used again. */
    var nextSpotId: Int = 1
    /** The spot [sideCheck] was made with ([PositionResult.spotId]); 0 with no side check. */
    var sideCheckSpot: Int = 0
    /** The spot the compression check was made with has been deleted, and the check with it. */
    var compressionCheckDeleted: Boolean = false

    /** The level matches of this session's preset set, oldest first (see [ComparisonRecords.kt]). Empty in older files. */
    val levelMatches: MutableList<LevelMatchRecord> = mutableListOf()

    /** Adds a level-match attempt (saved or not); an attempt with the same start time is replaced and only the newest [LEVEL_MATCH_ATTEMPTS_KEPT] are kept. */
    fun addLevelMatch(r: LevelMatchRecord) = levelMatches.addAttempt(r)

    /** The sighted A/B and blind ABX runs of this session, oldest first. Empty in older files. */
    val comparisons: MutableList<ComparisonRunRecord> = mutableListOf()

    /** The positions of one side (Individual), or all of them (mono / Combined, [side] null). */
    fun positionsOf(side: Side?): List<PositionResult> = if (side == null) positions else positions.filter { it.side == side }

    /** Indices into [positions] of one side's spots (all when [side] is null). */
    fun indicesOf(side: Side?): List<Int> = positions.indices.filter { side == null || positions[it].side == side }

    /** Individual: the right-minus-left level difference over the spots in use (null when not Individual or no pair). */
    fun sideLevelDifference(): SideLevelDifference? =
        if (channelMode != ChannelMode.INDIVIDUAL) null else SideLevelDifference.of(usedPositions(Side.L), usedPositions(Side.R), settings.alignLowHz, settings.alignHighHz)

    /** The compression check of [side] (Individual) or of the session. */
    fun compressionOf(side: Side?): CompressionCheck? = if (side == null) compressionCheck else compressionBySide[side]

    /** Shown for a session saved before 0.2.8: its measurements were taken with the speaker's other EQ left on. */
    val otherEqNote: String? get() = if (otherEqRecorded) null else OtherEqRules.OLD_FILE_NOTE

    /** The record of the other EQ: the session's own, else the newest position's. */
    val otherEq: OtherEqState? get() = otherEqState ?: positions.lastOrNull { it.otherEq != null }?.otherEq

    /** Shown for a session saved before v0.2.5. */
    val olderFormatNote: String? get() = if (readFormat == SessionFile.FORMAT && (positions.isEmpty() || positions.any { it.preRollSec != null })) null else
        "Saved by an older version of the app (file format ${readFormat}): it has no distortion or compression data, and its signal-to-noise ratio comes from a 1\u00A0s noise capture."

    val micCal: MicCal? get() = cal?.toMicCal()

    /** True when this exact fit (same fit id and choice) was already applied in this session. */
    fun isReapply(fitId: String?, option: String?): Boolean =
        events.any { it.type == EVENT_APPLY && it.fitId == fitId && it.option?.let { k -> SessionMath.normaliseOption(k) } == option?.let { k -> SessionMath.normaliseOption(k) } }

    /** Adds a line to [log] stamped like the live event log ("h:mm:ss AM text"), for something that changed the file after the live session ended. */
    fun addLog(atMs: Long, text: String, zone: java.util.TimeZone = java.util.TimeZone.getDefault()) {
        val fmt = java.text.SimpleDateFormat("h:mm:ss a", java.util.Locale.US).apply { timeZone = zone }
        log = log + "${fmt.format(atMs)} ${text.replace(Regex("\\s*[\\r\\n]+\\s*"), " | ")}"
    }

    /** "yes", "no": did any Apply of this session write to the speaker (and it was not undone afterwards by an Undo event). */
    val applied: Boolean get() = events.lastOrNull { it.type == EVENT_APPLY || it.type == EVENT_UNDO }?.type == EVENT_APPLY

    companion object {
        /** A fit started, finished, was cancelled or ended early (detail = the log line). */
        const val EVENT_FIT = "fit"
        const val EVENT_APPLY = "apply"
        const val EVENT_UNDO = "undo"
        const val EVENT_PRESET = "preset"
        const val EVENT_STALE = "stale-guard"
        /** The compression check fired and the user chose: detail "kept anyway: ..." or "stopped: ...". */
        const val EVENT_COMPRESSION = "compression"
        /** The user switched filters this app had switched off back on (detail = what was switched on / not found). */
        const val EVENT_OTHER_EQ_ON = "other-eq-on"
    }
}

/** The list row of a session: cheap to read without decoding any curve. */
class SessionSummary(
    val id: String, val createdAtMs: Long, val updatedAtMs: Long, val speakerName: String, val playerId: String, val kind: MeasureKind,
    val status: SessionStatus, val positions: Int, val targetName: String, val applied: Boolean, val fits: Int, val appVersion: String,
    /** The option key the last Apply wrote (see [SessionMath.OPTION_TIGHT]; "chosen" and "best" of v0.2.6 files read as the new keys), or null. */
    val appliedOption: String? = null,
    /** The same in words, "Fewest filters, peaks within 1.5 dB (5 filters)" (null in older files). */
    val appliedLabel: String? = null,
    /** The number of curves (null in files before the tree). */
    val curves: Int? = null,
    /** When the EQ on the speaker (by this session's records) was applied; null when nothing of this session is on it or in older files. */
    val appliedAtMs: Long? = null,
) {
    /** \"New measurement\" / \"Refine\" (the Type of the session). */
    val typeText: String get() = if (kind == MeasureKind.RAW) "New measurement" else "Refine"

    /** The Applied line of the sessions list and the session page: \"No\", or \"Yes (<fit name>)\". */
    val appliedText: String get() = when {
        !applied -> "No"
        appliedLabel != null -> "Yes (${SessionMath.withoutCount(appliedLabel)})"
        appliedOption != null -> "Yes (${SessionMath.optionName(appliedOption, 0, SessionSettings.DEFAULT_PEAK_ALLOW_DB, SessionSettings.DEFAULT_FLATNESS_DB)})"
        else -> "Yes"
    }
}

/** Built-in curves by name, or an imported curve from its text. */
object TargetResolver {
    fun resolve(name: String, importText: String?, sampleRate: Double): TargetCurve =
        if (importText != null) CurveImporter.parse(importText, name).curve
        else LegacyNames.migrate(name).let { n -> BuiltInTargets.all(sampleRate).firstOrNull { it.name == n } } ?: throw IllegalArgumentException("unknown target curve \"$name\"")
}

/** Redo a fit from a saved session: no capture, no speaker. */
object Retune {
    fun combine(s: SavedSession, p: FitParams) = SessionMath.combine(positionsOf(s, p), p.settings, s.micCal)

    fun positionsOf(s: SavedSession, p: FitParams): List<PositionResult> {
        require(p.includedPositions.isNotEmpty()) { "Include at least one spot." }
        val from = s.positionsOf(p)
        return p.includedPositions.map { i -> from.getOrNull(i) ?: throw IllegalArgumentException("no spot ${i + 1} in this session") }
    }

    /** A fresh fit (RAW) or refine (REFINE sessions: the EQ that was on during the measurement is removed first, as in the live session). */
    fun fit(s: SavedSession, p: FitParams, control: FitControl? = null, progress: ((FitProgress) -> Unit)? = null): FitOutcome {
        val c = combine(s, p)
        // A refit of a refine pass refines the EQ that was on during that pass (of the side its spots measured)
        p.passId?.let { pid -> return SessionMath.refine(c, p.settings, s.micCal, s.pass(pid)!!.appliedEq.side(sideOf(s, p) ?: Side.L)) }
        return when (s.kind) {
            MeasureKind.RAW -> SessionMath.fit(c, p.settings, s.micCal, control, progress)
            MeasureKind.REFINE -> SessionMath.refine(
                c, p.settings, s.micCal,
                s.currentBands ?: throw IllegalStateException("This refine session has no record of the fit that was on during the measurement, so it cannot be re-fitted."),
            )
        }
    }

    /** The one side all of [p]'s spots measured (Individual), else null. */
    fun sideOf(s: SavedSession, p: FitParams): Side? = positionsOf(s, p).map { it.side }.distinct().singleOrNull()

    /** [p] narrowed to the spots of [side] (indices into the same list: the root's or the pass's). */
    fun sideParams(s: SavedSession, p: FitParams, side: Side): FitParams {
        val from = s.positionsOf(p)
        val idx = p.includedPositions.filter { from.getOrNull(it)?.side == side }
        require(idx.isNotEmpty()) { "No ${side.word.lowercase()} spot to fit." }
        return FitParams(p.settings, idx, p.passId)
    }

    /** The two fits of an Individual curve and the per-side gain (level-match trim) they are applied with. */
    class StereoOutcome(val left: FitOutcome, val right: FitOutcome, val paramsLeft: FitParams, val paramsRight: FitParams, val gainDb: Map<Side, Double>) {
        fun side(side: Side) = if (side == Side.L) left else right
    }

    /**
     * Individual sessions: fits each side to its own spots (its own averaged response and 0 dB line), left first, with the same settings
     * ([SessionSettings.maxFilters] is per side). [progress] gets the side and its position (1 or 2 of 2) with the search's progress. The trim is the
     * [SideLevelDifference] of the spots used when [SessionSettings.matchSideLevels] is on and the data supports it, else none.
     * Only an explicit call fits: nothing in the engine starts a fit by itself.
     */
    fun fitSides(s: SavedSession, p: FitParams, control: FitControl? = null, progress: ((SideFitProgress) -> Unit)? = null): StereoOutcome {
        val pl = sideParams(s, p, Side.L); val pr = sideParams(s, p, Side.R)
        val l = fit(s, pl, control, progress?.let { cb -> { fp: FitProgress -> cb(SideFitProgress(Side.L, 1, 2, fp)) } })
        if (control?.cancelled == true) throw java.util.concurrent.CancellationException("fit stopped")
        val r = fit(s, pr, control, progress?.let { cb -> { fp: FitProgress -> cb(SideFitProgress(Side.R, 2, 2, fp)) } })
        // a refine pass keeps the per-side gain that was on while it was measured (it adjusts bands only)
        val gain = if (p.passId != null) s.pass(p.passId)!!.appliedGainDb else if (!p.settings.matchSideLevels) emptyMap() else {
            val from = s.positionsOf(p)
            SideLevelDifference.of(pl.includedPositions.map { from[it] }, pr.includedPositions.map { from[it] }, p.settings.alignLowHz, p.settings.alignHighHz)
                ?.takeIf { it.supported }?.trimDb() ?: emptyMap()
        }
        return StereoOutcome(l, r, pl, pr, gain)
    }

    fun toStoredStereo(id: String, atMs: Long, o: StereoOutcome): StoredFit =
        toStored(id, atMs, o.paramsLeft, o.left, side = Side.L, right = toStored(id, atMs, o.paramsRight, o.right, side = Side.R), gainDb = o.gainDb)

    /**
     * The curves of a stored fit, without fitting again. A spot left out since is still drawn (the curve is what was fitted); a deleted one
     * has no sweeps any more, and when all of the fit's spots are gone the spots in use stand in, or, with none in use (a refine pass), the
     * ones it still has (the screen says so, [fitSpotsChange]).
     */
    fun show(s: SavedSession, f: StoredFit): FitOutcome {
        val p = if (f.params.includedPositions.isNotEmpty()) f.params else {
            val from = s.positionsOf(f.params)
            val ofSide = from.indices.filter { f.side == null || from[it].side == f.side }
            FitParams(f.params.settings, ofSide.filter { !from[it].leftOut }.ifEmpty { ofSide }, f.params.passId)
        }
        return SessionMath.rebuild(f.kind, combine(s, p), f.params.settings, s.micCal, f.previousBands, f.stats())
    }

    fun toStored(id: String, atMs: Long, p: FitParams, o: FitOutcome, side: Side? = null, right: StoredFit? = null, gainDb: Map<Side, Double> = emptyMap()): StoredFit = StoredFit(
        id, atMs, o.kind, p, o.bands, o.previousBands, o.summedEqMaxDb, o.fitLowHz, o.fitHighHz,
        o.residualRmsDb, o.residualMaxDb, o.residualMinDb, o.notes, o.warnings, o.apo, o.calibrated,
        o.option, o.structureLabel, o.weightedRmsDb, o.searchTable, o.alternatives.map { toStored(id, atMs, p, it, side) },
        o.durationMs, o.stoppedEarly, side, right, gainDb,
    )
}

/** The progress of one side's search in a two-side fit ("Left 1/2 · ..."). */
class SideFitProgress(val side: Side, val index: Int, val total: Int, val progress: FitProgress) {
    fun text(elapsedMs: Long): String = "${side.word} $index/$total \u00B7 " + progress.text(elapsedMs)
}
