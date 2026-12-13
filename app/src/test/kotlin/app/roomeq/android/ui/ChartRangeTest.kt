package app.roomeq.android.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.random.Random

/** [ChartRange]: the extracted autoscale gives the numbers the chart always had, and [ChartRange.shared] is the union. */
class ChartRangeTest {
    private val f = DoubleArray(50) { 20.0 * Math.pow(1000.0, it / 49.0) }
    private fun line(vararg v: Double) = ChartRange.Line(DoubleArray(v.size) { 20.0 * (it + 1) }, v)
    private fun flat(db: Double) = ChartRange.Line(f, DoubleArray(f.size) { db })

    /**
     * The rule as CurveView.onDraw had it before the extraction, copied here as the reference:
     *   lo = floor(lo / 5) * 5 - 5; hi = ceil(hi / 5) * 5 + 5; if (hi - lo < 20) hi = lo + 20
     *   step = if (hi - lo > 40) 10.0 else 5.0; if (step == 10.0) { lo = floor(lo / 10) * 10; hi = ceil(hi / 10) * 10 }
     *   yMax: if (empty) lo = -20.0; hi = m; if (hi - lo < 10) lo = hi - 10; lo = floor(lo / 5) * 5
     */
    private fun oldRule(minDb: Double, maxDb: Double, empty: Boolean, yMax: Double?): Triple<Double, Double, Double> {
        var lo = minDb; var hi = maxDb
        if (empty) { lo = -30.0; hi = 10.0 }
        lo = floor(lo / 5) * 5 - 5; hi = ceil(hi / 5) * 5 + 5
        if (hi - lo < 20) hi = lo + 20
        val step = if (hi - lo > 40) 10.0 else 5.0
        if (step == 10.0) { lo = floor(lo / 10) * 10; hi = ceil(hi / 10) * 10 }
        yMax?.let { m -> if (empty) lo = -20.0; hi = m; if (hi - lo < 10) lo = hi - 10; lo = floor(lo / 5) * 5 }
        return Triple(lo, hi, step)
    }

    @Test fun `a single chart gets the numbers the old inline rule gave`() {
        val rnd = Random(7)
        repeat(300) {
            val base = rnd.nextDouble(-90.0, 20.0); val span = rnd.nextDouble(0.0, 70.0)
            val v = DoubleArray(f.size) { base + span * rnd.nextDouble() }
            val r = ChartRange.auto(listOf(ChartRange.Line(f, v)))
            val (lo, hi, step) = oldRule(v.min(), v.max(), false, null)
            assertEquals(lo, r.lo, 0.0); assertEquals(hi, r.hi, 0.0); assertEquals(step, r.step, 0.0)
            val m = ChartRange.auto(listOf(ChartRange.Line(f, v)), yMax = 0.0)
            val o = oldRule(v.min(), v.max(), false, 0.0)
            assertEquals(o.first, m.lo, 0.0); assertEquals(o.second, m.hi, 0.0)
        }
    }

    @Test fun `fixed examples`() {
        // levels -34.2 to -27.9: lo -35 -> -40, hi -25 -> -25+5 = -20 ... pad of 5 dB each side, 5 dB grid
        assertEquals(ChartRange.Range(-40.0, -20.0, 5.0), ChartRange.auto(listOf(line(-34.2, -30.0, -27.9))))
        // a 30 dB spread pads to 40 dB, still on a 5 dB grid
        assertEquals(ChartRange.Range(-50.0, -10.0, 5.0), ChartRange.auto(listOf(line(-45.0, -15.0))))
        // 41 dB or more: 10 dB grid and the ends rounded to 10 dB
        assertEquals(ChartRange.Range(-60.0, 0.0, 10.0), ChartRange.auto(listOf(line(-55.0, -5.0))))
        // a tight trace is widened to 20 dB
        assertEquals(ChartRange.Range(-35.0, -15.0, 5.0), ChartRange.auto(listOf(line(-30.0, -29.0))))
    }

    @Test fun `the goal band counts and levels at or under minus 150 or outside 20 Hz to 20 kHz do not`() {
        // a flat trace at -30 dB alone: -35..-15 (widened to 20 dB); with a band -20 +- 3 dB (edges -23 and -17) the top rises to -10
        val band = ChartRange.Band(f, DoubleArray(f.size) { -20.0 }, 3.0)
        assertEquals(ChartRange.Range(-35.0, -15.0, 5.0), ChartRange.auto(listOf(flat(-30.0))))
        assertEquals(ChartRange.Range(-35.0, -10.0, 5.0), ChartRange.auto(listOf(flat(-30.0)), listOf(band)))
        // outside 20 Hz to 20 kHz, at or under -150 dB and non-finite points are ignored
        val odd = ChartRange.Line(doubleArrayOf(10.0, 30000.0, 100.0, 200.0, 300.0), doubleArrayOf(40.0, 40.0, -160.0, Double.NaN, -30.0))
        assertEquals(ChartRange.Range(-35.0, -15.0, 5.0), ChartRange.auto(listOf(odd)))
    }

    @Test fun `empty input gives the default axis`() {
        val r = ChartRange.auto(emptyList())
        assertTrue(r.empty); assertEquals(ChartRange.Range(-40.0, 20.0, 10.0, true), r)   // -30..10 padded to -35..15, 50 dB tall: a 10 dB grid
        assertEquals(-20.0, ChartRange.auto(emptyList(), yMax = 0.0).lo, 0.0)
        assertTrue(ChartRange.auto(listOf(ChartRange.Line(doubleArrayOf(5.0, 30000.0), doubleArrayOf(-10.0, -10.0)))).empty)
        assertTrue(ChartRange.auto(listOf(ChartRange.Line(doubleArrayOf(100.0), doubleArrayOf(-200.0)))).empty)
        assertTrue(ChartRange.auto(listOf(ChartRange.Line(doubleArrayOf(100.0), doubleArrayOf(Double.NaN)))).empty)
        assertFalse(ChartRange.hasData(emptyList()))
    }

    @Test fun `shared is the union of the ranges`() {
        val a = ChartRange.auto(listOf(line(-34.2, -27.9)))     // -40..-20
        val b = ChartRange.auto(listOf(line(-12.0, -3.0)))      // -20..0 (a 9 dB trace padded to 20)
        val s = ChartRange.shared(a, b)
        assertTrue(s.lo <= a.lo && s.lo <= b.lo && s.hi >= a.hi && s.hi >= b.hi)
        assertEquals(ChartRange.Range(-40.0, 10.0, 10.0), s)   // 45 dB tall: a 10 dB grid, the top rounded up from 5 to 10
        // the union of the data gives the same axis as the union of the two axes
        assertEquals(ChartRange.auto(listOf(line(-34.2, -27.9), line(-12.0, -3.0))), s)
    }

    @Test fun `the step is chosen again for the union and the ends round to 10 dB when it is 10`() {
        val a = ChartRange.auto(listOf(line(-34.0, -24.0)))     // -40..-15, 5 dB grid
        val b = ChartRange.auto(listOf(line(2.0, 12.0)))        // -5..20 (rounded 0..15 +-5), 5 dB grid
        assertEquals(5.0, a.step, 0.0); assertEquals(5.0, b.step, 0.0)
        val s = ChartRange.shared(a, b)
        assertEquals(10.0, s.step, 0.0)                         // 60 dB tall
        assertEquals(0.0, s.lo % 10, 0.0); assertEquals(0.0, s.hi % 10, 0.0)
        assertTrue(s.lo <= a.lo && s.hi >= b.hi)
    }

    @Test fun `sharing one range returns it and an empty one is ignored unless all are empty`() {
        val a = ChartRange.auto(listOf(line(-34.2, -27.9)))
        assertEquals(a, ChartRange.shared(a))
        assertEquals(a, ChartRange.shared(a, ChartRange.auto(emptyList())))
        assertTrue(ChartRange.shared(ChartRange.auto(emptyList()), ChartRange.auto(emptyList())).empty)
    }

    @Test fun `every point of every input lies inside the shared range`() {
        val rnd = Random(11)
        repeat(200) {
            val ins = List(rnd.nextInt(2, 5)) { ChartRange.Line(f, DoubleArray(f.size) { rnd.nextDouble(-80.0, 30.0) }) }
            val s = ChartRange.shared(ins.map { ChartRange.auto(listOf(it)) })
            for (l in ins) for (v in l.db) assertTrue(s.contains(v), "$v in $s")
        }
    }
}
