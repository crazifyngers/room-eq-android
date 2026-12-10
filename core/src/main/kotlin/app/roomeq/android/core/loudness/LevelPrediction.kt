package app.roomeq.android.core.loudness

import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.EqGrid
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * The level change a preset's filters should cause on the level-match noise, worked out from the filters alone (no microphone).
 *
 * The noise is pink inside [loHz]..[hiHz]: equal power in every octave, so a grid that is uniform in log frequency carries equal weight per
 * point. Each point is weighted by the K-weighting power response and the microphone calibration, the same weights [LoudnessMeter] uses.
 * The predicted change is the weighted mean of the filters' power gain: `10 log10( sum w |H|^2 / sum w )`, with H the preamp and the
 * parametric bands. It assumes a flat speaker and room, so it is a check on the order of magnitude and the sign, not a replacement for the
 * measurement.
 */
object LevelPrediction {
    /** Points per octave of the integration grid. */
    const val POINTS_PER_OCTAVE = 48

    /** Predicted change (dB) of a chain of [bands] and a total [preampDb], relative to no filtering at all. */
    fun changeDb(bands: List<Band>, preampDb: Double, rate: Int, loHz: Double, hiHz: Double, micCal: MicCal? = null): Double {
        require(loHz > 0 && hiHz > loHz) { "band must satisfy 0 < loHz < hiHz" }
        val top = minOf(hiHz, rate * 0.45)
        val n = max(2, (kotlin.math.ln(top / loHz) / kotlin.math.ln(2.0) * POINTS_PER_OCTAVE).toInt())
        val freqs = DoubleArray(n) { loHz * (top / loHz).pow(it.toDouble() / (n - 1)) }
        val eq = EqGrid(freqs, rate.toDouble()).sumDb(bands)
        val kw = KWeighting.powerResponse(freqs, rate)
        var num = 0.0; var den = 0.0
        for (i in freqs.indices) {
            val w = kw[i] * 10.0.pow(-(micCal?.dbAt(freqs[i]) ?: 0.0) / 10.0)
            num += w * 10.0.pow((eq[i] + preampDb) / 10.0)
            den += w
        }
        return 10.0 * log10(num / den)
    }

    /** The verdict of [judge]. */
    enum class Verdict { TRUSTWORTHY, UNCHANGED }

    /** Predicted spread (largest minus smallest change, dB) at or above which the presets must measurably differ. */
    const val MIN_PREDICTED_SPREAD_DB = 1.0
    /** Measured spread at or below this (dB) counts as "no change", whatever was predicted. */
    const val SAME_LEVEL_DB = 0.2
    /** ... and so does a measured spread under this fraction of a large predicted spread. */
    const val SAME_LEVEL_FRACTION = 0.15
    /** A preset whose measured change differs from the predicted one by more than this (dB) gets a note (a speaker is not flat). */
    const val NOTE_DISAGREE_DB = 6.0

    /**
     * Compares the measured level changes with the predicted ones (both relative to the same reference preset, same order). The set is
     * [Verdict.UNCHANGED] when the filters should make at least [MIN_PREDICTED_SPREAD_DB] of difference between presets and the measured
     * levels moved by no more than max([SAME_LEVEL_DB], [SAME_LEVEL_FRACTION] of the predicted spread): the measurement did not hear the filters.
     */
    fun judge(predictedDb: List<Double>, measuredDb: List<Double>): Verdict {
        require(predictedDb.size == measuredDb.size && predictedDb.isNotEmpty()) { "predicted and measured must be the same, non-zero length" }
        val ps = predictedDb.max() - predictedDb.min()
        val ms = measuredDb.max() - measuredDb.min()
        return if (ps >= MIN_PREDICTED_SPREAD_DB && ms <= max(SAME_LEVEL_DB, SAME_LEVEL_FRACTION * ps) + 1e-9) Verdict.UNCHANGED else Verdict.TRUSTWORTHY
    }

    /** Indexes whose measured change differs from the predicted one by more than [NOTE_DISAGREE_DB]. */
    fun disagreeing(predictedDb: List<Double>, measuredDb: List<Double>): List<Int> =
        predictedDb.indices.filter { abs(predictedDb[it] - measuredDb[it]) > NOTE_DISAGREE_DB }
}
