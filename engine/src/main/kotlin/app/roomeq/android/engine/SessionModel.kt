package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.CombineResult
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.DistortionLimits
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.SpotResult
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.LegacyRate
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.core.target.TargetCurve
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqMode

enum class MeasureMode { SWEEP_SPOTS, MOVING_MIC }

/** RAW = our PEQ switched off (rest of the chain kept), for a fresh fit. REFINE = our PEQ on, for refine. */
enum class MeasureKind { RAW, REFINE }

data class SessionSettings(
    val playerId: String,
    val speakerName: String,
    /** The fit's target. A session has none at its start (a curve brings its own); this is the target the next fit starts from. */
    val target: TargetCurve = BuiltInTargets.FLAT,
    /** Text of an imported curve file, kept for the export (null for built-ins). */
    val targetImportText: String? = null,
    val mode: MeasureMode = MeasureMode.SWEEP_SPOTS,
    val sweepsPerSpot: Int = 3,
    val movingMicSeconds: Double = 45.0,
    val combineMode: CombineMode = CombineMode.SEAT,
    val mlpWeight: Double = 2.0,
    val maxFilters: Int = 10,
    /** Refine only: filters the refine may add (default 0, the user prefers adjusting the existing ones). */
    val refineMaxNewFilters: Int = 0,
    /** Pause between sweeps of a spot so the mic can be nudged a few inches. */
    val nudgePauseMs: Long = 4_000,
    /** Fit goal: the fitter adds filters only where the residual is outside +-this (REW "flatness target"), default 1.5 dB. */
    val flatnessDb: Double = DEFAULT_FLATNESS_DB,
    /** The 0 dB line is the target moved to the measurement's level over [alignLowHz, alignHighHz] (default 300 Hz-3 kHz) ... */
    val alignLowHz: Double = DEFAULT_ALIGN_LOW_HZ,
    val alignHighHz: Double = DEFAULT_ALIGN_HIGH_HZ,
    /** ... plus this manual offset in dB (default 0: unchanged). */
    val levelOffsetDb: Double = 0.0,
    /** Smoothing width multiplier for the fit (1.0 = the standard variable smoothing, 2.0 smoother, 0.5 finer). */
    val smoothingScale: Double = 1.0,
    /** Fit search (REW shelf rule, fewest filters): shelves allowed at each end, shelf gain range, narrow bass filters, RMS tolerance. */
    val allowLowShelf: Boolean = true,
    val allowHighShelf: Boolean = true,
    val shelfMaxCutDb: Double = DEFAULT_MAX_CUT_DB,
    val shelfMaxBoostDb: Double = DEFAULT_MAX_BOOST_DB,
    val narrowBass: Boolean = true,
    val rmsToleranceDb: Double = DEFAULT_RMS_TOLERANCE_DB,
    /** How far above the most accurate fit's highest leftover peak the fewest-filters fit may leave one (first choice, dB). */
    val peakAllowDb: Double = DEFAULT_PEAK_ALLOW_DB,
    /** ... and the second choice; null = the flatness goal (follows it until edited). */
    val peakAllowGoalDb: Double? = null,
    /** Distortion warning limits, % of the fundamental (defaults H2 3, H3 1, H4/H5 0.5; see core Distortion). */
    val distH2Pct: Double = 3.0,
    val distH3Pct: Double = 1.0,
    val distH45Pct: Double = 0.5,
    /** Optional time limit for the fit search, seconds; null (the default) = wait until the search finishes. */
    val fitTimeLimitSec: Int? = null,
    /**
     * The speaker's protective high-pass (Music Assistant's own high_low_pass filter), ON from the first sweep: every spot of the
     * session is measured with it, so the measurement contains its roll-off. null = none. The fit compares the measurement with the target
     * times this filter's response and never places a band below it; see [SessionMath].
     */
    val highPass: HighPass? = null,
    /**
     * The sample rate the speaker's DSP runs at (the stream's output rate; [MeasurementEngine.streamRateHz]). Every EQ calculation of the
     * session (the high-pass model, the Harman target, the fit, the predicted response, the 0 dB check) builds its biquads at this rate.
     * The default is [LegacyRate.HZ], for sessions that stored none; the app sets the session's own rate before measuring.
     */
    val eqRateHz: Double = LegacyRate.HZ,
    /** What is done with the speaker's other EQ (filters in its DSP list that are not this app's): switched off (new sessions) or kept. Fixed once the first spot is kept. */
    val otherEq: OtherEqMode = OtherEqMode.OFF,
    /** Take over a single high-pass of the user's as the app's high-pass when the values are the same (default), instead of adding a second one. */
    val adoptUserHighPass: Boolean = true,
    /** Largest boost of one filter (dB, default 3, any positive value). The combined EQ still never goes above 0 dB and the boost ringing limit still holds. */
    val maxBoostDb: Double = DEFAULT_MAX_BOOST_DB,
    /**
     * Individual sessions: lower the louder side by the measured level difference (a per-side preamp, never a boost). Used only when
     * [SideLevelDifference.supported]; default off. [maxFilters] is per side in Individual sessions (up to 20 FL + 20 FR).
     */
    val matchSideLevels: Boolean = false,
    /** Deepest cut of one filter (dB, [MIN_CUT_DB] to [DEFAULT_MAX_CUT_DB]), for a device whose own EQ has a small range. A shelf never cuts deeper either. */
    val maxCutDb: Double = DEFAULT_MAX_CUT_DB,
) {
    init {
        require(eqRateHz in 8_000.0..384_000.0) { "The stream's sample rate must be 8000 to 384000\u00A0Hz." }
        require(fitTimeLimitSec == null || fitTimeLimitSec in 5..3600) { "Time limit for fitting must be 5 to 3600 seconds" }
        require(sweepsPerSpot in 1..10) { "Sweeps per spot must be 1 to 10." }
        require(movingMicSeconds in 10.0..60.0) { "Moving-mic time must be ${DisplayFmt.sec(10.0)} to ${DisplayFmt.sec(60.0)} (the hosted pink-noise file is ${DisplayFmt.sec(70.0)} long)." }
        require(mlpWeight in 1.0..3.0) { "Main spot weight must be 1 to 3." }
        require(maxFilters in 1..20) { "Maximum filters must be 1 to 20." }
        require(maxBoostDb.isFinite() && maxBoostDb > 0.0) { "Largest boost per filter must be above ${DisplayFmt.dbWhole(0.0)}." }
        require(maxCutDb in MIN_CUT_DB..DEFAULT_MAX_CUT_DB) { "Largest cut per filter must be ${DisplayFmt.dbWhole(MIN_CUT_DB)} to ${DisplayFmt.dbWhole(DEFAULT_MAX_CUT_DB)}." }
        require(refineMaxNewFilters in 0..5) { "New filters per refine must be 0 to 5." }
        require(flatnessDb in MIN_FLATNESS_DB..MAX_FLATNESS_DB) { "Flatness goal must be ${DisplayFmt.db(MIN_FLATNESS_DB)} to ${DisplayFmt.db(MAX_FLATNESS_DB)}." }
        require(alignLowHz >= 20.0 && alignHighHz <= 20_000.0 && alignHighHz >= alignLowHz * 1.5) { "The level-alignment range must lie inside ${DisplayFmt.hzRange(20.0, 20_000.0)} and be at least half an octave wide." }
        require(levelOffsetDb in -12.0..12.0) { "Level offset must be -12 to +12${DisplayFmt.NB}dB." }
        require(smoothingScale in 0.25..4.0) { "Smoothing must be between 0.25 and 4 times the standard." }
        require(shelfMaxCutDb in 0.0..DEFAULT_MAX_CUT_DB) { "Shelf cut limit must be 0 to ${DisplayFmt.dbWhole(DEFAULT_MAX_CUT_DB)}." }
        require(shelfMaxBoostDb in 0.0..maxOf(DEFAULT_MAX_BOOST_DB, maxBoostDb)) { "Shelf boost limit must be 0 to ${DisplayFmt.dbWhole(maxOf(DEFAULT_MAX_BOOST_DB, maxBoostDb))}." }
        require(rmsToleranceDb in 0.0..1.0) { "Bass-weighted-error allowance must be 0 to ${DisplayFmt.dbWhole(1.0)}." }
        require(peakAllowDb in 0.0..6.0 && (peakAllowGoalDb == null || peakAllowGoalDb in 0.0..6.0)) { "Peak limits must be 0 to ${DisplayFmt.dbWhole(6.0)}." }
        require(distH2Pct in 0.1..30.0 && distH3Pct in 0.1..30.0 && distH45Pct in 0.1..30.0) { "Distortion limits must be ${DisplayFmt.pct(0.1)} to ${DisplayFmt.pct(30.0, trim = true)}." }
    }

    /** The second peak limit in use: the one set, or the flatness goal. */
    val peakAllowGoal: Double get() = peakAllowGoalDb ?: flatnessDb

    val distortionLimits: DistortionLimits get() = DistortionLimits(distH2Pct, distH3Pct, distH45Pct)

    companion object {
        const val DEFAULT_FLATNESS_DB = 1.5
        const val MIN_FLATNESS_DB = 0.5
        const val MAX_FLATNESS_DB = 3.0
        const val DEFAULT_ALIGN_LOW_HZ = 300.0
        const val DEFAULT_ALIGN_HIGH_HZ = 3000.0
        /** The fitter's single-filter limits (FitConfig.maxCutDb / maxBoostDb); the shelf range defaults to them. */
        const val DEFAULT_MAX_CUT_DB = 15.0
        const val MIN_CUT_DB = 1.0
        const val DEFAULT_MAX_BOOST_DB = 3.0
        const val DEFAULT_RMS_TOLERANCE_DB = 0.3
        const val DEFAULT_PEAK_ALLOW_DB = 1.0
    }
}

/** One completed position: a spot of several sweeps (power-averaged) or one moving-mic run. */
data class PositionResult(
    val name: String,
    val isMlp: Boolean,
    val mode: MeasureMode,
    val response: FrequencyResponse,
    /** Per-sweep responses of a spot (empty for moving mic). */
    val sweeps: List<FrequencyResponse>,
    val spot: SpotResult?,
    val warnings: List<String>,
    /** Capture health of the position. */
    val peakDbfs: Double,
    val clippedSamples: Int,
    val noiseRmsDbfs: Double,
    val signalRmsDbfs: Double,
    val latencyMs: Long?,
    /** Harmonic distortion of the spot (power mean of the used sweeps); null for moving mic and older sessions. */
    val distortion: DistortionResult? = null,
    /** Per sweep, the whole silent stretch before the sound (recorded, not used for the SNR). */
    val silences: List<SilentStretch> = emptyList(),
    /** The -6 dB sweep of the compression check (first spot only; not in the averages) and its result. */
    val quietSweep: FrequencyResponse? = null,
    val compression: CompressionResult? = null,
    /** Seconds of room noise recorded before each test sound and used for the SNR (3 s; null = 1 s, older). */
    val preRollSec: Double? = null,
    /** Sweep 1b of the compression check (full level again, mic not moved; first spot of a raw session only; not in the averages). */
    val repeatSweep: FrequencyResponse? = null,
    /** How long each sweep's analysis took (ms), by sweep label ("1", "1b", "1c", "2" ...; a redone one is "2 (redo)"). */
    val analysisMs: Map<String, Long> = emptyMap(),
    /** Per sweep (1, 1b, 1c, 2 ...), how it was placed in its capture: timing reference and clock offset, or sound level. */
    val timing: List<SweepTiming> = emptyList(),
    /** The high-pass the speaker had on while this position was measured (null: none). Every position of a session has the same one. */
    val highPass: HighPass? = null,
    /** What was done with the speaker's other EQ for this position and the chain that ran during its sweeps; null in files saved before 0.2.8. */
    val otherEq: OtherEqState? = null,
    /** The side this position measured in an Individual (left, then right) session; null for mono and Combined (both sides at once). */
    val side: Side? = null,
    /**
     * The second harmonic of the -6 dB sweep of the compression check (first spot only), so a bass H2 that rises sharply with
     * level can be told from one that does not ([app.roomeq.android.core.analysis.Distortion.H2_RISE_RATIO]); null where there was no such sweep and in older files.
     */
    val quietDistortion: DistortionResult? = null,
    /**
     * The spot this position belongs to: a number that stays with it for the life of the session and is never used again, so a fit names
     * its spots by it and not by their place in the list. The left and right blocks of one spot share it. 0: not numbered yet
     * ([ensureSpotIds]).
     */
    val spotId: Int = 0,
    /** Left out of the curve by the user: the sweeps are kept; the average, the findings and every new fit skip the spot. */
    val leftOut: Boolean = false,
)

/**
 * How one sweep was placed in its capture.
 *  - [method] "reference": the timing reference before the sweep was found ([atMs] after the play command, [scoreDb] above the room
 *    noise); every sweep's analysed stretch then starts at the same point relative to its reference (the same t=0). [ppm] is the
 *    clock offset from the spacing of the two references (null when the second one was not found) and [corrected] says whether the
 *    capture was resampled by it (when |ppm| > [app.roomeq.android.core.analysis.TimingReference.CORRECT_ABOVE_PPM]).
 *  - [method] "level": no timing reference was found; the sweep is placed by the sound level ([atMs] is when the
 *    sound was detected), and the clock offset was not measured.
 */
class SweepTiming(
    val sweep: String,
    val method: String,
    val atMs: Double,
    val scoreDb: Double? = null,
    val ppm: Double? = null,
    val corrected: Boolean = false,
    /** The second reference's score (dB above the room noise), when found. */
    val endScoreDb: Double? = null,
    /** The capture check of this sweep ([CaptureHealth]): gaps seen (0 = none), samples expected and got; null before 0.3.1. */
    val captureGaps: Int? = null,
    val samplesExpected: Long? = null,
    val samplesGot: Long? = null,
    /** Why an earlier capture of this sweep was thrown away and the sweep measured again (null: it was not). */
    val redoReason: String? = null,
    /** Set when the references' cross-correlation spacing was judged unreliable and the first arrivals' spacing was used (what was measured, what was used). */
    val timingNote: String? = null,
    /** Set on a sweep repeated at the end of its spot: the app waited this long (ms) and the user's tap on Ready started it. */
    val readyTapAfterMs: Long? = null,
) {
    fun withCapture(h: CaptureHealth, redo: String?) =
        SweepTiming(sweep, method, atMs, scoreDb, ppm, corrected, endScoreDb, h.gapCount, h.samplesExpected, h.samplesGot, redo, timingNote, readyTapAfterMs)
    fun afterReadyTap(waitedMs: Long) =
        SweepTiming(sweep, method, atMs, scoreDb, ppm, corrected, endScoreDb, captureGaps, samplesExpected, samplesGot, redoReason, timingNote, waitedMs)
    val found: Boolean get() = method == REFERENCE

    /** "found at 1234 ms, clock offset +42.3 ppm (corrected)", the row on the results screen (non-breaking spaces before units). */
    fun text(): String {
        val nb = '\u00A0'
        if (!found) return "not found; sweep placed by the sound level (detected at ${DisplayFmt.ms(atMs)}, less exact), clock offset not measured"
        val clock = ppm?.let { "clock offset ${"%+.1f".format(java.util.Locale.US, if (kotlin.math.abs(it) < 0.05) 0.0 else it)}${nb}ppm (${if (corrected) "corrected" else "not needed"})" }
            ?: "clock offset not measured (end reference not found)"
        return "found at ${DisplayFmt.ms(atMs)}, $clock"
    }

    companion object {
        const val REFERENCE = "reference"
        const val LEVEL = "level"
    }
}

/**
 * The silence a sweep capture recorded before its sound: from the mic start to the detected onset minus 100 ms (the 3 s pre-roll
 * plus Music Assistant's start latency). [noiseFloorDb] is its noise floor (same analysis and calibration as the SNR's, 1/6-oct
 * smoothed, on the response grid); the SNR itself uses the fixed 3 s so every sweep is comparable.
 */
class SilentStretch(val seconds: Double, val noiseFloorDb: DoubleArray?)

class LevelCheck(val noiseRmsDbfs: Double, val peakDbfs: Double, val clippedSamples: Int, val sampleRate: Int, val warnings: List<String>)

/** One row of the search's N vs fit table. */
class SearchRow(
    val structure: String, val n: Int, val weightedRmsDb: Double, val rmsDb: Double, val maxDb: Double, val minDb: Double, val summedMaxDb: Double,
    /** The filters of this row, so any filter count can be picked (empty in older sessions and for N = 0). */
    val bands: List<Band> = emptyList(),
)

/** Fit or refine outcome with everything the UI shows and Apply needs. */
class FitOutcome(
    val kind: MeasureKind,
    val combined: CombineResult,
    val freqHz: DoubleArray,
    /** Smoothed combined measurement (variable smoothing), dB. */
    val smoothedDb: DoubleArray,
    /** Target aligned to the measurement over 300 Hz-3 kHz. */
    val targetDb: DoubleArray,
    /** The EQ curve of [bands] (our filter only). */
    val eqDb: DoubleArray,
    /** Predicted corrected response = raw estimate + EQ. */
    val predictedDb: DoubleArray,
    val bands: List<Band>,
    /** Our bands that were live before this fit (refine) or empty. */
    val previousBands: List<Band>,
    /** Max of the summed EQ (our filter) on the 1/96-octave verification grid; the rule: must be <= 0.0. */
    val summedEqMaxDb: Double,
    val fitLowHz: Double,
    val fitHighHz: Double,
    val residualRmsDb: Double,
    val residualMaxDb: Double,
    val residualMinDb: Double,
    val apo: String,
    val notes: List<String>,
    /** False when no mic calibration was loaded: the result is relative to the mic, say so. */
    val calibrated: Boolean,
    /** The goal and level settings this fit used (see [SessionSettings]). */
    val flatnessDb: Double = SessionSettings.DEFAULT_FLATNESS_DB,
    val alignLowHz: Double = SessionSettings.DEFAULT_ALIGN_LOW_HZ,
    val alignHighHz: Double = SessionSettings.DEFAULT_ALIGN_HIGH_HZ,
    /** Shift that aligned the target to the measurement over the alignment range (dB), and the manual offset added on top. */
    val alignShiftDb: Double = 0.0,
    val manualOffsetDb: Double = 0.0,
    /** Level of the 0 dB line: mean of the aligned target over the alignment range (dB, re stimulus level; for refine on the raw estimate). */
    val targetLevelDb: Double = 0.0,
    val usedPositionCount: Int = 0,
    /** Things to show next to the result (a fit from 1 position). */
    val warnings: List<String> = emptyList(),
    /** Search: which option this is ("chosen", "best"; "" for refine), its structure, weighted RMS and the other option. */
    val option: String = "",
    val structureLabel: String = "",
    val weightedRmsDb: Double = Double.NaN,
    /** N vs fit for the chosen structure (where extra filters stop paying). */
    val searchTable: List<SearchRow> = emptyList(),
    /** The other two choices (peaks within the second limit, most accurate), each a full fit; empty for refine and older fits. */
    val alternatives: List<FitOutcome> = emptyList(),
    /** The fit for each filter count of [searchTable] that can be picked by tapping its row (N >= 1, row has its bands). */
    val picks: Map<Int, FitOutcome> = emptyMap(),
    /** The two peak limits this fit was made with (dB), for the names of the choices. */
    val peakAllowDb: Double = SessionSettings.DEFAULT_PEAK_ALLOW_DB,
    val peakAllowGoalDb: Double = SessionSettings.DEFAULT_FLATNESS_DB,
    val rmsToleranceDb: Double = SessionSettings.DEFAULT_RMS_TOLERANCE_DB,
    /** Points of [freqHz] the fit skipped (combined SNR < 10 dB), greyed on the graphs; null when nothing was excluded. */
    val excluded: BooleanArray? = null,
    /** "Excluded from the fit (combined SNR under 10 dB): 15-22 Hz" (inside the fit range), or null. */
    val exclusionNote: String? = null,
    /** How long the fit took (ms; 0 for a fit read from an older file) and, when it was ended early, the sentence for the fit screen. */
    val durationMs: Long = 0,
    val stoppedEarly: String? = null,
    /** The high-pass that was in the measurement and in the target of this fit (null: none). */
    val highPass: HighPass? = null,
    /** The largest boost of one filter this fit was allowed (dB), for the fit summary. */
    val maxBoostDb: Double = SessionSettings.DEFAULT_MAX_BOOST_DB,
    /** The deepest cut of one filter this fit was allowed (dB). */
    val maxCutDb: Double = SessionSettings.DEFAULT_MAX_CUT_DB,
) {
    /** Excluded spans as (from Hz, to Hz), for shading. */
    fun excludedSpans(): List<Pair<Double, Double>> {
        val e = excluded ?: return emptyList()
        val out = ArrayList<Pair<Double, Double>>()
        var a = -1
        for (i in e.indices) {
            if (e[i] && a < 0) a = i
            if (!e[i] && a >= 0) { out += freqHz[a] to freqHz[i - 1]; a = -1 }
        }
        if (a >= 0) out += freqHz[a] to freqHz[e.size - 1]
        return out
    }

    /** Name of this choice for confirmations, the log and the saved session ("Fewest filters, peaks within 1.5 dB (5 filters)"). */
    fun optionLabel() = SessionMath.optionText(option, bands.size, peakAllowDb, peakAllowGoalDb)

    /** This fit or one of its alternatives or picks by option key (null: no such choice). */
    fun choice(key: String): FitOutcome? {
        val k = SessionMath.normaliseOption(key)
        if (k == SessionMath.normaliseOption(option)) return this
        alternatives.firstOrNull { it.option == k }?.let { return it }
        return SessionMath.pickedN(k)?.let { picks[it] }
    }

    /** Ringing (T60, s) of each band, from the RBJ pole Q (see core Ringing). */
    val t60Seconds: List<Double> get() = bands.map { app.roomeq.android.core.fit.Ringing.t60Seconds(it) }

    /** "Target level (0 dB line): -35.2 dB, the target moved to the measurement's mean over 300 Hz-3 kHz (+0.0 dB manual)". */
    fun levelDescription(): String =
        "${DisplayFmt.db(targetLevelDb)} (re test-sound level): the target is moved to the measurement's mean over ${hz(alignLowHz)} to ${hz(alignHighHz)}${if (manualOffsetDb != 0.0) ", then ${DisplayFmt.dbSigned(manualOffsetDb)} manual offset" else ""}"

    companion object {
        const val ONE_POSITION_WARNING = "This fit is from 1 spot only: measure 3 to 5 spots for a result that holds across the room."
        fun hz(f: Double) = DisplayFmt.hz(f)
    }
}


/**
 * The sample rates a session was measured with (Setup "Measured with" fact, session file, export).
 * [playHz]: the rate the test sounds were made at; [captureHz]: the mic's rate (0 when not known); [source]: how [playHz] was chosen
 * ("music_assistant" = settled by what MA reports, "confirmed" = MA's report was ambiguous and the user confirmed or chose it,
 * "default" = not confirmed); [reason]: the plain-words reason; [maReport]: MA's report as one line; [maOutputHz]: the rate MA said it
 * would send the speaker; [streamOutputHz]/[resampled]: what the stream check saw; [resampleAccepted]: set when the user measured on
 * through MA's resampler.
 */
data class SessionRate(
    val playHz: Int,
    val captureHz: Int,
    val source: String,
    val reason: String,
    val maReport: String? = null,
    val maOutputHz: Int? = null,
    val streamOutputHz: Int? = null,
    val resampled: Boolean? = null,
    val resampleAccepted: String? = null,
) {
    /** "Sample rate: 44.1 kHz (from Music Assistant) · mic 48 kHz". */
    fun measuredWith(): String {
        val k = app.roomeq.android.ma.NativeRate::khz
        val how = when (source) { MUSIC_ASSISTANT -> "from Music Assistant"; CONFIRMED -> "confirmed by you"; else -> "not confirmed" }
        val mic = if (captureHz > 0 && captureHz != playHz) " \u00B7 mic ${k(captureHz)}" else ""
        val rs = if (resampled == true) " \u00B7 resampled by Music Assistant" else ""
        return "Sample rate: ${k(playHz)} ($how)$mic$rs"
    }

    companion object {
        const val MUSIC_ASSISTANT = "music_assistant"
        const val CONFIRMED = "confirmed"
        const val DEFAULT = "default"
    }
}
