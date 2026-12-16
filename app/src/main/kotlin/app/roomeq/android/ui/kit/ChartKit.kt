package app.roomeq.android.ui.kit

import app.roomeq.android.ui.CurveView
import app.roomeq.android.ui.Fmt
import kotlin.math.ln

/**
 * The chart series of the redesign, one fixed meaning per colour on every chart (Tokens.Scheme.series*):
 *  - measured or average: ink, 2 dp
 *  - a single spot: grey, 1 dp
 *  - the target: grey, dashed
 *  - predicted with EQ: teal
 *  - noise floor: grey, dashed
 *  - H2 and H3: their own colours, each limit dashed in the same colour
 *  - the goal band: translucent teal; outside the fit range: hatched (CurveView.fitRange)
 * Build every series of a kit chart here and nowhere else, so a colour never changes meaning. Then call [style] on the CurveView.
 */
object ChartKit {
    /** CurveView draws a series [CurveView.Series.width] * [CurveView.LINE_SCALE] dp wide: this gives a line [dp] wide. */
    private fun w(dp: Float) = dp / CurveView.LINE_SCALE

    fun measured(s: Tokens.Scheme, name: String, f: DoubleArray, db: DoubleArray) = CurveView.Series(name, f, db, s.seriesMeasured, w(2f))
    fun spot(s: Tokens.Scheme, name: String, f: DoubleArray, db: DoubleArray) = CurveView.Series(name, f, db, s.seriesSpot, w(1f))
    fun target(s: Tokens.Scheme, name: String, f: DoubleArray, db: DoubleArray) = CurveView.Series(name, f, db, s.seriesTarget, w(1.4f), dashed = true)
    fun predicted(s: Tokens.Scheme, name: String, f: DoubleArray, db: DoubleArray) = CurveView.Series(name, f, db, s.seriesPredicted, w(2.2f))
    fun noise(s: Tokens.Scheme, name: String, f: DoubleArray, db: DoubleArray) = CurveView.Series(name, f, db, s.seriesNoise, w(1f), dashed = true)

    /** H2 or H3 (order 2 or 3); any higher order uses the H3 colour's line only on charts that show it alone. */
    fun harmonic(s: Tokens.Scheme, order: Int, name: String, f: DoubleArray, v: DoubleArray) =
        CurveView.Series(name, f, v, if (order <= 2) s.seriesH2 else s.seriesH3, w(if (order <= 2) 1.8f else 1.6f))

    /** The dashed limit of a harmonic at [value] across the whole axis, in that harmonic's colour. */
    fun limit(s: Tokens.Scheme, order: Int, name: String, value: Double) =
        CurveView.Series(name, doubleArrayOf(20.0, 20_000.0), doubleArrayOf(value, value), if (order <= 2) s.seriesH2 else s.seriesH3, w(1.2f), dashed = true)

    /** The goal band (target +- [halfWidthDb]) drawn only inside the fit range [fromHz] to [toHz], as in the mockup. */
    fun goal(f: DoubleArray, target: DoubleArray, halfWidthDb: Double, fromHz: Double, toHz: Double, label: String): CurveView.Goal {
        val keep = f.indices.filter { f[it] >= fromHz && f[it] <= toHz }
        return CurveView.Goal(DoubleArray(keep.size) { f[keep[it]] }, DoubleArray(keep.size) { target[keep[it]] }, halfWidthDb, label)
    }

    /** The kit look on [v]: no frame or plot fill, faint 12 sp labels, units at the top corners, hatched outside the fit range. */
    fun style(v: CurveView, yLabel: String) { v.compact = true; v.yLabel = yLabel }
}

/** The maths behind a chart's tap readout (pure: no Android). */
object ChartReadout {
    /**
     * The value of a line at [hz], interpolated on the log-frequency axis between its two nearest points; null outside the line, or
     * where either neighbour is missing (NaN, or below -150 dB: no data).
     */
    fun valueAt(f: DoubleArray, db: DoubleArray, hz: Double): Double? {
        val n = minOf(f.size, db.size); if (n == 0 || !hz.isFinite()) return null
        if (hz < f[0] || hz > f[n - 1]) return null
        var lo = 0; var hi = n - 1
        while (hi - lo > 1) { val m = (lo + hi) ushr 1; if (f[m] <= hz) lo = m else hi = m }
        val a = db[lo]; val b = db[hi]
        fun ok(v: Double) = v.isFinite() && v >= -150
        if (n == 1 || f[hi] == f[lo]) return a.takeIf { ok(it) }
        if (!ok(a) || !ok(b)) return null
        val t = if (f[lo] > 0) ln(hz / f[lo]) / ln(f[hi] / f[lo]) else (hz - f[lo]) / (f[hi] - f[lo])
        return a + (b - a) * t.coerceIn(0.0, 1.0)
    }

    /** The unit in brackets at the end of an axis title: "Level (dB)" gives "dB"; none gives "". */
    fun unitOf(yLabel: String): String = Regex("""\(([^()]*)\)\s*$""").find(yLabel)?.groupValues?.get(1)?.trim() ?: yLabel.trim().takeIf { it == "dB" || it == "%" } ?: ""

    /** [v] with its [unit], a non-breaking space between them ("3.4 dB", "2.10 %"). */
    fun format(v: Double, unit: String): String = when {
        unit == "%" -> Fmt.pctU(v)
        unit.isEmpty() -> Fmt.db(v)
        else -> Fmt.withUnit(Fmt.db(v), unit)
    }
}
