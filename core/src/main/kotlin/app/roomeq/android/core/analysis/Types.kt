package app.roomeq.android.core.analysis

import kotlin.math.log10
import kotlin.math.pow

/** Log-spaced frequency grids shared by every analysis stage. */
object LogGrid {
    const val DEFAULT_MIN_HZ = 10.0
    const val DEFAULT_MAX_HZ = 24000.0
    const val DEFAULT_POINTS_PER_OCTAVE = 48

    /** Grid f_i = fMin * 2^(i/pointsPerOctave) up to and including fMax (when it lands on the grid). */
    fun make(
        fMin: Double = DEFAULT_MIN_HZ,
        fMax: Double = DEFAULT_MAX_HZ,
        pointsPerOctave: Int = DEFAULT_POINTS_PER_OCTAVE,
    ): DoubleArray {
        require(fMin > 0 && fMax > fMin && pointsPerOctave > 0)
        val out = ArrayList<Double>()
        var i = 0
        while (true) {
            val f = fMin * 2.0.pow(i.toDouble() / pointsPerOctave)
            if (f > fMax * (1 + 1e-9)) break
            out.add(f); i++
        }
        return out.toDoubleArray()
    }

    /** The default grid for a sample rate: 48 points/octave from 10 Hz to min(24 kHz, 0.999 fs/2). */
    fun forSampleRate(fs: Int): DoubleArray = make(fMax = minOf(DEFAULT_MAX_HZ, fs / 2.0 * 0.999))
}

/**
 * A magnitude response on an ascending frequency grid. [levelDb] is POWER dB (10 log10 |H|^2 = 20 log10 |H|),
 * relative to the stimulus level (0 dB = recorded level equals played level), so amplitude and power dB are the same number.
 * [snrDb] (optional) is per frequency (smoothed signal-plus-noise to noise ratio).
 */
class FrequencyResponse(
    val freqHz: DoubleArray,
    val levelDb: DoubleArray,
    val snrDb: DoubleArray? = null,
) {
    init {
        require(freqHz.size == levelDb.size) { "freq/level size mismatch" }
        require(snrDb == null || snrDb.size == freqHz.size) { "snr size mismatch" }
    }

    val size: Int get() = freqHz.size
    fun power(): DoubleArray = DoubleArray(size) { 10.0.pow(levelDb[it] / 10.0) }
    fun copy(levelDb: DoubleArray = this.levelDb.copyOf(), snrDb: DoubleArray? = this.snrDb) =
        FrequencyResponse(freqHz, levelDb, snrDb)

    /**
     * The noise floor in the response's own units (power dB re the stimulus, calibrated like [levelDb]): the 1/6-octave smoothed
     * level minus the SNR, which is exactly the smoothed noise the SNR was computed from. Null without an SNR.
     */
    fun noiseFloorDb(): DoubleArray? {
        val snr = snrDb ?: return null
        val sm = VariableSmoothing.fixedOctave(freqHz, levelDb, 6.0)
        return DoubleArray(size) { sm[it] - snr[it] }
    }

    companion object {
        fun fromPower(freqHz: DoubleArray, power: DoubleArray, snrDb: DoubleArray? = null) =
            FrequencyResponse(freqHz, DoubleArray(power.size) { if (power[it] > 0) 10.0 * log10(power[it]) else -300.0 }, snrDb)
    }
}

/** One analysed sweep (or other single capture): response plus capture health. */
class SweepResult(
    val response: FrequencyResponse,
    val sampleRate: Int,
    /** Samples at or above [Deconvolve.CLIP_LEVEL] in the recording. */
    val clippedSamples: Int,
    val peakAbs: Double,
    /** Index of the direct sound within the recording's deconvolved output minus the sweep start (samples of latency). */
    val directDelaySamples: Int,
)
