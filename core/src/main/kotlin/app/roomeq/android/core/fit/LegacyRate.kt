package app.roomeq.android.core.fit

/**
 * The one place a 48 kHz sample rate is assumed: the fallback for a saved session that did not store the rate its EQ model runs at.
 * Every session saved before the rate was stored was measured at 48 kHz. Nothing else in the main code may carry a literal rate;
 * a test (NoHardCodedRateTest) fails on any other.
 */
object LegacyRate {
    /** Hz; used only when a session file or a legacy record has no stored rate. */
    const val HZ: Double = 48_000.0
}
