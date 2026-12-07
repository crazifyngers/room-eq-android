package app.roomeq.android.core.loudness

import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** A preset's level (dB, see [LoudnessMeter]) measured with its gain at 0 dB. */
data class PresetLevel(val presetId: String, val levelDb: Double)

/** A preset's level measured with [gainDb] enabled. */
data class PresetLevelWithGain(val presetId: String, val gainDb: Double, val levelDb: Double)

data class PresetGain(val presetId: String, val gainDb: Double)

/** Outcome of [LevelMatch.verify]. */
class Verification(
    /** Largest level minus smallest level, dB. */
    val spreadDb: Double,
    val withinTolerance: Boolean,
    /** Gains to try next (also given when within tolerance: then equal to the gains tested). */
    val adjustedGains: List<PresetGain>,
)

/**
 * Level matching of presets by gain reduction only: a preset is never boosted (that would risk clipping and loud surprises), so the
 * quietest preset is the reference at 0 dB and each louder one is turned down to it. Gains are rounded to [STEP_DB] and not below
 * [MIN_GAIN_DB].
 */
object LevelMatch {
    const val STEP_DB = 0.1
    const val MIN_GAIN_DB = -60.0
    const val DEFAULT_TOLERANCE_DB = 0.2

    private fun cleanGain(x: Double): Double {
        val r = (x * 10.0).roundToLong() / 10.0
        return max(MIN_GAIN_DB, min(0.0, r)) + 0.0   // + 0.0 turns -0.0 into 0.0
    }

    private fun checkIds(ids: List<String>) {
        require(ids.isNotEmpty()) { "no presets" }
        require(ids.toSet().size == ids.size) { "duplicate preset id" }
    }

    /** Gains from levels measured at 0 dB: gain = quietest - level (<= 0). Order of the input is kept. */
    fun gainsFor(levels: List<PresetLevel>): List<PresetGain> {
        checkIds(levels.map { it.presetId })
        require(levels.all { it.levelDb.isFinite() }) { "non-finite level" }
        val ref = levels.minOf { it.levelDb }
        return levels.map { PresetGain(it.presetId, cleanGain(ref - it.levelDb)) }
    }

    /**
     * Checks levels re-measured with their gains enabled. All within [toleranceDb] of each other (max - min) passes. Otherwise each
     * preset's gain is corrected by its residual against the quietest re-measured level (new = gain - (level - quietest)), then the
     * set is shifted so its largest gain is 0 (nothing is boosted), clamped at [MIN_GAIN_DB] and rounded to 0.1 dB.
     */
    fun verify(measured: List<PresetLevelWithGain>, toleranceDb: Double = DEFAULT_TOLERANCE_DB): Verification {
        checkIds(measured.map { it.presetId })
        require(toleranceDb >= 0)
        require(measured.all { it.levelDb.isFinite() && it.gainDb.isFinite() }) { "non-finite value" }
        val lo = measured.minOf { it.levelDb }; val hi = measured.maxOf { it.levelDb }
        val spread = hi - lo
        val raw = measured.map { it.gainDb - (it.levelDb - lo) }
        val shift = -raw.max()
        val adjusted = measured.indices.map { PresetGain(measured[it].presetId, cleanGain(raw[it] + shift)) }
        return Verification(spread, spread <= toleranceDb + 1e-9, adjusted)
    }

    /**
     * One line for the UI, e.g. "Uncorrected -3.1 dB, B&K -1.8 dB, Harman 0.0 dB (reference)". US spelling; a no-break space
     * (U+00A0) between number and "dB"; the minus is the ASCII hyphen-minus "-" throughout (matches what the user types and what
     * parsers expect; not U+2212). The reference is the first preset whose gain is 0.0.
     */
    fun summaryText(names: List<String>, gains: List<Double>): String {
        require(names.size == gains.size && names.isNotEmpty()) { "names and gains must be the same, non-zero length" }
        val refIndex = gains.indexOfFirst { cleanGain(it) == 0.0 }
        return names.indices.joinToString(", ") { i ->
            val g = cleanGain(gains[i])
            val num = String.format(Locale.ROOT, "%.1f", g).let { if (it == "-0.0") "0.0" else it }
            "${names[i]} $num\u00A0dB" + if (i == refIndex) " (reference)" else ""
        }
    }
}

/** What [MatchPlan.submit] decided. */
sealed class MatchStep {
    /** All presets are within tolerance. */
    class Matched(val gains: List<PresetGain>) : MatchStep()
    /** Apply [gains] and measure again. */
    class Retry(val gains: List<PresetGain>) : MatchStep()
    /** Out of adjustment passes; [gains] are the last ones tested. */
    class GaveUp(val gains: List<PresetGain>) : MatchStep()
}

/**
 * Drives the match: [start] gives the first gains; after each verification measurement call [submit]. At most [maxAdjustments]
 * (default 2) adjusted gain sets are issued, so at most maxAdjustments + 1 verification measurements are made.
 */
class MatchPlan(val toleranceDb: Double = LevelMatch.DEFAULT_TOLERANCE_DB, val maxAdjustments: Int = 2) {
    var adjustmentPasses = 0; private set
    var verificationPasses = 0; private set
    /** Spread (max - min level, dB) of the latest verification; NaN before the first. */
    var finalWorstDeviationDb = Double.NaN; private set
    var finished = false; private set
    var matched = false; private set

    fun start(levelsAtZero: List<PresetLevel>): List<PresetGain> = LevelMatch.gainsFor(levelsAtZero)

    fun submit(measured: List<PresetLevelWithGain>): MatchStep {
        check(!finished) { "plan already finished" }
        val v = LevelMatch.verify(measured, toleranceDb)
        verificationPasses++
        finalWorstDeviationDb = v.spreadDb
        return when {
            v.withinTolerance -> { finished = true; matched = true; MatchStep.Matched(measured.map { PresetGain(it.presetId, it.gainDb) }) }
            adjustmentPasses < maxAdjustments -> { adjustmentPasses++; MatchStep.Retry(v.adjustedGains) }
            else -> { finished = true; MatchStep.GaveUp(measured.map { PresetGain(it.presetId, it.gainDb) }) }
        }
    }
}
