package app.roomeq.android.core

import kotlin.math.log10
import kotlin.math.pow

/**
 * Conversions between decibels and linear ratios.
 *
 * Amplitude (field) quantities such as sound pressure or voltage use 20·log10;
 * power quantities use 10·log10. Zero maps to negative infinity and negative
 * input to NaN (callers pass magnitudes).
 */
object Decibels {
    /** Linear amplitude ratio to dB: `20 * log10(amplitude)`. */
    fun amplitudeToDb(amplitude: Double): Double = 20.0 * log10(amplitude)

    /** dB to linear amplitude ratio: `10^(db / 20)`. */
    fun dbToAmplitude(db: Double): Double = 10.0.pow(db / 20.0)

    /** Linear power ratio to dB: `10 * log10(power)`. */
    fun powerToDb(power: Double): Double = 10.0 * log10(power)

    /** dB to linear power ratio: `10^(db / 10)`. */
    fun dbToPower(db: Double): Double = 10.0.pow(db / 10.0)
}
