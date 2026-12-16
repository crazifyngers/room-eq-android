package app.roomeq.android.ui.kit

import app.roomeq.android.ui.CurveView

/**
 * More chart series for the Results tabs (redesign 2026-12), in the same fixed-meaning system as [ChartKit] (added by the Measure and
 * Results card; ChartKit itself is unchanged):
 *  - H4 and H5 together: their own colour (purple), the limit dashed in the same colour
 *  - a limit that belongs to no harmonic (the SNR limit, the compression limit): muted, dashed
 *  - the point where a line crosses its limit: a short solid vertical mark in the danger colour
 *  - Left and Right of a stereo pair: the fixed side pair
 */
object ChartKitMore {
    private fun w(dp: Float) = dp / CurveView.LINE_SCALE

    fun h45(s: Tokens.Scheme, name: String, f: DoubleArray, v: DoubleArray) = CurveView.Series(name, f, v, s.seriesH45, w(1.4f))
    fun h45Limit(s: Tokens.Scheme, name: String, value: Double) = CurveView.Series(name, doubleArrayOf(20.0, 20_000.0), doubleArrayOf(value, value), s.seriesH45, w(1.2f), dashed = true)

    /** A dashed muted line at [value] across the whole axis (\"Limit 20 dB\"). */
    fun limit(s: Tokens.Scheme, name: String, value: Double) = CurveView.Series(name, doubleArrayOf(20.0, 20_000.0), doubleArrayOf(value, value), s.muted, w(1.2f), dashed = true)

    /** A vertical mark at [hz] from [lo] to [hi] on the level axis: where a line crosses its limit. */
    fun crossing(s: Tokens.Scheme, name: String, hz: Double, lo: Double, hi: Double) = CurveView.Series(name, doubleArrayOf(hz, hz), doubleArrayOf(lo, hi), s.danger, w(1.5f))

    /** One side of a stereo pair (Left or Right), each in its fixed side colour. */
    fun side(s: Tokens.Scheme, left: Boolean, name: String, f: DoubleArray, db: DoubleArray) = CurveView.Series(name, f, db, if (left) s.sideLeft else s.sideRight, w(2f))
}
