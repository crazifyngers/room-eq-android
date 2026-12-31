package app.roomeq.android.ui

import android.content.Context
import android.content.SharedPreferences
import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.engine.SessionSettings

/*
 * The user's fit defaults (Settings › New curves start with, redesign 2026-12): what a new curve's fit settings start from, what "Reset" in
 * a curve's fit settings goes back to, and the distortion limits a new session starts with. Kept in their own preferences file under keys
 * no older build used. With nothing saved every value is the built-in one (the SessionSettings defaults), so nothing changes until the
 * user saves.
 */

/** The ranges the fit settings sheet allows, the same as before the redesign (SessionSettings checks each one again). */
object FitLimits {
    /** Max filters, per channel (per side on Individual sessions); stepper of 1. */
    const val MIN_FILTERS = 1
    const val MAX_FILTERS = 20
    /** Flatness goal (± dB), stepper of 0.5. */
    const val MIN_FLATNESS_DB = SessionSettings.MIN_FLATNESS_DB
    const val MAX_FLATNESS_DB = SessionSettings.MAX_FLATNESS_DB
    const val FLATNESS_STEP_DB = 0.5
    /** Max boost per filter: the stepper goes 1 dB at a time up to 12 dB (any value above 0 dB is valid). */
    const val MAX_BOOST_STEP_DB = 1.0
    const val MAX_BOOST_STEPPER_MIN_DB = 1.0
    const val MAX_BOOST_STEPPER_MAX_DB = 12.0
    /** Max cut per filter: 1 to 15 dB, the stepper in steps of 1 (any value in the range can be typed). */
    const val MAX_CUT_STEP_DB = 1.0
    const val MIN_MAX_CUT_DB = SessionSettings.MIN_CUT_DB
    const val MAX_MAX_CUT_DB = SessionSettings.DEFAULT_MAX_CUT_DB
    /** Main spot weight (×). */
    const val MIN_MLP_WEIGHT = 1.0
    const val MAX_MLP_WEIGHT = 3.0
    /** Level alignment (Hz): from at least 20 Hz, to at most 20 kHz, and "to" at least 1.5 × "from". */
    const val MIN_ALIGN_HZ = 20.0
    const val MAX_ALIGN_HZ = 20_000.0
    const val MIN_ALIGN_RATIO = 1.5
    /** Level offset (dB). */
    const val MIN_OFFSET_DB = -12.0
    const val MAX_OFFSET_DB = 12.0
    /** Shelf: deepest cut 0 to 15 dB; largest boost 0 dB to the larger of 3 dB and the max boost per filter. */
    const val MAX_SHELF_CUT_DB = 15.0
    /** Bass-weighted error allowance (dB). */
    const val MAX_TOLERANCE_DB = 1.0
    /** The two peak limits for "Fewest filters" (dB); the second may be empty (it then follows the flatness goal). */
    const val MAX_PEAK_ALLOW_DB = 6.0
    /** Time limit for fitting (s), when it is on. */
    const val MIN_TIME_LIMIT_S = 5
    const val MAX_TIME_LIMIT_S = 3600
    const val DEFAULT_TIME_LIMIT_S = 30
    /** Distortion limits (%), each harmonic. */
    const val MIN_DIST_PCT = 0.1
    const val MAX_DIST_PCT = 30.0

    fun maxShelfBoostDb(maxBoostDb: Double) = maxOf(SessionSettings.DEFAULT_MAX_BOOST_DB, maxBoostDb)
}

/** A default for every setting of the fit settings sheet. [applyTo] puts them on a curve's settings; the rest of those settings is kept. */
data class FitDefaults(
    val maxFilters: Int,
    val flatnessDb: Double,
    val maxBoostDb: Double,
    val combineMode: CombineMode,
    val allowLowShelf: Boolean,
    val allowHighShelf: Boolean,
    val mlpWeight: Double,
    val alignLowHz: Double,
    val alignHighHz: Double,
    val levelOffsetDb: Double,
    val smoothingScale: Double,
    val narrowBass: Boolean,
    val shelfMaxCutDb: Double,
    val shelfMaxBoostDb: Double,
    val peakAllowDb: Double,
    val peakAllowGoalDb: Double?,
    val rmsToleranceDb: Double,
    val fitTimeLimitSec: Int?,
    val matchSideLevels: Boolean,
    val maxCutDb: Double = SessionSettings.DEFAULT_MAX_CUT_DB,
) {
    /** [s] with every fit setting set to these defaults (target, measurement conditions and distortion limits stay as they are). */
    fun applyTo(s: SessionSettings): SessionSettings = s.copy(
        maxFilters = maxFilters, flatnessDb = flatnessDb, maxBoostDb = maxBoostDb, combineMode = combineMode,
        allowLowShelf = allowLowShelf, allowHighShelf = allowHighShelf, mlpWeight = mlpWeight,
        alignLowHz = alignLowHz, alignHighHz = alignHighHz, levelOffsetDb = levelOffsetDb, smoothingScale = smoothingScale,
        narrowBass = narrowBass, shelfMaxCutDb = shelfMaxCutDb, shelfMaxBoostDb = shelfMaxBoostDb,
        peakAllowDb = peakAllowDb, peakAllowGoalDb = peakAllowGoalDb, rmsToleranceDb = rmsToleranceDb,
        fitTimeLimitSec = fitTimeLimitSec, matchSideLevels = matchSideLevels, maxCutDb = maxCutDb,
    )

    /** Null when these defaults make valid settings, else the reason (the same check as a curve's settings). */
    fun problem(): String? = try { applyTo(BASE); null } catch (e: IllegalArgumentException) { e.message ?: "Not a valid setting" }

    companion object {
        /** Settings with every built-in value (the player and speaker are placeholders, never used). */
        internal val BASE = SessionSettings("", "")

        /** The fit settings of [s] as defaults. */
        fun of(s: SessionSettings) = FitDefaults(
            s.maxFilters, s.flatnessDb, s.maxBoostDb, s.combineMode, s.allowLowShelf, s.allowHighShelf, s.mlpWeight,
            s.alignLowHz, s.alignHighHz, s.levelOffsetDb, s.smoothingScale, s.narrowBass, s.shelfMaxCutDb, s.shelfMaxBoostDb,
            s.peakAllowDb, s.peakAllowGoalDb, s.rmsToleranceDb, s.fitTimeLimitSec, s.matchSideLevels, s.maxCutDb,
        )

        /** The built-in values: what a curve started with before fit defaults existed. */
        val BUILT_IN: FitDefaults = of(BASE)
    }
}

/** The default distortion limits (%) of a new session: H2, H3, and H4 and H5 together. */
data class DistortionDefaults(val h2Pct: Double, val h3Pct: Double, val h45Pct: Double) {
    fun applyTo(s: SessionSettings): SessionSettings = s.copy(distH2Pct = h2Pct, distH3Pct = h3Pct, distH45Pct = h45Pct)

    /** Null when valid, else the reason. */
    fun problem(): String? = try { applyTo(FitDefaults.BASE); null } catch (e: IllegalArgumentException) { e.message ?: "Not a valid limit" }

    companion object {
        fun of(s: SessionSettings) = DistortionDefaults(s.distH2Pct, s.distH3Pct, s.distH45Pct)
        val BUILT_IN: DistortionDefaults = of(FitDefaults.BASE)
    }
}

/**
 * Reads and writes the defaults. Every value has its own key in the file [FILE] (all keys start with "default."); a key that is missing or
 * cannot be read gives the built-in value of that setting, and a set that does not make valid settings as a whole gives the built-in set.
 */
class DefaultsStore(private val prefs: SharedPreferences) {

    fun fit(): FitDefaults {
        val b = FitDefaults.BUILT_IN
        val d = FitDefaults(
            maxFilters = int(K_MAX_FILTERS) ?: b.maxFilters,
            flatnessDb = dbl(K_FLATNESS) ?: b.flatnessDb,
            maxBoostDb = dbl(K_MAX_BOOST) ?: b.maxBoostDb,
            combineMode = str(K_COMBINE)?.let { n -> CombineMode.entries.firstOrNull { it.name == n } } ?: b.combineMode,
            allowLowShelf = bool(K_LOW_SHELF) ?: b.allowLowShelf,
            allowHighShelf = bool(K_HIGH_SHELF) ?: b.allowHighShelf,
            mlpWeight = dbl(K_MLP) ?: b.mlpWeight,
            alignLowHz = dbl(K_ALIGN_LOW) ?: b.alignLowHz,
            alignHighHz = dbl(K_ALIGN_HIGH) ?: b.alignHighHz,
            levelOffsetDb = dbl(K_OFFSET) ?: b.levelOffsetDb,
            smoothingScale = dbl(K_SMOOTHING) ?: b.smoothingScale,
            narrowBass = bool(K_NARROW_BASS) ?: b.narrowBass,
            shelfMaxCutDb = dbl(K_SHELF_CUT) ?: b.shelfMaxCutDb,
            shelfMaxBoostDb = dbl(K_SHELF_BOOST) ?: b.shelfMaxBoostDb,
            peakAllowDb = dbl(K_PEAK) ?: b.peakAllowDb,
            peakAllowGoalDb = if (prefs.contains(K_PEAK_GOAL)) str(K_PEAK_GOAL)?.toDoubleOrNull() else b.peakAllowGoalDb,
            rmsToleranceDb = dbl(K_TOLERANCE) ?: b.rmsToleranceDb,
            fitTimeLimitSec = if (prefs.contains(K_TIME_LIMIT)) str(K_TIME_LIMIT)?.toIntOrNull() else b.fitTimeLimitSec,
            matchSideLevels = bool(K_MATCH_SIDES) ?: b.matchSideLevels,
            maxCutDb = dbl(K_MAX_CUT) ?: b.maxCutDb,
        )
        return if (d.problem() == null) d else b
    }

    /** Saves [d] (throws IllegalArgumentException, saving nothing, when it does not make valid settings). */
    fun saveFit(d: FitDefaults) {
        d.problem()?.let { throw IllegalArgumentException(it) }
        prefs.edit()
            .putInt(K_MAX_FILTERS, d.maxFilters).putString(K_FLATNESS, d.flatnessDb.toString()).putString(K_MAX_BOOST, d.maxBoostDb.toString())
            .putString(K_COMBINE, d.combineMode.name).putBoolean(K_LOW_SHELF, d.allowLowShelf).putBoolean(K_HIGH_SHELF, d.allowHighShelf)
            .putString(K_MLP, d.mlpWeight.toString()).putString(K_ALIGN_LOW, d.alignLowHz.toString()).putString(K_ALIGN_HIGH, d.alignHighHz.toString())
            .putString(K_OFFSET, d.levelOffsetDb.toString()).putString(K_SMOOTHING, d.smoothingScale.toString()).putBoolean(K_NARROW_BASS, d.narrowBass)
            .putString(K_SHELF_CUT, d.shelfMaxCutDb.toString()).putString(K_SHELF_BOOST, d.shelfMaxBoostDb.toString())
            .putString(K_PEAK, d.peakAllowDb.toString()).putString(K_PEAK_GOAL, d.peakAllowGoalDb?.toString() ?: "")
            .putString(K_TOLERANCE, d.rmsToleranceDb.toString()).putString(K_TIME_LIMIT, d.fitTimeLimitSec?.toString() ?: "")
            .putBoolean(K_MATCH_SIDES, d.matchSideLevels).putString(K_MAX_CUT, d.maxCutDb.toString())
            .apply()
    }

    fun distortion(): DistortionDefaults {
        val b = DistortionDefaults.BUILT_IN
        val d = DistortionDefaults(dbl(K_H2) ?: b.h2Pct, dbl(K_H3) ?: b.h3Pct, dbl(K_H45) ?: b.h45Pct)
        return if (d.problem() == null) d else b
    }

    /** Saves [d] (throws IllegalArgumentException, saving nothing, when a limit is outside 0.1 % to 30 %). */
    fun saveDistortion(d: DistortionDefaults) {
        d.problem()?.let { throw IllegalArgumentException(it) }
        prefs.edit().putString(K_H2, d.h2Pct.toString()).putString(K_H3, d.h3Pct.toString()).putString(K_H45, d.h45Pct.toString()).apply()
    }

    /** True when the user saved fit defaults (the Settings row then says so). */
    val hasFit: Boolean get() = FIT_KEYS.any { prefs.contains(it) }
    val hasDistortion: Boolean get() = DIST_KEYS.any { prefs.contains(it) }

    /** Forgets every saved default (back to the built-in values). */
    fun clear() { prefs.edit().apply { (FIT_KEYS + DIST_KEYS).forEach { remove(it) } }.apply() }
    /** Forgets the saved fit defaults only (saving the built-in values does this, so the Settings row says "The built-in values"). */
    fun clearFit() { prefs.edit().apply { FIT_KEYS.forEach { remove(it) } }.apply() }
    /** Forgets the saved distortion limits only. */
    fun clearDistortion() { prefs.edit().apply { DIST_KEYS.forEach { remove(it) } }.apply() }

    private fun str(k: String): String? = runCatching { prefs.getString(k, null) }.getOrNull()
    private fun dbl(k: String): Double? = str(k)?.toDoubleOrNull()?.takeIf { it.isFinite() }
    private fun int(k: String): Int? = if (prefs.contains(k)) runCatching { prefs.getInt(k, 0) }.getOrNull() else null
    private fun bool(k: String): Boolean? = if (prefs.contains(k)) runCatching { prefs.getBoolean(k, false) }.getOrNull() else null

    companion object {
        /** The preferences file (no other part of the app uses it). */
        const val FILE = "fit-defaults"

        const val K_MAX_FILTERS = "default.fit.max_filters"
        const val K_FLATNESS = "default.fit.flatness_db"
        const val K_MAX_BOOST = "default.fit.max_boost_db"
        const val K_MAX_CUT = "default.fit.max_cut_db"
        const val K_COMBINE = "default.fit.combine"
        const val K_LOW_SHELF = "default.fit.allow_low_shelf"
        const val K_HIGH_SHELF = "default.fit.allow_high_shelf"
        const val K_MLP = "default.fit.mlp_weight"
        const val K_ALIGN_LOW = "default.fit.align_low_hz"
        const val K_ALIGN_HIGH = "default.fit.align_high_hz"
        const val K_OFFSET = "default.fit.level_offset_db"
        const val K_SMOOTHING = "default.fit.smoothing_scale"
        const val K_NARROW_BASS = "default.fit.narrow_bass"
        const val K_SHELF_CUT = "default.fit.shelf_max_cut_db"
        const val K_SHELF_BOOST = "default.fit.shelf_max_boost_db"
        const val K_PEAK = "default.fit.peak_allow_db"
        const val K_PEAK_GOAL = "default.fit.peak_allow_goal_db"
        const val K_TOLERANCE = "default.fit.rms_tolerance_db"
        const val K_TIME_LIMIT = "default.fit.time_limit_s"
        const val K_MATCH_SIDES = "default.fit.match_side_levels"
        const val K_H2 = "default.dist.h2_pct"
        const val K_H3 = "default.dist.h3_pct"
        const val K_H45 = "default.dist.h45_pct"

        val FIT_KEYS = listOf(K_MAX_FILTERS, K_FLATNESS, K_MAX_BOOST, K_COMBINE, K_LOW_SHELF, K_HIGH_SHELF, K_MLP, K_ALIGN_LOW, K_ALIGN_HIGH, K_OFFSET,
            K_SMOOTHING, K_NARROW_BASS, K_SHELF_CUT, K_SHELF_BOOST, K_PEAK, K_PEAK_GOAL, K_TOLERANCE, K_TIME_LIMIT, K_MATCH_SIDES, K_MAX_CUT)
        val DIST_KEYS = listOf(K_H2, K_H3, K_H45)

        fun of(ctx: Context) = DefaultsStore(ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE))
    }
}
