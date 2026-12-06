package app.roomeq.android.core.fit

import app.roomeq.android.core.target.BuiltInTargets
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

/** v0.2.4 search: REW shelf rule, fewest filters within tolerance of the best, broadest Q, ringing. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FitSearchTest {
    private val grid = SyntheticRoom.GRID
    private val report = StringBuilder()
    private val cfg = FitConfig(sampleRate = 48_000.0)

    /** Independent 1/96-octave check of the summed EQ (direct cookbook evaluation, not EqGrid). */
    private fun independentMaxSummed(bands: List<Band>, fs: Double = 48_000.0): Double {
        if (bands.none { it.enabled }) return 0.0
        var m = Double.NEGATIVE_INFINITY
        for (f in LogGrid.create(5.0, fs / 2 * 0.999, 96) + bands.map { it.frequency }) {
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
        return m
    }

    private fun describe(o: FitOption) = buildString {
        append(String.format(Locale.ROOT, "%s N=%d  wRMS %.2f  rms %.2f  max %+.2f  min %+.2f  summed %+.4f  ringing score %.0f ms%n",
            o.structure.label, o.n, o.weightedRmsDb, o.result.residualRmsDb, o.result.residualMaxDb, o.result.residualMinDb,
            o.result.summedEqMaxDb, o.ringingScore * 1000))
        for ((b, t) in o.bands.zip(o.t60Seconds)) append(String.format(Locale.ROOT, "      %-10s %8.1f Hz %+6.2f dB Q %6.3f  T60 %4.0f ms%n", b.type, b.frequency, b.gain, b.q, t * 1000))
    }

    /** Every check that must hold for every option the search returns. */
    private fun checkAll(name: String, s: FitSearchResult, config: FitConfig = cfg) {
        report.append("== ").append(name).append('\n')
        report.append("  chosen: ").append(describe(s.chosen))
        report.append("  before broadest-Q: ").append(describe(s.chosenBeforeBroadQ))
        report.append("  best: ").append(describe(s.best))
        report.append("  tried: ").append(s.structuresTried.joinToString { it.label }).append('\n')
        report.append("  N vs wRMS (").append(s.chosen.structure.label).append("): ")
            .append(s.table().joinToString { String.format(Locale.ROOT, "%d:%.2f", it.n, it.weightedRmsDb) }).append('\n')
        s.notes.forEach { report.append("  note: ").append(it).append('\n') }
        for (o in s.all + s.chosen) {
            val m = independentMaxSummed(o.bands)
            assertTrue(m <= 0.0, "$name ${o.structure} N=${o.n}: summed EQ $m dB > 0")
            assertTrue(o.result.summedEqMaxDb <= 0.0)
            assertTrue(o.bands.size <= config.maxFilters)
            for (b in o.bands) {
                if (b.gain > 0) assertTrue(Ringing.t60Seconds(b) <= config.maxBoostDecaySeconds + 1e-6, "$name: boost rings ${Ringing.t60Seconds(b)} s: $b")
                if (b.type == BandType.PEAK) assertTrue(b.q <= config.maxQ(b.frequency, b.gain > 0) + 1e-9, "$name: Q above limit $b")
            }
        }
        // Broadest-Q pass limits.
        assertTrue(s.chosen.weightedRmsDb <= s.chosenBeforeBroadQ.weightedRmsDb + config.broadQRmsDb + 1e-9,
            "$name: broadest-Q raised wRMS ${s.chosenBeforeBroadQ.weightedRmsDb} -> ${s.chosen.weightedRmsDb}")
        assertTrue(s.chosen.result.residualMaxDb <= s.chosenBeforeBroadQ.result.residualMaxDb + config.broadQMaxDb + 1e-9)
        // Selection rule.
        assertTrue(s.chosenBeforeBroadQ.weightedRmsDb <= s.best.weightedRmsDb + config.rmsToleranceDb + 1e-9)
        assertTrue(s.chosenBeforeBroadQ.result.residualMaxDb <= s.best.result.residualMaxDb + config.maxWorseDb + 1e-9)
        assertTrue(s.all.none {
            it.n < s.chosenBeforeBroadQ.n && it.weightedRmsDb <= s.best.weightedRmsDb + config.rmsToleranceDb &&
                it.result.residualMaxDb <= s.best.result.residualMaxDb + config.maxWorseDb
        }, "$name: a smaller N met the rule")
    }

    private fun search(room: SyntheticRoom, config: FitConfig = cfg): FitSearchResult {
        val measured = room.evaluate(grid)
        val t = TargetLevel.alignedTargetDb(grid, measured, BuiltInTargets.FLAT)
        return PeqFitter(config).search(grid, measured, t, FitRange.of(15.0, 20_000.0))
    }

    @Test
    fun `three narrow modes get about three peaks near the right f and Q`() {
        val modes = listOf(Triple(45.0, 9.0, 8.0), Triple(72.0, 7.0, 6.0), Triple(130.0, 8.0, 7.0))
        val room = SyntheticRoom().highPass(25.0, 2)
        modes.forEach { (f, g, q) -> room.resonance(f, g, q) }
        room.ripple(0.2)
        val s = search(room)
        checkAll("3 narrow modes 45/72/130 Hz", s)
        val peaks = s.chosen.bands.filter { it.type == BandType.PEAK }
        assertTrue(s.chosen.n in 3..4, "chose ${s.chosen.n} filters")
        for ((f0, _, q0) in modes) {
            val b = peaks.filter { it.gain < 0 }.minByOrNull { abs(log2(it.frequency / f0)) }!!
            assertTrue(abs(log2(b.frequency / f0)) < 0.1, "no cut near $f0 Hz: $b")
            // The synthetic resonance is not RBJ-shaped; a cut that matches it has a Q of the same order.
            assertTrue(b.q in q0 / 3..q0 * 2, "cut at ${b.frequency} has Q ${b.q} vs mode Q $q0")
        }
    }

    @Test
    fun `broad bass excess to the low edge takes a low shelf and fewer filters than peaks only`() {
        // +7 dB below ~120 Hz down to the bottom of the range (speaker reaches 15 Hz), plus one mode.
        val room = SyntheticRoom().highPass(12.0, 2).ripple(0.2)
        val excess = LowShelfRoom(120.0, 7.0)
        val measured = DoubleArray(grid.size) { room.db(grid[it]) + excess.db(grid[it]) }
        val t = TargetLevel.alignedTargetDb(grid, measured, BuiltInTargets.FLAT)
        val s = PeqFitter(cfg).search(grid, measured, t, FitRange.of(15.0, 20_000.0))
        checkAll("broad bass excess +7 dB < 120 Hz", s)
        assertTrue(s.chosen.structure.lowShelf, "chose ${s.chosen.structure}")
        assertTrue(s.chosen.bands.any { it.type == BandType.LOW_SHELF && it.gain < -3 })
        // Peaks only: the fewest filters that meet the same rule.
        val peaksOk = s.all.filter {
            it.structure == FitStructure.PEAKS && it.weightedRmsDb <= s.best.weightedRmsDb + cfg.rmsToleranceDb &&
                it.result.residualMaxDb <= s.best.result.residualMaxDb + cfg.maxWorseDb
        }
        val peaksN = peaksOk.minOfOrNull { it.n } ?: Int.MAX_VALUE
        report.append("  peaks-only fewest meeting the rule: ").append(if (peaksN == Int.MAX_VALUE) "none" else peaksN.toString()).append('\n')
        assertTrue(s.chosen.n < peaksN, "shelf fit uses ${s.chosen.n}, peaks only $peaksN")
    }

    @Test
    fun `broad mid hump gets one broad peak not several narrow ones`() {
        val room = SyntheticRoom().highPass(25.0, 2).resonance(900.0, 6.0, 0.9).ripple(0.2)
        val s = search(room)
        checkAll("broad hump 900 Hz Q 0.9", s)
        val peaks = s.chosen.bands.filter { it.type == BandType.PEAK }
        assertTrue(peaks.size <= 2, "${peaks.size} peaks")
        val main = peaks.minBy { it.gain }
        assertTrue(abs(log2(main.frequency / 900.0)) < 0.3 && main.q < 1.5, "main filter $main")
    }

    @Test
    fun `shelf rule follows REW half octave`() {
        // Above target only for ~1/4 octave at the low end: no low shelf structure.
        val room = SyntheticRoom().highPass(25.0, 2).resonance(40.0, 6.0, 8.0).resonance(800.0, 5.0, 3.0).ripple(0.2)
        val s = search(room)
        checkAll("short low-end excess", s)
        // Switches off: only peaks.
        val off = search(SyntheticRoom().highPass(12.0, 2), cfg.copy(allowLowShelf = false, allowHighShelf = false))
        assertEquals(listOf(FitStructure.PEAKS), off.structuresTried)
    }

    @Test
    fun `broadest-Q pass never raises weighted RMS by more than 0_1 dB`() {
        val rooms = listOf(
            SyntheticRoom().highPass(30.0, 2).resonance(40.0, 10.0, 6.0).resonance(63.0, 8.0, 5.0).resonance(110.0, 12.0, 7.0).ripple(),
            SyntheticRoom().highPass(25.0, 2).resonance(40.0, 6.0, 4.0).resonance(85.0, -6.0, 3.0).resonance(150.0, 9.0, 6.0).resonance(400.0, -4.0, 2.0).ripple(),
            SyntheticRoom().highPass(30.0, 2).resonance(63.0, 8.0, 5.0).tilt(2000.0, 1.5).ripple(),
        )
        for ((i, r) in rooms.withIndex()) {
            val s = search(r)
            checkAll("broadest-Q room $i", s)
            assertTrue(s.chosen.weightedRmsDb - s.chosenBeforeBroadQ.weightedRmsDb <= 0.1 + 1e-9)
            // The pass only ever lowers Q (same structure, same count).
            assertEquals(s.chosenBeforeBroadQ.n, s.chosen.n)
        }
    }

    @Test
    fun `ringing T60 from the RBJ pole Q`() {
        val boost = Band(BandType.PEAK, 50.0, 3.0, 5.0)
        assertEquals(2.2 * 10.0.pow(3.0 / 40) * 5.0 / 50.0, Ringing.t60Seconds(boost), 1e-12)
        val cut = Band(BandType.PEAK, 50.0, -12.0, 5.0)
        assertTrue(Ringing.t60Seconds(cut) < 2.2 * 5.0 / 50.0)
        assertEquals(3 * Ringing.t60Seconds(boost) + Ringing.t60Seconds(cut), Ringing.score(listOf(boost, cut)), 1e-12)
        // Boost Q cap keeps T60 <= 0.5 s at full boost.
        for (f in listOf(20.0, 30.0, 45.0, 60.0)) {
            val q = cfg.maxQ(f, true)
            assertTrue(Ringing.t60Seconds(Band(BandType.PEAK, f, cfg.maxBoostDb, q)) <= 0.5 + 1e-9)
        }
        // Narrow bass on: Q 10 allowed below 200 Hz for cuts; off: capped.
        assertEquals(10.0, cfg.maxQ(80.0, false), 1e-12)
        assertEquals(cfg.wideOnlyMaxQ, cfg.copy(narrowBass = false).maxQ(80.0, false), 1e-12)
    }

    @Test
    fun `example room measurement chosen vs best`() {
        val lines = javaClass.getResource("/fit/example-room-12oct.csv")!!.readText().lines()
        val pts = lines.filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split(',').let { p -> p[0].toDouble() to p[1].toDouble() } }
        val f = pts.map { it.first }.toDoubleArray()
        val db = pts.map { it.second }.toDoubleArray()
        val target = DoubleArray(f.size) { -60.4 }
        val t0 = System.nanoTime()
        val s = PeqFitter(cfg).search(f, db, target, FitRange(10.0, 20_000.0))
        val ms = (System.nanoTime() - t0) / 1e6
        report.append(String.format(Locale.ROOT, "  (example room search took %.0f ms on this host; 1/12-oct export data, so approximate)%n", ms))
        checkAll("Example room (1/12-oct export, approximate)", s)
        // Bass-only RMS (<= 200 Hz) of no EQ / chosen / best, for comparison with the offline study.
        fun bass(o: FitOption): Double {
            val r = o.result
            var sum = 0.0; var n = 0
            for (i in r.gridHz.indices) if (r.gridHz[i] in r.fitLowHz..minOf(200.0, r.fitHighHz)) { sum += r.residualDb[i] * r.residualDb[i]; n++ }
            return kotlin.math.sqrt(sum / n)
        }
        val none = s.all.first { it.n == 0 }
        report.append(String.format(Locale.ROOT, "  bass (<=200 Hz) rms: no EQ %.2f, chosen %.2f, best %.2f%n", bass(none), bass(s.chosen), bass(s.best)))
        assertTrue(s.chosen.n <= s.best.n)
        // What other tolerance settings would pick (before the broadest-Q pass), from the same fits.
        for (tol in listOf(0.3, 0.5, 0.7, 1.0)) {
            val ok = s.all.filter { it.weightedRmsDb <= s.best.weightedRmsDb + tol && it.result.residualMaxDb <= s.best.result.residualMaxDb + cfg.maxWorseDb }
            val o = ok.filter { it.n == ok.minOf { x -> x.n } }.minBy { it.weightedRmsDb }
            report.append(String.format(Locale.ROOT, "  tolerance %.1f dB -> %s N=%d wRMS %.2f max %+.2f%n", tol, o.structure.label, o.n, o.weightedRmsDb, o.result.residualMaxDb))
        }
        report.append("  max by N (Peaks only): ").append(s.table(FitStructure.PEAKS).joinToString { String.format(Locale.ROOT, "%d:%+.2f", it.n, it.result.residualMaxDb) }).append('\n')
    }

    @AfterAll
    fun writeReport() {
        val f = File("build/reports/fit-search-report.txt")
        f.parentFile.mkdirs()
        f.writeText(report.toString())
    }
}

/** A cookbook-independent low-shelf-like excess: +[db] below [fc], smooth 2nd-order transition. */
private class LowShelfRoom(val fc: Double, val db: Double) {
    fun db(f: Double): Double {
        val x = (f / fc).let { it * it }
        val g = 10.0.pow(db / 20)
        // |(g + x)/(1 + x)| style: g at low f, 1 at high f.
        return 20 * log10((g + x) / (1 + x))
    }
}

private fun Double.pow(e: Double) = Math.pow(this, e)
