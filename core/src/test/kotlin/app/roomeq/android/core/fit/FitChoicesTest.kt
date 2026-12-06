package app.roomeq.android.core.fit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10

/** v0.2.7: the search selects two fewest-filters fits (peak allowance 1.0 dB and the flatness goal) next to the most accurate one. */
class FitChoicesTest {
    /** an example room, 1/12-octave export: f, dB, the Flat target level and the fit range. */
    private class ExampleRoom(val f: DoubleArray, val db: DoubleArray, val target: Double, val range: FitRange)

    private fun exampleRoom(): ExampleRoom {
        val text = javaClass.getResourceAsStream("/example-room-12oct.json")!!.bufferedReader().readText()
        val target = Regex("\"target_db\": ?(-?[0-9.]+)").find(text)!!.groupValues[1].toDouble()
        val r = Regex("\"fit_range_hz\": ?\\[([0-9.]+), ?([0-9.]+)\\]").find(text)!!.groupValues
        val pts = Regex("\\[(-?[0-9.]+), ?(-?[0-9.]+)\\]").findAll(text.substring(text.indexOf("\"smoothed\""))).map { it.groupValues[1].toDouble() to it.groupValues[2].toDouble() }.toList()
        return ExampleRoom(pts.map { it.first }.toDoubleArray(), pts.map { it.second }.toDoubleArray(), target, FitRange(r[1].toDouble(), r[2].toDouble()))
    }

    private fun independentMaxSummed(bands: List<Band>, fs: Double = 48_000.0): Double {
        var m = Double.NEGATIVE_INFINITY
        for (f in LogGrid.create(5.0, fs / 2 * 0.999, 96) + bands.map { it.frequency }) {
            var s = 0.0
            for (b in bands) if (b.enabled) {
                val c = Biquad.coefficients(b, fs); val w = 2 * PI * f / fs
                val num = c.b0 * c.b0 + c.b1 * c.b1 + c.b2 * c.b2 + 2 * (c.b0 * c.b1 + c.b1 * c.b2) * cos(w) + 2 * c.b0 * c.b2 * cos(2 * w)
                val den = c.a0 * c.a0 + c.a1 * c.a1 + c.a2 * c.a2 + 2 * (c.a0 * c.a1 + c.a1 * c.a2) * cos(w) + 2 * c.a0 * c.a2 * cos(2 * w)
                s += 10 * log10(num / den)
            }
            if (s > m) m = s
        }
        return if (bands.isEmpty()) 0.0 else m
    }

    private fun line(name: String, o: FitOption) = String.format(Locale.ROOT, "%-34s filters %2d  wRMS %.2f  rms %.2f  max %+.2f  min %+.2f  summed %+.4f", name, o.n, o.weightedRmsDb, o.result.residualRmsDb, o.result.residualMaxDb, o.result.residualMinDb, o.result.summedEqMaxDb)

    @Test fun `Living Room data gives three fits, none above 0 dB on a 1 over 96 octave grid`() {
        val b = exampleRoom()
        val s = PeqFitter(FitConfig(sampleRate = 48_000.0)).search(b.f, b.db, DoubleArray(b.f.size) { b.target }, b.range)
        val report = listOf(line("fewest, peaks within 1.0 dB", s.chosen), line("fewest, peaks within 1.5 dB", s.chosenGoal), line("most accurate", s.best)).joinToString("\n")
        println("EXAMPLE ROOM 1/12 oct\n$report")
        java.io.File(System.getProperty("fitchoices.report") ?: "build/fitchoices-example-room.txt").apply { parentFile?.mkdirs() }.writeText(report + "\n")
        for (o in listOf(s.chosen, s.chosenGoal, s.best)) {
            assertTrue(o.result.summedEqMaxDb <= 0.0)
            assertTrue(independentMaxSummed(o.bands) <= 0.0, "summed EQ above 0 dB for N=${o.n}")
        }
        assertTrue(s.chosenGoal.n <= s.chosen.n, "the wider allowance never needs more filters")
        assertTrue(s.chosen.n <= s.best.n)
        assertTrue(s.chosenGoal.result.residualMaxDb <= s.best.result.residualMaxDb + 1.5 + 0.3 + 1e-9)
        // the data in the report: the 1.0 dB rule forced many filters, the 1.5 dB rule far fewer
        assertTrue(s.chosenGoal.n < s.chosen.n, "expected the 1.5 dB fit to use fewer filters than the 1.0 dB fit on this data")
    }

    @Test fun `equal allowances give the same fit and the second limit follows its own value`() {
        val b = exampleRoom()
        val t = DoubleArray(b.f.size) { b.target }
        val same = PeqFitter(FitConfig(sampleRate = 48_000.0, maxWorseDb = 1.0, maxWorseGoalDb = 1.0)).search(b.f, b.db, t, b.range)
        assertSame(same.chosen, same.chosenGoal)
        val wide = PeqFitter(FitConfig(sampleRate = 48_000.0, maxWorseDb = 1.0, maxWorseGoalDb = 3.0)).search(b.f, b.db, t, b.range)
        assertTrue(wide.chosenGoal.n <= wide.chosen.n)
        val old = PeqFitter(FitConfig(sampleRate = 48_000.0)).search(b.f, b.db, t, b.range)
        assertEquals(old.chosen.bands, same.chosen.bands, "the first choice is the v0.2.4 chosen fit whatever the second limit is")
    }

    /** v0.2.7: widening is held to the choice's own limits (most accurate + error allowance / peak allowance), not only to the unwidened fit + 0.1 / 0.3 dB. */
    @Test fun `widening never takes a choice past its own limits`() {
        val b = exampleRoom()
        val t = DoubleArray(b.f.size) { b.target }
        var widened = 0
        for ((tol, a1, a2) in listOf(Triple(0.3, 1.0, 1.5), Triple(0.05, 0.1, 0.2), Triple(0.02, 0.0, 0.05), Triple(0.1, 0.4, 0.8))) {
            val s = PeqFitter(FitConfig(sampleRate = 48_000.0, rmsToleranceDb = tol, maxWorseDb = a1, maxWorseGoalDb = a2)).search(b.f, b.db, t, b.range)
            for ((o, allow) in listOf(s.chosen to a1, s.chosenGoal to a2)) {
                val label = "tol $tol allow $allow N=${o.n}"
                assertTrue(o.weightedRmsDb <= s.best.weightedRmsDb + tol + 1e-9, "$label: error ${o.weightedRmsDb} over ${s.best.weightedRmsDb} + $tol")
                assertTrue(o.result.residualMaxDb <= s.best.result.residualMaxDb + allow + 1e-9, "$label: peak ${o.result.residualMaxDb} over ${s.best.result.residualMaxDb} + $allow")
            }
            if (s.chosen.bands != s.chosenBeforeBroadQ.bands) widened++
        }
        assertTrue(widened > 0, "widening still happens when the limits leave room")
    }
}
