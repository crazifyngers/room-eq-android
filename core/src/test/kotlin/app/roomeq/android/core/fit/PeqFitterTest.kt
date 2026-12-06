package app.roomeq.android.core.fit

import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.core.target.TargetCurve
import app.roomeq.android.core.target.TargetLevel
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.log2

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PeqFitterTest {
    private val grid = SyntheticRoom.GRID
    private val report = StringBuilder()
    private val cfg = FitConfig(sampleRate = 48_000.0)

    /** Independent 1/96-octave check of the summed EQ (direct cookbook evaluation, not EqGrid). */
    private fun independentMaxSummed(bands: List<Band>, fs: Double = 48_000.0): Double {
        var m = Double.NEGATIVE_INFINITY
        for (f in LogGrid.create(5.0, fs / 2 * 0.999, 96)) {
            var s = 0.0
            for (b in bands) if (b.enabled) {
                val c = Biquad.coefficients(b, fs)
                val w = 2 * PI * f / fs
                val num = c.b0 * c.b0 + c.b1 * c.b1 + c.b2 * c.b2 + 2 * (c.b0 * c.b1 + c.b1 * c.b2) * cos(w) + 2 * c.b0 * c.b2 * cos(2 * w)
                val den = c.a0 * c.a0 + c.a1 * c.a1 + c.a2 * c.a2 + 2 * (c.a0 * c.a1 + c.a1 * c.a2) * cos(w) + 2 * c.a0 * c.a2 * cos(2 * w)
                s += 10 * log10(num / den)
            }
            if (s > m) m = s
        }
        return if (bands.none { it.enabled }) 0.0 else m
    }

    private class Case(val result: FitResult, val measured: DoubleArray, val target: DoubleArray, val maxSummed: Double)

    private fun run(name: String, room: SyntheticRoom, target: TargetCurve = BuiltInTargets.FLAT, config: FitConfig = cfg): Case {
        val measured = room.evaluate(grid)
        val t = TargetLevel.alignedTargetDb(grid, measured, target)
        val r = PeqFitter(config).fit(grid, measured, t, FitRange.of(15.0, 20_000.0))
        val maxSummed = independentMaxSummed(r.bands)
        report.append(String.format(Locale.ROOT, "%-28s filters=%2d  summedEqMax=%+.4f dB (fitter %+.4f)  residual %+.2f..%+.2f dB rms %.2f  range %.1f-%.0f Hz%n",
            name, r.bands.size, maxSummed, r.summedEqMaxDb, r.residualMinDb, r.residualMaxDb, r.residualRmsDb, r.fitLowHz, r.fitHighHz))
        r.bands.forEach { report.append("    ").append(ApoExport.format(listOf(it)).lines()[1]).append('\n') }
        r.notes.forEach { report.append("    note: ").append(it).append('\n') }
        assertTrue(maxSummed <= 0.0, "$name: summed EQ max $maxSummed dB > 0")
        assertTrue(r.summedEqMaxDb <= 0.0)
        assertTrue(r.bands.size <= config.maxFilters)
        r.bands.forEach {
            assertTrue(it.gain <= config.maxBoostDb + 1e-9, "$name: boost above limit $it")
            assertTrue(it.gain >= -config.maxCutDb - 1e-9, "$name: cut below limit $it")
            if (it.type == BandType.PEAK) assertTrue(it.q <= config.maxQ(it.frequency, it.gain > 0) + 1e-9, "$name: Q above limit $it")
        }
        return Case(r, measured, t, maxSummed)
    }

    /** Residual (measured + EQ - target) on [grid] within the fit range, skipping points within 1/3 oct of [skipHz]. */
    private fun residualExtremes(c: Case, vararg skipHz: Double): Pair<Double, Double> {
        val eq = EqCurve.sumDb(c.result.bands, grid, 48_000.0)
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (i in grid.indices) {
            val f = grid[i]
            if (f < c.result.fitLowHz || f > c.result.fitHighHz) continue
            if (skipHz.any { abs(log2(f / it)) < 1.0 / 3 }) continue
            val r = c.measured[i] + eq[i] - c.target[i]
            lo = minOf(lo, r); hi = maxOf(hi, r)
        }
        return lo to hi
    }

    private val tol = 0.05 // grid interpolation between the fit grid and the measurement grid

    @Test
    fun `three bass modes are flattened`() {
        val room = SyntheticRoom().highPass(30.0, 2).resonance(40.0, 10.0, 6.0).resonance(63.0, 8.0, 5.0).resonance(110.0, 12.0, 7.0).ripple()
        val c = run("modes 40/63/110 Hz", room)
        val (lo, hi) = residualExtremes(c)
        assertTrue(hi <= cfg.flatnessDb + tol, "residual max $hi")
        assertTrue(lo >= -cfg.flatnessDb - tol, "residual min $lo")
        // Each mode got a cut near it.
        for (f0 in listOf(40.0, 63.0, 110.0)) assertTrue(c.result.bands.any { it.gain < 0 && abs(log2(it.frequency / f0)) < 0.25 }, "no cut near $f0")
    }

    @Test
    fun `modes with dips cut the peaks and never lift above 0 dB`() {
        val room = SyntheticRoom().highPass(25.0, 2).resonance(40.0, 6.0, 4.0).resonance(85.0, -6.0, 3.0)
            .resonance(150.0, 9.0, 6.0).resonance(400.0, -4.0, 2.0).ripple()
        val c = run("modes + dips", room)
        val (_, hi) = residualExtremes(c)
        assertTrue(hi <= cfg.flatnessDb + tol, "residual max $hi")
        val eq = EqCurve.sumDb(c.result.bands, doubleArrayOf(85.0, 400.0), 48_000.0)
        assertTrue(eq.all { it <= 0.0 })
    }

    @Test
    fun `treble tilt is taken down`() {
        val room = SyntheticRoom().highPass(30.0, 2).resonance(63.0, 8.0, 5.0).tilt(2000.0, 1.5).ripple()
        val c = run("treble tilt +1.5 dB/oct", room)
        val (lo, hi) = residualExtremes(c)
        assertTrue(hi <= cfg.flatnessDb + tol, "residual max $hi")
        assertTrue(lo >= -cfg.flatnessDb - tol, "residual min $lo")
    }

    @Test
    fun `narrow 9 dB null is not filled`() {
        val room = SyntheticRoom().highPass(30.0, 2).resonance(110.0, 10.0, 6.0).resonance(160.0, -9.0, 12.0).ripple()
        val c = run("9 dB narrow null @160 Hz", room)
        val (_, hi) = residualExtremes(c)
        assertTrue(hi <= cfg.flatnessDb + tol, "residual max $hi")
        val atNull = EqCurve.sumDb(c.result.bands, doubleArrayOf(160.0), 48_000.0)[0]
        assertTrue(atNull <= 0.0, "EQ lifts the null: $atNull")
        assertTrue(c.result.bands.none { it.gain > cfg.maxBoostDb })
    }

    @Test
    fun `harman target with modes`() {
        // Room with less bass than Harman asks for, plus modes: 120 Hz must be cut. The +1.8 dB sliver at 45 Hz sits
        // between the roll-off crossing (42 Hz) and a 4.5 dB dip; least squares only gives it ~-0.6 dB, so it is dropped.
        val room = SyntheticRoom().highPass(30.0, 2).resonance(45.0, 9.0, 5.0).resonance(120.0, 7.0, 6.0).ripple()
        val c = run("Harman target + modes", room, BuiltInTargets.harman2013(48_000.0))
        val (_, hi) = residualExtremes(c, 45.0)
        assertTrue(hi <= cfg.flatnessDb + tol, "residual max $hi")
        // Modes well inside the range with Harman: all flattened.
        val room2 = SyntheticRoom().highPass(22.0, 2).offset(0.0).resonance(60.0, 12.0, 5.0).resonance(120.0, 10.0, 6.0).resonance(250.0, 6.0, 4.0).ripple()
        val c2 = run("Harman target + modes 2", room2, BuiltInTargets.harman2013(48_000.0))
        val (_, hi2) = residualExtremes(c2)
        assertTrue(hi2 <= cfg.flatnessDb + tol, "residual max $hi2")
    }

    @Test
    fun `speaker roll-off is not boosted and no filter sits below the crossing`() {
        val room = SyntheticRoom().highPass(80.0, 4).resonance(120.0, 8.0, 5.0).ripple()
        val c = run("roll-off 80 Hz + mode 120", room)
        assertTrue(c.result.fitLowHz > 60.0, "fit low ${c.result.fitLowHz}")
        assertTrue(c.result.bands.all { it.frequency >= c.result.fitLowHz - 0.1 })
        val eqLow = EqCurve.sumDb(c.result.bands, LogGrid.create(15.0, 80.0, 24), 48_000.0)
        assertTrue(eqLow.all { it <= 0.0 })
    }

    @Test
    fun `flat room needs no filters`() {
        val c = run("flat room", SyntheticRoom().ripple(0.2))
        assertEquals(0, c.result.bands.size)
    }

    @Test
    fun `filter limit is respected`() {
        val room = SyntheticRoom().highPass(25.0, 2).resonance(35.0, 8.0, 6.0).resonance(50.0, 9.0, 6.0).resonance(70.0, 7.0, 6.0)
            .resonance(95.0, 10.0, 7.0).resonance(130.0, 8.0, 6.0).resonance(180.0, 6.0, 5.0)
        val c = run("many modes, max 3 filters", room, config = FitConfig(sampleRate = 48_000.0, maxFilters = 3))
        assertTrue(c.result.bands.size <= 3)
    }

    @Test
    fun `refine converges from a perturbed start without adding filters`() {
        val room = SyntheticRoom().highPass(30.0, 2).resonance(40.0, 10.0, 6.0).resonance(63.0, 8.0, 5.0).resonance(110.0, 12.0, 7.0).ripple()
        val measured = room.evaluate(grid)
        val target = TargetLevel.alignedTargetDb(grid, measured, BuiltInTargets.FLAT)
        val fitted = PeqFitter(FitConfig(sampleRate = 48_000.0)).fit(grid, measured, target).bands
        val perturbed = fitted.mapIndexed { i, b ->
            val s = if (i % 2 == 0) 1.0 else -1.0
            b.copy(frequency = b.frequency * (1 + 0.06 * s), gain = b.gain * (1 - 0.3 * s), q = b.q * (1 + 0.3 * s))
        }
        val withEq = DoubleArray(grid.size) { measured[it] + EqCurve.sumDb(perturbed, grid, 48_000.0)[it] }
        val r = PeqFitter(FitConfig(sampleRate = 48_000.0)).refine(grid, withEq, target, perturbed)
        val maxSummed = independentMaxSummed(r.bands)
        report.append(String.format(Locale.ROOT, "%-28s filters=%2d  summedEqMax=%+.4f dB  residual %+.2f..%+.2f dB rms %.2f%n",
            "refine from perturbed", r.bands.size, maxSummed, r.residualMinDb, r.residualMaxDb, r.residualRmsDb))
        val startEq = EqCurve.sumDb(perturbed, grid, 48_000.0)
        var startMax = Double.NEGATIVE_INFINITY
        for (i in grid.indices) if (grid[i] in r.fitLowHz..r.fitHighHz) startMax = maxOf(startMax, abs(measured[i] + startEq[i] - target[i]))
        report.append(String.format(Locale.ROOT, "    perturbed start |residual| max %.2f dB%n", startMax))
        assertEquals(perturbed.size, r.bands.size)
        assertTrue(maxSummed <= 0.0)
        assertTrue(r.residualMaxDb <= cfg.flatnessDb + tol && r.residualMinDb >= -cfg.flatnessDb - tol, "refined residual ${r.residualMinDb}..${r.residualMaxDb}")
        for ((p, b) in perturbed.zip(r.bands)) {
            assertEquals(p.type, b.type)
            assertTrue(b.frequency in p.frequency * 0.9 - 0.1..p.frequency * 1.1 + 0.1, "centre moved more than 10%: $p -> $b")
        }
        assertTrue(startMax > cfg.flatnessDb, "perturbation too small to test refine")
    }

    @Test
    fun `refine may add filters only when allowed`() {
        val room = SyntheticRoom().highPass(30.0, 2).resonance(50.0, 9.0, 6.0).resonance(200.0, 8.0, 5.0)
        val measured = room.evaluate(grid)
        val target = TargetLevel.alignedTargetDb(grid, measured, BuiltInTargets.FLAT)
        val one = listOf(Band(BandType.PEAK, 50.0, -8.0, 5.0))
        val withEq = DoubleArray(grid.size) { measured[it] + EqCurve.sumDb(one, grid, 48_000.0)[it] }
        val r0 = PeqFitter(FitConfig(sampleRate = 48_000.0)).refine(grid, withEq, target, one)
        assertEquals(1, r0.bands.size)
        val r1 = PeqFitter(FitConfig(sampleRate = 48_000.0)).refine(grid, withEq, target, one, maxNewFilters = 2)
        assertTrue(r1.bands.size in 2..3)
        assertTrue(independentMaxSummed(r1.bands) <= 0.0)
        report.append(String.format(Locale.ROOT, "%-28s summedEqMax=%+.4f / %+.4f dB (K=0 / K=2)%n", "refine add filters",
            independentMaxSummed(r0.bands), independentMaxSummed(r1.bands)))
    }

    @Test
    fun `boost under a cut is allowed but the sum stays at or below 0 dB`() {
        // A broad hump with a narrow dip in its middle: a boost inside the cut is useful and allowed.
        val room = SyntheticRoom().resonance(100.0, 8.0, 1.2).resonance(100.0, -6.0, 8.0)
        val c = run("broad hump + dip inside", room)
        assertTrue(c.maxSummed <= 0.0)
    }

    @AfterAll
    fun writeReport() {
        val f = File("build/reports/fit-report.txt")
        f.parentFile.mkdirs()
        f.writeText(report.toString())
    }
}
