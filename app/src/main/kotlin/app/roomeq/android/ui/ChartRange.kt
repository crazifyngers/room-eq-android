package app.roomeq.android.ui

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * The level axis of a [CurveView]: which dB range it shows and the gridline step. Pure maths (no Android), so it is tested on the JVM and so that
 * several charts can be given ONE range ([shared]), e.g. the Left and Right charts of an Individual stereo session, which can then be compared by eye.
 */
object ChartRange {
    /** The level axis: [lo] to [hi] in dB, gridlines every [step]; [empty] when there was no data to scale to (the axis is the default -30 to 10 dB). */
    data class Range(val lo: Double, val hi: Double, val step: Double, val empty: Boolean = false) {
        fun contains(db: Double) = db in lo..hi
    }

    /** A trace: levels [db] at frequencies [f] (Hz). */
    class Line(val f: DoubleArray, val db: DoubleArray)

    /** A shaded goal band: [centerDb] +- [halfWidthDb] at frequencies [f] (Hz). */
    class Band(val f: DoubleArray, val centerDb: DoubleArray, val halfWidthDb: Double)

    const val F_MIN = 20.0
    const val F_MAX = 20_000.0

    /**
     * The range a chart fits to its own data: the traces' levels between 20 Hz and 20 kHz (levels at or under -150 dB and non-finite ones are
     * skipped) and the goal band's edges, padded by 5 dB and rounded to 5 dB; at least 20 dB tall; gridlines every 10 dB when taller than 40 dB
     * (then rounded to 10 dB), else every 5 dB. No data: -30 to 10 dB. [yMax] fixes the top (an EQ-gain chart: 0 dB at the top).
     * This is the rule CurveView used before the extraction, number for number.
     */
    fun auto(lines: List<Line>, bands: List<Band> = emptyList(), yMax: Double? = null): Range {
        var lo = Double.MAX_VALUE; var hi = -Double.MAX_VALUE
        for (s in lines) for (i in s.f.indices) if (s.f[i] in F_MIN..F_MAX && s.db[i] > -150 && s.db[i].isFinite()) { lo = min(lo, s.db[i]); hi = max(hi, s.db[i]) }
        for (g in bands) for (i in g.f.indices) if (g.f[i] in F_MIN..F_MAX && g.centerDb[i].isFinite()) { lo = min(lo, g.centerDb[i] - g.halfWidthDb); hi = max(hi, g.centerDb[i] + g.halfWidthDb) }
        val empty = lo > hi
        if (empty) { lo = -30.0; hi = 10.0 }
        lo = floor(lo / 5) * 5 - 5; hi = ceil(hi / 5) * 5 + 5
        if (hi - lo < 20) hi = lo + 20
        val step = if (hi - lo > 40) 10.0 else 5.0
        if (step == 10.0) { lo = floor(lo / 10) * 10; hi = ceil(hi / 10) * 10 }
        yMax?.let { m ->
            if (empty) lo = -20.0
            hi = m
            if (hi - lo < 10) lo = hi - 10
            lo = floor(lo / 5) * 5
        }
        return Range(lo, hi, step, empty)
    }

    /** True when there is something to scale to (the [auto] range was not the empty default). */
    fun hasData(lines: List<Line>, bands: List<Band> = emptyList()): Boolean = !auto(lines, bands).empty

    /**
     * One range that holds every given range: lowest [Range.lo], highest [Range.hi], the step chosen again for the union's height by the same
     * rule as [auto] (10 dB gridlines above 40 dB, with the ends rounded to 10 dB). Ranges of charts with no data are ignored unless all are empty.
     */
    fun shared(vararg ranges: Range): Range = shared(ranges.toList())

    fun shared(ranges: List<Range>): Range {
        require(ranges.isNotEmpty()) { "no ranges to share" }
        val real = ranges.filter { !it.empty }.ifEmpty { return ranges.first() }
        var lo = real.minOf { it.lo }; var hi = real.maxOf { it.hi }
        val step = if (hi - lo > 40) 10.0 else 5.0
        if (step == 10.0) { lo = floor(lo / 10) * 10; hi = ceil(hi / 10) * 10 }
        return Range(lo, hi, step, false)
    }

    /** The traces and goal band of a chart as the inputs of [auto]. */
    fun of(series: List<CurveView.Series>, goal: CurveView.Goal? = null, yMax: Double? = null): Range =
        auto(series.map { Line(it.f, it.db) }, listOfNotNull(goal?.let { Band(it.f, it.centerDb, it.halfWidthDb) }), yMax)
}

/** The level axis shared by the Left, Right and Both Results charts of an Individual stereo session. */
object SideRange {
    /**
     * The range that holds every spot of both sides (smoothed, as the Response chart draws it), each spot's noise floor and the combined
     * response of each side ([combined]: one per side, null where a side has fewer than two spots). Null when there is nothing to scale to.
     */
    fun of(positions: List<app.roomeq.android.engine.PositionResult>, combined: List<app.roomeq.android.core.analysis.CombineResult?>): ChartRange.Range? {
        val lines = ArrayList<ChartRange.Line>()
        for (p in positions) {
            lines += ChartRange.Line(p.response.freqHz, app.roomeq.android.engine.SessionMath.smoother.smooth(p.response.freqHz, p.response.levelDb))
            p.response.noiseFloorDb()?.let { lines += ChartRange.Line(p.response.freqHz, it) }
        }
        for (c in combined) if (c != null) lines += ChartRange.Line(c.freqHz, app.roomeq.android.engine.SessionMath.smoother.smooth(c.freqHz, c.levelDb))
        return if (lines.isEmpty()) null else ChartRange.auto(lines)
    }
}
