package app.roomeq.android.core.fit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

/** v0.2.8: correction bands run low to high frequency; the order never changes the predicted response. */
class BandOrderTest {
    private val c = FitGolden.exampleRoom()

    @Test fun `every fit result and every N-table row is ascending by frequency`() {
        val s = FitGolden.run(c)
        val all = s.all + listOf(s.chosen, s.best, s.chosenGoal)
        assertTrue(all.any { it.bands.size >= 5 })
        for (o in all) assertEquals(o.bands.map { it.frequency }.sorted(), o.bands.map { it.frequency }, "${o.structure} N=${o.n}")
    }

    @Test fun `a shelf sorts by its corner frequency in the same list`() {
        val l = listOf(Band(BandType.PEAK, 300.0, -2.0, 2.0), Band(BandType.HIGH_SHELF, 4000.0, -1.0, 0.7), Band(BandType.LOW_SHELF, 80.0, 3.0, 0.7), Band(BandType.PEAK, 1000.0, 2.0, 3.0))
        assertEquals(listOf(80.0, 300.0, 1000.0, 4000.0), l.sortedByFrequency().map { it.frequency })
    }

    @Test fun `the predicted curve is the same before and after sorting to 0_001 dB`() {
        val s = FitGolden.run(c)
        val sorted = s.chosen.bands
        val fitterOrder = sorted.reversed() // any other order; biquads in cascade add in dB
        val grid = c.f
        val a = EqCurve.sumDb(sorted, grid, 48_000.0)
        val b = EqCurve.sumDb(fitterOrder, grid, 48_000.0)
        var worst = 0.0
        for (i in grid.indices) worst = maxOf(worst, abs(a[i] - b[i]))
        assertTrue(worst < 0.001, "worst difference $worst dB")
        // and the sorted result's own prediction is what the fitter reported
        val pred = EqCurve.sumDb(sorted, s.chosen.result.gridHz, 48_000.0)
        for (i in pred.indices) assertEquals(s.chosen.result.eqDb[i], pred[i], 0.001)
    }

    @Test fun `APO and MA json exports of a fit ascend`() {
        val l = FitGolden.run(c).chosen.bands
        val apo = ApoExport.format(l)
        val fc = Regex("Fc ([0-9.]+) Hz").findAll(apo).map { it.groupValues[1].toDouble() }.toList()
        assertEquals(l.size, fc.size); assertEquals(fc.sorted(), fc)
        assertEquals(l, ApoExport.parse(apo).bands)
        val json = MaExport.parametricEqJson(l)
        val jf = Regex("\"frequency\":([0-9.]+)").findAll(json).map { it.groupValues[1].toDouble() }.toList()
        assertEquals(l.size, jf.size); assertEquals(jf.sorted(), jf)
    }
}
